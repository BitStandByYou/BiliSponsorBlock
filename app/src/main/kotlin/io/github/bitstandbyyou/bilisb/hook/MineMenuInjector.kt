package io.github.bitstandbyyou.bilisb.hook

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import io.github.bitstandbyyou.bilisb.host.HookProbe
import io.github.bitstandbyyou.bilisb.host.HookResolve
import io.github.bitstandbyyou.bilisb.host.HostTargets
import io.github.bitstandbyyou.bilisb.player.PlayerBridge
import io.github.bitstandbyyou.bilisb.settings.SponsorBlockSettingDialog
import io.github.bitstandbyyou.bilisb.util.info
import io.github.bitstandbyyou.bilisb.util.warn
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule

/**
 * 在B站"我的"页面菜单注入设置入口。
 *
 * 国内版宿主适配：
 *   - `MenuGroup` / `MenuGroup$Item` 类名与字段完整保留（`id/title/uri/icon/needLogin/redDot/localShow`），
 *     所以注入构造逻辑可以复用；
 *   - 「我的」页 adapter 的外层类被混淆成 `tv.danmaku.bili.ui.main2.mine.d`（Fragment 名保留），
 *     类名走 [HostTargets.MINE_ADAPTER_CLASSES] 候选；
 *   - adapter 本身不覆写 `notifyDataSetChanged`，现有实现命中的是 `RecyclerView.Adapter` 的基类方法，
 *     所以对所有 RecyclerView 生效、靠 [findListFieldByContent] 的字段内容过滤兜底。
 */
object MineMenuInjector {

    private const val SETTING_ID = 0x5B5B5B5BL
    private const val SETTING_URI = "bilisb://settings"
    private const val SETTING_TITLE = "哔哩哔哩空降助手"
    private val ROUTER_METHOD_NAMES = setOf("open", "handle", "route", "navigate", "dispatch")
    // 宿主“我的”页按钮图标链路实际接受远程图片 URL。
    private const val SETTING_ICON = "https://i0.hdslb.com/bfs/album/276769577d2a5db1d9f914364abad7c5253086f6.png"

    /** 内容精确绑定是否成功过:成功后其它行的 bind 不再走轮询兜底(入口已可用)。 */
    @Volatile
    private var directBindSucceeded: Boolean = false

