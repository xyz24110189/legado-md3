# Piper(sherpa-onnx) 朗读引擎优化方案

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在不更换核心技术栈的前提下，分阶段降低 Piper 本地朗读的首句延迟、消除后台预合成对前台播放的饥饿、约束引擎池内存，并为后续“流式/去落盘/2.x 迁移”留出清晰路径。

**Architecture:** 现有链路是「逐 cue 全量合成 → float32 转 PCM16 → 写 WAV 到 externalCacheDir → ExoPlayer 依序播放」。本计划不改动语音模型，只在 `PiperEnginePool`（引擎生命周期）、`PiperTtsFileSynthesizer`（合成入口）、`HttpReadAloudService`（合成/播放调度）三处做渐进式改造：先做纯逻辑可测的内存治理，再做调度防饥饿，最后才进入需要真机验证的流式与去落盘。

**Tech Stack:** Kotlin 2.4 / AGP 9.2.1 / sherpa-onnx 1.13.8 AAR（ORT 1.28.2）/ Media3 ExoPlayer / Coroutines / JUnit4 / Koin。

**状态前置（已完成，2026-12-09）：**
- 已从 1.13.6 升级到官方 `sherpa-onnx-1.13.8.aar`（动态链接版，各 ABI 自带 `libonnxruntime.so` 1.28.2）。
- `:app:compileAppDebugKotlin`、readaloud 相关单测、`:app:mergeAppDebugNativeLibs` 均通过。
- R8 keep 规则（`app/proguard-rules.pro` 末尾 `-keep class com.k2fsa.sherpa.onnx.** { *; }`）保持不变。

**提交策略：** 本仓库约定「未明确要求不自动提交」。下列任务中的 commit 步骤默认**跳过**，仅在用户明确要求时执行。

**关键路径与既有事实：**
- 引擎池：`app/src/main/java/io/legado/app/help/readaloud/playback/PiperEnginePool.kt`
- 合成入口：`.../playback/PiperTtsFileSynthesizer.kt`（内部 `Semaphore(1)` 全局串行）
- 播放/调度：`app/src/main/java/io/legado/app/service/HttpReadAloudService.kt`
- 引擎：`.../playback/PiperEngine.kt`（`synthesize` 调 `OfflineTts.generate`，`close()` 调 `tts.free()`）
- 模型元数据：`.../playback/PiperModelManager.kt`
- 现有并发：前台逐章 `async` 合成；后台 `preDownloadAudios` 也走同一个 `piperTtsFileSynthesizer`，二者共享 `Semaphore(1)`。

---

## 问题 → 阶段 覆盖表

| # | 问题 | 对应阶段 | 说明 |
|---|------|---------|------|
| 1 | 非流式整句合成 + WAV 落盘 | Phase 3 / Phase 4 | 需真机验证，独立详细计划 |
| 2 | `maxNumSentences=1` 句子间韵律断裂 | Phase 3 | 流式改造时一并评估 |
| 3 | Piper 合成全局串行、后台预取抢前台 | Phase 2 | 先修“饥饿/抢占”，并行度受限于 native 线程安全 |
| 4 | provider 崩溃自愈靠 `last_attempt` 标记 | Phase 5 | 低优先级，改成显式设置 + 一次性探测 |
| 5 | 引擎池常驻不回收（~60MB+/模型） | **Phase 1** | 纯逻辑可测，先做 |
| 6 | R8 keep 规则脆（漏了 SIGABRT） | 常驻约束 | 不改代码，发版前必跑 release 验证 |
| 7 | espeak-ng-data(GPL) + 资产大 | Phase 6 | 2.x lexicon 迁移，独立计划 |
| 8 | 模型少 / ZipVoice 已回滚 | 待定 | 新模型评估，不阻塞本计划 |

**推荐执行顺序：** Phase 1 → Phase 2 →（真机验证）→ Phase 3 → Phase 4 → Phase 5 → Phase 6。
本文件对 **Phase 1 / Phase 2** 给出可逐条执行的详细任务；Phase 3 及以后在进入时各自单独出详细计划（避免在未验证的 Android 播放链路上写死实现）。

---

## 文件结构（本轮会新建/修改的单元）

