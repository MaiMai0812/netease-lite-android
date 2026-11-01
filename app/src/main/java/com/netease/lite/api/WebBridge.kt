package com.netease.lite.api

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

/**
 * 网页会话桥 —— 让**真正的 WebView** 替 App 发「只认网页会话」的那两条请求。
 *
 * ## 为什么不能自己拼请求
 *
 * 短信验证码是 4 位还是 6 位，不由接口参数决定，而是服务端按**这次请求所处的会话
 * 风险档**决定。我们原来在主进程/OkHttp 里拼 cookie、`os=pc`、Referer、UA，
 * 解决了「像网站」，但服务端还看浏览器环境本身：`sDeviceId`、`ntes_utid`、`WM_NI`、
 * `WM_NIKE`、`__snaker__id` 这批 cookie **只有页面里的 JS 跑起来才生成**，
 * 客户端算不出来；再加上 TLS 指纹与页面内那层 weapi 加密，才会被判成「网页会话」。
 *
 * 实测（桌面端 `netease-lite\_probe\probe-bridge.cjs`，同 IP 同一时刻同一条接口）：
 *   隐藏浏览器窗口里的页面自己发 → `{"code":200,"data":true}`
 *   主进程拿同一份 cookie 直发   → `406 操作频繁`
 *
 * ## 怎么用
 *
 * 一个 1dp、不可见的 [WebView] 加载 `https://music.163.com/`，等页面 JS 把指纹 cookie
 * 写完（`NMTID` + `sDeviceId`），之后所有请求都在**页面上下文**里 `fetch` 发出 ——
 * cookie、UA、Referer、Origin、TLS 全由 WebView 自己处理，和用户在网页上点一样。
 *
 * 两个必须踩对的点：
 *  1. `evaluateJavascript` **不会等 Promise**，异步函数只会回 `{}`。所以每次请求是
 *     「先注入 fetch，把结果写进 `window.__nl`，然后轮询那个槽位」。
 *  2. WebView 的 CookieManager 和 App 自己的 [CookieJar] 是两套。登录成功后要把
 *     `MUSIC_U` 从 CookieManager 抄回 [CookieJar]，否则 App 仍然认为自己没登录。
 */
object WebBridge {

    private const val HOME = "https://music.163.com/"

    /** 主线程 Handler：`evaluateJavascript` 只能在 WebView 所属线程调用。 */
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var view: WebView? = null

    /** 页面已经把指纹写齐。页面被销毁时复位。 */
    @Volatile
    private var ready = false

    /** 当前是否挂着可用窗口（登录页在组合时挂上，离开时摘掉）。 */
    val attached: Boolean get() = view != null

    /**
     * 由 Compose 的 `AndroidView` 在登录页创建。
     *
     * 必须在主线程调用；同一时间只保留一个实例（旧的先销毁，避免两个会话同时改 cookie）。
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun create(context: android.content.Context): WebView {
        view?.let { old ->
            runCatching { old.destroy() }
            view = null
        }
        ready = false

        val wv = WebView(context.applicationContext).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            // 必须是桌面 UA：移动 UA 会被导去 m 站，那个页面没有首页那套 API 层。
            settings.userAgentString = Http.UA
            settings.mediaPlaybackRequiresUserGesture = false
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(v: WebView?, url: String?) {
                    super.onPageFinished(v, url)
                    // 首页是 SPA，onPageFinished 时指纹 cookie 往往还没写完；
                    // 这里只是记一笔，真正的判据在 awaitReady() 里轮询 cookie。
                }
            }
        }
        view = wv
        wv.loadUrl(HOME)
        return wv
    }

    /** 登录页离开时摘掉（cookie 已经落在 CookieManager 里，不会丢）。 */
    fun detach() {
        val wv = view ?: return
        view = null
        ready = false
        main.post {
            runCatching {
                wv.stopLoading()
                (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                wv.destroy()
            }
            runCatching { CookieManager.getInstance().flush() }
        }
    }

    // ---------------------------------------------------------------- 基础能力

    /**
     * 跑一段 JS，返回它的字符串结果。
     *
     * `evaluateJavascript` 的回调值是 JSON 编码过的（`"abc"` / `null` / `{}`），
     * 这里解一层再交出去；超时返回 null。
     */
    suspend fun eval(js: String, timeoutMs: Long = 12000): String? = withContext(Dispatchers.Main) {
        val wv = view ?: return@withContext null
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<String?> { cont ->
                var resumed = false
                wv.evaluateJavascript(js) { raw ->
                    if (!resumed) {
                        resumed = true
                        if (cont.isActive) cont.resume(decodeJsResult(raw))
                    }
                }
                // 页面被销毁 / 回调永远不来时别把协程吊死。
                cont.invokeOnCancellation { resumed = true }
            }
        }
    }

