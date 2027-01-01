package io.legado.app.help.readaloud.playback

import android.content.Context
import android.os.Build
import com.k2fsa.sherpa.onnx.GeneratedAudio
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsMatchaModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import io.legado.app.constant.AppLog

/**
 * Piper (sherpa-onnx VITS/Matcha) 中文推理引擎。
 * 通过 sherpa-onnx Kotlin API 执行，输出 float32 PCM。
 */
class PiperEngine(context: Context, private val modelKey: String) {

    private val appContext = context.applicationContext
    private val tts: OfflineTts

    @Volatile
    private var englishDictionaryChecked = false

    /** 实际生效的 ORT provider（优先 NNAPI，其次 XNNPACK，最后 CPU）。 */
    val providerUsed: String

    init {
        val assetManager = appContext.assets
        val assetModelDir = "piper/$modelKey"
        // 直接从 assets 加载（sherpa-android 官方标准做法）。
        // 避免把 espeak-ng-data 这种大目录树提取到内部存储后再从文件加载时出现的读取/路径问题。
        val assetNames = assetManager.list(assetModelDir).orEmpty()
        // Matcha 目录含两个 onnx（声学模型 + 声码器），其余家族只有一个
        val onnxNames = assetNames.filter { it.endsWith(".onnx", ignoreCase = true) }
        val onnxName = onnxNames.firstOrNull()
            ?: throw IllegalArgumentException("Piper 模型缺失: $modelKey")
        val tokensPath = "$assetModelDir/tokens.txt"
        val espeakPath = "piper/${PiperModelManager.ESPEAK_DATA}"
        // 多音字词表以独立 asset 提供（piper_lexicon/<model>.txt），存在时优先使用。
        // 当前内容与模型自带的 lexicon.txt 完全一致（SHA256 相同），留在 APK 的作用是：
        // 以后要改多音字词条时，不必重建 235MB 的模型包也能随 APK 发布。
        // assetManager 模式只接受 asset 相对路径，传绝对路径会原生崩溃。
        val patchedLexiconPath = "piper_lexicon/$modelKey.txt"
        val hasPatchedLexicon = runCatching {
            assetManager.list("piper_lexicon")?.any { it.equals("$modelKey.txt", ignoreCase = true) } == true
        }.getOrDefault(false)
        val lexiconPath = if (hasPatchedLexicon) patchedLexiconPath else "$assetModelDir/lexicon.txt"

        // 文本规范化规则（数字/日期/电话读法）：使用官方 TTS 引擎 demo 的做法——
        // 在 assetManager 模式下传 **asset 相对路径**（原生层经 AAssetManager 读取）。
        // 注意：绝对文件路径在此模式下会打开失败并导致不可捕获的原生崩溃（历史踩坑）。
        val ruleFsts = listOf("date.fst", "phone.fst", "number.fst")
            .mapNotNull { name ->
                assetNames.firstOrNull { it.equals(name, ignoreCase = true) }
            }
            .joinToString(",") { "$assetModelDir/$it" }

        // espeak 数据目录 / jieba 词典目录都在 assets 里。AssetManager.list 对不存在的目录返回空数组，
        // 不是 null；只有确认非空才传路径，避免原生层拿到坏路径（历史踩坑：SIGABRT）。
        val hasEspeak = runCatching {
            assetManager.list(espeakPath)?.isNotEmpty() == true
        }.getOrDefault(false)
        val dictPath = "$assetModelDir/dict"
        val hasDict = runCatching {
            assetManager.list(dictPath)?.isNotEmpty() == true
        }.getOrDefault(false)

        val kind = PiperModelManager.kindOf(modelKey)
        val numThreads = PiperModelManager.numThreadsOf(modelKey)
        val modelConfigFactory: (String) -> OfflineTtsModelConfig = when (kind) {
            PiperModelManager.ModelKind.MATCHA -> {
                val acousticName = onnxNames.firstOrNull { !it.contains("vocoder", true) && !it.contains("vocos", true) }
                    ?: onnxName
                val vocoderName = onnxNames.firstOrNull { it != acousticName }
                val preflight = "kind=matcha acoustic=$acousticName vocoder=$vocoderName lexicon=$lexiconPath ruleFsts=$ruleFsts"
                AppLog.put("PiperEngine preflight $preflight")
                val matcha = OfflineTtsMatchaModelConfig(
                    acousticModel = "$assetModelDir/$acousticName",
                    vocoder = vocoderName?.let { "$assetModelDir/$it" }.orEmpty(),
                    lexicon = lexiconPath,
                    tokens = tokensPath,
                )
                val factory = { provider: String ->
                    OfflineTtsModelConfig(matcha = matcha, numThreads = numThreads, debug = false, provider = provider)
                }
                factory
            }

            PiperModelManager.ModelKind.VITS_ESPEAK -> {
                val onnxPath = "$assetModelDir/$onnxName"
                val hasLexicon = hasPatchedLexicon ||
                    assetNames.any { it.equals("lexicon.txt", ignoreCase = true) }
                AppLog.put(
                    "PiperEngine preflight kind=vits onnx=$onnxPath hasLexicon=$hasLexicon " +
                        "hasEspeak=$hasEspeak hasDict=$hasDict lexicon=$lexiconPath ruleFsts=$ruleFsts"
                )
                // 有 lexicon 时也保留 dataDir：中文词条命中 lexicon，英文/生僻字由 espeak 兜住
                // （sherpa 的 PiperPhonemizeLexicon：Use espeak-ng to handle the OOV）。
                // 只传 lexicon 会让英文变成静音，因为模型 lexicon 里没有任何 ASCII 词条。
                val vits = if (hasLexicon) {
                    OfflineTtsVitsModelConfig(
                        model = onnxPath,
                        lexicon = lexiconPath,
                        tokens = tokensPath,
                        dataDir = if (hasEspeak) espeakPath else "",
                        dictDir = if (hasDict) dictPath else "",
                    )
                } else {
                    OfflineTtsVitsModelConfig(
                        model = onnxPath,
                        tokens = tokensPath,
                        dataDir = if (hasEspeak) espeakPath else "",
                    )
                }
                val factory = { provider: String ->
                    OfflineTtsModelConfig(
                        vits = vits,
                        numThreads = numThreads,
                        debug = false,
                        provider = provider,
                    )
                }
                factory
            }
        }
        val preflight = "kind=$kind model=$modelKey"

        // provider 选择：优先 NNAPI（GPU/DSP/NPU），其次 XNNPACK（CPU 优化），最后 CPU。
        // NNAPI 在部分设备上初始化会原生崩溃（Java try/catch 拦不住），这里用 SharedPreferences 做崩溃自愈：
        // 尝试前写 last_attempt_<model>，成功后清除；下次发现标记仍在 ⇒ 上次是原生崩溃 ⇒ 禁用该 provider。
        // 标记按【模型】隔离：chaowen 在 NNAPI 崩过，不应牵连 baker 继续用 NNAPI。
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // 旧版本用的是全局 key（bad_<provider> / last_attempt），会跨模型串味，迁移时直接清掉。
        runCatching {
            val legacy = prefs.all.keys.filter {
                it == "last_attempt" ||
                    it == "bad_nnapi" || it == "bad_xnnpack" || it == "bad_cpu"
            }
            if (legacy.isNotEmpty()) {
                val editor = prefs.edit()
                legacy.forEach { editor.remove(it) }
                editor.commit()
            }
        }
        val attemptKey = "last_attempt_$modelKey"
        fun badKey(provider: String) = "bad_${modelKey}_$provider"

        val lastAttempt = prefs.getString(attemptKey, null)
        if (lastAttempt != null) {
            prefs.edit().putBoolean(badKey(lastAttempt), true).remove(attemptKey).commit()
            AppLog.put("PiperEngine 检测到 provider=$lastAttempt 上次原生崩溃，已禁用 model=$modelKey")
        }
        val isEmulator = Build.FINGERPRINT.contains("generic", true) ||
            Build.MODEL.contains("Emulator", true) ||
            Build.MODEL.contains("Android SDK", true)
        // NNAPI（GPU）默认关闭：部分设备初始化即原生崩溃。用户可在播放器里显式开启。
        val nnapiEnabled = isNnapiEnabled(appContext)
        if (!nnapiEnabled) {
            AppLog.put("PiperEngine NNAPI(GPU) 未启用，跳过（可在播放器 GPU 加速开关中开启）")
        }
        val badProviders = PiperProviderPolicy.ALL
            .filter { prefs.getBoolean(badKey(it), false) }
            .toSet()
        val candidates = PiperProviderPolicy.candidates(nnapiEnabled, isEmulator, badProviders)

        val failures = mutableListOf<String>()
        var usedProvider = "cpu"
        val ttsInstance = run {
            for (provider in candidates) {
                try {
                    prefs.edit().putString(attemptKey, provider).commit()
                    val config = OfflineTtsConfig(
                        model = modelConfigFactory(provider),
                        ruleFsts = ruleFsts,
                        maxNumSentences = 1,
                    )
                    AppLog.put("PiperEngine init 尝试 provider=$provider model=$modelKey")
                    val tt = OfflineTts(assetManager = assetManager, config = config)
                    prefs.edit().remove(attemptKey).commit()
                    usedProvider = provider
                    return@run tt
                } catch (e: Throwable) {
                    prefs.edit().remove(attemptKey).commit()
                    val detail = "provider=$provider: ${e.message}\n${e.stackTraceToString().take(2000)}"
                    failures.add(detail)
                    AppLog.put("PiperEngine $detail", e)
                }
            }
            null
        }
        val ok = ttsInstance ?: run {
            val detail = if (candidates.isEmpty()) {
                "所有推理后端均被崩溃自愈禁用（${PiperProviderPolicy.ALL.joinToString()}）。" +
                    "在播放器-音色面板把 GPU 加速开关切换一次即可清除标记并重新探测。"
            } else {
                failures.joinToString("\n")
            }
            val diagPath = writeDiag(appContext, preflight, detail)
            val firstLine = failures.firstOrNull()
                ?.lineSequence()
                ?.firstOrNull()
                ?.take(120)
                ?: "所有后端已被禁用"
            val msg = "Piper 初始化失败[$preflight] $firstLine 详情见 $diagPath"
            AppLog.put(msg, toast = true)
            throw IllegalArgumentException(msg)
        }
        tts = ok
        providerUsed = usedProvider
        lastProviderUsed = usedProvider
        AppLog.put("PiperEngine init ok provider=$providerUsed sampleRate=${tts.sampleRate()}")
    }