- Create: `app/src/main/java/io/legado/app/help/readaloud/playback/EngineEvictionPolicy.kt`
  - 纯函数：给定引擎快照（key、最后使用时间、引用计数）与上限，返回应淘汰的 key。无 Android 依赖，可 JVM 单测。
- Create: `app/src/test/java/io/legado/app/help/readaloud/playback/EngineEvictionPolicyTest.kt`
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperEnginePool.kt`
  - 引入引用计数 + LRU 淘汰 + `withEngine` 租约 API；`acquire` 改为私有。
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperTtsFileSynthesizer.kt`
  - `synthesize` 改用 `PiperEnginePool.withEngine`（确保用完释放引用计数）。
- Modify: `app/src/main/java/io/legado/app/service/HttpReadAloudService.kt`
  - Phase 2：把下一章预合成从“首句一就绪就启动”改为“当前章全部 cue 合成完毕后再启动”，避免后台任务抢占前台单引擎。

---

# Phase 1：引擎池内存治理（LRU + 引用计数租约）

**目标：** 引擎池最多缓存 `MAX_CACHED_ENGINES` 个引擎；超出时仅淘汰**空闲**的最久未用引擎并 `close()`；正在合成中的引擎绝不淘汰。同时保留“构造在锁外”的既有特性。

**风险控制：** 只在 `refCount == 0` 时 `close()`，避免在合成期间 `free()` 导致的 native use-after-free。纯淘汰逻辑单独抽成 `EngineEvictionPolicy` 做 TDD。

### Task 1: 新增可单测的淘汰策略

**Files:**
- Create: `app/src/main/java/io/legado/app/help/readaloud/playback/EngineEvictionPolicy.kt`
- Test: `app/src/test/java/io/legado/app/help/readaloud/playback/EngineEvictionPolicyTest.kt`

- [ ] **Step 1: 写失败测试**

创建 `app/src/test/java/io/legado/app/help/readaloud/playback/EngineEvictionPolicyTest.kt`：

```kotlin
package io.legado.app.help.readaloud.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class EngineEvictionPolicyTest {

    private fun snap(key: String, used: Long, ref: Int = 0) =
        EngineEvictionPolicy.Snapshot(key = key, lastUsedAt = used, refCount = ref)

    @Test
    fun `no eviction when within limit`() {
        val result = EngineEvictionPolicy.keysToEvict(
            entries = listOf(snap("a", 1), snap("b", 2)),
            maxTotal = 2,
        )
        assertEquals(emptyList<String>(), result)
    }

    @Test
    fun `evicts oldest idle when over limit`() {
        val result = EngineEvictionPolicy.keysToEvict(
            entries = listOf(snap("old", 1), snap("mid", 2), snap("new", 3)),
            maxTotal = 2,
        )
        assertEquals(listOf("old"), result)
    }

    @Test
    fun `never evicts in-use engines`() {
        val result = EngineEvictionPolicy.keysToEvict(
            entries = listOf(
                snap("active", 1, ref = 1),
                snap("idleOld", 2),
                snap("idleNew", 3),
            ),
            maxTotal = 2,
        )
        assertEquals(listOf("idleOld"), result)
    }

    @Test
    fun `cannot evict when all are in use`() {
        val result = EngineEvictionPolicy.keysToEvict(
            entries = listOf(snap("a", 1, ref = 1), snap("b", 2, ref = 1)),
            maxTotal = 1,
        )
        assertEquals(emptyList<String>(), result)
    }

    @Test
    fun `maxTotal zero evicts all idle`() {
        val result = EngineEvictionPolicy.keysToEvict(
            entries = listOf(snap("a", 1), snap("b", 2)),
            maxTotal = 0,
        )
        assertEquals(listOf("a", "b"), result)
    }
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.EngineEvictionPolicyTest"`
Expected: 编译失败，`Unresolved reference: EngineEvictionPolicy`。

- [ ] **Step 3: 实现策略**

创建 `app/src/main/java/io/legado/app/help/readaloud/playback/EngineEvictionPolicy.kt`：

