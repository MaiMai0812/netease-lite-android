package com.netease.lite.api

import com.netease.lite.model.SongUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 会员曲目换源（1.2.0）。
 *
 * ## 这个模块解决的问题
 *
 * 网易官方接口对 `fee=1`（会员专享）曲目，匿名会话一律回 `code=-110`，
 * 带上 `os=pc` cookie 也只给 45 秒试听片段。直链签名由服务端下发，
 * 客户端拿不到就没有 —— 这不是客户端能做手脚的地方。
 *
 * ## 所以「解锁 VIP」实际是怎么做的
 *
 * 逆向的那个 APK（包名 `com.raincat.dolby_beta`，杜比大喇叭 4.0.5，Xposed 模块）
 * **并没有破网易的加密**。它把 UnblockNeteaseMusic（`assets/UnblockNeteaseMusic.zip`）
 * 整个打包进去，用 `src/hook.js` 在 `/api/song/enhance/player/url` 附近挂钩子：
 *
 *  1. 一旦发现 `code != 200` 或响应里带 `freeTrialInfo`（= 只给片段），
 *     就拿「歌名 + 歌手」去别的音源搜同一首歌，取那条音源的直链；
 *  2. 把直链塞回网易那条响应的 `data[0].url` / `br` / `size` / `md5`，
 *     `code` 改 200、`freeTrialInfo` 清空；
 *  3. 播放器以为放的是网易的，其实放的是别家的音频。
 *
 * 也就是说：**这是换源，不是解密**。歌还是那首歌，但音频字节来自第三方。
 *
 * ## 为什么只保留了一条源
 *
 * 原项目的源列表是 kugou / kuwo / migu / bilibili / ytdlp / qq / joox…
 * 2026-11 逐条实测：
 *
 *  - kugou     搜索正常，tracker 只回 `{"status":2}`，三个 hash 全不给 url —— 失效
 *  - migu      搜索接口回 HTML 而不是 JSON —— 失效
 *  - bilibili  搜索 `code=0` 但 `result` 为空 —— 失效
 *  - qq        `SearchCgiService` 回 2001，`client_search_cp` 回 400 —— 失效
 *  - kuwo      能出直链，但**只搜得到伴奏 / 片段 / 翻唱**（周杰伦、陈奕迅的正版
 *              全被版权过滤），拿它当主力等于给用户放错歌 —— 不可用
 *
 * 唯一还稳的是原项目里那个叫 `pyncmd` 的兜底源（music-api.gdstudio.xyz）。
 * 它按网易 songId 直接换，不需要「搜歌名再比对时长」，天然避开匹配错歌，
 * 实测能拿到完整 FLAC（36 MB / 71 MB 的全曲，不是片段）。
 *
 * ## 诚实说明
 *
 * 这条源是第三方公益接口，随时可能挂或改协议。所以整条链路是**尽力而为**：
 * 拿不到就原样返回网易的失败结果，绝不编一个 url 出来。
 */
object Unblock {

    private const val GD_BASE = "https://music-api.gdstudio.xyz/api.php"

    /**
     * 每个音质档位依次尝试的换源码率，数字是接口自己的 `br` 单位（kbps）。
     *
     * 说明：查的时候传 `999` 表示「要无损」，回来的时候 `br` 是实际码率
     * （1702 这种 = 1702kbps 的 FLAC）。所以「要什么档」和「拿到什么档」
     * 是两回事，返回结果的 `level` 以实际容器为准。
     */
    private val BR_FOR_QUALITY: Map<String, List<String>> = mapOf(
        "standard" to listOf("320", "128"),
        "higher" to listOf("320", "128"),
        "exhigh" to listOf("320", "128"),
        "lossless" to listOf("999", "320"),
    )

    private const val TIMEOUT_MS = 12_000

    /**
     * 换源总闸。由 [Prefs] 里的设置驱动；关掉时 [Endpoints.songUrlV1] /
     * [Endpoints.songUrl] 的行为和 1.1.2 一模一样，一次外网都不发。
     */
    @Volatile
    var enabled: Boolean = false

    /**
     * 最近一次换源失败的原因，给界面显示用（1.2.0）。
     *
     * 为什么要这个：换源链路上每一层都把异常吞成 null（这是对的 —— 换源是可选
     * 增强，不能让它把播放/下载主链路拖垮）。但代价是「为什么没换成」完全查不
     * 出来：用户只看到「需要会员或付费」，开发这边也拿不到任何线索，只能靠猜。
     * 实测排查这条 bug 时就卡在这里（2026-11，安卓端换源全挂而电脑端正常）。
     *
     * 现在把最后一层的原因留在这里，下载失败的提示语里会带上它。
     */
    @Volatile
    var lastError: String = ""
        private set

