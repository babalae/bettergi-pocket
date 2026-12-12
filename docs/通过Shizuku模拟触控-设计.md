# Shizuku 触控注入方案 · 开发需求文档
(文档和设计思路由Devin AI生成)

## 1. 背景与目标

当前地图追踪的触摸注入只有一条链路：`GameInput → TouchClient → AccessibilityTouchClient → ContentProvider 桥 → :a11y 进程 GestureComposer → dispatchGesture`。该链路依赖用户手动开启无障碍服务，且 `GestureComposer` 为规避 `dispatchGesture` 取消语义维护了一套复杂的续接状态机。

本需求新增第二条注入链路：通过 **Shizuku** 以 shell（UID 2000）身份调用 `InputManager.injectInputEvent` 注入 `MotionEvent`。shell 身份持有 `INJECT_EVENTS` 权限，注入事件走 InputDispatcher 正常分发，`ACTION_DOWN` 后不发事件触点即保持按下，天然支持持续触点和多指，无需无障碍服务。

**目标**：用户可在设置中选择"无障碍"或"Shizuku"两种触控模式；Shizuku 模式下完整支持 `TouchClient` 全部接口语义。

## 2. 总体链路设计

```mermaid
flowchart TD
    A["PathExecutor / GameInput"] --> B["TouchClient 接口"]
    B --> C["PassthroughTouchClient<br/>悬浮窗透传装饰器（保留）"]
    C --> D{"触控模式设置<br/>touch_mode"}
    D -- "accessibility（默认）" --> E["AccessibilityTouchClient<br/>→ :a11y GestureComposer → dispatchGesture"]
    D -- "shizuku" --> F["ShizukuTouchClient<br/>→ IInputManager.injectInputEvent"]
    E --> G["InputDispatcher → 游戏"]
    F --> G
```

关键决策：

- **切换点在 `PassthroughTouchClient` 的 `delegate`**：透传逻辑（悬浮窗让开落点）与注入方式无关，两种模式都需要，因此保留装饰器、只替换底层实现。
- **不复用 `GestureComposer`**：它解决的是 `dispatchGesture` 的取消/续接约束，`injectInputEvent` 没有这些约束，触点状态由自己维护。
- **不经过 `:a11y` 进程**：Shizuku binder 在主进程即可调用，无需跨进程桥。

## 3. 依赖与清单配置

### 3.1 Gradle 依赖（`app/build.gradle.kts`）

```kotlin
implementation("dev.rikka.shizuku:api:13.1.5")
// 若使用 ShizukuBinderWrapper / SystemServiceHelper 工具类：
implementation("dev.rikka.shizuku:provider:13.1.5")  // 可选，见 3.2
```

注意 Shizuku API 13.x 需要 `compileSdk >= 34`，确认项目配置满足。

### 3.2 AndroidManifest 修改（`app/src/main/AndroidManifest.xml`）

- `<queries>` 中追加 Shizuku 包名以便检测安装状态：

```xml
<package android:name="moe.shizuku.privileged.api" />
```

- **不**新增 Shizuku Provider（`ShizukuProvider` 仅用于 Shizuku 反向发现应用，非必需；若集成遇到困难可不加，用 `Shizuku.pingBinder()` 判断存活即可）。

## 4. 新增组件

### 4.1 `ShizukuInputManager`（新文件）

路径：`app/src/main/java/com/bettergi/pocket/input/ShizukuInputManager.kt`

职责：封装 Shizuku binder 生命周期与 `injectInputEvent` 调用。

```kotlin
object ShizukuInputManager {
    enum class State { NOT_INSTALLED, NOT_RUNNING, NO_PERMISSION, READY }

    fun state(context: Context): State
    fun isReady(): Boolean
    fun inject(event: MotionEvent): Boolean   // 同步注入，WAIT_FOR_FINISH
    fun addBinderListener(onDead: () -> Unit) // binder 死亡回调，用于兜底释放
    fun requestPermission(activity: Activity, requestCode: Int)
}
```

实现要点：

- **binder 获取**：`Shizuku.pingBinder()` 判断服务存活；通过 `ShizukuBinderWrapper(SystemServiceHelper.getSystemService(Context.INPUT_SERVICE))` 包装 `IInputManager` binder。`SystemServiceHelper` 来自 `rikka.shizuku.SystemServiceHelper`（api 包内含）。
- **injectInputEvent 反射**：`IInputManager.Stub.asInterface(binder)` 后调用 `injectInputEvent(MotionEvent, int)`。Android 各版本签名不同，按 `Build.VERSION.SDK_INT` 适配：
  - API ≤ 30：`injectInputEvent(MotionEvent, int mode): boolean`（hidden API，反射 `android.hardware.input.InputManager` 或直接 transact）
  - API ≥ 31：存在 `injectInputEvent(MotionEvent, int, int displayId)` 重载；优先用带 displayId 的版本，displayId 取目标屏幕（默认 `Display.DEFAULT_DISPLAY`，折叠屏/多屏需取游戏所在 display）
  - mode 用 `INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH = 2`（同步确认事件已派发，便于返回 Boolean 语义与 `TouchClient` 契约一致）
