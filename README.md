# 网易云音乐 Lite · Android

[桌面版](../netease-lite) 的 Android 移植。Kotlin + Jetpack Compose，同一个账号、同一套接口；结构从「主进程 + 渲染进程」换成「一个 Activity + 一个前台播放服务」。

- 包名 `com.netease.lite`，`minSdk 26`（Android 8.0）/ `targetSdk 36`
- 竖屏为主，手机 / 平板 / 折叠屏都适配

## 功能

- **登录**：手机号 + 密码、**网页版登录**（收 6 位验证码）；可以先跳过，游客状态下推荐和搜索照常可用。密码本地先 MD5 再发。号码会先在本机归一化（自动去掉 `+86` / `0086` 前缀、非数字字符）并校验 11 位，没填全时直接提示「还差几位」，不再拿服务端的话当幌子。手机号框敲进非数字时打字光标不会往后跳。撞上账号级安全验证（`-462`）会弹二维码 + 浏览器验证链接，每 2.5 秒轮询，验完自动重登；二维码图片取自网易云 CDN（走自己的 client 带 Referer，失败会自动换 https 重试），取码先走网页通道 `/weapi/frontrisk/verify/getqrcode`、再走 App 通道 `interface.music.163.com/api/frontrisk/verify/getqrcode`。「刷新二维码」会真正重新取一次码（`qrAttempt` 计数器驱动 `LaunchedEffect`，不是只清空界面）；一直取不到码时弹窗里直接给「改用密码登录」的出口。**登录前风控不签发二维码**（`getqrcode` 一律回 `301 un login`），所以这种情况下弹窗直接给「打开安全验证页」——在应用内用 WebView 打开官方 H5 验证页，不依赖系统浏览器（跨应用跳转在部分 ROM / 模拟器上会被拦成 `INTENT_FAILED`，用户点了没反应）；H5 也打不开时（老 WebView、`net::ERR_CLEARTEXT_NOT_PERMITTED`）就地显示原因，并给「复制验证链接」按钮把地址复制到剪贴板。`-462` 那一包参数里 `verifyToken` 常是 JSON `null`，`optString` 会把它变成字面量 `"null"` 骗过非空判断，所以统一走 `strOrEmpty()` 过滤。**密码登录先走 App 方言**（`interface.music.163.com/api/login/cellphone`）：网页方言那条 `-462` 是 IP 级的，连不存在的号码都会先撞门，而 App 方言不撞门、真的在验凭据（错密码回 `501`），所以看到「账号或密码错误」就是真错了，不会再被误导成「需要安全验证」。扫码登录同样先取 App 方言的 `unikey`，`803` 成功后从响应体 `cookie` 字段里收 `MUSIC_U`（这条链路的登录态不走 `Set-Cookie`）。**应用自己发短信验证码的那套已经删了**（用户 m47766）：`/weapi/sms/captcha/sent` 会按风控档位只给 4 位码，本机请求多一点更是直接 `406 操作频繁`，而 weapi 与 App 明文两条通道共用同一个限频桶，换通道也绕不开；需要验证码就用登录页那颗同级的**「用网页版登录（在网页里收 6 位验证码）」**按钮：应用内开一个真 WebView 加载 music.163.com（用桌面 UA，否则会被导到 m 站那个没有表单的引导页），你在网页里走官方登录、收到 6 位码填进去；WebView 的 CookieManager 一出现 `MUSIC_U`（每 1.2 秒扫一次，或点「我已完成」立刻检查），就把那份 Cookie 交给 `onLoginSuccess()` 入库 —— 之后与原生登录完全等价。网页里会自动点开登录弹窗、页顶贴步骤提示（网页版登录藏在「登录 → 选择其他登录模式 → 勾选同意 → 手机号登录/注册」后面）。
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
