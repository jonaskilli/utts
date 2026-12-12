package com.github.jing332.tts_server_android.compose

import androidx.compose.animation.AnimatedContentScope
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.github.jing332.tts_server_android.compose.settings.SettingsScreen
import com.github.jing332.tts_server_android.compose.systts.MigrationTips
import com.github.jing332.tts_server_android.compose.systts.TtsLogScreen
import com.github.jing332.tts_server_android.compose.systts.list.ListManagerScreen
import com.github.jing332.tts_server_android.compose.RoleManagementScreen
import com.github.jing332.tts_server_android.conf.AppConfig
import kotlinx.coroutines.launch


/**
 * 底栏**内容**高度（不含手势条 inset）。
 * 11-16 用户令（第三次反复后的定稿）：「我放弃了，以我现在的话为准，底栏回退之前的样式，
 * 也就是 80 那个」——自绘 60dp 微信式紧凑栏整条退役（cdae3501→c4de7c32 那一串全部撤销），
 * 回 M3 官方 NavigationBar。80dp 官方组件白得全套官方视觉/热区/无障碍。
 *
 * ⚠️ 全仓凡是要「避让底栏」的地方一律引用本常量，不要写 80.dp 字面量
 *（11-15 用户令：上次改高改矮之后到处漏适配，这次必须一次改全）。
 * 目前引用点：ListManagerScreen 的 FAB 底部内距。
 *
 * 12-12 晚用户拍板「底栏直接固定」：本常量此前还兼作「滚动隐藏上限」（heightOffsetLimit），
 * 现在底栏不再随滚动隐藏，它只剩「内容高度」这一层含义。
 */
internal val BottomBarHeight = 80.dp

val LocalOverlayController =
    compositionLocalOf<OverlayController> { error("LocalOverlayController not initialized") }

