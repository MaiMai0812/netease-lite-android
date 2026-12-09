package com.netease.lite.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.netease.lite.AppViewModel
import com.netease.lite.Route
import com.netease.lite.ScanProgress
import com.netease.lite.api.CookieJar
import com.netease.lite.api.RiskQr
import com.netease.lite.api.Endpoints
import com.netease.lite.api.RiskVerify
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import com.netease.lite.api.Http
import com.netease.lite.api.WebBridge
import com.netease.lite.api.WebDrive

/**
 * 应用外壳：侧栏抽屉 + 内容区 + 底部迷你播放条。
 *
 * 桌面版是「左边固定侧栏 + 中间内容 + 底部播放条」；手机宽度放不下固定侧栏，
 * 所以侧栏改成抽屉（从左边滑出），内容区独占整屏，迷你播放条固定在底部。
 * 平板与折叠屏展开时**不做两套布局** —— 抽屉在这些设备上一样好用，
 * 多一套布局就多一套要维护的间距和断点。
 */
@Composable
fun AppShell(vm: AppViewModel) {
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    // 用户 m03593 第①点：登录后侧栏里「创建的歌单 / 收藏的歌单」是空的，重开一次
    // 侧栏（或者做点什么别的刷新动作）才出来。根因在数据层：拉歌单列表那一步只在
    // 登录成功那一刻跑过一次，失败了也没人再试。这里让抽屉每次打开都问一句
    // 「要不要补一次」——`ensureLibrary()` 在列表已有内容时直接返回，不会白发请求。
    LaunchedEffect(drawer.currentValue) {
        if (drawer.isOpen) vm.ensureLibrary()
    }

    if (!vm.loggedIn && vm.route == Route.Startup) {
        // 登录页也要让开状态栏，否则「网易云音乐 Lite」那个大标题会压到挖孔里。
        // 背景必须画在让位后的容器上：只给 content 加背景时，状态栏那条带子是
        // 窗口底色（透明 → 纯黑），全面屏下会看到顶上一条黑边。
        Column(
            Modifier
                .fillMaxSize()
                .background(skin.bg0)
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            LoginScreen(vm)
        }
        return
    }

    // 「正在播放」原来在这里提前 return，放在抽屉外面。第①③点之后不能这么做了：
    // ① 它要有进场/退场动效，而「旧页退场 + 新页进场」这一对关系只有 AnimatedContent
    //    知道，提前 return 等于绕开了那个容器；
    // ③ 用户要求「全局右划都能打开左边栏」，播放页也得能滑出抽屉。
    // 所以它改成和别的页面一样待在 AnimatedContent 里，靠下面两处 `!= NowPlaying`
    // 判断把顶栏和迷你播放条藏起来，保持「整页盖住外壳」的观感。

    // 系统返回（手势或三键）等价于自带返回箭头（第⑦点）：
    // 抽屉开着就关抽屉，否则回退栈里退一层。
    //
    // 回退栈空了也不直接放行给系统（用户 m02762 第②③点）：
    // ② 原来这里 `enabled = drawer.isOpen || vm.canGoBack`，栈空时 BackHandler 是
    //    关着的，按键落回系统 → Activity 直接结束。用户觉得「按返回就退出软件」是
    //    个 bug，其实是他还停在一个「看起来像首页」的页面（搜索页、某首歌单）上，
    //    而那一页恰好没被压栈。真正的压栈漏洞在 [AppViewModel.search]，已经补了；
    //    这里再加一道兜底，无论回退栈怎么来的，返回都不会一步退出。
    // ③ 「再次返回退出应用」：第一次按只弹 Toast 并记下时间，两秒内再按才真退出。
    //    退出走 Activity.finish()（等价于系统的默认行为），不额外调用
    //    Process.killProcess —— 那会让下次冷启动丢掉 MediaController 的恢复。
    val ctx = LocalContext.current
    var lastBackAt by remember { mutableStateOf(0L) }
    BackHandler(enabled = true) {
        when {
            drawer.isOpen -> scope.launch { drawer.close() }
            vm.canGoBack -> vm.goBack()
            else -> {
                val now = System.currentTimeMillis()
                if (now - lastBackAt <= 2000L) {
                    (ctx as? android.app.Activity)?.finish()
                } else {
                    lastBackAt = now
                    vm.notify("再次返回退出应用")
                }
            }
        }
    }

    ModalNavigationDrawer(
        drawerState = drawer,
        gesturesEnabled = true,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = skin.bg1,
                modifier = Modifier
                    .width(272.dp)
                    // 街机风把整个抽屉当一张硬卡片：右侧 + 底部描边，
                    // 桌面版对应 .sidebar { border-right: 2px solid var(--ink) }。
                    .then(
                        if (skin.style.panelBorder) {
                            Modifier
                                .skinBorder(0.dp, hairline = false)
                        } else {
                            Modifier
                        },
                    ),
            ) {
                Sidebar(vm) { scope.launch { drawer.close() } }
            }
        },
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(skin.bg0)
                // 全面屏（第①点）：顶栏让开状态栏/挖孔，迷你条让开手势导航条。
                // 放在这一层而不是每页各加一次 —— 内容区要铺满，只有壳的两端需要让位。
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            // 播放页是整页，它自己画背景、自己带收起箭头 —— 顶栏留着会在它上面
            // 多出一条 52dp 的标题栏。这里靠 route 判断而不是把它挪出 AnimatedContent，
            // 是为了让第①点的「向上浮现 / 向下渐隐」能作用在换页这一对关系上。
            val onNowPlaying = vm.route == Route.NowPlaying
            if (!onNowPlaying) {
                TopBar(vm)
            }
            // 第③点：页面之间的过渡。桌面版切换视图有一段轻微的上浮 + 淡入
            // （`renderer/styles.css` 的 `.page { animation: pageIn .18s }`），
            // 这里用同一套节奏。
            //
            // 用 `AnimatedContent` 而不是给 `when` 的每个分支各加一次动画：动画要
            // 作用在「旧页退场、新页进场」这一对关系上，只有容器知道上一页是谁。
            // `contentKey` 取 route 的类名 + 参数，保证「同一个页面的不同歌单」也算
            // 换页 —— 否则从歌单 A 跳到歌单 B 会被当成同一状态，画面直接换内容、
            // 不动。
            val anims = vm.animations
            AnimatedContent(
                targetState = vm.route,
                modifier = Modifier.weight(1f),
                contentKey = { r -> r::class.simpleName + ":" + routeKey(r) },
                transitionSpec = {
                    val toPlaying = targetState == Route.NowPlaying
                    val fromPlaying = initialState == Route.NowPlaying
                    when {
                        !anims -> EnterTransition.None togetherWith ExitTransition.None
                        // 第①点：进出播放页走纵向。桌面版是 `.np { animation:
                        // npUp .2s }`（整块从下方 24px 处浮上来）与关闭时的反向渐隐，
                        // 用 1/12 屏高的位移配 240ms，节奏与桌面版一致。
                        // 这里不复用下面的横向规则：播放页是「从底部盖上来」的一层，
                        // 横向滑动会让人以为是同一层的左右邻居。
                        toPlaying -> (
                            fadeIn(tween(200)) +
                                slideInVertically(tween(240)) { h -> h / 12 }
                            ) togetherWith fadeOut(tween(160))
                        fromPlaying -> fadeIn(tween(160)) togetherWith (
                            fadeOut(tween(200)) +
                                slideOutVertically(tween(240)) { h -> h / 12 }
                            )
                        else -> {
                            val forward = routeDepth(targetState) >= routeDepth(initialState)
                            val dir = if (forward) 1 else -1
                            (
                                fadeIn(tween(180)) +
                                    slideInHorizontally(tween(200)) { w -> dir * w / 14 }
                                ) togetherWith (
                                fadeOut(tween(140)) +
                                    slideOutHorizontally(tween(200)) { w -> -dir * w / 22 }
                                )
                        }
                    }
                },
                label = "route",
            ) { route ->
                Box(Modifier.fillMaxSize()) {
                    when (route) {
                        is Route.Startup -> DailyPage(vm)
                        is Route.Daily -> DailyPage(vm)
                        is Route.Recommend -> RecommendPage(vm)
                        is Route.Charts -> ChartsPage(vm)
                        is Route.Podcasts -> PodcastsPage(vm)
                        is Route.Cloud -> CloudPage(vm)
                        is Route.Liked -> LikedPage(vm)
                        is Route.Recent -> RecentPage(vm)
                        is Route.Downloads -> DownloadsPage(vm)
                        is Route.Downloading -> DownloadingPage(vm)
                        is Route.Settings -> SettingsPage(vm)
                        is Route.Search -> SearchPage(vm)
                        is Route.Playlist -> PlaylistPage(vm, route.id)
                        is Route.Album -> AlbumPage(vm, route.id)
                        is Route.Artist -> ArtistPage(vm, route.id)
                        is Route.ArtistAll -> ArtistAllSongsPage(vm, route.id, route.name)
                        is Route.User -> UserPage(vm, route.id)
                        is Route.UserList -> UserListPage(vm, route.id, route.kind)
                        is Route.Podcast -> PodcastPage(vm, route.id)
                        is Route.Comments -> CommentsPage(vm, route.type, route.id, route.name)
                        is Route.UserLevel -> UserLevelPage(vm, route.id, route.name)
                        is Route.Queue -> QueuePage(vm)
                        // 上面那个提前 return 已经接住了这一支；写在这里只为让 when 穷尽。
                        is Route.NowPlaying -> NowPlayingPage(vm)
                    }
                }
            }
            // 用户 m48583 第③点：「播放页出现时隐藏底栏」。播放页本身就是全屏的
            // 播放界面，底下再挂一条迷你播放条等于把同一首歌说两遍；而且播放页
            // 底部已经有红心 / 评论 / 音质那几行，它一压上来会挤掉收起箭头那一行。
            // 只在播放页藏，别的页面（歌单、搜索、每日推荐）迷你条照常显示 ——
            // 那是用户从任意页面回到当前播放的唯一入口。
            if (!onNowPlaying) {
                MiniPlayer(vm)
            }
        }
    }

    Dialogs(vm)
}

