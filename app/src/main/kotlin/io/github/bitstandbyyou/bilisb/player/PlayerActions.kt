package io.github.bitstandbyyou.bilisb.player

import io.github.bitstandbyyou.bilisb.host.HookResolve
import io.github.bitstandbyyou.bilisb.host.HostTargets
import io.github.bitstandbyyou.bilisb.util.info
import io.github.libxposed.api.XposedModule

/**
 * 播放器 core 操作（seek / 时长 / 位置）的反射封装。
 *
 * core 方法通过 [HostTargets] 中的候选名解析；优先使用平滑 seek，找不到时回退到普通 seek。
 */
object PlayerActions {
    /**
     * 当前线程正在执行模块自己发起的 seek（自动跳过）。
     *
     * 宿主的 `PlayerSeekObserver#onSeekStart` 是同步回调，靠这个标记把模块的 seek
     * 与用户手动拖动区分开 —— 否则每次自动跳过都会被当成「手动 seek」，
     * 进而误触发「手动拉回后不重复跳过」的抑制。
     */
    private val selfSeek = ThreadLocal.withInitial { false }

    fun isSelfSeek(): Boolean = selfSeek.get()

    fun seekTo(module: XposedModule, core: Any, positionMs: Long): Boolean {
        selfSeek.set(true)
        try {
            return seekInternal(module, core, positionMs)
        } finally {
            selfSeek.set(false)
        }
    }

    private fun seekInternal(module: XposedModule, core: Any, positionMs: Long): Boolean {
        val smoothMethod = HookResolve.forTarget(
            core,
            HostTargets.SEEK_SMOOTH_METHODS,
            Integer.TYPE,
            java.lang.Boolean.TYPE,
        )
        if (smoothMethod != null) {
            return runCatching { smoothMethod.invoke(core, positionMs.toInt(), true); true }
                .onFailure { module.info("seekTo(${smoothMethod.name}) failed: ${it.javaClass.name}: ${it.message}") }
                .getOrDefault(false)
        }

        val plainMethod = HookResolve.forTarget(
            core,
            HostTargets.SEEK_PLAIN_METHODS,
            Integer.TYPE,
        )
        if (plainMethod != null) {
            return runCatching { plainMethod.invoke(core, positionMs.toInt()); true }
                .onFailure { module.info("seekTo(${plainMethod.name}) failed: ${it.javaClass.name}: ${it.message}") }
                .getOrDefault(false)
        }

        module.info("seekTo unresolved on ${core.javaClass.name}")
        return false
    }

    /** 反射 `IPlayerCoreService#getCurrentPosition()`,返回当前播放位置(ms)。 */
    fun currentPositionMs(module: XposedModule, core: Any): Long? {
        return invokeLongNoArg(module, core, HostTargets.GET_POSITION_METHODS)
    }

    /** 反射 `IPlayerCoreService#getDuration()`,返回视频总时长(ms)。 */
    fun durationMs(module: XposedModule, core: Any): Long? {
        return invokeLongNoArg(module, core, HostTargets.GET_DURATION_METHODS)
    }

    private fun invokeLongNoArg(module: XposedModule, target: Any, methodNames: List<String>): Long? {
        val method = HookResolve.forTarget(target, methodNames) ?: run {
            module.info("${methodNames.first()} unresolved on ${target.javaClass.name}")
            return null
        }
        return runCatching { (method.invoke(target) as? Number)?.toLong() }
            .onFailure { module.info("${method.name} failed: ${it.javaClass.name}: ${it.message}") }
            .getOrNull()
    }
}
