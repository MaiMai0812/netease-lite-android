package com.netease.lite.api

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 官方登录页驱动器（安卓端）—— 把「网页登录」搬进我们自己的界面。
 *
 * ## 为什么要驱动官方页面
 *
 * 实测（`netease-lite/_probe/probe-net.cjs` 抓包）：网页登录页点「获取验证码」走的是
 * **网易 URS 组件**那一套 ——
 *
 *     POST https://dl.reg.163.com/dl/dlzc/yd/powGetP
 *     GET  https://webzjcaptcha.reg.163.com/api/v3/check
 *     POST https://dl.reg.163.com/dl/dlzc/yd/vfscp
 *     POST https://dl.reg.163.com/dl/dlzc/yd/sms/sm      ← 真正发短信
 *
 * 和客户端那条 `/weapi/sms/captcha/sent` **完全不是一条通道**：前者发 6 位、几乎不撞
 * `406`；后者发 4 位、额度极小。参数全装在 `encParams` 里（RSA 加密，公钥在 bundle
 * 里），并且发码前会跑一遍易盾人机验证 —— 那一步的凭据拼参数复刻不出来。
 *
 * 所以这里不拼了：**在后台跑真的官方登录页**，用元素定位去填号、点按钮，
 * 滑块留给用户自己拖。
 *
 * ## 安卓端怎么够到那个跨域 iframe
 *
 * 登录弹窗是两层 iframe：
 *   - 外壳 `https://music.163.com/login`：选登录模式、勾条款、进手机号表单
 *   - 表单 `https://dl.reg.163.com/webzj/v1.0.1/pub/index_dl2_new.html?...`：
 *     手机号框、验证码框、「获取验证码」「登录」都在这里
 *
 * 外壳和顶层同域（顶层设 `document.domain='music.163.com'` 后可直接读它的
 * `contentDocument`）；表单是**跨域**的，读不到 DOM，但顶层能拿到它的
 * `contentWindow` 并 `postMessage`。于是：
 *
 *   1. [BRIDGE_JS] 通过 `WebViewCompat.addDocumentStartJavaScript` 注入到
 *      `https://dl.reg.163.com` 的**主世界**，在表单里装一个 postMessage 桥；
 *   2. 顶层（我们 `evaluateJavascript` 能直接跑的地方）负责把调用转发给表单，
 *      再把回执收回来。
 *
 * 桌面端实测过（`_probe/probe-main3.cjs`）：主世界对真按钮 `el.click()` **能发码**
 * —— 之前「点了没反应」是因为点到了 `DIV.pcbtn` 装饰层。所以安卓这边不需要注入
 * 触摸坐标，纯 JS 就能把流程走完。
 *
 * ## 滑块
 *
 * 不截屏、不转发坐标：真要求人机验证时，把 [view] 从「透明」切成「可见」，
 * 让用户在**真页面**上拖。拖完自动收回。这样既不伪造验证，也不用处理 DPR / 缩放。
 */
object WebDrive {

    /** 官方登录页（hash 路由，登录弹窗由页面 JS 自己开）。 */
    const val LOGIN_URL = "https://music.163.com/#/login"

    /** 表单 frame 的域名，用来匹配 `addDocumentStartJavaScript` 的作用域。 */
    private const val FORM_ORIGIN = "https://dl.reg.163.com"

    /**
     * 排障开关：打开后会把每一拍的外壳状态、回执挑选明细、以及页面自己的 console
     * 全打进 logcat（`adb logcat -s WebDrive`）。发版必须留 false ——
     * 网易云页面里的易盾滑块库会刷大量 `LOG %c true` / `WebGL: INVALID_OPERATION`，
     * 开着等于把 logcat 泡在噪音里，真出错反而看不见。
     */
    private const val DEBUG_LOG = false

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var view: WebView? = null

    @Volatile
    private var pageReady = false

    /**
     * 顶层收件箱（`__nlTopInstalled`）这一版页面里装过了没有。
     *
     * 每次 `call()` 都无条件重装一遍是纯浪费：`evalTop` 是一整趟主线程往返，
     * 而「获取验证码 / 登录」一条链上要跑三四次 `call()`。导航或重载时置回 false。
     */
    private var topInstalled = false

    /** 文档起始脚本能不能用（WebView 版本太老就没有这个能力）。 */
    @Volatile
    var bridgeSupported: Boolean = false
        private set

    val attached: Boolean get() = view != null

    // ---------------------------------------------------------------- 表单里的桥