/** 路由的比较键：同一类页面但换了参数（歌单 A → 歌单 B）也算一次换页。 */
private fun routeKey(r: Route): String = when (r) {
    is Route.Playlist -> r.id.toString()
    is Route.Album -> r.id.toString()
    is Route.Artist -> r.id.toString()
    is Route.ArtistAll -> "all" + r.id
    is Route.User -> r.id.toString()
    is Route.UserList -> r.id.toString() + r.kind
    is Route.Podcast -> r.id.toString()
    is Route.Comments -> r.type + r.id
    is Route.UserLevel -> r.id.toString()
    else -> ""
}

/**
 * 路由的「深度」，只用来决定过渡的方向：进得越深，新页从右侧滑进来。
 *
 * 不追求精确的层级树 —— 只需要「往详情走 = 前进，回到列表 = 后退」这一条成立。
 */
private fun routeDepth(r: Route): Int = when (r) {
    is Route.Daily, is Route.Startup, is Route.Recommend, is Route.Charts,
    is Route.Podcasts, is Route.Liked, is Route.Recent, is Route.Downloads,
    is Route.Downloading, is Route.Cloud,
    is Route.Settings -> 0
    is Route.Playlist, is Route.Album, is Route.Artist, is Route.User,
    is Route.Podcast, is Route.Search -> 1
    // 「全部歌曲」是从歌手页再往里一层，跟着 [Route.Artist] 编号，进/退的滑动方向才对。
    is Route.ArtistAll -> 2
    is Route.Queue, is Route.NowPlaying, is Route.UserList, is Route.UserLevel -> 2
    is Route.Comments -> 3
}

/**
 * 一次性提示走系统 Toast，错误仍走对话框。
 *
 * 第⑦点报的是「签到提示以 toast 形式呈现」。原来 [AppViewModel.toast] 是用
 * `AlertDialog` 弹的 —— 签到成功、已加入下一首、登录成功这类**不需要用户决策**
 * 的消息，却要伸手点一下「知道了」才能继续，等于把通知变成了拦路。
 * Android 上这件事本来就有专门的控件。
 *
 * 为什么错误还留着对话框：`vm.error` 是「这首歌播不了」「登录失败」这种
 * 用户必须看见并做点什么的消息，Toast 两秒就飘走了，容易错过。
 *
 * Toast 用 `LocalContext` 而不是 Activity —— 这里拿到的 Context 是 Activity
 * 级别的，`Toast.makeText` 内部会自己取 ApplicationContext，不会泄漏。
 */
@Composable
private fun Dialogs(vm: AppViewModel) {
    val ctx = LocalContext.current
    // LaunchedEffect 的 key 取消息本身：同一条消息连发两次时 state 不变，
    // 但用户可能真的想再看一眼（比如连点两次「已加入下一首」）。
    // 用时间戳做 key 才能每次都弹。
    val msg = vm.toast
    if (msg != null) {
        LaunchedEffect(msg) {
            android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show()
            vm.consumeToast()
        }
    }
    vm.error?.let { msg ->
        AlertDialog(
            onDismissRequest = { vm.consumeError() },
            title = { Text("出错了") },
            text = { Text(msg) },
            confirmButton = { TextButton(onClick = { vm.consumeError() }) { Text("知道了") } },
        )
    }
    // 本地扫描进度（m00001 第②点）：盖在整页上，有进度条和当前文件名。
    vm.scanProgress?.let { ScanProgressDialog(it) }
}

/**
 * 本地扫描进度浮层（m00001 第②点）。
 *
 * 用 `Dialog` 而不是 AlertDialog：这里没有「确定/取消」，只有一条会自己走完的
 * 进度，塞两个按钮只会让人以为要做什么。`DialogProperties` 关掉点击外部关闭 ——
 * 扫描是后台任务，误触把它关掉并不能停掉扫描，只会让人以为扫完了。
 *
 * 布局顺序按用户要求：进度条在上，**当前正在扫描的歌曲文件名在进度条下方**。
 * 文件名用单行 + 省略号：`歌手 - 歌名 (Live).flac` 这类名字很长，换行会让卡片
 * 高度不停跳。
 */
