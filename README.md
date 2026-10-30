# 网易云音乐 Lite · Android

[桌面版](../netease-lite) 的 Android 移植。Kotlin + Jetpack Compose，同一个账号、同一套接口；结构从「主进程 + 渲染进程」换成「一个 Activity + 一个前台播放服务」。

- 包名 `com.netease.lite`，`minSdk 26`（Android 8.0）/ `targetSdk 36`
- 竖屏为主，手机 / 平板 / 折叠屏都适配

## 功能

- **登录**：验证码登录（默认）、手机号 + 密码，两个页签共用同一个手机号框；可以先跳过，游客状态下推荐和搜索照常可用。密码本地先 MD5 再发。号码会先在本机归一化（自动去掉 `+86` / `0086` 前缀、非数字字符）并校验 11 位，没填全时直接提示「还差几位」，不再拿服务端的话当幌子。手机号框敲进非数字时打字光标不会往后跳。撞上账号级安全验证（`-462`）会弹二维码 + 浏览器验证链接，每 2.5 秒轮询，验完自动重登；二维码图片取自网易云 CDN（走自己的 client 带 Referer，失败会自动换 https 重试），取码先走网页通道 `/weapi/frontrisk/verify/getqrcode`、再走 App 通道 `interface.music.163.com/api/frontrisk/verify/getqrcode`。「刷新二维码」会真正重新取一次码（`qrAttempt` 计数器驱动 `LaunchedEffect`，不是只清空界面）；一直取不到码时弹窗里直接给「改用密码登录」的出口。**登录前风控不签发二维码**（`getqrcode` 一律回 `301 un login`），所以这种情况下弹窗直接给「打开安全验证页」——在应用内用 WebView 打开官方 H5 验证页，不依赖系统浏览器（跨应用跳转在部分 ROM / 模拟器上会被拦成 `INTENT_FAILED`，用户点了没反应）；H5 也打不开时（老 WebView、`net::ERR_CLEARTEXT_NOT_PERMITTED`）就地显示原因，并给「复制验证链接」按钮把地址复制到剪贴板。`-462` 那一包参数里 `verifyToken` 常是 JSON `null`，`optString` 会把它变成字面量 `"null"` 骗过非空判断，所以统一走 `strOrEmpty()` 过滤。**密码登录先走 App 方言**（`interface.music.163.com/api/login/cellphone`）：网页方言那条 `-462` 是 IP 级的，连不存在的号码都会先撞门，而 App 方言不撞门、真的在验凭据（错密码回 `501`），所以看到「账号或密码错误」就是真错了，不会再被误导成「需要安全验证」。扫码登录同样先取 App 方言的 `unikey`，`803` 成功后从响应体 `cookie` 字段里收 `MUSIC_U`（这条链路的登录态不走 `Set-Cookie`）。**登录页只有两个页签：验证码登录（默认）/ 密码登录**，登录方式那一行放在手机号框上面，两个页签共用同一个手机号框；「获取验证码」按钮与验证码输入框按垂直居中排（用户 m48311 第③点）。**发码走「网页通道」**：服务端按会话风险决定验证码位数（实测网页 6 位、App 自己请求 4 位，接口其实是同一条 `/weapi/sms/captcha/sent`），所以点「获取验证码」时开一个看不见的 WebView 加载 music.163.com，在页面里调它自己的请求层 `nej.j.bc4q('/api/sms/captcha/sent', …)` —— 页面自己完成 `/api` → `/weapi` 改写、csrf 注入与 weapi 加密，发出去的就是浏览器的那一份请求，位数与网页版一致。网页通道跑不起来（超时 / 页面没加载出 API 层）才回落到原生请求（先补网页那套纯客户端生成的访客指纹 `_ntes_nnid`/`_ntes_nuid`，算法见网页 `fetch_visitor_hash()`：`str_to_ent(时间+随机+location+referrer+屏幕+UA+cookie+视口)` 取 MD5，外加 `os=pc`）。发码被限（间隔过短、`406 操作频繁`）时把按钮锁成 60 秒倒计时。验证码登录同样**先走 App 方言**（不撞网页方言那条 IP 级 `-462` 门，而且真的在验码：错码回 `503 验证码错误`），网页方言两路口子（`/w/login/cellphone` → `/login/cellphone`）只做兜底。**只有真的把票据（`MUSIC_U`）拿回来才算登录成功**：`/sms/captcha/verify` 只回答「这个码对不对」，码对了回 200 但**不发** `MUSIC_U`，早先把它当成功会导致「提示登录成功、主页却还是未登录」（用户 m48311 第②点），现在那条只用来把话说清楚（「验证码是对的，但这次没拿到登录票据」）。网页版登录降级成兜底：只有密码 / 验证码两条路都被风控挡住时，安全验证弹窗里才给「或者直接用网页版登录」——在应用内开真 WebView 加载 music.163.com（用桌面 UA，否则会被导到 m 站那个没有表单的引导页），WebView 的 CookieManager 一出现 `MUSIC_U`（每 1.2 秒扫一次，或点「我已完成」立刻检查），就把那份 Cookie 交给 `onLoginSuccess()` 入库，之后与原生登录完全等价。
- **发现**：每日推荐、推荐歌单、榜单、播客、音乐云盘、最近播放（落盘，关掉再开还在）。
- **搜索**：单曲 / 歌手 / 专辑 / 歌单 / 用户。
- **音乐云盘**：侧栏独立入口，列出你上传到网易云云盘的歌，显示总数与已用容量；右上角搜索在本地过滤，底部可直接选手机里的音频上传（MP3 / FLAC / 等），传完立刻出现在列表里。
- **播放**：标准 / 较高 / 极高 / 无损四档；顺序 / 单曲循环 / 随机三档；后台播放、通知栏与锁屏控制、蓝牙耳机按键、音频焦点、拔耳机自动暂停；播放队列跨重启保留（队列里点哪一首就放哪一首）；逐行歌词（含翻译），点行跳播、长按复制。
- **下载**：MP3 三档 + 无损 FLAC，落盘进系统媒体库，离线可播。MP3 写入完整 ID3v2.3 标签（1080×1080 封面 + 官方 `COMM` 凭证），官方 App 能认出这是自己下的文件。支持断点续传（暂停 / 断网 / 杀进程后接着下同一个文件）、暂停继续、自定义下载目录与文件名模板、失败原因说人话、没版权 / 已下架单独提示。
- **本地**：SAF 扫一个目录按文件名认回本机的歌，本地文件优先播放；切音质时优先用本机已有的档位。
- **页面**：歌单、专辑、歌手（作品超 100 首可进「全部歌曲」）、用户、评论、关注 / 粉丝、听歌等级，歌单支持多选批量操作。
- **界面**：五款皮肤（经典黑 / 现代白 / 瑞士风 / 落日余晖 / 街机风），不止换色 —— 色带、按钮形状、硬投影、VIP 标识各有一套；全面屏适配，页面过渡与动效可关。

## 构建与安装

```bash
# 调试包
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk

# 正式包
./gradlew assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

仓库不含签名文件：`keystore/netease-lite.p12` 缺失时 release 会退回 debug 签名，正式发布请自备 keystore 并填 `keystore/keystore.properties`。

## 项目结构

```
app/src/main/java/com/netease/lite/
  MainActivity.kt     入口、权限、启动路由
  AppViewModel.kt     全局状态：登录、歌单、页面栈、播放与下载调度
  api/                weapi 加密、Cookie、全部接口
  data/               下载器（断点续传、ID3 标签、MediaStore）、本地索引、播放器服务
  ui/                 Compose 界面：外壳与侧栏、各页面、播放页、主题与皮肤
  util/               格式化、Toast、日期等小工具
app/src/main/res/     图标、主题、字符串
```

## 说明

仅供个人学习与自用。音乐版权归网易云音乐及版权方所有，本客户端不存储、不再分发任何音频内容。