- **权限**：`Shizuku.checkSelfPermission()`；未授权时 `Shizuku.requestPermission(requestCode)`，结果经 `Shizuku.addRequestPermissionResultListener` 回调。Shizuku ≥ 11 且服务版本足够时可用 `Shizuku.shouldShowRequestPermissionRationale()`。
- **binder 死亡**：`Shizuku.addBinderDeadListener { ... }`，回调里标记状态为 NOT_RUNNING 并通知上层释放触点（见 4.3）。

### 4.2 `ShizukuTouchClient`（新文件）

路径：`app/src/main/java/com/bettergi/pocket/pathing/input/ShizukuTouchClient.kt`

```kotlin
class ShizukuTouchClient(
    private val input: ShizukuInputManager = ShizukuInputManager,
    private val displayId: () -> Int = { Display.DEFAULT_DISPLAY },
) : TouchClient
```

**触点表**：`LinkedHashMap<String, Pointer>`，key 为触点 id（`"pad"`、`"drag"`、按钮 id），value 记录 `pointerId`（MotionEvent 指针索引用）、当前 x/y、是否按下。pointerId 从 0 递增分配，复用已释放的最小 id。

**接口映射**：

| 方法 | 实现 |
|---|---|
| `tap(x,y,ms)` | 单指 `ACTION_DOWN` → sleep(ms) → `ACTION_UP`（调用方在工作线程，可直接 sleep；或构造 downTime/eventTime 间隔的单事件序列） |
| `swipe(x1,y1,x2,y2,ms)` | `ACTION_DOWN` → 按 ~60fps 插值发 `ACTION_MOVE` → `ACTION_UP` |
| `padHold(x,y)` | 分配 pointerId，注入 `ACTION_DOWN`（多指时已存在触点则用 `ACTION_POINTER_DOWN`，actionIndex 指向新触点）；**不发后续事件即保持按住** |
| `padRelease()` | 对应 pointerId 的 `ACTION_POINTER_UP`/`ACTION_UP` |
| `buttonDown/Up(id)` | 同 padHold/padRelease，按 id 管理 |
| `dragBegin(x,y)` | 同 padHold，id 固定 `"drag"` |
| `dragStep(x,y,ms)` | 注入 `ACTION_MOVE`，该 pointerId 的 coords 更新；`durationMs` 用于在 MOVE 内做插值分段（可分 2~3 段 sleep 推进，模拟匀速） |
| `dragEnd()` | 抬起 `"drag"` 触点 |
| `pinch(cx,cy,startSpan,endSpan,ms)` | 两指 `ACTION_POINTER_DOWN`（左右各 startSpan/2）→ 插值 `ACTION_MOVE` 到 endSpan/2 → 双 `UP` |
| `releaseAll()` | 对所有存活触点发 `ACTION_UP`（单事件多 pointer 一次抬起），清空触点表 |
| `releaseAllAndWait(ms)` | 同步实现，`releaseAll()` 即完成，直接返回其结果 |

**MotionEvent 构造**（`MotionEvent.obtain`）：

- `downTime`/`eventTime`：`SystemClock.uptimeMillis()`；同一手势序列内 downTime 必须保持首次 DOWN 的时间
- `source = InputDevice.SOURCE_TOUCHSCREEN`
- `deviceId = -1`（虚拟设备）或 0；`edgeFlags = 0`，`flags = 0`，`metaState = 0`
- `buttonState = 0`，`xPrecision/yPrecision = 1f`，`xOffset/yOffset = 0f`
- 多指：`pointerCount` 个 `PointerProperties`（id + toolType=`TOOL_TYPE_FINGER`）+ `PointerCoords`（x, y, pressure=1f, size=1f）；**所有存活触点必须出现在每个事件中**，不能只发变化的触点——这是与 `GestureComposer` 续接模型最大的差异，每次注入都要携带全量触点快照
- `displayId`：API 31+ 通过 `event.setDisplayId(displayId())` 或带 displayId 的 inject 重载指定