@Composable
private fun ScanProgressDialog(p: ScanProgress) {
    val s = skin
    val shape = RoundedCornerShape(s.radii.lgDp)
    Dialog(
        onDismissRequest = { /* 扫描不能靠点外部取消 */ },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Column(
            Modifier
                .padding(horizontal = 32.dp)
                .fillMaxWidth()
                .clip(shape)
                .background(s.bg2)
                .skinBorder(s.radii.lgDp)
                .padding(horizontal = 22.dp, vertical = 20.dp),
        ) {
            Text(p.title, color = s.text0, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(14.dp))
            // 进度条：街机风是黑框黄底方块，其余是胶囊。填充色就是皮肤的强调色，
            // 所以五款皮各自成立，不需要为这里再写一套色。
            val barShape = if (s.style.button == SkinStyle.Button.Rect) RoundedCornerShape(0.dp) else CircleShape
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(if (s.stroke > 0) 10.dp else 6.dp)
                    .clip(barShape)
                    .background(s.bg4)
                    .then(if (s.stroke > 0) Modifier.skinBorder(if (s.radii.base == 0) 0.dp else 3.dp) else Modifier),
            ) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(p.percent.coerceIn(0, 100) / 100f)
                        .clip(barShape)
                        .background(s.accent),
                )
            }
            Spacer(Modifier.height(11.dp))
            // 当前文件名（进度条**下方**，用户明确要求的位置）
            Text(
                p.file.ifBlank { "…" },
                color = s.text1,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (p.detail.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    p.detail,
                    color = s.text3,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// ------------------------------------------------------------------ 顶栏

@Composable
private fun TopBar(vm: AppViewModel) {
    val s = skin
    Row(
        Modifier
            .fillMaxWidth()
            .height(52.dp)
            .background(s.bg1)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 第③点：左上角的三根横线与返回箭头都删掉了。
        // 侧栏改用「全局右划」打开（抽屉的 gesturesEnabled 覆盖整块内容区），
        // 返回交给系统返回键 / 返回手势 —— 两者在 Android 上是同一件事，
        // 顶栏再放一颗返回箭头等于让用户在两套返回逻辑之间做选择。
        // 省下来的横向空间给标题，长歌单名能多显示四五个字。
        Text(
            titleOf(vm.route),
            color = s.text0,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        IconButton(Icons.Search, s.text1, { vm.go(Route.Search) })
        // 第⑤点：顶栏那颗齿轮删掉了。设置是低频入口，占着顶栏最右这个位置
        // 每天都会被误触；侧栏用户区右上角仍有一枚同样的齿轮，够用。
    }
    // 顶栏底边那道色带：瑞士风 2px 红、街机风 3px 墨黑，其余三款没有（0）。
    // 画成独立的 Box 而不是给上面那个 Row 加 border-bottom —— 52dp 是固定行高，
    // 边框会参与盒模型，把图标整体往上挤 2~3dp。
    val stripe = s.style.stripe
    if (stripe > 0) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(stripe.dp)
                .background(s.style.stripeColor ?: s.accent),
        )
    }
}

private fun titleOf(r: Route): String = when (r) {
    is Route.Startup -> "每日推荐"
    is Route.Daily -> "每日推荐"
    is Route.Recommend -> "推荐歌单"
    is Route.Charts -> "榜单"
    is Route.Podcasts -> "播客"
    is Route.Cloud -> "音乐云盘"
    is Route.Liked -> "我喜欢的音乐"
    is Route.Recent -> "最近播放"
    is Route.Downloads -> "已下载音乐"
    is Route.Downloading -> "正在下载"
    is Route.Settings -> "设置"
    is Route.Search -> "搜索"
    is Route.NowPlaying -> "正在播放"
    is Route.Queue -> "播放队列"
    is Route.Playlist -> r.name.ifEmpty { "歌单" }
    is Route.Album -> r.name.ifEmpty { "专辑" }
    is Route.Artist -> r.name.ifEmpty { "歌手" }
    // 标题带歌手名：从这一页再点进别的歌手，返回条上两页都叫「全部歌曲」会分不清。
    is Route.ArtistAll -> r.name.ifEmpty { "歌手" } + " · 全部歌曲"
    is Route.User -> r.name.ifEmpty { "用户" }
    is Route.UserList -> (r.name.ifEmpty { "用户" }) + " 的" + (if (r.kind == "followeds") "粉丝" else "关注")
    is Route.Podcast -> r.name.ifEmpty { "播客" }
    is Route.Comments -> "评论"
    is Route.UserLevel -> "听歌等级"
}

// ------------------------------------------------------------------ 侧栏

@Composable
private fun Sidebar(vm: AppViewModel, onPick: () -> Unit) {
    // 「新建歌单」对话框的开合状态要挂在 Sidebar 这一层：它的确认按钮会调
    // vm.createPlaylist() 再刷新歌单列表，而这个列表正是同一组合函数里读的。
    var showCreate by remember { mutableStateOf(false) }
    // 长按哪一行歌单就弹它的菜单（第⑫点）。null = 没弹。
    var menuFor by remember { mutableStateOf<com.netease.lite.model.Playlist?>(null) }
    Column(
        Modifier
            .fillMaxSize()
            .background(skin.bg1)
            .verticalScroll(rememberScrollState()),
    ) {
        // 用户区
        Row(
            Modifier
                .fillMaxWidth()
                // 第⑤点：这里原来跳设置页（当时还没有个人主页），用户点自己的头像
                // 想看的是自己，不是设置。已登录 → 自己的主页；未登录 → 登录页。
                .clickable {
                    val id = vm.me?.id
                    if (id != null && id > 0) vm.go(Route.User(id, vm.me?.nickname ?: "我")) else vm.go(Route.Startup)
                    onPick()
                }
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Avatar(vm.me?.avatar, 44.dp)
            Spacer(Modifier.width(11.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // 用户 m00932 第⑫点：昵称右边按 VIP 状态显示标识；m02003 第⑤点
                    // 起换成会滚动的 NameMarquee —— 长昵称原地循环，不再用省略号，
                    // 也不再有机会把徽标挤成竖排。
                    NameMarquee(
                        text = vm.me?.nickname ?: "未登录",
                        color = skin.text0,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        // fill = false：昵称短的时候不要把右边的 VIP 标识推到天边，
                        // 长的时候自己缩（`VipTag` 不能被挤没）。
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    // 用户 m00932 第⑫点：昵称右边按 VIP 状态显示标识。
                    // 复用歌曲行/用户行那颗（第⑪点刚按皮肤重做过）——
                    // 会员标识在全应用只该有一种画法，否则用户会以为是两个东西。
                    if ((vm.me?.vipType ?: 0) > 0) VipTag()
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    if (vm.loggedIn) (vm.me?.signature?.ifBlank { "已登录" } ?: "已登录") else "点这里登录",
                    color = skin.text3,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // 头像右边留一个明确的小齿轮：个人主页里有「退出登录 / 音质 / 皮肤」，
            // 但设置页仍然是那个入口，不能因为改了用户区的跳转就把它藏起来。
            IconButton(Icons.Gear, skin.text3, { vm.go(Route.Settings); onPick() }, size = 18.dp)
        }

        SideGroup("在线音乐")
        val hidden = vm.sideHidden
        if ("daily" !in hidden) {
            SideItem(Icons.Radio, "每日推荐", vm.route is Route.Daily) { vm.go(Route.Daily); onPick() }
        }
        if ("radio" !in hidden) {
            SideItem(Icons.Album, "推荐歌单", vm.route is Route.Recommend) { vm.go(Route.Recommend); onPick() }
        }
        if ("charts" !in hidden) {
            SideItem(Icons.Chart, "榜单", vm.route is Route.Charts) { vm.go(Route.Charts); onPick() }
        }
        if ("podcast" !in hidden) {
            SideItem(Icons.Podcast, "播客", vm.route is Route.Podcasts) { vm.go(Route.Podcasts); onPick() }
        }
        // 音乐云盘（用户 m05071 第④点）：排在「播客」下面，与电脑端一致。
        if ("cloud" !in hidden) {
            SideItem(Icons.Download, "音乐云盘", vm.route is Route.Cloud) { vm.go(Route.Cloud); onPick() }
        }

        SideGroup("我的音乐")
        val liked = vm.playlists.firstOrNull { it.isLiked }
        if ("liked" !in hidden) {
            SideItem(Icons.HeartFilled, "我喜欢的音乐", vm.route is Route.Liked, count = liked?.trackCount) {
                vm.go(Route.Liked); onPick()
            }
        }
        if ("recent" !in hidden) {
            SideItem(Icons.History, "最近播放", vm.route is Route.Recent, count = vm.recent.size.takeIf { it > 0 }) {
                vm.go(Route.Recent); onPick()
            }
        }
        // 「正在下载」单独一栏，挂在「已下载音乐」**上方**（用户 m03577 第①点）。
        //
        // 这一行**常驻**，不做「有任务才出现」：用户说的是「该页面在有下载任务时
        // 上方显示全部开始/暂停、清空的按钮」—— 按钮按需出现，页面本身要在。
        // 藏起来的话，队列空了之后再想进来看看「是不是都下完了」就没有入口。
        // 数目只在真有时才显示（SideItem 对 count <= 0 本来就不画）。
        SideItem(Icons.Download, "正在下载", vm.route is Route.Downloading, count = vm.downloading) {
            vm.go(Route.Downloading); onPick()
        }
        // 「已下载音乐」放在「我的音乐」下 —— 它与「我喜欢的音乐」是同一类东西：
        // 都是「我本机有的歌」。桌面版把它放在这里也是这个理由（m36690 第⑤点）。
        if ("downloads" !in hidden) {
            SideItem(Icons.Download, "已下载音乐", vm.route is Route.Downloads, count = vm.localCount.takeIf { it > 0 }) {
                vm.go(Route.Downloads); onPick()
            }
        }

        if ("own" !in hidden) {
            SideGroup(
                "创建的歌单",
                action = {
                    // 「新建歌单」入口。桌面版挂在「创建的歌单」这一组的标题行上，
                    // 侧栏要滚到很下面才看得见歌单，所以按钮跟着组标题走比放在最底部好找。
                    SideGroupAction(Icons.Add, { showCreate = true }, "新建歌单")
                },
                folded = "own" in vm.sideFolded,
                onToggleFold = { vm.toggleSideGroup("own") },
            )
            val mine = vm.playlists.filter { !it.isLiked && !it.subscribed }
            // 折叠时整组行都不渲染（不是高度为 0 的占位）——
            // LazyColumn 里留一个空 item 会在滚动时露出一条缝。
            if ("own" !in vm.sideFolded) {
                for (p in mine) {
                    SideItem(
                        Icons.Album,
                        p.name,
                        vm.route is Route.Playlist && (vm.route as Route.Playlist).id == p.id,
                        count = p.trackCount,
                        cover = if (vm.sideCover) (vm.sideCovers[p.id] ?: p.cover) else "",
                        onLongClick = { menuFor = p },
                    ) {
                        vm.go(Route.Playlist(p.id, p.name)); onPick()
                    }
                }
            }
        }
        if ("sub" !in hidden) {
            SideGroup(
                "收藏的歌单",
                folded = "sub" in vm.sideFolded,
                onToggleFold = { vm.toggleSideGroup("sub") },
            )
            val subs = vm.playlists.filter { !it.isLiked && it.subscribed }
            if ("sub" !in vm.sideFolded) {
                for (p in subs) {
                    SideItem(
                        Icons.Album,
                        p.name,
                        vm.route is Route.Playlist && (vm.route as Route.Playlist).id == p.id,
                        count = p.trackCount,
                        cover = if (vm.sideCover) (vm.sideCovers[p.id] ?: p.cover) else "",
                        onLongClick = { menuFor = p },
                    ) {
                        vm.go(Route.Playlist(p.id, p.name)); onPick()
                    }
                }
            }
        }
        // 用户 m03593 第①点：两组都是空的、而且我们确实是登录状态，那就不是「这个号
        // 真没有歌单」，而是没拉到。给一行能点的重试，别让用户只能靠退出重进。
        val ownEmpty = vm.playlists.none { !it.isLiked && !it.subscribed }
        val subEmpty = vm.playlists.none { !it.isLiked && it.subscribed }
        if ((vm.loggedIn || vm.hasTicket) && ownEmpty && subEmpty) {
            SideItem(Icons.Refresh, "歌单没加载出来 · 点这里重试", false) {
                vm.ensureLibrary(force = true)
            }
        }
        Spacer(Modifier.height(20.dp))
    }

    if (showCreate) {
        CreatePlaylistDialog(
            onDismiss = { showCreate = false },
            onConfirm = { name ->
                showCreate = false
                vm.createPlaylist(name)
            },
        )
    }

    // 长按歌单（第⑫点）。自己创建的歌单多两颗能改内容的（改名 / 删除），
    // 收藏来的只能播和进队列 —— 别人的歌单改不了，给了按钮也是白点。
    menuFor?.let { p ->
        val s = skin
        val owned = !p.subscribed
        var renaming by remember(p.id) { mutableStateOf(false) }
        var confirmDelete by remember(p.id) { mutableStateOf(false) }

        if (renaming) {
            EditTextDialog(
                title = "编辑歌单名称",
                initial = p.name,
                onDismiss = { renaming = false },
                onConfirm = { name -> renaming = false; vm.renamePlaylist(p.id, name) },
            )
            return@let
        }
        if (confirmDelete) {
            AlertDialog(
                onDismissRequest = { confirmDelete = false },
                containerColor = s.bg1,
                title = { Text("删除歌单", color = s.text0) },
                // 删除不可撤销，所以不直接执行，先问一句。
                text = { Text("确定删除「${p.name}」？歌单里的歌不会从账号里消失，但这个歌单本身找不回来了。", color = s.text1, fontSize = 13.sp) },
                confirmButton = {
                    TextButton(onClick = { confirmDelete = false; menuFor = null; vm.deletePlaylist(p.id) }) {
                        Text("删除", color = s.accent)
                    }
                },
                dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消", color = s.text2) } },
            )
            return@let
        }

        AlertDialog(
            onDismissRequest = { menuFor = null },
            containerColor = s.bg1,
            title = {
                Text(p.name, color = s.text0, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            },
            text = {
                Column {
                    MenuLine("播放") { menuFor = null; vm.playPlaylist(p.id, p.name) }
                    MenuLine("添加到播放队列") { menuFor = null; vm.appendPlaylistToQueue(p.id, p.name) }
                    if (owned) {
                        MenuSep()
                        MenuLine("编辑名称") { renaming = true }
                        MenuLine("删除歌单") { confirmDelete = true }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { menuFor = null }) { Text("取消", color = s.text2) } },
        )
    }
}

/**
 * 一个「标题 + 单行输入 + 确定」的小对话框。
 *
 * 侧栏的「编辑名称」和以后别的改名场景都用它，免得每处再抄一遍
 * AlertDialog + OutlinedTextField + 非空校验。
 */
@Composable
private fun EditTextDialog(
    title: String,
    initial: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    val s = skin
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = s.bg1,
        title = { Text(title, color = s.text0) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = { if (text.isNotBlank()) onConfirm(text.trim()) }, enabled = text.isNotBlank()) {
                Text("保存", color = if (text.isNotBlank()) s.accent else s.text3)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = s.text2) } },
    )
}

/** 新建歌单。桌面版是一个输入框 + 确定，这里同样只问名字。 */
@Composable
private fun CreatePlaylistDialog(onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    val s = skin
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = s.bg1,
        title = { Text("新建歌单", color = s.text0) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                placeholder = { Text("歌单名", color = s.text3, fontSize = 14.sp) },
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { if (name.isNotBlank()) onConfirm(name.trim()) },
                enabled = name.isNotBlank(),
            ) { Text("创建", color = if (name.isNotBlank()) s.accent else s.text3) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = s.text2) }
        },
    )
}