```kotlin
package io.legado.app.help.readaloud.playback

/**
 * 纯逻辑：在已缓存的引擎中挑选应被淘汰的 key。
 *
 * 规则：
 * - 只淘汰空闲引擎（[Snapshot.refCount] == 0）；
 * - 过载数量 = 总数 - maxTotal，按最后使用时间从旧到新淘汰；
 * - 若空闲引擎不足，则尽量淘汰能淘汰的，绝不触碰使用中的引擎。
 */
internal object EngineEvictionPolicy {

    data class Snapshot<K>(
        val key: K,
        val lastUsedAt: Long,
        val refCount: Int,
    )

    fun <K> keysToEvict(entries: List<Snapshot<K>>, maxTotal: Int): List<K> {
        val excess = entries.size - maxTotal
        if (excess <= 0) return emptyList()
        return entries
            .asSequence()
            .filter { it.refCount == 0 }
            .sortedBy { it.lastUsedAt }
            .take(excess)
            .map { it.key }
            .toList()
    }
}
```

- [ ] **Step 4: 运行测试确认通过**

Run: `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.EngineEvictionPolicyTest"`
Expected: `BUILD SUCCESSFUL`，5 个测试通过。

- [ ] **Step 5: 按需提交（用户要求时）**

```bash
git add app/src/main/java/io/legado/app/help/readaloud/playback/EngineEvictionPolicy.kt app/src/test/java/io/legado/app/help/readaloud/playback/EngineEvictionPolicyTest.kt
git commit -m "feat(piper): add testable idle-engine eviction policy"
```

---

### Task 2: 引擎池改为引用计数 + 租约 API

**Files:**
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperEnginePool.kt`

说明：这是**整个文件替换**。核心变化：
1. `engines` 由 `MutableMap<String, PiperEngine>` 改为 `LinkedHashMap<String, TrackedEngine>`（含 `refCount`、`lastUsedAt`）。
2. 对外暴露 `suspend fun <T> withEngine(context, key, block): T?`，内部 acquire→block→release。
3. `acquire` 变私有；构造仍在锁外（保留原 `loading` Deferred 机制）。
4. `release` 时按 `EngineEvictionPolicy` 计算淘汰集，**在锁内移除、在锁外 close**。
5. `prewarm` 复用 `withEngine`（构建后立即释放引用计数，保持空闲缓存）。
6. `invalidate` 语义不变。

- [ ] **Step 1: 用下面内容替换整个文件**

`app/src/main/java/io/legado/app/help/readaloud/playback/PiperEnginePool.kt`：

```kotlin
package io.legado.app.help.readaloud.playback

import android.content.Context
import io.legado.app.constant.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext

/**
 * 进程级 Piper 引擎池。
 *
 * 引擎按 modelKey 缓存于伴生单例，存活期与应用进程一致：
 * - 朗读服务（HttpReadAloudService）销毁重建时不再重复加载模型；
 * - 支持在用户选择模型时预热（见 [prewarm]）。
 *
 * 内存治理：最多缓存 [MAX_CACHED_ENGINES] 个引擎；超出时仅淘汰**空闲**引擎
 * （[TrackedEngine.refCount] == 0）中最久未用者，并通过 [PiperEngine.close] 释放。
 * 正在合成（持有租约）的引擎绝不会被关闭，避免 native use-after-free。
 *
 * 锁只保护 map / 计数的读写，引擎构造（数秒）在锁外进行，避免预热新模型时
 * 阻塞正在播放的旧模型合成。
 */
object PiperEnginePool {

    /** 同时缓存（含使用中）的引擎上限；超限时按 LRU 淘汰空闲引擎。 */
    private const val MAX_CACHED_ENGINES = 2

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engines = LinkedHashMap<String, TrackedEngine>()
    private val initErrors = mutableMapOf<String, String>()
    private val loading = mutableMapOf<String, Deferred<Result<PiperEngine>>>()

    private class TrackedEngine(
        val engine: PiperEngine,
        var refCount: Int = 0,
        var lastUsedAt: Long = 0L,
    )

    /**
     * 借出引擎执行 [block]，结束后自动释放引用计数并触发空闲淘汰。
     * 初始化失败或已被标记为坏引擎时返回 null（不抛异常）。
     */
    suspend fun <T> withEngine(
        context: Context,
        key: String,
        block: (PiperEngine) -> T,
    ): T? {
        val appContext = context.applicationContext
        val engine = acquire(appContext, key) ?: return null
        return try {
            block(engine)
        } finally {
            release(key)
        }
    }

