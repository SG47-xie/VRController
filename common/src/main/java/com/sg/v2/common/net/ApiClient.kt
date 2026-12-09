package com.sg.v2.common.net

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.sg.v2.common.config.AppConfig
import com.sg.v2.common.util.L
import com.sg.v2.common.util.SignUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * HTTP 接口客户端。
 *
 * 所有走 HTTP 的业务请求（拉取课件列表、换取 AccessToken）都从这里出去，
 * 统一做三件事：拼 URL、注入鉴权头、兜住异常。
 *
 * 之所以统一在一处做鉴权，是因为签名带时间戳，每个请求都必须现算一次；
 * 如果散落在各个调用点，很容易出现「某个接口忘了加 sign」这种只在
 * 现场才暴露的问题。
 *
 * 注意这里**不做重试**：失败就返回 null，由调用方决定是否重来。
 * 自动重试会掩盖真实故障（比如配置里的服务器地址写错），排查时反而更麻烦。
 */
class ApiClient(private val context: Context) {
    private val tag = "ApiClient"
    private val gson = Gson()

    /**
     * 连接超时 10s、读超时 30s。
     *
     * 读超时给到 30s 是因为课件列表接口在资源多的时候响应偏慢，
     * 太短会在弱网课堂上频繁失败；而连接超时压到 10s，
     * 是为了让「服务器地址不可达」这种情况能快速暴露出来。
     */
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /**
     * 注入公共请求头与鉴权头。
     *
     * 配置里 accessKey 为空时**只发 Accept**，不带任何鉴权字段——
     * 这对应「设备还没被分配账号」的初始状态，此时服务端只放行公开接口。
     * 不能因为 key 为空就发空字符串的签名头，那会被服务端当成签名错误直接拒绝。
     */
    private fun headers(builder: Request.Builder) {
        val cfg = AppConfig.getConfig(context)
        val ts = SignUtil.timeStamp()
        builder.addHeader("Accept", "*/*")
        if (cfg.accessKey.isNotBlank()) {
            builder.addHeader("accessKey", cfg.accessKey)
            builder.addHeader("accessSecret", cfg.accessSecret)
            builder.addHeader("timeStamp", ts)
            builder.addHeader("sign", SignUtil.sign(cfg.accessKey, cfg.accessSecret, ts))
        }
    }

    /**
     * 发起 GET 请求，返回原始响应体。
     *
     * URL 由配置里的 httpUrl 与传入的 path 拼接，两边的 `/` 都做了归一化，
     * 避免配置末尾带斜杠时拼出 `//` 这种路径。
     *
     * 失败一律返回 null 并记日志，不抛给上层：HTTP 失败在课堂上属于常态
     * （断网、服务器重启），调用方通常只关心「有没有拿到数据」。
     */
    suspend fun get(path: String): String? = withContext(Dispatchers.IO) {
        try {
            val url = AppConfig.getConfig(context).httpUrl.trimEnd('/') + "/" + path.trimStart('/')
            val req = Request.Builder().url(url).also { headers(it) }.build()
            client.newCall(req).execute().use { resp -> resp.body?.string() }
        } catch (e: Exception) {
            L.e(tag, "GET 失败: $path", e)
            null
        }
    }

    /**
     * 以 JSON 形式 POST，返回原始响应体。
     *
     * 请求体用 Gson 序列化传入的任意对象，Content-Type 固定
     * `application/json; charset=utf-8`——服务端按 UTF-8 解析，
     * 少了 charset 中文课件名会变乱码。
     */
    suspend fun postJson(path: String, body: Any): String? = withContext(Dispatchers.IO) {
        try {
            val url = AppConfig.getConfig(context).httpUrl.trimEnd('/') + "/" + path.trimStart('/')
            val json = gson.toJson(body)
            val rb = json.toRequestBody("application/json; charset=utf-8".toMediaType())
            val req = Request.Builder().url(url).post(rb).also { headers(it) }.build()
            client.newCall(req).execute().use { resp -> resp.body?.string() }
        } catch (e: Exception) {
            L.e(tag, "POST 失败: $path", e)
            null
        }
    }

    /**
     * 用设备 SN 换取 AccessToken。
     *
     * 服务端返回结构为 `{ code, data: { AccessToken } }`，只有 `code == 0` 才算成功。
     * 这里对每一层都做空判断：接口异常时 data 可能整个缺失，
     * 直接链式取值会抛 NPE，而调用方拿 null 就能走降级逻辑。
     */
    suspend fun getAccessToken(deviceSn: String): String? {
        val raw = get("VR/GetAccessTokenForVR?DeviceSN=$deviceSn") ?: return null
        return try {
            val obj = gson.fromJson(raw, JsonObject::class.java) ?: return null
            val code = obj.get("code")?.asInt ?: -1
            if (code != 0) return null
            obj.getAsJsonObject("data")?.get("AccessToken")?.asString
        } catch (e: Exception) {
            L.e(tag, "解析 AccessToken 失败", e)
            null
        }
    }
}