    private fun writeDiag(context: Context, preflight: String, detail: String): String {
        return runCatching {
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            val file = File(dir, "piper_diag.txt")
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            file.writeText("时间: $time\npreflight: $preflight\n\n=== 初始化失败详情 ===\n$detail\n")
            file.absolutePath
        }.getOrDefault("写入诊断文件失败")
    }

    private fun prepareText(text: String): String {
        ensureEnglishDictionary()
        val normalized = PiperTextNormalizer.normalize(text)
        val sanitized = PiperTextNormalizer.sanitize(normalized)
        if (sanitized.removed.isNotEmpty()) {
            AppLog.put("PiperEngine 丢弃不支持字符: ${sanitized.removed.take(50)}")
        }
        return PiperTextNormalizer.fixPolyphones(sanitized.text)
    }

    private fun ensureEnglishDictionary() {
        if (englishDictionaryChecked) return
        synchronized(this) {
            if (englishDictionaryChecked) return
            englishDictionaryChecked = true
            EnglishReadingDictionary.ensureLoaded {
                appContext.assets.open(ENGLISH_DICTIONARY_ASSET)
            }.onFailure {
                AppLog.put("PiperEngine 英文词典加载失败，回退逐字母朗读: ${it.localizedMessage}", it)
            }
        }
    }