    private suspend fun acquire(context: Context, key: String): PiperEngine? {
        val appContext = context.applicationContext
        val inFlight = synchronized(lock) {
            engines[key]?.let {
                it.refCount++
                it.lastUsedAt = now()
                return it.engine
            }
            initErrors[key]?.let { return null }
            loading[key] ?: scope.async { runCatching { PiperEngine(appContext, key) } }
                .also { loading[key] = it }
        }
        val result = inFlight.await()
        return synchronized(lock) {
            loading.remove(key)
            result.fold(
                onSuccess = { built ->
                    val tracked = engines.getOrPut(key) { TrackedEngine(built) }
                    if (tracked.engine !== built) {
                        // 理论上并发只会有一次构建；防御性回收重复实例。
                        runCatching { built.close() }
                    }
                    tracked.refCount++
                    tracked.lastUsedAt = now()
                    tracked.engine
                },
                onFailure = {
                    val message = it.message ?: it.localizedMessage ?: "unknown"
                    initErrors[key] = message
                    AppLog.put("PiperEngine($key) 初始化失败: $message", it)
                    null
                },
            )
        }
    }

    private fun release(key: String) {
        val victims = synchronized(lock) {
            val tracked = engines[key] ?: return
            tracked.refCount = (tracked.refCount - 1).coerceAtLeast(0)
            tracked.lastUsedAt = now()
            val snapshots = engines.map { (k, v) ->
                EngineEvictionPolicy.Snapshot(
                    key = k,
                    lastUsedAt = v.lastUsedAt,
                    refCount = v.refCount,
                )
            }
            EngineEvictionPolicy.keysToEvict(snapshots, MAX_CACHED_ENGINES)
                .mapNotNull { engines.remove(it) }
        }
        // 关闭放在锁外，避免 free() 阻塞其它线程的 map 操作。
        victims.forEach { runCatching { it.engine.close() } }
    }

    /** 后台预热指定模型的引擎，供选择模型时提前调用。 */
    suspend fun prewarm(context: Context, key: String) {
        withContext(Dispatchers.IO) {
            runCatching { withEngine(context, key) { } }
                .onFailure { AppLog.put("PiperEnginePool 预热失败($key): ${it.localizedMessage}", it) }
        }
    }

    /**
     * 清除初始化失败缓存（例如用户重新开启 GPU 加速后需要重新探测）。
     *
     * 已成功加载的引擎保持不动：关闭它们可能与正在进行的合成冲突（原生层 use-after-free），
     * 因此 provider 变更对已加载模型只在进程重启后生效。
     */
    fun invalidate(key: String? = null) {
        synchronized(lock) {
            if (key == null) initErrors.clear() else initErrors.remove(key)
        }
    }

    private fun now(): Long = System.nanoTime()
}
```

- [ ] **Step 2: 编译验证**

Run: `.\gradlew.bat :app:compileAppDebugKotlin`
Expected: `BUILD SUCCESSFUL`（此步会因 `PiperTtsFileSynthesizer` 仍引用旧 `acquire` 而失败，见 Task 3；若先单独编译失败属预期，继续 Task 3 后一起验证）。

- [ ] **Step 3: 按需提交（用户要求时）**

```bash
git add app/src/main/java/io/legado/app/help/readaloud/playback/PiperEnginePool.kt
git commit -m "feat(piper): ref-counted engine pool with idle LRU eviction"
```

---

### Task 3: 合成入口改用租约 API

**Files:**
- Modify: `app/src/main/java/io/legado/app/help/readaloud/playback/PiperTtsFileSynthesizer.kt`

- [ ] **Step 1: 替换 `synthesize` 方法体**

将从 `suspend fun synthesize(` 到该方法结束（`}`）的整个实现替换为：

```kotlin
    /** 合成一段文本为 WAV 文件。modelKey 对应 [PiperModelManager.MODELS] 的 key。 */
    suspend fun synthesize(
        text: String,
        output: File,
        speed: Float = 1f,
        modelKey: String = PiperModelManager.MODELS.first().key,
    ): Boolean = semaphore.withPermit {
        withContext(Dispatchers.IO) {
            PiperEnginePool.withEngine(appContext, modelKey) { engine ->
                runCatching {
                    val samples = engine.synthesize(text, speed)
                    if (samples.isEmpty()) {
                        AppLog.put("PiperTtsFileSynthesizer: 空采样 text='${text.take(50)}'")
                        return@runCatching false
                    }
                    output.parentFile?.mkdirs()
                    val wav = pcm16ToWav(floatToPcm16(samples), engine.sampleRate())
                    output.writeBytes(wav)
                    output.length() > 0L
                }.getOrElse {
                    AppLog.put("PiperTtsFileSynthesizer: 合成异常 ${it.localizedMessage}", it)
                    false
                }
            } ?: false
        }
    }
