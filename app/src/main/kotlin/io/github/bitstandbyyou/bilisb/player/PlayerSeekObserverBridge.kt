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

// 宿主每次 seek 都会同步回调 onSeekStart；模块自己的 seek 由 PlayerActions.isSelfSeek() 过滤。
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

    // 宿主观察者表里存的是弱引用，代理必须在这里保持强引用
    private val byContext = ConcurrentHashMap<Int, Registration>()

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

    fun isRegistered(contextHash: Int): Boolean = contextHash != 0 && byContext.containsKey(contextHash)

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
