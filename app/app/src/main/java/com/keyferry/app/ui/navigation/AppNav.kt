package com.keyferry.app.ui.navigation

import com.keyferry.app.transport.Transport
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.layout
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.keyferry.app.AppContainer
import com.keyferry.app.R
import com.keyferry.app.transport.BleTransport
import com.keyferry.app.ui.component.GlassPillNav
import com.keyferry.app.ui.component.NavItem
import com.keyferry.app.ui.screen.HomeScreen
import com.keyferry.app.ui.screen.PresetScreen
import com.keyferry.app.ui.screen.SettingsScreen

/** 三页底部药丸导航（连接并入设置、日志并入设置内部）。
 * 不用 Scaffold/TopAppBar：BOM 2024.12.01 的 TopAppBar 仍是 experimental。
 * 标签统一取 strings.xml，不再在代码里硬编码一份中文。 */
@Composable
private fun tabs(): List<NavItem> = listOf(
    NavItem(stringResource(R.string.nav_carry), Icons.Filled.Home),
    NavItem(stringResource(R.string.nav_presets), Icons.Filled.List),
    NavItem(stringResource(R.string.nav_settings), Icons.Filled.Settings),
)

/** 药丸总高度（含自身上下 padding），内容、Snackbar、导航三者共用这一个基准 */
private val PILL_TOTAL = 84.dp