```

同时删除已不再使用的 `PiperEnginePool.acquire(...)` 相关旧代码（即原来 `val engine = withContext(Dispatchers.IO) { PiperEnginePool.acquire(appContext, modelKey) }` 与 `if (engine == null) return@withPermit false` 两行）。

- [ ] **Step 2: 确认 `close()` 仍为空实现（由池统一管理）**

`PiperTtsFileSynthesizer.close()` 保持：

```kotlin
    suspend fun close() {
    }
```

- [ ] **Step 3: 编译验证**

Run: `.\gradlew.bat :app:compileAppDebugKotlin`
Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 4: 跑朗读相关单测**

Run: `.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.*" --tests "io.legado.app.domain.model.readaloud.*"`
Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 5: 按需提交（用户要求时）**

```bash
git add app/src/main/java/io/legado/app/help/readaloud/playback/PiperTtsFileSynthesizer.kt
git commit -m "refactor(piper): use ref-counted withEngine lease in synthesizer"
```

---

### Task 4: 真机冒烟（内存回收）

**Files:** 无（人工验证）

- [x] **Step 1: 装机后依次切换模型**

操作：进入朗读播放器，依次选择 `小雅 → 超雯 → Baker → 小雅`，每切一次都朗读 1 句。

预期：
- 切换后第一次合成会重新加载模型（可接受，约数秒），之后稳定；
- 反复切换不崩溃；
- 用 `adb shell dumpsys meminfo io.legado.md3`（debug 用 `io.legado.md3.debug`）观察 PSS 不再随切换次数线性增长（在 2 个模型的量级内波动）。

- [x] **Step 2: 复现验证（回归）**

在 `小雅` 播放中触发下一章预合成，确认播放不断、无 native 崩溃（logcat 无 `SIGABRT`/`UnsatisfiedLinkError`）。

---

# Phase 2：消除后台预合成对前台的饥饿

**问题：** `HttpReadAloudService` 在当前章首句一就绪时立即 `launchPreDownload` 跑**下一章**的合成；而下一章与当前章共用同一个 `piperTtsFileSynthesizer` 的 `Semaphore(1)`，后台任务会与当前章尚未合成的 cue 抢唯一的引擎，造成播放中途“等合成”的卡顿。

**方案：** 把下一章预合成的启动点从「首句就绪」后移到「当前章所有 cue 合成结束」。播放本身持续数分钟，预合成仍有充足时间在下一章开始前完成。

### Task 5: 后移预合成启动点

**Files:**
- Modify: `app/src/main/java/io/legado/app/service/HttpReadAloudService.kt`

- [ ] **Step 1: 删除两处「首句就绪即预合成」调用**

在 `contentList.forEachIndexed { index, content -> ... }` 内，`launch(Main) { ... }` 中删除下面两处 `launchPreDownload(httpTts)` 及其紧邻注释（分别位于 `ttsParagraphInterval > 0` 分支与 `else` 分支）：

```kotlin
// 当前章开始播放后，立即异步启动后续章节预合成
launchPreDownload(httpTts)
```

删除后，首句分支只保留设置/`prepare()`/`addMediaItem`。

- [ ] **Step 2: 在当前章所有合成结束后启动一次预合成**

在该 `contentList.forEachIndexed { ... }` 结束之后、原 `synthesizeJobs.forEach { it.join() }` 之后，追加：

```kotlin
// 当前章所有 cue 已合成完毕，再启动后续章节预合成，
// 避免后台任务抢占前台唯一的 Piper 引擎导致播放中途等合成。
launchPreDownload(httpTts)
```

最终结构应为：

```kotlin
                contentList.forEachIndexed { index, content ->
                    // ...（不再调用 launchPreDownload）
                }
                synthesizeJobs.forEach { it.join() }
                launchPreDownload(httpTts)
```