**线程模型**：`TouchClient` 调用方是 PathingWorker 工作线程，`injectInputEvent(WAIT_FOR_FINISH)` 是同步 binder 调用，可直接在工作线程执行，无需切主线程（与 `PassthroughTouchClient` 的 `onMain` 不同——透传层仍会切主线程改悬浮窗 flag，但 delegate 调用本身线程安全即可）。触点表用 `synchronized` 保护。

**失败语义**：Shizuku 不可用（binder 死/权限被撤）时所有方法返回 `false`；`releaseAll` 在不可用时仍应清空本地触点表并返回 `false`。

### 4.3 触点泄漏兜底

- `ShizukuInputManager` 的 binder 死亡回调 → 调 `ShizukuTouchClient.releaseAll()`（尽力而为）并清空触点表。注意：binder 死亡后已注入未抬起的触点由 InputDispatcher 按注入方 uid 清理策略处理，shell uid 的触点一般会随注入通道断开被回收，但本地状态必须重置。
- `PathingController.stop()` 路径已有 `releaseAllAndWait` 调用（经 `GameInput.withReleasedInput`），无需改动。

## 5. 模式切换

### 5.1 设置存储

`PathingSettingsRepository`（`app/src/main/java/com/bettergi/pocket/pathing/settings/PathingSettingsRepository.kt`）：

- `PathingSettings` 增加字段 `touchMode: TouchMode`，新增枚举 `enum class TouchMode(val value: String) { Accessibility("accessibility"), Shizuku("shizuku") }`
- SharedPreferences 键 `touchMode`，默认 `"accessibility"`；`get()`/`update()` 中读写，参照 `mapMatchingMethod` 的现有模式（`PathingSettingsRepository.kt:21,47`）

### 5.2 注入点切换

`TriggerForegroundService.initializePathing()`（`app/src/main/java/com/bettergi/pocket/service/TriggerForegroundService.kt:147`）：

```kotlin
touch = PassthroughTouchClient(
    overlayController,
    delegate = when (pathingSettingsRepository.get().touchMode) {
        TouchMode.Shizuku -> ShizukuTouchClient()
        else -> AccessibilityTouchClient
    },
),
```

注意：`PathingController` 构造时读取一次即可（路线启动前用户改设置需重启服务或重建 controller——可接受；若要热切换，把 `touch` 参数改为 `() -> TouchClient` 延迟求值，改动面更大，**本期不做**，在文档中注明）。

### 5.3 Preflight 检查

`PathingController.preflight()` 目前检查无障碍服务（`PathingPreflight.Action.Accessibility`，`TriggerForegroundService.kt:161`）。需扩展：

- `PathingPreflight.Action` 增加 `Shizuku` 动作
- preflight 逻辑：当 `touchMode == Shizuku` 时，检查 `ShizukuInputManager.state()`：
  - `NOT_INSTALLED` → 提示"未安装 Shizuku"，fix 动作跳应用商店/官网
  - `NOT_RUNNING` → 提示"Shizuku 未运行"，fix 动作打开 Shizuku 应用（`Intent` 启动 `moe.shizuku.privileged.api`）
  - `NO_PERMISSION` → 提示"未授权"，fix 动作调 `Shizuku.requestPermission`
  - `READY` → 通过
- 无障碍检查在 Shizuku 模式下跳过（不再要求开启无障碍服务）

## 6. GUI 改动

### 6.1 设置页新增"触控模式"行

`SettingsPage.kt`（`app/src/main/java/com/bettergi/pocket/pathing/ui/SettingsPage.kt`）"执行"分组内，参照"地图匹配"行的 `OverlayUi.segments` 模式（`SettingsPage.kt:44-48`）：

```kotlin
val touchMode = OverlayRow(c, "触控模式", subtitle = "Shizuku 模式无需无障碍服务")
touchMode.trailing.addView(OverlayUi.segments(c, listOf("无障碍", "Shizuku"),
    if (config.touchMode == TouchMode.Shizuku) 1 else 0) { index ->
    repo.update { it.copy(touchMode = if (index == 0) TouchMode.Accessibility else TouchMode.Shizuku) }
    // 切换后刷新状态行显示
})
```

放入 `OverlayUi.group(c, matching, touchMode, gadget, guardian)`。

### 6.2 Shizuku 状态行

在"触控模式"行下方加一行 `OverlayRow(c, "Shizuku 状态")`，trailing 显示状态文本（未安装/未运行/未授权/已就绪），点击行为：

- 未安装 → 打开 Shizuku 商店页/官网
- 未运行 → 启动 Shizuku app
- 未授权 → `Shizuku.requestPermission`（需在 Activity/悬浮窗 context 可用；Shizuku 权限弹窗是系统级 dialog，悬浮窗 context 也可触发，若失败则引导到 MainActivity）
- 已就绪 → 无操作或显示版本号

