# 通过 Shizuku 模拟触控-验证

状态：已接入并跑通真机路线（Shizuku 模式）。本文记录实际实现方案与调试过程，设计取舍见 [通过Shizuku模拟触控-设计](通过Shizuku模拟触控-设计.md)。

## 1. 结论

- 无障碍链路正常，Shizuku 链路作为可选模式提供：**不依赖无障碍服务**，直接用 shell 身份调 `InputManager.injectInputEvent` 注入 `MotionEvent`。
- 模式在引导页切换（`无障碍` / `Shizuku`），切换后需要重启助手生效；前置检查、状态行、悬浮球提示都跟随模式。
- 真机（d78534b3，ColorOS，2376×1080 横屏）跑通传送、连续转向、行走、精确接近和拾取；点击链路无注入失败。
- 转向过冲只在 Shizuku 侧修：大位移按帧拆开发 MOVE，与无障碍 80ms 笔画的速度曲线对齐；共享的视角闭环逻辑（`CameraRotateTask`、`GameInput.rotateByDiff`、`CameraControl`）保持原样。

## 2. 实现方案

### 2.1 通道与权限

- 依赖 `dev.rikka.shizuku:api` + `provider`，清单里注册 `rikka.shizuku.ShizukuProvider`。
- 权限：`Shizuku.requestPermission(PERMISSION_REQUEST_CODE)`；未授权时状态行显示「未连接，点击前往配置」，点击走 `AutoClickSetup.open`（已安装未授权 → 申请权限；未安装/未运行 → 打开 Shizuku 并 toast「在Shizuku中授权，才能模拟点击」）。
- 注入通道：`SystemServiceHelper.getSystemService("input")` 拿 binder，`ShizukuBinderWrapper` 包一层，再用反射取 `android.hardware.input.IInputManager$Stub.asInterface`；`InputManager.injectInputEvent` 是 hidden API，先 `HiddenApiBypass.addHiddenApiExemptions` 再反射。
- `injectInputEvent` 的参数形态随系统版本不同，`ShizukuInputManager` 会枚举 `declaredMethods` 自适应三种形态：`(event, mode)`、`(event, mode, displayId)`、`(event, mode, targetUid)`；模式固定 `MODE_WAIT_FOR_FINISH = 2`，返回 boolean 才算成功。
- 坐标：统一用原生屏幕像素（和无障碍 `dispatchGesture` 同一坐标系），`MotionEvent` 的 `displayId` 用隐藏方法 `InputEvent.setDisplayId` 反射设置（默认屏不设置）。

### 2.2 事件层

- `TouchPointer` / `TouchAction` / `TouchFrame` / `TouchEventInjector`（`input/TouchFrame.kt`）是纯数据层，JVM 单测可直接用记录式假实现断言事件序列。
- `ShizukuInputManager.obtain(frame)` 拼 `MotionEvent.obtain(downTime, eventTime, action, pointerCount, props, coords, ...)`，设备号 0、`SOURCE_TOUCHSCREEN`、`xPrecision/yPrecision = 1`。

### 2.3 客户端与手势

`pathing/input/ShizukuTouchClient.kt` 自己维护触点表（key 为逻辑编号 `pad`、`drag`、按钮 id、临时手势，pointerId 从 0 开始复用），因为注入事件没有 `dispatchGesture` 那种「每次派发取消上一次」的限制，`ACTION_DOWN` 之后不发事件触点就一直是按住的；代价是**每次注入都必须携带全量触点**。

- `hold` / `release`：按下、抬起（多指时用 `ACTION_POINTER_DOWN/UP` + `actionIndex`），失败时本地也回收触点，避免后续 MOVE 指向不存在的指针。
- `tap`：DOWN → 按住 `durationMs`（分片等待，触点被别人清掉会提前返回）→ UP。
- `swipe` / `pinch`：约 60fps 插值 MOVE。
- `dragStep`：视角闭环和大地图拖图用。**大位移（≥24 像素）按约 40 像素/帧拆成最多 5 帧**，在 `durationMs` 内均匀送出；小位移仍单帧。这是 Shizuku 侧唯一的行为差异，原因见 3.3。
- `releaseAll`：逐指 `PointerUp` 最后 `Up`，并清空本地触点表。