- [ ] **Step 3: 编译验证**

Run: `.\gradlew.bat :app:compileAppDebugKotlin`
Expected: `BUILD SUCCESSFUL`。

- [ ] **Step 4: 真机验证**

操作：选 `小雅`，从一章中间开始朗读，持续听完当前章进入下一章。

预期：
- 当前章播放过程中不再出现“合成等一等”的卡顿；
- 进入下一章时首句已就绪或明显更快；
- logcat 观察 `launchPreDownload` 触发的缓存文件在下一章开始前生成。

- [ ] **Step 5: 按需提交（用户要求时）**

```bash
git add app/src/main/java/io/legado/app/service/HttpReadAloudService.kt
git commit -m "fix(readaloud): start next-chapter prefetch only after current chapter synthesis"
```

---

# Phase 3：首句延迟 / 流式（进入本阶段时单独出详细计划）

> **Spike 结论（2026-12-09）：** Spike A 通过（回调按块，首块 47–70ms）；Spike B 失败（Media3 1.8.0 未知长度 WAV 永不 `STATE_ENDED`，有限长度对照正常）。→ 采用 **方案 C（首块优先 / chunked playlist）**。详见 `docs/superpowers/specs/2026-12-09-piper-streaming-spike-design.md` §12/§13。

**动机：** 当前首句延迟 = 整句全量合成时间 + 落盘。要再降，需要“边合成边出声”。

**候选方案（需真机 spike 决策）：**
1. **句内流式 → ExoPlayer**：`OfflineTts.generateWithCallback(text, sid, speed) { samples -> ... }`（1.13.8 已提供）逐块产出 float32；用一个自定义 Media3 `DataSource` 把「带占位长度的 WAV 头 + 持续到达的 PCM」喂给播放器。**风险点**：`ProgressiveMediaSource`/`WavExtractor` 对未知长度（`data` size = 0xFFFFFFFF）增量读取的兼容性与结束判定，必须先用 spike 验证。
2. **本地引擎走 AudioTrack**：Piper 输出 float32 → 直接写 `AudioTrack`（streaming 模式），绕开 ExoPlayer 文件链路。延迟最低，但需要为本地引擎单独做播放控制（seek/暂停/进度/通知），与现有服务耦合成本高。

**先行 spike（在写实现前完成）：**
- [x] Spike A：写一个临时单测/脚本，用 1.13.8 AAR 的 `generateWithCallback` 合成一句中文，断言回调被多次调用且累计样本数与 `samples.size` 一致。
- [x] Spike B：构造一个“占位长度 WAV + 50ms 追加一块 PCM”的本地服务，用 ExoPlayer 播放，验证能否无卡顿连续出声并正确结束。
- 决策：Spike B 通过 → 方案 1；不通过 → 方案 2，或退化为“首段子句优先合成/播放”。（实测：**退化为方案 C**）

**验收：** 真机中位机型上，首句出声时间较当前下降 ≥30%，且不出现爆音/截断/重复。

> 本阶段涉及 Android 播放链路与真机行为，实施时另出 `YYYY-MM-DD-piper-streaming.md` 详细计划（含决策结果）。

---

# Phase 4：减少 WAV 落盘与磁盘抖动（进入本阶段时单独出详细计划）

**动机：** 每句写一个 WAV 文件到 `externalCacheDir/httpTTS/`，并维护 JSON 文本索引；对闪存有写压力，且增加 I/O 延迟。

**候选方案：**
- 本地引擎改为内存缓冲（LRU 字节缓存，容量按秒数计时），播放时用自定义 DataSource / AudioTrack；
- 或保持文件但落 `cacheDir`（内部）并用固定大小预分配，减少碎片；
- 缓存过期与 `tts_cache_index.json` 的裁剪策略需同步评估（当前 `trimTtsIndex` 已存在）。

**验收：** 连续朗读 30 分钟，`/data`（或应用外部缓存）写入量显著下降；重读同一段落仍命中缓存。

> 实施时另出详细计划；与 Phase 3 的方案选择强相关，通常合并到流式计划中一起做。

---

# Phase 5：provider 探测与用户设置（低优先级，独立小计划）

**动机：** 现用 `SharedPreferences("last_attempt")` 的“崩溃未清除即判定坏 provider”机制较粗糙。

