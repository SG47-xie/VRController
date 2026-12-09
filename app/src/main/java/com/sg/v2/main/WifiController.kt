package com.sg.v2.main

import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.sg.v2.common.config.AppConfig
import com.sg.v2.common.device.DeviceControllerFactory
import com.sg.v2.common.device.DeviceInfoKey
import com.sg.v2.common.util.L

/**
 * 固定 WiFi（教学专网）连接管理。
 *
 * ## 为什么走 ToBService 而不是 Android 的 WifiManager
 * Android 10 起，普通第三方应用：
 *  - `addNetwork()` 被系统拦，实测返回 -1，建不了配置；
 *  - 读 SSID / netId 需要定位权限，没授权时一律返回 `<unknown ssid>`、`-1`，
 *    连「当前连的是不是专网」都判断不了；
 *  - `setWifiEnabled()` 也不能用。
 * 而 Pico 的 ToBService 是系统侧服务，提供：
 *  - `pbsConfigWifi(ssid, pwd, ext)` → 0 成功 / 1 失败，直接改 WiFi 配置；
 *  - `pbsStateGetDeviceInfo(WIFI_NAME_CONNECTED)` → 当前连接的网络名。
 * 两条都不需要额外权限，所以这里全部改走 ToBService。
 */
object WifiController {

    /** 配置文件里没填时的兜底值（同时也是出厂默认专网） */
    private const val DEFAULT_SSID = "VR-BOKONG_5G"
    private const val DEFAULT_PASSWORD = "VR-BOKONG"

    private const val TAG = "WifiController"

    /**
     * 目标 WiFi 名，来自 server_config.json 的 wifiSsid。
     * 现场换网直接改配置文件，不用重新打包。
     */
    fun targetSsid(context: Context): String {
        val v = try {
            AppConfig.getConfig(context).wifiSsid.trim()
        } catch (e: Throwable) {
            ""
        }
        return v.ifBlank { DEFAULT_SSID }
    }

    /** 目标 WiFi 密码，来自 server_config.json 的 wifiPwd。 */
    fun targetPassword(context: Context): String {
        val v = try {
            AppConfig.getConfig(context).wifiPwd
        } catch (e: Throwable) {
            ""
        }
        return v.ifBlank { DEFAULT_PASSWORD }
    }

    /**
     * 当前连接的 WiFi 名（已去掉引号）。未连 WiFi 或读不到时返回 null。
     * 数据源是 ToBService 的 WIFI_NAME_CONNECTED。
     */
    fun currentSsid(context: Context): String? {
        val raw = try {
            DeviceControllerFactory.get().getDeviceInfo(DeviceInfoKey.WIFI_NAME)
        } catch (e: Throwable) {
            L.w(TAG, "读取当前 WiFi 失败: ${e.message}")
            null
        }
        val ssid = raw?.trim('"')?.trim()
        if (ssid.isNullOrEmpty() || ssid.contains("unknown", ignoreCase = true)) return null
        return ssid
    }

    /**
     * 当前是否连在设定专网上。
     *
     * 用**精确相等**而不是前缀/包含匹配：现场同时存在 `VR-BOKONG_5G` 和
     * `VR-BOKONG` 两个 AP，用包含判断会把 2.4G 那个也算成正确网络，
     * 结果是连错了网却显示「已连接」。
     */
    fun isConnectedToTarget(context: Context): Boolean =
        currentSsid(context) == targetSsid(context)

    /**
     * 连接教学专网。回调参数：(是否成功, 失败原因/提示文案)。
     * 回调在后台线程触发，调用方自己切主线程。
     */
    fun connect(context: Context, callback: (Boolean, String) -> Unit) {
        val ctx = context.applicationContext
        Thread {
            try {
                val (ok, msg) = connectBlocking(ctx)
                callback(ok, msg)
            } catch (e: Throwable) {
                L.e(TAG, "连接 WiFi 异常", e)
                callback(false, "连接失败：${e.message}")
            }
        }.apply { name = "wifi-connect"; isDaemon = true }.start()
    }

    private fun connectBlocking(ctx: Context): Pair<Boolean, String> {
        val ssid = targetSsid(ctx)
        val pwd = targetPassword(ctx)

        if (isConnectedToTarget(ctx)) {
            L.i(TAG, "已连接 $ssid，无需操作")
            return true to ""
        }

        val controller = DeviceControllerFactory.get()
        if (!controller.isBound()) {
            // ToBService 没绑上时 pbsConfigWifi 无从调用，先提示而不是静默失败
            L.e(TAG, "ToBService 未绑定，无法连接 WiFi")
            return false to "设备服务未就绪，请稍后重试"
        }

        L.i(TAG, "调用 pbsConfigWifi 连接 $ssid")
        val code = controller.configWifi(ssid, pwd)
        if (code != 0) {
            L.w(TAG, "pbsConfigWifi 失败 code=$code")
            // 失败时给出可视化入口，现场还能手动救一下
            openWifiSettings(ctx)
            return false to "连接失败，已打开 WiFi 设置"
        }

        // 返回 0 只代表「已受理」，实际关联 + 拿 IP 还要几秒，轮询确认
        if (waitForSsid(ctx, ssid, 15_000)) return true to ""

        L.w(TAG, "pbsConfigWifi 返回成功但未检测到目标网络")
        return false to "连接超时，请检查 WiFi 是否可用"
    }

    /** 轮询等待连上目标网络。 */
    private fun waitForSsid(ctx: Context, target: String, timeoutMs: Long): Boolean {
        val step = 500L
        var waited = 0L
        while (waited < timeoutMs) {
            if (currentSsid(ctx) == target) {
                L.i(TAG, "已连上 $target（等待 ${waited}ms）")
                return true
            }
            Thread.sleep(step)
            waited += step
        }
        L.w(TAG, "等待 $target 超时（${timeoutMs}ms），当前=${currentSsid(ctx)}")
        return false
    }

    private fun openWifiSettings(ctx: Context) {
        try {
            val intent = Intent(Settings.ACTION_WIFI_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
        } catch (e: Throwable) {
            L.w(TAG, "打开 WiFi 设置失败: ${e.message}")
        }
    }
}