### 2.4 模式、前置检查与接线

- `TouchMode`（`accessibility` / `shizuku`）存 `pathing_settings` 的 `touchMode` 键（`TouchModeStore`）。
- `TriggerForegroundService` 启动时读模式，`activeTouchMode` 记录「当前实例实际生效的模式」；`PathingController` 按模式注入 `PassthroughTouchClient(delegate = 无障碍 / Shizuku)`。
- **自动点击也跟随模式**：`TriggerEngine` 的 `actionController` 在 Shizuku 模式下换成 `ShizukuAutomationController`，它复用地图追踪的同一个 `PassthroughTouchClient`（注入设备只有一条触点流，两个客户端各自注入会抢 pointerId、把后一个 DOWN 当重复按下）。所以剧情跳过、自动拾取在 Shizuku 模式下同样可用，只是点击从「派发无障碍手势」变成「直接注入 MOVE」。无障碍模式仍走原来的 `AccessibilityAutomationController`。
- 执行前置检查 `PathingController.preflight()`：Shizuku 模式要求 `ShizukuInputManager.isReady()`，否则给出「未安装 Shizuku / Shizuku 未运行 / Shizuku 未授权」并带 `PathingPreflight.Action.Shizuku`，界面据此显示「去开启」。
- 前台判断只看使用情况访问（`UsageStats`），不再要求无障碍连接：`isGenshinInForeground()` 在 Shizuku 模式下同样有效，自动启动原神与路线前置检查都不会因为没开无障碍而失效；没授「使用情况访问」时返回 `null`，调用方按「未知」放行。
- 悬浮窗把触摸交给游戏：`PassthroughTouchClient` 在点击/拖动落点靠近悬浮窗时临时打开穿透，结束后恢复；`dragStep` 的让开落点仍在主线程维护，底层注入放到路线线程（避免按帧 sleep 占住 UI 线程）。
- 兜底：binder 死亡 → 清空触点并恢复悬浮窗拦截；用户拒绝授权时**保持所选模式不变**，只把状态行显示成「未连接，点击前往配置」、前置检查提示「Shizuku 未授权」，不自动换掉用户的设置。

## 3. 调试过程

### 3.1 静态接入与首次真机

先按设计文档接入事件层、客户端、模式与前置检查，JVM 单测覆盖触点表、插值、多指、失败语义（`ShizukuTouchClientTest`）。真机首跑传送与行走正常，说明坐标空间与注入通道没问题。

### 3.2 偶发「点击动作没有发出」

现象：路线刚起步就报点小地图失败、手势没有发出。逐项排查后确认三类原因，都不是坐标映射问题：

1. **前台服务重启把进程搞崩**。日志：
   `RemoteServiceException$ForegroundServiceDidNotStopInTimeException: A foreground service of type dataSync did not stop within its timeout`。
   原因：重启助手时 `stopService` 后固定 500ms 就重新拉起，新的启动命令让同一实例继续存活，`dataSync` 前台服务没真正停下，系统直接杀进程。修复：`AssistantRestart` 轮询 `isRunning()` 等旧实例销毁（最多 3s）再启动；`shutdown()` 先 `stopForeground` 再做后续清理。
2. **注入被系统丢弃**。`injectInputEvent` 返回 false 时补了日志（`injectInputEvent 返回 false，事件被系统拒绝`、`注入失败：<异常>`）。实测当时并无该日志，说明不是权限或 binder 问题。
3. **主线程被拖动占住**。曾把拖动做成按帧 sleep 但仍在主线程执行，点按的「让开落点」等待（64ms）因此超时，于是所有点击都失败。修复：`PassthroughTouchClient` 的 tap/swipe/pinch/dragStep 一律把底层调用放到路线线程，主线程只维护让开落点标志。

### 3.3 转向过冲（转过头）