    /** 把 `evaluateJavascript` 的 JSON 结果解成字符串。 */
    private fun decodeJsResult(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty() || s == "null") return null
        return runCatching {
            when (val v = JSONTokener(s).nextValue()) {
                is String -> v
                null -> null
                else -> v.toString()
            }
        }.getOrNull()
    }

    /**
     * 等页面把指纹写完。
     *
     * 判据用 `NMTID` + `sDeviceId`：后者由页面里的设备指纹脚本写入，最晚出现。
     * 不用 `onPageFinished` 做判据 —— 首页是 SPA，`onPageFinished` 时那批 cookie
     * 往往还没写完。
     */
    suspend fun awaitReady(timeoutMs: Long = 25000): Boolean {
        if (ready) return true
        if (view == null) return false
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (view == null) return false
            val c = cookieHeader()
            if (c.contains("NMTID=") && c.contains("sDeviceId=")) {
                ready = true
                return true
            }
            // 兜底：万一某个版本不再写 sDeviceId，只要 NMTID 在、页面能跑 JS 就继续，
            // 别让整条路卡死在等待上。
            if (c.contains("NMTID=") && System.currentTimeMillis() > deadline - timeoutMs / 3) {
                ready = true
                return true
            }
            delay(300)
        }
        return false
    }

    /** 当前 WebView 会话里的 cookie（`name -> value`）。 */
    suspend fun cookies(): Map<String, String> = withContext(Dispatchers.Main) {
        val raw = runCatching { CookieManager.getInstance().getCookie(HOME) }.getOrNull().orEmpty()
        val out = LinkedHashMap<String, String>()
        for (part in raw.split(';')) {
            val i = part.indexOf('=')
            if (i > 0) out[part.substring(0, i).trim()] = part.substring(i + 1).trim()
        }
        out
    }

    /** 只取一段 Cookie 头字符串（App 方言拼头部 cookie、判断登录态时方便）。 */
    suspend fun cookieHeader(): String = withContext(Dispatchers.Main) {
        runCatching { CookieManager.getInstance().getCookie(HOME) }.getOrNull().orEmpty()
    }

    /** 把 App 自己 jar 里的 cookie 灌进 WebView（粘贴 Cookie 登录后，网页那边也该是登录态）。 */
    suspend fun importCookies(cookieString: String) = withContext(Dispatchers.Main) {
        val cm = CookieManager.getInstance()
        for (part in cookieString.split(';')) {
            val i = part.indexOf('=')
            if (i <= 0) continue
            val k = part.substring(0, i).trim()
            val v = part.substring(i + 1).trim()
            if (k.isEmpty()) continue
            runCatching { cm.setCookie(HOME, "$k=$v; domain=.music.163.com; path=/") }
        }
        runCatching { cm.flush() }
        Unit
    }

    // ---------------------------------------------------------------- 发请求

    /**
     * 用**网页自己的请求层**调一个接口 —— 逐字对应网页里那行 JS。
     *
     * 网页登录弹窗点「获取验证码」执行的就是：
     *
     *     S6S.yf6C({ data: { isBindPhone:false, cellphone, ctcode } })
     *       → p4C.A6T("captcha-send")            // url: '/api/sms/captcha/sent'
     *       → t8i.bc4q('/api/sms/captcha/sent', { data, onload, onerror })
     *
     * `bc4q` 是 NEJ 的请求入口，首页那段 `var GEnc = true; t8i.bc4q = redefine(...)`
     * 已经把 `/api/...` 自动改写成 `/weapi/...` 并由**页面自己**做 weapi 加密、
     * 注入 `csrf_token`。所以调它就等于复刻网页那一击。
     *
     * 不能把这行 JS 复制到 Kotlin 里：`bc4q` 不是自包含函数，它挂在页面的 `NEJ`
     * 运行时上；粘到客户端只会得到 `NEJ is not defined`。正确做法是让它在页面里跑。
     *
     * @param path 网页里的原始地址，例如 `/api/sms/captcha/sent`
     * @param data 请求体（网页传什么就传什么）
     * @return 服务端 JSON；请求层不在 / 超时返回 null
     */
    suspend fun callApi(path: String, data: JSONObject, timeoutMs: Long = 25000): JSONObject? {
        if (!awaitReady()) return null
        val id = "s" + System.nanoTime()
        val kickoff = "(function(){try{" +
            "var N=window.NEJ;if(!N)return 'NO-NEJ';" +
            "var j=N.P('nej.j');if(!j||typeof j.bc4q!=='function')return 'NO-bc4q';" +
            "window.__nlprobe=window.__nlprobe||{};window.__nlprobe['$id']=null;" +
            "j.bc4q(" + Json.quote(path) + ",{method:'post',data:" + data.toString() + "," +
            "onload:function(r){var s;try{s=(typeof r==='string')?r:JSON.stringify(r);}catch(e){s=String(r);}" +
            "window.__nlprobe['$id']={ok:true,text:s};}," +
            "onerror:function(e){var s;try{s=JSON.stringify(e);}catch(x){s=String(e);}" +
            "window.__nlprobe['$id']={ok:false,text:s};}});" +
            "return 'sent';}catch(e){return 'THROW '+e.message;}})()"
        if (eval(kickoff, 12000) != "sent") return null

        val pollJs = "(function(){var v=window.__nlprobe&&window.__nlprobe['$id'];" +
            "return v?JSON.stringify(v):'';})()"
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(240)
            val raw = eval(pollJs, 8000) ?: continue
            if (raw.isBlank()) continue
            val box = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            val text = box.optString("text")
            if (text.isBlank()) continue
            return runCatching { JSONObject(text) }.getOrNull()
                ?: return JSONObject().put("code", -1).put("message", text.take(120))
        }
        return null
    }

    /**
     * 取网页登录前那个 `checkToken`（易盾 Watchman 设备令牌）。
     *
     * 网页登录弹窗点「登录」时不是直接提交手机号+验证码，中间还有一步：
     *
     *     l2G.vX0G(this.jd4s)              // nm.x.vX0G
     *       → window.WM.getToken('0b0cdd23ed1144a0b78de049edc09824', cb)
     *
     * 拿到的串塞进 `Ar6d.checkToken` 再提交；`GDegradeConfig.degradeLogin` 为真时
     * 网页才跳过它。这个令牌是**设备指纹**，只有页面里的 Watchman SDK 能算，
     * 客户端伪造不出来 —— 少了它，服务端看到的就是一次「没有设备信息」的登录。
     *
     * 失败（WM 没加载 / 超时）返回空串：和网页的降级路径一致，仍然可以提交。
     */
    suspend fun getCheckToken(timeoutMs: Long = 12000): String {
        if (!awaitReady()) return ""
        val id = "t" + System.nanoTime()
        val kickoff = "(function(){try{" +
            "var N=window.NEJ;if(!N)return 'NO-NEJ';" +
            "var x=N.P('nm.x');window.__nltok=window.__nltok||{};window.__nltok['$id']=null;" +
            // WM 不在就先加载起来（网页也是按需 kb4u）
            "if(!window.WM&&x&&typeof x.kb4u==='function')x.kb4u();" +
            "if(!window.WM||typeof window.WM.getToken!=='function')return 'NO-WM';" +
            "window.WM.getToken('0b0cdd23ed1144a0b78de049edc09824',function(t){" +
            "window.__nltok['$id']=String(t||'');});" +
            "return 'sent';}catch(e){return 'THROW '+e.message;}})()"

        // WM 的 SDK 可能要现拉，给一次重试。
        var kicked = eval(kickoff, 12000)
        if (kicked != "sent") {
            delay(2500)
            kicked = eval(kickoff, 12000)
            if (kicked != "sent") return ""
        }

        val pollJs = "(function(){var v=window.__nltok&&window.__nltok['$id'];" +
            "return v==null?'':String(v);})()"
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(350)
            val tok = eval(pollJs, 8000)
            if (!tok.isNullOrBlank() && tok.length > 20) return tok
        }
        return ""
    }

    /**
     * 在页面上下文里 POST 一个表单，返回解析后的 JSON。
     *
     * 只在 [callApi] 不可用时兜底（页面改版 / NEJ 请求层被换掉）。
     *
     * @param path 以 `/` 开头的完整路径（含 query），例如
     *   `/weapi/sms/captcha/sent?csrf_token=xxx`
     * @param form 表单字段（weapi 的 `params` / `encSecKey`）
     * @return 服务端 JSON；网页会话不可用、网络失败或响应不是 JSON 时返回 null，
     *   交给调用方回落到原生请求。
     */
    suspend fun postForm(path: String, form: Map<String, String>, timeoutMs: Long = 25000): JSONObject? {
        if (!awaitReady()) return null
        val id = "r" + System.nanoTime()
        val url = Json.quote(Http.BASE + path)
        val body = Json.quote(
            form.entries.joinToString("&") { "${urlEncode(it.key)}=${urlEncode(it.value)}" },
        )
        // 注入式发起：结果写进 window.__nl[id]，下面轮询。evaluateJavascript 不会等 Promise。
        val kickoff = "(function(){try{" +
            "window.__nl=window.__nl||{};window.__nl['$id']=null;" +
            "fetch($url,{method:'POST',credentials:'include'," +
            "headers:{'Content-Type':'application/x-www-form-urlencoded'},body:$body})" +
            ".then(function(r){return r.text().then(function(t){window.__nl['$id']={status:r.status,text:t};});})" +
            ".catch(function(e){window.__nl['$id']={status:-1,text:String((e&&e.message)||e)};});" +
            "return 'ok';}catch(e){return 'err:'+e.message;}})()"
        val kicked = eval(kickoff, 12000)
        if (kicked != "ok") return null

        val pollJs = "(function(){var v=window.__nl&&window.__nl['$id'];" +
            "return v?JSON.stringify(v):'';})()"
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(220)
            val raw = eval(pollJs, 8000) ?: continue
            if (raw.isBlank()) continue
            val o = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            val status = o.optInt("status", 0)
            val text = o.optString("text")
            if (status == -1) return null
            return runCatching { JSONObject(text) }.getOrNull()
        }
        return null
    }

    private fun urlEncode(s: String): String =
        java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}

/** 极小的 JSON 字符串引号包装（避免手写转义漏字符）。 */
private object Json {
    fun quote(s: String): String = JSONObject.quote(s)
}
