package com.netease.lite.api

import com.netease.lite.model.SongUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 会员曲目换源（1.2.0，1.2.4 起改为多源）。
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
 * ## 为什么改成多源（1.2.4）
 *
 * 1.2.0～1.2.3 只有一条源（`music-api.gdstudio.xyz`）。2026-12-10 实测这条源
 * 整体挂掉：站点根 `https://music.gdstudio.xyz/` 还是 200，但 API 子域对任何
 * 请求都回 **HTTP 521**（Cloudflare「Web server is down」，响应体是
 * `error code: 521` 纯文本）。[querySource] 在状态码校验处返回 null，
 * [findReplacement] 返回 null，[maybeReplace] 原样退回网易的 `fee:1` 空 URL
 * 结果 —— 用户看到的就是「点了会员曲还是提示需要会员或付费」，而设置里那个
 * 开关明明是开的。电脑端 `electron/api/unblock.js` 是同一份逻辑、同一个域名，
 * 所以两端同时坏。
 *
 * 现在的做法是**列表 + 逐条降级**，任何一条挂了自动换下一条：
 *
 *  ① gdstudio（原始 pyncmd 源）—— 按 songId 直接换，能给无损 FLAC，走 JSON。
 *    目前 521，保留在列表里是因为公益接口常会自己恢复；恢复后它仍是最好
 *    的那条（不需要搜歌名比对，天然避开放错歌）。
 *  ②③ Meting 兼容接口（injiahow / qijieya）—— 也是按网易 songId 换，
 *    `type=url` 直接 302 到网易 CDN 的 mp3 直链。同样不需要搜歌名，
 *    不存在「匹配到翻唱」的风险。
 *
 * ## 为什么不能「谁先回用谁」
 *
 * 不同源对同一首 `fee=1` 曲目给的**完整度不一样**。2026-12-10 实测同一首
 * （id 2074462291，约 3 分 40 秒）：
 *
 *  - `api.qijieya.cn` → `Content-Range: bytes 0-8191/9565040`（9.5 MB，整首）
 *  - `api.injahow.cn` → `Content-Range: bytes 0-8191/481115`（481 KB，只有 30 秒）
 *
 * 481 KB 那条就是试听片段。谁先回就先信谁的话，用户会听到 30 秒然后以为软件
 * 坏了 —— 这比「换源失败」糟得多。所以同一档位把所有源都问一遍，取体积最大的
 * 那条；只有大到明显不可能是片段时才提前收工，省掉剩下的探测。
 *
 * ## 诚实说明
 *
 * 这几条都是第三方公益接口，随时可能挂或改协议。所以整条链路是**尽力而为**：
 * 拿不到就原样返回网易的失败结果，绝不编一个 url 出来。打开开关不会让「本来
 * 能放的歌」变差，只会让「本来放不了的歌」多几次机会。
 */
object Unblock {

    /**
     * 每个音源一条（1.2.5 起可在设置里增删，与桌面版同一套模型）。
     *
     * 自定义源统一用**地址模板**：`{id}` 换成歌曲 id，`{br}` 换成码率（可选）。
     * 这样用户加的 Meting / JSON 接口都走同一套逻辑，不需要改代码 ——
     * 桌面端 `electron/api/unblock.js` 的 `BUILTIN_SOURCES` 就是同一份定义。
     * `kind` 决定怎么解析响应，见 [querySource]。
     */
    data class Source(
        /** 诊断与提示用的稳定标识，也是去重键。 */
        val id: String,
        val name: String,
        /** 'json' = gdstudio；'meting' = Meting 兼容接口（302 / 200+JSON）。 */
        val kind: String,
        /** 地址模板，必须含 `{id}`。 */
        val url: String,
        val enabled: Boolean = true,
        val builtin: Boolean = false,
    )

    /** 内置三源。顺序即尝试顺序，与桌面版逐字一致。 */
    val BUILTIN_SOURCES: List<Source> = listOf(
        Source(
            id = "gdstudio",
            name = "GD Studio",
            kind = "json",
            url = "https://music-api.gdstudio.xyz/api.php?types=url&source=netease&id={id}&br={br}",
            builtin = true,
        ),
        Source(
            id = "injiahow",
            name = "Injiahow（Meting）",
            // Meting 的 302 后面是音频本体，绝不能跟随
            kind = "meting",
            url = "https://api.injiahow.cn/meting/?server=netease&type=url&id={id}",
            builtin = true,
        ),
        Source(
            id = "qijieya",
            name = "Qijieya（Meting）",
            kind = "meting",
            url = "https://api.qijieya.cn/meting/?server=netease&type=url&id={id}",
            builtin = true,
        ),
    )

    private val KINDS = setOf("json", "meting")