现象：转向偶发转过头，闭环反复修正，日志频繁出现 `视角转动到目标角度超时，停止转动`（同一条路线一次跑出现 4 次）。

定位：无障碍链路的一步是一条 80ms 匀速笔画，系统按帧拆成多帧 MOVE；Shizuku 一步只发一帧，等于把整段位移压成一次「甩动」，游戏按甩动加惯性，实际转过角度大于指令像素，闭环于是过冲再反着修。

修复只做在 Shizuku 侧（共享的视角闭环一行未改）：`dragStep` 对大位移按约 40 像素/帧拆帧、在 `durationMs` 内均匀送出，速度曲线与无障碍笔画同量级；小于 24 像素的微调保持单帧，行为与原来完全一致。这也解释了为什么必须放在客户端：拆帧改变了事件形态，而闭环只负责「差角 → 像素」。

期间还验证过两条**已回退**的思路，记录避免重复踩坑：

- 在共享闭环里做增益自校正、单步封顶、过冲减半：改动面太大，且无障碍模式本来就是正常的，已全部回退。
- 往「游戏所在虚拟屏」注入（ColorOS `Mirage_keepalive_display_*`，displayId 10006）：默认屏注入失败时确实可以降级到该屏，但实测点击问题是主线程阻塞与前台服务崩溃导致的，与多屏无关，已回退。

### 3.4 日志留存

ColorOS 的 `logcat` 主环形缓冲区只有 **128 KiB**，几秒就被系统日志刷掉，路线失败后再抓基本抓不到。调试期间的做法（都只在本地临时使用，代码里没有保留）：

- `logcat -G 16M` 把缓冲区调大，再用 `logcat -f` 把 `BetterGIPocket`、`BetterGI.Shizuku`、`BetterGI.Pathing` 等 tag 抓到文件里；
- 悬浮窗自带的日志窗口保留最近 80 条，失败后可以直接在游戏里翻看关键几行。

## 4. 验证数据

同一台设备、同一条路线 `02-金蕨-至冬-曙光车站-40个` 的前后对比：

| 指标 | 单帧 MOVE（22:35 运行） | Shizuku 侧拆帧（23:01 运行） |
| --- | --- | --- |
| `视角转动到目标角度超时` | 4 次 | **0 次** |
| 该路线走到失败点耗时 | 9 分 42 秒 | **4 分 44 秒** |
| 点击异常（注入被拒 / 派发失败） | 0 | 0 |
| `卡死回退未成功` | 3 次 | 3 次（路线自身的卡死回退超时，与本改动无关） |

单元测试：`ShizukuTouchClientTest` 14 项（触点表、多指、插值、拆帧、双指越界、抬手失败重试）、`CameraControlTest` 13 项。

## 5. 评审后的修正

代码评审提了几处问题，按严重程度处理：

