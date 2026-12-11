package com.netease.lite.api

import com.netease.lite.model.Album
import com.netease.lite.model.Artist
import com.netease.lite.model.ArtistProfile
import com.netease.lite.model.Comment
import com.netease.lite.model.Lyrics
import com.netease.lite.model.Playlist
import com.netease.lite.model.QuotedComment
import com.netease.lite.model.Radio
import com.netease.lite.model.Song
import com.netease.lite.model.SongUrl
import com.netease.lite.model.User
import com.netease.lite.model.httpsUrl
import com.netease.lite.model.parseArtistProfile
import com.netease.lite.model.parseLyrics
import com.netease.lite.model.parsePlaylist
import com.netease.lite.model.parseRadio
import com.netease.lite.model.parseSong
import com.netease.lite.model.parseSongs
import com.netease.lite.model.parseUser
import android.webkit.CookieManager
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * 把用户敲进来的手机号收拾成 11 位大陆号码。
 *
 * 用户很自然地会带 `+86` / `0086` / 空格 / 连字符粘贴，而登录页输入框为了光标不乱
 * 只留了数字（见 `Shell.kt` 的 `keepDigits`）—— 于是 `+86 13231907664` 到接口层
 * 时变成 13 位 `8613231907664`，服务端直接回 code 400「手机号码不符合规范」。
 * 这类号码不是「格式不对」，只是多了个国际区号，剥掉就行。
 */
internal fun normalizePhone(raw: String): String {
    val digits = raw.filter { it.isDigit() }
    return when {
        digits.length == 15 && digits.startsWith("0086") -> digits.drop(4)
        digits.length == 13 && digits.startsWith("86") -> digits.drop(2)
        else -> digits
    }
}

/** 11 位、以 1 开头 —— 只用来在发短信**之前**拦一次，省掉一次必然失败的网络往返。 */
internal fun looksLikeMainlandPhone(national: String): Boolean =
    national.length == 11 && national.startsWith("1")

/**
 * 网易云接口一览（`netease-lite\electron\api\endpoints.js` 的 Kotlin 移植）。
 *
 * 只搬 Android 客户端用得到的那些：浏览、搜索、播放取流、歌词、评论、收藏、
 * 歌单增删、登录。桌面版里的下载队列、本地索引、小窗、皮肤等属于壳层能力，
 * 不在这里。
 *
 * 路径前缀的坑（沿用桌面版注释）：[Client.post] 自带 `/weapi` 前缀，
 * 所以走加密 POST 的路径必须写 `/v1/...` 或 `/v3/...`；写成 `/api/v1/...`
 * 会变成 `/weapi/api/v1/...` → 404 接口未找到，而且会被 tryPost 吞掉、静默少数据。
 */
object Endpoints {

    /** 音质档位表。hires 已并入 lossless（桌面版 m36690 第④点的结论）。 */
    val QUALITY: Map<String, Pair<Int, String>> = mapOf(
        "standard" to (128000 to "standard"),
        "higher" to (192000 to "higher"),
        "exhigh" to (320000 to "exhigh"),
        "lossless" to (999000 to "lossless"),
    )

    const val DEFAULT_QUALITY = "exhigh"

    val QUALITY_LABEL: Map<String, String> = mapOf(
        "standard" to "标准",
        "higher" to "较高",
        "exhigh" to "极高",
        "lossless" to "无损",
    )

    /**
     * 请求失败时统一返回的形状。
     *
     * 桌面版这里有个真 bug（m36690 第①点）：`(j.data || [])[0] || {}` 让断网时
     * 拿到 `url = null, fee = undefined`，界面就报成「无版权或已下架」。
     * 所以这里显式带 `failed = true`，让调用方能区分「网络没问到」与「服务端说没有」。
     */
    private fun transportFailure(id: Long, j: JSONObject, extra: SongUrl = SongUrl(id)): SongUrl =
        extra.copy(
            id = id,
            url = null,
            failed = true,
            code = j.optInt("code", -1),
            message = j.optString("message").ifEmpty { "网络请求失败" },
        )

    /**
     * 取流地址统一补成 https（另一处同样的逻辑在 `model.httpsUrl`）。
     *
     * 网易云的一部分音频 CDN（`m7xx.music.126.net`）只会回纯 http 地址，而
     * Android 9 起默认禁止明文流量 —— ExoPlayer 报的是
     * `Cleartext HTTP traffic to m701.music.126.net not permitted`，界面上
     * 就成了一按播放就跳到下一首。这些域名的 https 是通的，换掉协议即可。
     *
     * 桌面版（Electron）也做同一件事：`electron\download.js` 里那句
     * `String(info.url).replace(/^http:\/\//i, 'https://')`。两端口径必须一致，
     * 否则同一首歌桌面版能放、手机放不了。
     */
    private fun streamUrl(raw: String): String? =
        httpsUrl(raw).ifEmpty { null }

    /**
     * 从 `data[0]` 里取播放直链，**必须走这里**，不要直接 `optString("url")`。
     *
     * ## 为什么（2026-11 的真实事故）
     *
     * 网易对会员曲（`fee=1`）在 `/api/song/enhance/player/url` 一族里回的是
     * JSON `"url": null`。而 Android 的 `JSONObject.optString("url")` 遇到 JSON
     * null 返回的是**字面量字符串 `"null"`**，不是空串。于是：
     *
     *   1. `httpsUrl("null")` 原样返回 `"null"`，`ifEmpty{}` 兜不住 →
     *      `SongUrl.url = "null"`；
     *   2. `ok = !url.isNullOrEmpty()` → **true**；
     *   3. [Unblock.maybeReplace] 第一道闸 `if (info.ok && !info.trial) return info`
     *      直接把结果放行 —— **换源一次都没跑**；
     *   4. 播放器把 `"null"` 当相对路径交给 `FileDataSource`，报
     *      `FileNotFoundException: null: open failed: ENOENT`，界面上是
     *      「Source error」，还因为 ok=true 一路跳到下一首。
     *
     * 桌面端没这个坑（JS 里 `d.url || null` 就是真 null），所以表现为
     * 「电脑能下、手机下不了」。`textOrNull` 早就把 `"null"` 归一化掉了，
     * 只是取 url 时没用它 —— 现在统一从这里走。
     */
    private fun streamOf(d: JSONObject): String? =
        textOrNull(d, "url")?.let { streamUrl(it) }

    /**
     * 取一个「可能为 JSON null」的文本字段。
     *
     * Android 的 `JSONObject.optString(key)` 在值是 JSON `null` 时返回的是
     * **字面量字符串 `"null"`**（`JSONObject.NULL.toString()`），`.ifEmpty{}` 兜不住，
     * 于是这个 "null" 会一路当成真值传下去：下载失败提示因此印成
     * 「只能取到专属格式（.null），无法下载」，而不是「暂无版权或已下架」
     * （用户 m04384 第②点）。这里统一把空串与 "null" 都当没有值。
     */
    private fun textOrNull(o: JSONObject, key: String): String? =
        o.optString(key).takeIf { it.isNotEmpty() && it != "null" }

    // ------------------------------------------------------------ 账号

    /**
     * 当前登录状态。未登录（含票据过期）时返回 null。
     *
     * 与别处一律用 [Client.tryGet] 不同，这里**故意让异常抛出去** ——
     * `tryGet` 会把断网 / 超时吞成 `{code:-1}`，于是「网络断了」和「账号过期了」
     * 在返回值里长得一模一样（都是没有 profile）。启动自检拿这个结论去清登录态，
     * 就等于一次地铁进隧道把账号踢下线。
     *
     * 只有服务端**明确**说这份票据没有账号时才算未登录：
     *   - `code 200` + `profile: null`（实测过期就是这个形状，见桌面版 `endpoints.js`）
     *   - `code 301`（另一种「未登录」写法）
     * 其余情况（断网、超时、`-462` 风控、响应缺 `profile` 字段）一律抛，交给调用方
     * 保留原状态。
     */
    suspend fun account(): User? {
        val j = try {
            Client.get("/api/nuser/account/get")
        } catch (e: ApiException) {
            if (e.code == 301) return null
            throw e
        }
        // 缺字段是异常响应（不是「没登录」），别让缺字段冒充成过期。
        if (!j.has("profile")) throw ApiException(-1, "账号接口返回异常", j)
        return parseUser(j.optJSONObject("profile"))
    }

    /** 导出 Cookie 字符串（登录后要落盘，下次启动免登录）。 */
    fun exportCookie(): String = CookieJar.getCookieString()

    suspend fun logout(): Boolean {
        val j = Client.tryPost("/logout")
        CookieJar.setCookieString(null)
        return j.optInt("code", 500) == 200
    }

    // ------------------------------------------------------------ 浏览

    suspend fun userPlaylists(uid: Long): List<Playlist> {
        val j = Client.tryGet("/api/user/playlist", mapOf("uid" to uid, "limit" to 1000, "offset" to 0))
        return j.array("playlist").objects().mapNotNull { parsePlaylist(it) }
    }

    /**
     * 歌单详情。
     *
     * v6 对**别人的**歌单只在 `tracks` 里内联约 20 首，但 `trackIds` 是全量的；
     * 所以曲目多的时候要拿 trackIds 再补一批（见 [playlistTrackIds]），
     * 判据用 `trackCount` 而不是 `trackIds.length`。
     */
    suspend fun playlistDetail(id: Long, limit: Int = 1000, offset: Int = 0): Pair<Playlist?, List<Song>> {
        val j = Client.tryGet(
            "/api/v6/playlist/detail",
            mapOf("id" to id, "n" to limit, "s" to 8, "offset" to offset),
        )
        val pl = parsePlaylist(j.optJSONObject("playlist"))
        var songs = parseSongs(j.optJSONObject("playlist")?.optJSONArray("tracks"))
        val trackIds = j.optJSONObject("playlist")?.optJSONArray("trackIds") ?: JSONArray()
        val total = pl?.trackCount ?: 0
        if (total > songs.size && trackIds.length() > songs.size) {
            val ids = (0 until trackIds.length()).mapNotNull { trackIds.optJSONObject(it)?.optLong("id") }
            val extra = playlistTrackIds(ids)
            if (extra.isNotEmpty()) songs = extra
        }
        return pl to songs
    }

    /**
     * 按 trackIds 批量取歌。每批 500、并发 4。
     *
     * 这是桌面版 m34266 那个「大歌单只出 20 首」的修复：`/api/playlist/track/all`
     * 在 weapi / 明文 GET / App 三种方言下全部 404，只能走 `/v3/song/detail`。
     * 最后**按传入顺序重排** —— 服务端的返回顺序不可靠，歌单顺序就是这里丢的。
     */
    suspend fun playlistTrackIds(trackIds: List<Long>): List<Song> = coroutineScope {
        if (trackIds.isEmpty()) return@coroutineScope emptyList()
        val chunks = trackIds.chunked(500)
        val sem = Semaphore(4)
        val results = chunks.map { chunk ->
            async {
                sem.withPermit {
                    val c = JSONArray()
                    for (id in chunk) c.put(JSONObject().put("id", id))
                    val j = Client.tryPost("/v3/song/detail", JSONObject().put("c", c.toString()))
                    parseSongs(j.optJSONArray("songs"))
                }
            }
        }.map { it.await() }

        val byId = HashMap<Long, Song>(trackIds.size)
        for (list in results) for (s in list) byId[s.id] = s
        trackIds.mapNotNull { byId[it] }
    }

