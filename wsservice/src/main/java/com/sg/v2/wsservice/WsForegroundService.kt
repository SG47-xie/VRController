package com.sg.v2.wsservice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.RemoteCallbackList
import androidx.core.app.NotificationCompat
import com.google.gson.Gson
import com.sg.v2.common.aidl.IWebSocketCallback
import com.sg.v2.common.aidl.IWebSocketService
import com.sg.v2.common.config.AppConfig
import com.sg.v2.common.device.DeviceControllerFactory
import com.sg.v2.common.model.ApiResponse
import com.sg.v2.common.model.MsgType
import com.sg.v2.common.net.ApiClient
import com.sg.v2.common.util.L
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

/**
 * WebSocket 长连接服务（独立进程 `com.sg.v2.wsservice`）。
 *
 * **这个模块是独立的 APK**，与 app / streamservice 分属三个 uid。
 * 改这里的代码必须单独 `:wsservice:assembleDebug` 并单独安装，
 * 只编 `:app` 会出现「代码改了行为没变」的假象。
 *
 * 职责边界：
 *  - 维护与服务器的 WS 长连接，负责重连、心跳、链路存活判定
 *  - 通过 AIDL 把消息和连接状态推给主进程（[IWebSocketCallback]）
 *  - 定期上报电量
 *
 * 它**不解析业务报文**，只识别 MsgType 用于日志，原始报文原样转发，
 * 业务处理全在主进程。这样协议变更时不用动服务。
 *
 * 几个反复踩过的坑都写在对应方法的注释里：`alive` 与 `isOpen` 的区别、
 * 广播重入、以及「通知失败不能中断重连」。
 */
class WsForegroundService : Service() {

