package com.sg.v2.common.util

import java.security.MessageDigest

/**
 * 服务端接口的签名工具。
 *
 * 签名算法由服务端约定，**不能随意改动**，否则所有需要鉴权的接口会统一返回
 * 签名错误。规则是双层 MD5：
 *
 * ```
 * inner = MD5(accessKey + accessSecret + timeStamp)   // 32 位大写
 * sign  = MD5(accessKey + inner)                      // 32 位大写
 * ```
 *
 * 注意内层结果要**先转成大写十六进制字符串**再参与外层拼接，
 * 而不是拿 MD5 的原始字节数组去拼。这一点搞错的话，服务端一定验不过。
 */
object SignUtil {

    /**
     * 计算 MD5 并转成 32 位大写十六进制。
     *
     * 用逐字节 `and 0xFF` 而不是 `Integer.toHexString(b.toInt())`：
     * Kotlin 的 Byte 是有符号的，负数直接转 int 会得到 `ffffffxx` 这种
     * 8 位补码串，导致结果长度不定、签名必然错。
     * 小端补零（`v < 16` 时补 '0'）同样必须，否则 `0x0a` 会变成 "a" 而不是 "0a"。
     */
    private fun md5Upper(input: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(input.toByteArray())
        return buildString(bytes.size * 2) {
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                if (v < 16) append('0')
                append(Integer.toHexString(v).toUpperCase())
            }
        }
    }

    /**
     * 生成请求签名。
     *
     * @param accessKey 配置里的 accessKey，同时参与内外两层运算
     * @param accessSecret 配置里的 accessSecret，只参与内层
     * @param timeStamp [timeStamp] 生成的秒级时间戳，必须与请求头里的 timeStamp 一致，
     *                  否则服务端会用不同时间戳复算导致校验失败
     */
    fun sign(accessKey: String, accessSecret: String, timeStamp: String): String =
        md5Upper(accessKey + md5Upper(accessKey + accessSecret + timeStamp))

    /**
     * 当前秒级时间戳。
     *
     * 用秒而不是毫秒，是服务端约定的口径；同时服务端一般会校验时间偏移
     * （通常允许几分钟），所以设备时间必须校准过，否则签名会被判为过期。
     */
    fun timeStamp(): String = (System.currentTimeMillis() / 1000L).toString()
}