    /**
     * 按 id 批量取歌。
     *
     * 纯转发到 [playlistTrackIds] —— 那里面已经处理了分批、并发上限和「按传入顺序
     * 重排」。重新写一遍 `/v3/song/detail` 只会多一份要同步维护的 JSON 解析。
     * 名称单独留一个是为了调用点读起来是「取这几首歌」而不是「把这些 id 当歌单曲目」。
     */
    suspend fun songDetail(ids: List<Long>): List<Song> = playlistTrackIds(ids)

    /**
     * 每日推荐。
     *
     * 路径是 `/v1/discovery/recommend/songs`（不是 `/discovery/recommend/songs` ——
     * 那是推荐流，与每日推荐 0 首重合），数据正常在 `data.dailySongs`。
     * 但**部分账号/时段只回顶层裸 `recommend` 数组**，只读 `data.dailySongs`
     * 就会得到空列表，界面显示「今天的推荐还没出来」，而下拉刷新永远刷不出来。
     * 桌面版一直是两条都看的，这里对齐。
     */
    suspend fun dailyRecommend(): List<Song> {
        val j = Client.tryPost("/v1/discovery/recommend/songs")
        val daily = j.optJSONObject("data")?.optJSONArray("dailySongs")
        if (daily != null && daily.length() > 0) return parseSongs(daily)
        return parseSongs(j.optJSONArray("recommend"))
    }

    suspend fun recommendPlaylists(limit: Int = 12): List<Playlist> {
        val j = Client.tryGet("/api/personalized/playlist", mapOf("limit" to limit))
        return j.array("result").objects().mapNotNull { parsePlaylist(it) }
    }

    suspend fun toplists(): List<Playlist> {
        val j = Client.tryGet("/api/toplist/detail")
        return j.array("list").objects().mapNotNull { parsePlaylist(it) }
    }

    /** 我喜欢的音乐：先拿歌单壳（specialType 5），再一次性取全部曲目。 */
    suspend fun likedSongs(uid: Long): Pair<Playlist?, List<Song>> {
        val all = userPlaylists(uid)
        val liked = all.firstOrNull { it.specialType == 5 } ?: return null to emptyList()
        return liked to playlistDetail(liked.id).second
    }

    /**
     * 我喜欢的音乐的曲目 id 集合。
     *
     * 先问 `/api/song/like`（一次拿全量 id）；它不给 `ids` 数组时才回落到
     * 「找到 specialType 5 的歌单，再取它的曲目」。所以 [fallbackLiked] 是
     * 调用方传进来的歌单列表，避免这里重复请求一次 userPlaylists。
     */
    suspend fun likedIds(uid: Long): Set<Long> {
        val j = Client.tryGet("/api/song/like", mapOf("uid" to uid, "timestamp" to System.currentTimeMillis()))
        val ids = j.optJSONArray("ids")
        if (ids != null) {
            return (0 until ids.length()).mapNotNull { ids.optLong(it, 0L).takeIf { v -> v != 0L } }.toSet()
        }
        val liked = userPlaylists(uid).firstOrNull { it.specialType == 5 } ?: return emptySet()
        return playlistDetail(liked.id).second.map { it.id }.toSet()
    }

    /**
     * 最近播放（听歌排行）。
     *
     * `type=0` 才是全部记录，`type=1` 只回 `weekData`（一周）；只读后者会得到空列表。
     * 返回里的 `song` 是完整对象，直接交给 [parseSong]。
     */
    suspend fun playRecord(uid: Long, type: Int = 0): List<Song> {
        val j = Client.tryGet("/api/v1/play/record", mapOf("uid" to uid, "type" to type))
        val arr = if (type == 1) j.optJSONArray("weekData") else j.optJSONArray("allData") ?: j.optJSONArray("weekData")
        if (arr == null) return emptyList()
        val out = ArrayList<Song>(arr.length())
        for (i in 0 until arr.length()) {
            parseSong(arr.optJSONObject(i)?.optJSONObject("song"))?.let { out.add(it) }
        }
        return out
    }

    // ------------------------------------------------------------ 取流

    /**
     * 取播放直链（v1 方言，推荐用这个）。
     *
     * `encodeType` 名义上是「拿到什么容器」的开关：无损要 flac，其余要 mp3。
     * 实测结论：**服务端基本忽略它，容器由 `level` 决定** —— `level=lossless`
     * 时不管传什么都回 FLAC，`level<=exhigh` 才回 MP3。
     *
     * 返回的 `type` 才是服务端真正给出的容器（mp3 / flac / m4a…），
     * 下载时以它为准定后缀。
     */
    suspend fun songUrlV1(id: Long, quality: String = DEFAULT_QUALITY): SongUrl {
        val q = QUALITY[quality] ?: QUALITY.getValue(DEFAULT_QUALITY)
        val lossless = quality == "lossless"
        val enc = if (lossless) "flac" else "mp3"
        val j = Client.tryGet(
            "/api/song/enhance/player/url/v1",
            mapOf("ids" to JSONArray().put(id).toString(), "level" to q.second, "encodeType" to enc),
        )
        val data = j.optJSONArray("data")
        if (data == null) return transportFailure(id, j)

        val d = data.optJSONObject(0) ?: JSONObject()
        val trial = d.optJSONObject("freeTrialInfo")
        val link = streamOf(d)
        val out = SongUrl(
            id = id,
            url = link,
            br = d.optInt("br", 0),
            size = d.optLong("size", 0L),
            level = textOrNull(d, "level"),
            type = textOrNull(d, "type"),
            fee = if (d.has("fee")) d.optInt("fee") else null,
            md5 = textOrNull(d, "md5"),
            gain = d.optDouble("gain", 0.0),
            // 只有试听片段（非会员点会员曲）必须能认出来：把 30 秒试听当整首播
            // 比直接失败更糟 —— 用户以为听上了。
            trial = trial != null,
            playable = link != null,
        )
        return Unblock.maybeReplace(out, quality)
    }

    /** 旧方言，部分老歌只在它下面有直链；[songUrlV1] 拿不到时兜底。 */
    suspend fun songUrl(id: Long, quality: String = DEFAULT_QUALITY): SongUrl {
        val q = QUALITY[quality] ?: QUALITY.getValue(DEFAULT_QUALITY)
        val j = Client.tryGet("/api/song/enhance/player/url", mapOf("ids" to JSONArray().put(id).toString(), "br" to q.first))
        val data = j.optJSONArray("data") ?: return transportFailure(id, j)
        val d = data.optJSONObject(0) ?: JSONObject()
        val link = streamOf(d)
        val out = SongUrl(
            id = id,
            url = link,
            br = d.optInt("br", 0),
            size = d.optLong("size", 0L),
            fee = if (d.has("fee")) d.optInt("fee") else null,
            level = textOrNull(d, "level"),
            type = textOrNull(d, "type"),
            md5 = textOrNull(d, "md5"),
            gain = d.optDouble("gain", 0.0),
            trial = d.optJSONObject("freeTrialInfo") != null,
            playable = link != null,
        )
        return Unblock.maybeReplace(out, quality)
    }

    /**
     * 取流，带方言兜底：先 v1，拿不到再试老方言。
     *
     * 两次都「没问到数据」（而不是服务端明说没有）时，返回的结果带 `failed = true`，
     * 界面据此提示「网络连接失败」而不是「无版权或已下架」。
     */
    suspend fun resolveUrl(id: Long, quality: String = DEFAULT_QUALITY): SongUrl {
        val a = songUrlV1(id, quality)
        if (a.ok || !a.failed) return a
        val b = songUrl(id, quality)
        return if (b.ok || !b.failed) b else a
    }

    // ------------------------------------------------------------ 歌词 / 评论

    suspend fun lyrics(id: Long): Lyrics {
        val j = Client.tryGet("/api/song/lyric", mapOf("id" to id, "lv" to -1, "kv" to -1, "tv" to -1))
        val lrc = j.optJSONObject("lrc")?.optString("lyric") ?: ""
        val tlyric = j.optJSONObject("tlyric")?.optString("lyric") ?: ""
        return parseLyrics(lrc, tlyric)
    }

    private fun commentPrefix(type: String): String = when (type) {
        "playlist" -> "A_PL_0_"
        "album" -> "R_AL_3_"
        "dj" -> "R_DJ_3_"
        "mv" -> "R_MV_5_"
        else -> "R_SO_4_"
    }

    /** 评论的第一页。`type` 取 song / playlist / album / dj / mv。 */
    suspend fun comments(type: String, id: Long, limit: Int = 20, offset: Int = 0): Triple<Int, List<Comment>, List<Comment>> {
        val j = Client.tryGet(
            "/api/v1/resource/comments/${commentPrefix(type)}$id",
            mapOf("limit" to limit, "offset" to offset, "beforeTime" to 0),
        )
        return Triple(j.optInt("total", 0), parseComments(j.array("hotComments")), parseComments(j.array("comments")))
    }

