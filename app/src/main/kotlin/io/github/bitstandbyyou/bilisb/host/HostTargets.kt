package io.github.bitstandbyyou.bilisb.host

/**
 * 国内版 `tv.danmaku.bili` 9.12.0 / 9.14.0 的类名与方法候选清单。
 *
 * 国内版 9.12.0 的播放器栈**大量保留真名**（`PlayerProgressObserver`、`VideoDirectorObserver`、`PlayerContainer`、
 * `MenuGroup` 等），所以这里以真名为主，仅对确实被混淆的短名（如 `seek.v3.g`、`mine.d`）保留候选。
 *
 * 候选按顺序取第一个存在的实现，命中/缺失由 [HookProbe] 记录。
 * 依据：对已安装宿主 `base.apk` 的静态分析（dexdump + jadx）。
 */
object HostTargets {
    /** 目标宿主包名（哔哩哔哩国内版）。 */
    const val HOST_PACKAGE = "tv.danmaku.bili"

    /** 宿主数据目录候选（写 JSON 镜像 / 统计文件）。 */
    val HOST_DATA_DIRS = listOf(
        "/data/data/$HOST_PACKAGE",
        "/data/user/0/$HOST_PACKAGE",
    )

    /** 宿主非主进程（命中即跳过 Hook）。 */
    val HOST_SUB_PROCESSES = listOf(
        ":web", ":download", ":pushservice", ":ijkservice", ":widgetProvider",
        ":dd_update", ":heap_analysis", ":safemode",
        ":sandboxed_process0", ":sandboxed_process1", ":sandboxed_process2",
        ":sandboxed_process3", ":sandboxed_process4",
    )

    // ---------------------------------------------------------------- 进度 / 时长

    /** 进度文本控件：进度回调、`setText` 时间扣减的落点。 */
    val PROGRESS_TEXT_WIDGET_CLASSES = listOf(
        "com.bilibili.playerbizcommonv2.widget.base.PlayerProgressTextWidget",
        "com.bilibili.app.gemini.player.widget.progress.GeminiProgressTextWidget",
        "com.bilibili.playerbizcommon.widget.control.PlayerProgressTextWidget",
    )

    /** 竖屏 Story 播放器的独立进度条，不走普通 PlayerProgressTextWidget。 */
    const val STORY_SEEK_BAR_CLASS = "com.bilibili.video.story.view.StorySeekBar"
    const val STORY_SEEK_BAR_CONTROLLER_TYPE = "com.bilibili.video.story.action.j"
    val STORY_SEEK_BAR_CONTROLLER_METHODS = listOf("c0")
    val STORY_PROGRESS_OBSERVER_CLASSES = listOf("com.bilibili.video.story.view.StorySeekBar\$f")
    const val STORY_PROGRESS_OBSERVER_METHOD = "onPlayerProgressChange"
    val STORY_PLAYER_METHODS = listOf("getPlayer")
    val STORY_CURRENT_PLAYABLE_METHODS = listOf("getCurrentPlayableParam", "getCurrentPlayableParams")

    /**
     * 进度回调候选（int,int）。9.12.0 实测：`PlayerProgressTextWidget implements
     * PlayerProgressObserver`，回调方法为 `onPlayerProgressChange(int position, int duration)`。
     * 其余为旧版兜底。
     */
    val PROGRESS_CALLBACK_INT_METHODS = listOf(
        "onPlayerProgressChange",
        "updateTime",
    )

    /**
     * 进度回调候选（long,long）：仅探针用，不喂 controller。
     * 9.12.0 未确认存在；保留以防某些 widget 用 long 形态。
     */
    val PROGRESS_CALLBACK_LONG_METHODS = listOf("j0", "k0")

    // ---------------------------------------------------------------- 播放器容器

    /**
     * 容器注入入口：widget 实现 `IControlWidget`，其 `bindPlayerContainer(PlayerContainer)`
     * 在拿到播放器容器时被调用（9.12.0 实测：`PlayerSeekWidget3` / `PlayerProgressTextWidget`
     * 都实现该接口）。
     */
    val CONTAINER_BINDING_CLASSES = listOf(
        "com.bilibili.playerbizcommonv2.widget.seek.v3.PlayerSeekWidget3",
        "com.bilibili.playerbizcommonv2.widget.base.PlayerProgressTextWidget",
        "com.bilibili.playerbizcommon.widget.control.PlayerProgressTextWidget",
    )
    const val BIND_CONTAINER_METHOD = "bindPlayerContainer"

