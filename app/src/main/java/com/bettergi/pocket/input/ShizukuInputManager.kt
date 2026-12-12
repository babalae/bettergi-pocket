package com.bettergi.pocket.input

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.lang.reflect.Method
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 通过 Shizuku 以 shell（UID 2000）身份调用 `IInputManager.injectInputEvent` 注入触控。
 *
 * shell 持有签名级 `INJECT_EVENTS`，注入事件由 InputDispatcher 正常分发；`ACTION_DOWN` 之后
 * 不发事件触点就保持按下，因此不需要无障碍服务，也不需要 `GestureComposer` 的续接状态机。
 *
 * 几个实现取舍：
 * - 系统服务 binder 用 [SystemServiceHelper.getSystemService] 取，再套 [ShizukuBinderWrapper]，
 *   让系统看到调用方是 shell。
 * - `IInputManager` 是隐藏接口，运行时反射设备自己的 `IInputManager$Stub.asInterface`，事务码
 *   永远与这台设备匹配（自带精简 AIDL 的事务码按声明顺序生成，换成别的 ROM 会调错方法）。
 * - 反射隐藏接口需要先解除非 SDK 接口限制；Shizuku 官方文档对「远程 binder 调用」也是这么建议的。
 * - `injectInputEvent` 用 `WAIT_FOR_FINISH`，同步到事件派发结束，返回 Boolean 与 `TouchClient`
 *   的契约一致。
 */
object ShizukuInputManager : TouchEventInjector {
    /** 触控模式的可用状态。 */
    enum class State { NOT_INSTALLED, NOT_RUNNING, NO_PERMISSION, READY }

    /** Shizuku 授权请求码；设计文档示例值。 */
    const val PERMISSION_REQUEST_CODE = 1001

    /** `InputManager.INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH`。 */
    private const val MODE_WAIT_FOR_FINISH = 2

    /** `Process.INVALID_UID`：只有 `injectInputEventToTarget` 时用它表示不限定目标。 */
    private const val INVALID_UID = -1

    /** 注入的触点不属于任何真实输入设备，坐标已是屏幕像素，用 0 与 `adb shell input` 一致。 */
    private const val VIRTUAL_DEVICE_ID = 0

    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    private const val DOWNLOAD_URL = "https://shizuku.rikka.app/download/"
    private const val TAG = "BetterGI.Shizuku"

    /** 注入方法的参数形态，不同 Android 版本的 AIDL 不一样。 */
    private enum class Style { EventAndMode, EventModeAndDisplayId, EventModeAndTargetUid }

    private class Injection(val proxy: Any, val method: Method, val style: Style)

    private val lock = Any()
    private val deathCallbacks = CopyOnWriteArrayList<() -> Unit>()
    private val stateCallbacks = CopyOnWriteArrayList<() -> Unit>()
    private val permissionCallbacks = CopyOnWriteArrayList<(Int, Boolean) -> Unit>()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var injection: Injection? = null

    @Volatile
    private var hiddenApiExempted = false

    /** 只缓存「装过」：装过不会因为 Shizuku 被杀而消失，没装过则每次重新查。 */
    @Volatile
    private var installedOnce = false

    @Volatile
    private var listenersRegistered = false

    /** 设置行需要读取状态，服务启动时注入 application context。 */
    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    /** 当前 Shizuku 触控可用状态；没有 context 时只能按 binder 判断。 */
    fun state(): State {
        val context = appContext
        if (context != null) return state(context)
        return if (pingBinder()) {
            if (hasPermission()) State.READY else State.NO_PERMISSION
        } else {
            State.NOT_RUNNING
        }
    }

    fun state(context: Context): State = when {
        // Sui（root 后端）没有 Shizuku 应用，先看 binder 才不会误报未安装。
        pingBinder() -> if (hasPermission()) State.READY else State.NO_PERMISSION
        isInstalled(context) -> State.NOT_RUNNING
        else -> State.NOT_INSTALLED
    }

    fun isReady(): Boolean = pingBinder() && hasPermission()