    /** 已绑过点击的格子(弱引用),避免 ViewHolder 复用重复 setOnClickListener。 */
    private val boundCells: MutableMap<View, Boolean> =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<View, Boolean>())

    /** 我们自己装上去的监听器，用于和宿主后来覆盖的监听器做身份比对。 */
    private val ourListeners: MutableMap<View, View.OnClickListener> =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<View, View.OnClickListener>())

    /** 已挂过点击兜底的 holder 类（9.24 是 `h9f`）。 */
    private val rowClickHooked: MutableSet<String> =
        java.util.Collections.synchronizedSet(java.util.HashSet<String>())

    private fun attachClickListener(module: XposedModule, holder: Any, position: Int, adapter: Any) {
        val data = findListFieldByContent(adapter, HostTargets.MENU_GROUP_CLASS) ?: return
        if (data.isEmpty()) return

        val itemView = holderItemView(holder) ?: return

        // 9.24.0 路径：分组行里的内层菜单列表有自己的 adapter（`pix0`），
        // 由它按「本次绑定的 item.uri」精确决定绑谁——行 cell 会跨行复用，
        // 文本匹配会把「设置」行也绑上我们的点击。
        if (hookInnerRowAdapters(module, itemView)) return

        if (tryBindOurRow(module, itemView, position)) {
            directBindSucceeded = true
            return
        }
        boundCells.remove(itemView)
        // 内层列表可能还没 inflate：延后重试挂 adapter hook，再退回文本匹配兜底。
        val delays = longArrayOf(0L, 120L, 360L, 800L)
        delays.forEach { delay ->
            itemView.postDelayed({
                if (hookInnerRowAdapters(module, itemView)) {
                    directBindSucceeded = true
                    return@postDelayed
                }
                if (tryBindOurRow(module, itemView, position)) {
                    directBindSucceeded = true
                }
            }, delay)
        }
    }

    /**
     * 给分组行里的每个内层 RecyclerView 的 adapter 挂钩。
     * @return 是否至少挂上了一个（挂上就说明走精确路径，不再做文本匹配绑定）。
     */
    private fun hookInnerRowAdapters(module: XposedModule, root: View): Boolean {
        var hookedAny = false
        collectRecyclerViews(root).forEach { rv ->
            if (hookInnerRowAdapter(module, rv)) hookedAny = true
        }
        return hookedAny
    }

    private fun tryBindOurRow(module: XposedModule, root: View, position: Int): Boolean {
        if (findTitleView(root) != null) {
            bindSelfClick(module, root)
            HookProbe.first(module, "mineMenuDirectBind", 5) { "position=$position root=${root.javaClass.simpleName}" }
            return true
        }
        collectRecyclerViews(root).forEach { rv ->
            if (rv !is ViewGroup) return@forEach
            for (i in 0 until rv.childCount) {
                val child = rv.getChildAt(i)
                if (findTitleView(child) != null) {
                    bindSelfClick(module, child)
                    HookProbe.first(module, "mineMenuDirectBind", 5) { "position=$position innerChild=$i" }
                    return true
                }
            }
        }
        HookProbe.first(module, "mineMenuTexts", 3) { "pos=$position texts=${dumpTexts(root)}" }
        return false
    }

    private fun collectRecyclerViews(view: View, out: MutableList<View> = mutableListOf()): List<View> {
        if (isRecyclerView(view)) out.add(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) collectRecyclerViews(view.getChildAt(i), out)
        }
        return out
    }

    private fun dumpTexts(view: View, acc: MutableList<String> = mutableListOf()): String {
        if (view is TextView) {
            val t = view.text?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) acc.add(t.take(24))
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) dumpTexts(view.getChildAt(i), acc)
        }
        return acc.take(12).joinToString("|")
    }

    private fun holderItemView(holder: Any): View? {
        return try {
            val field = holder.javaClass.getDeclaredField("itemView").apply { isAccessible = true }
            field.get(holder) as? View
        } catch (e: Throwable) {
            try {
                holder.javaClass.getField("itemView").get(holder) as? View
            } catch (e2: Throwable) {
                null
            }
        }
    }

    private fun isOurTitle(text: CharSequence?): Boolean {
        val t = text?.toString()?.trim().orEmpty()
        if (t.isEmpty()) return false
        return t.equals(SETTING_TITLE, ignoreCase = true) ||
            t.contains("空降助手", ignoreCase = true) ||
            t.contains("BiliSponsorBlock", ignoreCase = true)
    }

    private fun findTitleView(view: View): TextView? {
        if (view is TextView && isOurTitle(view.text)) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findTitleView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun isRecyclerView(view: View): Boolean =
        view.javaClass.name.contains("RecyclerView")

    private fun cellOfTitle(title: View): View {
        var current: View = title
        var parent = title.parent as? ViewGroup
        while (parent != null && !isRecyclerView(parent)) {
            current = parent
            parent = parent.parent as? ViewGroup
        }
        return current
    }

    private fun showSettings(module: XposedModule, view: View) {
        module.info("[probe] mineRowClicked view=${view.javaClass.name} ctx=${view.context.javaClass.name}")
        try {
            val activity = PlayerBridge.activity(view)
            if (activity == null) {
                module.warn(
                    "[probe] mineDialogNoActivity: context=${view.context.javaClass.name} " +
                        "activity=${PlayerBridge.activity(view)?.javaClass?.name}",
                )
                return
            }
            SponsorBlockSettingDialog.show(activity)
            module.info("Showing 空降助手 settings dialog (direct bind)")
        } catch (t: Throwable) {
            // 绝不能静默吞:点击后没反应/闪退都要能从 logcat 里看到完整堆栈
            module.warn(
                "[probe] mineDialogFailed: ${t.javaClass.name}: ${t.message}\n" +
                    android.util.Log.getStackTraceString(t),
                t,
            )
        }
    }

    private fun bindSelfClick(module: XposedModule, root: View) {
        val title = findTitleView(root) ?: return
        val cell = cellOfTitle(title)
        bindOurCell(module, cell)
    }

    /**
     * 给「我们自己的那一行」绑点击。
     *
     * 只绑行容器（itemView）本身，不递归绑子 View：9.24.0 的行 holder 会在复用池里
     * 被别的行拿去用，递归绑过的子 View 会保留我们的监听器，点到「设置」也会弹出我们的
     * 弹窗。子 View 默认不可点，点标题仍会冒泡到行容器。
     */
    private fun bindOurCell(module: XposedModule, cell: View) {
        val listener = View.OnClickListener { showSettings(module, it) }
        cell.isClickable = true
        cell.setOnClickListener(listener)
        ourListeners[cell] = listener
        // 宿主在 holder 构造期才 setOnClickListener；这里绑完再 post 到下一帧复核一次，
        // 防止宿主在 bind 之后又把自己的监听装回去（那样点击就完全没反应）。
        cell.post {
            // 反射读不到（hidden API 限制）时不乱动，避免每帧重复绑。
            val current = currentClickListener(cell).getOrNull() ?: return@post
            if (current !== ourListeners[cell]) {
                module.info(
                    "[probe] mineRowRebind: listener replaced by host, re-binding cell=${cell.javaClass.name}",
                )
                bindOurCell(module, cell)
            }
        }
    }

    /** 读 View 当前安装的 OnClickListener（View 没有公开 getter，走 mListenerInfo）。 */
    private fun currentClickListener(view: View): Result<View.OnClickListener?> = runCatching {
        val infoField = android.view.View::class.java.getDeclaredField("mListenerInfo")
            .apply { isAccessible = true }
        val info = infoField.get(view) ?: return@runCatching null
        val listenerField = info.javaClass.getDeclaredField("mOnClickListener")
            .apply { isAccessible = true }
        listenerField.get(info) as? View.OnClickListener
    }

    /**
     * 行 holder 上的菜单项对象（9.24.0 是 `h9f.a`，类型 `MenuGroup$Item`）。
     * 拿不到就返回 null，调用方保持宿主原有行为。
     */
    private fun holderItemOf(holder: Any): Any? {
        // 注意：item 字段（`a`）声明在父类 `h9f` 上，行 holder 是 `qix0/tix0/six0/rix0`。
        // 只看 holder.javaClass.declaredFields 会永远找不到 → uri 匹配恒为 null →
        // 入口能显示（注入成功）但点击从来没绑上。必须沿父类链找。
        var clazz: Class<*>? = holder.javaClass
        while (clazz != null && clazz != Any::class.java) {
            for (field in clazz.declaredFields) {
                if (field.type.name != HostTargets.MENU_ITEM_CLASS) continue
                field.isAccessible = true
                return runCatching { field.get(holder) }.getOrNull()
            }
            clazz = clazz.superclass
        }
        return null
    }

    private fun titleOf(item: Any): String? = runCatching {
        item.javaClass.getDeclaredField("title").apply { isAccessible = true }.get(item) as? String
    }.getOrNull()

    private fun uriOf(item: Any): String? = runCatching {
        item.javaClass.getDeclaredField("uri").apply { isAccessible = true }.get(item) as? String
    }.getOrNull()

    /**
     * 把行容器的点击还给宿主（`h9f` 自己实现了 `View.OnClickListener`）。
     * 9.24.0 的 RecyclerView 会把我们那一行的 cell 复用给「设置」等其它行，
     * 不还原的话点别的行也会弹我们的设置窗。
     */
    private fun restoreHostClick(holder: Any, cell: View) {
        val hostListener = holder as? View.OnClickListener
        ourListeners.remove(cell)
        if (hostListener != null) cell.setOnClickListener(hostListener) else cell.setOnClickListener(null)
    }

    /**
     * 给「我的」页内层菜单 RecyclerView 的 adapter 挂钩，按绑定的 item 决定是否绑我们的点击。
     *
     * 9.24.0 的 adapter 是 `tv.danmaku.bili.ui.main2.mine.b`（外层分组列表），
     * 每个分组行里还有一层 `pix0`（子项列表）。子项行的 cell 会跨行复用，
     * 所以必须按「本次绑定的 item.uri」判断，而不能只看文本内容。
     * 同一个 adapter 类只挂一次。
     */
    private val innerAdapterHooked: MutableSet<String> =
        java.util.Collections.synchronizedSet(java.util.HashSet<String>())

    private fun hookInnerRowAdapter(module: XposedModule, rv: Any): Boolean {
        val adapter = runCatching {
            rv.javaClass.getMethod("getAdapter").invoke(rv)
        }.getOrNull() ?: return false
        val clazz = adapter.javaClass
        if (innerAdapterHooked.add(clazz.name)) {
            val onBind = clazz.declaredMethods.firstOrNull { method ->
                method.name == "onBindViewHolder" &&
                    method.parameterTypes.size == 2 &&
                    method.parameterTypes[1] == Int::class.javaPrimitiveType
            }?.apply { isAccessible = true } ?: run {
                HookProbe.miss(module, "mineRowBind", "${clazz.name}#onBindViewHolder not found")
                // 没挂上就从"已挂"表里撤掉，否则下次会误报成功、跳过文本匹配兜底
                innerAdapterHooked.remove(clazz.name)
                return false
            }

            runCatching {
                module.hook(onBind)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val result = chain.proceed()
                        runCatching {
                            val holder = chain.args[0]
                            val position = chain.args.getOrNull(1) as? Int ?: -1
                            applyRowBinding(module, holder, clazz.name, position)
                        }
                        result
                    }
                HookProbe.ok(module, "mineRowBind", "${clazz.name}#onBindViewHolder")
                module.info("Hooked inner mine row adapter ${clazz.name}")
            }.onFailure { throwable ->
                innerAdapterHooked.remove(clazz.name)
                module.warn("Failed to hook inner mine adapter: ${throwable.message}")
                return false
            }
        }

        // 关键：adapter hook 是「迟到的」——内层列表在我们挂 hook 之前可能已经完成首轮 bind
        // （甚至整屏都 bind 完了），之后不再 rebind，我们的 after 回调就不会来。
        // 所以挂完立刻把当前已挂在 RecyclerView 上的行扫一遍，补绑一次。
        applyExistingRows(module, rv, clazz.name)
        return innerAdapterHooked.contains(clazz.name)
    }

    /** 对 RecyclerView 当前已经 layout 出来的子行逐个执行绑定逻辑。 */
    private fun applyExistingRows(module: XposedModule, rv: Any, rowClassName: String) {
        val view = rv as? View ?: return
        if (view !is ViewGroup) return
        val getHolder = runCatching {
            rv.javaClass.getMethod("getChildViewHolder", View::class.java)
        }.getOrNull() ?: return
        for (i in 0 until view.childCount) {
            val child = view.getChildAt(i)
            val holder = runCatching { getHolder.invoke(rv, child) }.getOrNull() ?: continue
            val position = runCatching {
                rv.javaClass.getMethod("getChildAdapterPosition", View::class.java).invoke(rv, child) as? Int
            }.getOrNull() ?: -1
            applyRowBinding(module, holder, rowClassName, position, "existing")
        }
    }

    /**
     * 给行 holder 的 `onClick(View)` 挂兜底：命中我们的 uri 就打开设置弹窗。
     *
     * 宿主 `h9f` 在构造期把自己设为 OnClickListener，点击时走 `p8u0.c(item)`，
     * 对 `bilisb://settings` 什么也不做（所以「点了没反应」）。这里直接在它的
     * onClick 上补一次拦截，即使我们的 OnClickListener 因复用/覆盖没生效也能打开。
     */
    private fun hookRowClick(module: XposedModule, holder: Any) {
        // 取整条继承链上**最顶层**声明 onClick(View) 的类（9.24 是 `h9f`）：
        // 子类（tix0/six0）只做 super.onClick 调用，挂顶层可避免一次点击触发多次。
        val declaring = runCatching {
            var top: Class<*>? = holder.javaClass.getMethod("onClick", View::class.java).declaringClass
            while (top?.superclass != null && top.superclass != Any::class.java) {
                val superHas = runCatching {
                    top.superclass.getDeclaredMethod("onClick", View::class.java)
                }.getOrNull() != null
                if (!superHas) break
                top = top.superclass
            }
            top
        }.getOrNull() ?: return
        if (!rowClickHooked.add(declaring.name)) return
        val method = runCatching {
            declaring.getDeclaredMethod("onClick", View::class.java).apply { isAccessible = true }
        }.getOrNull() ?: run {
            rowClickHooked.remove(declaring.name)
            return
        }
        runCatching {
            module.hook(method)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    runCatching {
                        val clicked = chain.getThisObject() ?: return@runCatching
                        val item = holderItemOf(clicked) ?: return@runCatching
                        if (uriOf(item) == SETTING_URI) {
                            val view = chain.args.getOrNull(0) as? View ?: return@runCatching
                            HookProbe.first(module, "mineRowClickFallback", 5) {
                                "via=${declaring.name}.onClick uri=${uriOf(item)}"
                            }
                            showSettings(module, view)
                        }
                    }
                    result
                }
            HookProbe.ok(module, "mineRowClickHook", "${declaring.name}#onClick")
            module.info("Hooked row onClick fallback ${declaring.name}")
        }.onFailure { throwable ->
            rowClickHooked.remove(declaring.name)
            module.warn("Failed to hook row onClick: ${throwable.message}")
        }
    }

    /**
     * 一次绑定的统一处理：命中我们的 uri 就绑自己的点击，否则把点击还给宿主。
     * 并打印 uri / title / position，便于回传日志确认注入项的真实字段值。
     */
    private fun applyRowBinding(
        module: XposedModule,
        holder: Any,
        rowClassName: String,
        position: Int,
        source: String = "bind",
    ) {
        val cell = holderItemView(holder) ?: run {
            HookProbe.first(module, "mineRowNoCell", 3) { "row=$rowClassName" }
            return
        }
        val item = holderItemOf(holder)
        val uri = item?.let { uriOf(it) }
        val title = item?.let { titleOf(it) }
        HookProbe.first(module, "mineRowSeen", 40) {
            "row=$rowClassName pos=$position src=$source item=${item != null} " +
                "uri=$uri title=$title holder=${holder.javaClass.name}"
        }
        // 兜底：即使点击监听没绑上（被宿主覆盖 / 子 View 拦截），宿主自己处理点击时
        // 也会走 holder 的 onClick(View)；在那里再拦一次 uri，确保点击一定打开设置。
        hookRowClick(module, holder)

        if (uri == SETTING_URI || (uri == null && findTitleView(cell) != null)) {
            bindOurCell(module, cell)
            HookProbe.first(module, "mineRowBound", 8) {
                "row=$rowClassName pos=$position src=$source uri=$uri title=$title " +
                    "match=${if (uri == SETTING_URI) "uri" else "title-fallback"} cell=${cell.javaClass.name}"
            }
        } else {
            // 非我们的行：把监听还原成宿主自己的（holder 实现了 OnClickListener），
            // 否则 cell 复用后点「设置」也会弹我们的弹窗。
            restoreHostClick(holder, cell)
        }
    }

    fun install(module: XposedModule, classLoader: ClassLoader) {
        try {
            val menuGroupClass = HookResolve.findClass(classLoader, listOf(HostTargets.MENU_GROUP_CLASS))
            val menuItemClass = HookResolve.findClass(classLoader, listOf(HostTargets.MENU_ITEM_CLASS))

            if (menuGroupClass == null || menuItemClass == null) {
                HookProbe.miss(module, "mineMenuModel", "MenuGroup/Item not found")
                module.warn("MenuGroup or Item class not found, skip mine menu injection")
                return
            }

            hookMineAdapter(module, classLoader, menuItemClass)

            // Hook URI路由器拦截点击
            hookUriRouter(module, classLoader)

            module.info("MineMenuInjector installed")
        } catch (e: Throwable) {
            HookProbe.miss(module, "mineMenuInstall", "${e.javaClass.name}: ${e.message}")
            module.warn("Failed to install MineMenuInjector: ${e.javaClass.name}: ${e.message}\n${android.util.Log.getStackTraceString(e)}")
        }
    }

    private fun findClass(classLoader: ClassLoader, name: String): Class<*>? {
        return HookResolve.findClass(classLoader, listOf(name))
    }

    private fun hookMineAdapter(module: XposedModule, classLoader: ClassLoader, menuItemClass: Class<*>) {
        // 9.12.0 / 9.14.0 的 adapter 外层类均为 tv.danmaku.bili.ui.main2.mine.d（真名候选优先，
        // 宿主后续改版重排时由 DexKit 结构查询兜底，见 ResolvedTargets）
        val adapterClass = HookResolve.findClass(
            classLoader,
            io.github.bitstandbyyou.bilisb.host.ResolvedTargets.effectiveMineAdapterClasses,
        )
        if (adapterClass == null) {
            HookProbe.miss(module, "mineAdapter", io.github.bitstandbyyou.bilisb.host.ResolvedTargets.effectiveMineAdapterClasses.joinToString())
            module.warn("mine adapter not found")
            return
        }

        // notifyDataSetChanged 由 RecyclerView.Adapter 基类声明（子类不覆写），getMethod 能取到
        val notifyMethod = try {
            adapterClass.getMethod("notifyDataSetChanged")
        } catch (e: Throwable) {
            HookProbe.miss(module, "mineAdapterNotify", "${adapterClass.name}: ${e.message}")
            null
        }

        if (notifyMethod != null) {
            module.hook(notifyMethod)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    try {
                        val adapter = chain.getThisObject()
                        injectSettingItemIfMineAdapter(module, adapter, menuItemClass)
                    } catch (e: Throwable) {
                        // 本仓库方针:异常必须留日志,裸吞导致过无法排查的现场
                        module.warn("injectSettingItem failed: ${e.javaClass.name}: ${e.message}")
                    }
                    chain.proceed()
                }
            HookProbe.ok(module, "mineAdapterNotify", "${adapterClass.name} (via ${notifyMethod.declaringClass.name})")
            module.info("Hooked notifyDataSetChanged for mine adapter ${adapterClass.name}")
        }

        // Hook adapter 的 onBindViewHolder 添加点击监听
        hookAdapterClickListener(module, adapterClass)
    }

    private fun hookAdapterClickListener(module: XposedModule, adapterClass: Class<*>) {
        // 不按名字加载 `androidx.recyclerview.widget.RecyclerView$ViewHolder`
        // （真机上 Class.forName 取不到，导致点击绑定 MISS），
        // 直接按「方法名 + 2 个参数 + 第二参数是 int」定位，第一参数类型就是 ViewHolder。
        val onBindMethod = adapterClass.declaredMethods.firstOrNull { method ->
            method.name == "onBindViewHolder" &&
                method.parameterTypes.size == 2 &&
                method.parameterTypes[1] == Int::class.javaPrimitiveType
        }?.apply { isAccessible = true } ?: run {
            HookProbe.miss(module, "mineAdapterBind", "${adapterClass.name}#onBindViewHolder not found")
            module.warn("onBindViewHolder not found")
            return
        }

        module.hook(onBindMethod)
            .setPriority(XposedInterface.PRIORITY_DEFAULT)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val result = chain.proceed()

                try {
                    val holder = chain.args[0]
                    val position = chain.args[1] as Int
                    attachClickListener(module, holder, position, chain.getThisObject())
                } catch (e: Throwable) {
                    module.warn("Failed to attach click listener: ${e.message}")
                }

                result
            }

        module.info("Hooked ${adapterClass.name}.onBindViewHolder")
        HookProbe.ok(module, "mineAdapterBind", "${adapterClass.name}#onBindViewHolder")
    }

    private fun injectSettingItemIfMineAdapter(module: XposedModule, adapter: Any, menuItemClass: Class<*>) {
        // 直接按内容定位 List<MenuGroup> 字段，避免“第一个 List 字段”假设在改版后选错。
        val data = findListFieldByContent(adapter, HostTargets.MENU_GROUP_CLASS) ?: return
        if (data.isEmpty()) return

        // 记录adapter类名用于后续hook点击
        HookProbe.first(module, "mineAdapterFound", 3) { adapter.javaClass.name }

        // 注入设置项(injectSettingItem 内部按 uri 幂等,已存在直接返回)。
        //
        // 注意:这里**不能**按「adapter + 列表实例(+尺寸)」缓存注入状态 ——
        // 宿主会异步刷新「我的」页远程配置,把同一个列表实例 clear+重填(尺寸可能都不变),
        // 我们注入的条目会被冲掉;缓存版会导致入口从此消失(2026-09-19 真机回归复现)。
        // 每次 notify 都走一遍存在性检查,是已知最低成本的正确实现。
        injectSettingItem(module, data, menuItemClass)
    }

    /**
     * 在 adapter 的所有 List 字段里，挑出元素类型为 [expectedClassName] 的那一个。
     *
     * **不使用「第一个非空 List」兜底**，避免在无关 adapter 上注入菜单项导致重复或错位；
     * 而真正的「我的」页 adapter（`tv.danmaku.bili.ui.main2.mine.d`）本身就能按内容命中，
     * 所以这里只认内容匹配，匹配不到就放弃（探针记录适配器类名，便于宿主改版后补候选）。
     */
    private fun findListFieldByContent(adapter: Any, expectedClassName: String): MutableList<Any>? {
        for (field in adapter.javaClass.declaredFields) {
            if (!List::class.java.isAssignableFrom(field.type)) continue
            field.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val list = field.get(adapter) as? MutableList<Any> ?: continue
            val first = list.firstOrNull() ?: continue
            if (first.javaClass.name == expectedClassName) return list
        }
        return null
    }

    private fun injectSettingItem(module: XposedModule, data: MutableList<Any>, menuItemClass: Class<*>) {
        // 检查是否已存在设置项
        for (group in data) {
            val itemListField = try {
                group.javaClass.getDeclaredField("itemList").apply { isAccessible = true }
            } catch (e: Throwable) {
                continue
            }

            @Suppress("UNCHECKED_CAST")
            val itemList = itemListField.get(group) as? MutableList<Any> ?: continue

            for (item in itemList) {
                val uriField = try {
                    item.javaClass.getDeclaredField("uri").apply { isAccessible = true }
                } catch (e: Throwable) {
                    continue
                }

                if (uriField.get(item) == SETTING_URI) {
                    return // 已存在
                }
            }
        }

        // 在最后一个group插入设置项
        val lastGroup = data.lastOrNull() ?: return
        val itemListField = try {
            lastGroup.javaClass.getDeclaredField("itemList").apply { isAccessible = true }
        } catch (e: Throwable) {
            return
        }

        @Suppress("UNCHECKED_CAST")
        val itemList = itemListField.get(lastGroup) as? MutableList<Any> ?: return

        val settingItem = createSettingItem(module, menuItemClass) ?: return

        // 查找"设置"项的位置，插入在它前面
        var insertIndex = itemList.size
        for (i in itemList.indices) {
            val item = itemList[i]
            val titleField = try {
                item.javaClass.getDeclaredField("title").apply { isAccessible = true }
            } catch (e: Throwable) {
                continue
            }

            val title = titleField.get(item) as? String
            if (title == "设置" || title?.contains("设置") == true) {
                insertIndex = i
                break
            }
        }

        itemList.add(insertIndex, settingItem)
        module.info("Injected 空降助手 setting item at position $insertIndex")
    }

    private fun createSettingItem(module: XposedModule, menuItemClass: Class<*>): Any? {
        return try {
            val item = menuItemClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

            // 设置字段
            setField(item, "id", SETTING_ID)
            setField(item, "title", SETTING_TITLE)
            setField(item, "uri", SETTING_URI)
            setField(item, "icon", SETTING_ICON)
            setField(item, "needLogin", 0)
            setField(item, "redDot", 0)
            setField(item, "localShow", true)
            // 9.24.0 的组 holder（rlo1.p0）过滤子项的条件是
            // `item.localShow && (!this.x || item.visible == 1)`，uploader 组（x=true）还要求
            // visible == 1。只设 localShow 时，注入项在那种分组里会被整条过滤掉。
            setField(item, "visible", 1)

            item
        } catch (e: Throwable) {
            module.warn("Failed to create setting item: ${e.message}")
            null
        }
    }

    private fun setField(obj: Any, fieldName: String, value: Any?) {
        try {
            val field = obj.javaClass.getDeclaredField(fieldName)
            field.isAccessible = true
            // 按字段实际类型转换:宿主 id 字段多为 int 而我们的 SETTING_ID 是 Long,
            // 直接 set 会因类型不匹配失败,构造出全默认值的菜单项且查不出原因
            when {
                field.type == Int::class.javaPrimitiveType && value is Long -> field.setInt(obj, value.toInt())
                field.type == Int::class.javaPrimitiveType && value is Int -> field.setInt(obj, value)
                field.type == Long::class.javaPrimitiveType && value is Int -> field.setLong(obj, value.toLong())
                field.type == Boolean::class.javaPrimitiveType && value is Boolean -> field.setBoolean(obj, value)
                else -> field.set(obj, value)
            }
        } catch (e: Throwable) {
            // 字段不存在或类型仍不匹配:留日志便于宿主改版后排查
            android.util.Log.w("MineMenuInjector", "setField $fieldName failed: ${e.javaClass.name}: ${e.message}")
        }
    }
    private fun extractRoutedUri(args: List<Any?>?): String {
        if (args.isNullOrEmpty()) return ""
        for (arg in args) {
            when (arg) {
                is Uri -> return arg.toString()
                is String -> if (arg.contains("bilisb://")) return arg
                is Intent -> {
                    val data = arg.dataString
                    if (!data.isNullOrEmpty()) return data
                }
            }
        }
        return args.firstOrNull()?.toString().orEmpty()
    }

    private fun hookUriRouter(module: XposedModule, classLoader: ClassLoader) {
        // Hook B站的URI路由器，拦截 bilisb://settings
        // 路由相关类名可能被混淆；按候选尝试，命中情况由探针记录（见 ROADMAP M8）。
        var hooked = 0

        for (className in HostTargets.ROUTER_CLASSES) {
            val routerClass = findClass(classLoader, className) ?: continue

            val methods = routerClass.declaredMethods.filter { method ->
                val params = method.parameterTypes
                if (params.isEmpty()) return@filter false
                val first = params[0].name
                val name = method.name.lowercase()
                first.endsWith("Uri") || first.endsWith("Intent") || first == "java.lang.String" ||
                    name.contains("uri") || name.contains("route") || name.contains("open") ||
                    name.contains("handle") || name.contains("jump") || name.contains("navigate")
            }

            for (method in methods) {
                try {
                    module.hook(method)
                        .setPriority(XposedInterface.PRIORITY_HIGHEST)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val uri = extractRoutedUri(chain.args)
                            if (uri.startsWith(SETTING_URI) || uri.contains(SETTING_URI)) {
                                val context = chain.args.firstNotNullOfOrNull { arg ->
                                    when (arg) {
                                        is Activity -> arg
                                        is android.content.Context -> PlayerBridge.activity(arg)
                                        is View -> PlayerBridge.activity(arg)
                                        else -> null
                                    }
                                } ?: (chain.getThisObject() as? Activity)
                                    ?: chain.getThisObject()?.let { PlayerBridge.activity(it) }
                                if (context != null) {
                                    SponsorBlockSettingDialog.show(context)
                                    module.info("Intercepted $SETTING_URI via ${method.name}")
                                    val rt = method.returnType
                                    return@intercept when {
                                        rt == Void.TYPE || rt == Void::class.java -> null
                                        rt == java.lang.Boolean.TYPE || rt == Boolean::class.java -> true
                                        else -> chain.proceed()
                                    }
                                }
                            }
                            chain.proceed()
                        }
                    hooked++
                    module.info("Hooked URI router: ${className}.${method.name}")
                } catch (e: Throwable) {
                    // 继续尝试其他方法
                }
            }
        }

        if (hooked > 0) {
            HookProbe.ok(module, "uriRouter", "$hooked methods")
        } else {
            HookProbe.miss(module, "uriRouter", HostTargets.ROUTER_CLASSES.joinToString())
        }
    }
}