    /**
     * 注入到 `dl.reg.163.com` 表单 frame 的脚本。
     *
     * 只做两件事：按文本/属性找到元素，执行动作；把结果 `postMessage` 回父窗口。
     * 所有选择器都用「可见 + 文本匹配」，因为官方 class 名是 CSS Modules 混淆过的
     * （`_3xIXD0Q6` 这种），改版就废，文本反而稳。
     */
    private val BRIDGE_JS = """
(function () {
  if (window.__nlBridgeInstalled) return;
  window.__nlBridgeInstalled = true;

  function vis(el) {
    if (!el) return false;
    var r = el.getBoundingClientRect();
    if (r.width <= 2 || r.height <= 2) return false;
    if (el.offsetParent === null && getComputedStyle(el).position !== 'fixed') return false;
    var st = getComputedStyle(el);
    return st.display !== 'none' && st.visibility !== 'hidden' && Number(st.opacity) !== 0;
  }
  function norm(s) { return String(s || '').replace(/\s+/g, ''); }

  function phoneInput() {
    var list = document.querySelectorAll('input');
    for (var i = 0; i < list.length; i++) {
      var el = list[i];
      var t = (el.getAttribute('type') || 'text').toLowerCase();
      if (t !== 'tel' && t !== 'text' && t !== 'number') continue;
      if (!vis(el)) continue;
      // `input#phonecode`（验证码框）的 id 里也含 `phone`，必须先排除，
      // 否则「手机号」会被填进验证码框。
      if (/phonecode|smscode/i.test(norm(el.id) + norm(el.getAttribute('name')))) continue;
      var hint = norm(el.getAttribute('placeholder')) + norm(el.getAttribute('name')) +
                 norm(el.id) + norm(el.className);
      if (/手机|phone|tel|mobile|account/i.test(hint)) return el;
    }
    // 兜底：第一个可见的、不是验证码框的输入框
    for (var k = 0; k < list.length; k++) {
      if (vis(list[k]) && list[k] !== codeInput()) return list[k];
    }
    return null;
  }
  function codeInput() {
    var list = document.querySelectorAll('input');
    // 官方 URS 表单里验证码框是 `input#phonecode`：placeholder 空、name 空，
    // 只有 id 里带 `phonecode`。手机号框是 `input#phoneipt`（name=email）。
    // 所以判据必须包含 id，且要先把 `phoneipt` 排除掉，否则会把手机号框当验证码框。
    for (var i = 0; i < list.length; i++) {
      var el = list[i];
      if (!vis(el)) continue;
      var idn = norm(el.id) + norm(el.getAttribute('name'));
      if (/phoneipt|phoneipts/i.test(idn)) continue;
      var hint = norm(el.getAttribute('placeholder')) + idn + norm(el.className);
      if (/验证码|phonecode|smscode|code|captcha|sms/i.test(hint)) return el;
    }
    return null;
  }
  function byText(re, tags) {
    var sel = tags || 'a,div,span,button,em,i';
    var list = document.querySelectorAll(sel);
    var best = null;
    for (var i = 0; i < list.length; i++) {
      var el = list[i];
      if (!vis(el)) continue;
      var t = norm(el.textContent);
      if (!re.test(t) || t.length > 24) continue;
      // 取最内层：子孙里还有同样文本的就继续往下
      var deeper = null;
      for (var k = 0; k < el.children.length; k++) {
        var c = el.children[k];
        if (vis(c) && norm(c.textContent) === t) deeper = c;
      }
      best = deeper || el;
      if (deeper) break;
    }
    return best;
  }
  function sendBtn() {
    // 真按钮是 A.j-power-btn.getsmscode；`DIV.pcbtn` 只是装饰层，点它不发请求。
    var list = document.querySelectorAll('a.j-power-btn, a[class*="getsmscode"], a, button');
    for (var i = 0; i < list.length; i++) {
      var el = list[i];
      if (!vis(el)) continue;
      var t = norm(el.textContent);
      if (t === '获取验证码' || t === '重新获取' || /^\d+秒后重发$/.test(t)) return el;
    }
    return byText(/^获取验证码$/, 'a,button,div,span');
  }
  function loginBtn() {
    return byText(/^登录$/, 'a,button,div,span');
  }
  function setValue(el, v) {
    el.focus();
    var proto = el.tagName === 'INPUT' ? window.HTMLInputElement.prototype : window.HTMLTextAreaElement.prototype;
    var desc = Object.getOwnPropertyDescriptor(proto, 'value');
    if (desc && desc.set) desc.set.call(el, v); else el.value = v;
    el.dispatchEvent(new Event('input', { bubbles: true }));
    el.dispatchEvent(new Event('change', { bubbles: true }));
    el.dispatchEvent(new Event('blur', { bubbles: true }));
    return el.value;
  }
  function captchaBox() {
    var STRONG = '#NECaptchaValidate, [id^="NECaptcha"], [id*="NECaptcha"], [class*="NECaptcha"],' +
                 ' [id*="yidun"], [class*="yidun"], [class*="jigsaw"],' +
                 ' iframe[src*="captcha"], iframe[src*="yidun"]';
    var WEAK = '[class*="captcha"]';
    var tel = phoneInput(), code = codeInput();
    function pick(sel) {
      var cands;
      try { cands = document.querySelectorAll(sel); } catch (e) { return null; }
      var best = null;
      for (var i = 0; i < cands.length; i++) {
        var n = cands[i];
        if (tel && n.contains && n.contains(tel)) continue;
        if (code && n.contains && n.contains(code)) continue;
        if (n.tagName === 'IFRAME') {
          var s = String(n.getAttribute('src') || '');
          if (s.indexOf('webzj') >= 0 || s.indexOf('index_dl2_new') >= 0) continue;
        }
        var r = n.getBoundingClientRect();
        if (r.width < 80 || r.height < 30) continue;
        var st = null;
        try { st = getComputedStyle(n); } catch (e) {}
        if (st && (st.display === 'none' || st.visibility === 'hidden' || Number(st.opacity) === 0)) continue;
        var area = r.width * r.height;
        if (!best || area > best.area) {
          best = { area: area, x: Math.round(r.left), y: Math.round(r.top),
                   w: Math.round(r.width), h: Math.round(r.height),
                   id: n.id || '', cls: String(n.className || '').slice(0, 40), el: n };
        }
      }
      return best;
    }
    var hit = pick(STRONG) || pick(WEAK);
    if (!hit) return null;
    window.__nlCapEl = hit.el;
    return { x: hit.x, y: hit.y, w: hit.w, h: hit.h, id: hit.id, cls: hit.cls };
  }

  function handle(op, a) {
    if (op === 'ping') return { ok: true, href: location.href };
    if (op === 'probe') {
      var sb = sendBtn();
      var bodyText = norm(document.body ? document.body.innerText : '');
      return { ok: true, hasPhone: !!phoneInput(), hasCode: !!codeInput(),
               hasSend: !!sb, sendText: sb ? norm(sb.textContent) : '',
               // 风控没直接发码、改成「让你自己发短信」那一屏时，页面里根本没有验证码框，
               // 界面不该说「验证码没能填进去」，而该把官方页面亮出来让用户照做。
               smsFallback: /请发送短信进行验证|我已发送/.test(bodyText),
               // **这一份是坏的**：同屏会挂着多个 URS iframe，除了正在用的那个，还有
               // 之前点「手机号登录/注册」留下的、初始化失败的空壳，正文就是
               // 「服务器内部错误，请您稍后再试」。它们照样会回执，如果被 `rankReply`
               // 选中，手机号/验证码就被填进那个坏壳里，用户看到官方弹窗里一直报错。
               broken: /服务器内部错误|系统繁忙/.test(bodyText),
               captcha: captchaBox(),
               text: bodyText.slice(0, 120) };
    }
    if (op === 'fillPhone') {
      var p = phoneInput();
      if (!p) return { ok: false, why: 'no-phone' };
      return { ok: true, value: setValue(p, String(a.phone || '')) };
    }
    if (op === 'fillCode') {
      var c = codeInput();
      if (!c) return { ok: false, why: 'no-code' };
      return { ok: true, value: setValue(c, String(a.code || '')) };
    }
    if (op === 'send') {
      var b = sendBtn();
      if (!b) return { ok: false, why: 'no-send' };
      var t = norm(b.textContent);
      if (t !== '获取验证码') return { ok: true, skipped: t };
      try { b.click(); } catch (e) { return { ok: false, why: String(e && e.message) }; }
      return { ok: true, text: t };
    }
    if (op === 'login') {
      var l = loginBtn();
      if (!l) return { ok: false, why: 'no-login' };
      try { l.click(); } catch (e) { return { ok: false, why: String(e && e.message) }; }
      return { ok: true, text: norm(l.textContent) };
    }
    if (op === 'captcha') {
      var box = captchaBox();
      if (!box) return { ok: true, captcha: null };
      return { ok: true, captcha: { x: box.x, y: box.y, w: box.w, h: box.h, id: box.id, cls: box.cls } };
    }
    if (op === 'hideBroken') {
      // **自己判断、自己退场**。同屏会挂着好几个 URS 弹窗（每点一次「手机号登录/注册」
      // 官方就新挂一个，旧的从不销毁），其中初始化失败的那些正文就是
      // 「服务器内部错误，请您稍后再试」。`broken` 打分只保证**填值**填进对的那份，
      // 挡不住坏壳继续挂在屏幕上 —— 用户会看到两个一模一样的「手机号登录」对话框。
      // 这里让每个 frame 自查：坏的那份向顶层报一声，由顶层按 `event.source`
      // 精确认出「是哪一个 iframe 在说话」，只把那个 iframe 藏掉。
      var bt2 = norm(document.body ? document.body.innerText : '');
      if (/服务器内部错误|系统繁忙/.test(bt2)) {
        try { nlTop().postMessage({ __nlHide: 1 }, '*'); } catch (e) {}
        return { ok: true, hidden: true };
      }
      return { ok: true, hidden: false };
    }
    if (op === 'scrollCaptcha') {
      var el = window.__nlCapEl;
      if (el && el.scrollIntoView) { try { el.scrollIntoView({ block: 'center' }); } catch (e) {} }
      return { ok: true };
    }
    return { ok: false, why: 'unknown-op' };
  }

  // 回执必须送到**顶层 window**：顶层脚本把 `__nlReply[id]` 挂在最外层文档上轮询。
  // 表单 frame 的上一层是 `https://music.163.com/login` 那张外壳 iframe，不是顶层，
  // 所以不能只 post 给 `window.parent`（早先这么写，用户机器上 probe 永远收不到回执，
  // ensureForm 一直失败 → 界面只会说「官方登录页还没准备好」）。
  // `w.parent` 只是取 WindowProxy，跨域也不会抛；postMessage 本身也允许跨域。
  function nlTop() {
    var w = window, guard = 0;
    while (w.parent && w.parent !== w && guard < 8) { w = w.parent; guard += 1; }
    return w;
  }
  window.addEventListener('message', function (e) {
    var d = e.data;
    if (!d || d.__nlCall !== 1) return;
    var out;
    try { out = handle(d.op, d.args || {}); }
    catch (err) { out = { ok: false, why: String((err && err.message) || err) }; }
    out.id = d.id;
    out.__nlReply = 1;
    // 回执必须自报家门：同屏常常挂着**多个** URS frame（实测 3 个 `x-URS-iframe`，
    // 一个是 `dl2.reg.163.com` 的「自己发短信验证」屏，只有 `#phoneipt` 没有验证码框；
    // 另外两个是正常表单）。顶层靠 host / hasCode / hasPhone / sendText 挑出该用的那一份，
    // 见 `WebDrive.rankReply`。没有这几个字段时，`fillCode` 会撞上「没有验证码框」的那份，
    // 报 `no-code` → 界面提示「验证码没能填进官方页面」（用户 m08938 报的就是这个）。
    try {
      out.host = String(location.host || '');
      out.hasPhone = !!phoneInput();
      out.hasCode = !!codeInput();
      var sbSelf = sendBtn();
      out.sendText = sbSelf ? norm(sbSelf.textContent) : '';
      // 每个回执都要带 `broken`：同屏还挂着之前点出来的空壳 frame，正文是
      // 「服务器内部错误，请您稍后再试」，它们照样回执。`rankReply` 靠这个字段把它们排掉。
      out.broken = /服务器内部错误|系统繁忙/.test(
        norm(document.body ? document.body.innerText : ''));
    } catch (e2) {}
    try { nlTop().postMessage(out, '*'); } catch (x) {}
  });

  // ---------------------------------------------------------------- 坏壳自查退场
  //
  // 为什么必须「自己盯着自己」：实测同屏那三个 URS 弹窗的 MGID 时间戳分别是
  // 1793509743390 / 1793509747135 / 1793509751139 —— **相隔 3.7 秒和 4 秒陆续创建**。
  // 而 `ensureForm` 成功那一刻（14.4 秒）只有第一个（好表单）存在，那时跑一次
  // `hideBroken` 根本看不到后面才冒出来的两个坏壳，所以它们照样留在屏幕上，
  // 用户看到两个一模一样的「手机号登录」对话框，上面那个红字写着
  // 「服务器内部错误，请您稍后再试」（用户 m10748 截图）。
  //
  // 这里改成常驻：本 frame 每 900ms 自查一次正文，发现自己就是坏壳就向顶层报一声，
  // 顶层按 `event.source` 认出是哪个 iframe 再藏掉它。查 30 秒足够覆盖整个发码/登录过程，
  // 之后自动停表，不留后台定时器。
  function selfBroken() {
    try {
      // 用 textContent 而不是 innerText：innerText 会强制同步布局，900ms 一次太贵。
      // 判据只认「初始化失败」那两句，**不要带 `请稍后再试`**：限流时的
      // 「操作频繁，请您稍后再试」里也有这四个字，误判会把**好的**那张表单藏掉，
      // 用户就彻底没法登录了（藏掉是不可逆的，这一屏只能 reload）。
      return /服务器内部错误|系统繁忙/.test(
        norm(document.body ? document.body.textContent : ''));
    } catch (e) { return false; }
  }
  function reportBroken() {
    if (window.__nlHid) return true;
    if (!selfBroken()) return false;
    window.__nlHid = true;
    try { nlTop().postMessage({ __nlHide: 1 }, '*'); } catch (e) {}
    return true;
  }
  // **定时器不能设「跑 N 轮就停」**：早先写成 34 轮（≈30 秒）自动 clearInterval，
  // 结果桥是 document-start 注入的，页面开着几分钟后定时器早停了 —— 之后才冒出来的
  // 坏壳就没人管了。实测就是这么翻车的：把正文改成报错文案后连等 5 秒，
  // 顶层一条 `__nlHide` 都没收到。现在改成一直跑到「自己认出自己是坏壳」为止，
  // 报完就停（`window.__nlHid` 保证只报一次），藏掉之后不留后台定时器。
  if (document.readyState === 'complete') {
    setTimeout(reportBroken, 250);
  } else {
    window.addEventListener('load', function () { setTimeout(reportBroken, 250); });
  }
  var nlBrokenTimer = setInterval(function () {
    if (reportBroken()) clearInterval(nlBrokenTimer);
  }, 900);

  try { nlTop().postMessage({ __nlReady: 1, href: location.href }, '*'); } catch (e) {}
})();
    """.trimIndent()

    // ---------------------------------------------------------------- 顶层脚本