@Composable
fun AppNav(
    permissionsGranted: Boolean,
    onRequestPermissions: () -> Unit,
    reduceMotion: Boolean,
) {
    var tab by remember { mutableIntStateOf(0) }
    // 🔴 连接可用性提到这里（2026-12-12）：自动连接循环在本层，
    //    HomeScreen 只跑一次判定，导致「连上了但首页仍显示未连接」。
    var linkState by remember { mutableStateOf(Transport.LinkState.DISCONNECTED) }
    // 点「需密钥」时要直达设置里的密钥输入
    var gotoKey by remember { mutableStateOf(false) }
    // 🔴 待搬运文本上提到 AppNav 层（2026-12-12）。原来在 HomeScreen 里用
    //    rememberSaveable，但 Tab 切换用的是 AnimatedContent，切走时 HomeScreen
    //    整个离开组合，其 rememberSaveable 不会保留 → 文本丢失。上提后切 Tab 不丢。
    var homeText by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val navBarBottomDp = with(density) { WindowInsets.navigationBars.getBottom(density).toDp() }

    // 🔴 自动连接 + 断线重连。
    // 原实现完全没有这段 —— App 打开后永远是「未连接设备」，用户必须手动
    // 切到「连接」页再点按钮，且断线后不会自愈。这是 App↔设备「配合不上」
    // 最直接的原因。
    val context = LocalContext.current
    LaunchedEffect(permissionsGranted) {
        if (!permissionsGranted) return@LaunchedEffect
        val container = AppContainer.get(context)
        while (true) {
            val bt = container.ble as? BleTransport
            // 🔴 先看物理状态：已断就先把 UI 刷成「未连接」，再去尝试重连。
            //    否则 ensureConnected() 会阻塞 8 秒（连接超时），期间界面仍显示「已连接」。
            // 🔴 关蓝牙时 Android 不一定回调 onConnectionStateChange，必须主动查适配器。
            if (bt != null && (!bt.isAdapterEnabled() || !bt.isConnectedNow())) {
                runCatching { bt.refreshState() }
                linkState = bt.linkState
                runCatching { container.links.stop() }
            }
            val connected = runCatching { container.links.ensureConnected() }.isSuccess
            // 每轮都刷新一次真实状态（含 locked/authed），让首页响应式跟随
            runCatching { bt?.refreshState() }
            linkState = bt?.linkState ?: Transport.LinkState.DISCONNECTED
            if (connected) {
                // 🔴 掉线要尽快反映到界面（设备关机 / 蓝牙关闭 / 走出范围）：
                //    原实现 READY 时固定睡 15 秒才复查，用户看到「已连接」却其实早断了。
                //    现在统一 2 秒复查一次；被锁时也 2 秒，足够及时。
                kotlinx.coroutines.delay(2_000)
                val alive = runCatching {
                    (container.ble as? BleTransport)?.isConnectedNow()
                }.getOrNull()
                if (alive != true) {
                    // 物理已断：清链路 + 立刻把状态刷成「未连接」
                    runCatching { container.links.stop() }
                    runCatching { bt?.refreshState() }
                    linkState = bt?.linkState ?: Transport.LinkState.DISCONNECTED
                }
            } else {
                // 没连上：3 秒后重试（设备可能刚上电、或在被别的手机占着）
                kotlinx.coroutines.delay(3_000)
            }
        }
    }

    // 键盘弹起时把药丸导航收起来：
    //   它会被 imePadding 顶到键盘正上方，占掉约 92dp，
    //   导致首页的固定底栏（发送按钮）被挤得很高甚至挤不进去。
    //   收起来后这块空间留给底栏。
    // WindowInsets.ime 是 @Composable 属性，必须在组合里先取出来。
    // 🔴 它的 getBottom() 是逐帧变化的 State：**不要在组合里读**。
    //    第 1、2 版在组合里读（先用 derivedStateOf 折成布尔）都会触发
    //    额外的组合/布局；现在改由 bottomInsetMax 在 **layout 阶段**读，
    //    只重新测量、不重组。详见 bottomInsetMax 的说明。
    val imeInsets = WindowInsets.ime


    // 🔴 Tab 栏在键盘开合时「什么都不做」—— 不隐藏、不位移、不淡入淡出。
    //    （2026-12-11 第四版，前三次都改错了地方。）
    //
    //   历史：
    //     第 1 版 用 animateFloatAsState 淡入淡出 → 用户说卡
    //     第 2 版 改成瞬时 alpha 0/1         → 用户说还是「从消失再出现」
    //     第 3 版 把 imePadding 从 Box 挪到内容区 → 位移没了，但仍有闪烁
    //     第 4 版（现在）：连隐藏都去掉
    //
    //   为什么隐藏是多余的：
    //     第 3 版之后，药丸固定在屏幕底部，而键盘是系统窗口、盖在 App 之上。
    //     键盘弹起时药丸就在键盘**底下**，用户本来就看不见它。
    //     我们却还在手动把它 alpha 设成 0 ——
    //     于是键盘收起时它从「被我们藏起来」变成「显示」，
    //     这个切换就是用户看到的「从消失再出现」。
    //
    //     现在彻底不碰可见性：键盘盖住时自然看不见，键盘收起时自然露出来，
    //     全程零状态切换、零重组、零图层重建。
    //
    //   底部留白（2026-12-11 第五版）：见下面的 bottomInsetMax。
    val pillReserve = PILL_TOTAL + navBarBottomDp

    // 🔴 外层 Box 不挂 imePadding —— 挂了它，整个 Box（含药丸）会被键盘挤压。
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                // 🔴 内容区底部留白 = max(键盘高度, Tab 栏总高)（2026-12-11 第五版）。
                //    为什么不用 imePadding() + padding(bottomPad) 两个修饰符：
                //      imePadding() 的收缩是**带动画**的（系统 IME 动画逐帧给值），
                //      而 bottomPad 用布尔驱动是**跳变**。
                //      键盘收起时 imePadding 还在慢慢变小、bottomPad 已经瞬间变 84dp，
                //      两者相加把内容顶上去一截 → 发送键/读剪贴板**闪到 Tab 栏下方**，
                //      下一帧 imePadding 收完才回到原位。
                //    现在合并成一个值、在 layout 阶段算，天然同步：
                //      键盘弹起（ime 300dp）：留 300 ✓ 内容避开键盘
                //      键盘半收（ime 40dp）：留 84 ✓ 正好是 Tab 栏高度
                //      键盘收起（ime 0）：留 84 ✓ 内容不被 Tab 栏压住
                .bottomInsetMax(pillReserve, imeInsets)
        ) {
            if (!permissionsGranted) {
                PermissionGuide(onRequestPermissions)
            } else {
                AnimatedContent(
                    targetState = tab,
                    transitionSpec = {
                        if (reduceMotion) {
                            fadeIn(tween(0)) togetherWith fadeOut(tween(0))
                        } else {
                            // 方向一致；退出与进入等长，避免中途露出底层空白
                            val forward = targetState > initialState
                            val enter = slideInHorizontally(tween(250, easing = FastOutSlowInEasing)) {
                                if (forward) it / 5 else -it / 5
                            } + fadeIn(tween(250, easing = FastOutSlowInEasing))
                            val exit = slideOutHorizontally(tween(250, easing = LinearOutSlowInEasing)) {
                                if (forward) -it / 5 else it / 5
                            } + fadeOut(tween(250, easing = LinearOutSlowInEasing))
                            enter togetherWith exit
                        }
                    },
                    label = "page_switch",
                    modifier = Modifier.weight(1f),
                ) { index ->
                    when (index) {
                        0 -> HomeScreen(
                            snackbar, scope, reduceMotion, homeText, { homeText = it },
                            linkState = linkState,
                            onRequestKey = { gotoKey = true; tab = 2 },
                        )
                        1 -> PresetScreen(snackbar, scope)
                        2 -> SettingsScreen(snackbar, scope, reduceMotion, openDeviceKey = gotoKey) { gotoKey = false }
                    }
                }
            }
        }

        // Snackbar 抬到「药丸导航 / 键盘」之上，保证键盘弹起时也看得到。
        // 🔴 原来用 .imePadding() 实测会被键盘挡住（看不到），改用与内容区同一套
        //    IME 读数抬升（layout 阶段读 ime.getBottom，只重测量、不重组）。
        // 用户要求：程序内不弹任何提示气泡（Toast 与 Snackbar 都关掉）。
        // SnackbarHost 仍保留 —— 这样 showSnackbar 的消息会按自身时长正常消费/超时，
        // 不会让调用方协程一直挂起；但内容渲染为空，屏幕上什么都不显示。
        SnackbarHost(
            snackbar,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .aboveBottomBars(pillReserve + 12.dp, imeInsets),
        ) { }

        // 🔴 常驻、固定、无状态切换（2026-12-11 第四版）。
        //    · 不用 if 包起来 —— 那会让它在键盘收起时销毁重建
        //    · 不挂 graphicsLayer alpha —— 那是「消失再出现」的来源
        //    · 位置固定在屏幕底部，键盘弹起时被系统键盘盖住，不需要我们操心
        GlassPillNav(
            items = tabs(),
            selected = tab,
            onSelect = { next -> tab = next },
            reduceMotion = reduceMotion,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding(),
        )
    }
}