| 问题 | 处理 |
| --- | --- |
| 自动剧情/拾取在 Shizuku 模式静默失效（`actionController` 写死无障碍） | `TriggerEngine` 的 `actionController` 按模式选择；Shizuku 模式复用地图追踪的 `PassthroughTouchClient`，保证一条触点流 |
| **story 变体（无地图追踪）下 Shizuku 自动点击仍然失效** | `pathingTouch` 只在 `initializePathing()` 里赋值，被 `PATHING_ENABLED` 包住。新增 `standaloneTouch()`（懒创建的 `PassthroughTouchClient`），故事包用自己的一份注入客户端；有地图追踪时仍复用同一客户端 |
| **story 变体没有注册 Shizuku 兜底监听** | `registerShizukuListeners()` 从 `initializePathing()` 移到 `onCreate`，`activeTouchMode == Shizuku` 时注册；binder 死亡时释放两个客户端（`pathingTouch` 与 `standaloneTouchInstance`） |
| 前台判断依赖无障碍连接，Shizuku 模式下自动启动原神失效 | `isGenshinInForeground()` 去掉 `isConnected()` 前置判断，只看使用情况访问；未授权仍返回 `null` |
| Shizuku 模式下没有使用情况访问权限时，「原神切后台自动停」形同虚设 | 新增 `InputAccessibilityService.hasUsageAccess()`；启动路线前检测缺失并写一条日志提示（不阻塞执行、不跳设置页） |
| `pinch` 右边界条件写错（`centerX + radius < 0f` 恒不成立） | 改为 `centerX + radius >= screenWidth()`；同时补 `centerY` 的上下边界检查；宽高由调用方注入，单测可替换 |
| `release` 先删触点再派发，失败会留幽灵触点 | 派发成功才删；失败保留记录并记警告，交给下一次 `releaseAll` 重试；同时把触点表标记为不可信，下一次按下前先整体清一遍再重新开始 |
| `installedOnce` 缓存导致卸载 Shizuku 后状态误报 | 去掉缓存，每次查 PackageManager |
| 引导页 `assistantStarted` 不复位、视图只 inflate 一次 | 每次创建都 `buildGuide()` 重新 inflate + 绑定；观察到「运行过又停了」时复位自动拉起标记 |
| `ShizukuInputManager.attach` 在所有进程调用，但 provider 只注册在主进程 | 移到主进程判断之后 |
| 自动点击从异步变同步，会阻塞识别线程 | `ShizukuAutomationController` 自带 `HandlerThread` 串行执行点击，服务销毁时 `close()` |
| **按下类入口仍在主线程同步注入（卡死链）** | `padHold` / `buttonDown` / `dragBegin`（以及 `padRelease` / `buttonUp` / `dragEnd` / `releaseAll`）改成和 `tap` 一样：主线程只让开落点并等一帧，注入在工作线程做；`releaseAll` 在主线程调用时（Shizuku binder 死亡回调）转到单独线程执行。顺带修掉「每次 padHold 都重复让开」导致的 `passthroughDepth` 泄漏 |
| **`releaseAll` 失败仍清空触点表、空表虚报成功** | 改成「派发成功才移除」：失败时保留未确认触点、置 `releaseFailed`、返回 `false`，下一次 `releaseAll` 重试；空表但 `releaseFailed` 仍为 true 时返回 `false`，不再无条件成功；`flushUnreliable` 不再预先清标记，改由 `releaseAll` 自己维护 |
| **停止共享后排队中的自动点击仍会注入** | `AutomationController` 增加 `pause()` / `resume()`；`ShizukuAutomationController.pause()` 关掉接受标记、清空自己的点击队列，并在队列尾部补一次 `releaseAll()`（排在执行中的点击之后）；`AccessibilityAutomationController` 只关接受标记，不清主线程队列（里面还排着恢复悬浮窗穿透的任务）。`stopScreenShare()` 调 `pause()`，屏幕共享重新开始或捕获成功时调 `resume()` |
| **角色候选页「撤销」整体回写快照，会连带把触控模式改回旧值** | 撤销改成只覆盖本页负责的字段：新增 `CandidateSlot.restore(current, before)`，以当前值为底、只 copy 对应候选（生存位连互斥组一起恢复），其余设置（含 `touchMode`）保持用户最新改动 |
| **`AutoClickSetup.open` 忽略 `requestPermission` 返回值** | 请求授权失败（`state()` 与 `pingBinder()` 之间 binder 刚好断开）时回退到 `openShizuku(context)`：用户至少能看到 Shizuku 应用或下载页，不会只收到一条 toast 后无路可走 |

## 6. 已知限制

- 注入依赖 Shizuku 权限，Shizuku 被系统杀掉或用户撤销授权后需要重新配置；此时状态行显示「未连接，点击前往配置」。
- 一步拆帧会把单个大位移的控制时长拉到约 80ms，视角闭环每步总耗时相应变长；实测转向超时归零、整段路线更快。
- 多指手势依赖游戏的触摸处理，目前只覆盖摇杆 + 视角 + 点按/长按的组合，未做压力测试。
- Shizuku 模式的自动点击与地图追踪共用触摸客户端，同时发生时会串行排队（单条触点流的固有限制）。