    /** 顶层：收表单回执 + 把调用转发给表单 frame。 */
    // 注意：`trimIndent()` 不是常量表达式，所以这里只能用 `val`，不能 `const val`。
    //
    // **不要在这里设 `document.domain`。** 顶层与 `/login` 外壳本来就同源，
    // 直接读 `contentDocument` 就行；一旦顶层设了 `document.domain`，同源但没设过的
    // 子 frame 反而变成不可访问 —— 控制台报
    //   SecurityError: Blocked a frame with origin "https://music.163.com" from
    //   accessing a frame ... The frame requesting access set "document.domain" to
    //   "music.163.com", but the frame being accessed did not.
    // 早先这里就设了，于是外壳永远读不到、`SHELL_STEP_JS` 永远返回 `no-shell`，
    // 表单永远出不来（用户 m03089 报的「官方登录页还没准备好」）。
    private val TOP_INIT_JS = """
(function () {
  if (window.__nlTopInstalled) return 'ok';
  window.__nlTopInstalled = true;
  // **收件箱按 id 存数组，不能直接覆盖**：同屏会同时挂着多个 URS frame，
  // 一次广播会收到多份同 id 回执，后到的会把先到的覆盖掉 —— 实测 `probe` 拿到
  // 「正常表单」那份、`fillCode` 拿到「自己发短信验证」那份（没有验证码框），
  // 于是报 `no-code`。这里全存下来，由 `call()` 按 op 挑最合适的那份。
  window.__nlReplies = window.__nlReplies || {};
  // **预热 URS 那几个域名**：用户点「手机号登录/注册」之后，URS 弹窗自己还要
  // 现去拉一堆东西 —— 实测（`_probe/wv-ursnet.mjs` 网络时间线）：
  //   +   0ms webzjconf.js                956ms
  //   +  37ms fingerprint2.min-1.6.1.js   930ms
  //   +2091ms pp_index_dl_*.js
  //   +2572ms cstaticdun/load.min.js
  //   +4006ms webzjcaptcha.reg.163.com/api/v2/getconf   691ms
  //   +4744ms cstaticdun/wm.3.0.0_*.min.js
  //   +4753ms cstaticdun/2.21.5/core.v2.21.5.min.js
  //   +5118ms webzjac.reg.163.com/v3/b                1002ms
  // 这一串从头到尾 6 秒，全卡在「第一次跟这些域名握手 + 下载」上。
  // 这里在顶层文档里提前把 DNS/TLS 建好（`preconnect`），并把那几支脚本
  // 用 `prefetch` 拉进 HTTP 缓存 —— WebView 的缓存在同一个 WebView 里是共享的，
  // URS iframe 之后自己再取就能直接命中（`cacheMode` 已经是
  // `LOAD_CACHE_ELSE_NETWORK`）。取不到也无害，只是白跑一趟。
  try {
    if (!window.__nlWarm) {
      window.__nlWarm = true;
      var hosts = [
        'https://dl.reg.163.com',
        'https://urswebzj.nosdn.127.net',
        'https://cstaticdun.126.net',
        'https://webzjcaptcha.reg.163.com',
        'https://webzjac.reg.163.com',
        'https://da.dun.163.com'
      ];
      var head = document.head || document.getElementsByTagName('head')[0] || document.documentElement;
      for (var hi = 0; hi < hosts.length; hi++) {
        var pc = document.createElement('link');
        pc.rel = 'preconnect';
        pc.href = hosts[hi];
        pc.crossOrigin = 'anonymous';
        head.appendChild(pc);
      }
      // 只做 `preconnect`（DNS/TLS，不占带宽）。
      // 试过 `<link rel=prefetch>` 与 `fetch(url,{mode:'no-cors'})` 预取脚本本体：
      // 前者在 WebView 里根本没被调度（冷启动 10.8s 跟不加一样），后者反而更慢
      // （16.1s）—— 模拟器带宽就那么点，几百 KB 的易盾脚本跟登录页自己的
      // `pt_login_*.js` 抢通道，把关键路径拖后了。
      // 另外 `_probe/wv-perf.mjs` 实测这些资源 `transferSize` 全是 0（已经在
      // HTTP 缓存里），耗时是 WebView 解析执行的 CPU 时间，不是网络 —— 所以
      // 预取本来也省不了什么。
    }
  } catch (e) {}
  // 藏掉「服务器内部错误」那个空壳弹窗。消息来自 URS frame 自己，`e.source`
  // 就是它的 WindowProxy —— 逐层（顶层 + 同源子文档）比对 `iframe.contentWindow`，
  // 认准了再把那一个 iframe 隐藏。只动 iframe 本身：标题栏和关闭按钮都画在
  // iframe 里面，藏掉 iframe 就等于整只对话框消失，也不会误伤刚点出来、
  // 还处在 0x0 加载态的新弹窗（之前 removeChild 就干过这事）。
  function hideBySource(src) {
    var docs = [document];
    var frames = document.querySelectorAll('iframe');
    for (var i = 0; i < frames.length; i++) {
      try { if (frames[i].contentDocument) docs.push(frames[i].contentDocument); } catch (e) {}
    }
    for (var j = 0; j < docs.length; j++) {
      var list = [];
      try { list = docs[j].querySelectorAll('iframe'); } catch (e) { continue; }
      for (var k = 0; k < list.length; k++) {
        var w = null;
        try { w = list[k].contentWindow; } catch (e) { w = null; }
        if (!w || w !== src) continue;
        list[k].style.display = 'none';
        return true;
      }
    }
    return false;
  }
  window.addEventListener('message', function (e) {
    var d = e.data;
    if (!d || !d.__nlHide) return;
    hideBySource(e.source);
  });
  window.addEventListener('message', function (e) {
    var d = e.data;
    if (!d || !d.__nlReply) return;
    var box = window.__nlReplies[d.id];
    if (!box) { box = []; window.__nlReplies[d.id] = box; }
    box.push(d);
  });
  return 'ok';
})()
    """.trimIndent()

    /**
     * 顶层：向所有 frame 广播一次调用，由装着桥的那个 frame 回应。
     *
     * **为什么不能按 `iframe.src` 找**：网易这次的登录页把 iframe 的地址是用
     * `contentWindow.location.replace(...)` 赋的，`iframe.src` 属性永远是 `about:blank`，
     * 而 `contentDocument.URL` 才是真的 `https://dl.reg.163.com/webzj/...`。
     * 早先按 `src.indexOf('dl.reg.163.com')` 匹配，于是永远 `no-frame` ——
     * 安卓端「点获取验证码/点登录都提示官方登录页还没准备好」的真正原因（用户 m06576④）。
     * 广播很安全：桥只注入到 `dl.reg.163.com` 的文档里，别的 frame 收到消息也不会回。
     */
    private fun topCallJs(id: String, op: String, argsJson: String): String = """
(function () {
  var sent = 0;
  var payload = { __nlCall: 1, id: ${JSONObject.quote(id)}, op: ${JSONObject.quote(op)}, args: $argsJson };
  // **不能用 `document.querySelectorAll('iframe')` 遍历**：官方的 URS 弹窗是挂在
  // Shadow DOM 里的，`querySelectorAll` 穿不进影子根，于是永远找不到那个 frame
  // （日志里 frame dump 只有 contentFrame / 几个 about:blank，一个跨域 frame 都没有，
  // 于是 `kicked=no-frame`、`probe=null` —— 这就是「官方登录页还没准备好」的最后一块）。
  // `window.frames` 拿的是子窗口列表，跟 DOM 结构、影子根都没关系，一定能遍历到。
  // 广播是安全的：桥只注入进 `dl.reg.163.com` 的文档，别的 frame 收到也不回。
  function visit(win, depth) {
    if (!win || depth > 4) return;
    var n = 0;
    try { n = win.frames.length; } catch (e) { return; }
    for (var i = 0; i < n; i++) {
      var t = null;
      try { t = win.frames[i]; } catch (e) { continue; }
      if (!t) continue;
      try { t.postMessage(payload, '*'); sent += 1; } catch (e) {}
      visit(t, depth + 1);
    }
  }
  visit(window, 0);
  return sent > 0 ? 'sent' : 'no-frame';
})()
    """.trimIndent()

