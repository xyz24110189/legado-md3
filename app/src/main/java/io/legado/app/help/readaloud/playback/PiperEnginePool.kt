package io.legado.app.help.readaloud.playback

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import io.legado.app.constant.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 进程级 Piper 引擎池。
 *
 * - 引擎按 modelKey 缓存于伴生单例，存活期与应用进程一致：朗读服务销毁重建不再重复加载模型。
 * - 同一引擎上的推理严格串行（[TrackedEngine.inferenceLock]）：sherpa 的 `OfflineTts` 单实例不可重入，
 *   而引擎是跨 Service 复用的，"谁在合成"不能只由 Service 侧的信号量保证。
 * - 内存治理：普通设备最多缓存 2 个；低内存设备 1 个。超限只淘汰空闲引擎（refCount == 0），
 *   系统内存紧张（[ComponentCallbacks2.onTrimMemory]）时清空所有空闲引擎。
 * - 初始化失败进入 60s 冷却，避免一次瞬时失败（OOM 等）让模型在整个进程生命周期内不可用。
 * - 锁只保护 map / 计数；引擎构造（数秒）在锁外进行。
 */
object PiperEnginePool {

    private const val MAX_CACHED_DEFAULT = 2
    private const val MAX_CACHED_LOW_RAM = 1

    /** 初始化失败后的重试冷却。 */
    private const val RETRY_AFTER_NANOS = 60_000_000_000L

    private val lock = Any()
    /** 引擎构造全局串行：避免两个模型同时初始化导致内存峰值。 */
    private val initMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engines = LinkedHashMap<String, TrackedEngine>()
    private val initErrors = mutableMapOf<String, InitError>()
    private val loading = mutableMapOf<String, Deferred<Result<PiperEngine>>>()

    private var maxCached = MAX_CACHED_DEFAULT
    private var tuned = false
    private var trimCallbackRegistered = false

    private class TrackedEngine(
        val engine: PiperEngine,
        var refCount: Int = 0,
        var lastUsedAt: Long = 0L,
    ) {
        /** sherpa 的 OfflineTts 单实例不可重入（非线程安全）。 */
        val inferenceLock = Mutex()
    }

    private class InitError(val atNanos: Long)

    private object TrimCallback : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) trimIdle()
        }

        override fun onLowMemory() = trimIdle()

        override fun onConfigurationChanged(newConfig: Configuration) = Unit
    }

    /**
     * 借出引擎执行 [block]，结束后释放引用计数并触发空闲淘汰。
     * 初始化失败或仍在失败冷却期内返回 null（不抛异常）。
     * [block] 声明为 suspend：流式合成需要在子句之间检查协程取消。
     * 注意：不要在 [block] 内对同一个 key 再次调用 [withEngine]（会自锁）。
     */
    suspend fun <T> withEngine(
        context: Context,
        key: String,
        block: suspend (PiperEngine) -> T,
    ): T? {
        val tracked = acquire(context.applicationContext, key) ?: return null
        return try {
            tracked.inferenceLock.withLock { block(tracked.engine) }
        } finally {
            release(key)
        }
    }

    private suspend fun acquire(context: Context, key: String): TrackedEngine? {
        tuneOnce(context)
        val inFlight = synchronized(lock) {
            engines[key]?.let {
                it.refCount++
                it.lastUsedAt = now()
                return it
            }
            initErrors[key]?.let { error ->
                if (now() - error.atNanos < RETRY_AFTER_NANOS) return null
                initErrors.remove(key)
            }
            loading[key] ?: scope.async {
                initMutex.withLock { runCatching { PiperEngine(context, key) } }
            }.also { loading[key] = it }
        }
        val result = inFlight.await()
        return synchronized(lock) {
            loading.remove(key)
            result.fold(
                onSuccess = { built ->
                    val tracked = engines.getOrPut(key) { TrackedEngine(built) }
                    if (tracked.engine !== built) {
                        // 并发只会有一次构建；防御性回收重复实例。
                        runCatching { built.close() }
                    }
                    tracked.refCount++
                    tracked.lastUsedAt = now()
                    tracked
                },
                onFailure = {
                    val message = it.message ?: it.localizedMessage ?: "unknown"
                    initErrors[key] = InitError(now())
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
            EngineEvictionPolicy.keysToEvict(snapshots, maxCached)
                .mapNotNull { engines.remove(it) }
        }
        // 关闭放在锁外，避免 free() 阻塞其它线程的 map 操作。
        victims.forEach { runCatching { it.engine.close() } }
    }

    /** 立即释放所有空闲引擎（系统内存紧张时调用；使用中的引擎绝不会被关闭）。 */
    fun trimIdle() {
        val victims = synchronized(lock) {
            engines.filterValues { it.refCount == 0 }
                .keys
                .toList()
                .mapNotNull { engines.remove(it) }
        }
        if (victims.isEmpty()) return
        // close() 会释放原生内存，可能阻塞；投递到 IO，避免在回调线程（可能是主线程）同步执行。
        scope.launch {
            victims.forEach { runCatching { it.engine.close() } }
        }
    }

    /** 后台预热指定模型的引擎，供选择模型时提前调用。 */
    suspend fun prewarm(context: Context, key: String) {
        withContext(Dispatchers.IO) {
            runCatching { withEngine(context, key) { } }
                .onFailure { AppLog.put("PiperEnginePool 预热失败($key): ${it.localizedMessage}", it) }
        }
    }

    /**
     * 清除初始化失败冷却（例如用户重新开启 GPU 加速后需要重新探测）。
     *
     * 已成功加载的引擎保持不动：关闭它们可能与正在进行的合成冲突（原生层 use-after-free），
     * 因此 provider 变更对已加载模型只在进程重启后生效。
     */
    fun invalidate(key: String? = null) {
        synchronized(lock) {
            if (key == null) initErrors.clear() else initErrors.remove(key)
        }
    }

    private fun tuneOnce(context: Context) {
        if (tuned && trimCallbackRegistered) return
        synchronized(lock) {
            if (!tuned) {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                maxCached = if (am?.isLowRamDevice == true) MAX_CACHED_LOW_RAM else MAX_CACHED_DEFAULT
                tuned = true
            }
            if (!trimCallbackRegistered) {
                context.registerComponentCallbacks(TrimCallback)
                trimCallbackRegistered = true
            }
        }
    }

    private fun now(): Long = System.nanoTime()
}
