package io.github.bitstandbyyou.bilisb.settings

import android.content.Context
import android.net.Uri
import io.github.bitstandbyyou.bilisb.host.HostTargets
import io.github.bitstandbyyou.bilisb.util.info
import io.github.bitstandbyyou.bilisb.util.warn
import io.github.libxposed.api.XposedModule

/**
 * 模块 Hook 端的配置读取器。
 *
 * LSPosed 模块的 Hook 代码运行在目标 App(见 [HostTargets.HOST_PACKAGE])进程里,
 * 无法直接访问模块 APK 的 SharedPreferences(应用沙箱隔离)。
 *
 * 解决方案:模块 APK 声明了一个 exported=true 的 SettingsProvider(ContentProvider),
 * Hook 端通过 ContentResolver.call() 跨进程 IPC 读取设置。
 * 底层走 Binder,不需要特殊权限。
 */
object ModuleSettings {
    /**
     * 进程内缓存。命中后不再进行任何 IPC / 文件读取;设置变化由调用方显式调用 [reload] 清缓存,
     * 因此 [load] 的返回值在同一进程里是稳定的 —— 调用方可以放心长期持有。
     */
    @Volatile
    private var cached: SettingsSnapshot? = null

    /**
     * 加载设置。来源顺序:**IPC 权威,文件兜底**:
     *   1) ContentProvider IPC —— 权威存储(模块 App 的 SharedPreferences),设置改动即时生效;
     *   2) JSON 镜像文件 —— 模块 App 进程已退出 / provider 被系统拦截时的兜底副本;
     *   3) 默认值。
     *
     * 缓存语义:首次成功后写入进程内 [cached],[reload] 才会清空。
     *
     * @param module XposedModule 实例(用于日志)
     * @param hostContext 宿主 App 的 Context(用于获取 ContentResolver)
     */
    fun load(module: XposedModule, hostContext: Context): SettingsSnapshot {
        cached?.let { return it }

        // Level 1: IPC(权威)
        val fromIpc = tryIpc(module, hostContext)
        if (fromIpc != null) {
            cached = fromIpc
            module.info("ModuleSettings: read from IPC")
            return fromIpc
        }

        // Level 2: 镜像文件(兜底)
        val fromFile = tryFileFallback(module)
        if (fromFile != null) {
            cached = fromFile
            return fromFile
        }

        // Level 3: 默认值
        module.info("ModuleSettings: all sources failed, using defaults")
        val defaults = SettingsSnapshot.DEFAULT
        cached = defaults
        return defaults
    }

    /** 强制重新加载(配置变化后调用):清空进程内缓存后按 [load] 的来源顺序重新解析。 */
    fun reload(module: XposedModule, hostContext: Context): SettingsSnapshot {
        cached = null
        return load(module, hostContext)
    }

    /** Level 1: ContentProvider IPC(权威存储) */
    private fun tryIpc(module: XposedModule, hostContext: Context): SettingsSnapshot? {
        return runCatching {
            val uri = Uri.parse("content://${SettingsSyncBridge.AUTHORITY}")
            val bundle = hostContext.contentResolver.call(uri, SettingsSyncBridge.METHOD_GET_SETTINGS, null, null)
                ?: return@runCatching null

            SettingsCodec.snapshotFromBundle(bundle)
        }.getOrElse {
            module.info("ModuleSettings: IPC failed: ${it.message}")
            null
        }
    }

    /**
     * Level 2: JSON 镜像文件。
     *
     * 解析失败不再静默:文件可能存在但只有半截 JSON(或在被外部改写),
     * 这时打 warn 并继续试下一个候选,而不是"第一个能读就算数"。
     */
    private fun tryFileFallback(module: XposedModule): SettingsSnapshot? {
        val candidates = buildList {
            // 从 MODULE_PACKAGE 派生而不是写死字面量：应用 ID 改过几次，写死的话这里最容易漏改
            // —— 漏了就只是「IPC 失败时读不到兜底镜像」，很难查。
            add(java.io.File("/data/data/${SettingsSyncBridge.MODULE_PACKAGE}/files", SettingsKeys.MIRROR_FILE))
            HostTargets.HOST_DATA_DIRS.forEach { dir ->
                add(java.io.File(dir, SettingsKeys.MIRROR_FILE))
            }
        }

        for (file in candidates) {
            if (!file.exists() || !file.canRead()) continue
            val size = runCatching { file.length() }.getOrDefault(0L)
            if (size <= 0L || size > SettingsKeys.MAX_LOCAL_FILE_BYTES) {
                module.warn("ModuleSettings: skip oversized/empty mirror: ${file.absolutePath} size=$size")
                continue
            }
            val snapshot = try {
                SettingsCodec.snapshotFromJson(org.json.JSONObject(file.readText()))
            } catch (e: Exception) {
                module.warn("ModuleSettings: parse mirror failed: ${file.absolutePath}: ${e.message}")
                null
            }
            if (snapshot != null) {
                module.info("ModuleSettings: read from file ${file.absolutePath}")
                return snapshot
            }
        }

        module.info("ModuleSettings: no mirror file readable")
        return null
    }
}

/**
 * 配置快照(不可变)。
 *
 * 只包含**用户能改**的设置。服务器地址 / 缓存 TTL / 最小片段时长 / 自动跳过倒计时 / 标记颜色
 * 都是代码里的固定默认值,不做成字段 —— 避免出现"界面上没有、却在后台生效"的隐藏配置。
 * 提交功能已移除,快照里也没有 userId / 提交类别之类的字段。
 */
data class SettingsSnapshot(
    val enabled: Boolean,
    /** 自动跳过(与 [manualSkip] / [muteSegments] 互斥,见 [SkipMode])。 */
    val autoSkip: Boolean,
    /** 手动跳过:片段内显示按钮。 */
    val manualSkip: Boolean,
    /** 片段静音:只静音 mute 类片段,不跳过。 */
    val muteSegments: Boolean,
    val enabledCategories: Set<String>,
    val showToast: Boolean,
    val showSeekbarMarker: Boolean,
    val showTimeDeduction: Boolean,
    /** 是否记录/展示跳过统计（关闭后不再累计新的跳过次数与节省时长）。 */
    val showSkipStats: Boolean,
    /** 首页推荐隐藏整段推广卡片；播放页更多视频仅隐藏整段广告卡片。 */
    val hideFullVideoLabelCards: Boolean,
    /** 手动拉回后不重复跳过（默认开启）。 */
    val suppressSkipAfterManualSeek: Boolean,
) {
    companion object {
        val DEFAULT = SettingsCodec.defaultSnapshot()
    }
}