    /** 顶层：外壳 frame 里那三步（选登录模式 → 勾条款 → 进手机号表单）。 */
    //
    // 关于 `document.domain`：这里**先不设**，直接按普通同源读 `contentDocument`
    // （顶层是 `https://music.163.com/`，外壳是 `https://music.163.com/login`，同源）。
    // 万一外壳自己设了 `document.domain`（那样两边 origin 就不再相等），再退一步：
    // 顶层也设同一个值后重试。早先无条件先设，反而把同源读搞坏 —— 见 TOP_INIT_JS 注释。
    private val SHELL_STEP_JS = """
(function () {
  // 0) 只要 URS 表单 frame 已经在了就别再点「手机号登录/注册」了 ——
  //    反复点会把弹窗关掉。判据用 `name`（`x-URS-iframe...`）+ URL，
  //    因为地址是 location.replace 赋的，`iframe.src` 永远是 about:blank。
  function ursThere(win, depth) {
    if (!win || depth > 3) return false;
    // 用 `window.frames` 而不是 `querySelectorAll('iframe')`：URS 弹窗挂在 Shadow DOM 里，
    // `querySelectorAll` 穿不进去（早期 frame dump 里一个跨域 frame 都看不到就是这么来的）。
    var n = 0;
    try { n = win.frames.length; } catch (e) { return false; }
    for (var i = 0; i < n; i++) {
      var t = null;
      try { t = win.frames[i]; } catch (e) { continue; }
      if (!t) continue;
      // 「跨域」本身**不够**当判据：页面上还挂着广告/统计/`about:blank` 之类的 frame，
      // 加载中的 frame `t.document` 也可能是 null（读得到但值是 null，不算跨域）。
      // 早期写法把这两种都当成「URS 已挂上」，于是每轮都直接返回 'already'、
      // 再也不点「手机号登录/注册」，18 秒预算全耗在空 probe 上 ——
      // 用户看到的就是「发送中很久 / 官方登录页还没准备好」。
      // URS 那个 frame 的 `name` 是 `x-URS-iframe<时间戳>`，跨域也能读，这是最准的判据。
      var nm = '';
      try { nm = String(t.name || ''); } catch (e) { nm = ''; }
      var href = '';
      var cross = false;
      var blank = false;
      try {
        var d = t.document;
        if (d) { href = String(d.URL); } else { blank = true; }
      } catch (e) { cross = true; }
      if (href.indexOf('dl.reg.163.com') >= 0 || href.indexOf('dl2.reg.163.com') >= 0) return true;
      if (cross && /URS/i.test(nm)) return true;
      if (blank) continue;
      if (ursThere(t, depth + 1)) return true;
    }
    return false;
  }
  // 注意：URS 已经挂上时要直接返回 `already`，但那个判断挪到了下面
  // （要先挑出外壳文档、补好布局高度再判）。

  function shellDocs() {
    var out = [];
    var frames = document.querySelectorAll('iframe');
    for (var i = 0; i < frames.length; i++) {
      try {
        var d = frames[i].contentDocument;
        if (!d) continue;
        var href = '';
        try { href = String(d.location.href); } catch (e) { href = ''; }
        out.push({ d: d, href: href, el: frames[i] });
      } catch (e) { /* 跨域就跳过 */ }
    }
    return out;
  }
  function pickShell(list) {
    for (var i = 0; i < list.length; i++) {
      if (list[i].href.indexOf('/login') >= 0) return list[i];
    }
    // 没有 href 带 /login 的：退而求其次，取第一个「有输入框或登录文案」的
    for (var j = 0; j < list.length; j++) {
      var d = list[j].d;
      try {
        if (d.querySelector && (d.querySelector('input') ||
            /手机号登录|选择其他登录模式|其他登录方式/.test(d.body ? d.body.innerText : ''))) return list[j];
      } catch (e) {}
    }
    return null;
  }

  // 注意：**不要**在这里 `document.domain = 'music.163.com'`。顶层设过之后，
  // 同源但没设过的 `/login` 子 frame 反而变跨域（SecurityError: Blocked a frame
  // with origin "https://music.163.com" …），外壳永远找不到 —— 桌面端踩过同一个坑。
  var shell = pickShell(shellDocs());
  var doc = shell && shell.d;
  var shellEl = shell && shell.el;
  if (!doc) return 'no-shell';

  // 0.4) 同屏会挂着多个 `x-URS-iframe`（每点一次「手机号登录/注册」就多挂一个，
  //      旧的不会被销毁），实测同屏 3 个、各自正文不同：
  //        ① `+86 16秒后重发 登录`（真正在用的那个，手机号已填、码已发）
  //        ② ③ `+86 获取验证码 服务器内部错误，请您稍后再试 登录`（重复初始化失败的）
  //      三个 frame 都注入了桥、都会回执。
  //
  //      **不要试图在这里删 iframe**：试过「摘掉隐藏的 / 只留最后一个」，结果都会把
  //      刚点出来、还处在 `0x0` 加载态的 URS 弹窗一起摘掉 —— 界面只剩一个转圈的
  //      空弹窗，`probe` 永远 `null`，`step` 卡在 `phone` 反复点。
  //      正确的收口在 `BRIDGE_JS` 回执的 `broken` 标记 + `rankReply` 的扣分：
  //      报错的那几个空壳直接排在后面，值永远填进真正能用的那一份。

  // `__nlForceClick` 是 Kotlin 侧的逃生门：URS frame 挂着但里面一直是空的
  // （实测出现过 `host=dl.reg.163.com` 但 `hasPhone/hasCode` 全 false、正文也空），
  // 这时候得允许再点一次「手机号登录/注册」把它重建出来。
  if (!window.__nlForceClick && ursThere(window, 0)) return 'already';

  // 0.5) **这一步是必须的**：这套页面在 WebView 里布局经常是塌的 —— 顶层文档的
  //      `html` / `body` / `#g_iframe` 高度全算成 0px（实测 android-34 / WebView 113：
  //      `html 980x0`、`body 982x0`、`#g_iframe 980x0`，可 `#g_topbar` 却是 `980x105`）。
  //      高度是 0 的话，顶层文档的命中测试（`document.elementFromPoint` 拿到的永远是
  //      `<html>`，数字上明明压在卡片上）就落不到外壳 iframe 身上，于是：
  //        · 原生 `dispatchTouchEvent` 发的真触摸被顶层 `<html>` 吃掉，进不了外壳；
  //        · 连 iframe 内部的 `el.click()` 也因为元素不在渲染盒里而不触发页面的处理逻辑。
  //      现象就是「点『手机号登录/注册』毫无反应」，用户看到「官方登录页还没准备好」。
  //      实测：把 `#g_iframe` 的高度补上之后，`elementFromPoint(491,533)` 立刻变成
  //      `IFRAME.g-iframe`，原本点不动的「手机号登录/注册」一点就出了 URS 表单。
  //      只在「本该有高度却算成 0」时才补，别动正常布局。
  (function fixLayout() {
    try {
      var de = document.documentElement;
      var vh = de.clientHeight || window.innerHeight || 0;
      if (vh < 200) return;
      if (de.getBoundingClientRect().height < 100) de.style.minHeight = vh + 'px';
      if (document.body && document.body.getBoundingClientRect().height < 100) {
        document.body.style.minHeight = vh + 'px';
      }
      if (!shellEl || typeof shellEl.style === 'undefined') return;
      if (shellEl.getBoundingClientRect().height < 100) {
        // 让外壳至少占到视口的大半，卡片本来就在它内部绝对定位，视觉上不受影响。
        shellEl.style.height = Math.max(vh - 180, 400) + 'px';
        shellEl.style.minHeight = Math.max(vh - 180, 400) + 'px';
      }
    } catch (e) {}
  })();

  function vis(el) {
    var r = el.getBoundingClientRect();
    if (r.width <= 2 || r.height <= 2) return false;
    if (el.offsetParent === null) {
      try { if (getComputedStyle(el).position !== 'fixed') return false; } catch (e) { return false; }
    }
    return true;
  }
  function norm(s) { return String(s || '').replace(/\s+/g, ''); }
  function findText(re, tags) {
    var list = doc.querySelectorAll(tags || 'a,div,span,button,em,i');
    var best = null;
    for (var i = 0; i < list.length; i++) {
      var el = list[i];
      if (!vis(el)) continue;
      var t = norm(el.textContent);
      if (!re.test(t) || t.length > 24) continue;
      // 取最内层，避免点到包住整块的大容器
      if (best && best.contains(el)) best = el;
      else if (!best) best = el;
    }
    return best;
  }
  /** 回一个 JSON：这一步走到哪了（`s`）+ 点到的文案（`t`），只用来打日志。 */
  function out(s, el) {
    var o = { s: s };
    if (el) o.t = norm(el.textContent).slice(0, 20);
    return JSON.stringify(o);
  }

  // 1) 已经在手机号表单里就直说
  if (doc.querySelector('input[type="tel"], input[placeholder*="手机号"]')) return out('already');

  // 2) 先进手机号表单
  //
  // **在页面里直接 `.click()`，不走原生触摸**。这是实测出来的唯一可行路径：
  //   · 原生 `WebView.dispatchTouchEvent` 和 CDP `Input.dispatchTouchEvent` 打到 (397,478)
  //     都毫无反应 —— 即使 `fixLayout` 已经把 `#g_iframe` 撑到 980x2009、
  //     `elementFromPoint` 也已经命中 `IFRAME.g-iframe`（模拟器 WebView 113 实测）。
  //   · 而在外壳文档里对那个 `<a>`（`A._3fo6oHZe`，`href="javascript:;"`）调 `.click()`，
  //     **1 秒内 URS 表单 frame 就挂上了**（frame 树里出现
  //     `x-URS-iframe…:https://dl.reg.163.com/webzj/v1.0.1/pub/index_dl2_new.html`）。
  //   顺带说明：这个 `<a>` 不校验 `isTrusted`，跟桌面端「发码按钮必须真鼠标」不是一回事。
  //
  // 点一次要等：点完 URS 要 1~6 秒才把表单 frame 挂上，这期间再点等于把弹窗推倒重来
  // （用户 m06576④ 的「一直提示官方登录页还没准备好」就是这么来的）。给 6 秒宽限，
  // 过了还没出 frame 才允许再点一次。
  var now = 0;
  try { now = Date.now(); } catch (e) {}

  /**
   * 找到的可能是内层文字 div，往上爬到真正可点的那一层再点。
   *
   * 早先写死「最多爬 4 层、只认 `<a>`」：`findText` 在不同屏态下给出的起点不一样，
   * 有时起点是 `DIV._3Cb44UQT`（300x192 的大容器），4 层内根本没有 `<a>`，
   * 于是 `a` 停在 DIV 上、`.click()` 打在装饰层 —— 页面毫无反应，
   * 网络里连一条 `dl.reg.163.com` 请求都没有（`_probe/wv-cold5.mjs` 实测）。
   * 用户看到的就是「点了没反应，要等十几秒甚至一直等」。
   *
   * 现在按「A 标签 → 带 onclick 的祖先 → role=button → cursor:pointer」的顺序
   * 往上找最多 8 层；实在找不到就把整条祖先链都点一遍（点击是幂等的，
   * 多点一层不会把弹窗点坏，最坏也只是白点）。
   */
  function tap(el) {
    var chain = [], a = el, d0 = 0;
    while (a && d0 < 8) { chain.push(a); a = a.parentElement; d0 += 1; }
    var best = null, i;
    for (i = 0; i < chain.length; i += 1) {
      if (chain[i].tagName === 'A') { best = chain[i]; break; }
    }
    if (!best) {
      for (i = 0; i < chain.length; i += 1) {
        if (typeof chain[i].onclick === 'function') { best = chain[i]; break; }
      }
    }
    if (!best) {
      for (i = 0; i < chain.length; i += 1) {
        var role = chain[i].getAttribute ? chain[i].getAttribute('role') : null;
        if (role === 'button') { best = chain[i]; break; }
      }
    }
    if (!best) {
      for (i = 0; i < chain.length; i += 1) {
        var cur = '';
        try { cur = getComputedStyle(chain[i]).cursor || ''; } catch (e) {}
        if (cur === 'pointer') { best = chain[i]; break; }
      }
    }
    if (best) {
      try { best.click(); } catch (e) {}
      return best.tagName;
    }
    // 兜底：整条链从内到外都点一次，总有某层挂着事件。
    for (i = 0; i < chain.length; i += 1) {
      try { chain[i].click(); } catch (e) {}
    }
    return chain.length ? chain[0].tagName : '';
  }

  // 3) **先勾《服务条款》，再点「手机号登录/注册」** —— 顺序不能反。
  //
  // 实测（android-34 / WebView 113，A/B 对照）：条款没勾时点「手机号登录/注册」
  // 页面**什么都不做**，URS 弹窗根本不出现（frame 树里始终只有
  // `/login` + 两个 about:blank）；勾上之后同一位置再点，1 秒内就多出一个
  // 跨域 frame（`x-URS-iframe…` → `dl.reg.163.com/.../index_dl2_new.html`）。
  //
  // 原来这段排在最后，于是形成死锁：手机号文案一直找得到 → 每轮都点它 →
  // 守卫判定「6 秒内点过了」→ 直接返回 `already`，**永远走不到勾条款那一步**。
  // 用户看到的就是「点获取验证码一直卡着 / 提示官方登录页还没准备好」。
  // 所以把勾条款提到最前面：勾完这一轮返回 `agree`，下一轮才点手机号。
  var cbs = doc.querySelectorAll('input[type="checkbox"]');
  for (var k = 0; k < cbs.length; k++) {
    var cb = cbs[k];
    if (cb.checked) continue;
    var cr = cb.getBoundingClientRect();
    // 只认真正渲染出来的条款框（隐藏的协议框不勾）
    if (cr.width <= 2 || cr.height <= 2) continue;
    try { cb.click(); } catch (e) {}
    return out('agree');
  }

  var hit = findText(/^手机号登录\/注册$/) || findText(/^手机号登录$/);
  if (hit) {
    // 点了之后 URS 要 1~6 秒才把表单 frame 挂上，这期间反复点等于把弹窗推倒重来。
    // 只给「点手机号」这一步加宽限；勾条款那一步不受它影响（否则又回到死锁）。
    var lastClick = 0;
    try { lastClick = window.__nlPhoneClickedAt || 0; } catch (e) {}
    var force = false;
    try { force = !!window.__nlForceClick; } catch (e) {}
    if (!force && now - lastClick < 6000) return out('already');
    try { window.__nlPhoneClickedAt = now; window.__nlForceClick = false; } catch (e) {}
    tap(hit);
    return out('phone', hit);
  }
  // 4) 没有就切「选择其他登录模式」
  hit = findText(/^选择其他登录模式$/) || findText(/^其他登录方式$/);
  if (hit) {
    var lastMode = 0;
    try { lastMode = window.__nlModeClickedAt || 0; } catch (e) {}
    if (now - lastMode < 6000) return out('already');
    try { window.__nlModeClickedAt = now; } catch (e) {}
    tap(hit);
    return out('mode', hit);
  }
  return out('none');
})()
    """.trimIndent()

    // ---------------------------------------------------------------- 生命周期