**方向：**
- 播放器设置里暴露「推理后端：自动 / CPU / XNNPACK / NNAPI(GPU)」；
- 仅在用户显式选择 NNAPI 时探测，失败写入一次性黑名单，并在 UI 明示；
- 保留现有 `bad_$provider` 自愈作为兜底。

**验收：** 用户可以手动选择后端；选择不支持的设备时给出明确提示且不反复崩溃。

---

# Phase 6：迁移 sherpa-onnx 2.x / 去 espeak（独立计划）

**前置结论（已核对）：**
- 2.0.0 起移除 espeak-ng/piper-phonemize，`data_dir` 被忽略；前端只剩 lexicon 或外部 phonemize。
- 本项目 `assets/piper/{xiao_ya,chaowen}` 已含 `lexicon.txt` 且模型 `phoneme_type=pinyin`，`baker` 本就是 Matcha+lexicon，迁移面主要为把 VITS 分支 `dataDir=espeak` 改为 `lexicon=.../lexicon.txt`。
- 收益：非 BMP 字符 TTS 修复、可用 Kokoro/Supertonic 等新模型、GPL-free（本项目 GPLv3，非刚需）。
- **不阻塞** 本计划的 Phase 1/2。

**验收：** 三模型读音/数字日期 FST 与 1.x 听感一致；release(R8) 构建不崩。

> 实施时另出 `YYYY-MM-DD-sherpa-onnx-2x-lexicon.md`。

---

## 测试与验证命令速查

```bash
# 编译（改 Kotlin 必跑）
.\gradlew.bat :app:compileAppDebugKotlin

# 单测（本计划新增的策略测试）
.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.playback.EngineEvictionPolicyTest"

# 朗读相关回归
.\gradlew.bat :app:testAppDebugUnitTest --tests "io.legado.app.help.readaloud.*" --tests "io.legado.app.domain.model.readaloud.*"

# 发版前必跑（R8 keep 规则验证）
cmd /c ".\gradlew.bat assembleAppRelease -Pksp.incremental=false"
```

**真机冒烟清单（每个阶段结束）：**
- 三模型切换不崩、可播放；
- 当前章播放无“等合成”卡顿；
- 预合成文件在下一章开始前生成；
- logcat 无 `SIGABRT` / `UnsatisfiedLinkError`。

---

## 风险与回滚

| 风险 | 触发点 | 缓解 |
|------|--------|------|
| 淘汰时误关正在合成的引擎 → native 崩溃 | Task 2 `release()` | 只在 `refCount==0` 淘汰；`close` 在锁外；真机复现三模型切换 |
| 并发构建出重复引擎 | Task 2 `acquire()` | `loading` 单飞 + `tracked.engine !== built` 时回收重复实例 |
| 预合成后移导致下一章首句变慢 | Task 5 | 真机验证；若变慢，改为“当前章剩余 cue < N 时再后移”的分档策略 |
| `withEngine` 泄漏引用计数 | Task 3 | `try/finally` 保证 release；`refCount` 用 `coerceAtLeast(0)` 防负 |
| 1.13.8 动态链接版与其它 native 冲突 | 已完成升级 | `packaging.jniLibs.pickFirsts` 已存在；合并结果已人工核对 |

**回滚：** 每个 Phase 独立、互不依赖；回滚单 Phase 只需 `git checkout -- <相关文件>`（Phase 1 涉及三文件 + 一个新文件/测试，Phase 2 仅一个文件）。

---

## Self-Review（作者自检）

- **覆盖度：** 问题 5、3 → Phase 1/2（有详细任务）；问题 1、2 → Phase 3；问题 4 → Phase 5；问题 7 → Phase 6；问题 6、8 → 约束/待定并在覆盖表说明。无遗漏。
- **占位符：** Phase 1/2 均为可执行的具体代码与命令；Phase 3+ 明确标注“进入时另出详细计划”，属范围切分，非遗漏。
- **类型一致性：** `EngineEvictionPolicy.Snapshot(key,lastUsedAt,refCount)`、`keysToEvict(entries,maxTotal)`、`PiperEnginePool.withEngine(context,key,block): T?` 在 Task 1/2/3 中签名一致；`TrackedEngine.refCount/lastUsedAt` 贯穿使用。
