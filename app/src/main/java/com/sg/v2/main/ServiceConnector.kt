package com.sg.v2.main

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import androidx.core.content.ContextCompat
import com.sg.v2.common.aidl.IStreamCallback
import com.sg.v2.common.aidl.IStreamService
import com.sg.v2.common.aidl.IWebSocketCallback
import com.sg.v2.common.aidl.IWebSocketService
import com.sg.v2.common.util.L

/**
 * 统一管理两个后台进程的 AIDL 连接。
 * 主应用只依赖 common 中的 AIDL 契约，不依赖具体实现。
 *
 * 两个服务分别跑在独立进程、独立 APK 里（`com.sg.v2.wsservice`、
 * `com.sg.v2.streamservice`），与主应用不同 uid。所以这里既 `startForegroundService`
 * 又把服务 bind 起来：start 负责把进程拉起来并进入前台，bind 拿到 AIDL 代理。
 *
 * 所有跨进程调用都可能抛 [RemoteException]（服务进程被杀时），
 * 这里统一捕获并记日志——界面不该因为某个后台服务挂了就崩。
 */
class ServiceConnector(private val ctx: Context) {

    companion object {
        private const val TAG = "ServiceConnector"
        private const val WS_PKG = "com.sg.v2.wsservice"
        private const val WS_CLS = "com.sg.v2.wsservice.WsForegroundService"
        private const val STREAM_PKG = "com.sg.v2.streamservice"
        private const val STREAM_CLS = "com.sg.v2.streamservice.StreamForegroundService"
        /** 默认推流模式：2=小分辨率 640x360 不带音频，与 MainActivity.STREAM_MODE 保持一致 */
        private const val STREAM_MODE = 2
    }

    @Volatile var wsService: IWebSocketService? = null
        private set
    @Volatile var streamService: IStreamService? = null
        private set

    private var wsBound = false
    private var streamBound = false

    private val wsConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            wsService = IWebSocketService.Stub.asInterface(binder)
            wsBound = true
            try { wsService?.registerCallback(wsCallback) } catch (e: RemoteException) { L.e(TAG, "注册 WS 回调失败", e) }
            listener?.onWsConnected()
            // 服务进程在同一次会话里是常驻的，WebSocket 很可能在 bind 之前就已连通，
            // 那样 onConnected 回调会丢失（RemoteCallbackList 里还没有我们的 callback）。
            // 绑定后主动查一次当前状态，避免界面一直显示离线。
            val connected = try { wsService?.isConnected() == true } catch (e: RemoteException) { false }
            L.i(TAG, "绑定后 WS 连接状态: $connected")
            if (connected) listener?.onServerConnected(true)
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            wsService = null
            wsBound = false
            listener?.onWsDisconnected()
        }
    }

    private val streamConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            streamService = IStreamService.Stub.asInterface(binder)
            streamBound = true
            try { streamService?.registerCallback(streamCallback) } catch (e: RemoteException) { L.e(TAG, "注册推流回调失败", e) }
            // WS 可能先于推流服务连通，那时自动推流会因 streamService 为空而落空，
            // 绑定成功后通知界面补一次。
            listener?.onStreamServiceReady()
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            streamService = null
            streamBound = false
        }
    }

    private val wsCallback = object : IWebSocketCallback.Stub() {
        override fun onConnected() { listener?.onServerConnected(true) }
        override fun onDisconnected(reason: String?) { listener?.onServerConnected(false) }
        override fun onMessage(message: String?) { message?.let { listener?.onMessage(it) } }
        override fun onError(error: String?) { L.e(TAG, "WS 错误: $error") }
    }

    private val streamCallback = object : IStreamCallback.Stub() {
        override fun onStateChanged(state: Int, message: String?) { listener?.onStreamState(state, message) }
        override fun onError(error: String?) { L.e(TAG, "推流错误: $error") }
    }

    /**
     * 状态回调，全部在 Binder 线程触发。
     *
     * 实现方（MainActivity）必须自己切到主线程再动界面，
     * 这里刻意不做线程切换，避免多一层 post 带来的状态乱序。
     */
    interface Listener {
        /** 与 WS 服务的 AIDL 通道建立（不代表 WebSocket 已连通）。 */
        fun onWsConnected()
        fun onWsDisconnected()
        /** WebSocket 真实连通状态变化。 */
        fun onServerConnected(connected: Boolean)
        fun onMessage(message: String)
        fun onStreamState(state: Int, message: String?)
        /** 推流服务 AIDL 绑定完成（此时才可安全调用 start/stop）。 */
        fun onStreamServiceReady()
    }

    var listener: Listener? = null

    fun connect() {
        startAndBind(WS_PKG, WS_CLS, wsConn, "com.sg.v2.wsservice.ACTION_START")
        // 必须显式带 EXTRA_MODE：不带的话推流服务 onStartCommand 按默认值 0 启动，
        // 也就是「1920x1080 不带音频」，和需求要的默认模式不一致。
        // 这里传 2（小分辨率 640x360 不带音频），对齐「推流默认小分辨率」。
        startAndBind(STREAM_PKG, STREAM_CLS, streamConn,
            "com.sg.v2.streamservice.ACTION_START", STREAM_MODE)
    }

    private fun startAndBind(
        pkg: String,
        cls: String,
        conn: ServiceConnection,
        action: String,
        mode: Int = -1
    ) {
        try {
            val intent = Intent().apply {
                this.component = ComponentName(pkg, cls)
                this.action = action
                // mode >= 0 才写入：WS 服务不认这个 extra，传了也无害，但保持干净
                if (mode >= 0) putExtra("mode", mode)
            }
            // 两个服务都会调用 startForeground()，Android 8+ 后台启动必须用
            // startForegroundService()，否则系统会抛 IllegalStateException。
            ContextCompat.startForegroundService(ctx, intent)
            ctx.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        } catch (e: Exception) {
            L.e(TAG, "启动服务失败 $cls", e)
        }
    }

    fun sendWsMessage(msg: String) {
        try { wsService?.sendMessage(msg) } catch (e: RemoteException) { L.e(TAG, "发送消息失败", e) }
    }

    fun startStream(mode: Int) {
        try { streamService?.start(mode) } catch (e: RemoteException) { L.e(TAG, "启动推流失败", e) }
    }

    /** 强制重建推流：打断当前流水线重新起（Cmd=5 刷新、WS 重连恢复）。 */
    fun restartStream(mode: Int) {
        try { streamService?.restart(mode) } catch (e: RemoteException) { L.e(TAG, "重建推流失败", e) }
    }

    fun stopStream() {
        try { streamService?.stop() } catch (e: RemoteException) { L.e(TAG, "停止推流失败", e) }
    }

    /**
     * 查询当前推流状态，用于判断是否已在推流，避免重复 start。
     * 服务未绑定时返回 -1（未知）。
     */
    fun getStreamState(): Int = try {
        streamService?.state ?: -1
    } catch (e: RemoteException) {
        L.e(TAG, "查询推流状态失败", e)
        -1
    }

    fun disconnect() {
        if (wsBound) { try { ctx.unbindService(wsConn) } catch (_: Exception) {}; wsBound = false }
        if (streamBound) { try { ctx.unbindService(streamConn) } catch (_: Exception) {}; streamBound = false }
    }
}