@Composable
private fun SideGroup(
    text: String,
    action: (@Composable () -> Unit)? = null,
    /**
     * 折叠状态（用户 m08537 第③点）。传 `null` 表示这一组不能折叠 ——
     * 「在线音乐」「我的音乐」这两组本来就只有几行，折叠起来反而多点一次。
     */
    folded: Boolean? = null,
    onToggleFold: (() -> Unit)? = null,
) {
    val s = skin
    Row(
        Modifier
            .fillMaxWidth()
            // 四组标题行必须一样高（用户 m09508 第⑥点）。原来「创建的歌单」那行
            // 被右侧 38dp 的加号按钮撑到 160px，而「在线音乐」只有 67px —— 加号
            // 是 Material 的 IconButton，它把 38dp 的图标盒扩成 48dp 的最小触控区，
            // 于是整行跟着长高。这里把行高钉死，动作位自己缩进这个高度里。
            //
            // 40dp 而不是 24dp（用户 m09508 第⑤点「点了没反应」）：24dp 只有文字
            // 那一小条能点，手指落在标题上方/下方几个像素就整下失效，看着就像
            // 按钮坏了。40dp 与下面 SideItem 的行高（≈39dp）也对得上。
            .height(40.dp)
            .then(
                // 整行可点，不只是那颗小箭头 —— 组标题只有 11sp 高，
                // 让用户去戳一个 12dp 的箭头是在刁难人。
                if (folded != null && onToggleFold != null) {
                    Modifier
                        .clip(RoundedCornerShape(s.radii.baseDp))
                        .clickable { onToggleFold() }
                } else {
                    Modifier
                }
            )
            .padding(start = 16.dp, end = 10.dp, top = 8.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (folded != null) {
            // 箭头：展开时朝下、折叠时朝右。用 rotation 而不是换两个图标 ——
            // 同一颗图标转 90° 的动画比「突然换一张图」更容易看懂发生了什么。
            androidx.compose.material3.Icon(
                Icons.ChevronDown,
                contentDescription = if (folded) "展开$text" else "收起$text",
                tint = skin.text3,
                modifier = Modifier
                    .size(12.dp)
                    .graphicsLayer { rotationZ = if (folded) -90f else 0f },
            )
            Spacer(Modifier.width(4.dp))
        }
        Text(text, color = skin.text3, fontSize = 11.sp, modifier = Modifier.weight(1f))
        // 组标题右侧的动作位：目前只有「创建的歌单」用，挂「新建歌单」的加号。
        // 放在组标题上而不是列表末尾 —— 歌单多了以后列表会滚到很远。
        action?.invoke()
    }
}

/**
 * 组标题右侧的小图标按钮。
 *
 * 不用 [IconButton]：那个组件外层固定 38dp 的圆形触控盒（`Components.kt`），
 * 放在组标题行里会把整行撑高，四组标题就对不齐了（用户 m09508 第⑥点）。
 * 这里自己给 24dp 的盒子，图标 15dp，热区正好等于组标题行高。
 */
@Composable
private fun SideGroupAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
    contentDescription: String? = null,
) {
    Box(
        Modifier
            .size(24.dp)
            .clip(RoundedCornerShape(50))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.material3.Icon(
            icon,
            contentDescription,
            tint = skin.text3,
            modifier = Modifier.size(15.dp),
        )
    }
}

@Composable
private fun SideItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
    active: Boolean,
    count: Int? = null,
    // 歌单行改用「第一首歌的封面」当图标。桌面版就是这么做的：侧栏几十个歌单
    // 全是同一个唱片图标的话，只能靠读名字区分；封面有图可认，一眼就找得到。
    cover: String = "",
    /**
     * 长按（第⑫点）：歌单行弹更多信息，其余行不给。
     *
     * 必须排在 [onClick] 前面 —— 九个调用点都是尾随 lambda 形式的 `{ ... }`，
     * 那个 lambda 永远绑到最后一个参数上；把 onLongClick 放最后会让所有
     * 点击都变成「长按」。
     */
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val s = skin
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 1.dp)
            .clip(RoundedCornerShape(s.radii.baseDp))
            .background(if (active && s.style.marker == SkinStyle.Marker.Fill) s.accentSoft else androidx.compose.ui.graphics.Color.Transparent)
            // 瑞士风与街机风的选中态是「左侧一道杠 + 底色去掉」，
            // 不是整块浅强调底。用 drawBehind 画，不加 border-left ——
            // 条目高度固定，加边框会把各项之间的 1dp 间距吃掉。
            .drawBehind {
                if (active && s.style.marker == SkinStyle.Marker.Bar) {
                    val w = s.style.markerWidth.dp.toPx()
                    drawRect(
                        color = if (s.id == "arcade") s.text0 else s.accent,
                        size = androidx.compose.ui.geometry.Size(w, size.height),
                    )
                }
            }
            // combinedClickable 而不是 clickable：长按要能弹菜单。没有 onLongClick
            // 的行（每日推荐、我喜欢的音乐…）仍然只有点击 —— 长按它们会走
            // 系统默认（无动作），不会误弹一个空菜单。
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (cover.isNotEmpty()) {
            Cover(cover, 17.dp, s.radii.baseDp.coerceAtMost(4.dp))
        } else {
            androidx.compose.material3.Icon(icon, null, tint = if (active) s.accent else s.text2, modifier = Modifier.size(17.dp))
        }
        Spacer(Modifier.width(11.dp))
        Text(
            text,
            color = if (active) s.accent else s.text0,
            fontSize = 13.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (count != null && count > 0) {
            Text(count.toString(), color = s.text3, fontSize = 11.sp)
        }
    }
}

// ------------------------------------------------------------------ 迷你播放条

