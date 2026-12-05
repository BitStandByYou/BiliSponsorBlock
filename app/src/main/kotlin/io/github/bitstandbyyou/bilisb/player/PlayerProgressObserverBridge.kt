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
 * 向播放器 core 直接注册模块自己的进度观察者。
 *
 * ## 为什么不能只挂控件回调
 *
 * 宿主的进度广播由 `PlayerTimer`（`es1.d`）驱动：它每秒从 core 读一次
 * `getCurrentPosition()` / `getDuration()`，再遍历进度观察者表逐个调用
 * `PlayerProgressObserver#onPlayerProgressChange(int,int)`；**表为空时计时器就会停**。
 *
 * 控制栏的 `PlayerProgressTextWidget` 是在自己的 `bindToView` 协程里把自己注册进这张表的。
 * 控制栏隐藏 / 控件尚未绑定时，这张表可能没有观察者，模块就收不到进度 —— 表现正是
 * 「不点播放器（不显示控件）就不跳过」。
 *
 * 这里改为在绑定播放器时用 `IPlayerCoreService#registerPlayerProgressObserver` 注册一个
 * 模块自己的代理：
 *
 * - 观察者表里始终有我们这一项，`PlayerTimer` 不会因控制栏隐藏而停表；
 * - 进度回调不再依赖控件是否可见；
 * - core 换实例（全屏切换 / 重进播放页）时重新注册，注销旧代理。
 *
 * 控件回调仍然保留（见 `BiliSponsorBlockHooks#hookProgressCallback`），两者互为兜底；
 * `SponsorBlockController#onProgress` 的跳过记录本身按片段去重，重复回调不会重复 seek。
 */
object PlayerProgressObserverBridge {
    /** 宿主进度观察者接口（未混淆，9.12.0 / 9.14.0 均存在）。 */
    private const val OBSERVER_INTERFACE = "tv.danmaku.biliplayerv2.service.PlayerProgressObserver"

    private const val REGISTER_METHOD = "registerPlayerProgressObserver"
    private const val UNREGISTER_METHOD = "unregisterPlayerProgressObserver"
    private const val CALLBACK_METHOD = "onPlayerProgressChange"

    /** 每个 context 一份注册记录。代理本身必须强引用：宿主表里存的是弱引用。 */
    private data class Registration(
        val contextHash: Int,
        val core: WeakReference<Any>,
        val observer: Any,
        val registeredAtMs: Long,
    )

    private val byContext = ConcurrentHashMap<Int, Registration>()

    /**
     * 为 [contextHash] 对应的播放器注册进度观察者。
     *
     * 同一个 core 实例重复调用只注册一次；core 变了（全屏切换重建）会先注销旧代理。
     *
     * @return true 表示本次新注册成功
     */
    fun register(
        module: XposedModule,
        contextHash: Int,
        core: Any,
        onProgress: (contextHash: Int, positionMs: Long, durationMs: Long) -> Unit,
    ): Boolean {
        if (contextHash == 0) return false
        val existing = byContext[contextHash]
        if (existing != null && existing.core.get() === core) return false

        // core 换了：先把旧代理从旧 core 上摘掉，避免旧计时器继续回调错位数据。
        if (existing != null) unregister(module, contextHash)

        val observerInterface = runCatching {
            Class.forName(OBSERVER_INTERFACE, false, core.javaClass.classLoader)
        }.getOrNull() ?: run {
            HookProbe.miss(module, "coreProgressObserver", "$OBSERVER_INTERFACE not found")
            return false
        }

        val observer = runCatching {
            Proxy.newProxyInstance(
                observerInterface.classLoader,
                arrayOf(observerInterface),
                ProgressHandler(module, contextHash, onProgress),
            )
        }.getOrNull() ?: run {
            HookProbe.miss(module, "coreProgressObserver", "proxy creation failed")
            return false
        }

        val registerMethod = HookResolve.forTarget(core, listOf(REGISTER_METHOD), observerInterface)
            ?: run {
                HookProbe.miss(module, "coreProgressObserver", "$REGISTER_METHOD not found on ${core.javaClass.name}")
                return false
            }

        val ok = runCatching {
            registerMethod.invoke(core, observer)
            true
        }.getOrElse {
            module.info("core progress observer register failed: ${it.javaClass.simpleName}: ${it.message}")
            false
        }
        if (!ok) {
            HookProbe.miss(module, "coreProgressObserver", "invoke $REGISTER_METHOD failed")
            return false
        }

        byContext[contextHash] = Registration(
            contextHash = contextHash,
            core = WeakReference(core),
            observer = observer,
            registeredAtMs = android.os.SystemClock.uptimeMillis(),
        )
        HookProbe.ok(module, "coreProgressObserver", "${core.javaClass.name}#$REGISTER_METHOD")
        module.info("core progress observer registered context=$contextHash")
        return true
    }

    /** 注销某个 context 的进度观察者（播放器离开 / 延迟清理时调用）。 */
    fun unregister(module: XposedModule, contextHash: Int) {
        if (contextHash == 0) return
        val registration = byContext.remove(contextHash) ?: return
        val core = registration.core.get() ?: return
        val observerInterface = registration.observer.javaClass.interfaces.firstOrNull() ?: return
        val unregisterMethod = HookResolve.forTarget(core, listOf(UNREGISTER_METHOD), observerInterface)
            ?: return
        runCatching { unregisterMethod.invoke(core, registration.observer) }
            .onFailure {
                module.info("core progress observer unregister failed: ${it.javaClass.simpleName}: ${it.message}")
            }
    }

    /** 宿主回调代理：只处理进度回调，其余方法一律安全返回。 */
    private class ProgressHandler(
        private val module: XposedModule,
        private val contextHash: Int,
        private val onProgress: (contextHash: Int, positionMs: Long, durationMs: Long) -> Unit,
    ) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any>?): Any? {
            // 宿主可能拿代理做 toString / equals / hashCode（集合去重），不能被我们抛异常。
            if (method.declaringClass == Any::class.java) {
                return when (method.name) {
                    "toString" -> "BiliSponsorBlockProgressObserverProxy(context=$contextHash)"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> null
                }
            }
            if (method.name != CALLBACK_METHOD) return null

            return try {
                // 平台类型实参可能为 null，显式判空后再取 Number（不要在 lambda 里用非空形参）。
                val first = args?.getOrNull(0)
                val second = args?.getOrNull(1)
                val positionMs = (first as? Number)?.toLong()
                val durationMs = (second as? Number)?.toLong()
                if (positionMs != null && durationMs != null) {
                    // 只在前几次留探针:确认 core 链路在控制栏隐藏时也能拿到进度,
                    // 正常播放时不必每秒刷日志。
                    HookProbe.first(module, "coreProgressTick:$contextHash", 2) {
                        "position=$positionMs duration=$durationMs"
                    }
                    onProgress(contextHash, positionMs, durationMs)
                }
                null
            } catch (t: Throwable) {
                // 这是宿主主动调用的代理对象，任何异常都会顺着宿主回调栈抛出去。
                module.info("core progress callback error: ${t.javaClass.name}: ${t.message}")
                null
            }
        }
    }
}