@OptIn(
    ExperimentalFoundationApi::class, ExperimentalLayoutApi::class,
    ExperimentalMaterial3Api::class
)
@Composable
fun AnimatedContentScope.MainPager(sharedVM: SharedViewModel) {
    val pagerState =
        rememberPagerState(
            initialPage = AppConfig.fragmentIndex.value
                .coerceAtMost(PagerDestination.routes.size - 1)
        ) { PagerDestination.routes.size }
    DisposableEffect(pagerState) {
        onDispose {
            AppConfig.fragmentIndex.value = pagerState.currentPage
        }
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    MigrationTips()

    val overlayController = rememberOverlayController()

    CompositionLocalProvider(
        LocalOverlayController provides overlayController,
    ) {
        Box(Modifier.fillMaxSize()) {
            val backgroundColor by animateColorAsState(
                targetValue = if (overlayController.visible) {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f)
                } else {
                    Color.Transparent
                },
                animationSpec = tween(durationMillis = 600, easing = LinearEasing),
                label = "background color animation"
            )

            Box(
                Modifier
                    .fillMaxSize()
                    .background(backgroundColor)
                    .then(
                        if (overlayController.visible) {
                            Modifier.clickable(
                                interactionSource = null,
                                indication = null,
                                onClick = { overlayController.hide() }
                            )
                        } else {
                            Modifier
                        }
                    )
            ) {}

            Scaffold(
                bottomBar = {
                    // 10-10 用户拍板「回 M3 官方 NavigationBar」：自绘微信式 60dp 退役，
                    // 官方 80dp 胶囊式白得全套官方视觉/热区/无障碍（选中项图标包
                    // secondaryContainer 胶囊+文字，未选中项只图标——官方原味）。
                    // 手势条区域官方组件自带 navigationBarsPadding 处理，不再自拼 Spacer。
                    // 10-13 深夜用户令「底栏要跟上方空白区域一样的颜色」：底栏=background 页底色，
                    // 与页底的分界只靠顶缘 1dp outlineVariant 浅线（overlay 画法，不占布局）；
                    // 搜索胶囊仍走 softStructureColor()（0.4f 档）。
                    //
                    // ===== 12-12 晚用户拍板「底栏直接固定」=====
                    // 滚动隐藏整条退役（不再有 nestedScroll 连接、不再按 heightOffset 裁高度）。
                    // 理由不是「bug 修不动」而是三条结构事实：①底栏 11-11 起是**唯一换栏入口**
                    //（横滑换栏已删），藏起来等于把导航藏了；②底栏高度参与 Scaffold 布局，
                    // 跟手动画必然改视口，与朗读跟随的尾白构成反馈环；③收益只有滚动中那 ~100dp，
                    // 代价是 6 轮仍未收敛的方向吸附判据。旧实现见 git 历史
                    //（DirectionalBottomBarBehavior.kt / ControlBottomBarVisibility.kt，12-12 删除）。
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        Box {
                        NavigationBar(
                            containerColor = Color.Transparent // 色由外层 Surface 统一给（含手势条区）
                        ) {
                            for (destination in PagerDestination.routes) {
                                val isSelected = pagerState.currentPage == destination.index
                                NavigationBarItem(
                                    selected = isSelected,
                                    onClick = {
                                        // 11-21 用户令「点击切换为啥是左右移动」：换栏瞬切，
                                        // 不再 animateScrollToPage 的横向过场——目标页直接出来。
                                        // scrollToPage 同步完成、无动画，scope.launch 只为
                                        // 在协程里安全调用挂起函数；选中态跟 currentPage 走，
                                        // 瞬切后立即高亮。滚动位置/展开态由相邻页常驻保留，不变。
                                        scope.launch {
                                            pagerState.scrollToPage(destination.index)
                                        }
                                    },
                                    icon = { Box(Modifier.size(24.dp)) { destination.icon() } },
                                    label = { Text(stringResource(destination.strId), maxLines = 1) },
                                    // 官方默认 always；四项文字常显与否由官方形态接管（只亮选中项）
                                    alwaysShowLabel = false,
                                    // 10-13 深夜用户令「恢复之前版的一部分：底色不加、给选中的按钮加颜色」：
                                    // 撤 10-10「去掉 active indicator」的覆盖（indicatorColor=Transparent），
                                    // 回 M3 官方默认——选中项图标包 secondaryContainer 淡绿胶囊（GREEN #D6F1DF）
                                    // + primary 图标/文字色（#006D3A）。底栏底色仍为页底色（不动）。
                                    // 依据：02c0cca 官方胶囊版本就没传 colors，走的即此默认。
                                )
                            }
                        }
                        // 浅分隔线：overlay 叠在底栏顶缘，不参与布局（`fillMaxWidth` 不进 Row 的
                        // weight 分配，否则三个标签会被挤成 0 宽——10-13 装机实锤过）。
                        // （原注「滚动隐藏量法不受影响」属已退役机制的措辞，12-12 晚随固定化删除。）
                        // 修正（10-13 晚）：线原本写在 NavigationBar content 里——NavigationBar 是一行 Row，
                        // 标签项靠 weight 分宽，这条 fillMaxWidth() 的线不参与分配先吃满整行，
                        // 三个标签被挤成 0 宽全消失（装机实锤）。挪到外层 Box 平级叠顶缘才是真 overlay。
                        // 10-13 深夜用户令「线要更隐形」：裸 outlineVariant（100%）是全仓唯一没降档的线，
                        // 改 0.5f——与日志页条目间线同档（LogScreen 799/1022），全仓线材口径一致。
                        Box(
                            Modifier
                                .align(Alignment.TopCenter)
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        )
                        }
                    }
                }
            ) { paddingValues ->
                val bottomPad = paddingValues.calculateBottomPadding()
                HorizontalPager(
                    modifier = Modifier
                        // 系统TTS列表页不收缩视口（其列表用 contentPadding 自行避让底栏，
                        // 展开项可填满整屏不被"白条"截断）；其余页维持外层收缩
                        .padding(bottom = if (pagerState.currentPage == PagerDestination.SystemTts.index) 0.dp else bottomPad)
                        .fillMaxSize(),
                    state = pagerState,
                    // 关闭左右滑动换栏（11-11 用户令「把那个每栏左右滑切换给它删掉」）。
                    // 四栏各有自己的横向手势，全局横滑必然抢戏：
                    //   配置列表/角色管理=卡片左滑删除 + 长按拖动排序；
                    //   日志页=自带那套 awaitEachGesture 长按拖选（横滑会被它判成"换栏意图"）；
                    // 而且误触一次就整屏换栏、滚动位置和展开态全丢。
                    // 去掉后换栏只剩底部导航栏一个入口——单入口、不可能误触。
                    userScrollEnabled = false,
                    // 保留相邻1页状态，避免角色管理栏UI被销毁重建导致状态丢失
                    beyondViewportPageCount = 1,
                ) { index ->
                    when (index) {
                        PagerDestination.SystemTts.index -> ListManagerScreen(sharedVM, listBottomPadding = bottomPad)
                        PagerDestination.Tool.index -> RoleManagementScreen(sharedVM, pagerState)
                        PagerDestination.SystemTtsLog.index -> TtsLogScreen()
                        PagerDestination.Settings.index -> SettingsScreen()
                    }
                }
            }
        }
    }
}