    @Suppress("DEPRECATION")
    fun versionName(context: Context): String? = try {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0).versionName
    } catch (_: PackageManager.NameNotFoundException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    /**
     * 把一帧触点快照注入系统。
     * @return 系统接受事件为 `true`；Shizuku 不可用或注入被拒绝为 `false`
     */
    override fun inject(frame: TouchFrame): Boolean {
        val event = obtain(frame) ?: return false
        return try {
            inject(event, frame.displayId)
        } finally {
            event.recycle()
        }
    }

    private fun inject(event: MotionEvent, displayId: Int): Boolean {
        val active = injection ?: ensureInjection() ?: return false
        return try {
            if (displayId > 0) applyDisplayId(active, event, displayId)
            val arguments = when (active.style) {
                Style.EventAndMode -> arrayOf<Any?>(event, MODE_WAIT_FOR_FINISH)
                Style.EventModeAndDisplayId -> arrayOf<Any?>(event, MODE_WAIT_FOR_FINISH, displayId)
                Style.EventModeAndTargetUid -> arrayOf<Any?>(event, MODE_WAIT_FOR_FINISH, INVALID_UID)
            }
            val result = active.method.invoke(active.proxy, *arguments)
            // AIDL 声明返回 boolean；未来若变成 void 不应判成失败。
            val accepted = result !is Boolean || result
            if (!accepted) Log.w(TAG, "injectInputEvent 返回 false，事件被系统拒绝")
            accepted
        } catch (t: Throwable) {
            // DeadObjectException / SecurityException：binder 已断或权限被撤，丢弃缓存等下次重建。
            Log.w(TAG, "注入失败", unwrap(t))
            invalidate()
            false
        }
    }
    /** binder 死亡回调；用于兜底释放触点。 */
    fun addBinderListener(onDead: () -> Unit) {
        deathCallbacks += onDead
        ensureListeners()
    }

    fun removeBinderListener(onDead: () -> Unit) {
        deathCallbacks -= onDead
    }

    /** binder 连接、断开和授权结果都会触发，设置页用它刷新状态行。 */
    fun addStateListener(listener: () -> Unit) {
        stateCallbacks += listener
        ensureListeners()
    }

    fun removeStateListener(listener: () -> Unit) {
        stateCallbacks -= listener
    }

    fun addPermissionResultListener(listener: (requestCode: Int, granted: Boolean) -> Unit) {
        permissionCallbacks += listener
        ensureListeners()
    }

    fun removePermissionResultListener(listener: (requestCode: Int, granted: Boolean) -> Unit) {
        permissionCallbacks -= listener
    }

    /** 请求授权；binder 不在时返回 `false`，由调用方引导用户先启动 Shizuku。 */
    fun requestPermission(requestCode: Int = PERMISSION_REQUEST_CODE): Boolean {
        if (!pingBinder()) return false
        return try {
            Shizuku.requestPermission(requestCode)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "requestPermission 失败", t)
            false
        }
    }

    /** 设计文档 4.1 的签名：授权弹窗不依赖 Activity 结果，失败时用 Activity 打开 Shizuku。 */
    fun requestPermission(activity: Activity, requestCode: Int = PERMISSION_REQUEST_CODE) {
        if (!requestPermission(requestCode)) openShizuku(activity)
    }

    /** 打开 Shizuku 应用；未安装时退回官网下载页。 */
    fun openShizuku(context: Context) {
        val launch = try {
            context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
        } catch (_: RuntimeException) {
            null
        }
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (startQuietly(context, launch)) return
        }
        openDownloadPage(context)
    }

    /** 打开 Shizuku 官网下载页，用于未安装时的引导。 */
    fun openDownloadPage(context: Context) {
        startQuietly(context, Intent(Intent.ACTION_VIEW, Uri.parse(DOWNLOAD_URL))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** 丢弃缓存的 binder 代理；binder 死亡或注入异常后调用。 */
    fun invalidate() {
        injection = null
    }

    private fun ensureInjection(): Injection? {
        injection?.let { return it }
        synchronized(lock) {
            injection?.let { return it }
            if (!isReady()) return null
            val built = try {
                exemptHiddenApis()
                val service = SystemServiceHelper.getSystemService(Context.INPUT_SERVICE)
                    ?: error("input 系统服务不可用")
                val stub = Class.forName("android.hardware.input.IInputManager\$Stub")
                val proxy = stub.getMethod("asInterface", IBinder::class.java)
                    .invoke(null, ShizukuBinderWrapper(service))
                    ?: error("IInputManager.Stub.asInterface 返回空")
                val (method, style) = resolveInjectMethod(
                    Class.forName("android.hardware.input.IInputManager"),
                )
                method.isAccessible = true
                Injection(proxy, method, style)
            } catch (t: Throwable) {
                Log.w(TAG, "无法获取 IInputManager，Shizuku 触控不可用", unwrap(t))
                null
            }
            injection = built
            return built
        }
    }

    /**
     * 选注入方法。实测 AOSP 从 API 21 到 36 都只有两参 `injectInputEvent(InputEvent, int)`，
     * displayId 由事件自身携带；三参 `injectInputEvent` 是设计文档里预期的带 displayId 重载，
     * 若某版本真的加了就优先用它，`injectInputEventToTarget` 是最后兜底。
     */
    private fun resolveInjectMethod(iface: Class<*>): Pair<Method, Style> {
        val methods = iface.declaredMethods
        fun candidates(name: String, size: Int) = methods.filter { method ->
            method.name == name && method.parameterTypes.size == size &&
                method.parameterTypes[0].isAssignableFrom(MotionEvent::class.java) &&
                method.parameterTypes.drop(1).all { it == Int::class.javaPrimitiveType }
        }
        candidates("injectInputEvent", 3).firstOrNull()?.let { return it to Style.EventModeAndDisplayId }
        candidates("injectInputEvent", 2).firstOrNull()?.let { return it to Style.EventAndMode }
        candidates("injectInputEventToTarget", 3).firstOrNull()?.let { return it to Style.EventModeAndTargetUid }
        val seen = methods.filter { it.name.startsWith("injectInputEvent") }
            .joinToString { "${it.name}(${it.parameterTypes.size})" }
        throw NoSuchMethodException("API ${Build.VERSION.SDK_INT} 上找不到可用的 injectInputEvent：[$seen]")
    }

    /** 隐藏类与非 SDK 方法在 API 28+ 受限制；解除后才能反射 `IInputManager$Stub`。 */
    private fun exemptHiddenApis() {
        if (hiddenApiExempted) return
        hiddenApiExempted = true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        try {
            HiddenApiBypass.addHiddenApiExemptions("")
        } catch (t: Throwable) {
            // 少数 ROM 会挡住解除逻辑；反射可能仍然可用，继续尝试。
            Log.w(TAG, "无法解除隐藏 API 限制", t)
        }
    }

    private fun obtain(frame: TouchFrame): MotionEvent? = try {
        val properties = Array(frame.pointers.size) { index ->
            MotionEvent.PointerProperties().apply {
                id = frame.pointers[index].id
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(frame.pointers.size) { index ->
            MotionEvent.PointerCoords().apply {
                x = frame.pointers[index].x
                y = frame.pointers[index].y
                pressure = 1f
                size = 1f
            }
        }
        MotionEvent.obtain(
            frame.downTime,
            frame.eventTime,
            motionAction(frame.action, frame.actionIndex),
            frame.pointers.size,
            properties,
            coords,
            0,
            0,
            1f,
            1f,
            VIRTUAL_DEVICE_ID,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0,
        )
    } catch (t: Throwable) {
        Log.w(TAG, "无法构造 MotionEvent", t)
        null
    }

    private fun motionAction(action: TouchAction, actionIndex: Int): Int = when (action) {
        TouchAction.Down -> MotionEvent.ACTION_DOWN
        TouchAction.Up -> MotionEvent.ACTION_UP
        TouchAction.Move -> MotionEvent.ACTION_MOVE
        TouchAction.PointerDown -> MotionEvent.ACTION_POINTER_DOWN or
            (actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        TouchAction.PointerUp -> MotionEvent.ACTION_POINTER_UP or
            (actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
    }

    /**
     * `InputEvent.setDisplayId` 是隐藏方法，只能反射。
     */
    private fun applyDisplayId(active: Injection, event: MotionEvent, displayId: Int) {
        if (active.style == Style.EventModeAndDisplayId) return
        try {
            displayIdSetter?.invoke(event, displayId)
        } catch (t: Throwable) {
            Log.w(TAG, "无法设置事件 displayId=$displayId", t)
        }
    }

    private val displayIdSetter: Method? by lazy {
        displayIdMethod("setDisplayId", Int::class.javaPrimitiveType!!)
    }

    private fun displayIdMethod(name: String, vararg parameters: Class<*>): Method? = try {
        Class.forName("android.view.InputEvent").getMethod(name, *parameters)
    } catch (_: Throwable) {
        null
    }

    private fun ensureListeners() {
        synchronized(lock) {
            if (listenersRegistered) return
            listenersRegistered = true
        }
        try {
            Shizuku.addBinderReceivedListenerSticky { notifyState() }
            Shizuku.addBinderDeadListener {
                invalidate()
                deathCallbacks.forEach { callback ->
                    try {
                        callback()
                    } catch (t: Throwable) {
                        Log.w(TAG, "binder 死亡回调异常", t)
                    }
                }
                notifyState()
            }
            Shizuku.addRequestPermissionResultListener { requestCode, grantResult ->
                val granted = grantResult == PackageManager.PERMISSION_GRANTED
                permissionCallbacks.forEach { it(requestCode, granted) }
                notifyState()
            }
        } catch (t: Throwable) {
            listenersRegistered = false
            Log.w(TAG, "无法注册 Shizuku 监听", t)
        }
    }

    private fun notifyState() {
        stateCallbacks.forEach { callback ->
            try {
                callback()
            } catch (t: Throwable) {
                Log.w(TAG, "状态回调异常", t)
            }
        }
    }

    private fun pingBinder(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    private fun hasPermission(): Boolean = try {
        !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    @Suppress("DEPRECATION")
    private fun isInstalled(context: Context): Boolean {
        if (installedOnce) return true
        val installed = try {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: RuntimeException) {
            false
        }
        if (installed) installedOnce = true
        return installed
    }

    private fun startQuietly(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (_: Throwable) {
        // 悬浮窗 context 在部分 ROM 上不能启动 Activity，交给调用方给出提示。
        false
    }

    private fun unwrap(t: Throwable): Throwable =
        (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
}
