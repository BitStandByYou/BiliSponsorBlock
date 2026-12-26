package io.github.bitstandbyyou.bilisb.player

import io.github.bitstandbyyou.bilisb.host.HookProbe
import io.github.bitstandbyyou.bilisb.host.HookResolve
import io.github.bitstandbyyou.bilisb.util.info
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/**
 * 向播放器 core 注册模块自己的 seek 观察者（用于识别「用户手动拖动进度条」）。
 *
 * 宿主每次 seek（控件拖动松手、手势横滑、以及本模块自动跳过）都会同步回调
 * `PlayerSeekObserver#onSeekStart(target)`。模块自己发起的 seek 会先置
 * [PlayerActions.isSelfSeek] 标记，在回调里被过滤掉；剩下的就是用户侧发起的 seek，
 * 用落点位置判断是否落进某个片段，交给 controller 决定是否抑制本次自动跳过。
 *
 * 代理必须强引用：宿主观察者表存的是弱引用/集合项，被回收就再也收不到回调。
 */
object PlayerSeekObserverBridge {
    private const val OBSERVER_INTERFACE = "tv.danmaku.biliplayerv2.service.PlayerSeekObserver"
    private const val REGISTER_METHOD = "registerSeekObserver"
    private const val UNREGISTER_METHOD = "unregisterSeekObserver"
    private const val CALLBACK_START = "onSeekStart"

    private data class Registration(
        val contextHash: Int,
        val core: WeakReference<Any>,
        val observer: Any,
    )

    private val byContext = ConcurrentHashMap<Int, Registration>()

    /**
     * 为 [contextHash] 对应的播放器注册 seek 观察者。
     * 同一个 core 实例重复调用只注册一次；core 换了会先注销旧代理。
     */
    fun register(
        module: XposedModule,
        contextHash: Int,
        core: Any,
        onUserSeek: (contextHash: Int, positionMs: Long) -> Unit,
    ): Boolean {
        if (contextHash == 0) return false
        val existing = byContext[contextHash]
        if (existing != null && existing.core.get() === core) return false
        if (existing != null) unregister(module, contextHash)

        val observerInterface = runCatching {
            Class.forName(OBSERVER_INTERFACE, false, core.javaClass.classLoader)
        }.getOrNull() ?: run {
            HookProbe.miss(module, "coreSeekObserver", "$OBSERVER_INTERFACE not found")
            return false
        }

        val observer = runCatching {
            Proxy.newProxyInstance(
                observerInterface.classLoader,
                arrayOf(observerInterface),
                SeekHandler(module, contextHash, onUserSeek),
            )
        }.getOrNull() ?: run {
            HookProbe.miss(module, "coreSeekObserver", "proxy creation failed")
            return false
        }

        val registerMethod = HookResolve.forTarget(core, listOf(REGISTER_METHOD), observerInterface)
            ?: run {
                HookProbe.miss(module, "coreSeekObserver", "$REGISTER_METHOD not found on ${core.javaClass.name}")
                return false
            }

        val ok = runCatching {
            registerMethod.invoke(core, observer)
            true
        }.getOrElse {
            module.info("core seek observer register failed: ${it.javaClass.simpleName}: ${it.message}")
            false
        }
        if (!ok) {
            HookProbe.miss(module, "coreSeekObserver", "invoke $REGISTER_METHOD failed")
            return false
        }

        byContext[contextHash] = Registration(contextHash, WeakReference(core), observer)
        HookProbe.ok(module, "coreSeekObserver", "${core.javaClass.name}#$REGISTER_METHOD")
        return true
    }

    /** 该 context 是否已经挂上 seek 观察者（主路径可用时不需要进度跳变兜底）。 */
    fun isRegistered(contextHash: Int): Boolean = contextHash != 0 && byContext.containsKey(contextHash)

    /** 注销某个 context 的 seek 观察者（播放器离开 / 延迟清理时调用）。 */
    fun unregister(module: XposedModule, contextHash: Int) {
        if (contextHash == 0) return
        val registration = byContext.remove(contextHash) ?: return
        val core = registration.core.get() ?: return
        val observerInterface = registration.observer.javaClass.interfaces.firstOrNull() ?: return
        val unregisterMethod = HookResolve.forTarget(core, listOf(UNREGISTER_METHOD), observerInterface)
            ?: return
        runCatching { unregisterMethod.invoke(core, registration.observer) }
            .onFailure {
                module.info("core seek observer unregister failed: ${it.javaClass.simpleName}: ${it.message}")
            }
    }

    private class SeekHandler(
        private val module: XposedModule,
        private val contextHash: Int,
        private val onUserSeek: (contextHash: Int, positionMs: Long) -> Unit,
    ) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any>?): Any? {
            if (method.declaringClass == Any::class.java) {
                return when (method.name) {
                    "toString" -> "BiliSponsorBlockSeekObserverProxy(context=$contextHash)"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> null
                }
            }
            if (method.name != CALLBACK_START) return null
            return try {
                // 模块自己的自动跳过 seek 被标记为 selfSeek，不能当成用户手动拖动。
                if (PlayerActions.isSelfSeek()) return null
                val positionMs = (args?.getOrNull(0) as? Number)?.toLong() ?: return null
                HookProbe.first(module, "userSeek:$contextHash", 6) {
                    "${method.name} position=$positionMs"
                }
                onUserSeek(contextHash, positionMs)
                null
            } catch (t: Throwable) {
                module.info("seek observer callback error: ${t.javaClass.name}: ${t.message}")
                null
            }
        }
    }
}
