package dev.lackluster.redmagichelper.ui

import dev.lackluster.redmagichelper.R

enum class SettingCategory(
    val title: String,
    val summary: String,
    val iconRes: Int
) {
    SYSTEM_UI(
        "系统界面",
        "锁屏时钟、原生通知图标、Material 播放器与录屏策略",
        R.drawable.ic_header_systemui
    ),
    GAMING(
        "通用与游戏",
        "游戏空间解锁、音效均衡器、超境画质与 AI 触发器",
        R.drawable.ic_game_space
    ),
    FILES(
        "MTP 分类浏览",
        "连接电脑时 MTP 分类浏览与根目录名称适配",
        R.drawable.ic_file_manager
    ),
    STORE(
        "应用商店与游戏中心",
        "去广告与推荐、自动签到、多线程下载与本地会员",
        R.drawable.ic_app_center
    ),
    DESKTOP(
        "主题与桌面",
        "主题免登去广、第三方桌面与桌面时钟配置",
        R.drawable.ic_header_home
    ),
    SETTINGS(
        "安装与系统设置",
        "系统更新、安装器精简、USB 验证与小窗限制",
        R.drawable.ic_system_app_settings
    ),
    OTHERS(
        "其他功能与 NFC",
        "NFC 刷卡静音与熄屏感应识别",
        R.drawable.ic_header_others
    )
}

sealed interface SettingItem {
    val id: String
    val title: String
    val summary: String?
    val dependencyKey: String?

    data class Toggle(
        override val title: String,
        val key: String,
        override val summary: String? = null,
        val defaultValue: Boolean = false,
        override val dependencyKey: String? = null
    ) : SettingItem {
        override val id: String = "toggle:$key"
    }

    data class Number(
        override val title: String,
        val key: String,
        val defaultValue: Int,
        override val summary: String? = null,
        override val dependencyKey: String? = null
    ) : SettingItem {
        override val id: String = "number:$key"
    }

    data class Text(
        override val title: String,
        val key: String,
        val defaultValue: String,
        override val summary: String? = null,
        override val dependencyKey: String? = null
    ) : SettingItem {
        override val id: String = "text:$key"
    }

    data class Slider(
        override val title: String,
        val key: String,
        val defaultValue: Int,
        val minValue: Int,
        val maxValue: Int,
        val step: Int = 1,
        val unit: String = "dp",
        override val summary: String? = null,
        override val dependencyKey: String? = null
    ) : SettingItem {
        override val id: String = "slider:$key"
    }

    data class Action(
        override val title: String,
        val key: String,
        override val summary: String? = null,
        override val dependencyKey: String? = null
    ) : SettingItem {
        override val id: String = "action:$key"
    }
}

