# Piper 朗读流式优化：Spike 设计（Phase 3）

**日期：** 2026-12-09
**状态：** 待实施（spike 先行，数据决定方案）
**上游计划：** `docs/superpowers/plans/2026-12-09-piper-tts-optimization.md`（Phase 3）

## 1. 背景与现状

- 运行时：sherpa-onnx **1.13.8** AAR（ORT 1.28.2），`OfflineTts.generateWithCallback(text, sid, speed, callback: (FloatArray) -> Int)` **已确认存在**（`javap` 核对，回调返回 Int 可中止）。
- 当前本地链路：cue → `PiperEngine.synthesize()`（`OfflineTts.generate`，`maxNumSentences=1`）→ float32→PCM16 → 写 WAV（后缀 `.mp3`，靠头部识别）到 `externalCacheDir/httpTTS/` → ExoPlayer `MediaItem.fromUri(file)` 播放。
- 首句延迟 = 整句推理时间 + 落盘 + ExoPlayer prepare。

## 2. 目标与非目标

**目标**
- 用一次 spike 回答“能否通过流式把本地朗读首声延迟降下来”，并**用数据选择最终方案**。

**非目标**
- 本轮不改产品播放代码；spike 代码为临时验证，不合并。
- 不做 Phase 4（去落盘）、Phase 5（provider UI）、Phase 6（2.x 迁移）。
- 不追求句内韵律改造（`maxNumSentences=1` 的句间断裂另议）。

## 3. 核心不确定性（决定成败）

`sherpa-onnx` 的回调粒度**很可能是按句**而非句内流式。若一个 cue 本身就是单句，回调可能只在整句结束触发一次 → “ExoPlayer 流式”对首声延迟几乎无收益。**Spike A 必须先量化这一点**，再决定是否投入 Spike B 与最终实现。

## 4. 候选方案（spike 后二选一/降级）

| 方案 | 做法 | 优点 | 主要风险/成本 |
|---|---|---|---|
| **A. ExoPlayer 流式** | 可增长 `DataSource` + 占位长度 WAV 头，PCM 增量喂 ExoPlayer | 保留现有队列/通知/进度/seek | `WavExtractor` 对未知长度增量读/结束判定是否可靠 |
| **B. AudioTrack 直出** | 本地引擎绕开 ExoPlayer，float→AudioTrack streaming | 延迟最低 | 与云/系统 TTS 同队列混播、通知/进度/seek 全部自建，重构最大 |
| **C. 首子句优先**（降级） | 先合成播放第一子句，其余并行 | 保留 ExoPlayer，风险低 | 非真流式，收益中等；句内仍等待 |

**决策树：**
1. Spike A 显式“回调 ≥2 且首块明显早于整句” → 做 Spike B。
2. Spike B 通过 → 采用 **方案 A**。
3. Spike A 显示“单句仅一次回调” → 方案 A 无效，优先 **方案 C**；除非明确接受重构，否则不走 B。
4. Spike B 不通过 → **方案 C**。

## 5. Spike A：回调粒度与中止行为

**类型：** instrumented test（需真机，native 库仅 Android 可用）。
**文件（临时，验证后删除或标注不合并）：** `app/src/androidTest/java/io/legado/app/help/readaloud/playback/PiperStreamingSpikeTest.kt`

**前置说明：** `PiperEngine` 目前只暴露 `synthesize()`，`OfflineTts` 为私有，测试无法直接调用回调 API。Spike A 需在 `PiperEngine` 增加一个**临时桥接方法**（最终实现大概率保留）：

```kotlin
// PiperEngine.kt（临时/可保留）
internal fun synthesizeWithCallback(
    text: String,
    speed: Float,
    onChunk: (FloatArray) -> Int,
): FloatArray = runCatching {
    tts.generateWithCallback(text, 0, speed.coerceIn(0.5f, 2.0f), onChunk).samples
}.getOrElse { FloatArray(0) }
```

（用位置参数，避免 Kotlin 默认参数/命名不一致。）