    /**
     * 建驱动窗口。
     *
     * 尺寸给满屏、透明度交给 UI 控制（透明时用户看不见，但排版/JS 一切正常 ——
     * 这正是「后台跑真页面」需要的）。
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun create(context: Context): WebView {
        detach()
        pageReady = false
        topInstalled = false

        val wv = WebView(context.applicationContext).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            // 排版：整页按 980 CSS px 的桌面版布局「等比缩到屏宽」。
            //
            // 这是 WebView 自己算的缩放，命中测试天然正确 —— 用户点哪就是哪。
            // 之前试过的 `setInitialScale(130/350)`、`body.style.zoom`、给卡片
            // 单独 `zoom`、把 iframe 拉成 fixed 全屏，全部实测失败：要么排版崩成
            // 空白，要么视觉放大了但点按钮纹丝不动（缩放后命中测试对不上），
            // 要么跨域 iframe 只渲染出左上角一块。
            //
            // 字确实偏小，所以配了 `setSupportZoom(true)` + `builtInZoomControls`
            // —— 用户双指就能放大，放大后依然是 WebView 自己算的缩放，点得准。
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.setSupportZoom(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            // 桌面 UA：移动 UA 会被导去 m 站，那个页面没有这套登录弹窗。
            settings.userAgentString = Http.UA
            // 冷启动最大的时间开销是下载登录页那几支脚本（实测模拟器上
            // `pt_login_*.js` 8.3 秒、`core_*.js` 9.9 秒，整页 `load` 15.9 秒）。
            // 这些文件带 `no-cache` 响应头，默认策略下每次冷启动都要重新下载，
            // 于是「第一次点获取验证码」要等十几秒。改成优先用磁盘缓存：
            // 用户装好 App 用过一次之后，再启动时外壳 1~3 秒就能点，用户 m10336
            // 要求的「1 秒左右」在冷启动上也能接近。
            settings.cacheMode = android.webkit.WebSettings.LOAD_CACHE_ELSE_NETWORK
            settings.mediaPlaybackRequiresUserGesture = false
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(v: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(v, url, favicon)
                    // 新文档 = 顶层监听必然没了，缓存标记要放掉。
                    topInstalled = false
                }

                override fun onPageFinished(v: WebView?, url: String?) {
                    super.onPageFinished(v, url)
                    if (url?.contains("music.163.com") == true) pageReady = true
                }
            }
            // 把页面 console 转进 logcat：这个模块全靠 JS 摸页面，
            // 出问题时唯一能看到线索的地方就是它（`adb logcat -s WebDrive`）。
            webChromeClient = object : android.webkit.WebChromeClient() {
                override fun onConsoleMessage(m: android.webkit.ConsoleMessage?): Boolean {
                    if (DEBUG_LOG) {
                        android.util.Log.i(
                            "WebDrive",
                            "${m?.messageLevel()} ${m?.message()} @${m?.sourceId()}:${m?.lineNumber()}",
                        )
                    }
                    return true
                }
            }
        }

        // 不再调 `setInitialScale`：WebView 83 上它要么被忽略，要么直接把排版
        // 搞崩（350 就整页空白）。尺寸交给 `useWideViewPort` / `loadWithOverviewMode`
        // 这一对设置，再加上用户双指缩放。

        // 往跨域表单 frame 的主世界装桥。老 WebView 没有这个能力时，
        // 上层会退化成「把真页面露出来让用户自己点」。
        //
        // **不要用 `WebViewFeature.isFeatureSupported(DOCUMENT_START_SCRIPT)` 当开关。**
        // 实测（android-31 / `com.google.android.webview 91.0.4472.114`，2026-10）这个
        // 判断会返回 false —— 但同一台设备上 `addDocumentStartJavaScript()` 其实是能用的。
        // 拿它当开关，真机就会白退化成手动模式。做法改成「直接试装，装不上再退出」：
        // 不支持的老 WebView 会在这一步抛 `UnsupportedOperationException`。
        bridgeSupported = false
        runCatching {
            WebViewCompat.addDocumentStartJavaScript(wv, BRIDGE_JS, setOf(FORM_ORIGIN))
            bridgeSupported = true
        }.onFailure { if (DEBUG_LOG) android.util.Log.w("WebDrive", "addDocumentStartJavaScript 失败: $it") }
        if (DEBUG_LOG) {
            android.util.Log.i(
                "WebDrive",
                "bridgeSupported=$bridgeSupported " +
                    "feature=${WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)} " +
                    "pkg=${WebViewCompat.getCurrentWebViewPackage(context)?.packageName}" +
                    ":" + WebViewCompat.getCurrentWebViewPackage(context)?.versionName,
            )
        }

        view = wv
        clearLoginCookies()
        wv.loadUrl(LOGIN_URL)
        return wv
    }

    /**
     * 清掉这个 WebView 里的登录票据。
     *
     * 踩过的坑（用户 m06247 报「安卓端还是提示官方登录页还没准备好」）：上一次用官方
     * 页面登录成功之后 `MUSIC_U` 就一直留在 WebView 的 cookie 里。带着它去开
     * `https://music.163.com/#/login`，页面认为自己已经登录了，直接跳到 `/discover`
     * 首页 —— 登录卡片根本不出现，`ensureForm()` 把预算耗完也找不到手机号输入框，
     * 上层只能报「官方登录页还没准备好，请稍等一下再点」。登录页是拿来登录的，
     * 所以每次建页 / 重载之前先把票据清干净。
     */
    private fun clearLoginCookies() {
        runCatching {
            val cm = CookieManager.getInstance()
            // `android.webkit.CookieManager` 没有按名字删 cookie 的接口，只能在同一个
            // 域名/路径上再写一条立刻过期的同名 cookie 把它顶掉；域名的两种写法
            // （host cookie / `.music.163.com` 域 cookie）都要覆盖。
            for (name in arrayOf("MUSIC_U", "MUSIC_A")) {
                for (domain in arrayOf("", "; domain=.music.163.com", "; domain=music.163.com")) {
                    cm.setCookie(
                        "https://music.163.com",
                        "$name=deleted; path=/$domain; max-age=0; expires=Thu, 01 Jan 1970 00:00:00 GMT",
                    )
                }
            }
            cm.flush()

            // 还没顶掉就上最后一招：整个 cookie 库清空。代价是顺带丢掉 URS 的设备
            // 票据、极端情况下会多弹一次滑块，但登录卡片一定出得来 —— 比卡在
            // 「官方登录页还没准备好」强。
            val left = cm.getCookie("https://music.163.com").orEmpty()
            val stillThere = Regex("(?:^|;)\\s*(MUSIC_U|MUSIC_A)=([^;]*)")
                .findAll(left)
                .any { it.groupValues[2].isNotBlank() && it.groupValues[2] != "deleted" }
            if (stillThere) {
                cm.removeAllCookies(null)
                cm.flush()
            }
        }
    }

    /** 页面卡住时整页重来（清掉登录票据，重新走一遍登录页）。 */
    fun reload() {
        val wv = view ?: return
        pageReady = false
        topInstalled = false
        main.post {
            runCatching {
                clearLoginCookies()
                wv.loadUrl(LOGIN_URL)
            }
        }
    }

    /**
     * 把页面收拾成「手机上能用」的样子。
     *
     * 桌面版页面是 1000+ 宽的长页：顶部红导航 + 页脚 + 中间一张 538×313 的登录卡片。
     * 手机竖屏展开后卡片只占半个屏宽，字小到看不清、点不准 —— 老 WebView
     * （装不了跨域桥）只能靠用户自己在页面上操作，那就必须先把这张卡片放大。
     *
     * 做法：外壳 frame（`https://music.163.com/login`）与顶层同源，直接在它里面
     * 藏掉导航/页脚，再把卡片滚到视口左上角。跨域的 `dl.reg.163.com` 表单是
     * 外壳的后代，跟着卡片一起走。
     *
     * 不用 CSS `zoom` 缩放：桌面版是「980 宽容器 + 固定 538 宽卡片」的横向布局，
     * zoom 会把卡片右侧的二维码挤出屏幕、body 撑成两倍宽，实测反而更难用；
     * 给卡片单独 zoom 更糟 —— 视觉上放大了，但点「选择其他登录模式」纹丝不动
     * （缩放后的命中测试对不上）。尺寸交给 `create()` 里的
     * `useWideViewPort` / `loadWithOverviewMode` 加上用户自己的双指缩放。
     *
     * 用 `evaluateJavascript` 而不是 `loadUrl("javascript:...")`：后者会把
     * 页面当成一次导航，某些 WebView 上会打断正在跑的 JS。
     */
    fun focusLoginForm() {
        main.post {
            val wv = view ?: return@post
            runCatching { wv.evaluateJavascript(LOGIN_FOCUS_JS, null) }
        }
    }