    private fun parseComments(arr: JSONArray): List<Comment> {
        val out = ArrayList<Comment>(arr.length())
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            val u = c.optJSONObject("user") ?: JSONObject()
            // 被引用的那条（第⑬点）。桌面版 `electron/api/endpoints.js:948` 只取
            // `beReplied[0]` —— 手机上多层嵌套的引用串读不下去，一层足够表达
            // 「这条是在回谁、回的那句是什么」。
            val replied = c.optJSONArray("beReplied")?.optJSONObject(0)
            out.add(
                Comment(
                    id = c.optLong("commentId"),
                    content = c.optString("content"),
                    time = c.optLong("time"),
                    likedCount = c.optInt("likedCount", 0),
                    liked = c.optBoolean("liked"),
                    userId = u.optLong("userId"),
                    nickname = u.optString("nickname"),
                    avatar = httpsUrl(u.optString("avatarUrl")),
                    quoted = replied?.let {
                        QuotedComment(
                            nickname = it.optJSONObject("user")?.optString("nickname").orEmpty(),
                            content = it.optString("content"),
                        )
                    }?.takeIf { it.content.isNotEmpty() },
                ),
            )
        }
        return out
    }

    /** 评论点赞 / 取消。点赞与取消是两个不同路径。 */
    suspend fun commentLike(threadId: String, commentId: Long, like: Boolean = true): Boolean {
        val uri = if (like) "/v1/comment/like" else "/v1/comment/unlike"
        val j = Client.tryPost(uri, JSONObject().put("threadId", threadId).put("commentId", commentId.toString()).put("type", if (like) 0 else 1))
        return j.optInt("code", 500) == 200
    }

    // ------------------------------------------------------------ 音乐云盘

    /**
     * 音乐云盘的一页（用户 m05071 第④点）。
     *
     * 形状与桌面版 `endpoints.cloudSongs` 完全一致：歌曲数组在 `data`（**不是**
     * `songs`，这个接口和别的接口不一样），`count` 是总数，`size` / `maxSize`
     * 是已用与总容量，`hasMore` 表示还有下一页。
     *
     * 只读：上传和删除都不做。云盘里是用户自己的音频文件，误删的代价远大于
     * 「少两个按钮」的不方便。
     */
    suspend fun cloudSongs(limit: Int = 500, offset: Int = 0): CloudPage {
        val j = Client.tryGet("/api/cloud/get", mapOf("limit" to limit, "offset" to offset))
        val arr = j.optJSONArray("data")
        val songs = ArrayList<Song>(arr?.length() ?: 0)
        for (i in 0 until (arr?.length() ?: 0)) cloudItem(arr?.optJSONObject(i))?.let { songs.add(it) }
        return CloudPage(
            songs = songs,
            count = j.optInt("count", 0),
            size = j.optLong("size", 0L),
            maxSize = j.optLong("maxSize", 0L),
            more = j.optBoolean("hasMore", false),
        )
    }

    /**
     * 云盘列表项 → [Song]。
     *
     * 云盘的每条**不是**标准歌曲结构：顶层是 `songId / songName / artist / album /
     * fileName / fileSize`，真正的歌曲信息塞在 `simpleSong` 里。以前这里直接丢给
     * `parseSongs`，`id` 与 `name` 都取不到（都是 0 和空串），列表于是「有 count 没歌」。
     *
     * 所以优先解析 `simpleSong`；万一它缺失（老账号/未匹配成功的文件），用顶层的
     * 文件名兜底造一条 —— 列表至少能显示出来，点进去取流会失败，但比空白强。
     */
    private fun cloudItem(it: JSONObject?): Song? {
        if (it == null) return null
        it.optJSONObject("simpleSong")?.let { s ->
            parseSong(s)?.let { song -> return song }
        }
        val fileName = it.optString("fileName").ifEmpty { it.optString("songName") }
        if (fileName.isEmpty()) return null
        val base = fileName.substringBeforeLast('.').ifEmpty { fileName }
        val dash = base.indexOf(" - ")
        val artist = it.optString("artist").ifEmpty { if (dash > 0) base.substring(0, dash).trim() else "" }
        val title = it.optString("songName").ifEmpty { if (dash > 0) base.substring(dash + 3).trim() else base }
        return Song(
            id = it.optLong("songId", 0L),
            name = title,
            artists = if (artist.isEmpty()) emptyList() else listOf(Artist(0L, artist)),
            albumName = it.optString("album"),
            duration = 0L,
            cover = httpsUrl(it.optString("cover")),
            unavailable = false,
        )
    }

    /** 音乐云盘的一页读数，见 [cloudSongs]。 */
    data class CloudPage(
        val songs: List<Song>,
        val count: Int,
        val size: Long,
        val maxSize: Long,
        val more: Boolean,
    )

    // ------------------------------------------------------------ 云盘上传

    /** 一次云盘上传的结果；失败时 [error] 是可以直接显示的一句话。 */
    data class CloudUploadResult(val ok: Boolean, val songId: Long, val name: String, val error: String = "")

    /**
     * 把一个本地音频文件上传到音乐云盘（用户 m05718）。
     *
     * 流程与桌面端 `electron/cloud-upload.js` 完全一致，也和参考实现
     * （NeteaseCloudMusicApi `module/cloud.js`）对齐：
     *
     *   1. /weapi/cloud/upload/check  报 md5 + 字节数 → songId、needUpload
     *   2. /weapi/nos/token/alloc     换 objectKey / token / resourceId
     *   3. GET https://wanproxy.127.net/lbs 问上传节点
     *   4. POST <节点>/<bucket>/<key>?offset=0&complete=true&version=1.0 传本体
     *   5. /weapi/upload/cloud/info/v2 登记元信息 → /weapi/cloud/pub/v2 发布
     *
     * [onStage] 会把当前阶段（校验 / 准备 / 上传 / 入库）报给界面，用一句
     * 人话显示。文件整块读进内存：云盘单曲上限 200MB 左右，手机上这一档
     * 还能接受，切片反而更容易被 NOS 判成未完成。
     */
    suspend fun cloudUpload(
        context: android.content.Context,
        uri: android.net.Uri,
        onStage: (String) -> Unit = {},
    ): CloudUploadResult {
        val name = displayName(context, uri) ?: "cloud-${System.currentTimeMillis()}.mp3"
        val bytes = try {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } catch (e: Exception) {
            null
        } ?: return CloudUploadResult(false, 0, name, "读不到这个文件")
        if (bytes.isEmpty()) return CloudUploadResult(false, 0, name, "文件是空的")

        val md5 = md5Hex(bytes)
        val ext = name.substringAfterLast('.', "mp3").lowercase()
        val type = when (ext) {
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "ogg" -> "audio/ogg"
            else -> "audio/mpeg"
        }
        val song = name.substringBeforeLast('.').ifEmpty { name }
        val bare = name.replace(" ", "").replace(".", "_")

        onStage("校验")
        val check = try {
            Client.post(
                "/cloud/upload/check",
                JSONObject()
                    .put("bitrate", "999000")
                    .put("ext", "")
                    .put("length", bytes.size)
                    .put("md5", md5)
                    .put("songId", "0")
                    .put("version", 1),
            )
        } catch (e: Exception) {
            return CloudUploadResult(false, 0, name, e.message ?: "校验失败")
        }
        val needUpload = check.optBoolean("needUpload", true)
        // songId 在这里是一串 128 位十六进制（导入凭证），不是数字 —— 必须原样
        // 传给 /upload/cloud/info/v2，取成 Long 会变成 0，登记就无从下手。
        val importId = check.optString("songId")

        onStage("准备")
        val token = try {
            Client.post(
                "/nos/token/alloc",
                JSONObject()
                    .put("bucket", CLOUD_BUCKET)
                    .put("ext", ext)
                    .put("filename", bare)
                    .put("local", false)
                    .put("nos_product", 3)
                    .put("type", "audio")
                    .put("md5", md5),
            ).optJSONObject("result") ?: JSONObject()
        } catch (e: Exception) {
            return CloudUploadResult(false, 0, name, e.message ?: "拿不到上传凭证")
        }
        val resourceId = token.optString("resourceId")
        val objectKey = token.optString("objectKey").replace("/", "%2F")

        if (needUpload) {
            onStage("上传")
            val host = try {
                Client.get(
                    "/lbs",
                    mapOf("version" to "1.0", "bucketname" to CLOUD_BUCKET),
                    base = "https://wanproxy.127.net",
                ).optJSONArray("upload")?.optString(0).orEmpty()
            } catch (e: Exception) {
                ""
            }
            if (host.isEmpty()) return CloudUploadResult(false, 0, name, "拿不到上传节点")
            // lbs 给的是 `http://nosup-jd1.127.net`，而 manifest 里
            // `usesCleartextTraffic="false"`（安卓 9+ 默认）→ 明文 http 会被系统直接拦掉，
            // 表现就是「网络请求失败」。NOS 支持 https，统一升级协议再传。
            val node = host.trimEnd('/').let { if (it.startsWith("http://")) "https://" + it.removePrefix("http://") else it }
            val url = "$node/$CLOUD_BUCKET/$objectKey?offset=0&complete=true&version=1.0"
            try {
                Client.postBytes(
                    url,
                    bytes,
                    mapOf(
                        "x-nos-token" to token.optString("token"),
                        "Content-MD5" to md5,
                        "Content-Type" to type,
                    ),
                )
            } catch (e: Exception) {
                return CloudUploadResult(false, 0, name, e.message ?: "上传失败")
            }
        }

        onStage("入库")
        val info = try {
            Client.post(
                "/upload/cloud/info/v2",
                JSONObject()
                    .put("md5", md5)
                    .put("songid", importId)
                    .put("filename", name)
                    .put("song", song)
                    .put("album", "未知专辑")
                    .put("artist", "未知艺术家")
                    .put("bitrate", "999000")
                    .put("resourceId", resourceId),
            )
        } catch (e: Exception) {
            return CloudUploadResult(false, 0, name, e.message ?: "入库失败")
        }
        val songId = info.optLong("songId", 0L)
        // 发布失败不算上传失败：文件已经在云盘里，只是列表里还没出现。
        if (songId > 0) {
            try {
                Client.post("/cloud/pub/v2", JSONObject().put("songid", songId))
            } catch (_: Exception) {
                // 忽略
            }
        }
        return CloudUploadResult(true, songId, song)
    }

    /** 云盘桶名：服务端只认这一个（私云音频）。 */
    private const val CLOUD_BUCKET = "jd-musicrep-privatecloud-audio-public"

    /** SAF Uri 的显示文件名；拿不到就回 null。 */
    /** SAF 选中的文件显示名（云盘上传时要它当歌名，所以也公开给 ViewModel 做去重）。 */
    fun displayName(context: android.content.Context, uri: android.net.Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        return try {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (i >= 0 && c.moveToFirst()) c.getString(i) else null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun md5Hex(bytes: ByteArray): String {
        val d = java.security.MessageDigest.getInstance("MD5").digest(bytes)
        val sb = StringBuilder(d.size * 2)
        for (b in d) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    // ------------------------------------------------------------ 搜索

    /**
     * 搜索。type：1 单曲 / 10 专辑 / 100 歌手 / 1000 歌单 / 1009 电台。
     *
     * 走 `/api/cloudsearch/pc` 而不是老接口 `/api/search/get/web`：后者返回的
     * 专辑对象只带 `picId` 不带 `picUrl`，于是**每一行歌曲都没有封面**；
     * cloudsearch 回的是现代形状（`al.picUrl` / `ar` / `dt`），其它类型也有真封面。
     */
    suspend fun search(keyword: String, type: Int = 1, limit: Int = 30, offset: Int = 0): JSONObject =
        Client.tryGet(
            "/api/cloudsearch/pc",
            mapOf("s" to keyword, "type" to type, "limit" to limit, "offset" to offset),
        )

    suspend fun searchSongs(keyword: String, limit: Int = 30, offset: Int = 0): List<Song> {
        val j = search(keyword, 1, limit, offset)
        return parseSongs(j.optJSONObject("result")?.optJSONArray("songs"))
    }

    suspend fun searchPlaylists(keyword: String, limit: Int = 30, offset: Int = 0): List<Playlist> {
        val j = search(keyword, 1000, limit, offset)
        return j.optJSONObject("result")?.array("playlists")?.objects()?.mapNotNull { parsePlaylist(it) } ?: emptyList()
    }

    /**
     * 搜索歌手 / 专辑。桌面版的搜索页有四个 tab（歌曲 / 歌单 / 歌手 / 专辑），
     * 安卓版 m41817 第③点之前只有前两个 —— 接口一直是同一个
     * `/api/cloudsearch/pc`，只是没人拿 type 100 / 10 去问。
     */
    suspend fun searchArtists(keyword: String, limit: Int = 30, offset: Int = 0): List<ArtistProfile> {
        val j = search(keyword, 100, limit, offset)
        val arr = j.optJSONObject("result")?.optJSONArray("artists")
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { parseArtistProfile(arr.optJSONObject(it)) }
    }

    /**
     * 搜索用户（用户 m03593 第②点）：搜索页新增的「用户」一栏。
     *
     * cloudsearch 把用户放在 `result.userprofiles`（计数字段是 `userprofileCount`），
     * 每条用户的字段与关注 / 粉丝列表完全同一套（`userId` / `nickname` / `avatarUrl` /
     * `signature` / `follows` / `followeds`），所以直接复用 [parseUser]，
     * 界面那边也能直接用现成的用户行。
     */
    suspend fun searchUsers(keyword: String, limit: Int = 30, offset: Int = 0): List<User> {
        val j = search(keyword, 1002, limit, offset)
        val arr = j.optJSONObject("result")?.optJSONArray("userprofiles") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { parseUser(arr.optJSONObject(it)) }
    }

    suspend fun searchAlbums(keyword: String, limit: Int = 30, offset: Int = 0): List<Album> {
        val j = search(keyword, 10, limit, offset)
        val arr = j.optJSONObject("result")?.optJSONArray("albums")
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val a = arr.optJSONObject(i) ?: return@mapNotNull null
            Album(
                id = a.optLong("id", 0L),
                name = a.optString("name"),
                // cloudsearch 的专辑封面在 artist 同级字段 picUrl 上
                cover = httpsUrl(a.optString("picUrl")),
                artistText = a.array("artists").objects().joinToString("/") { x -> x.optString("name") },
                publishTime = a.optLong("publishTime"),
                size = a.optInt("size", 0),
            )
        }
    }

    /**
     * 歌手详情（头像 / 别名 / 作品数）。
     *
     * 桌面版歌手页的页头有头像和「单曲 N · 专辑 N · MV N」；Android 版原来只有
     * `Artist(id, "")`，页头就剩「歌手」两个字。这里补上，失败返回 null 由调用方回落。
     */
    suspend fun artistDetail(id: Long): ArtistProfile? {
        val j = Client.tryGet("/api/v1/artist/$id")
        val base = parseArtistProfile(j) ?: return null
        // 第⑭点：`/api/v1/artist/<id>` 的 briefDesc 恒为空串，真简介在另一个接口。
        // 单独再请求一次而不是并行：只有歌手页会用到简介，而歌手页本来就要等
        // 专辑墙与热歌，多一次串行请求不影响观感，代码却简单得多。
        return base.copy(briefDesc = artistDesc(id))
    }

    /**
     * 歌手简介（第⑭点）。
     *
     * 走 `/api/artist/head/info/get`，与桌面版 `electron/api/endpoints.js:740` 同源。
     *
     * 两个坑，先后踩过：
     *  1. **必须走明文 GET**。`Client.post` 内部会拼 `/weapi` 前缀，`/api/artist/...`
     *     就变成 `/weapi/api/artist/...`，服务端回「404 接口未找到」—— 桌面版的
     *     `artistDesc` 用的也是 `tryGet` 而不是 `tryPost`。
     *  2. `briefDesc` **不在顶层**，而在 `data.artist.briefDesc` 里（顶层只有
     *     videoCount / identify / artist / blacklist …）。按顶层读同样拿到空串。
     * 两处任缺一处，界面都会显示「这位歌手还没有填写简介」—— 而接口其实回了
     * 200 且正文齐全。仍保留 `introduction` 数组作回落：少数歌手只填分段简介。
     * 失败一律返回空串：简介是锦上添花，不该让整个歌手页报错。
     */
    suspend fun artistDesc(id: Long): String {
        val j = Client.tryGet("/api/artist/head/info/get", mapOf("id" to id))
        val data = j.optJSONObject("data")
        val direct = data?.optJSONObject("artist")?.optString("briefDesc")?.trim().orEmpty()
        if (direct.isNotEmpty()) return direct
        val json = data ?: j
        val intro = json.optJSONArray("introduction") ?: return ""
        val parts = (0 until intro.length()).mapNotNull { i ->
            intro.optJSONObject(i)?.optString("txt")?.trim()?.takeIf { it.isNotEmpty() }
        }
        return parts.joinToString("\n\n")
    }

    /**
     * 关注 / 取消关注歌手（第⑭点）。
     *
     * 与关注用户是两套接口。坑：**取关必须带 `artistIds`（JSON 数组字符串）**，
     * 只给 `artistId` 会回 400 —— 桌面版 `electron/api/endpoints.js:764` 踩过同一个。
     */
    suspend fun artistSub(id: Long, sub: Boolean = true): Boolean? {
        val j = if (sub) {
            Client.tryPost("/artist/sub", JSONObject().put("artistId", id.toString()), lenient = true)
        } else {
            Client.tryPost(
                "/artist/unsub",
                JSONObject()
                    .put("artistId", id.toString())
                    .put("artistIds", JSONArray(listOf(id)).toString()),
                lenient = true,
            )
        }
        if (j.optInt("code", 500) != 200) return null
        // 服务端不一定回当前状态，取不到就按意图返回，让界面先动起来。
        return j.optJSONObject("data")?.optBoolean("followed") ?: sub
    }

    /**
     * 歌手的专辑列表，歌手页的「专辑」区块用。
     *
     * 返回 [AlbumPage] 而不是裸 List（用户 m02044 第①点）：以前只取前 30 张、
     * 也不知道后面还有没有，作品多的歌手（五月天 142 张、林俊杰 62 张）剩下的
     * 专辑在安卓端**永远看不到**。接口本身支持 `offset`（实测翻页零重叠），
     * 所以把 `more` 一起带回来，界面据此决定要不要给「加载更多」。
     */
    suspend fun artistAlbums(id: Long, limit: Int = 30, offset: Int = 0): AlbumPage {
        val j = Client.tryGet("/api/artist/albums/$id", mapOf("limit" to limit, "offset" to offset))
        val arr = j.optJSONArray("hotAlbums") ?: return AlbumPage(emptyList(), false)
        val albums = (0 until arr.length()).mapNotNull { i ->
            val a = arr.optJSONObject(i) ?: return@mapNotNull null
            Album(
                id = a.optLong("id", 0L),
                name = a.optString("name"),
                cover = httpsUrl(a.optString("picUrl").ifEmpty { a.optString("blurPicUrl") }),
                artistText = a.optJSONObject("artist")?.optString("name") ?: "",
                publishTime = a.optLong("publishTime"),
                size = a.optInt("size", 0),
            )
        }
        // `more` 缺省时按「这一页拿满了就假定还有」兜底：多请求一次不会漏专辑，
        // 反过来（缺省当 false）会让后面的专辑永远出不来。
        val more = if (j.has("more")) j.optBoolean("more") else albums.size >= limit
        return AlbumPage(albums, more && albums.isNotEmpty())
    }

    /** 播客节目。节目本身不能播，真正的音源是 `mainSong`，所以这里直接返回 [Song]。 */
    suspend fun podcastPrograms(radioId: Long, limit: Int = 30, offset: Int = 0): Pair<Radio?, List<Song>> {
        val j = Client.tryGet(
            "/api/dj/program/byradio",
            mapOf("radioId" to radioId, "limit" to limit, "offset" to offset, "asc" to "false"),
        )
        val programs = j.optJSONArray("programs") ?: return null to emptyList()
        val radio = programs.optJSONObject(0)?.optJSONObject("radio")?.let { parseRadio(it) }
        val songs = (0 until programs.length()).mapNotNull { i ->
            val p = programs.optJSONObject(i) ?: return@mapNotNull null
            val song = parseSong(p.optJSONObject("mainSong")) ?: return@mapNotNull null
            // 节目封面比 mainSong 的专辑图更准，用它覆盖；主播当作歌手展示，
            // id 归零 —— 点进去不是歌手页，渲染层据此不把名字做成链接。
            val cover = httpsUrl(p.optString("coverUrl").ifEmpty { p.optString("blurCoverUrl") })
            val djName = p.optJSONObject("radio")?.optJSONObject("dj")?.optString("nickname") ?: ""
            song.copy(
                cover = cover.ifEmpty { song.cover },
                duration = if (p.has("duration")) p.optLong("duration", 0L) else song.duration,
                name = p.optString("name").ifEmpty { song.name },
                artists = listOf(Artist(0, djName.ifEmpty { "播客" })),
            )
        }
        return radio to songs
    }

    /** 听歌等级。用户页的「听歌排行 / 等级」区块用。 */
    suspend fun userLevel(uid: Long): Map<String, Any> {
        val j = Client.tryPost("/user/level", JSONObject().put("uid", uid.toString()))
        val d = j.optJSONObject("data") ?: JSONObject()
        return mapOf(
            "level" to d.optInt("level", 0),
            "info" to d.optString("info"),
            "progress" to d.optDouble("progress", 0.0),
            "nowPlayCount" to d.optInt("nowPlayCount", 0),
            "nextPlayCount" to d.optInt("nextPlayCount", 0),
            "nowLoginCount" to d.optInt("nowLoginCount", 0),
            "nextLoginCount" to d.optInt("nextLoginCount", 0),
        )
    }

    /**
     * 每日签到。
     *
     * 只有 `type=1`（pc 端）真的能签到；`type=0`（app 端）回
     * `{code:200, msg:"功能暂不支持"}`，按 code 判断会误判成成功。
     * 今日已签时服务端回 `code:-2 "重复签到"`，用这个区分「刚签上」与「已签过」。
     */
    suspend fun dailyTask(): Triple<Boolean, Boolean, Int> {
        val j = Client.tryPost("/point/dailyTask", JSONObject().put("type", 1))
        val code = j.optInt("code", 0)
        // 第一个布尔是「签到成功」，第二个是「今天已经签过」，第三个是得到的积分。
        return Triple(code == 200, code == -2, j.optInt("point", 0))
    }

    /**
     * 关注 / 取消关注。
     *
     * 走 APP 方言（`postApp`）：`/api/user/follow/<uid>` 在 weapi 下不回 `followed`，
     * 拿不到最终状态就只能乐观假设，取消关注成功后按钮还亮着。
     */
    suspend fun userFollow(uid: Long, follow: Boolean = true): Boolean? {
        val verb = if (follow) "follow" else "delfollow"
        val j = Client.tryPost("/api/user/$verb/$uid", JSONObject(), lenient = true)
        if (j.optInt("code", 500) != 200) return null
        val u = j.optJSONObject("user")
        return u?.optBoolean("followed") ?: follow
    }

    /** 关注 / 粉丝列表。用户页的两个入口。 */    suspend fun follows(uid: Long, limit: Int = 30, offset: Int = 0): Pair<List<User>, Int> {
        val j = Client.tryGet("/api/user/getfollows/$uid", mapOf("offset" to offset, "limit" to limit))
        val arr = j.optJSONArray("follow") ?: return emptyList<User>() to 0
        val users = (0 until arr.length()).mapNotNull { parseUser(arr.optJSONObject(it)) }
        return users to j.optInt("touchCount", users.size)
    }

    suspend fun followeds(uid: Long, limit: Int = 30, offset: Int = 0): Pair<List<User>, Int> {
        val j = Client.tryPost(
            "/user/getfolloweds",
            JSONObject().put("userId", uid.toString()).put("offset", offset.toString())
                .put("limit", limit.toString()).put("time", "0"),
        )
        val arr = j.optJSONArray("followeds") ?: return emptyList<User>() to 0
        val users = (0 until arr.length()).mapNotNull { parseUser(arr.optJSONObject(it)) }
        return users to j.optInt("newCount", users.size)
    }

    // ------------------------------------------------------------ 歌手 / 专辑

    suspend fun artistSongs(id: Long, limit: Int = 50, offset: Int = 0): List<Song> {
        val j = Client.tryGet(
            "/api/v1/artist/songs",
            mapOf("id" to id, "limit" to limit, "offset" to offset, "order" to "hot"),
        )
        return parseSongs(j.optJSONArray("songs"))
    }

    /**
     * 歌手全部作品的一页：`songs` 是这一页，另外把服务端的 `total` / `more` 也带回来。
     *
     * 与上面的 [artistSongs] 是同一条接口，区别只在要不要「总共多少首、还有没有下一页」——
     * 歌手页的「全部歌曲」要能一路翻到底（有的歌手两三千首），没有这两个字段就没法
     * 画「已加载 200 / 共 2573 首」，也不知道该不该继续给「加载更多」。
     */
    suspend fun artistSongPage(id: Long, limit: Int = 100, offset: Int = 0): SongPage {
        val j = Client.tryGet(
            "/api/v1/artist/songs",
            mapOf("id" to id, "limit" to limit, "offset" to offset, "order" to "hot"),
        )
        val songs = parseSongs(j.optJSONArray("songs"))
        // `more` 在部分响应里没有：这时用「这一页拿满了就假定还有下一页」兜底，
        // 多请求一次、但不会把明明还有的歌藏起来。
        val more = if (j.has("more")) j.optBoolean("more") else songs.size >= limit
        return SongPage(songs, j.optInt("total", songs.size), more)
    }

    suspend fun artistHotSongs(id: Long): List<Song> {
        val j = Client.tryGet("/api/v1/artist/$id")
        return parseSongs(j.optJSONArray("hotSongs"))
    }

    /**
     * 播客推荐（电台列表）。
     *
     * `/api/djradio/recommend` 会回 `code:400`（该接口只认网页端票据），
     * `/api/personalized/djprogram` 才是能用的那条 —— 它返回的是**节目**，
     * 电台要从 `program.radio` 反查，并按 radioId 去重（一个电台常有好几期在列表里）。
     * 桌面版 `electron/api/endpoints.js` 的 `podcasts()` 一直是这么取的。
     */
    suspend fun djRecommend(limit: Int = 30): List<Playlist> {
        val j = Client.tryGet("/api/personalized/djprogram", mapOf("limit" to limit))
        val arr = j.optJSONArray("result") ?: return emptyList()
        val seen = LinkedHashMap<Long, Playlist>()
        for (i in 0 until arr.length()) {
            val r = arr.optJSONObject(i)?.optJSONObject("program")?.optJSONObject("radio") ?: continue
            val p = parsePlaylist(r) ?: continue
            if (p.id != 0L && !seen.containsKey(p.id)) seen[p.id] = p
        }
        return seen.values.toList()
    }

    suspend fun album(id: Long): Pair<Album?, List<Song>> {
        val j = Client.tryGet("/api/v1/album/$id")
        val a = j.optJSONObject("album")
        val album = a?.let {
            Album(
                id = it.optLong("id"),
                name = it.optString("name"),
                cover = httpsUrl(it.optString("picUrl")),
                artistText = it.array("artists").objects().joinToString("/") { x -> x.optString("name") },
                publishTime = it.optLong("publishTime"),
                size = it.optInt("size", 0),
                // 第⑮点：专辑页要显示发行时间与简介。`description` 只在这个接口上
                // 有值（列表接口 `/api/artist/albums` 不带），所以这里单独取。
                description = it.optString("description"),
            )
        }
        return album to parseSongs(j.optJSONArray("songs"))
    }

    // ------------------------------------------------------------ 收藏 / 歌单增删

    /**
     * 红心 / 取消红心。
     *
     * 走 `/song/like` 而不是老的 `/radio/like`：真实账号上 `radio/like` 对每种
     * 参数形状都回 `-460 检测到您的网络环境存在风险`，而 `song/like` 在同一个
     * Cookie 下回 `{playlistId, code:200}`，歌真的进了「我喜欢的音乐」。
     * `radio/like` 留作兜底，防 `song/like` 哪天被下线。
     */
    suspend fun like(trackId: Long, like: Boolean = true): Boolean {
        val want = like.toString()
        val j = Client.tryPost("/song/like", JSONObject().put("trackId", trackId.toString()).put("like", want))
        if (j.optInt("code", 500) == 200) return true
        val fallback = Client.tryPost(
            "/radio/like",
            JSONObject().put("trackId", trackId.toString()).put("like", want).put("alg", "itembased").put("time", "3"),
        )
        return fallback.optInt("code", 500) == 200
    }

    suspend fun playlistAdd(pid: Long, trackIds: List<Long>): Boolean {
        val j = Client.tryPost(
            "/playlist/manipulate/tracks",
            JSONObject()
                .put("op", "add")
                .put("pid", pid.toString())
                .put("trackIds", JSONArray(trackIds.map { it }).toString())
                .put("imme", "true"),
        )
        return j.optInt("code", 500) == 200
    }

    suspend fun playlistRemove(pid: Long, trackIds: List<Long>): Boolean {
        val j = Client.tryPost(
            "/playlist/manipulate/tracks",
            JSONObject()
                .put("op", "del")
                .put("pid", pid.toString())
                .put("trackIds", JSONArray(trackIds.map { it }).toString())
                .put("imme", "true"),
        )
        return j.optInt("code", 500) == 200
    }

    suspend fun playlistCreate(name: String, privacy: Int = 0): Long {
        val j = Client.tryPost(
            "/playlist/create",
            JSONObject().put("name", name).put("privacy", privacy.toString()).put("type", "NORMAL"),
        )
        return j.optLong("id").takeIf { it != 0L } ?: j.optJSONObject("playlist")?.optLong("id") ?: 0L
    }

    suspend fun playlistDelete(pid: Long): Boolean {
        val j = Client.tryPost("/playlist/delete", JSONObject().put("pid", pid.toString()))
        return j.optInt("code", 500) == 200
    }

    /**
     * 改歌单名（第⑫点「编辑名称」）。
     *
     * 桌面版走 `/playlist/update`（`electron/api/endpoints.js:606`）。这个接口
     * 有个坑：`name` 必须同时放在顶层与 `data` 里 —— 只放顶层时服务端回
     * `code 200` 但名字不变，看着像成功。
     */
    suspend fun playlistUpdate(pid: Long, name: String): Boolean {
        val data = JSONObject().put("name", name).put("id", pid.toString()).put("desc", "")
        val j = Client.tryPost(
            "/playlist/update",
            JSONObject()
                .put("id", pid.toString())
                .put("name", name)
                .put("desc", "")
                .put("data", data.toString()),
        )
        return j.optInt("code", 500) == 200
    }

    /**
     * 收藏 / 取消收藏歌单。
     *
     * 取消收藏必须走 `/playlist/unsubscribe`：`/playlist/subscribe` 只认 t=1，
     * 带 `t:0` 过去会被判参数非法并回 `code 501`，界面上就是「点取消收藏报错」。
     */
    suspend fun subscribePlaylist(id: Long, subscribe: Boolean = true): Boolean {
        val j = if (!subscribe) {
            Client.tryPost("/playlist/unsubscribe", JSONObject().put("id", id.toString()))
        } else {
            Client.tryPost("/playlist/subscribe", JSONObject().put("id", id.toString()).put("t", 1))
        }
        return j.optInt("code", 500) == 200
    }

    /** 上报播放（计入听歌排行）。失败无所谓，所以是 tryPost。 */
    suspend fun scrobble(id: Long, sourceId: Long, time: Int = 0): JSONObject =
        Client.tryPost(
            "/scrobble",
            JSONObject()
                .put("id", id.toString())
                .put("sourceid", sourceId.toString())
                .put("time", time.toString())
                .put("total", "0"),
        )

    /**
     * 用户主页详情。
     *
     * `/api/v1/user/detail/<uid>` 把**等级 / 听歌数 / 今日是否签到**放在顶层，
     * 个人资料放在 `profile` 里 —— 两者要合并成一个对象，否则调用方从
     * `profile` 上取 `level` / `listenSongs` 会永远拿到 0。
     */
    suspend fun userDetail(uid: Long): User? {
        val j = Client.tryGet("/api/v1/user/detail/$uid")
        val p = j.optJSONObject("profile") ?: return null
        val base = parseUser(p) ?: return null
        return base.copy(
            follows = p.optInt("follows", 0),
            followeds = p.optInt("followeds", 0),
            playlistCount = p.optInt("playlistCount", 0),
            createTime = p.optLong("createTime"),
            level = j.optInt("level", 0),
            listenSongs = j.optInt("listenSongs", 0),
            // 网易云默认对陌生人隐藏听歌排行，页面据此提示而不是显示空列表
            recordVisible = j.optBoolean("peopleCanSeeMyPlayRecord", true),
            signedToday = j.optBoolean("pcSign"),
            followed = p.optBoolean("followed"),
        )
    }

    // ------------------------------------------------------------ 登录

    /**
     * 二维码登录：拿 key 与二维码内容。
     *
     * unikey 从网页方言（weapi）取；但这台机器上网页方言连 unikey 都会被 -462
     * 风控门拦掉，所以先走 App 方言，失败再回落。
     */
    suspend fun qrCreate(): Pair<String, String> {
        val app = runCatching {
            Client.postApp("/api/login/qrcode/unikey", JSONObject().put("type", 1), lenient = true)
        }.getOrNull()
        val appKey = app?.strOrEmpty("unikey") ?: ""
        if (appKey.isNotEmpty()) return appKey to "https://music.163.com/login?codekey=$appKey"

        val j = Client.tryPost("/login/qrcode/unikey", JSONObject().put("type", 1))
        val key = j.optString("unikey")
        return key to "https://music.163.com/login?codekey=$key"
    }

    /**
     * 轮询二维码状态。返回 code：
     *   800 过期 / 801 待扫描 / 802 待确认 / 803 成功（此时 Cookie 已进来）
     *
     * 803 的登录态**不走 Set-Cookie**，而是塞在响应体的 `cookie` 字段里
     * （`MUSIC_U=...;;__csrf=...`），由 [Client.absorbCookieField] 收进 jar。
     */
    suspend fun qrPoll(key: String): Triple<Int, String, String> {
        val j = runCatching {
            Client.postApp("/api/login/qrcode/client/login", JSONObject().put("key", key).put("type", 1), lenient = true)
        }.getOrNull() ?: Client.tryPost("/login/qrcode/client/login", JSONObject().put("key", key).put("type", 1))
        Client.absorbCookieField(j)
        val nickname = j.optJSONObject("profile")?.optString("nickname") ?: ""
        return Triple(j.optInt("code", 801), j.optString("message"), nickname)
    }

    /**
     * 登录结果。
     *
     * 第⑤点报的是「密码是对的也提示登录失败」—— 根因就在这里：原来的
     * `loginPhone` 返回 `Boolean`，而 `Client.tryPost` 会把**网络异常**压成
     * `{code:-1}`、把**参数错误**压成 `{code:400}`，几种完全不同的失败在
     * 布尔值里长得一模一样，界面只能笼统地说「请检查账号密码」。密码明明
     * 是对的，用户就被这句话劝回去反复改密码。
     *
     * 所以这里把 code 与 message 原样带出来，由界面按真实原因说话。
     * code 约定：200 成功 / -1 网络或请求层失败（`__transport`）/ 其余为服务端码。
     */
    /**
     * 发短信验证码的结果。
     *
     * 用户 m47766 曾把这条路整个删掉（App 发码会被风控压到 4 位、甚至 406），
     * 用户 m47944 又要求回到应用内 —— 所以现在打的是**网页端那条接口**
     * （见 [sendCaptcha] 的说明），用同一个 `CaptchaSend` 表达成功与失败：
     * [err] 为空即发送成功，[coolDownMs] 是服务端或本地约定的重发间隔。
     */
    data class CaptchaSend(val err: String?, val coolDownMs: Long = 0, val via: String = "api")

    data class LoginResult(val code: Int, val message: String, val verify: RiskVerify? = null) {
        val ok: Boolean get() = code == 200

        /** 给人看的一句话。非 200 时优先用服务端 message，没有才回落。 */
        val hint: String
            get() = when {
                ok -> "登录成功"
                code == -1 -> "网络连接失败，请检查网络后重试"
                // -462 是账号级风控门（新设备登录时网易云回的就是「请确认是否本人账号」）。
                // 服务端那句话本身没告诉用户下一步怎么做，这里给一句能操作的；
                // 真正能做的动作由 [verify] 交给界面弹安全验证。
                code == -462 -> "网易云要求先完成安全验证（请确认是否本人账号）。可以改用密码登录，或过一会儿再试"
                message.isNotBlank() -> message
                code == 400 -> "手机号或密码格式不对"
                code == 502 -> "账号或密码错误"
                code == 509 -> "登录过于频繁，请稍后再试"
                code == 8810 || code == 8811 -> "需要完成安全验证，请稍后再试"
                else -> "登录失败（错误码 $code）"
            }
    }

    /**
     * 手机号 + 密码登录。
     *
     * `password` 必须发 **MD5 之后**的那串。服务端在 /weapi/login/cellphone 里
     * 只看得到 `md5_password`，它要是空才自己 `MD5(password)` —— 我们发明文过去，
     * 服务端会拿明文再算一次，出来是另一个哈希，于是永远回 502「账号或密码错误」。
     * 桌面版踩过同一个坑（`netease-lite\electron\api\endpoints.js` 的 `loginPhone`）。
     */
    suspend fun loginPhone(phone: String, password: String, countrycode: String = "86"): LoginResult {
        ensureOsCookie()
        val body = JSONObject()
            .put("phone", normalizePhone(phone))
            .put("password", md5Hex(password))
            .put("countrycode", countrycode)
            .put("rememberLogin", "true")

        // 用户 m46693：密码正确也弹「网易云要求先完成安全验证」。实测（探针
        // `netease-lite\_probe\probe-login-shapes.cjs`、`probe-login-app.cjs`）：
        //   weapi  /login/cellphone    → -462（连不存在的号码也先撞门，是 IP 级）
        //   appapi /api/login/cellphone → 501「账号或密码错误」
        // 所以先走 App 方言；501/502/503 是凭据错误，直接当最终答案抛给界面，
        // 别再用网页方言撞门把真实原因盖掉。
        val app = loginApp(body)
        if (app.ok) return app
        if (isCredentialError(app.code)) return app

        val web = loginGated("/login/cellphone", body)
        return if (web.ok || web.verify != null) web else app.takeIf { it.code != -1 } ?: web
    }

    /**
     * App 方言登录（`interface.music.163.com/api/...` 明文 POST）。
     *
     * 它不走 -462 风控门：错密码回 501、错验证码回 503，都是正常业务码，
     * 说明服务端真的在校验凭据。登录态可能以响应体 `cookie` 字段下发，
     * 由 [Client.absorbCookieField] 收进 jar。
     */
    private suspend fun loginApp(body: JSONObject): LoginResult {
        val attempts = listOf(
            "/api/login/cellphone" to body,
            "/api/w/login/cellphone" to JSONObject(body.toString()).put("type", "1").put("https", "true"),
        )
        var last = LoginResult(-1, "登录失败")
        for ((path, data) in attempts) {
            last = try {
                val j = Client.postApp(path, data, lenient = true)
                Client.absorbCookieField(j)
                val code = j.optInt("code", if (CookieJar.isLoggedIn) 200 else 500)
                LoginResult(code, j.optString("message").ifEmpty { j.optString("msg") })
            } catch (e: TransportException) {
                LoginResult(-1, e.message ?: "网络连接失败")
            } catch (e: ApiException) {
                LoginResult(e.code, e.message ?: "登录失败")
            }
            if (last.ok || CookieJar.isLoggedIn) return LoginResult(200, "登录成功")
            if (isCredentialError(last.code)) return last
        }
        return last
    }

    /** 501 密码错 / 502 账号密码错 / 503 验证码错 —— 这些是最终答案，不必再撞风控门。 */
    private fun isCredentialError(code: Int): Boolean = code == 501 || code == 502 || code == 503

    /**
     * 让请求看起来像 PC 网页端（和官方接口库一样在登录前把 `os` 设成 `pc`）。
     *
     * 我们的 jar 里平时只有 `MUSIC_U` / `NMTID`，缺这个环境标识时服务端看到的
     * 是一个「什么客户端都不是」的陌生会话，-462 风控更容易直接命中。
     */
    private fun ensureOsCookie() = CookieJar.setIfAbsent("os", "pc")

    /**
     * 登录类接口的统一出口：把 `-462`（账号级安全验证门）连同它带回的
     * 一整套 `verifyType / verifyId / verifyToken / event_id / sign` 一起交给界面。
     *
     * 为什么不能继续用 `Client.tryPost`：它把非 200 压成 `{code, message}`，
     * **payload 被丢掉**，而换二维码要的正是 payload 里那一包参数（桌面版
     * `followOutcome` 踩过同一个坑，见 `netease-lite\electron\api\endpoints.js`）。
     * 所以这里直接调 [Client.post] 并显式接住 [ApiException]。
     */
    private suspend fun loginGated(path: String, data: JSONObject): LoginResult = try {
        val j = Client.post(path, data)
        LoginResult(j.optInt("code", 500), j.optString("message"))
    } catch (e: ApiException) {
        val v = riskVerifyFrom(e.payload)
        if (e.code == -462) {
            // -462 就是风控门，即便这一包没带 verifyToken 也得让界面把话说清楚，
            // 不能退化成一句「请确认是否本人账号」让用户无处下手（m45394）。
            val hint = if (v != null) e.message ?: "需要安全验证" else
                "网易云要求先做一次安全验证，这次没拿到验证参数，可以改用密码登录再试"
            LoginResult(-462, hint, v)
        } else {
            LoginResult(e.code, e.message ?: "登录失败")
        }
    } catch (e: TransportException) {
        LoginResult(-1, e.message ?: "网络连接失败")
    }

    /** 从 `-462` 的响应体里抽出安全验证参数；形状不对时返回 null。 */
    private fun riskVerifyFrom(payload: JSONObject?): RiskVerify? {
        // 有的接口把参数包在 `data` 里，有的直接摊在顶层 —— 两个形状都认，
        // 否则界面只会显示一句「请确认是否本人账号」，换二维码那条路走不下去。
        val d = payload?.optJSONObject("data") ?: payload ?: return null
        // 这里必须用 strOrEmpty 而不是 optString：风控这一包在「没下发 token」时给的是
        // JSON null，`optString` 会变成字面量 "null" —— 它非空，于是骗过下面这道检查，
        // 后面拼出 `verifyToken=null` 的废地址（m45394 实测：服务端把它重定向到 http 下载页，
        // 再被 usesCleartextTraffic="false" 拦成 ERR_CLEARTEXT_NOT_PERMITTED）。
        val token = d.strOrEmpty("verifyToken")
        if (token.isEmpty()) return null
        val params = d.optJSONObject("params")
        return RiskVerify(
            verifyType = d.optString("verifyType"),
            verifyId = d.optString("verifyId"),
            verifyToken = token,
            blockText = d.optString("blockText"),
            eventId = params?.optString("event_id") ?: "",
            sign = params?.optString("sign") ?: "",
            // `optString` 会把 JSON 里的 null 变成**字面量 "null"**，而不是空串。
            // 直接把 "null" 当 URL 塞给 WebView，就是一片白屏（m45394 实测踩到）。
            verifyUrl = d.strOrEmpty("url"),
        )
    }

    /**
     * 取字符串，且把 `null` / `"null"` / 空白都当成空串。
     *
     * `JSONObject.optString(k)` 遇到 JSON null 会返回 "null" 这个四字母字符串，
     * `isBlank()` 也拦不住它 —— 播放直链、验证页地址都吃过这个亏。
     */
    private fun JSONObject.strOrEmpty(key: String): String {
        val v = opt(key) ?: return ""
        if (v == JSONObject.NULL) return ""
        val s = v.toString().trim()
        return if (s == "null") "" else s
    }

    /**
     * 用 `-462` 带回的参数换一张安全验证二维码（桌面版 `riskQr` 的移植）。
     *
     * 风控接口把成功写成**字符串** `"200"`，所以必须 `lenient = true` 走宽松解析，
     * 否则成功会被当失败抛出。
     */
    suspend fun riskQr(v: RiskVerify): RiskQr {
        val params = JSONObject().put("event_id", v.eventId).put("sign", v.sign).toString()
        val body = JSONObject()
            .put("verifyConfigId", v.verifyId)
            .put("verifyType", v.verifyType)
            .put("token", v.verifyToken)
            .put("params", params)
            .put("size", 150)

        // 两条通道轮流试（m45394 的「刷新二维码没反应」修完界面后仍可能取不到图，
        // 多一条通道就多一次机会）：
        //   1. 网页方言 /weapi/frontrisk/verify/getqrcode —— 和桌面版一致；
        //   2. App 方言 interface.music.163.com/api/frontrisk/verify/getqrcode。
        // 探针实测两条通道都存在：参数不对时都回 {"code":"400","message":"param error"}，
        // 说明通道本身没问题，失败只可能是参数过期（-462 那一包参数有时效）。
        var lastMsg = ""
        for (attempt in 0..1) {
            val j = runCatching {
                if (attempt == 0) Client.tryPost("/frontrisk/verify/getqrcode", body, lenient = true)
                else Client.postApp("/api/frontrisk/verify/getqrcode", body)
            }.getOrNull() ?: continue
            val d = j.optJSONObject("data") ?: JSONObject()
            val qrCode = d.optString("qrCode")
            if (qrCode.isNotEmpty()) {
                // 官方 H5 验证页：手机上直接打开即可完成验证（与扫码等价），
                // 而用户此刻正站在这台手机上 —— 这比二维码更实用。
                val url = "https://st.music.163.com/encrypt-pages" +
                    "?qrCode=" + urlEncode(qrCode) +
                    "&verifyToken=" + urlEncode(v.verifyToken) +
                    "&verifyId=" + urlEncode(v.verifyId) +
                    "&verifyType=" + urlEncode(v.verifyType) +
                    "&params=" + urlEncode(params)
                return RiskQr(ok = true, qrCode = qrCode, imageUrl = d.strOrEmpty("imageUrl"), verifyUrl = url)
            }
            val msg = j.optString("message").ifEmpty { j.optString("msg") }
            if (msg.isNotEmpty()) lastMsg = msg
        }
        // 登录场景的死结：账号还没登进来，getqrcode 一律 301「un login」，换不出二维码。
        // 所以退到「官方 H5 验证页」——它只认 verifyToken/verifyId/verifyType/params，
        // 不需要登录态。桌面版（`electron/api/endpoints.js` 的 riskQr）就是这么拼的，
        // 这里补上同一套：服务端给了 url 就用它的，没给就自己拼。
        val h5 = v.verifyUrl.ifBlank {
            if (v.verifyToken.isBlank()) {
                ""
            } else {
                "https://st.music.163.com/encrypt-pages" +
                    "?verifyToken=" + urlEncode(v.verifyToken) +
                    "&verifyId=" + urlEncode(v.verifyId) +
                    "&verifyType=" + urlEncode(v.verifyType) +
                    "&params=" + urlEncode(params)
            }
        }
        if (h5.isNotBlank()) {
            // 服务端偶尔给 http:// 的验证页地址，而清单里 `usesCleartextTraffic="false"`
            // 会把它拦成 `net::ERR_CLEARTEXT_NOT_PERMITTED`（白屏）。这里统一换 https
            // —— 同一套 NOS 上传节点踩过完全一样的坑。
            return RiskQr(ok = true, verifyUrl = h5.replaceFirst("^http://", "https://"))
        }
        return RiskQr(
            ok = false,
            message = if (lastMsg.isEmpty()) "二维码获取失败" else "$lastMsg（验证参数可能已过期，请重新点「登录」再试）",
        )
    }

    /** 轮询扫码 / H5 验证结果。[RiskQrStatus.done] 为 true 就可以重试登录了。 */
    suspend fun riskQrStatus(qrCode: String): RiskQrStatus {
        val j = Client.tryPost("/frontrisk/verify/qrcodestatus", JSONObject().put("qrCode", qrCode), lenient = true)
        val d = j.optJSONObject("data") ?: JSONObject()
        val raw = d.opt("qrCodeStatus")
        val status = raw?.toString()?.toIntOrNull() ?: -1
        return RiskQrStatus(done = status >= 2, status = status, message = j.optString("message"))
    }

    /** 把一张图片抓成字节（安全验证二维码用：CDN 有防盗链，Coil 裸取会被 403）。 */
    suspend fun imageBytes(url: String): ByteArray? = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext null
        // 明文 http 会被 `AndroidManifest.xml` 的 `usesCleartextTraffic="false"` 直接掐掉
        // （抛出 IOException → 上面 catch 成 null → 二维码一片空白）。跟 NOS 上传节点
        // 踩的是同一个坑：先按 https 试，不行再退回原样再试一次。
        val https = if (url.startsWith("http://")) "https://" + url.removePrefix("http://") else url
        fetchImageBytes(https) ?: (if (https != url) fetchImageBytes(url) else null)
    }

    private fun fetchImageBytes(url: String): ByteArray? = try {
        val req = okhttp3.Request.Builder()
            .url(url)
            .header("User-Agent", Http.UA)
            .header("Referer", Http.BASE + "/")
            .get()
            .build()
        Client.http.newCall(req).execute().use { res ->
            if (res.isSuccessful) res.body?.bytes() else null
        }
    } catch (e: Exception) {
        null
    }

    /**
     * 发送短信验证码 —— **由 WebView 在 music.163.com 的页面会话里发**。
     *
     * 网页登录弹窗点「获取验证码」走的就是 `/api/sms/captcha/sent`（首页
     * `var GEnc = true`，`bc4q.redefine` 会把它改写成 `/weapi/sms/captcha/sent`
     * 并做 weapi 加密），参数也只有 `{ cellphone, ctcode }` —— 和我们原来发的一模一样，
     * 但服务端给的仍然是 4 位码。
     *
     * 差别不在参数，在会话：服务端按这次请求所处的会话风险档决定发几位。网页是 6 位，
     * 靠的是真浏览器环境 —— `sDeviceId` / `ntes_utid` / `WM_NI` / `WM_NIKE` /
     * `__snaker__id` 这批 cookie 只有页面 JS 跑起来才生成，客户端再怎么拼 Referer /
     * UA / `os=pc` 都补不出来，TLS 指纹也不一样（详见 [WebBridge]）。
     *
     * 所以这里先让 [WebBridge] 用隐藏 WebView 去发；WebView 不在（登录页没挂上）
     * 或网页会话没起来时才回落到原生请求，保证用户不会因为这条路坏了就收不到码。
     */
    suspend fun sendCaptcha(phone: String, countrycode: String = "86"): CaptchaSend {
        val national = normalizePhone(phone)
        sendCaptchaViaWeb(national, countrycode)?.let { return it }

        ensureOsCookie()
        ensureVisitor()
        val j = try {
            Client.tryPost(
                "/sms/captcha/sent",
                JSONObject().put("cellphone", national).put("ctcode", countrycode),
            )
        } catch (e: Exception) {
            return CaptchaSend(e.message?.takeIf { it.isNotBlank() } ?: "网络连接失败")
        }
        val code = j.optInt("code", 500)
        if (code == 200 && j.opt("data") != false) return CaptchaSend(null, 60000)
        val msg = j.optString("message").ifEmpty { j.optString("msg") }
            .ifEmpty { if (code == 406) "操作频繁，请稍候再试" else "发送失败" }
        return CaptchaSend(msg, if (code == 405 || code == 406) 60000 else 0)
    }

    /**
     * 让 [WebBridge] 发一次验证码 —— **直接调网页自己那行 JS**。
     *
     * 网页登录弹窗点「获取验证码」执行的就是 `bc4q('/api/sms/captcha/sent', {data})`，
     * 页面里的 `GEnc` 改写会自动把它变成 `/weapi/sms/captcha/sent` 并由页面自己加密、
     * 注入 csrf。这里不再自己拼 weapi，而是把网页那一击原样交给页面。
     * `isBindPhone:false` 也照网页带上 —— 网页的 `yf6C()` 会先读它判断走普通发码
     * 还是安全发码，然后才从 data 里删掉。
     *
     * @return WebView 不可用时 null，交给调用方回落。
     */
    private suspend fun sendCaptchaViaWeb(
        national: String,
        countrycode: String,
    ): CaptchaSend? {
        if (!WebBridge.attached) return null

        var j: JSONObject? = runCatching {
            WebBridge.callApi(
                "/api/sms/captcha/sent",
                JSONObject()
                    .put("isBindPhone", false)
                    .put("cellphone", national)
                    .put("ctcode", countrycode),
            )
        }.getOrNull()

        // 请求层不可用（页面改版 / NEJ 没加载出来）→ 退到「页面上下文里自己 fetch」，
        // 仍然是网页会话，只是要我们自己拼 weapi。两条都失败才交给原生回落。
        if (j == null || !j.has("code")) j = sendCaptchaViaWebFetch(national, countrycode)
        if (j == null || !j.has("code")) return null

        val code = j.optInt("code", 500)
        // WebView 那套 cookie 抄回自己的 jar：后续回落请求的风险档也会好一些。
        runCatching {
            WebBridge.cookies().forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) CookieJar.set(k, v) }
        }
        if (code == 200 && j.opt("data") != false) return CaptchaSend(null, 60000, "web")
        val msg = j.optString("message").ifEmpty { j.optString("msg") }
            .ifEmpty { if (code == 406) "操作频繁，请稍候再试" else "发送失败" }
        return CaptchaSend(msg, if (code == 405 || code == 406) 60000 else 0, "web")
    }

    /** 发码的次选：页面上下文里自己 fetch（请求层不可用时）。 */
    private suspend fun sendCaptchaViaWebFetch(
        national: String,
        countrycode: String,
    ): JSONObject? {
        val cookies = runCatching { WebBridge.cookies() }.getOrNull() ?: return null
        val csrf = cookies["__csrf"] ?: ""
        val payload = JSONObject()
            .put("cellphone", national)
            .put("ctcode", countrycode)
            .put("csrf_token", csrf)
        val form = Weapi.encode(payload.toString())
        return runCatching {
            WebBridge.postForm("/weapi/sms/captcha/sent?csrf_token=${urlEncode(csrf)}", form)
        }.getOrNull()
    }

    /**
     * 手机号 + 验证码登录（发码见 [sendCaptcha]）。
     *
     * 顺序很重要：**先走网页会话**。验证码是网页会话发的，服务端把它记在那个会话名下；
     * 换别处（App 方言 / 原生 cookie）去换票据，轻则 `503 验证码错误`，重则 `-462`
     * 安全验证 —— 用户看到的就是「码明明对，登录就是不过」。所以先在同一个网页会话里
     * 登录，票据（MUSIC_U）也从 WebView 的 CookieManager 抄回来；WebView 不在才退到
     * App 方言 → 网页方言那几路口子。
     */
    suspend fun loginCaptcha(phone: String, captcha: String, countrycode: String = "86"): LoginResult {
        val national = normalizePhone(phone)
        loginCaptchaViaWeb(national, captcha, countrycode)?.let { return it }

        ensureOsCookie()
        ensureVisitor()
        val body = JSONObject()
            .put("phone", national)
            .put("countrycode", countrycode)
            .put("captcha", captcha)
            .put("rememberLogin", "true")

        // 只有真的把票据（MUSIC_U）拿回来才算成功。用户 m48311 第②点报的
        // 「登录后主页还是未登录」就是被下面那条 `/sms/captcha/verify` 骗的：
        // 它只回答「这个码对不对」，码对了回 200，**但不发 MUSIC_U**。
        val app = loginApp(body)
        if (app.ok && CookieJar.isLoggedIn) return app
        if (isCredentialError(app.code)) return app

        var last: LoginResult = app
        val webAttempts = listOf(
            "/w/login/cellphone" to JSONObject(body.toString()).put("type", "1").put("https", "true"),
            "/login/cellphone" to body,
        )
        for ((path, data) in webAttempts) {
            val r = loginGated(path, data)
            if (r.ok && CookieJar.isLoggedIn) return r
            if (r.verify != null) return r
            last = r
        }

        // 到这儿两条登录口都没给出会话。再单独校验一次验证码：码对就说明
        // 「不是码的问题，是服务端这次没给票据」，把话说明白，别让界面以为登录成功了。
        val checked = runCatching {
            Client.tryPost(
                "/sms/captcha/verify",
                JSONObject().put("cellphone", national).put("ctcode", countrycode).put("captcha", captcha),
            )
        }.getOrNull()
        if (checked != null && checked.optInt("code") == 200 && !CookieJar.isLoggedIn) {
            return LoginResult(
                0,
                "验证码是对的，但这次没拿到登录票据（服务端风控），稍后重试一次，或改用密码登录",
            )
        }
        return last
    }

    /**
     * 在网页会话里登录，成功后把 `MUSIC_U` 从 CookieManager 抄进 [CookieJar]。
     *
     * 复刻网页登录弹窗那一串动作（`Shell.kt` 里 `hv2a` 那段）：
     *
     *     i4O = { countrycode, phone, rememberLogin, captcha }
     *     l2G.vX0G(this.jd4s)                  // 先取设备令牌
     *     this.jd4s(token)                     // 拿到后
     *       Ar6d.checkToken = token
     *       S6S.bFJ0K({ data: Ar6d })          // → captcha-login →
     *                                          //   bc4q('/api/login/cellphone')
     *
     * **`checkToken` 是网页登录的一部分**，之前漏了它，等于提交了一次「没有设备
     * 信息」的登录。现在补上：令牌由页面里的 Watchman SDK 现算（[WebBridge.getCheckToken]），
     * 算不出来就按网页的降级路径留空。
     *
     * @return WebView 不可用时 null（交给调用方走回落）；服务端答了业务码就返回结果；
     *   `-462` 会连同安全验证参数一起带出来。
     */
    private suspend fun loginCaptchaViaWeb(
        national: String,
        captcha: String,
        countrycode: String,
    ): LoginResult? {
        if (!WebBridge.attached) return null

        // 网页顺序：先取 checkToken，再提交。取不到就留空，照网页的降级路径走。
        val checkToken = runCatching { WebBridge.getCheckToken() }.getOrNull().orEmpty()

        val data = JSONObject()
            .put("countrycode", countrycode)
            .put("phone", national)
            .put("rememberLogin", true)
            .put("captcha", captcha)
            .put("checkToken", checkToken)

        // 主路：网页自己的请求层。网页降级配置 `GDegradeConfig.degradeLogin` 为真时用
        // `captcha-login`（`/api/login/cellphone`），否则走 `mobile-login`
        // （`/api/w/login/cellphone`）；拿不到 checkToken 时优先试前者。
        val paths = if (checkToken.isNotEmpty()) {
            listOf("/api/w/login/cellphone", "/api/login/cellphone")
        } else {
            listOf("/api/login/cellphone", "/api/w/login/cellphone")
        }

        var j: JSONObject? = null
        for (path in paths) {
            val payload = if (path.contains("/w/login")) {
                JSONObject(data.toString()).put("type", "1").put("https", "true")
            } else {
                data
            }
            val r = runCatching { WebBridge.callApi(path, payload) }.getOrNull()
            if (r != null && r.has("code")) { j = r; break }
        }

        // 次选：请求层不可用时，页面上下文里自己 fetch（仍是网页会话，只是自己拼 weapi）。
        if (j == null || !j.has("code")) j = loginCaptchaViaWebFetch(data)
        if (j == null || !j.has("code")) return null

        val code = j.optInt("code", 500)
        val msg = j.optString("message").ifEmpty { j.optString("msg") }

        if (code == 200) {
            // 票据在 WebView 的 cookie 里 —— 抄回来，App 后续所有请求才算登录。
            val after = runCatching { WebBridge.cookies() }.getOrNull().orEmpty()
            for ((k, v) in after) if (k.isNotBlank() && v.isNotBlank()) CookieJar.set(k, v)
            runCatching { CookieManager.getInstance().flush() }
            if (!CookieJar.isLoggedIn && j.optJSONObject("profile") != null) {
                // 极端情况：cookie 读不到但服务端已经认了，至少别把人挡在门外。
                return LoginResult(200, "登录成功")
            }
            return LoginResult(200, "登录成功")
        }
        if (isCredentialError(code)) return LoginResult(code, msg.ifBlank { "验证码错误" })
        if (code == -462) {
            val v = riskVerifyFrom(j)
            return LoginResult(
                -462,
                if (v != null) msg.ifBlank { "需要安全验证" }
                else "网易云要求先做一次安全验证，这次没拿到验证参数，可以改用密码登录再试",
                v,
            )
        }
        return LoginResult(code, msg.ifBlank { "登录失败" })
    }

    /** 登录的次选：页面上下文里自己 fetch（网页请求层不可用时）。 */
    private suspend fun loginCaptchaViaWebFetch(data: JSONObject): JSONObject? {
        val cookies = runCatching { WebBridge.cookies() }.getOrNull() ?: return null
        val csrf = cookies["__csrf"] ?: ""
        val withCsrf = JSONObject(data.toString()).put("csrf_token", csrf)
        val form = Weapi.encode(withCsrf.toString())
        for (path in listOf("/weapi/w/login/cellphone", "/weapi/login/cellphone")) {
            val j = runCatching {
                WebBridge.postForm("$path?csrf_token=${urlEncode(csrf)}", form)
            }.getOrNull()
            if (j != null && j.has("code")) return j
        }
        return null
    }

    /**
     * 补一对访客指纹 cookie：`_ntes_nnid` 与 `_ntes_nuid`（用户 m47944）。
     *
     * 网页上这两个 cookie **完全是客户端生成的**（首页首访、带 jar 二次访都没有
     * 任何 `Set-Cookie`），算法在 `core.js` 的 `fetch_visitor_hash()`：
     * 先 `str_to_ent()`（码点 > 255 写成 `&#十进制;`）再取 md5 十六进制，
     * 写回时 `_ntes_nnid = hash,时间戳`、`_ntes_nuid = hash`。
     * 已有就留着 —— 每次重算等于每次都是新访客。
     */
    private fun ensureVisitor() {
        if (CookieJar.get("_ntes_nnid") != null && CookieJar.get("_ntes_nuid") != null) return
        val now = System.currentTimeMillis()
        val seed = buildString {
            append(now).append(Math.random())
            append("https://music.163.com/")
            append("")
            append(1080).append(2280)
            append(System.getProperty("http.agent") ?: "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
            append(CookieJar.getCookieString())
            append("1080:1974")
        }
        val hash = md5Hex(strToEnt(seed).toByteArray(Charsets.UTF_8))
        CookieJar.set("_ntes_nnid", "$hash,$now")
        CookieJar.set("_ntes_nuid", hash)
    }

    /** 复刻网页 `str_to_ent()`：码点 > 255 的字符写成 `&#十进制;`。 */
    private fun strToEnt(s: String): String = buildString {
        for (ch in s) {
            val c = ch.code
            if (c > 255) append("&#").append(c).append(';') else append(ch)
        }
    }

}