    /** 合成文本为 float32 samples（22050Hz），失败返回空。 */
    fun synthesize(text: String, speed: Float): FloatArray = runCatching {
        val speechText = prepareText(text)
        val audio: GeneratedAudio = tts.generate(
            text = speechText,
            sid = 0,
            speed = speed.coerceIn(0.5f, 2.0f),
        )
        audio.samples
    }.getOrElse {
        AppLog.put("PiperEngine synthesize failed: ${it.localizedMessage}", it)
        FloatArray(0)
    }

    /**
     * 流式合成，逐块回调 PCM（float32）。
     * 回调返回 1 继续，0 中止并返回已生成部分（JNI 语义，已实测）。
     */
    internal fun synthesizeWithCallback(
        text: String,
        speed: Float,
        onChunk: (FloatArray) -> Int,
    ): FloatArray = runCatching {
        val speechText = prepareText(text)
        tts.generateWithCallback(
            speechText, 0, speed.coerceIn(0.5f, 2.0f), onChunk,
        ).samples
    }.getOrElse {
        AppLog.put("PiperEngine synthesizeWithCallback failed: ${it.localizedMessage}", it)
        FloatArray(0)
    }

    fun sampleRate(): Int = runCatching { tts.sampleRate() }.getOrDefault(22050)

    fun close() {
        runCatching { tts.free() }
    }

    companion object {
        private const val PREFS_NAME = "piper_tts_providers"
        private const val ENGLISH_DICTIONARY_ASSET = "piper_english/readings.tsv"

        /** 最近一次成功创建引擎所用的 provider（nnapi/xnnpack/cpu），供 UI 展示。 */
        @Volatile
        var lastProviderUsed: String? = null

        fun isNnapiEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean("nnapi_enabled", false)

        /**
         * 开关 NNAPI(GPU)。
         *
         * 这个开关同时是"重新探测推理后端"的唯一入口：切换（开或关）都会清空所有模型的
         * 崩溃标记与 last_attempt，允许再次尝试；若设备仍会原生崩溃，下次启动会被自愈机制再次禁用。
         * 已加载的引擎不关闭（关闭可能与正在进行的合成冲突），provider 变更在下次加载生效。
         */
        fun setNnapiEnabled(context: Context, enabled: Boolean) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val editor = prefs.edit().putBoolean("nnapi_enabled", enabled)
            prefs.all.keys
                .filter { it.startsWith("bad_") || it.startsWith("last_attempt") }
                .forEach { editor.remove(it) }
            editor.commit()
            PiperEnginePool.invalidate()
        }
    }
}
