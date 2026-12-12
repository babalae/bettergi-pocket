# UI 和配置引导改进

状态：已实现并真机验证。范围是应用本体引导页与悬浮球的配置引导，以及两种自动点击模式（无障碍 / Shizuku）的切换流程。

## 1. 应用本体引导页

### 1.1 打开应用不再自动退出

以前启动成功后会直接 `finish()` 把页面关掉；现在启动助手后停留在配置页，页面每秒刷新一次状态。用户既能确认助手是否起来，也能继续改配置。

### 1.2 状态栏：可点击启动

状态栏容器 `assistant_status_bar`（`activity_main.xml` / `layout-land/activity_main.xml`），左侧文本 `assistant_status_text`，右侧是可选的「重启游戏助手」按钮。

| 助手状态 | 文案 | 右侧按钮 |
| --- | --- | --- |
| 未运行 | `游戏助手未启动，点击启动` | 无 |
| 运行中、配置齐全 | `游戏助手已启动` | 无 |
| 运行中、有权限没配好 | `游戏助手已启动 ⚠️需要配置` | 隐藏（配置优先） |
| 运行中、模式改了没重启 | `游戏助手已启动 ⚠️需要重启` | 显示「重启游戏助手」 |

- **点击状态栏启动**：未运行时点击即发 `ACTION_START` 启动助手；没有悬浮窗权限时先 toast「请先开启悬浮窗权限」并打开悬浮窗授权页（仍是用户主动点击触发）。
- **不再置灰**：所有行和按钮在任何状态下都可点击，缺配置时用红色底 + 红色文字提示，避免「看起来禁用但其实是配置问题」。
- **高度不跳动**：状态栏 `minHeight = 44dp`、文本 `maxLines = 1`，出现⚠️提示或重启按钮时容器高度不变。
- **重启按钮**：`btn_restart_assistant`，28dp 胶囊底 + `ic_ui_autorenew` 圆形箭头图标，点击走统一的 `AssistantRestart`。

### 1.3 自动点击模式下拉

结构（自上而下）：`自动点击模式` 标签 → 下拉行 `row_touch_mode_dropdown`（`dropdown_touch_mode` 文本 + 箭头）→ 模式按钮行 `row_touch_mode`（`btn_touch_mode` + 右侧 `touch_mode_status`）。

- 下拉不再用原生 `Spinner`（黑底、无圆角、菜单宽度不受控），改为自绘 `PopupWindow`：
  - 面板用 `bg_pocket_window`（深色表面 + 1dp 金色描边 + 14dp 圆角），与应用其它面板同一套视觉；
  - 条目为普通文字，**选中项金色加粗 + `bg_pocket_chip` 胶囊底**；
  - **宽度与触发框一致**（`anchor.width`），出现在触发框**正下方**；
  - 点击条目或面板外关闭，页面 `onPause` 时主动收起（避免残留在其它应用上）。
- 下拉里的名字用 `TouchMode.label`：`无障碍` / `Shizuku`；模式按钮行显示 `无障碍服务` / `Shizuku`，右侧状态 `已连接` 或 `未连接，点击前往配置`。

### 1.4 悬浮窗与屏幕共享

- 悬浮窗行：`已开启` / `未开启`，点击按需申请或跳系统授权页。
- 屏幕共享行：`开启时请求`，只描述行为，不代表当前是否在共享；共享状态由悬浮球里的开关同步。

## 2. 模式切换流程

1. 在下拉里选另一种模式 → 立即写入 `pathing_settings.touchMode`（`TouchModeStore`）。
2. 页面比对「当前选中模式」与 `TriggerForegroundService.activeTouchMode`（当前实例真正生效的模式），不同则状态栏显示 `⚠️需要重启`，并露出「重启游戏助手」。
3. 点「重启游戏助手」→ `AssistantRestart.restart`：先 `stopService` 并**轮询等旧实例销毁**（最多 3s，再留 200ms 余量），然后重新 `startForegroundService(ACTION_START)`；新实例重新读模式、重建触摸客户端与悬浮窗。
   - 早期版本是 `stopService` 后固定 500ms 直接重启，新启动命令让同一实例继续存活，`dataSync` 前台服务没真正停下，系统会抛 `ForegroundServiceDidNotStopInTimeException` 直接杀进程；现在同时把 `stopForeground` 提到清理流程最前面，避免超时。