    /** 9.12.0 容器类型 `tv.danmaku.biliplayerv2.PlayerContainer`。 */
    const val CONTAINER_INTERFACE = "tv.danmaku.biliplayerv2.PlayerContainer"

    /** 从容器取 Android Context：9.12.0 是 `getContext()`。 */
    val CONTAINER_CONTEXT_METHODS = listOf("getContext", "t")

    /**
     * widget 的「从窗口分离」回调 —— 作为**播放器离开**的信号。
     * 退出播放页/全屏切换时会触发，用于清理静音与手动跳过按钮。
     */
    const val WIDGET_DETACH_METHOD = "onDetachedFromWindow"

    // ---------------------------------------------------------------- 播放器 core

    /** 从 widget/容器取 core 服务。9.12.0 实测保留 `getPlayerCoreService()`。 */
    const val GET_CORE_METHOD = "getPlayerCoreService"

    /** core 服务接口名（9.12.0：`tv.danmaku.biliplayerv2.service.IPlayerCoreService`）。 */
    const val CORE_SERVICE_TYPE = "tv.danmaku.biliplayerv2.service.IPlayerCoreService"

    /**
     * 平滑 seek：9.12.0 是 `seekTo(int, boolean)`（`seekTo(int)` 等价于 `seekTo(pos,false)`）。
     */
    val SEEK_SMOOTH_METHODS = listOf("seekTo")

    /** 只有位置参数的 seek（兜底）。 */
    val SEEK_PLAIN_METHODS = listOf("seekTo")

    val GET_DURATION_METHODS = listOf("getDuration", "getRealDuration")
    val GET_POSITION_METHODS = listOf("getCurrentPosition", "getRealCurrentPosition")

    // ---------------------------------------------------------------- 视频信息（aid/cid）

    /** 三类信息流进入视频页共用的播放路由（9.12.0 真机验证）。 */
    const val VIDEO_DETAIL_ROUTE_SCHEME = "bilibili"
    const val VIDEO_DETAIL_ROUTE_HOST = "united_video"
    const val VIDEO_DETAIL_ACTIVITY = "com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity"

    /** 9.12.0 首页 Pegasus 推荐流 Adapter 与模型绑定方法。 */
    const val RECOMMENDATION_CARD_ADAPTER_CLASS = "com.bilibili.pegasus.vm.o"
    const val RECOMMENDATION_CARD_BIND_METHOD = "onBindViewHolder"
    const val RECOMMENDATION_FEED_FRAGMENT = "com.bilibili.pegasus.PegasusFragment"

    /** 播放页「更多视频」相关推荐组件。新旧版本的 ViewBinding 混淆名不同，均保留。 */
    const val RELATED_AV_CARD_COMPONENT_CLASS =
        "com.bilibili.ship.theseus.united.page.intro.module.relate.av.RelateAvComponent"
    const val RELATED_AV_CARD_BIND_METHOD = "c"
    const val RELATED_AV_CARD_BINDING_CLASS = "Iy0.m0"
    val RELATED_AV_CARD_BINDING_CLASSES = listOf(RELATED_AV_CARD_BINDING_CLASS, "Oy0.k0")
    const val RELATED_CARD_MODEL_CLASS = "com.bilibili.ship.theseus.united.page.intro.module.relate.B0"
    val RELATED_CARD_MODEL_CLASSES = listOf(
        RELATED_CARD_MODEL_CLASS,
        "com.bilibili.ship.theseus.united.page.intro.module.relate.A0",
    )
    const val RELATED_CARD_BASIC_INFO_CLASS = "com.bilibili.ship.theseus.united.page.intro.module.relate.C0"
    val RELATED_CARD_BASIC_INFO_CLASSES = listOf(
        RELATED_CARD_BASIC_INFO_CLASS,
        "com.bilibili.ship.theseus.united.page.intro.module.relate.B0",
    )