**步骤**
1. 用 `InstrumentationRegistry.getInstrumentation().targetContext` 构建 `PiperEngine`（选一个已内置模型，默认 `PiperModelManager.MODELS.first().key`），通过上面的桥接调用回调 API。
2. 用例 1（跨句）：文本含两句，如 `"你好，世界。今天天气不错。"`；调用 `tts.generateWithCallback`，在回调中：
   - 递增计数，记录每次 chunk 的 `size` 和 `SystemClock.elapsedRealtime()`；
   - 累计样本数；返回 0 继续。
3. 用例 2（典型单句 cue）：挑一段当前分词后常见的单句文本，重复同样记录 → 判断是否只回调 1 次。
4. 用例 3（中止）：回调返回非 0，断言生成提前结束、返回样本数为已回调部分。
5. 对照：对同一文本调用 `generate()`，断言 `generateWithCallback` 累计样本数 == `generate().samples.size`（容差 0 或用例 1 精确相等）。

**记录输出：** `Log.i("PiperSpike", ...)`：模型、文本、回调次数、首块大小与相对开始耗时、总样本、总耗时、中止行为。

**通过判据**
- 用例 1：回调 ≥2，累计样本 == `generate()` 总数。
- 判据不满足 → 直接进入决策树第 3 条（方案 C），不做 Spike B。

## 6. Spike B：ExoPlayer 增量 WAV 可行性

**前置：** Spike A 通过。
**类型：** instrumented test；必要时退化为一次性 debug 入口。

**实现要点**
- `GrowingWavDataSource`：内存增长的环形/队列缓冲，实现 Media3 `DataSource`：
  - `open()` 写 WAV 头（`RIFF/WAVE/fmt/data`，`data` size 用占位 `0xFFFFFFFF`）；
  - `read()` 阻塞直到有新数据或生产端 `close()`；EOF 时返回 `-1`；
  - 生产端：模拟 `generateWithCallback` 逐块写入 PCM16（真实回调在 Spike A 已验证）。
- 播放：
  - `ProgressiveMediaSource.Factory(DataSource.Factory { GrowingWavDataSource(...) })
     .setExtractorsFactory(WavExtractor.Factory())`，或 `DefaultMediaSourceFactory` 明确 MIME `audio/wav`。
  - 在应用主线程构建 `ExoPlayer`，`prepare()`+`play()`。
- 监听 `Player.Listener`：`onPlaybackStateChanged`、`onPlayerError`、`onPositionDiscontinuity`。

**通过判据**
- 到达 `STATE_ENDED`，无 `PlaybackException`；
- `currentPosition` 单调推进、无回退；
- 人工：真机出声连续、无爆音/截断/明显卡顿。

**不通过的处理：** 记录失败点（seek 需求 / Extractor 不支持未知长度 / 数据到达竞态），转入方案 C。

## 7. 度量与埋点

- 统一 tag `PiperSpike`，用 `SystemClock.elapsedRealtime()`：
  - `synth_start` → `first_callback`（首块）→ `first_read`（DataSource 首次被读）→ `first_audio`（开始渲染出声）。
- 基线（不改产品）：测量当前 `generate()` 整句耗时（Spike A 对照用例）+ WAV 写入 + ExoPlayer prepare；配合真机人工计时（点播放到第一声，录屏/秒表，多次取中位）。
- 验收目标（最终实现阶段）：同一机型 + 同一模型，首声延迟**中位下降 ≥30%**，无爆音/截断/重复。

## 8. 交付物

1. Spike A 测试文件 + logcat 实测数据（回调次数/首块时刻/总量一致性/中止）。
2. 若进入：Spike B 测试/入口 + 播放结果（ENDED/错误/人工听感）。
3. 一段简短结论：采用 A / C（或 B），含实测数字与理由。
4. 依据结论用 `writing-plans` 产出 Phase 3 实现计划（另立文件）。

## 9. 风险与回滚

| 风险 | 缓解 |
|---|---|
| native 仅真机可用，CI 无法跑 | spike 手动在真机执行；不入 CI |
| 回调粒度=按句 → A 无收益 | Spike A 先判定，直接降级 C |
| ExoPlayer 不支持未知长度增量 WAV | Spike B 判定；失败转 C |
| spike 代码误入主干 | 文件名/包内注释标注临时；验证后删除，不提交（除非用户明确要求） |

## 10. 运行命令（真机）