    companion object {
        private const val TAG = "WsService"
        private const val CHANNEL_ID = "ws_service_channel"
        private const val NOTIFY_ID = 2001
        /** 心跳/链路巡检间隔：10s。太密浪费电，太疏断网后界面反应迟钝。 */
        private const val HEARTBEAT_MS = 10_000L
        /** 重连间隔：2s。现场 WiFi 抖动通常几秒内恢复，间隔太大会显得很卡。 */
        private const val RECONNECT_MS = 2_000L
        /** 电量上报间隔：60s。服务端按这个频率更新设备在线状态。 */
        private const val BATTERY_REPORT_MS = 60_000L
        const val ACTION_START = "com.sg.v2.wsservice.ACTION_START"
        const val ACTION_STOP = "com.sg.v2.wsservice.ACTION_STOP"
    }

    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.Main + job)
    private val handler = Handler()
    private val gson = Gson()
    private val stopped = AtomicBoolean(false)

    @Volatile private var client: WsClient? = null
    @Volatile private var accessToken: String = ""
    /** 链路是否真的活着（由心跳探测维护），isConnected() 以它为准 */
    @Volatile private var alive = false
    private lateinit var api: ApiClient

    private val callbacks = object : RemoteCallbackList<IWebSocketCallback>() {
        /**
         * 主进程被杀时回调会失效。这里只记日志：服务本身要继续跑，
         * 主进程重新拉起后会重新注册回调，连接不需要重建。
         */
        override fun onCallbackDied(callback: IWebSocketCallback?) {
            L.w(TAG, "客户端回调断开")
        }
    }

    private val binder = object : IWebSocketService.Stub() {
        override fun registerCallback(cb: IWebSocketCallback?) { cb?.let { callbacks.register(it) } }
        override fun unregisterCallback(cb: IWebSocketCallback?) { cb?.let { callbacks.unregister(it) } }
        // 不用 client.isOpen：WiFi 断开后 socket 不会立刻被关闭，isOpen 会长时间返回 true。
        // alive 由心跳 ping/pong 探测维护，反映的是「链路是否真的通」。
        override fun isConnected(): Boolean = alive && client?.isOpen == true
        override fun sendMessage(message: String?) { message?.let { send(it) } }
        override fun reconnect() { connect() }
        override fun stopService() { stopSelf() }
    }

    override fun onCreate() {
        super.onCreate()
        L.i(TAG, "onCreate")
        api = ApiClient(applicationContext)
        stopped.set(false)
        startForegroundCompat()
        // ToBService 的 bind 是异步的。绑定完成前 getDeviceSn() 取不到 EQUIPMENT_SN，
        // 回退链在 Android 10 上也被 SELinux 挡住（Build.getSerial 返回 unknown、
        // ro.serialno 读不到），结果是空 SN -> getAccessToken 失败 -> 白等一轮 2s 重连。
        // 所以首次 connect 挂在绑定回调上；再用 3s 兜底，避免回调不来时永不连接。
        DeviceControllerFactory.get().bind(applicationContext) { ok ->
            L.i(TAG, "ToBService 绑定: $ok")
            if (client == null) connect()
        }
        handler.postDelayed({
            if (client == null) {
                L.w(TAG, "ToBService 绑定回调超时，直接尝试连接")
                connect()
            }
        }, 3_000L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
        }
        // START_STICKY：被系统回收后自动重建。重连逻辑在 onCreate 里，
        // 所以重建后能自己恢复连接，不需要主进程再拉一次。
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        L.i(TAG, "onDestroy")
        // 先置停止标记，让所有定时任务和重连 Runnable 立刻退出，
        // 否则销毁过程中还会再发起一次连接
        stopped.set(true)
        handler.removeCallbacksAndMessages(null)
        closeClient()
        callbacks.kill()
        DeviceControllerFactory.get().unbind(applicationContext)
        job.cancel()
        super.onDestroy()
    }

    /**
     * 前台服务通知。
     *
     * 必须走 startForeground：API 26+ 的后台服务会被系统限制，
     * 没有前台通知的长连接服务活不过几分钟。通知本身设 IMPORTANCE_LOW，
     * 不出声音、不弹横幅，避免干扰课堂。
     */
    private fun startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "WebSocket 服务", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("播控 WebSocket 服务")
            .setContentText("长连接保持中")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
        startForeground(NOTIFY_ID, notification)
    }

    private fun connect() {
        scope.launch(Dispatchers.IO) {
            // 每次重连前先明确通知一次「断开」。
            // 之前依赖旧 client 的 closeCallback 上报，但 closeClient() 里是 closeBlocking，
            // 网络已断（如 WiFi 关闭）时回调可能不触发，界面就会一直停在「已连接」。
            // 这里按当前是否真的连着来判断，只在真正断开时上报，避免误报。
            val stillOpen = try { client?.isOpen == true } catch (e: Exception) { false }
            if (!stillOpen) {
                // 同上：通知异常不能中断重连流程
                runCatching { notifyDisconnected("准备重连") }
                    .onFailure { L.e(TAG, "重连前断开通知失败", it) }
            }

            val sn = DeviceControllerFactory.get().getDeviceSn()
            val token = api.getAccessToken(sn)
            if (token.isNullOrBlank()) {
                L.w(TAG, "获取 Token 失败，${RECONNECT_MS}ms 后重试")
                scheduleReconnect()
                return@launch
            }
            accessToken = token
            val cfg = AppConfig.getConfig(applicationContext)
            val url = buildString {
                append(cfg.webSocketUrl.trimEnd('/'))
                append(token)
                append("&DeviceSN=")
                append(sn)
            }
            val uri = try { URI.create(url) } catch (e: Exception) {
                L.e(TAG, "WebSocket URL 非法: $url", e)
                scheduleReconnect()
                return@launch
            }
            closeClient()
            val newClient = WsClient(uri,
                messageCallback = { msg -> handleMessage(msg) },
                openCallback = {
                    alive = true
                    // 通知失败绝不能影响后续流程：这里一旦抛异常，
                    // 下面的心跳上报就起不来。
                    runCatching { notifyConnected() }.onFailure { L.e(TAG, "已连接通知失败", it) }
                    handler.post(batteryReport)
                },
                closeCallback = { reason ->
                    alive = false
                    // 关键：通知失败也绝不能让重连链断掉。
                    // 曾因 notifyDisconnected 抛 IllegalStateException(beginBroadcast 重入)，
                    // 导致下面的 scheduleReconnect 被跳过，WS 断开后再也不会自动重连。
                    try {
                        notifyDisconnected(reason)
                    } catch (e: Exception) {
                        L.e(TAG, "断开通知失败（已忽略，继续重连）", e)
                    } finally {
                        handler.removeCallbacks(batteryReport)
                        scheduleReconnect()
                    }
                }
            )
            client = newClient
            if (!newClient.connectBlockingSafe()) {
                L.w(TAG, "连接未成功建立")
                alive = false
                scheduleReconnect()
            }
            handler.post(heartbeat)
        }
    }

    private fun closeClient() {
        client?.let { runCatching { it.closeBlocking() } }
        client = null
    }

    /**
     * 排一次重连。
     *
     * 先 `removeCallbacks` 再 post，是为了做「去重」：一次断网可能同时触发
     * closeCallback、心跳检测、connectBlocking 失败三条路径，
     * 不去重的话会堆积多个重连任务，几轮下来就是重连风暴。
     */
    private fun scheduleReconnect() {
        if (stopped.get()) return
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, RECONNECT_MS)
    }

    private val reconnectRunnable = Runnable { connect() }

    private val heartbeat = object : Runnable {
        override fun run() {
            if (stopped.get()) return
            val c = client
            when {
                c == null || c.isClosed -> {
                    alive = false
                    scheduleReconnect()
                }
                // 底层网络不可达时 socket 不会立刻报错，isOpen 会长时间返回 true，
                // 界面就卡在「已连接」。这里主动查网络可达性，断了就立即判定离线。
                !hasNetwork() -> {
                    if (alive) L.w(TAG, "网络不可达，判定连接已断开")
                    alive = false
                    notifyDisconnected("网络不可达")
                    runCatching { c.closeBlocking() }
                    client = null
                    scheduleReconnect()
                }
            }
            handler.postDelayed(this, HEARTBEAT_MS)
        }
    }

    /**
     * 当前是否有可用网络。
     *
     * 实测 Pico Neo 3 上 WiFi 被关掉后，网卡上的 IPv4 地址会立刻消失，
     * 而 NET_CAPABILITY_INTERNET/Conn 的一串 capability 会滞后残留。
     * 所以以「网卡是否还有非 loopback 的 IPv4」为准，capability 只作参考。
     */
    private fun hasNetwork(): Boolean = hasLocalAddress()

    /**
     * 网卡上是否存在非 loopback 的 IPv4 地址。
     *
     * 只用公开 API（getName / getInetAddresses），不碰 isUp / isLoopback——
     * 这两个在 API 29 上是隐藏方法，点击到会抛异常。网卡没起来时
     * getInetAddresses 本身就会抛 SocketException，捕获即可。
     */
    private fun hasLocalAddress(): Boolean {
        return try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces() ?: return false
            var found = false
            for (nif in interfaces) {
                if (nif.name == "lo") continue
                val addrs = try { nif.inetAddresses } catch (e: Exception) { continue }
                for (addr in addrs) {
                    if (addr is java.net.Inet4Address && !addr.isLoopbackAddress) {
                        found = true
                        break
                    }
                }
                if (found) break
            }
            found
        } catch (e: Exception) {
            L.w(TAG, "检测本地网络失败: ${e.message}")
            false
        }
    }

    /**
     * 定期向服务端上报电量。
     *
     * 只在连接建立后才启动（见 openCallback），断开时移除——
     * 没连接的时候上报必然失败，白白打一堆错误日志。
     *
     * 上报失败不做任何处理：这是纯「尽义务」的调用，失败了下个周期再来。
     */
    private val batteryReport = object : Runnable {
        override fun run() {
            if (stopped.get()) return
            scope.launch(Dispatchers.IO) {
                val sn = DeviceControllerFactory.get().getDeviceSn()
                val battery = DeviceControllerFactory.get().getBattery()
                api.postJson("VR/VR_UpdateEQ", mapOf("DeviceSN" to sn, "EQuantity" to battery))
            }
            handler.postDelayed(this, BATTERY_REPORT_MS)
        }
    }

    /**
     * 发送文本帧。
     *
     * 连接已关闭时静默丢弃：调用方（主进程）不知道连接状态，
     * 抛异常回去只会让业务逻辑被迫处理网络细节。
     */
    private fun send(message: String) {
        client?.let { c ->
            if (c.isOpen) runCatching { c.send(message) }
                .onFailure { L.e(TAG, "发送失败", it) }
        }
    }

    private fun notifyConnected() {
        broadcast { it.onConnected() }
    }

    private fun notifyDisconnected(reason: String) {
        broadcast { it.onDisconnected(reason) }
    }

    /**
     * 回调分发。
     *
     * RemoteCallbackList.beginBroadcast() 不允许嵌套/并发：AIDL 回调是同步的，
     * 主进程在 onConnected() 里如果同步调回本服务的某个方法，又触发了广播，
     * 就会抛 "beginBroadcast() called while already in a broadcast"，
     * 结果本次事件直接丢失（曾导致 WS 断开通知永远送不到主进程，界面卡在「断开」）。
     *
     * 这里加锁 + 重入标记：重入的事件先入队，等外层广播结束后立刻补发，既不重入也不丢事件。
     */
    private val broadcastLock = Any()
    private val pendingBroadcasts = ArrayDeque<(IWebSocketCallback) -> Unit>()
    private var broadcasting = false

    private fun broadcast(action: (IWebSocketCallback) -> Unit) {
        synchronized(broadcastLock) {
            if (broadcasting) {
                pendingBroadcasts.addLast(action)
                return
            }
            broadcasting = true
            try {
                doBroadcast(action)
                while (pendingBroadcasts.isNotEmpty()) {
                    doBroadcast(pendingBroadcasts.removeFirst())
                }
            } finally {
                broadcasting = false
            }
        }
    }

    private fun doBroadcast(action: (IWebSocketCallback) -> Unit) {
        var i = callbacks.beginBroadcast()
        try {
            while (i > 0) {
                i--
                try { action(callbacks.getBroadcastItem(i)) } catch (e: Exception) { L.e(TAG, "回调失败", e) }
            }
        } finally {
            callbacks.finishBroadcast()
        }
    }

    private fun handleMessage(message: String) {
        val type = try {
            gson.fromJson(message, com.google.gson.JsonObject::class.java)
                ?.get("MsgType")?.asInt
        } catch (e: Exception) {
            L.e(TAG, "解析 MsgType 失败，原始报文: " + L.brief(message), e)
            null
        }

        // 每条服务端消息都留痕：类型 + 截断后的原始报文，
        // 排查「服务端发了但设备没反应」时能一眼看出是没收到还是没处理。
        L.i(TAG, "收到服务端命令 MsgType=$type(${MsgType.name(type)}) 报文: " + L.brief(message))

        broadcast { it.onMessage(message) }
        when (type) {
            MsgType.RESOURCE_DISTRIBUTE, MsgType.RESOURCE_CONTROL, MsgType.DEVICE_CONTROL,
            MsgType.USER_INFO, MsgType.USER_MODE, MsgType.KICK_OUT -> {
                L.i(TAG, "已转发给主进程: ${MsgType.name(type)}")
            }
            else -> L.w(TAG, "未知 MsgType=$type，已原样转发")
        }
    }
}