    /** UP 主投稿视频卡片绑定点：旧版是 holder，新版由 AuthorSpaceVideoListFragment 的 Adapter 绑定。 */
    val AUTHOR_VIDEO_CARD_HOLDER_CLASSES = listOf(
        "com.bilibili.app.authorspace.ui.pages.AuthorSpaceVideoListFragment\$e",
        "Yg.n",
    )
    const val AUTHOR_SPACE_ACTIVITY_CLASS = "com.bilibili.app.authorspace.ui.AuthorSpaceActivity"
    const val AUTHOR_SPACE_VIDEO_MODEL_CLASS = "com.bilibili.app.authorspace.api.BiliSpaceVideo"

    /** 动态视频卡片绑定点：9.14.0 为 playable.x#v0(pS.G,eS.h,service.X,List)，旧版候选保留。 */
    val DYNAMIC_VIDEO_CARD_HOLDER_CLASSES = listOf(
        "com.bilibili.bplus.followinglist.module.item.playable.x",
        "com.bilibili.bplus.followinglist.module.item.playable.z",
    )
    val DYNAMIC_VIDEO_BIND_METHOD_SHAPES = listOf(
        "v0" to listOf(
            "pS.G",
            "eS.h",
            "com.bilibili.bplus.followinglist.service.X",
            "java.util.List",
        ),
        "y0" to listOf(
            "tS.U2",
            "com.bilibili.bplus.followinglist.module.item.playable.e",
            "com.bilibili.bplus.followinglist.service.Z",
            "java.util.List",
        ),
    )
    val DYNAMIC_VIDEO_MODEL_CLASSES = listOf("pS.U2", "tS.U2")
    val DYNAMIC_VIDEO_MODEL_AID_FIELDS = listOf("pS.U2" to "m", "tS.U2" to "j")
    val DYNAMIC_POST_MODEL_TYPE_PAIRS = listOf("pS.G" to "pS.H", "tS.G" to "tS.H")
    const val DYNAMIC_POST_MODEL_BASE_CLASS = "pS.G"
    const val DYNAMIC_POST_MODEL_ROOT_CLASS = "pS.H"
    const val DYNAMIC_POST_MODEL_ROOT_METHOD = "M"
    const val DYNAMIC_POST_MODEL_ID_METHOD = "a"
    const val DYNAMIC_MODULE_LIST_ADAPTER_CLASS = "ZR.a"
    const val DYNAMIC_MODULE_LIST_FIELD = "e"
    const val DYNAMIC_MODULE_LIST_UPDATE_METHOD = "m0"
    val DYNAMIC_MODULE_LIST_ADAPTER_SHAPES = listOf(
        Triple(DYNAMIC_MODULE_LIST_ADAPTER_CLASS, DYNAMIC_MODULE_LIST_FIELD, DYNAMIC_MODULE_LIST_UPDATE_METHOD),
        Triple("dS.a", "d", DYNAMIC_MODULE_LIST_UPDATE_METHOD),
    )

    /** 新版 UP 主空间 H5 页面与归档游标接口。 */
    const val LOCAL_AUTHOR_SPACE_ACTIVITY_CLASS = "com.bilibili.app.authorspace.local.LocalAuthorSpaceActivity"
    const val HILO_CLIENT_CLASS = "com.bilibili.common.hilowebview.client.HiloClient"
    /** HiloWebView 内部 WebView 字段：9.14.0 为 b；旧版候选 a 保留。 */
    val HILO_WEBVIEW_INNER_VIEW_FIELDS = listOf("b", "a")
    const val AUTHOR_SPACE_ARCHIVE_API_PATH = "/x/v2/space/archive/cursor"

    /** director 服务实现类（类名未被混淆）。 */
    val DIRECTOR_SERVICE_CLASSES = listOf(
        "tv.danmaku.biliplayerimpl.videodirector.PlayDirectorServiceV3",
        "tv.danmaku.biliplayerimpl.videodirector.VideosPlayDirectorService",
    )

    /** 注册/注销观察者：9.12.0 实测为 `addVideoDirectorObserver` / `removeVideoDirectorObserver`。 */
    val DIRECTOR_ADD_OBSERVER_METHODS = listOf("addVideoDirectorObserver")
    val DIRECTOR_REMOVE_OBSERVER_METHODS = listOf("removeVideoDirectorObserver")

