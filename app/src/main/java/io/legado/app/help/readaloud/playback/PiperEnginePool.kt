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
     * [block] 声明为 suspend：流式合成需要在子句之间检查协程取消。
     */
    suspend fun <T> withEngine(
        context: Context,
        key: String,
        block: suspend (PiperEngine) -> T,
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
