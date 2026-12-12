package com.github.jing332.compose.widgets

import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.BottomAppBarScrollBehavior
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue


@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ControlBottomBarVisibility(
    state: Boolean,
    bottomBarBehavior: BottomAppBarScrollBehavior,
) {
    val bottomAppBarState = bottomBarBehavior.state

    LaunchedEffect(state) {
        if (state) {
            animateBottomBarToShow(bottomAppBarState)
        }
    }
}

/**
 * 竖滚容器（verticalScroll 的 ScrollState）版回显：设置页/角色页不是 LazyList，
 * 没有列表状态可接——用 scrollState.value 判「向下滚」（值变小）即回显。
 * 「往下滑底栏不出现」(10-12 用户报) 即此缺口：exitAlways 只认 nestedScroll 上抛的
 * 位移，设页的 Column.verticalScroll 不在 bottomBar 的 nestedScroll 连接里滚起来
 * 不触发隐藏，但别的页面藏下去后切过来会保持隐藏（exitAlways 不自动回弹），竖滚
 * 一动就该回显。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ControlBottomBarVisibility(
    scrollState: androidx.compose.foundation.ScrollState,
    bottomBarBehavior: BottomAppBarScrollBehavior,
) {
    val bottomAppBarState = bottomBarBehavior.state
    var lastValue by remember { mutableStateOf(scrollState.value) }
    val scrollingDown by remember {
        derivedStateOf {
            val v = scrollState.value
            val down = v < lastValue
            lastValue = v
            down
        }
    }
    LaunchedEffect(scrollingDown) {
        if (scrollingDown) animateBottomBarToShow(bottomAppBarState)
    }
    // ⚠️ 12-12 有意与 LazyListState 重载**不一致**：那一版把「往下滚即回显」收窄到
    // `userDragging && scrollingDown`，是因为日志页有程序滚动（跟随朗读/钉底）会把位移
    // 读成用户回看。本重载拿不到 `interactionSource`（ScrollState 不暴露拖拽状态），
    // 没法用同一判据，所以保持原样。
    // 风险可控：设置页的滚动值只由用户拖动驱动，没有自动滚动的场景；
    // 且下面进页强制回显一次，不会带着上一页的隐藏态停留。
    // 刚进入本页（还没滚动）也回显一次，避免带着上一页的隐藏状态停留
    LaunchedEffect(Unit) { animateBottomBarToShow(bottomAppBarState) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ControlBottomBarVisibility(
    listState: LazyListState,
    bottomBarBehavior: BottomAppBarScrollBehavior,
    // 11-17：列表**滚到底**是否强制回显底栏。默认 true（配置/角色页沿用）；
    // 日志页传 false——它自绘「已经到底了」边界线当终点，且底部回显会造成
    // 「到底→底栏弹回压住最后一条→再滑又藏」的震荡（用户实报「日志被底部挡着」）。
    showAtBottom: Boolean = true,
) {
    val bottomAppBarState = bottomBarBehavior.state

    // 「在顶/在底常显 + 下滑即回显」（10-10 用户三轮反馈收敛）：
    // ①exitAlways 的回弹阈值=一整条底栏高度（80dp）——长列表中间只滑一小段不回弹，
    //   「往上滑一段时间再往下滑要滑过一页多一点才出现」即此（用户实测复述）；
    // ②atTop（canScrollBackward=false）/ atBottom（末条贴视口底）两位置强制回显——
    //   「本来在日志底部、底栏在，再往下滑一直在」即此。（showAtBottom=false 时豁免）
    // ③新增**下滑即回显**：监听列表滚动，捕获「向下滚动」（内容上移、往回看方向）的
    //   位移即瞬间复位底栏，不等 80dp 阈值——与 Android 原生设置页行为一致。
    //   firstVisibleItemIndex 减小或同条目 offset 减小都算向下滚；用 derivedStateOf
    //   比较前后值，浅色 LaunchedEffect 触发复位。
    val atTop = !listState.canScrollBackward
    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val visible = info.visibleItemsInfo
            info.totalItemsCount <= 0 || visible.isEmpty() ||
                (visible.last().index >= info.totalItemsCount - 1 &&
                    visible.last().offset + visible.last().size <= info.viewportEndOffset)
        }
    }
    // 向下滚动检测：记录上一帧的（首可见下标，首可见偏移），有减小即向回滚
    // ⚠️ 12-12（用户实报「朗读时往上滑底栏一闪一闪」）：这条判据原来**不分谁在滚**——
    // 自动跟随朗读的 animateScrollBy、以及吸顶区高度变化引起的首项偏移改写，都会被
    // 读成「用户在往下滚」而立刻把底栏弹出来；紧接着 M3 又按上滑位移把它藏下去，
    // 一显一藏就是用户看到的「闪」。所以下面把触发收窄到**手指真在拖**时。
    // 程序滚动（跟随朗读/钉底）本来也不该改底栏显隐：那是视图在为内容让路，不是用户在回看。
    // 松手之后的惯性由 DirectionalBottomBarBehavior 的方向吸附接管，不会漏。
    var lastScrollPos by remember { mutableLongStateOf(Long.MAX_VALUE) }
    // ===== 12-12 复核处置（B 组第 6 条，行号可复现）=====
    // 原写法把基准更新（`lastScrollPos = pos`）写在 `derivedStateOf` **体内**。
    // derivedStateOf 允许被多次求值（读它的地方每多一处就多算一次），第二次求值时
    // 基准已被第一次改掉 ⇒ `pos < lastScrollPos` 恒 false ⇒ 「手指下滑该回显」失效。
    // 而且它写的是 Snapshot 状态，属于在纯计算里做副作用（Compose 反模式）。
    // 拆成三步：① scrollPos 只读算位置 ② scrollingDown 只做比较 ③ SideEffect 落基准。
    val scrollPos by remember {
        derivedStateOf {
            val visible = listState.layoutInfo.visibleItemsInfo
            if (visible.isEmpty()) -1L
            else visible.first().index.toLong() * 1_000_000L +
                (visible.first().offset.coerceAtLeast(0)).toLong()
        }
    }
    val scrollingDown by remember {
        derivedStateOf { scrollPos >= 0L && scrollPos < lastScrollPos }
    }
    // 相等赋值不触发重组（mutableLongStateOf 的语义），所以每帧跑无成本
    SideEffect { if (scrollPos >= 0L) lastScrollPos = scrollPos }
    val userDragging by listState.interactionSource.collectIsDraggedAsState()
    // ⚠️ userDragging 只进判据、**不进 key**：进了 key 就会在手指按下那一帧重启本
    // effect，而那时 scrollingDown 常常还留着上一笔的 true ⇒ 「一按下就弹一下底栏」。
    // 放在体内读，等于「这次位移发生的当帧，手指是否正按着」。
    LaunchedEffect(atTop, atBottom && showAtBottom, scrollingDown) {
        if (atTop || (atBottom && showAtBottom) || (userDragging && scrollingDown)) {
            animateBottomBarToShow(bottomAppBarState)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
private suspend fun animateBottomBarToShow(
    bottomAppBarState: androidx.compose.material3.BottomAppBarState,
) {
    // 瞬间复位，避免切换页面时 300ms 动画与首次组合叠加导致掉帧
    if (bottomAppBarState.heightOffset != 0f) {
        bottomAppBarState.heightOffset = 0f
    }
}