@Composable
fun MiniPlayer(vm: AppViewModel) {
    val song = vm.player.currentSong ?: return
    val s = skin
    val dur = vm.player.durationMs.coerceAtLeast(1)
    val pct = (vm.player.positionMs.toFloat() / dur).coerceIn(0f, 1f)

    Column(
        Modifier
            .fillMaxWidth()
            .background(s.bg1)
            // 点迷你条进「正在播放」整页。原来这里跳的是设置页 —— 那只是当时
            // 没有播放页时的临时落脚点，用户点了想看的显然不是设置。
            .clickable { vm.go(Route.NowPlaying) },
    ) {
        // 顶边那道色带（瑞士风 2px 红 / 街机风 3px 墨黑）。它压在最上面、
        // 进度线跟在它下面：色带是「这一款皮肤的身份」，位置固定不动，
        // 进度线则是会跑的东西，让身份先占位。
        val stripe = s.style.stripe
        if (stripe > 0) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(stripe.dp)
                    .background(s.style.stripeColor ?: s.accent),
            )
        }
        // 顶部一条 2px 的进度线，与桌面版底栏的进度条呼应
        Box(Modifier.fillMaxWidth().height(2.dp).background(s.bg3)) {
            Box(Modifier.fillMaxWidth(pct).height(2.dp).background(s.accent))
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Cover(song.cover, 42.dp, s.radii.baseDp.coerceAtMost(8.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(song.name, color = s.text0, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(2.dp))
                Text(song.artistText, color = s.text3, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(Icons.Previous, s.text1, { vm.previous() })
            IconButton(
                if (vm.player.isPlaying) Icons.Pause else Icons.Play,
                s.accent,
                { vm.toggle() },
                size = 28.dp,
            )
            IconButton(Icons.Next, s.text1, { vm.next() })
            // 第⑥点：这里原来画着队列图标、接的却是 vm.cycleRepeat() —— 点「队列」
            // 变成了切循环模式，难怪用户说队列打不开。现在真的打开队列页；
            // 循环模式在队列页页头和「正在播放」页底部都有入口。
            IconButton(Icons.Queue, s.text1, { vm.go(Route.Queue) })
        }
    }
}

// ------------------------------------------------------------------ 登录

/**
 * 登录页。
 *
 * 只做手机号 + 密码与手机号 + 验证码两种 —— **没做扫码登录**：
 * 那需要在客户端生成并渲染二维码，而这次构建是离线环境，加不进 zxing 之类的
 * 二维码库，自己手写一个 QR 编码器又不值得（几百行只为登录一次）。
 * 接口层 `Endpoints.qrCreate()/qrPoll()` 是齐的，等能联网拉依赖时补上界面即可。
 */
@Composable
fun LoginScreen(vm: AppViewModel) {
    // 输入框用 TextFieldValue 而不是 String 存：String 版本在 `onValueChange` 里过滤
    // 掉非法字符时，Compose 看到「值没变」就把光标重新锚到文末 —— 于是在手机号框里
    // 敲一个字母，光标会跳到最右边，接着打的数字就跑到末尾去了（m44989 第②点）。
    // 这里自己算 selection，光标不动。
    var phone by remember { mutableStateOf(TextFieldValue("")) }
    var pwd by remember { mutableStateOf("") }
    // 三条登录方式（用户 m02512 定死，顺序不能变）：
    //   "web"    —— 验证码登录：后台跑网易云官方登录页，发码走 `dl.reg.163.com` 的
    //               URS 组件（`/dl/dlzc/yd/*`），服务端给的是 **6 位**验证码；
    //   "backup" —— 备用通道：应用内自己发码（`/weapi/sms/captcha/sent`），**4 位**，
    //               额度小、需要本机最近在浏览器或官方 APP 里登录过一次；
    //   "pwd"    —— 密码登录。
    // 默认落在验证码登录 —— 和桌面端登录弹窗一致。
    var mode by remember { mutableStateOf("web") }
    var captcha by remember { mutableStateOf(TextFieldValue("")) }
    var cooldown by remember { mutableStateOf(0) }
    // 官方网页驱动（验证码登录）的运行时状态。
    var webReady by remember { mutableStateOf(false) }
    var webCooldown by remember { mutableStateOf(0) }
    // 滑块（易盾人机验证）出现时把真页面亮出来盖住整屏，让用户自己拖。
    var webPageVisible by remember { mutableStateOf(false) }
    // 风控没直接发码、把官方表单换成了「自己发短信验证」那一屏。
    // 那一屏没有验证码框（实测只有 `#phoneipt`），码不会到，必须让用户照页面提示发短信。
    var webFallback by remember { mutableStateOf(false) }
    // 登录成功过一次就停掉 cookie 轮询，免得关页面前还在跑。
    var webFinished by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var localErr by remember { mutableStateOf<String?>(null) }
    // 第⑥点：-462 安全验证门。`verify` 非空就弹安全验证，`qr` 是换回来的
    // 二维码 / H5 验证链接，`qrCode` 用来轮询「验证完成没有」。
    var verify by remember { mutableStateOf<RiskVerify?>(null) }
    var qr by remember { mutableStateOf<RiskQr?>(null) }
    // 「刷新二维码」的重试计数器。
    //
    // 原来刷新按钮只把 qr/qrImage/qrErr 置空，而拉二维码的 `LaunchedEffect(verify)`
    // 只以 `verify` 为 key —— `verify` 没变，effect 就不会重跑，按钮等于什么也没干
    // （用户 m45394：点了刷新，二维码依旧不出来）。加一个独立的计数器做 key，
    // 点一次就 +1，effect 必然重跑。
    var qrAttempt by remember { mutableStateOf(0) }
    var qrImage by remember { mutableStateOf<ImageBitmap?>(null) }
    var qrBusy by remember { mutableStateOf(false) }
    var qrErr by remember { mutableStateOf<String?>(null) }
    // 应用内打开验证页的地址。非空就叠一层 WebView 弹窗。
    //
    // 为什么不用 startActivity 甩给系统浏览器：部分 ROM 与模拟器会把这条隐式 Intent
    // 拦成 INTENT_FAILED（logcat: `Transition from INTENT_STARTED to INTENT_FAILED`），
    // 用户点了毫无反应，还以为按钮坏了。WebView 在进程内，不受包可见性/默认浏览器
    // 解析影响，点了一定能打开（m45394）。
    var webUrl by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    // 页面预热（下面那个 LaunchedEffect）和用户点「获取验证码」会同时想 ensureForm，
    // 早先两边各跑一遍：一次要遍历 frame + 点三步，两份叠在一起就是十几秒白等。
    // 用一把锁把「走表单」这件事串起来，谁先拿到谁干活，后来的直接读结果。
    val webEnsureLock = remember { Mutex() }

    // 「验证码登录」那一路的后台准备：确保官方页面已经走到「手机号登录」表单。
    // 页面是登录页一显示就开始加载的（下面的 AndroidView），所以正常情况这里直接过。
    val webEnsure: suspend () -> Boolean = {
        if (!webReady) {
            // 先问一句「表单是不是已经在了」——**抢锁之前**问。
            //
            // 预热带锁跑 `ensureForm(20000)` 时，用户很可能已经打完手机号在点
            // 「获取验证码」了。早先这里第一件事就是抢锁，抢不到就一直等到预热收工
            // （最坏 20 秒），于是明明表单早就能用了，用户还是在干等。
            // 现在先花几百毫秒广播一次 probe：表单在就立刻返回，完全不碰锁。
            val quick = runCatching { WebDrive.quickProbe() }.getOrNull()
            if (quick?.let { it.optBoolean("hasPhone") || it.optBoolean("hasCode") } == true) {
                webReady = true
            }
        }
        if (!webReady) {
            // 预热那边最坏要二十来秒（和这里共用同一把锁）。用户点了「获取验证码」时，
            // 最正确的做法是**等它把活干完**，而不是自己去抢一把抢不到的锁。
            // 早先只等 4 秒，拿不到锁就自己跑 `ensureForm(3000)` —— 三秒必然失败，
            // 于是界面直接跳到「代填没成功」，用户看到的就是「发送中很久 / 还没准备好」。
            //
            // 但「等锁」这个动作本身是盲等：预热其实一直在往前推（点模式 → 勾条款 →
            // 点手机号 → URS 建 frame），用户却只能干看着「发送中…」。实测（android-34 /
            // WebView 113）冷启动这一等要 8~16 秒，正是 m10336 说的「超过 5 秒」。
            // 现在改成**边等边问**：每 250ms 广播一次 quickProbe（几百毫秒内必回），
            // 预热一成功或者表单一出现就立刻返回，不用等预热把剩下的活干完。
            // 锁一被放掉还没成功，说明预热失败了 —— 这时才自己去抢锁重做一遍。
            val deadline = System.currentTimeMillis() + 22000
            while (!webReady && System.currentTimeMillis() < deadline && webEnsureLock.isLocked) {
                val q = runCatching { WebDrive.quickProbe() }.getOrNull()
                if (q?.let { it.optBoolean("hasPhone") || it.optBoolean("hasCode") } == true) {
                    webReady = true
                    break
                }
                delay(250)
            }
        }
        if (!webReady) {
            val got = withTimeoutOrNull(22000) {
                webEnsureLock.lock()
                true
            } ?: false
            if (got) {
                try {
                    // 进锁后再判一次：等锁的时候可能已经被预热那边做好了。
                    if (!webReady) {
                        // 预算要给够：登录页要等外壳 → 点「选择其他登录模式」 → 勾条款 →
                        // 点「手机号登录/注册」 → 等 URS 表单 frame 建起来，手机上 8~15 秒很常见。
                        // 早先只给 8 秒，于是经常在这里判失败、去 reload 重头再来一遍，
                        // 用户看到的就是「官方登录页还没准备好，请稍等一下再点」（m06576④）。
                        var r = runCatching { WebDrive.ensureForm(20000) }.getOrNull()
                        if (r?.optBoolean("ok") != true) {
                            // 还没好才重载：重载会把已经点出来的表单全丢掉，能用就别用。
                            runCatching { WebDrive.reload() }
                            delay(1200)
                            r = runCatching { WebDrive.ensureForm(18000) }.getOrNull()
                        }
                        webReady = r?.optBoolean("ok") == true
                    }
                } finally {
                    webEnsureLock.unlock()
                }
            } else {
                // 锁等了 22 秒还没拿到（预热那边卡死了）：只剩一次短探测的机会。
                webReady = runCatching { WebDrive.probe() }
                    .getOrNull()?.let { it.optBoolean("hasPhone") || it.optBoolean("hasCode") } == true
            }
        }
        webReady
    }

    // 「验证码登录」发码：填号 → 点官方页面的「获取验证码」。
    // 服务端给的是 6 位码（走 `dl.reg.163.com` 的 URS 组件，不是我们的 `/weapi`）。
    val webSend: suspend () -> Unit = {
        busy = true
        localErr = null
        webFallback = false
        try {
            val p = phone.text.trim()
            when {
                !Regex("^1\\d{10}$").matches(p) -> localErr = "请先填 11 位手机号"
                !WebDrive.bridgeSupported -> {
                    // 老 WebView 装不了跨域桥：代填不了，但官方页面本身能用。
                    // 把页面亮出来，用户自己点「获取验证码」，拿到的仍是 6 位码。
                    webPageVisible = true
                    vm.notify("请在官方页面上填手机号并点「获取验证码」")
                }
                !webEnsure() -> {
                    // 代填这条路走不通（桥没接上 / 页面结构变了）时**不能把人挡在门外**：
                    // 直接把官方页面亮出来，用户自己在上面填号、点「获取验证码」，
                    // 拿到的同样是 6 位码，登录成功由下面的 cookie 轮询收口。
                    // 早先这里只报一句「官方登录页还没准备好，请稍等一下再点」，
                    // 用户就一直卡在这句话上（m06576 第④点）。
                    webPageVisible = true
                    vm.notify("代填没成功，请直接在官方页面上填手机号并点「获取验证码」")
                }
                !WebDrive.fillPhone(p) -> localErr = "手机号没能填进官方页面，请重试"
                else -> {
                    val r = WebDrive.sendCode()
                    val box = r.optJSONObject("captcha")
                    if (box != null && box.optInt("w") > 0) {
                        // 要人机验证：把官方页面亮出来，用户自己在上面拖滑块。
                        webPageVisible = true
                    } else if (r.optBoolean("fallback")) {
                        // 风控没直接发码，把页面换成了「自己发短信验证」那一屏：
                        // 码不会到，必须亮出官方页面并说清楚，否则用户会一直等。
                        webFallback = true
                        webPageVisible = true
                        vm.notify("官方要求你自己发短信验证，请按页面提示操作")
                    } else if (r.optBoolean("ok")) {
                        webCooldown = 60
                        vm.notify("验证码已发送")
                        // 主流程 1 秒内就返回了（用户 m10336）。滑块或「自己发短信」那一屏
                        // 有可能晚一两秒才渲染出来，交给后台盯一会儿，别让用户以为码已到。
                        scope.launch {
                            val late = runCatching { WebDrive.watchState(20) }.getOrNull() ?: return@launch
                            val b = late.optJSONObject("captcha")
                            if (b != null && b.optInt("w") > 0) {
                                webPageVisible = true
                            } else if (late.optBoolean("smsFallback")) {
                                webFallback = true
                                webPageVisible = true
                                vm.notify("官方要求你自己发短信验证，请按页面提示操作")
                            }
                        }
                    } else {
                        localErr = "发送没成功，请再点一次"
                    }
                }
            }
        } catch (e: Exception) {
            localErr = vm.explain(e)
        }
        busy = false
    }

    // 「验证码登录」提交：填码 → 点官方页面的「登录」。票据由页面自己换回来，
    // 下面那个 cookie 轮询看到 `MUSIC_U` 就完成登录。
    val webLogin: suspend () -> Unit = {
        busy = true
        localErr = null
        try {
            val c = captcha.text.trim()
            when {
                c.length < 4 -> localErr = "请填收到的验证码"
                !WebDrive.bridgeSupported -> {
                    // 同上：代填不了，把官方页面亮出来让用户自己填码登录。
                    webPageVisible = true
                    vm.notify("请在官方页面上填验证码并点「登录」")
                }
                !webEnsure() -> {
                    // 与发码同理：代填不成也要能登。亮出官方页面，
                    // 用户在里面填码点「登录」，成功由 cookie 轮询收口。
                    webPageVisible = true
                    vm.notify("代填没成功，请直接在官方页面上填验证码并点「登录」")
                }
                !WebDrive.fillCode(c) -> {
                    // 填不进去有两种情况，不能一律报「请重试」：
                    //   ① 页面被风控切到了「自己发短信验证」那一屏 —— 那一屏根本没有验证码框
                    //      （实测只有 `#phoneipt`），用户得照页面提示发短信再点「我已发送，登录」；
                    //   ② 真的找不到框（页面结构变了）。
                    // 两种都该把官方页面亮出来，让用户看得见、点得着（用户 m08938 报的就是这个）。
                    val st = runCatching { WebDrive.probe() }.getOrNull()
                    webPageVisible = true
                    if (st?.optBoolean("smsFallback") == true) {
                        webFallback = true
                        vm.notify("官方要求你自己发短信验证，请按页面提示操作")
                    } else {
                        localErr = "验证码没能填进官方页面，请重试"
                    }
                }
                else -> {
                    val r = WebDrive.login()
                    val box = r.optJSONObject("captcha")
                    if (box != null && box.optInt("w") > 0) {
                        webPageVisible = true
                    } else {
                        // `login()` 已经把点完之后那一眼的正文带回来了（`text`），
                        // 这里不再单独 probe 一次 —— 早先那次 probe 又是几百毫秒到两秒。
                        val t = r.optString("text")
                        when {
                            // URS 表单自己的校验文案是「请输入正确的短信验证码」——实测点「登录」
                            // 之后表单正文就从 `+86获取验证码登录` 变成
                            // `+86 获取验证码 请输入正确的短信验证码 登录`。早先只认「验证码错误」，
                            // 于是码填错时界面什么都不说，用户以为按钮没反应。
                            Regex("请输入正确的短信验证码|验证码错误|验证码不正确|验证码已失效|验证码有误").containsMatchIn(t) ->
                                localErr = "验证码不对，请重新输入"
                            Regex("操作频繁|稍后再试").containsMatchIn(t) ->
                                localErr = "操作频繁，稍后再试"
                            else -> {
                                vm.notify("已提交，正在确认登录态…")
                                // 主流程只看了 600ms（用户 m10336 要求 1 秒内响应）。
                                // 滑块有可能晚一两秒才挂上来，交给后台盯 —— 否则会出现
                                // 「界面说已提交、其实卡在滑块上，用户一直等登录态」。
                                scope.launch {
                                    val late = runCatching { WebDrive.watchState(15) }.getOrNull()
                                        ?: return@launch
                                    if (late.optBoolean("smsFallback")) webFallback = true
                                    webPageVisible = true
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            localErr = vm.explain(e)
        }
        busy = false
    }

    // 一次登录尝试。抽成函数是因为**安全验证完成后要自动重试同一次登录** —— 
    // 验证只解开了服务端那道门，登录本身还得再发一次。
    val doLogin: suspend () -> Unit = {
        if (mode == "web") {
            // 验证码登录走官方页面驱动，不碰我们自己的登录接口。
            webLogin()
        } else {
            busy = true
            localErr = null
            try {
                val r = if (mode == "pwd") {
                    Endpoints.loginPhone(phone.text, pwd)
                } else {
                    // 备用通道：应用内发码 + 应用内登录（4 位那条老路）。
                    Endpoints.loginCaptcha(phone.text, captcha.text)
                }
                // 用户 m48311 第②点：必须**手里真拿到票据**才算登录成功。
                // 只看 `code == 200` 会踩到 `/sms/captcha/verify` 那种「码对但没发
                // MUSIC_U」的响应 —— 界面提示登录成功，主页却还是未登录。
                if (r.ok && CookieJar.isLoggedIn) {
                    vm.onLoginSuccess(Endpoints.exportCookie())
                } else if (r.ok) {
                    localErr = "这次没拿到登录票据（服务端风控），请再点一次登录，或改用密码登录"
                } else if (r.verify != null) {
                    // 门开了：不再丢一句没处下手的错误，直接把验证流程摆出来。
                    verify = r.verify
                } else {
                    localErr = r.hint
                }
            } catch (e: Exception) {
                localErr = vm.explain(e)
            }
            busy = false
        }
    }

    // 发短信验证码。走 [Endpoints.sendCaptcha]：它内部先让页面上那个隐藏 WebView
    // 在 music.163.com 的会话里发（这样服务端给的是网页同款的 6 位码），WebView
    // 没挂上 / 没起来时才回落到原生请求 —— 用户只管点一下「获取验证码」。
    val sendCode: suspend () -> Unit = {
        busy = true
        localErr = null
        try {
            val r = Endpoints.sendCaptcha(phone.text)
            if (r.err == null) {
                cooldown = 60
                vm.notify(if (r.via == "web") "验证码已通过网页通道发出，收到几位就填几位" else "验证码已发送")
            } else {
                localErr = r.err
                if (r.coolDownMs > 0) cooldown = (r.coolDownMs / 1000).toInt()
            }
        } catch (e: Exception) {
            localErr = vm.explain(e)
        }
        busy = false
    }

    // 重发倒计时。
    LaunchedEffect(cooldown) {
        if (cooldown <= 0) return@LaunchedEffect
        kotlinx.coroutines.delay(1000)
        cooldown -= 1
    }

    // 「验证码登录」那条通道自己的重发倒计时。
    LaunchedEffect(webCooldown) {
        if (webCooldown <= 0) return@LaunchedEffect
        kotlinx.coroutines.delay(1000)
        webCooldown -= 1
    }

    // 官方页面准备好之后才允许发码/登录；页面是登录页一出现就开始加载的。
    LaunchedEffect(Unit) {
        if (!WebDrive.bridgeSupported) {
            // 老 WebView 装不了跨域桥：这条路在设备上跑不了，只能靠「备用通道」。
            // 不弹页面、不报错，用户点「获取验证码」时会给一句提示。
            return@LaunchedEffect
        }
        // 和 webEnsure 共用同一把锁：用户在这期间点「获取验证码」，会等这一次做完
        // 而不是另起一遍（早先两边并发，各自遍历 frame，最坏要十几秒）。
        webEnsureLock.withLock {
            if (!webReady) {
                webReady = runCatching { WebDrive.ensureForm(20000) }
                    .getOrNull()?.optBoolean("ok") == true
            }
        }
    }

    // 登录态轮询：官方页面自己拿到 MUSIC_U 就说明登录成功，和原生登录完全等价。
    //
    // 前 12 秒用 350ms 的快拍：用户点完「登录」时最在意的就是这一下，
    // 早先固定 1200ms 一拍，运气不好要多等一整秒才跳到主页（用户 m10336）。
    // 之后退到 1200ms —— 拖太久没拿到票据通常是码不对，不必一直高频问。
    LaunchedEffect(Unit) {
        var fast = 0
        while (!webFinished) {
            delay(if (fast < 34) 350L else 1200L)
            fast += 1
            val c = runCatching { WebDrive.cookieHeader() }.getOrNull().orEmpty()
            if (c.contains("MUSIC_U=")) {
                webFinished = true
                runCatching { CookieManager.getInstance().flush() }
                vm.onLoginSuccess(c)
                return@LaunchedEffect
            }
        }
    }

    // 登录页通过 AndroidView.onRelease 释放它自己的 WebView。

    // 把官方登录卡片滚进视野：只在「刚亮出页面」时做一次。
    //
    // 早先写在 AndroidView 的 update 里，每次重组都会跑 —— 用户在页面上滚动、
    // 或者弹窗自己调整布局，都会被硬拽回去，看着像「点了没反应」。
    LaunchedEffect(webPageVisible) {
        if (!webPageVisible) return@LaunchedEffect
        delay(600)
        runCatching { WebDrive.focusLoginForm() }
    }

    // 拿到 -462 的参数后换一张二维码（+ 一条手机上可以直接打开的 H5 验证链接）。
    LaunchedEffect(verify, qrAttempt) {
        val v = verify ?: return@LaunchedEffect
        // 不再用 `if (qr != null) return` 提前退出：这个 effect 现在由 verify 和
        // qrAttempt 共同驱动，重跑就意味着「要么换了验证参数、要么用户点了刷新」，
        // 两种情况都应该重新拉一次。
        qrBusy = true
        qrErr = null
        qr = null
        qrImage = null
        val r = runCatching { Endpoints.riskQr(v) }.getOrNull()
        if (r == null || !r.ok) {
            qrErr = r?.message?.takeIf { it.isNotBlank() } ?: "二维码获取失败，请点「刷新」重试"
            qrBusy = false
            return@LaunchedEffect
        }
        qr = r
        // 二维码图片在网易云 CDN 上、带防盗链，所以走我们自己的 client 取字节，
        // 而不是让 Coil 裸取（会 403）。
        qrImage = runCatching {
            Endpoints.imageBytes(r.imageUrl)?.let { b -> BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap() }
        }.getOrNull()
        // 图片没取到（CDN 挂防盗链 / 明文 http 被拦 / 返回的不是图）不代表这条路断了：
        // 以前 qrImage 为空、qrErr 也为空，二维码那块就是一片空白 —— 用户看到的就是
        // 「加载不出二维码」。这里把话说清楚，并指出下面的「用本机浏览器打开验证页」。
        if (qrImage == null) {
            qrErr = if (r.verifyUrl.isNotBlank()) {
                "二维码图片没取到，点下面的「用本机浏览器打开验证页」也能完成验证"
            } else {
                "二维码图片没取到，点「刷新二维码」再试一次"
            }
        }
        qrBusy = false
    }

    // 轮询验证结果：status >= 2 表示验证完成，自动重试登录。
    LaunchedEffect(qr?.qrCode) {
        val code = qr?.qrCode ?: return@LaunchedEffect
        if (code.isEmpty()) return@LaunchedEffect
        while (true) {
            delay(2500)
            val st = runCatching { Endpoints.riskQrStatus(code) }.getOrNull() ?: continue
            if (st.done) {
                verify = null
                qr = null
                qrImage = null
                vm.notify("安全验证已完成，正在重新登录")
                doLogin()
                return@LaunchedEffect
            }
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(skin.bg0, skin.bg1))),
        contentAlignment = Alignment.Center,
    ) {
        // 隐藏的网页会话（1dp，不可见）—— 只服务「备用通道」。
        //
        // 那条路仍然是我们自己发码（`/weapi/sms/captcha/sent`），但只有在
        // music.163.com 的真实会话里发才不容易被 406；指纹 cookie（`sDeviceId`
        // / `ntes_utid` / `WM_NI`）只有真 WebView 跑页面才会生成（见 `api/WebBridge.kt`）。
        AndroidView(
            factory = { c -> WebBridge.create(c) },
            onRelease = { wv -> WebBridge.detach(wv) },
            // 贴左上角、1dp 大小：不给它对齐会造成布局参与居中排版。
            modifier = Modifier
                .size(1.dp)
                .align(Alignment.TopStart),
        )
        // AndroidView.onRelease 上方负责销毁这个隐藏网页会话。

        // 官方登录页（后台常驻，只有要人机验证时才亮出来）。
        //
        // 为什么必须一直挂着、不能等用到时再建：`WebDrive` 要先把页面加载完、走到
        // 「手机号登录」表单，`ensureForm()` 才可能返回 true；用户点「获取验证码」时
        // 才去建 WebView，那一次点击注定失败（要等十几秒）。
        // 平时 alpha=0 且 `isEnabled=false`：看不见、也吃不到触摸。
        AndroidView(
            factory = { c ->
                WebDrive.create(c).apply {
                    settings.useWideViewPort = true
                    settings.loadWithOverviewMode = true
                    settings.builtInZoomControls = true
                    settings.displayZoomControls = false
                    settings.setSupportZoom(true)
                }
            },
            onRelease = { wv -> WebDrive.detach(wv) },
            update = { wv ->
                wv.isEnabled = webPageVisible
            },
            modifier = Modifier
                .fillMaxSize()
                // 顶部说明条是盖在页面上的（见下面 `webPageVisible` 那段），
                // 不给页面留出这块高度，卡片就会被说明条压住一半。
                .padding(top = if (webPageVisible) 76.dp else 0.dp)
                .alpha(if (webPageVisible) 1f else 0f),
        )

        // 表单层：要人机验证时整层撤掉，把位置让给上面的官方页面
        // （不只是隐藏 —— 隐藏的输入框还会抢触摸）。
        if (!webPageVisible) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
            Text("网易云音乐 Lite", color = skin.accent, fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text("登录后同步你的歌单与收藏", color = skin.text3, fontSize = 12.5.sp)
            Spacer(Modifier.height(18.dp))

            // 用户 m02512：三条登录方式，顺序定死 ——
            // 「验证码登录」（官方 6 位通道，默认）/「备用通道」（应用内 4 位）/
            // 「密码登录」。页签上面不再放任何入口按钮和说明文字。
            //
            // 用户 m48311 第③点：登录方式放在手机号上面一栏 —— 先选方式，再填号，
            // 顺序跟用户心里的顺序一致（三条路的手机号是同一个框，切方式不会清空）。
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(skin.bg1)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf("web" to "验证码登录", "backup" to "备用通道", "pwd" to "密码登录")
                    .forEach { (key, label) ->
                        val on = mode == key
                        Box(
                            Modifier
                                .weight(1f)
                                .height(32.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (on) skin.bg3 else Color.Transparent)
                                .clickable(enabled = !busy) {
                                    if (mode != key) {
                                        mode = key
                                        localErr = null
                                        // 从官方页面那一屏切回来时，先把它收起来。
                                        webPageVisible = false
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                label,
                                color = if (on) skin.text0 else skin.text2,
                                fontSize = 12.5.sp,
                                fontWeight = if (on) FontWeight.Medium else FontWeight.Normal,
                            )
                        }
                    }
            }
            Spacer(Modifier.height(10.dp))

            OutlinedTextField(
                value = phone,
                onValueChange = { phone = keepDigits(it, 11) },
                singleLine = true,
                // 手机号两个页签共用：原来两个页签各有一个手机号框，用户输入时还会
                // 像点开新页面一样「闪」一下 —— 现在只有一个，切换模式不再动它。
                label = { Text("手机号") },
                // 数字键盘：既省得用户切键盘，也让「敲字母」这件事少发生一点。
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))

            when (mode) {
                "pwd" -> {
                    OutlinedTextField(
                        value = pwd,
                        onValueChange = { pwd = it },
                        singleLine = true,
                        label = { Text("密码") },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                else -> {
                    // 用户 m48311 第③点：获取验证码按钮要和输入框对齐。
                    // OutlinedTextField 带 label 时实测比 56dp 略高，所以按钮不能只靠
                    // 固定高度硬撑 —— 让整行按垂直居中排，两边看起来就在一条线上。
                    val isWeb = mode == "web"
                    val cd = if (isWeb) webCooldown else cooldown
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = captcha,
                            // 6 位通道给 6 位、4 位通道给 4 位，别把长度卡死；
                            // 上限 8 位防极端情况。
                            onValueChange = { captcha = keepDigits(it, 8) },
                            singleLine = true,
                            label = { Text("短信验证码") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            Modifier
                                .width(96.dp)
                                .height(56.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (busy || cd > 0) skin.bg3 else skin.accent)
                                .clickable(enabled = !busy && cd == 0) {
                                    localErr = null
                                    scope.launch { if (isWeb) webSend() else sendCode() }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                when {
                                    cd > 0 -> "${cd}s 后重发"
                                    busy && isWeb -> "发送中…"
                                    else -> "获取验证码"
                                },
                                color = if (busy || cd > 0) skin.text3 else skin.onAccent,
                                fontSize = 12.5.sp,
                            )
                        }
                    }
                    // 用户 m02512：只有「备用通道」下面留一行说明，其余方式一律不加提示文字。
                    if (!isWeb) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "该登录方式需要本机最近在浏览器或官方APP中登录过一次",
                            color = skin.text3,
                            fontSize = 11.5.sp,
                        )
                    }
                }
            }

            localErr?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, color = skin.accentHi, fontSize = 12.sp)
            }

            Spacer(Modifier.height(20.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(if (busy) skin.bg3 else skin.accent)
                    .clickable(enabled = !busy) {
                        scope.launch { doLogin() }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(if (busy) "登录中…" else "登录", color = skin.onAccent, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }

            Spacer(Modifier.height(14.dp))
            // 用户 m47944：登录页只留「密码登录 / 验证码登录」两条路，所以这里不再放
            // 网页版登录入口 —— 发码本身就打网页端那条接口（见 Endpoints.sendCaptcha）。
            Spacer(Modifier.height(2.dp))
            Text(
                "也可以先跳过，游客状态下每日推荐和搜索都能用。",
                color = skin.text3,
                fontSize = 11.5.sp,
                modifier = Modifier
                    .clickable { vm.go(Route.Daily) }
                    .padding(8.dp),
            )
            }
        }

        // 官方页面盖住整屏时的说明条 + 出口。
        //
        // 两种场景共用这一层：
        //   1) 桥可用、但网易云要人机验证 —— 用户只需拖滑块；
        //   2) 系统 WebView 太旧（装不了跨域桥）—— 用户要自己在页面上填手机号、
        //      点「获取验证码」、再填码点「登录」。这一步照样走 6 位通道，
        //      登录态由下面的 cookie 轮询自动收。
        // 为什么盖在最上面：滑块/按钮可能被顶到视口外，用户做完得有个明确的
        // 「收起」动作，否则会以为卡在验证页里出不来。
        if (webPageVisible) {
            val manual = !WebDrive.bridgeSupported
            Column(
                Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .background(skin.bg1)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(
                    when {
                        manual -> "这台设备的 WebView 版本偏旧，代填不了。下面是网易云官方登录页，直接在上面填手机号、点「获取验证码」、再填码点「登录」就行，拿到的同样是 6 位验证码。"
                        webFallback -> "网易云这次没直接发短信，要你自己发一条「手机登录」到 1069 0163 331，发完点页面上的「我已发送，登录」即可。"
                        else -> "网易云要确认是你本人操作，把下面的滑块拖完即可。"
                    },
                    color = skin.text1,
                    fontSize = 13.sp,
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(38.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(skin.accent)
                            .clickable { webPageVisible = false },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(if (manual || webFallback) "收起页面" else "我已完成验证", color = skin.onAccent, fontSize = 13.sp)
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .height(38.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(skin.bg3)
                            .clickable {
                                webPageVisible = false
                                if (manual) runCatching { WebDrive.reload() }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(if (manual) "页面没反应，重载" else "收起验证页", color = skin.text2, fontSize = 13.sp)
                    }
                }
            }
        }

        // 第⑥点：安全验证弹窗。
        // 网易云对「新设备 + 短信验证码」登录会回 -462，要求先把账号级验证过掉；
        // 桌面端早就会对关注这类动作弹二维码（`electron/api/endpoints.js` 的
        // `riskQr()`），登录这条路原来只丢一句「需要先完成风控验证」，用户根本
        // 不知道该去哪儿验证 —— 这里把二维码 / H5 链接摆出来，验完自动重登。
        verify?.let { v ->
            AlertDialog(
                onDismissRequest = { verify = null; qr = null; qrImage = null },
                title = { Text("需要安全验证", fontWeight = FontWeight.SemiBold) },
                text = {
                    Column {
                        Text(
                            v.blockText.ifBlank {
                                "网易云要求先确认是你本人在登录（换手机、换设备时常见）。用当前这台手机打开验证页，或用另一台设备扫下面的二维码，完成后会自动重新登录。"
                            },
                            color = skin.text2,
                            fontSize = 13.sp,
                        )
                        Spacer(Modifier.height(12.dp))
                        // 二维码优先；取不到码但服务端给了验证页地址时，直接把那个入口
                        // 摆在最显眼的位置 —— 登录场景下账号还没进来，getqrcode 只会回
                        // 301「un login」，二维码这条路本来就通不了（m45394 实测）。
                        val url0 = qr?.verifyUrl?.takeIf { it.isNotBlank() }
                        if (qrImage == null && !qrBusy && url0 != null) {
                            Text(
                                "二维码这次取不到（登录前风控不签发），点下面这行直接用浏览器打开验证页即可完成验证。",
                                color = skin.text2,
                                fontSize = 12.5.sp,
                            )
                            Spacer(Modifier.height(8.dp))
                            // 跳浏览器这条路在部分 ROM / 模拟器上会被拦成 INTENT_FAILED，
                            // 所以点一次做两件事：先复制链接（保底），再试着拉起浏览器。
                            // 复制一定成功，用户随时能粘到任何浏览器里完成验证。
                            Text(
                                "打开安全验证页",
                                color = skin.accent,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .clickable { webUrl = url0 }
                                    .padding(vertical = 8.dp),
                            )
                            Text(
                                "（在应用内打开，不用装浏览器）",
                                color = skin.text3,
                                fontSize = 11.sp,
                            )
                        } else {
                            when {
                                qrBusy -> Text("正在获取二维码…", color = skin.text3, fontSize = 12.5.sp)
                                qrErr != null -> Text(qrErr!!, color = skin.accent, fontSize = 12.5.sp)
                                qrImage != null -> Image(
                                    bitmap = qrImage!!,
                                    contentDescription = "安全验证二维码",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier
                                        .align(Alignment.CenterHorizontally)
                                        .size(180.dp)
                                        .clip(RoundedCornerShape(8.dp)),
                                )
                                // 兜底：三个分支都不命中时别再留一片空白（旧版就是这样，
                                // 表现成「二维码加载不出来」）。
                                else -> Text(
                                    "二维码没准备好，点「刷新二维码」重来一次。",
                                    color = skin.text3,
                                    fontSize = 12.5.sp,
                                )
                            }
                        }
                        // H5 验证链接：二维码取到图时，这条仍然有用（同一台手机上直接点开
                        // 最省事，不用找第二台设备扫码）。图没取到时上面已经给过大按钮，
                        // 这里就不再重复一遍。
                        if (qrImage != null) {
                            qr?.verifyUrl?.takeIf { it.isNotBlank() }?.let { url ->
                                Spacer(Modifier.height(10.dp))
                                Text(
                                    "用本机浏览器打开验证页",
                                    color = skin.accent,
                                    fontSize = 13.sp,
                                    modifier = Modifier
                                        .clickable { webUrl = url }
                                        .padding(vertical = 6.dp),
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "验证只解开门锁，登录还要再发一次；点下面的按钮可以马上重试。",
                            color = skin.text3,
                            fontSize = 11.5.sp,
                        )
                        // 兜不住的兜底：二维码这条路彻底走不通时（参数过期、CDN 图取不到），
                        // 别让用户困在弹窗里 —— 直接给一条改走密码登录的出口。
                        // 密码登录走的是另一个风控分支，通常不会再弹这道门（m45394）。
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "一直取不到二维码？改用密码登录",
                            color = skin.accent,
                            fontSize = 13.sp,
                            modifier = Modifier
                                .clickable {
                                    verify = null
                                    qr = null
                                    qrImage = null
                                    qrErr = null
                                    mode = "pwd"
                                    localErr = "可以改用密码登录，密码登录一般不会再要安全验证"
                                }
                                .padding(vertical = 6.dp),
                        )
                        // 密码也被同一道风控挡住时的最后一条路：切到「验证码登录」
                        // （官方网页那条 6 位通道），登录态等价（m46953 的通道，
                        // m47944 收在这里当兜底）。
                        Text(
                            "或者直接用网页版登录",
                            color = skin.text3,
                            fontSize = 12.5.sp,
                            modifier = Modifier
                                .clickable {
                                    verify = null
                                    qr = null
                                    qrImage = null
                                    qrErr = null
                                    mode = "web"
                                }
                                .padding(vertical = 6.dp),
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { scope.launch { doLogin() } }) { Text("我已完成，重试登录") }
                },
                dismissButton = {
                    TextButton(onClick = {
                        qr = null
                        qrImage = null
                        qrErr = null
                        // 计数器 +1 → 上面的 effect 换 key 重跑，真正重新拉一次二维码
                        // （只清状态是没用的，用户 m45394 点了刷新却毫无反应就是这个原因）。
                        qrAttempt++
                    }) { Text("刷新二维码") }
                },
            )
        }

        // 应用内验证页。盖在最上层，验完点「我已完成」回来重试登录。
        webUrl?.let { url ->
            VerifyWebDialog(
                url = url,
                onClose = { webUrl = null },
                onDone = {
                    webUrl = null
                    scope.launch { doLogin() }
                },
            )
        }
    }
}

/**
 * 应用内安全验证页。
 *
 * 用 WebView 而不是 `startActivity(ACTION_VIEW)`：跨应用跳转在部分 ROM / 模拟器上会被
 * 拦成 `INTENT_FAILED`，用户点一下什么都不发生（m45394）。WebView 在进程内，一定打得开。
 *
 * 这里同时开着 JS、DOM Storage 与 Cookie —— 验证页是个普通 H5，靠这三样跑；
 * 不给 Cookie 的话它自己那套会话建立不起来，页面会一直转圈。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun VerifyWebDialog(url: String, onClose: () -> Unit, onDone: () -> Unit) {
    val ctx = LocalContext.current
    // 页面加载状态：0 加载中 / 1 好了 / 2 失败（附原因）。
    // 老 WebView（模拟器里是 83）打不开 st.music.163.com 时是一整片白，
    // 不给提示用户只会以为「又坏了」。
    var state by remember { mutableStateOf(0) }
    var reason by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf(0) }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.White)) {
            AndroidView(
                factory = { c ->
                    WebView(c).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.databaseEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        // 用移动端 UA：这是给手机浏览器看的 H5，桌面 UA 会拿到另一套
                        // 布局（甚至直接跳桌面站，而桌面站要登录，等于打不开）。
                        settings.userAgentString = settings.userAgentString
                            .replace("; wv", "")
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                // 只记进度，不在这里判成功 —— 100% 也可能是白屏。
                                progress = newProgress
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): Boolean = false

                            override fun onPageFinished(view: WebView?, u: String?) {
                                // 加载完成不等于有内容：老 WebView（模拟器里是 83）碰上
                                // 现代 JS 语法会静默白屏，onReceivedError 也不一定触发。
                                // 所以真去问一句「body 里有几个字」，少于 20 个就当失败。
                                view?.evaluateJavascript(
                                    "(function(){try{return (document.body?document.body.innerText:'').trim().length}catch(e){return -1}})()",
                                ) { raw ->
                                    val n = raw?.trim('"')?.toIntOrNull() ?: -1
                                    if (n >= 20) {
                                        state = 1
                                    } else if (state != 2) {
                                        state = 2
                                        reason = "页面空白（系统 WebView 版本过旧）"
                                    }
                                }
                            }

                            override fun onReceivedError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                error: android.webkit.WebResourceError?,
                            ) {
                                if (request?.isForMainFrame != true) return
                                state = 2
                                reason = error?.description?.toString().orEmpty()
                            }
                        }
                        loadUrl(url)
                    }
                },
                modifier = Modifier.fillMaxSize(),
                onRelease = { wv ->
                    runCatching {
                        wv.stopLoading()
                        (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                        wv.destroy()
                    }
                },
            )

            if (state != 1) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .align(Alignment.Center)
                        .padding(28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (state == 0) {
                        Text("正在打开验证页… $progress%", color = Color(0xFF666666), fontSize = 14.sp)
                    } else {
                        Text(
                            "这个页面在当前系统 WebView 里打不开" + if (reason.isNotBlank()) "（$reason）" else "",
                            color = Color(0xFF333333),
                            fontSize = 14.sp,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "点下面的按钮把链接复制走，粘到手机浏览器里打开就能完成验证。",
                            color = Color(0xFF666666),
                            fontSize = 12.5.sp,
                        )
                        Spacer(Modifier.height(14.dp))
                        Text(
                            "复制验证链接",
                            color = Color.White,
                            fontSize = 14.sp,
                            modifier = Modifier
                                .clickable {
                                    copyText(ctx, url)
                                    runCatching {
                                        android.widget.Toast
                                            .makeText(ctx, "链接已复制", android.widget.Toast.LENGTH_SHORT)
                                            .show()
                                    }
                                }
                                .background(Color(0xFFE23A3A), RoundedCornerShape(16.dp))
                                .padding(horizontal = 18.dp, vertical = 9.dp),
                        )
                    }
                }
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "关闭",
                    color = Color(0xFF333333),
                    fontSize = 14.sp,
                    modifier = Modifier
                        .clickable(onClick = onClose)
                        .background(Color(0x11000000), RoundedCornerShape(14.dp))
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                )
                Text(
                    "我已完成",
                    color = Color.White,
                    fontSize = 14.sp,
                    modifier = Modifier
                        .clickable(onClick = onDone)
                        .background(Color(0xFFE23A3A), RoundedCornerShape(14.dp))
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                )
            }
        }
    }
}

/**
 * 复制一段文本到剪贴板（跨应用跳转被拦时的唯一保底手段）。
 */
private fun copyText(ctx: android.content.Context, text: String) {
    runCatching {
        val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("安全验证链接", text))
    }
}

/**
 * 只保留数字、截到 [max] 位，并把光标放在「过滤之后还该在的位置」。
 *
 * 用 `String` 存输入值时，过滤掉一个非数字字符等于「值没变」，Compose 会把内部的
 * selection 甩到文末 —— 在手机号框里敲一个字母再敲数字，数字就跑到最后去了
 * （m44989 第②点）。所以这里用一个 `TextFieldValue` 走完全程：先数清楚光标左边
 * 还剩几个数字，再把光标放回那个位置。粘贴带 `+86`、空格、连字符的号码也不会乱。
 */
private fun keepDigits(value: TextFieldValue, max: Int): TextFieldValue {
    val raw = value.text
    val kept = StringBuilder()
    var cursor = 0
    raw.forEachIndexed { i, c ->
        if (c.isDigit() && kept.length < max) {
            kept.append(c)
            if (i < value.selection.start) cursor++
        }
    }
    val start = cursor.coerceIn(0, kept.length)
    return TextFieldValue(text = kept.toString(), selection = TextRange(start))
}