internal val categorySettings: Map<SettingCategory, List<SettingItem>> = mapOf(
    SettingCategory.SYSTEM_UI to listOf(
        SettingItem.Action(
            "锁屏时钟自定义字体",
            "lockscreen_custom_font_settings",
            "自定义锁屏时间与日期的字体样式、字重及字号大小"
        ),
        SettingItem.Toggle(
            "息屏显示秒数",
            "systemui_screen_off_show_seconds",
            "在息屏 AOD 时钟中实时显示秒数"
        ),
        SettingItem.Toggle(
            "息屏显示中文时段",
            "systemui_screen_off_period",
            "在息屏 AOD 时间前附带上午、下午、晚上等时段标识"
        ),
        SettingItem.Toggle(
            "下拉状态栏时钟显示中文时段",
            "statusbar_clock_pull_down_show_period",
            "下拉通知中心顶部的时钟附带中文时段标识"
        ),
        SettingItem.Toggle(
            "状态栏时钟显示秒数",
            "statusbar_clock_show_seconds",
            "顶部状态栏时钟实时刷新并显示秒数"
        ),
        SettingItem.Toggle(
            "状态栏通知使用原生小图标",
            "systemui_native_notification_icon",
            "状态栏与 AOD 保留通知原生小图标，自动适配深浅着色，不替换为应用图标\n修改后需重启 SystemUI 生效",
            defaultValue = true
        ),
        SettingItem.Toggle(
            "通知栏卡片使用原生小图标",
            "systemui_shade_native_notification_icon",
            "下拉通知栏与横幅卡片保留原生小图标，单色图标自动反色适配深浅背景\n修改后需重启 SystemUI 生效"
        ),
        SettingItem.Toggle(
            "Android 原生 Material 媒体播放器",
            "systemui_material_media_player",
            "恢复原生 Material Design 播放器样式（动态取色、曲线进度条与形变按钮）\n不影响灵动岛 · 修改后需重启 SystemUI 生效"
        ),
        SettingItem.Toggle(
            "状态栏通知图标数量限制",
            "statusbar_notif_max",
            "开启后可自定义状态栏允许显示的最大通知图标数量"
        ),
        SettingItem.Number(
            "状态栏最大通知图标数",
            "statusbar_notif_max_value",
            10,
            "默认显示 10 个，超出部分将自动折叠隐藏",
            "statusbar_notif_max"
        ),
        SettingItem.Toggle(
            "移除悬浮窗通知",
            "remove_alert_windows_notification",
            "隐藏系统常驻的“此应用正显示在其他应用上层”提示通知"
        ),
        SettingItem.Toggle(
            "禁用安全音量提示",
            "volume_disable_safety_warning",
            "调高媒体音量时不再弹出高音量听力保护警告弹窗"
        ),
        SettingItem.Toggle(
            "屏幕录制忽略 FLAG_SECURE",
            "disable_flag_secure",
            "允许在受保护页面（如隐私、密码界面）进行截图或录屏\n涉及隐私安全，请谨慎开启"
        ),
        SettingItem.Toggle(
            "屏幕录制增强忽略 FLAG_SECURE",
            "disable_flag_secure_enhanced",
            "进一步扩大系统截屏与录屏策略放行范围\n仅在常规选项无效时按需开启"
        )
    ),
    SettingCategory.GAMING to listOf(
        SettingItem.Toggle(
            "允许第三方悬浮窗",
            "game_force_overlay_capability",
            "允许第三方应用在游戏内显示普通悬浮窗\n小窗挂起能力由下方选项单独控制"
        ),
        SettingItem.Toggle(
            "允许第三方小窗挂起",
            "game_allow_third_party_freeform",
            "解锁游戏空间的自由小窗与聊天辅助挂起能力，不额外授予普通悬浮窗权限"
        ),
        SettingItem.Toggle(
            "游戏变声器限制解除",
            "game_magic_voice_unfreeze",
            "解除游戏变声器的机型限制，适配全机型魔音变声与悬浮窗"
        ),
        SettingItem.Toggle(
            "游戏空间音效限制解除",
            "game_space_sound_effects_unfreeze",
            "解除游戏空间音效机型限制，开放 DTS / 杜比全景声音效配置"
        ),
        SettingItem.Toggle(
            "所有游戏开启音效均衡器",
            "game_audio_equalizer_all_games",
            "解除游戏助手均衡器的 DTS 与白名单限制，所有游戏均可呼出并调节均衡器"
        ),
        SettingItem.Toggle(
            "准星助手全机型解锁",
            "game_sight_assist_unfreeze",
            "解除准星辅助机型限制，支持自定义十字准星悬浮窗"
        ),
        SettingItem.Toggle(
            "游戏空间肩键解锁",
            "game_shoulder_key_enabled",
            "放行游戏空间与游戏助手的肩键及辅助线入口，绕过内置游戏黑名单"
        ),
        SettingItem.Slider(
            title = "肩键连点频率倍率",
            key = "game_shoulder_rapid_fire_multiplier",
            defaultValue = 2,
            minValue = 1,
            maxValue = 3,
            unit = "×",
            summary = "在低、中、高档位基础上倍增连点频率\n例如高档默认值将由 10 提升至 20",
            dependencyKey = "game_shoulder_key_enabled"
        ),
        SettingItem.Toggle(
            "游戏空间主动模式解锁",
            "acive_mode_switch",
            "解除游戏空间主动模式的机型与白名单限制"
        ),
        SettingItem.Toggle(
            "超境模式与插帧允许所有应用",
            "game_super_resolution_unlimited_apps",
            "解除超境画质（超分）与补帧（GFRC / MEMC）的白名单、刷新率及切换限制"
        ),
        SettingItem.Toggle(
            "屏蔽超境画质提示 Toast",
            "game_super_resolution_suppress_toasts",
            "屏蔽开启、关闭超境画质及过热自动关闭时弹出的底部 Toast 提示"
        ),
        SettingItem.Toggle(
            "全局绕过游戏助手黑名单",
            "game_safe_feature_gate",
            "跳过游戏助手黑名单校验，不会自动开启肩键或连招\n具体功能需在对应开关中单独启用"
        ),
        SettingItem.Toggle(
            "4D 震感解锁所有应用",
            "game_4d_vibration_unlimited_apps",
            "解除游戏助手 4D 震感的应用白名单限制，所有应用均可显示并开启"
        ),
        SettingItem.Toggle(
            "游戏空间强制全屏横屏",
            "force_landscape_gamespace",
            "修复系统更新后游戏空间偶发的旋转异常，强制保持全屏横屏显示"
        ),
        SettingItem.Toggle(
            "禁用游戏投屏悬浮图标",
            "disable_screen_projection_floating_icon",
            "隐藏游戏投屏期间常驻在屏幕边缘的浮动悬浮球"
        ),
        SettingItem.Toggle(
            "隐藏吃鸡模式连招弹窗",
            "hide_chicken_mode_dialog",
            "启用连招功能时不再弹出吃鸡模式安全风险提示弹窗"
        ),
        SettingItem.Toggle(
            "游戏连招加速",
            "game_space_combo_speed_enabled",
            "按设定倍率缩短一键连招的触摸间隔，加快连招执行速度"
        ),
        SettingItem.Number(
            "游戏连招播放倍率",
            "game_space_combo_speed_rate",
            1,
            "连招执行加速倍率，可设置范围 1–10",
            "game_space_combo_speed_enabled"
        ),
        SettingItem.Toggle(
            "隐藏破坏神模式退出提示",
            "game_space_devil_mode_hide_prompt",
            "退出破坏神模式时跳过二次确认对话框"
        ),
        SettingItem.Toggle(
            "AI 触发器总开关",
            "ai_trigger_switch",
            "控制 PluginTrigger 与游戏实验室的 AI 视觉扫描 Hook\n修改后请点击底部“重启”按钮生效"
        ),
        SettingItem.Number(
            "AI 模板扫描间隔（毫秒）",
            "ai_trigger_template_scan_ms",
            180,
            "控制 AI 模板匹配的扫描执行周期，默认 180 ms",
            "ai_trigger_switch"
        ),
        SettingItem.Number(
            "AI 点击延迟（毫秒）",
            "ai_trigger_click_ms",
            25,
            "识别命中后触发模拟点击的延迟时长，默认 25 ms",
            "ai_trigger_switch"
        ),
        SettingItem.Number(
            "AI 触发冷却（毫秒）",
            "ai_trigger_cooldown_ms",
            180,
            "两次连续触发动作之间的冷却间隔，默认 180 ms",
            "ai_trigger_switch"
        ),
        SettingItem.Number(
            "AI YOLO 扫描间隔（毫秒）",
            "ai_trigger_yolo_scan_ms",
            400,
            "YOLO 视觉模型识别扫描周期，默认 400 ms",
            "ai_trigger_switch"
        ),
        SettingItem.Toggle(
            "允许双开任意应用",
            "double_any_app",
            "解除系统分身白名单限制，允许为任意已安装应用开启双开"
        ),
        SettingItem.Toggle(
            "移除双开低内存限制",
            "rm_low_memory_limit",
            "解除低内存设备禁用应用分身的判定限制"
        )
    ),
    SettingCategory.FILES to listOf(
        SettingItem.Toggle(
            "隐藏 MTP 分类浏览",
            "hide_mtp_category_browse",
            "连接电脑时隐藏聚合生成的图片、音频、视频等分类浏览目录"
        ),
        SettingItem.Toggle(
            "重命名 MTP 根目录",
            "mtp_rename_root_name_switch",
            "自定义连接电脑时显示的手机内部存储根目录卷标名称"
        ),
        SettingItem.Text(
            "MTP 根目录名称",
            "mtp_rename_root_name",
            "内部存储设备",
            "设置连接电脑后资源管理器中显示的内部存储名称",
            "mtp_rename_root_name_switch"
        )
    ),
    SettingCategory.STORE to listOf(
        SettingItem.Toggle(
            "应用中心跳过开屏广告",
            "neostore_skip_splash",
            "启动应用中心时直接进入主页，跳过开屏倒计时广告"
        ),
        SettingItem.Toggle(
            "游戏中心跳过开屏广告",
            "neogamecenter_skip_splash",
            "启动游戏中心时直接进入主页，跳过开屏倒计时广告"
        ),
        SettingItem.Toggle(
            "应用商店下载启用多线程",
            "neostore_download_enabled",
            "按自定义线程数调度应用中心与游戏中心的并行下载队列"
        ),
        SettingItem.Number(
            "下载线程数",
            "neostore_download_count",
            5,
            "同时开启的下载线程数量，可设置范围 1–32，默认 5",
            "neostore_download_enabled"
        ),
        SettingItem.Toggle(
            "应用中心自动签到",
            "neostore_auto_sign",
            "打开应用中心后自动查询并完成每日签到，每日一次并同步刷新积分状态"
        ),
        SettingItem.Toggle(
            "隐藏应用中心“我的”更多推荐",
            "neostore_hide_mine_recommend",
            "移除“我的”页面底部的“更多推荐”模块，并拦截相关推荐数据加载"
        ),
        SettingItem.Toggle(
            "隐藏应用中心顶部搜索框热词",
            "neostore_hide_search_hint",
            "清除应用中心首页与搜索页顶部搜索框内的轮播热词及默认推荐词"
        ),
        SettingItem.Toggle(
            "隐藏搜索页热门推荐与热词",
            "neostore_hide_search_discover",
            "移除顶部搜索框下方的“热门搜索”、“发现更多应用”与“搜索热词”，保留搜索历史"
        ),
        SettingItem.Toggle(
            "游戏中心本地超级会员",
            "neogame_local_svip",
            "在游戏中心本地状态中保持超级会员有效标识"
        )
    ),
    SettingCategory.DESKTOP to listOf(
        SettingItem.Toggle(
            "主题资源免登录与去付费校验",
            "cancel_trial_login",
            "主题商店免登录直接放行资源下载、试用及付费校验"
        ),
        SettingItem.Toggle(
            "主题启动页跳过广告",
            "beautify_skip_splash_ads",
            "打开主题应用时直达首页，不展示启动开屏广告"
        ),
        SettingItem.Toggle(
            "允许第三方桌面",
            "allow_thirdparty_launcher",
            "解除系统限制，支持将第三方 Launcher 设为默认主屏幕"
        ),
        SettingItem.Toggle(
            "最近任务显示内存信息",
            "system_desktop_recent_task_display_memory",
            "在多任务界面的清除按钮旁展示当前可用与总运行内存"
        ),
        SettingItem.Toggle(
            "桌面时钟显示秒数",
            "system_time_component_desktop_show_seconds",
            "桌面系统时钟小组件实时刷新并显示秒数"
        ),
        SettingItem.Toggle(
            "桌面时钟显示中文时段",
            "system_time_component_desktop_show_period",
            "桌面系统时钟小组件附带上午、下午、晚上等中文时段"
        ),
        SettingItem.Toggle(
            "自定义桌面应用图标与名称",
            "desktop_app_icon_customize_switch",
            "长按桌面图标支持自定义替换应用图标与显示名称\n修改后需重启桌面生效"
        )
    ),
    SettingCategory.SETTINGS to listOf(
        SettingItem.Toggle(
            "系统更新拦截",
            "disable_system_update",
            "阻止系统更新服务自动检查及后台静默下载 OTA 升级包"
        ),
        SettingItem.Toggle(
            "系统更新链接自动复制",
            "update_package_address",
            "检测到系统 OTA 更新时自动抓取升级包直链并复制到剪贴板"
        ),
        SettingItem.Toggle(
            "隐藏安装器商店提示",
            "hide_store_install_prompt",
            "安装本地 APK 时隐藏引导前往官方应用商店下载的提示"
        ),
        SettingItem.Toggle(
            "跳过 APK 安全扫描",
            "skip_pkg_scan",
            "安装应用时跳过耗时的系统安全与病毒扫描流程"
        ),
        SettingItem.Toggle(
            "启用 CTS 简洁安装器",
            "cts_test_installer",
            "切换为 Android 原生简洁的 CTS 测试安装器界面"
        ),
        SettingItem.Toggle(
            "纯净安装收纳与自动同意风险",
            "hide_evolution_mode_toggle",
            "将纯净安装开关移至右上角菜单，自动勾选风险确认并隐藏“了解更多”按钮"
        ),
        SettingItem.Toggle(
            "免验证与免调试开启 USB 安装",
            "disable_usb_installation_and_switch_account_verification",
            "未开启 ADB 调试时亦可直接开启 USB 安装应用，且免输账号密码验证"
        ),
        SettingItem.Toggle(
            "隐藏电池百分比设置项",
            "disable_attery_percentage_display_setting_option",
            "在系统设置的电池与状态栏页面中隐藏电池百分比选项"
        ),
        SettingItem.Toggle(
            "解锁自动息屏时长选项",
            "automatic_screen_off",
            "在“设置 · 显示 · 自动息屏”中解锁“30 分钟”与“从不”选项"
        ),
        SettingItem.Toggle(
            "时间选择器显示 AM / PM",
            "time_picker_period",
            "系统时间选择器支持显示 12 小时制上午 / 下午标识"
        ),
        SettingItem.Toggle(
            "允许所有应用使用小窗",
            "remove_restrictions_window",
            "解除系统小窗黑名单与分屏限制，允许任意应用以小窗打开"
        ),
        SettingItem.Toggle(
            "解除小窗挂起数量限制",
            "remove_restrictions_window_number",
            "突破系统最多同时挂起 3 个小窗悬浮图标的数量上限"
        ),
        SettingItem.Toggle(
            "意图劫持兼容与原生分享",
            "android_remove_intent_hijack_content",
            "去除安装应用强制跳转官方安装器，并还原系统原生分享面板"
        ),
        SettingItem.Toggle(
            "系统锁屏超时改写",
            "system_framework_lock_screen_timeout",
            "开启后可自定义系统空闲自动锁屏的等待时长"
        ),
        SettingItem.Number(
            "系统锁屏超时（分钟）",
            "system_framework_lock_screen_timeout_value",
            10,
            "设置系统空闲后自动锁屏的分钟数，默认 10 分钟",
            "system_framework_lock_screen_timeout"
        )
    ),
    SettingCategory.OTHERS to listOf(
        SettingItem.Toggle(
            "NFC 刷卡静音",
            "mute_nfc_sound",
            "感应或读取 NFC 卡片与标签时静音系统提示音"
        ),
        SettingItem.Toggle(
            "允许熄屏识别 NFC",
            "nfc_allow_screen_off_recognition",
            "允许设备在熄屏或锁屏状态下正常感应并读取 NFC"
        )
    )
)