4. 未配置时**配置优先于重启**：模式行未连接 → 状态栏只显示 `⚠️需要配置` 且隐藏重启按钮，先把权限配好再谈重启（否则重启也起不来）。
5. 模式只由引导页下拉和悬浮球状态入口修改；地图追踪设置页里的角色候选「撤销」只恢复它自己负责的候选字段（`CandidateSlot.restore`），不会把整个设置快照写回去——否则撤销窗口期内切的模式会被改回旧值，出现「界面显示 Shizuku、实际注入通道还是无障碍」的不一致。

## 3. 悬浮球

### 3.1 状态行

面板标题下的状态行（`overlay_status_dot` + `overlay_pathing_status`）按优先级显示：

| 状态 | 文案 | 颜色 |
| --- | --- | --- |
| 触控通道没配好 | `需要配置` | 警告色 |
| 模式改了没重启 | `需要重启` | 警告色 |
| 正在跑路线 | `路线 x/y` | 主色 |
| 坐标显示中 | `坐标显示中` | 主色 |
| 正在对话 | `对话中` | 成功色 |
| 正在共享 | `共享中` | 成功色 |
| 其它 | `未共享` | 次要色 |

左侧圆点同步换色，一眼能看出是「配置问题」还是「运行中」。

### 3.2 警告条与操作按钮

面板顶部警告条 `overlay_warning`（`bg_pocket_warning` 底 + 警告色文字）：

| 情况 | 警告文案（`overlay_warning_text`） | 按钮（`overlay_warning_action`） |
| --- | --- | --- |
| 触控通道未连接（无障碍断开 / Shizuku 未就绪） | `游戏助手需要配置` | `去配置` |
| 模式改了但助手没重启 | `游戏助手需要重启` | `重启`（带 `ic_ui_autorenew` 图标，图标与文字间隔 4dp） |
| 屏幕共享被中断 | `屏幕共享被中断` | `去开启` |

- 「去配置」按**当前模式**跳转：Shizuku → 申请授权或打开 Shizuku；无障碍 → 打开无障碍设置页。
- 「重启」复用 `AssistantRestart`，和引导页按钮同一套逻辑。
- 刷新来源：`pathing_settings` 的 prefs 监听（模式变化）、Shizuku binder/授权状态监听、无障碍服务广播与 1 秒轮询兜底；实测切换模式后悬浮球 1 秒内更新为「需要重启」。

## 4. 跳转策略：只在用户主动点击时跳转

之前有几处「后台顺手把用户拽到设置页」的行为，全部删除：

- 助手启动（`ACTION_START`）时的 `promptIfDisconnected`（无障碍没连上就自动打开设置页，还带 2s 宽限轮询）；
- 屏幕共享成功（`ACTION_CAPTURE_RESULT`）后的 `ensureEnabled`；
- 无障碍服务里配套的 `recoverHandler` / `recoverCheck` 轮询及其常量；
- 悬浮球「自动对话 / 自动拾取」开关打开时的 `ensureEnabled`（Shizuku 模式已经能用，却仍然弹无障碍设置页，这是最影响使用的一处）。

现在只在用户点击时跳转：引导页的模式行、悬浮窗行、状态栏（缺悬浮窗权限时）、悬浮球的「去配置」「去开启」，以及地图追踪前置检查的「去开启」。悬浮球里的「自动对话 / 自动拾取」开关只改设置、**不再跳转**任何设置页——Shizuku 模式下这两个功能本来就不依赖无障碍服务，通道没连上时由状态行和警告条的「需要配置」提示，不会再把人从游戏里拽走。

## 5. 相关文件

| 内容 | 位置 |
| --- | --- |
| 引导页逻辑（状态栏、下拉、模式切换） | `app/src/main/java/com/bettergi/pocket/MainActivity.kt` |
| 引导页布局 | `app/src/main/res/layout/activity_main.xml`、`layout-land/activity_main.xml` |
| 未配置的红色样式 | `app/src/main/res/drawable/bg_pocket_chip_error.xml` |
| 触控模式与存储 | `pathing/input/TouchMode.kt`、`TouchModeStore.kt` |
| 模式前置检查 | `pathing/PathingController.kt`（`preflight` / `touchRefusal`） |
| 重启助手 | `service/AssistantRestart.kt` |
| 悬浮球状态与操作 | `overlay/OverlayWindowController.kt` |
| 配置入口（授权/无障碍设置） | `input/AutoClickSetup.kt` |