```bash
# 需连接设备；JAVA_HOME 指向 JDK 21
$env:JAVA_HOME='D:\Users\xyz24\jdk21\jdk-21.0.6+7'
.\gradlew.bat :app:connectedAppDebugAndroidTest --tests "io.legado.app.help.readaloud.playback.PiperStreamingSpikeTest"
# 观察日志
adb logcat -s PiperSpike
```

## 11. 范围外 / 后续

- 句间韵律（`maxNumSentences` 调整）与流式一起评估，另立任务。
- Phase 4（去落盘）、Phase 5、Phase 6 仍按原计划各自另出详细计划。

## 12. Spike A 实测结论（2026-12-09）

**环境：** 无真机，改用 AVD `Medium_Phone`（x86_64 / android-37.1，`-PenableAbiSplits=false`）。模型 `xiao_ya`。

**关键实现发现（务必记录）：**
- JNI `CallCallback` 以 `GetMethodID(cls, "invoke", "([F)Ljava/lang/Integer;")` 查找回调；Kotlin lambda 只生成 `invoke([F)I` / `invoke(Object)Object`，直接崩（`NoSuchMethodError` + JNI pending exception → SIGABRT）。
- 解决：用 Java 实现 `kotlin.jvm.functions.Function1<float[], Integer>`（`StreamingCallback`），`invoke(float[])` 返回装箱 `Integer`。
- 回调返回语义：**1 = 继续，0 = 停止**（最初按 0=继续写，导致“首块即停”，已修正）。

**实测（正确语义，PID 5224 一轮）：**
- 跨句 `你好，世界。今天天气不错。`：callbacks=**4**，首块=**47ms**，chunks=`[13608, 14329, 32607, 4096]`，sum=returned=64640。
- 单句 `今天天气真不错。`：callbacks=**2**，首块=**70ms**，chunks=`[36407, 921]`，sum=returned=37328。
- 中止（回调恒返回 0）：callbacks=**1**，首块=partial=**13608**，即停止后仅保留首块。
- 同一调用 `streamed.size == 回调样本和` 成立；跨句/单句的 `generate()` 与回调总数因随机性不完全相等，故只做同调用一致性断言。

**判定：** 满足 Task 3「cross callbacks>=2、首块远早于整段、同调用样本一致」→ **做 Spike B（ExoPlayer 增量 WAV）**。

> 注：模拟器时序仅作可行性下限参考；最终首声延迟仍需真机复测。

## 13. Spike B 实测结论（2026-12-09）

**环境：** 同 §12（AVD `Medium_Phone` x86_64，`-PenableAbiSplits=false`），Media3 **1.8.0**，`ProgressiveMediaSource.Factory(dataSourceFactory, WavExtractor.FACTORY)`（该版本无 `setExtractorsFactory`）。

**结果：**
- 未知长度（`RIFF/data` size = `0xFFFFFFFF`）+ 回调增量喂 PCM16：
  - `playbackState=[2,3]`，`firstPlaying`=229–283ms，producer 完成 callbacks=4，**60s 内未 `STATE_ENDED`**，无 `PlaybackException`。
  - 即被 ExoPlayer 当作无界流，永不结束 → 无法自动切下一 cue / 无法靠 `STATE_ENDED` 收尾。
- 对照（同一 `PipedDataSource`，已知长度 `36+dataSize` / `dataSize`）：
  - `playbackState=[2,3,4]`，`firstPlaying`=40ms，**到 `STATE_ENDED`，无 error**。

**判定：** 差异仅来自长度字段 → **方案 A（未知长度增量 WAV）在 Media3 1.8.0 不可行**，不作强行改造（不自定义 `MediaPeriod`/时长推断）。按决策树 → **采用方案 C（首子句/首块优先）**。

**方案 C 落地建议（供实现计划细化）：** 以 `generateWithCallback` 的**回调块**为单位，每块写成**已知长度**的独立 WAV 文件入 ExoPlayer 队列；首块（~47–70ms 可用）先播，后续块在播放期间生成并入队。每项时长已知 → `STATE_ENDED`/自动续播正常；风险是块间可能有极小间隙（需真机听感验证），必要时块边界重叠/合并。