    private val LOGIN_FOCUS_JS = """
(function () {
  function shellDocs() {
    var out = [];
    var frames = document.querySelectorAll('iframe');
    for (var i = 0; i < frames.length; i++) {
      try {
        var d = frames[i].contentDocument;
        if (!d) continue;
        var href = '';
        try { href = String(d.location.href); } catch (e) { href = ''; }
        out.push({ d: d, href: href });
      } catch (e) { /* 跨域跳过 */ }
    }
    return out;
  }
  var list = shellDocs();
  var doc = null;
  for (var i = 0; i < list.length; i++) {
    if (list[i].href.indexOf('/login') >= 0) { doc = list[i].d; break; }
  }
  if (!doc) {
    for (var j = 0; j < list.length; j++) {
      try {
        if (list[j].d.querySelector('input') ||
            /手机号登录|选择其他登录模式|其他登录方式/.test(list[j].d.body ? list[j].d.body.innerText : '')) {
          doc = list[j].d; break;
        }
      } catch (e) {}
    }
  }

  // 2) 找到登录卡片。
  //
  //    不做任何缩放 —— 缩放（整页 zoom / 卡片 zoom / setInitialScale）在
  //    WebView 83 上要么把布局撑爆，要么让点击命中测试对不上。尺寸交给
  //    create() 里的 `useWideViewPort` + `loadWithOverviewMode`（WebView 自己
  //    算的等比缩放，点击坐标天然正确）。
  function findCard() {
    var all = doc.querySelectorAll('div,section,form');
    var best = null, bestScore = 1e9;
    for (var i = 0; i < all.length; i++) {
      var el = all[i];
      var t = String(el.innerText || '');
      if (t.indexOf('选择其他登录模式') < 0 && t.indexOf('手机号登录') < 0) continue;
      var r = el.getBoundingClientRect();
      if (r.width < 200 || r.height < 80) continue;
      var score = Math.abs(r.width - 540);
      if (score < bestScore) { best = el; bestScore = score; }
    }
    return best;
  }
  var card = findCard();
  if (!card) return 'no-card';

  // 3) 把卡片滚到视口中间。
  //
  //    桌面版是「980 宽容器 + 居中 538 宽卡片」，overview 模式整页缩到屏宽之后
  //    纵向还有一屏多，卡片常常在首屏之外（之前只看到红导航条就是因为这个）。
  //    横向不用管：缩放到屏宽后整页宽度正好等于视口。
  function scrollTo(el) {
    try {
      var r = el.getBoundingClientRect();
      var de = doc.documentElement;
      var vh = de.clientHeight || window.innerHeight || 0;
      var top = r.top + de.scrollTop;
      // 垂直居中：目标元素在视口正中，上下留白一样多。
      // 表单弹窗只有 280 高，钉在顶部会让用户以为页面只有一半。
      de.scrollTop = Math.max(0, top - Math.max(12, (vh - r.height) / 2));
      if (doc.body) doc.body.scrollTop = de.scrollTop;
    } catch (e) {}
  }
  scrollTo(card);

  // 4) 自动走到「手机号登录」表单。
  //
  //    外壳文档（`music.163.com/login`）与顶层同源，JS 点击在真机上实测有效
  //    （桌面端 `_probe/probe-domain.cjs` 验证过）。所以这里替用户点两下：
  //    「选择其他登录模式」→「手机号登录/注册」，然后把 `dl.reg.163.com`
  //    表单滚进视野 —— 用户只需在表单里填号、点「获取验证码」。
  //
  //    表单是跨域 iframe，可能挂在顶层文档、也可能挂在外壳文档下，两处都找。
  function findForm() {
    var docs = [document];
    if (doc && doc !== document) docs.push(doc);
    for (var h = 0; h < docs.length; h++) {
      var fs;
      try { fs = docs[h].querySelectorAll('iframe'); } catch (e) { continue; }
      for (var i = 0; i < fs.length; i++) {
        var s = String(fs[i].getAttribute('src') || fs[i].src || '');
        if (s.indexOf('dl.reg.163.com') >= 0) {
          var r = fs[i].getBoundingClientRect();
          if (r.width >= 40 && r.height >= 40) return fs[i];
        }
      }
    }
    return null;
  }
  function clickText(re) {
    var all = doc.querySelectorAll('a,div,span,button,em,i');
    var best = null;
    for (var i = 0; i < all.length; i++) {
      var t = String(all[i].textContent || '').replace(/\s+/g, '');
      if (!re.test(t)) continue;
      var r = all[i].getBoundingClientRect();
      if (r.width < 2 || r.height < 2) continue;
      if (best && best.contains(all[i])) best = all[i];
      else if (!best) best = all[i];
    }
    if (!best) return false;
    var hit = (best.closest && best.closest('a')) || best;
    try { hit.click(); } catch (e) { return false; }
    return true;
  }

  var form = findForm();
  if (form) { scrollTo(form); return 'ok'; }

  // 4a) 勾条款。
  //
  //     网易云的「手机号登录/注册」在没勾条款时点了只会弹一句
  //     「请先勾选同意《服务条款》、《隐私政策》、《儿童隐私政策》」，
  //     页面不动 —— 所以必须先把 checkbox 勾上，再点按钮。
  function agree() {
    var boxes = doc.querySelectorAll('input[type="checkbox"]');
    for (var i = 0; i < boxes.length; i++) {
      if (!boxes[i].checked) {
        try { boxes[i].click(); return true; } catch (e) {}
      }
    }
    // 有些版本把 checkbox 藏起来、用同级的 span 当外观，点 span 也行。
    var spans = doc.querySelectorAll('.u-checkbox, .m-check, [class*="checkbox"], [class*="agree"]');
    for (var j = 0; j < spans.length; j++) {
      var r = spans[j].getBoundingClientRect();
      if (r.width < 8 || r.height < 8) continue;
      try { spans[j].click(); return true; } catch (e) {}
    }
    return false;
  }

  var tries = 0;
  var timer = setInterval(function () {
    tries++;
    if (tries > 40) { clearInterval(timer); return; }
    var f = null;
    try { f = findForm(); } catch (e) {}
    if (f) { clearInterval(timer); scrollTo(f); return; }
    try {
      // 三段式，每段之间留出页面重新渲染的时间：
      //   1-12   点「选择其他登录模式」，把登录方式列表展开
      //   13-20  勾条款
      //   21-40  点「手机号登录/注册」，表单 iframe 出现
      // 混在一起点会互相打断（列表还没展开就去点按钮，点的是空处）。
      if (tries <= 12) clickText(/^选择其他登录模式$/);
      else if (tries <= 20) agree();
      else clickText(/^手机号登录(\/注册)?$/);
    } catch (e) {}
  }, 400);

  return 'ok';
})()
    """.trimIndent()

    fun detach(expected: WebView? = null) {
        val wv = expected ?: view ?: return
        if (view === wv) {
            view = null
            pageReady = false
            bridgeSupported = false
            topInstalled = false
        }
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

    /** 在主 frame 里跑一段 JS（`evaluateJavascript` 只能打到主 frame）。 */
    private suspend fun evalTop(js: String, timeoutMs: Long = 8000): String? =
        withContext(Dispatchers.Main) {
            val wv = view ?: return@withContext null
            kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
                kotlinx.coroutines.suspendCancellableCoroutine<String?> { cont ->
                    var resumed = false
                    wv.evaluateJavascript(js) { raw ->
                        if (!resumed) {
                            resumed = true
                            if (cont.isActive) {
                                // 用 resumeWith 而不是 resume：后者在新版 Kotlin 上
                                // 多一个 onCancellation 参数，直接调会编译不过。
                                cont.resumeWith(Result.success(decode(raw)))
                            }
                        }
                    }
                    cont.invokeOnCancellation { resumed = true }
                }
            }
        }