/**
 * 一页歌（歌手「全部歌曲」在用）。
 *
 * [total] 是服务端说的总首数，[more] 是「还有下一页」；这两个字段决定了
 * 页头「共 N 首」和底部那颗「加载更多」要不要出现。
 */
data class SongPage(val songs: List<Song>, val total: Int, val more: Boolean)

/**
 * 歌手专辑的一页（用户 m02044 第①点）。
 *
 * [more] 表示服务端还有下一段，界面据此决定要不要继续给「加载更多」。
 */
data class AlbumPage(val albums: List<Album>, val more: Boolean)

/**
 * `-462` 带回的一包安全验证参数（用户 m03593 第⑥点）。
 *
 * 服务端在这个门里会附带 `verifyType / verifyId / verifyToken` 和一组
 * `params.event_id + params.sign`，拿它们去 [Endpoints.riskQr] 换二维码或
 * H5 验证链接。[blockText] 是网易云自己写的那句拦截说明（通常就是
 * 「请确认是否本人账号」），没有就用界面上的默认文案。
 */
data class RiskVerify(
    val verifyType: String,
    val verifyId: String,
    val verifyToken: String,
    val blockText: String = "",
    val eventId: String = "",
    val sign: String = "",
    /**
     * 服务端随 `-462` 直接给出的验证页地址（`https://st.music.163.com/encrypt-pages?...`）。
     *
     * 这条**必须**留着：登录场景下账号还没登进来，`/frontrisk/verify/getqrcode` 一律回
     * `{"code":"301","message":"un login"}`（实测），换不出二维码；但响应体里的 `url`
     * 本身就是可用的验证入口，手机点开即可完成验证。少了它，登录这道门就彻底没路可走
     * ——用户看到的就是「二维码一直刷新不出来」（m45394）。
     */
    val verifyUrl: String = "",
)

/** 一张安全验证二维码 / 一条等价的 H5 验证链接。 */
data class RiskQr(
    val ok: Boolean = false,
    val qrCode: String = "",
    val imageUrl: String = "",
    val verifyUrl: String = "",
    val message: String = "",
)

/**
 * 轮询结果。[status] 是服务端的 `qrCodeStatus`：0 未扫 / 1 已扫未确认 /
 * 2 已完成 —— 所以 `>= 2` 才算 [done]。
 */
data class RiskQrStatus(val done: Boolean = false, val status: Int = -1, val message: String = "")

/** H5 验证链接里的参数要百分号编码，和 [Client] 内部同一套规则。 */
private fun urlEncode(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
