# Piper 3.2.6：读音修补 + 暂停停合成 + 预合成限额 + 声学边界

## 结论先行（已取证）

- `app/libs/sherpa-onnx-1.13.8.aar` 对应的 sherpa-onnx 源码中：
  - chaowen 模型元数据 `use_g2pw=1`，baker `jieba=1`，二者在 `offline-tts-vits-impl.h`
    都走 `CharacterLexicon` 分支，**会读取 lexicon 文件**（而不是忽略 lexicon 的 `PiperPhonemizeLexicon`）。
  - `CharacterLexicon::InitLexicon` 使用 `word2ids_.count(word)` 先到先得：**重复词条只有第一条生效**。
  - 匹配基于 `PhraseMatcher` 最长匹配；词表缺失时回退到单字读音。
- 因此修补读音的正确入口是 `app/src/main/assets/piper_lexicon/{chaowen,baker}.txt`：
  - 追加缺失高频词（教育/教室/常识/下载/上传/旋转/麻将/弹幕/中间…），追加不影响已有词条；
  - 就地修正少量错误词条（chaowen 的 `一` `yi4→yi1`、`一只`、`意识`；baker 的 `shei2→shui2` 非法 token）；
  - 不改 `PiperTextNormalizer.fixPolyphones` 的同音字替换（会引入不可控文本改写）。

## 变更清单与 TDD 顺序

1. **词典数据 + 单测**
   - 测试 `PiperLexiconTest`：解析两个词表与 `tokens.txt`；
     - 关键多音词读音断言；
     - 所有词条 token 必须存在于 `tokens.txt`（防 OOV 静默丢词）；
     - 无重复词条。
2. **`PiperSynthesisPolicy`（纯函数 + 单测）**
   - Piper 会话：预下载章节上限 1、预合成并发 1、当前章 Piper cue lookahead 4；
   - 非 Piper：保持原配置不变。
3. **`PiperCacheKey`（纯函数 + 单测）**
   - Piper sourceKey 加入 `emotion` 与 `roleType`；
   - `PiperProsodyRenderer.VERSION` 升到 `piper-prosody-v2`，旧缓存自然失效。
4. **`PiperSynthesisGate`（纯逻辑 + 协程单测）**
   - `pauseReadAloud` 关闭闸门，`resumeReadAloud` / `play` / `playStop` / `onDestroy` 打开；
   - Piper 合成前 `awaitOpen()`，暂停期间零推理、零唤醒开销。
5. **`PiperProsodyRenderer.shapeClauseAudio`（+ 单测）**
   - 每子句边缘静音裁剪（阈值 0.006，保留 16ms padding）+ 8ms 线性淡入淡出；
   - `render` 与 `streamClauses` 共用，避免子句拼接爆音。
6. **`PiperEnginePool`**
   - 引擎构建加全局 `Mutex` 串行化（避免双模型同时初始化导致内存峰值）；
   - `trimIdle()` 的 `close()` 投递到 IO scope，不在调用线程（可能是主线程）释放原生资源。
7. **`HttpReadAloudService` 接入**
   - 预下载章数 / 并发 / 当前章 lookahead 使用 `PiperSynthesisPolicy`；
   - Piper 缓存命中判定统一为 `length > WAV_HEADER_SIZE`；
   - 其余 HTTP/系统/云端路径行为保持不变。

## 验证

```bash
.\gradlew.bat :app:compileAppDebugKotlin
.\gradlew.bat test
```
