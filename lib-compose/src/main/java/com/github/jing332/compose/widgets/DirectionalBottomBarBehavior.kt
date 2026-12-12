package com.github.jing332.compose.widgets

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.DecayAnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.material3.BottomAppBarScrollBehavior
import androidx.compose.material3.BottomAppBarState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import kotlin.coroutines.cancellation.CancellationException

/**
 * 底栏「按方向吸附」滚动行为。
 *
 * ===== 为什么不用 M3 官方的 exitAlwaysScrollBehavior（12-12 用户实报）=====
 *
 * 用户原话：「他要隐藏也可以，但是隐藏一半就回弹」「只有正在朗读时上滑才会出现这种情况」。
 *
 * 官方 `settleAppBarBottom` 的吸附判据是**折叠比例过不过半数**：
 * ```kotlin
 * if (state.collapsedFraction < 0.5f) 0f else state.heightOffsetLimit
 * ```
 * 也就是：手指往上滑、底栏跟手藏了不到一半就松手 ⇒ 吸回 **0f（全显）**。
 * 在小屏上「藏一半」大约就是滑半屏，慢速浏览时几乎必然落在这个区间，于是
 * 「上滑 → 藏一半 → 弹回全显」反复发生，看起来就是一闪一闪。
 *
 * 我们要的语义只有一个方向判断，与藏了多少无关：
 *   · 手指上滑（浏览下方内容，consumed.y < 0）→ 藏满；
 *   · 手指下滑（回看，consumed.y > 0）→ 全显。
 * 所以本类保留官方「跟手」的位移累积（拖拽期间底栏跟着走，手感不变），
 * **只接管松手后的吸附**：按这一笔的滚动方向决定去 limit 还是 0，不看比例。
 *
 * ⚠️ 符号约定（照 M3 源码反查确认，别想当然）：Compose 的 nested scroll 里
 * `consumed.y < 0` = 内容被往上推 = 手指上滑看后面的内容。M3 的
 * `state.heightOffset += consumed.y` 与 `heightOffset ∈ [limit, 0]` 配合后，
 * 负数正好让底栏变藏。
 *
 * ⚠️ 为什么不用 `snapAnimationSpec = null` 一关就算了：关掉吸附后底栏会**停在**
 * 半藏态不回来（比回弹更糟）。吸附必须留，只是判据要换成方向。
 */