状态行在 `refresh()` 中更新；页面 `onAttachedToWindow` 时注册 `Shizuku.addBinderReceivedListener`/`addBinderDeadListener` 刷新，`onDetachedFromWindow` 移除。

### 6.3 授权流程

- 首次切到 Shizuku 模式时若 `NO_PERMISSION`，立即触发 `Shizuku.requestPermission`（requestCode 自定，如 1001），结果经 `Shizuku.addRequestPermissionResultListener`（在 `PocketApplication` 或 `TriggerForegroundService` 注册一次）回调，授权成功则更新状态行，拒绝则回退 `touchMode` 到 Accessibility 并 toast 提示。
- `MainActivity` 无需改动（Shizuku 授权弹窗不依赖 Activity result API）。

## 7. 边界与异常处理

| 场景 | 要求 |
|---|---|
| 路线执行中 Shizuku binder 死亡 | 当前 `inject` 返回 false → `InputResult.Failed` → 现有错误处理终止路线；触点表清空；状态行更新 |
| 执行中用户撤销授权 | 同上，下次 inject 失败即终止 |
| 模式切换时有触点按住 | 切换只影响下一次 `PathingController` 构造；文档注明"切换模式前请先停止路线"（UI 上可在路线运行时禁用 segments） |
| 多屏/折叠屏 | `displayId` 取游戏所在屏；v1 可用 `Display.DEFAULT_DISPLAY` + TODO |
| 注入速率 | `dragStep` 每 80ms 一次 MOVE 与现有节奏一致；`WAIT_FOR_FINISH` 单次 binder 往返 <5ms，不构成瓶颈 |
| Android 版本 | `injectInputEvent` 反射按 SDK 分支；`MotionEvent.setDisplayId` 需 API 31+，低版本用 `setDisplayId` 反射或忽略 |

## 8. 测试要求

- **单元测试**（`app/src/test/`）：`ShizukuTouchClient` 的触点表逻辑——mock `ShizukuInputManager.inject` 捕获 MotionEvent，验证：
  - `padHold` 后 `buttonDown` 生成 `ACTION_POINTER_DOWN` 且事件含两个触点
  - `dragStep` 生成 `ACTION_MOVE` 且全量触点坐标正确
  - `releaseAll` 后触点表为空、后续 `padHold` 重新分配 pointerId 0
- **手动验证清单**：Shizuku 模式下跑通 ① 摇杆持续推方向 ② 视角拖动闭环（`rotateByDiff`）③ 传送地图 pinch 缩放 ④ 执行中杀 Shizuku 进程后路线报错停止且无幽灵触点 ⑤ 模式来回切换。

## 9. 交付文件清单

| 文件 | 动作 |
|---|---|
| `app/build.gradle.kts` | 加 Shizuku api 依赖 |
| `app/src/main/AndroidManifest.xml` | `<queries>` 加 Shizuku 包名 |
| `app/src/main/java/com/bettergi/pocket/input/ShizukuInputManager.kt` | 新增 |
| `app/src/main/java/com/bettergi/pocket/pathing/input/ShizukuTouchClient.kt` | 新增 |
| `app/src/main/java/com/bettergi/pocket/pathing/input/TouchMode.kt` | 新增枚举（或并入 PathingSettings） |
| `app/src/main/java/com/bettergi/pocket/pathing/settings/PathingSettings.kt` + `PathingSettingsRepository.kt` | 加 `touchMode` 字段与持久化 |
| `app/src/main/java/com/bettergi/pocket/service/TriggerForegroundService.kt` | delegate 按模式选择；preflight fix 分支加 Shizuku |
| `app/src/main/java/com/bettergi/pocket/pathing/executor/PathingPreflight.kt`（或所在文件） | 新增 `Action.Shizuku` 与检查逻辑 |
| `app/src/main/java/com/bettergi/pocket/pathing/ui/SettingsPage.kt` | 触控模式 segments + Shizuku 状态行 |
| `app/src/test/java/com/bettergi/pocket/pathing/input/ShizukuTouchClientTest.kt` | 新增 |

## 10. 明确不做

- 不做 root/evdev 方案（后续可作为第三个 `TouchMode` 扩展）
- 不做触控模式热切换（需重启服务生效）
- 不改动 `GestureComposer`、`AccessibilityTouchClient`、`GameInput` 任何现有逻辑
- 不处理 Shizuku 自身的激活流程（无线调试配对等），只检测状态并引导用户打开 Shizuku 应用