    private fun decode(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty() || s == "null") return null
        return runCatching {
            when (val v = org.json.JSONTokener(s).nextValue()) {
                is String -> v
                null -> null
                else -> v.toString()
            }
        }.getOrNull()
    }

    /** 等首页把登录弹窗的骨架搭出来（`/login` 外壳 frame 出现）。 */
    suspend fun awaitPage(timeoutMs: Long = 40000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (view == null) return false
            if (pageReady) {
                evalTop(TOP_INIT_JS, 6000)
                return true
            }
            delay(400)
        }
        return false
    }

    /**
     * 对表单 frame 发一次调用，等回执。
     *
     * 发版时 `DEBUG_LOG = false`，这条包装整段被短路，不留任何计时开销；
     * 调性能时把它打开，logcat 里每一条 `call <op> took Nms` 就是一次往返的真实成本。
     */
    suspend fun call(op: String, args: JSONObject = JSONObject(), timeoutMs: Long = 15000): JSONObject? {
        if (!DEBUG_LOG) return callInner(op, args, timeoutMs)
        val t = System.currentTimeMillis()
        val r = callInner(op, args, timeoutMs)
        android.util.Log.i("WebDrive", "call $op took ${System.currentTimeMillis() - t}ms ok=${r != null}")
        return r
    }

    private suspend fun callInner(op: String, args: JSONObject, timeoutMs: Long): JSONObject? {
        if (view == null) return null
        // 顶层监听有可能已经随页面导航丢了（`awaitPage()` 只装一次），
        // 所以每次补一次 —— 但**装过一次就不再重复问**：`evalTop` 是一整趟
        // 主线程往返，一次调用链上要跑三四次 `call()`，每次都白问一遍就等于
        // 凭空多出几百毫秒。导航 / 重载时把 `topInstalled` 置回 false。
        if (!topInstalled) {
            evalTop(TOP_INIT_JS, 4000)
            topInstalled = true
        }
        val id = "c" + System.nanoTime()
        val argsJson = if (args.length() == 0) "{}" else args.toString()
        // 广播本身也要给个上限，而且**不能超过调用方给的 timeoutMs**。
        //
        // 早先这里写死 6000ms：URS 弹窗刚挂上、易盾指纹脚本（WebGL + 传感器）把
        // 主线程占满的那两三秒里，`evaluateJavascript` 根本轮不到执行，于是每一次
        // `call("probe", …, 900)` 都在广播这一步空等满 6 秒才返回 null —— 明明调用方
        // 只要 900ms 的结果，实际花了 6 秒。冷启动 `ensureForm` 因此卡 15 秒
        // （`already` 那一轮最多要等 6 + 0.9 秒，两轮就把预算吃光）。
        // 取 `minOf(6000, timeoutMs)` 后，同样的等待时间里能多试好几轮。
        val kickMs = minOf(6000L, timeoutMs)
        val kicked = evalTop(topCallJs(id, op, argsJson), kickMs)
        if (kicked != "sent") {
            // 广播打空了：很可能是页面刚导航、顶层监听丢了。放掉缓存，
            // 下一轮会重装（不要在这里直接重试，否则一个死循环就卡住整条链）。
            topInstalled = false
            // 这里原来挂了一段「打空就把整棵 frame 树 dump 出来」的调试代码。
            // 它单独的预算就有 6000ms，而 `kicked != "sent"` 在冷启动阶段每一拍都会命中 ——
            // 于是每一次失败的 `probe` 都被它拖成 5~6 秒（实测 `call probe took 5633ms`）。
            // 发版值下整段必须不存在，所以直接删掉；要查 frame 树请用 `_probe/wv-dump.mjs`。
            if (DEBUG_LOG) android.util.Log.w("WebDrive", "call $op kicked=$kicked")
            return null
        }

        val pollJs = "(function(){var a=window.__nlReplies&&window.__nlReplies['$id'];" +
            "if(!a||!a.length)return '';" +
            "delete window.__nlReplies['$id'];" +
            "var o=[];for(var i=0;i<a.length;i++){var v=a[i],c={};" +
            "for(var k in v){if(k!=='__nlReply')c[k]=v[k];}o.push(c);}" +
            "return JSON.stringify(o);})()"
        // 轮询节奏：**不要先 sleep 再问**。
        //
        // 桥是挂在表单 frame 里的 message 监听，回执在同一进程内几毫秒就到；
        // 早先是 `delay(200)` 之后才第一次问，等于每次调用白扔 200ms，
        // 而「获取验证码 / 登录」一条链上要跑三四次调用，光这一项就 1 秒起。
        // 现在改成「立刻问 → 没到就 30ms 再问」，常见路径一次就命中。
        val deadline = System.currentTimeMillis() + timeoutMs
        var first: org.json.JSONArray? = null
        // 读收件箱同样要有上限，同样不能超过调用方预算：主线程被占时 `evalTop`
        // 会一直挂在队列里，给 6000ms 等于把 900ms 的 probe 拖成 6 秒。
        val pollMs = minOf(1200L, timeoutMs)
        while (System.currentTimeMillis() < deadline) {
            val raw = evalTop(pollJs, pollMs)
            if (!raw.isNullOrBlank()) {
                first = runCatching { org.json.JSONArray(raw) }.getOrNull()
                if (first != null) break
            }
            delay(30)
        }
        val got = first ?: return null
        // 多个 URS frame 的回执不是同一毫秒到的。**只有需要挑的时候才等**：
        // 第一份回执已经对本 op 完全合格（见 `isPerfect`）就直接用，
        // 省掉原来固定 `delay(350)` 的收齐窗口；不合格才补收一小段。
        if (rankReply(op, got)?.let { isPerfect(op, it) } != true) {
            val until = System.currentTimeMillis() + 70
            while (System.currentTimeMillis() < until) {
                delay(20)
                val more = evalTop(pollJs, pollMs)
                if (more.isNullOrBlank()) continue
                runCatching { org.json.JSONArray(more) }.getOrNull()?.let { e ->
                    for (i in 0 until e.length()) got.put(e.get(i))
                }
            }
        }
        val picked = rankReply(op, got)
        if (picked == null && got.length() > 0 && DEBUG_LOG) {
            val brief = (0 until got.length()).joinToString(" | ") { i ->
                val o = got.optJSONObject(i)
                "${o?.optString("host")}:ok=${o?.optBoolean("ok")},p=${o?.optBoolean("hasPhone")},c=${o?.optBoolean("hasCode")}"
            }
            android.util.Log.w("WebDrive", "call $op 没挑到可用回执 n=${got.length()} [$brief]")
        }
        return picked
    }

    /**
     * 从同一 id 的多份回执里挑出这次操作该用的那一份。
     *
     * **为什么会有多份**：登录页同屏会挂多个 URS frame（实测 3 个 `x-URS-iframe`），
     * 其中一个是 `dl2.reg.163.com` 的「自己发短信验证」屏 —— 它只有手机号框 `#phoneipt`，
     * **没有验证码框 `#phonecode`**；另外两个是正常表单。广播一次，三份都会回；
     * 早先 `__nlReply[id]` 单值覆盖，谁最后到用谁，于是 `fillCode` 撞上「没验证码框」
     * 的那份报 `no-code`，界面提示「验证码没能填进官方页面」（用户 m08938）。
     *
     * 打分规则：host 是 `*.reg.163.com` 加分；`hasPhone && hasCode`（完整表单）按 op 加权；
     * `sendText` 是「获取验证码」加分（说明是刚进表单那屏，不是「已发过短信」那屏）。
     */
    private fun rankReply(op: String, arr: org.json.JSONArray): JSONObject? {
        if (arr.length() == 0) return null
        var best: JSONObject? = null
        var bestScore = Int.MIN_VALUE
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            var score = 0
            if (o.optString("host").endsWith("reg.163.com")) score += 3
            val hasPhone = o.optBoolean("hasPhone")
            val hasCode = o.optBoolean("hasCode")
            if (hasPhone) score += 2
            if (hasCode) score += 2
            if (hasPhone && hasCode) score += 2
            if (o.optString("sendText") == "获取验证码") score += 1
            // 填验证码/点登录/发码都必须在「有验证码框」的那份文档里做。
            if ((op == "fillCode" || op == "login" || op == "send" || op == "captcha") && !hasCode) score -= 6
            if (op == "fillPhone" && !hasPhone) score -= 6
            // **报错的空壳直接排除**：同屏会挂着多个 URS iframe，之前点「手机号登录/注册」
            // 留下的那几个正文是「服务器内部错误，请您稍后再试」，它们也会回执。
            // 只要还有别的候选，就别选它们；全都坏（只剩坏壳）时才退回用它们，
            // 好让界面还能显示「服务器内部错误」而不是空着。
            if (o.optBoolean("broken")) score -= 20
            if (o.optBoolean("ok")) score += 1
            // 同分取后到的（页面刚切过去的那份更可能是当前活跃表单）。
            if (score >= bestScore) { bestScore = score; best = o }
        }
        return best
    }

    /**
     * 这一份回执是不是「已经够用，不必再等别的 frame 回话」。
     *
     * `call()` 早先每次固定 `delay(350)` 收齐多份回执再挑，正常单表单时那 350ms
     * 纯属白等 —— 而「获取验证码 / 登录」一条链上要跑好几次 `call()`，累计 1 秒以上。
     * 现在先用第一份判一次：够用就直接走，只有出现「同屏多表单、需要比分数」时
     * 才补收那 70ms。判据刻意收紧（必须是完整表单、不是坏壳），
     * 免得省下的时间变成「填进了错的那个框」。
     */
    private fun isPerfect(op: String, o: JSONObject): Boolean {
        if (!o.optBoolean("ok")) return false
        if (o.optBoolean("broken")) return false
        val hasPhone = o.optBoolean("hasPhone")
        val hasCode = o.optBoolean("hasCode")
        return when (op) {
            "fillPhone" -> hasPhone
            "fillCode", "login", "send" -> hasPhone && hasCode
            "probe" -> hasPhone && hasCode
            else -> true
        }
    }

    // ---------------------------------------------------------------- 业务动作

    /**
     * 把页面走到「手机号登录」表单。
     *
     * 先看表单 frame 里有没有手机号框（有就完事），没有就在外壳里点那三步。
     *
     * 时间预算：**整体**只有 `timeoutMs`，等页面加载和后面点按钮共用同一份，
     * 不会像早先那样「等页面吃满一份 + 点按钮再吃满一份」翻倍。
     */
    suspend fun ensureForm(timeoutMs: Long = 40000): JSONObject {
        if (view == null) return JSONObject().put("ok", false).put("why", "no-view")
        val deadline = System.currentTimeMillis() + timeoutMs
        val t0 = System.currentTimeMillis()
        // **不要先等整页 `onPageFinished`**：实测（android-34 / WebView 113）从建 WebView
        // 到 `pageReady` 要 10 秒上下，而 `/login` 外壳 frame 往往 4~6 秒就已经能点了。
        // 早先串行「先等 10 秒页面 → 再点三步」于是稳稳吃掉 17 秒，用户看到的就是
        // 「点获取验证码一直转圈」。这里改成直接进循环：外壳没出来时 `SHELL_STEP_JS`
        // 自己会返回 `no-shell`，一拍之后再问，等于边加载边点。
        // 0) 热路径先问一句表单在不在。
        //
        // 页面已经预热好时（绝大多数点击都落在这里），表单 frame 早就挂着了，直接
        // 广播一次 probe 就能拿到 `hasPhone/hasCode`，几百毫秒内返回。早先无论冷热
        // 都先跑一遍 `SHELL_STEP_JS`（遍历所有 frame 判 URS、挑外壳、补布局），
        // 白白多花一趟主线程往返 —— 用户点「获取验证码」感觉到的就是这一下（m10336）。
        // 超时只给 400ms：桥没注入时 probe 一定等到超时，给长了就是白等；
        // 页面还没加载完（`pageReady == false`）时干脆跳过这一问。
        if (pageReady) {
            runCatching { call("probe", JSONObject(), 400) }.getOrNull()?.let { p ->
                if (p.optBoolean("hasPhone") || p.optBoolean("hasCode")) {
                    runCatching { hideBroken() }
                    return JSONObject().put("ok", true).put("probe", p)
                }
            }
        }
        var last: JSONObject? = null
        var lastStep: String? = null
        // 「URS frame 挂着但里面是空的」计数：实测出现过 frame 已经在、`host=dl.reg.163.com`，
        // 但 `hasPhone/hasCode` 全 false、正文也是空 —— 那是上一次点击留下的空壳。
        // 连续两轮都是这样就打开逃生门，让外壳再点一次「手机号登录/注册」把它重建出来。
        var emptyRounds = 0
        var round = 0
        while (System.currentTimeMillis() < deadline) {
            // 先问外壳：URS 表单到底挂上没有。
            // 早先是「每轮先 call("probe") 再点外壳」，可表单没挂时桥一个都不存在，
            // 每次 probe 都要白等满 4 秒超时 —— 18 秒预算只够跑两轮，
            // 用户看到的就是「官方登录页还没准备好」。
            // 超时 1600ms 而不是 5000ms：主线程被易盾占着时 `evaluateJavascript`
            // 要排队，给 5 秒就等于每一拍都可能白等 5 秒；而 `SHELL_STEP_JS` 本身
            // 只做几趟 `querySelectorAll`，正常情况下几十毫秒就回来。
            val raw = evalTop(SHELL_STEP_JS, 1600)
            val st = runCatching { JSONObject(raw.orEmpty()) }.getOrNull()
            val step = st?.optString("s") ?: raw
            if (DEBUG_LOG) {
                android.util.Log.i(
                    "WebDrive",
                    "round=$round step=$step at ${System.currentTimeMillis() - t0}ms t=${st?.optString("t")}",
                )
            }
            round += 1
            lastStep = step
            if (step == "phone") {
                // 刚点完「手机号登录/注册」，接下来这几秒是 URS 自己建 iframe、拉配置、
                // 注入桥。这段时间外壳那边会一直回 `already`（iframe 已经挂在 DOM 里，
                // 但里面还是空的），继续跑 `SHELL_STEP_JS` 每拍要多花一趟按 1.6 秒预算
                // 排队的主线程往返，纯属浪费。
                //
                // 改成直接进「只广播 probe」的紧循环：桥是 document-start 注入的，
                // iframe 一建好就能应答（实测几百毫秒），成功那一下立刻收工。失败一拍
                // 只花 500ms（`call()` 的广播和读收件箱都按调用方预算封顶，见 `kickMs`
                // / `pollMs`），比原来「1.6 秒 shell + 0.9 秒 probe」快一倍多（m10336）。
                val waitUntil = minOf(deadline, System.currentTimeMillis() + 9000)
                while (System.currentTimeMillis() < waitUntil) {
                    val p = call("probe", JSONObject(), 500)
                    if (p != null) {
                        last = p
                        if (p.optBoolean("hasPhone") || p.optBoolean("hasCode")) {
                            if (DEBUG_LOG) {
                                android.util.Log.i(
                                    "WebDrive",
                                    "ensureForm ok after ${System.currentTimeMillis() - t0}ms (phone-loop)",
                                )
                            }
                            runCatching { hideBroken() }
                            return JSONObject().put("ok", true).put("probe", p)
                        }
                    }
                    delay(120)
                }
            }
            if (step == "already") {
                // 表单已经在里面了，这时候 probe 才有意义。
                //
                // 超时给 900ms 而不是 3000ms：URS frame 刚挂上时桥还没注入，
                // `probe` 会一直等到超时才返回 null。实测（android-34 / WebView 113）
                // `already` 到表单可用要 6.7 秒，正好是「两轮 3 秒超时 + 两拍 delay」；
                // 缩短超时后同样这段时间能多试三四轮，命中的那一轮立刻返回。
                val p = call("probe", JSONObject(), 900)
                if (p != null) {
                    last = p
                    if (p.optBoolean("hasPhone") || p.optBoolean("hasCode")) {
                        if (DEBUG_LOG) {
                            android.util.Log.i("WebDrive", "ensureForm ok after ${System.currentTimeMillis() - t0}ms")
                        }
                        // 表单已经能用了，顺手把同屏那些「服务器内部错误」的空壳弹窗收掉。
                        // 不 await（它要走一整趟广播），失败了也无所谓。
                        runCatching { hideBroken() }
                        return JSONObject().put("ok", true).put("probe", p)
                    }
                    emptyRounds += 1
                    if (emptyRounds >= 2) {
                        emptyRounds = 0
                        evalTop("window.__nlForceClick = true; 'ok'", 2000)
                    }
                }
            } else {
                emptyRounds = 0
            }
            // 'already' 表示表单已经在里面了，或者刚点完在等它挂上：给页面一点渲染时间再 probe 一次。
            // 'agree' 是刚勾完条款，下一轮马上就能点「手机号登录/注册」，不必等满一拍。
            delay(
                when (step) {
                    // 每一拍都只是一趟主线程往返（`SHELL_STEP_JS` 几十毫秒），
                    // 早先给 700~900ms 是怕点得太密把弹窗推倒重来；现在 `tap()` 会自己
                    // 认准可点的那一层、点一次就有效（URS 2.8 秒挂上），守卫也在，
                    // 拍子收紧到 250~400ms，冷启动整体能省三四秒（用户 m10336）。
                    "already" -> 350L
                    "agree" -> 250L
                    // 外壳 iframe 还没建出来（顶层页面自己的 JS 还在跑）时，唯一能做的就是
                    // 勤看一眼：`SHELL_STEP_JS` 在这种状态下几十毫秒就返回，一拍 400ms
                    // 白等的时候多。收到 250ms 后冷启动能早半秒左右进入下一步（m10336）。
                    "no-shell", "none" -> 250L
                    else -> 400L
                },
            )
        }
        if (DEBUG_LOG) {
            android.util.Log.w("WebDrive", "ensureForm 没能走到表单: last=$last step=$lastStep")
        }
        return JSONObject().put("ok", false).put("why", "form-timeout")
            .put("probe", last ?: JSONObject())
    }

    suspend fun probe(): JSONObject? = call("probe", JSONObject(), 3000)

    /**
     * 只问一句「表单在不在」，不做任何点击、不补布局、不遍历 frame。
     *
     * 给 `webEnsure` 抢锁之前用：预热带锁跑十几秒时，表单其实早就挂着了，
     * 用户点「获取验证码」不该为了等那把锁干等（用户 m10336）。超时给 500ms，
     * 桥没注入时最多白等半秒。
     */
    suspend fun quickProbe(): JSONObject? = call("probe", JSONObject(), 500)

    /**
     * 让同屏那些「服务器内部错误」的空壳弹窗自己退场。
     *
     * 每点一次「手机号登录/注册」，官方就新挂一个 `x-URS-iframe`，旧的从不销毁；
     * 其中初始化失败的那些正文是「服务器内部错误，请您稍后再试」。`broken` 打分只
     * 保证填值填进对的那份，挡不住坏壳继续挂在屏幕上 —— 用户会看到两个一模一样的
     * 「手机号登录」对话框（截图 `D:\down\s2.png`）。这里广播一次，坏的那份自己
     * 向顶层报一声，顶层按 `event.source` 认出是哪个 iframe 再把它隐藏。
     */
    suspend fun hideBroken() {
        call("hideBroken", JSONObject(), 1500)
    }

    suspend fun fillPhone(phone: String): Boolean =
        call("fillPhone", JSONObject().put("phone", phone), 3000)?.optBoolean("ok") == true

    suspend fun fillCode(code: String): Boolean =
        call("fillCode", JSONObject().put("code", code), 3000)?.optBoolean("ok") == true

    /**
     * 发码成功的几种页面形态。
     *
     * 倒计时重发是最常见的一种；`切换手机号 / 请发送短信进行验证 / 扫码快速发送`
     * 是官方风控在收不到短信时给的替代方案那一屏 —— 页面换成它同样说明点击生效了。
     */
    private val RE_SENT = Regex("秒后重发|重新获取|切换手机号|请发送短信进行验证|扫码快速发送")

    /**
     * 点「获取验证码」。
     *
     * **为什么不再长时间轮询**（用户 m10336：点了要等 5 秒以上）：点完官方那个按钮后，
     * URS 表单会自己重新渲染、有时连 frame 都换掉，桥会短暂失联 —— 这时 `call()`
     * 只能干等到超时才返回，早先每轮给 4 秒，一次发码就白吃五六秒。
     * 现在改成：点 → 最多看 900ms（易盾滑块通常 300~600ms 就挂上来了）→ 立刻返回。
     * 之后才出现的滑块 / 风控屏由 [watchState] 在后台盯着，界面照样会把它亮出来。
     */
    suspend fun sendCode(): JSONObject {
        val r = call("send", JSONObject(), 2500)
        if (r?.optBoolean("ok") != true) {
            // 点不到按钮（这一屏没有发码按钮）：花很短的时间确认一下是不是「已经发过」，
            // 而不是像早先那样先 probe 5 秒再点 12 秒。
            val p = call("probe", JSONObject(), 700)
            val sig = (p?.optString("sendText") ?: "") + " " + (p?.optString("text") ?: "")
            if (p != null && RE_SENT.containsMatchIn(sig)) {
                return JSONObject().put("ok", true).put("fallback", p.optBoolean("smsFallback"))
                    .put("captcha", p.optJSONObject("captcha") ?: JSONObject.NULL)
            }
            return JSONObject().put("ok", false).put("fallback", false).put("captcha", JSONObject.NULL)
        }

        var box: JSONObject? = null
        var fallback = false
        // 一轮只发**一次** `probe`：它同时带回 captcha / sendText / text / smsFallback。
        // 早先每轮先 `captcha` 再 `probe`，两次往返就是两倍延迟。
        //
        // 观察窗只留 250ms：实测（android-34 / WebView 113）点完到按钮变「N秒后重发」
        // 通常 150~300ms 就渲染完了，剩下的是我们自己白等 —— 早先给 600ms，用户量到的
        // 就是「点一下要 1.4 秒」。真晚到的滑块 / 风控屏由 [watchState] 在后台补看，
        // 界面照样会把官方页亮出来。
        val until = System.currentTimeMillis() + 250
        while (System.currentTimeMillis() < until) {
            val p = call("probe", JSONObject(), 600)
            if (p == null) {
                delay(60)
                continue
            }
            val b = p.optJSONObject("captcha")
            if (b != null && b.optInt("w") > 0) {
                box = b
                break
            }
            // 风控没发码、把页面换成「让你自己发短信」那一屏：码不会到，必须说清楚。
            if (p.optBoolean("smsFallback")) {
                fallback = true
                break
            }
            // 判据看「按钮文字 + 整页文字」两处：发码成功后页面会把那个 <a> 换成别的节点，
            // `sendText` 一时是空的，只盯它就会白等。
            val sig = p.optString("sendText") + " " + p.optString("text")
            if (RE_SENT.containsMatchIn(sig)) break
            delay(60)
        }
        if (box != null) call("scrollCaptcha", JSONObject(), 1500)
        return JSONObject().put("ok", true).put("fallback", fallback)
            .put("captcha", box ?: JSONObject.NULL)
    }

    /**
     * 点「登录」。
     *
     * 点完只看最多 800ms：要么立刻冒滑块，要么表单正文变成「请输入正确的短信验证码」。
     * 两者都由同一次 `probe` 带回来，界面不用再单独探一次 —— 早先登录要 5 秒以上，
     * 一大半就耗在「captcha 一次 + probe 一次」的反复空转上。
     */
    suspend fun login(): JSONObject {
        val r = call("login", JSONObject(), 2500)
        var box: JSONObject? = null
        var text = ""
        // 点之前的正文：点完之后只要正文变了就说明页面有反应（成功跳转 / 报错文案），
        // 不必死等观察窗走完 —— 早先固定等满，用户点「登录」要等一秒多才看到结果。
        var pre = ""
        // 300ms 就够：点完「登录」后官方页面要么立刻弹滑块，要么把「请输入正确的短信
        // 验证码」写进正文，实测都在 200ms 内；早先给 600ms，用户量到的就是 1.3 秒。
        val until = System.currentTimeMillis() + 300
        while (System.currentTimeMillis() < until) {
            val p = call("probe", JSONObject(), 500)
            if (p == null) {
                delay(60)
                continue
            }
            val b = p.optJSONObject("captcha")
            if (b != null && b.optInt("w") > 0) {
                box = b
                break
            }
            text = p.optString("text")
            if (pre.isEmpty()) pre = text
            // 页面把校验文案写进正文、或者正文整体换了，就立刻收工。
            if (text.isNotEmpty() && RE_LOGIN_MSG.containsMatchIn(text)) break
            if (text != pre) break
            delay(60)
        }
        if (box != null) call("scrollCaptcha", JSONObject(), 1500)
        return JSONObject()
            .put("ok", r?.optBoolean("ok") == true)
            .put("captcha", box ?: JSONObject.NULL)
            .put("text", text)
    }

    /** 表单自己会把校验结果写进正文：看到这些词就不用再等了。 */
    private val RE_LOGIN_MSG = Regex(
        "请输入正确的短信验证码|验证码错误|验证码不正确|验证码已失效|验证码有误|操作频繁|稍后再试",
    )

    /**
     * 发码 / 登录之后在后台盯一会儿页面：滑块冒出来、或者风控换成「自己发短信」那一屏。
     *
     * 主流程只等 900ms 就返回了（为了 1 秒内响应），但这些提示可能晚一两秒才出现，
     * 不盯着就会出现「界面说已发送、其实卡在滑块上」的情况。返回第一个异常状态，
     * 一切正常就返回 null。
     */
    suspend fun watchState(seconds: Int = 25): JSONObject? {
        val deadline = System.currentTimeMillis() + seconds * 1000L
        while (System.currentTimeMillis() < deadline) {
            val p = call("probe", JSONObject(), 900)
            if (p != null) {
                val box = p.optJSONObject("captcha")
                if (box != null && box.optInt("w") > 0) return p
                if (p.optBoolean("smsFallback")) return p
            }
            delay(900)
        }
        return null
    }

    /** 只查滑块（拖完一次之后问「还在不在」）。 */
    suspend fun captcha(): JSONObject? = call("captcha", JSONObject(), 2500)

    /** 当前会话的 cookie 头。登录成功的判据是里面有 `MUSIC_U`。 */
    suspend fun cookieHeader(): String = withContext(Dispatchers.Main) {
        runCatching { CookieManager.getInstance().getCookie("https://music.163.com") }
            .getOrNull().orEmpty()
    }
}
