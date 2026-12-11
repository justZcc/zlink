<div align="center">

# ZLink

**把 ZCode 装进口袋：官方手机页的原生外壳，长连接、后台不断线、任务结束提醒**

![License](https://img.shields.io/badge/License-MIT-yellow.svg)
![Version](https://img.shields.io/badge/Version-0.2.2-green.svg)
![Platform](https://img.shields.io/badge/Platform-Android%208.0%2B-3DDC84.svg)
![Language](https://img.shields.io/badge/Language-Kotlin-7F52FF.svg)
![APK](https://img.shields.io/badge/APK-~583%20KB-orange.svg)

简体中文 | [English](#english)

</div>

---

## 简介

ZLink 是一个 Android 端的 ZCode 远程伴侣。它不重写界面，而是用系统 WebView 承载 **ZCode 官方手机页面**，因此排版、配色、交互与官方完全一致；外壳只补上官方页面缺的三件事：**稳定的长连接、后台保活、任务结束提醒**。

地铁上、路上、在公司——手机扫码配对后，就能查看桌面正在跑的任务、继续对话、下发新任务；任务完成或中断时，手机会响铃并震动提醒。

- 技术栈：Kotlin 2.0 + 单 Activity + 原生 View + 系统 WebView（无第三方 UI 框架）
- 包体：release 约 **583 KB**（R8 + resource shrink）
- 最低系统：Android 8.0（API 26），targetSdk 34

## 核心特性

### 官方页面 1:1 呈现

- 页面主体由 `zcode.z.ai` 官方提供，ZLink 只做容器，不改造、不注入任何视觉样式。
- 首屏 HTML 由原生侧取回后内联一段极小的 shim，再把页面交给 WebView；静态资源、接口、Cookie 仍走 WebView 自己的网络栈。
- 登录/OAuth 全程留在 WebView 内完成，页面状态（`state`、Cookie）不跨进程丢失，不会出现 “OAuth state is invalid”。
- 官方页面打开网页弹窗时，使用应用内第二个 WebView 承载，不跳出浏览器。

### 长连接与后台保活

- **可见性伪装**：把 `document.hidden / visibilityState / hasFocus` 固定为“可见”，并吞掉 `visibilitychange / pagehide / freeze`，官方页不会在切后台时挂起 relay socket。
- **三档保活**（默认关，长按卡片切换）：
  - `关`：不启动前台服务，最省电；
  - `标准`：前台服务 + 常驻通知，不加锁；
  - `强力`：额外申请 Wi-Fi 高性能锁与 PARTIAL_WAKE_LOCK，并提供 1×1 悬浮窗兜底（需悬浮窗权限）。
- **自愈**：渲染进程崩溃后自动重建 WebView；网络恢复、页面断开时自动重连；上次打开的页面会持久化，冷启动直接恢复。
- **配对自愈**：加载前剔除已失效的 `sid / mid / name / hash / t` 参数，页面会自动选中当前在线的桌面设备。

### 任务完成提醒

- 从官方 relay 的 `rpc-frame` 中解析 `taskMeta.status`，只对终态提醒：**完成 / 失败 / 中断**。
- 通知带标题与任务名，**响铃 + 震动**（自播通知音，规避 MIUI 对渠道声音的过滤）。
- 按 `taskId + status + updatedAt` 去重，不会重复轰炸；App 在前台时不打扰。
- 点击通知直接回到 ZLink 当前页面。
- 提醒可在长按菜单里一键关闭。

### 扫码与配对

- 应用内扫码（ZXing），**强制竖屏**，扫桌面 ZCode 的“手机远程”二维码即可。
- 深链支持：`zlink://open?u=<官方手机页地址>`。
- 首次使用需在页面内登录与桌面相同的账号；之后打开即自动连线。

### 平板 / 大屏适配

- `values-sw600dp` 尺寸资源：卡片限宽 480dp 居中，留白与字号随屏幕放大。
- 旋转、分屏、折叠屏展开都不会重建 Activity / WebView，页面状态不丢。
- Android 12+ 启动闪屏使用应用底色，不再白屏闪烁。

### 轻量与克制

- 单 Activity、纯 View，没有 Compose、没有第三方 UI 库、没有统计 SDK。
- 权限只申请必需项：网络、相机、通知、震动；强力保活才需要悬浮窗。
- 日志只写本机应用私有目录，可在菜单里导出。

## 界面预览

<div align="center">

| 首次连接 | 长按菜单 | 平板适配 |
| :---: | :---: | :---: |
| <img src="screenshots/empty.png" width="240"> | <img src="screenshots/menu.png" width="240"> | <img src="screenshots/tablet.png" width="420"> |

</div>

## 快速开始

1. 从 [Releases](https://github.com/justZcc/zlink/releases) 下载最新 APK 并安装。
2. 桌面打开 ZCode，进入“手机远程控制”，显示二维码。
3. 手机打开 ZLink → **扫描二维码**。
4. 首次在页面内登录与桌面相同的 ZCode 账号，页面会自动选中在线设备并进入工作区。
5. 需要保活或关闭提醒时，**长按连接卡片**打开菜单。

> 手机与电脑不需要在同一局域网；连接经 ZCode 官方中继转发。

## 从源码构建

环境要求：

- JDK 17
- Android SDK Platform 34 + Build-Tools 34
- Gradle 8.9（仓库带 wrapper）

```bash
git clone https://github.com/justZcc/zlink.git
cd zlink
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

Release 构建默认无签名。需要正式签名时，在仓库根目录创建 `keystore.properties`：

```properties
storeFile=/absolute/path/to/release.jks
storePassword=******
keyAlias=zlink
keyPassword=******
```

然后执行 `./gradlew assembleRelease`。

## 已知限制

- **桌面 ZCode 必须保持运行**：关闭桌面窗口等于结束远程会话。
- 同一配对同时只允许一个手机页面在线，多开会被官方判定为 Device takeover。
- 官方页面只实时推送**已打开**的会话；未打开的会话在列表中的状态可能延迟。
- 小米 / MIUI 需要在系统设置里允许自启动、关闭电池优化，否则保活与提醒可能被系统拦截。
- 平板适配是“限宽 + 资源适配”，不是桌面级分栏布局；页面本身仍是官方移动端页面。
- 本项目是非官方客户端，依赖官方 Web Remote 协议，官方升级后可能需要跟进适配。

## 版本更新记录

### v0.2.2 — 2026-12-11

- 新增平板 / 大屏适配：`values-sw600dp` 尺寸资源，连接卡片限宽 480dp 居中，字号与留白同步放大。
- 修复 Android 12+ 启动闪屏白屏，改为与应用一致的深色底。
- 旋转、分屏、折叠屏展开时重算卡片尺寸，不重建页面。

### v0.2.1 — 2026-12-10

- 扫码页强制竖屏，修复横屏扫码。
- 新增页面过渡动画：官方页面淡入上浮、空状态淡出，官方页面内部动画不受影响。
- 任务提醒改为纯事件驱动，移除 4 秒轮询与调试定时器，降低耗电。
- 移除桌面小组件，只保留通知。

### v0.2.0 — 2026-12-09

- 新增任务完成 / 失败 / 中断提醒：响铃 + 震动、去重、前台免打扰、点击回 App。
- 新增三档后台保活（关 / 标准 / 强力）与前台服务常驻通知。
- 修复 sid 失效导致的连接失败：加载前剔除过期设备参数，由页面自动选中在线设备。

### v0.1.0 — 2026-12-08

- 首个可运行版本：官方手机页 WebView 外壳、应用内扫码、登录不跳浏览器、基础断线重连。
- 验证真机全链路：扫码 → 登录 → 选设备 → 工作区 → 会话 → 发送与流式回复。

## English

ZLink is an unofficial Android companion for ZCode. It hosts the official mobile web page in a system WebView, so the UI matches the official page exactly, and adds a persistent connection, background keep-alive and task-completion notifications (sound + vibration). Release APK is about 583 KB, supports Android 8.0+.

## License

[MIT](LICENSE)
