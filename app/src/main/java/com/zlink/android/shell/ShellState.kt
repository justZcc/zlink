package com.zlink.android.shell

/**
 * 壳子的唯一状态模型。
 *
 * 之前散落在 Activity 里的 5 个布尔（connected/everConnected/loginRequired/picker/offline）
 * 都收敛到这里，界面和通知只根据这个状态渲染。
 */
sealed interface ShellState {

    /** 没有页面可看（首次使用或已清除）。 */
    data object Empty : ShellState

    /** 页面在加载，还没拿到连接。 */
    data object Loading : ShellState

    /** relay socket 已连接。 */
    data object Connected : ShellState

    /** 曾经连上过，现在在重连。 */
    data object Reconnecting : ShellState

    /** 账号登录态失效，需要重新登录。 */
    data object LoginRequired : ShellState

    /** 官方页停在设备选择（多台设备在线）。 */
    data object DevicePicker : ShellState

    /** 官方页提示桌面已断开。 */
    data object DeviceOffline : ShellState

    /** 通知栏文案。 */
    val notificationText: String
        get() = when (this) {
            Empty -> "未连接"
            Loading -> "正在加载…"
            Connected -> "已连接"
            Reconnecting -> "重连中…"
            LoginRequired -> "需要重新登录"
            DevicePicker -> "需要选择设备"
            DeviceOffline -> "桌面已断开"
        }

    /** 需要打扰用户时显示在顶部的横幅；正常状态返回 null（不占屏幕）。 */
    val bannerText: String?
        get() = when (this) {
            LoginRequired -> "需要重新登录 · 点此打开选项"
            DevicePicker -> "需要选择设备 · 点此打开选项"
            DeviceOffline -> "桌面已断开 · 点此重连"
            Reconnecting -> "重连中…"
            else -> null
        }
}