/**
 * 底部留白 = max(键盘高度, [reserve])。
 *
 * 🔴 为什么不用 `imePadding()` + `padding(bottom = ...)`：
 *    imePadding 的收缩跟着系统 IME 动画逐帧变化，而用布尔算出来的 padding
 *    是跳变的。两者相加会出现「一帧顶过头、下一帧又回落」，
 *    表现就是底部按钮闪到导航栏下方再闪回来。
 *
 * 🔴 为什么在 layout 阶段读 inset 而不是在组合里读：
 *    inset 每帧都变，在组合里读会让整个 AppNav 每帧重组
 *    （GlassPillNav 的 Brush、AnimatedContent 全部重建）—— 那是另一种卡顿。
 *    layout 阶段读只触发重新测量，不重组。`windowInsetsPadding` 也是这么做的。
 */
private fun Modifier.bottomInsetMax(reserve: Dp, ime: WindowInsets): Modifier =
    this.layout { measurable, constraints ->
        val imePx = ime.getBottom(this)
        val reservePx = reserve.roundToPx()
        val pad = maxOf(imePx, reservePx)

        val maxH = constraints.maxHeight
        if (maxH == Constraints.Infinity) {
            // 高度不受限（如包在可滚动容器里）：不做扣减，直接交给子级
            val placeable = measurable.measure(constraints)
            layout(placeable.width, placeable.height) { placeable.place(0, 0) }
        } else {
            val childH = (maxH - pad).coerceAtLeast(0)
            val placeable = measurable.measure(
                constraints.copy(minHeight = 0, maxHeight = childH)
            )
            layout(placeable.width, childH + pad) {
                placeable.place(0, 0)
            }
        }
    }

/** 让元素整体抬到「max(键盘高度, reserve)」之上（用于 Snackbar 贴底但不被键盘/药丸挡住）。 */
private fun Modifier.aboveBottomBars(reserve: Dp, ime: WindowInsets): Modifier =
    this.layout { measurable, constraints ->
        val imePx = ime.getBottom(this)
        val reservePx = reserve.roundToPx()
        val pad = maxOf(imePx, reservePx)
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height + pad) { placeable.place(0, 0) }
    }

@Composable
private fun PermissionGuide(onRequest: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.perm_guide_title), style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.perm_guide_body), style = MaterialTheme.typography.bodyMedium)
        Button(onClick = onRequest, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.perm_guide_action))
        }
    }
}