    /** 9.12.0 观察者接口（未混淆）：`tv.danmaku.biliplayerv2.service.VideoDirectorObserver`。 */
    const val DIRECTOR_OBSERVER_INTERFACE = "tv.danmaku.biliplayerv2.service.VideoDirectorObserver"

    /** 从 director 服务取当前播放条目：`getCurrentPlayableParams()` → `Video$PlayableParams`。 */
    const val DIRECTOR_CURRENT_VIDEO_METHOD = "getCurrentPlayableParams"

    /** 从 widget 取 director 服务的方法候选（9.12.0 未确认，主路径走观察者注册）。 */
    val DIRECTOR_GET_SERVICE_METHODS = listOf(
        "getPlayDirectorServiceV3",
        "getPlayDirectorServiceV2",
        "getPlayDirectorService",
        "getPlayDirector",
    )

    /** `Video$PlayableParams` → `getDanmakuResolveParams()` → `Video$DanmakuResolveParams`。 */
    const val VIDEO_INTERFACE = "tv.danmaku.biliplayerv2.service.Video\$PlayableParams"
    const val VIDEO_PARAMS_CLASS = "tv.danmaku.biliplayerv2.service.Video\$DanmakuResolveParams"
    const val VIDEO_PARAMS_ACCESSOR = "getDanmakuResolveParams"

    /** `DanmakuResolveParams`：`a:J`=avid、`b:J`=cid，另有 `getAvid()` / `getCid()`。 */
    const val VIDEO_PARAMS_AID_FIELD = "a"
    const val VIDEO_PARAMS_CID_FIELD = "b"

    // ---------------------------------------------------------------- 进度条标记

    /**
     * 覆写 `draw(Canvas)` 的进度条绘制候选（按优先级）：
     *   g = 实色矩形轨道层（Drawable，9.12/9.14 首选）；
     *   f = SeekBar 本体（9.12/9.14 备选）；
     *   ii22 = 9.24.0 的 SeekBar 基类（`PlayerSeekWidget3` / `MallPlayerSeekWidget3` 都继承它），
     *          9.24 已删除 `seek.v3.g/f`，标记只能挂在它声明的 `draw(Canvas)` 上。
     * 9.24.0 实测：`seek.v3` 包下不再有任何 `Drawable` 覆写 `draw(Canvas)`。
     */
    val SEEK_TRACK_CLASSES = listOf(
        "com.bilibili.playerbizcommonv2.widget.seek.v3.g",
        "com.bilibili.playerbizcommonv2.widget.seek.v3.f",
        "ii22",
    )
    const val DRAW_METHOD = "draw"

    // ---------------------------------------------------------------- 「我的」页入口

    /**
     * 「我的」页 adapter 候选（按优先级）。
     *
     * 9.12/9.14：`tv.danmaku.bili.ui.main2.mine.d` 是 adapter 外层类。
     * 9.24.0：`mine.d` 被复用成合成 lambda（`extends Object`，只有 `invoke`），
     * 真正的 adapter 变成 `tv.danmaku.bili.ui.main2.mine.b`
     * （`extends RecyclerView.Adapter`，持有 `a: List<MenuGroup>`）。
     * 因为旧名字仍然存在、`findClass` 会命中错误类，所以 [DexKitResolver] 的
     * 存在性判定改为「候选必须是 Adapter 且带 List 字段」，不再只看类是否存在。
     */
    val MINE_ADAPTER_CLASSES = listOf(
        "tv.danmaku.bili.ui.main2.mine.b",
        "tv.danmaku.bili.ui.main2.mine.d",
    )

    /** 菜单数据模型（9.12.0 完整保留）。 */
    const val MENU_GROUP_CLASS = "com.bilibili.lib.homepage.mine.MenuGroup"
    const val MENU_ITEM_CLASS = "com.bilibili.lib.homepage.mine.MenuGroup\$Item"

    /**
     * 点击链路拦截候选。
     *
     * 说明：9.12.0 上「我的」页入口采用**直接给注入行绑点击监听**（见 MineMenuInjector 的
     * direct bind 路径），不依赖宿主 URI 路由，因此这里只留少量候选做兜底。
     */
    val ROUTER_CLASSES = listOf(
        "tv.danmaku.bili.ui.intent.IntentHandlerActivity",
    )
}