    /**
     * 取流结果的后处理：需要且能换源就换，否则原样返回。
     *
     * 只在三种情况下动手，其余一律原样返回：
     *   - 开关关着（用户没要这个功能）
     *   - 网易已经给了**整首**（url 有、没有 trial）—— 官方源永远优先，
     *     绝不能用第三方音频顶掉能正常播放的歌
     *   - 换源也拿不到（[findReplacement] 返回 null）
     */
    suspend fun maybeReplace(info: SongUrl, quality: String): SongUrl {
        if (!enabled) return info
        if (info.ok && !info.trial) return info
        val got = try {
            findReplacement(info.id, quality)
        } catch (_: Throwable) {
            null
        }
        return got ?: info
    }

    /**
     * 给一首拿不到整首的歌找替代直链。
     *
     * 调用方传进来的应该是**已经失败**的网易结果；这里只负责「再试一次别的路」。
     * 返回 null = 没能换源，调用方原样返回网易的结果。
     */
    suspend fun findReplacement(id: Long, quality: String): SongUrl? = withContext(Dispatchers.IO) {
        lastError = ""
        val order = BR_FOR_QUALITY[quality] ?: BR_FOR_QUALITY.getValue("exhigh")
        for (br in order) {
            val got = querySource(id, br) ?: continue
            val probed = probeSource(got) ?: continue
            lastError = ""
            return@withContext SongUrl(
                id = id,
                url = probed.url,
                br = got.br,
                size = probed.size,
                // 直链变了，网易那个 md5 就作废了 —— 留着会让下载去校验一个对不上的值
                md5 = null,
                // 容器以实际字节为准（probeSource 验过魔数）
                type = probed.type,
                level = if (probed.type == "flac") "lossless" else "exhigh",
                fee = 0,
                trial = false,
                playable = true,
                code = 200,
                // 换源标记。界面要能如实告诉用户「这首放的不是网易的音频」，
                // 否则出了问题根本查不出来。
                src = "unblock",
            )
        }
        // 所有档位都试完了：lastError 由下面几层各自写好原因，这里只兜个底。
        if (lastError.isEmpty()) lastError = "换源接口没有这首的音源"
        null
    }

    /** 一次换源请求的中间结果。 */
    private data class Raw(val url: String, val br: Int, val size: Long)
    private data class Probed(val url: String, val size: Long, val type: String?)

    /**
     * 问一次换源接口，返回 `{url, br, size}` 或 null。
     *
     * 任何异常都吞成 null —— 换源是可选增强，它挂了不能让播放主链路跟着抛。
     * 失败原因写进 [lastError]，不然排查时完全没有线索。
     */
    private fun querySource(id: Long, wantBr: String): Raw? {
        val url = "$GD_BASE?types=url&source=netease&id=$id&br=$wantBr"
        val body = getText(url)
        if (body == null) {
            lastError = "换源接口连不上（网络或 TLS 失败）"
            return null
        }
        val j = try {
            JSONObject(body)
        } catch (_: Throwable) {
            // 这里正是实测踩过的坑：服务器回了 gzip 字节，不是 JSON。
            val hex = body.take(24).toByteArray().joinToString(" ") { String.format("%02x", it) }
            lastError = "换源接口返回的不是 JSON（前 24 字节: $hex）"
            return null
        }
        val link = j.optString("url")
        if (!link.startsWith("http")) {
            lastError = "换源接口没有这首的音源"
            return null
        }
        val brj = j.optInt("br", 0)
        // 接口在「它也没有这首」时会回 url 为空 / br 为 0，上面已经挡掉。
        if (brj <= 0) {
            lastError = "换源接口回了空码率"
            return null
        }
        return Raw(link, brj, j.optLong("size", 0L))
    }