    /** 内置源的默认形态（全部启用）。设置页「恢复内置三源」也用它。 */
    fun builtinDefaults(): List<Source> = BUILTIN_SOURCES.map { it.copy(enabled = true) }

    /** 当前生效的源列表（含被用户停用的，顺序即尝试顺序）。 */
    @Volatile
    private var activeSources: List<Source> = builtinDefaults()

    /** 过滤非法项、去重、补默认值。空列表回落内置三源。 */
    private fun normalize(list: List<Source>?): List<Source> {
        if (list.isNullOrEmpty()) return builtinDefaults()
        val out = ArrayList<Source>()
        val seen = HashSet<String>()
        list.forEachIndexed { i, raw ->
            val url = raw.url.trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) return@forEachIndexed
            val id = raw.id.trim().ifEmpty { "custom-$i" }
            if (!seen.add(id)) return@forEachIndexed
            out.add(
                raw.copy(
                    id = id,
                    name = raw.name.trim().ifEmpty { "源 ${i + 1}" }.take(40),
                    kind = if (raw.kind in KINDS) raw.kind else "meting",
                    url = url,
                )
            )
        }
        return out.ifEmpty { builtinDefaults() }
    }

    /**
     * 覆盖当前源列表（[com.netease.lite.AppViewModel] 从 [com.netease.lite.data.Prefs]
     * 读出来交给这里）。传空 / 非法时回落到内置三源 —— 用户把源全删光不该等于把
     * 功能弄坏。
     */
    fun setSources(list: List<Source>?) {
        activeSources = normalize(list)
    }

    /** 给设置页 / 诊断用的一份拷贝。 */
    fun getSources(): List<Source> = activeSources

    /** 本次真正要试的源（停用的跳过）。 */
    private fun enabledSources(): List<Source> = activeSources.filter { it.enabled }

    /** 把 `{id}` / `{br}` 填进地址模板。 */
    private fun buildUrl(source: Source, songId: Long, br: String): String =
        source.url.replace("{id}", songId.toString()).replace("{br}", br)

    /** SharedPreferences 里存的是 JSON 字符串，这里解析成列表（坏数据回落内置三源）。 */
    fun parseJson(raw: String?): List<Source> {
        if (raw.isNullOrBlank()) return builtinDefaults()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<Source>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    Source(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        kind = o.optString("kind", "meting"),
                        url = o.optString("url"),
                        enabled = o.optBoolean("enabled", true),
                        builtin = o.optBoolean("builtin", false),
                    )
                )
            }
            normalize(out)
        } catch (_: Throwable) {
            builtinDefaults()
        }
    }

    /** 反向：列表存成 JSON 字符串。 */
    fun toJson(list: List<Source>): String {
        val arr = JSONArray()
        for (s in list) {
            arr.put(
                JSONObject().apply {
                    put("id", s.id)
                    put("name", s.name)
                    put("kind", s.kind)
                    put("url", s.url)
                    put("enabled", s.enabled)
                    put("builtin", s.builtin)
                }
            )
        }
        return arr.toString()
    }

    /**
     * 每个音质档位依次尝试的换源码率，数字是接口自己的 `br` 单位（kbps）。
     *
     * 只有 gdstudio 认这个参数；Meting 那两条不看 `br`，它们由服务端决定给什么
     * 码率，所以对它们来说这份列表只是「试几次」—— 实际第一次就会返回结果，
     * 拿到的容器与码率仍以 [probeSource] 实测为准。
     */
    private val BR_FOR_QUALITY: Map<String, List<String>> = mapOf(
        "standard" to listOf("320", "128"),
        "higher" to listOf("320", "128"),
        "exhigh" to listOf("320", "128"),
        "lossless" to listOf("999", "320"),
    )

    private const val TIMEOUT_MS = 12_000

    /** 「这个体积一看就是整首」的门槛（字节）。见类注释里 481 KB / 9.5 MB 的实测。 */
    private const val FULL_ENOUGH_BYTES = 4L * 1024 * 1024

    /** 一条直链至少要有这么大才考虑采用（低于这条线基本是片段或被截断）。 */
    private const val MIN_ACCEPT_BYTES = (1.2 * 1024 * 1024).toLong()

    /** 源之间体积差超过这个倍数，就认定大的是整首、小的是片段。 */
    private const val SIZE_RATIO = 1.2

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
     *
     * 顺序是「档位优先、源次之」：先拿最高档把每条源都问一遍，再降一档重来。
     * 这样能尽量给出无损而不是一上来就 320k。
     */
    suspend fun findReplacement(id: Long, quality: String): SongUrl? = withContext(Dispatchers.IO) {
        lastError = ""
        val order = BR_FOR_QUALITY[quality] ?: BR_FOR_QUALITY.getValue("exhigh")
        val wantType = if (quality == "lossless") "flac" else null

        for (br in order) {
            // 这一档把所有源都问一遍，最后挑体积最大的那条 —— 先回不代表更完整。
            val probed = ArrayList<Probed>()
            for (source in enabledSources()) {
                val got = querySource(source, id, br) ?: continue
                val p = probeSource(got, wantType) ?: continue
                probed.add(p)
                // 已经拿到一个明显是整首的体积，就没必要再问剩下的源了 ——
                // 每条源都要多花一次网络往返，播放是等着的。
                if (p.size >= FULL_ENOUGH_BYTES) break
            }
            if (probed.isEmpty()) continue

            // 体积最大的那条。次要判据是容器（要无损时优先 flac，其余 mp3 更稳）。
            val best = probed.sortedWith { a, b ->
                val ratio = b.size.toDouble() / maxOf(a.size, 1L)
                when {
                    ratio > SIZE_RATIO || 1 / ratio > SIZE_RATIO -> (b.size - a.size).toInt()
                    wantType != null && a.type == wantType && b.type != wantType -> -1
                    wantType != null && b.type == wantType && a.type != wantType -> 1
                    else -> (b.size - a.size).toInt()
                }
            }.first()

            // 连最大那条都小得可疑：宁可报「没换成」，也不要给用户放一段 30 秒的
            // 试听却让他以为下好了整首。下一档还会再试一次（低码率体积更小，
            // 所以这里只在「高码率也算不出整首」时才真正落到失败）。
            if (best.size < MIN_ACCEPT_BYTES) {
                if (br == order.last()) {
                    if (lastError.isEmpty()) lastError = "换源只拿到 ${best.size / 1024} KB 的片段，不是整首"
                    return@withContext null
                }
                continue
            }

            lastError = ""
            return@withContext SongUrl(
                id = id,
                url = best.url,
                br = best.br,
                size = best.size,
                // 直链变了，网易那个 md5 就作废了 —— 留着会让下载去校验一个对不上的值
                md5 = null,
                // 容器以实际字节为准（probeSource 验过魔数）
                type = best.type,
                level = if (best.type == "flac") "lossless" else "exhigh",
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

    /** 一次换源请求的中间结果。`source` 只用于诊断。 */
    private data class Raw(val url: String, val br: Int, val size: Long, val source: String)

    /** 探测过的直链。`type` 是从魔数认出来的真实容器。 */
    private data class Probed(
        val url: String,
        val br: Int,
        val size: Long,
        val type: String,
        val source: String,
        /** 想要 flac 却拿到 mp3 之类的降档标记。 */
        val downgraded: Boolean,
    )

    /**
     * 问一条源要直链，返回 `{url, br, size}` 或 null。
     *
     * 任何异常都吞成 null —— 换源是可选增强，它挂了不能让播放主链路跟着抛。
     * 失败原因写进 [lastError]，不然排查时完全没有线索；但**多条源都失败时只
     * 保留最后一条的原因**，因为前一条挂了通常就是「这条源不行」，真正该看的
     * 是全都试完之后的状态。
     */
    private fun querySource(source: Source, songId: Long, wantBr: String): Raw? {
        val url = buildUrl(source, songId, wantBr)
        // Meting 的 302 指向音频本体：跟随就等于把整首 mp3 拉下来
        val follow = source.kind != "meting"
        val res = httpGet(url, follow = follow)
        if (res == null) {
            lastError = "${source.id} 连不上（网络或 TLS 失败）"
            return null
        }
        // gdstudio 用 521/502 表示「后端挂了」；Meting 那两条用 5xx 表示同类问题。
        // 只要不是 2xx/3xx 就直接判这条源没戏，交给下一条。
        if (res.code !in 200..399) {
            lastError = "${source.id} 返回 HTTP ${res.code}"
            return null
        }

        val link = pickUrl(res)
        if (link.isEmpty()) {
            lastError = "${source.id} 没有给出直链"
            return null
        }

        // gdstudio 会带 `br` / `size`；Meting 不带，先记 0，最后由 probeSource 实测兜底。
        var br = 0
        var size = 0L
        val text = try {
            String(res.head, Charsets.UTF_8).trim()
        } catch (_: Throwable) {
            ""
        }
        if (text.startsWith("{")) {
            try {
                val j = JSONObject(text)
                br = j.optInt("br", 0)
                size = j.optLong("size", 0L)
            } catch (_: Throwable) {
                // 保持 0：Meting 有些部署会回 200 + 纯文本 url，不是 JSON
            }
        }
        return Raw(link, br, size, source.id)
    }

    /**
     * 从一个响应里挑出音频直链。
     *
     * 三种形态都要认（实测都出现过）：
     *  - 302：`Location` 就是直链（Meting 的 `type=url` 标准行为）
     *  - 200 + JSON：`{"url": "..."}` 或 `[{"url": "..."}]`（Meting 某些部署）
     *  - 200 + 纯文本：整个 body 就是直链
     *
     * 只认 `http(s)://` 开头的东西，避免把错误页 / HTML 当成直链塞给播放器。
     */
    private fun pickUrl(res: HttpResult): String {
        val loc = res.location.trim()
        if (loc.startsWith("http://") || loc.startsWith("https://")) return loc

        val text = try {
            String(res.head, Charsets.UTF_8).trim()
        } catch (_: Throwable) {
            ""
        }
        if (text.isEmpty()) return ""

        // JSON 形态
        if (text.startsWith("{") || text.startsWith("[")) {
            val candidate = try {
                when (val node = if (text.startsWith("{")) JSONObject(text) else JSONArray(text)) {
                    is JSONObject -> node.optString("url")
                    is JSONArray -> if (node.length() > 0) node.optJSONObject(0)?.optString("url") ?: "" else ""
                    else -> ""
                }
            } catch (_: Throwable) {
                ""
            }
            if (candidate.startsWith("http://") || candidate.startsWith("https://")) return candidate
            return ""
        }

        // 纯文本形态：整个 body 就是一条 url。HTML 错误页会被下面的前缀判断挡掉。
        if (text.startsWith("http://") || text.startsWith("https://")) return text
        return ""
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
    private fun probeSource(raw: Raw, wantType: String?): Probed? {
        // 直链不需要跟随重定向：真跟随就等于把整首下载一遍
        val res = httpGet(raw.url, range = "bytes=0-8191", follow = false)
        if (res == null) {
            lastError = "${raw.source} 的直链探测连不上"
            return null
        }
        if (res.code != 200 && res.code != 206) {
            lastError = "${raw.source} 的直链探测返回 HTTP ${res.code}"
            return null
        }

        val total = res.contentRange.substringAfterLast('/', "").toLongOrNull()
            ?: res.contentLength.takeIf { it > 0 }
            ?: raw.size
        if (total <= 0) {
            lastError = "${raw.source} 的直链拿不到文件长度"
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
                lastError = "${raw.source} 的音频格式认不出来（前 8 字节: $hex）"
                return null
            }
        }
        val br = if (raw.br > 0) raw.br else if (type == "flac") 999 else 320
        return Probed(
            url = raw.url,
            br = br,
            size = total,
            type = type,
            source = raw.source,
            downgraded = wantType != null && wantType != type,
        )
    }

    private class HttpResult(
        val code: Int,
        /** 最多前 8 KB 的响应体（已经解过 gzip）。 */
        val head: ByteArray,
        val location: String,
        val contentRange: String,
        val contentLength: Long,
    )

    /**
     * 发一次 GET。
     *
     * @param follow 是否跟随 3xx。Meting 的 302 后面是音频本体，**不能**跟随；
     *   探测直链时同理。只有 gdstudio 的 JSON 接口需要跟（它偶尔跳到别的域名）。
     */
    private fun httpGet(url: String, range: String? = null, follow: Boolean = true): HttpResult? {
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
                    setRequestProperty("user-agent", "netease-lite-android/1.2.4")
                    setRequestProperty("accept", "application/json, audio/*;q=0.8, */*;q=0.5")
                    /**
                     * ⚠️ `identity` 必须**无条件**发，不能只在 Range 请求里发。
                     *
                     * 换源走的是 Cloudflare（`music-api.gdstudio.xyz` 与两条 Meting
                     * 源都在它后面），它会看 `Accept-Encoding` 决定要不要压。不显式
                     * 声明时，Android 的 HttpURLConnection 会自己补一个 `gzip`，然后
                     * **不一定**帮我们解压 —— 实测（2026-11）拿回来的就是 205 字节的
                     * `1f 8b 08 00 ...` 原始 gzip 流。那段字节不是 JSON，
                     * `JSONObject()` 直接抛，整条换源链路静默失败 —— 用户看到的正是
                     * 「安卓端下不了，电脑端却行」。
                     *
                     * 显式要 identity 之后，Cloudflare 直接回明文 JSON（237 字节）。
                     * 下面还有一层 gzip 兜底解压，双保险。
                     */
                    setRequestProperty("accept-encoding", "identity")
                    if (range != null) setRequestProperty("range", range)
                }
                val code = conn.responseCode
                val loc = conn.getHeaderField("location") ?: ""
                if (code in 300..399) {
                    conn.disconnect()
                    if (!follow || loc.isEmpty() || redirects >= 3) {
                        // 不跟随的场合：把 3xx 原样回报，`Location` 就是直链
                        return HttpResult(
                            code = code,
                            head = ByteArray(0),
                            location = loc,
                            contentRange = "",
                            contentLength = 0L,
                        )
                    }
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
                    location = loc,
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