@OptIn(ExperimentalMaterial3Api::class)
private class DirectionalBottomBarScrollBehavior(
    override val state: BottomAppBarState,
    private val canScroll: () -> Boolean,
    override val snapAnimationSpec: AnimationSpec<Float>,
) : BottomAppBarScrollBehavior {
    override val isPinned: Boolean = false

    // 不接管惯性：松手后由下面的方向吸附一步到位，再叠一层 decay 只会让「藏/显」
    // 多走一段不确定的距离。官方默认值在这里没有额外收益。
    override val flingAnimationSpec: DecayAnimationSpec<Float>? = null

    /**
     * 本次手势（自上次松手吸附以来）的**累积位移**，用来判「主导方向」。
     *
     * ⚠️ 12-12 复核指出、已自验：不能只用「最后一帧的 consumed.y」当方向。
     * onPostScroll 每帧都来，最后一帧常常是手指微回带（十几 px 的反向），
     * 于是判断在松手瞬间被翻转——藏满了也整条弹回来，比官方 50% 阈值更脆。
     * 累积后微回带被稀释（-300px 的滑动 + 12px 回带，净值仍为负 ⇒ 判藏满）
     * 而慢速滑动（每帧只有几 px）也能积出信号，不会因为单帧太小而漏判。
     * 每次吸附结束归零，避免跨手势漂移。
     */
    private var dragAccum = 0f

    /**
     * 12-12 复核处置（B 组第 3/5 条，均有行号复现）：
     *
     * ① 跨手势漂移：`onPostFling` 起手清零（`:103`）只覆盖「有 fling」的收尾。
     *    用户「慢慢滑到头、停一下再松手」这种零速度收尾走不到 `onPostFling`，
     *    `dragAccum` 带着上一笔的残值进下一笔 ⇒ 方向判据被污染。
     *    修法：按**时间间隔**认新手势——两次 UserInput 相隔超过
     *    [NEW_GESTURE_GAP_MS] 就当作另一笔手势，先清零。
     *
     * ② 吸附与新手势无互斥：`onPostFling` 的 `animate`（`:111-118`）每帧写
     *    `state.heightOffset`，而 `onPostScroll`（`:91`）也在写。用户松手后立刻
     *    再按，吸附动画会把新手势的跟手位移逐帧覆盖掉（底栏按旧方向自己跑一段）。
     *    修法：**代号令牌**——UserInput 一到就把 [snapToken] 递增，正在跑的 animate
     *    回调发现代号变了就抛 `CancellationException` 自我终止。
     */
    private var lastUserScrollMs = 0L
    private var snapToken = 0

    override val nestedScrollConnection = object : NestedScrollConnection {
        override fun onPostScroll(
            consumed: Offset,
            available: Offset,
            source: NestedScrollSource,
        ): Offset {
            if (!canScroll()) return Offset.Zero
            // 12-12 自查修：**只有真实用户操作**才计入方向。
            // 程序滚动（跟随朗读的 animateScrollBy、钉底 scrollToItem）的 source 是
            // SideEffect，若也计进来，用户随后随手一拖再松手，就会按「程序滚动的方向」
            // 把底栏弹出来——朗读时那种闪会换个形态再来一次。
            // ⚠️ 用 UserInput 而不是 Drag/Fling：后两者在 compose 1.7 已弃用
            //（javap 里 getDrag/getFling 带 $annotations，即 @Deprecated），
            // UserInput 才是现行口径，且同时覆盖拖动与惯性两段。
            if (source == NestedScrollSource.UserInput && consumed.y != 0f) {
                val now = System.nanoTime() / 1_000_000L
                if (now - lastUserScrollMs > NEW_GESTURE_GAP_MS) dragAccum = 0f
                lastUserScrollMs = now
                // 12-12 复核处置①：新手势立刻接管，别让上一笔的吸附动画继续写位移
                snapToken++
                dragAccum += consumed.y
                // 12-12 复核补：位置位移只跟手时推，程序滚动（SideEffect）不推。
                // 原写法 :94 在守卫外，程序滚动也推 heightOffset，SideEffect 不派发
                // fling ⇒ 底栏逐行沉到半藏、弹不到全藏（朗读一闪一闪的残留路径）。
                // 12-12 复核处置②：照官方 `settleAppBarBottom` 原样用
                // `coerceIn(heightOffsetLimit, 0f)` 夹取——不夹的话快速甩动会让
                // heightOffset 越界（比 limit 更负），松手吸附时又"弹回"一截。
                state.heightOffset = (state.heightOffset + consumed.y)
                    .coerceIn(state.heightOffsetLimit, 0f)
            }
            state.contentOffset += consumed.y
            return Offset.Zero
        }

        override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
            if (!canScroll()) return Velocity.Zero
            // 方向优先级：**这一笔手势的净位移方向** > 惯性速度方向。
            // 净位移代表用户整体意图；速度只在净位移≈0（点了下就走、或纯惯性）时兜底。
            // 注意程序滚动不派发 fling，所以这里出现时基本都有真实手势参与。
            val accum = dragAccum
            dragAccum = 0f
            val direction = if (accum in -DIRECTION_EPSILON_PX..DIRECTION_EPSILON_PX) {
                available.y
            } else {
                accum
            }
            if (direction == 0f) return Velocity.Zero
            val target = if (direction < 0f) state.heightOffsetLimit else 0f
            if (state.heightOffset != target) {
                val myToken = ++snapToken
                animate(
                    initialValue = state.heightOffset,
                    targetValue = target,
                    animationSpec = snapAnimationSpec,
                ) { value, _ ->
                    // 12-12 复核处置①：期间用户又动了手 ⇒ 本次吸附作废，别再覆盖跟手位移
                    if (myToken != snapToken) throw CancellationException()
                    state.heightOffset = value
                }
            }
            return Velocity.Zero
        }
    }
}

/** 两次 `UserInput` 相隔超过这个时长（ms）就当作**另一笔手势**，`dragAccum` 先清零。 */
private const val NEW_GESTURE_GAP_MS = 250L

/** 净位移小于这个值（px）就当「这一笔没真正移动」，方向交给惯性速度判。 */
private const val DIRECTION_EPSILON_PX = 2f

/**
 * 建一个 [DirectionalBottomBarScrollBehavior]（方向吸附版底栏行为），跨组合复用。
 *
 * @param state 自建 state（limit 必须是「底栏满高」的负值，见 MainPager）
 * @param canScroll 无障碍触摸探索开启时返回 false ⇒ 完全不响应滚动（保持官方语义）
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun rememberDirectionalBottomBarScrollBehavior(
    state: BottomAppBarState,
    canScroll: () -> Boolean = { true },
    snapAnimationSpec: AnimationSpec<Float> = tween(durationMillis = 220),
): BottomAppBarScrollBehavior {
    // canScroll 是每帧新建的 lambda（`{ !a11yTouchEnabled }`），直接当 remember key
    // 会让 behavior 每帧重建、手势累积位移被清零。用 rememberUpdatedState 包一层，
    // 只在 state/spec 变化时重建。
    val canScrollLatest by rememberUpdatedState(canScroll)
    return remember(state, snapAnimationSpec) {
        DirectionalBottomBarScrollBehavior(
            state = state,
            canScroll = { canScrollLatest() },
            snapAnimationSpec = snapAnimationSpec,
        )
    }
}