    /**
     * 探一下直链是不是真的能下、是不是整首。
     *
     * 为什么必须探：换源接口给的 url 会重定向到网易 CDN，CDN 对某些区域可能回
     * 403、也可能只回一段。只看接口的 `size` 字段会骗人（那是它记账的数字）。
     * 所以拿 Range 要前 8 KB，用 `Content-Range` 里的总长核对。
     *
     * 不探的代价：把一个打不开的 url 交回播放器，用户看到的报错是「播放失败」
     * 而不是「换源没换成」，排查时会往错的方向找。
     */
    private fun probeSource(raw: Raw): Probed? {
        val res = httpGet(raw.url, range = "bytes=0-8191")
        if (res == null) {
            lastError = "换源直链探测失败（连不上）"
            return null
        }
        if (res.code != 200 && res.code != 206) {
            lastError = "换源直链探测返回 HTTP ${res.code}"
            return null
        }

        val total = res.contentRange.substringAfterLast('/', "")
            .toLongOrNull()
            ?: res.contentLength.takeIf { it > 0 }
            ?: raw.size
        if (total <= 0) {
            lastError = "换源直链拿不到文件长度"
            return null
        }

        val head = res.head
        val isFlac = head.size >= 4 &&
            head[0] == 'f'.code.toByte() && head[1] == 'L'.code.toByte() &&
            head[2] == 'a'.code.toByte() && head[3] == 'C'.code.toByte()
        val isMp3 = (head.size >= 3 && head[0] == 'I'.code.toByte() &&
            head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) ||
            (head.size >= 2 && (head[0].toInt() and 0xff) == 0xff &&
                ((head[1].toInt() and 0xff) and 0xe0) == 0xe0)

        // 只认得出容器才敢替换：认不出的字节塞给播放器多半是噪音
        val type = when {
            isFlac -> "flac"
            isMp3 -> "mp3"
            else -> {
                val hex = head.take(8).joinToString(" ") { String.format("%02x", it) }
                lastError = "换源的音频格式认不出来（前 8 字节: $hex）"
                return null
            }
        }
        return Probed(raw.url, total, type)
    }

    private class HttpResult(
        val code: Int,
        val head: ByteArray,
        val contentRange: String,
        val contentLength: Long,
    )

    private fun httpGet(url: String, range: String? = null): HttpResult? {
        var conn: HttpURLConnection? = null
        return try {
            var current = url
            var redirects = 0
            while (true) {
                conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    instanceFollowRedirects = false
                    setRequestProperty("user-agent", "netease-lite-android/1.2.0")
                    setRequestProperty("accept", "application/json, audio/*;q=0.8, */*;q=0.5")
                    /**
                     * ⚠️ `identity` 必须**无条件**发，不能只在 Range 请求里发。
                     *
                     * 换源走的是 Cloudflare（`music-api.gdstudio.xyz`），它会看
                     * `Accept-Encoding` 决定要不要压。不显式声明时，Android 的
                     * HttpURLConnection 会自己补一个 `gzip`，然后**不一定**帮我们
                     * 解压 —— 实测（2026-11）拿回来的就是 205 字节的
                     * `1f 8b 08 00 ...` 原始 gzip 流。那段字节不是 JSON，
                     * `JSONObject()` 直接抛，`querySource` 于是返回 null，
                     * 整条换源链路静默失败 —— 用户看到的正是「安卓端下不了，
                     * 电脑端却行」。
                     *
                     * 显式要 identity 之后，Cloudflare 直接回明文 JSON（237 字节）。
                     * 下面还有一层 gzip 兜底解压，双保险。
                     */
                    setRequestProperty("accept-encoding", "identity")
                    if (range != null) setRequestProperty("range", range)
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("location")
                    conn.disconnect()
                    if (loc.isNullOrEmpty() || redirects >= 3) return null
                    current = URL(URL(current), loc).toString()
                    redirects++
                    continue
                }
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val raw = stream?.let { readHead(it, 8192) } ?: ByteArray(0)
                // 兜底：万一服务器无视 identity 仍然压缩了，这里解一次。
                val encoding = (conn.getHeaderField("content-encoding") ?: "").lowercase()
                val head = if (encoding.contains("gzip") || isGzipMagic(raw)) gunzip(raw) ?: raw else raw
                return HttpResult(
                    code = code,
                    head = head,
                    contentRange = conn.getHeaderField("content-range") ?: "",
                    contentLength = (conn.getHeaderField("content-length") ?: "").toLongOrNull() ?: 0L,
                )
            }
            @Suppress("UNREACHABLE_CODE")
            null
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) { }
        }
    }

    /** gzip 魔数 `1f 8b`。服务器不管 Accept-Encoding 直接压的情况只靠头判断不够稳。 */
    private fun isGzipMagic(b: ByteArray): Boolean =
        b.size >= 2 && (b[0].toInt() and 0xff) == 0x1f && (b[1].toInt() and 0xff) == 0x8b

    /**
     * 解一段 gzip。
     *
     * 注意 [readHead] 只读了前 8 KB —— 对换源那点 JSON 够用，但如果服务器把
     * 长响应压缩了，截断后的流解压会抛。所以这里吞掉异常返回 null，让调用方
     * 退回原始字节（至少还能看出不是 JSON，而不是凭空崩掉）。
     */
    private fun gunzip(data: ByteArray): ByteArray? = try {
        java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(data)).use { it.readBytes() }
    } catch (_: Throwable) {
        null
    }

    private fun getText(url: String): String? {
        val res = httpGet(url) ?: return null
        if (res.code !in 200..299) return null
        return try {
            String(res.head, Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readHead(stream: java.io.InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(2048)
        var total = 0
        while (total < max) {
            val n = stream.read(buf, 0, minOf(buf.size, max - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }
}
