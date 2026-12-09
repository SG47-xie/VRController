package com.sg.v2.wsservice

import com.sg.v2.common.util.L
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import java.net.URI

/**
 * 对 java_websocket 的薄封装，只做「把底层事件转成回调」这一件事。
 *
 * 用回调而不是继承后让外部重写，是因为连接的生命周期由
 * [WsForegroundService] 管理：服务需要在回调里更新状态、排重连、
 * 发广播，这些都不该塞进 WebSocket 客户端本身。
 *
 * 注意：回调属性名不能叫 onMessage / onOpen / onClose，
 * 否则在重写的同名方法里调用它会被解析成调用自身，导致无限递归 StackOverflowError。
 */
class WsClient(
    uri: URI,
    private val messageCallback: (String) -> Unit,
    private val openCallback: () -> Unit,
    private val closeCallback: (String) -> Unit
) : WebSocketClient(uri) {

    companion object {
        private const val TAG = "WsClient"
    }

    override fun onOpen(handShakeData: ServerHandshake?) {
        L.i(TAG, "连接建立")
        openCallback()
    }

    override fun onMessage(message: String?) {
        // 心跳/服务端偶尔会发空帧，直接丢弃，避免上层 JSON 解析报错刷屏
        if (message.isNullOrBlank()) return
        messageCallback(message)
    }

    override fun onClose(code: Int, reason: String?, remote: Boolean) {
        L.w(TAG, "连接关闭 code=$code reason=$reason remote=$remote")
        // reason 可能为 null（对端直接断 TCP 时常见），转成空串让上层统一处理
        closeCallback(reason ?: "")
    }

    override fun onError(ex: Exception?) {
        if (ex != null) L.e(TAG, "连接错误", ex) else L.e(TAG, "连接错误")
    }

    /**
     * 阻塞式连接，且不抛异常。
     *
     * [connectBlocking] 本身会抛 InterruptedException，在网络切换、
     * 进程被回收等场景下还可能抛别的运行时异常。这里统一转成布尔值：
     * 调用方只关心「连上了没有」，失败后走自己的重连节奏。
     *
     * 中断时**必须恢复中断标记**（`Thread.currentThread().interrupt()`），
     * 否则协程调度器感知不到取消，重连任务会继续跑。
     */
    fun connectBlockingSafe(): Boolean = try {
        connectBlocking()
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    } catch (e: Exception) {
        L.e(TAG, "connectBlocking 失败", e)
        false
    }
}
