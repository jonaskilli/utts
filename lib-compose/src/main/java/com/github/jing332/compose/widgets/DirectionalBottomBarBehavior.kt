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
     * 最近一次滚动方向（`consumed.y` 的符号）。
     * 0 = 本页还没滚动过 / 刚被清零——此时松手不吸附，保持现状（等于官方「不动」）。
     * 必须在 onPostFling 用到它：慢慢滑到停时 `available.y` 常常是 0，
     * 只看速度会判不出方向，底栏就停在半藏态不回来。
     */
    private var lastDirection = 0f

    override val nestedScrollConnection = object : NestedScrollConnection {
        override fun onPostScroll(
            consumed: Offset,
            available: Offset,
            source: NestedScrollSource,
        ): Offset {
            if (!canScroll()) return Offset.Zero
            if (consumed.y != 0f) lastDirection = consumed.y
            // 跟手位移：与官方实现逐字一致，拖拽期间底栏随列表走，手感不变
            state.contentOffset += consumed.y
            state.heightOffset = state.heightOffset + consumed.y
            return Offset.Zero
        }

        override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
            if (!canScroll()) return Velocity.Zero
            // 方向优先级：**这一笔拖动的方向** > 惯性速度方向。
            // 拖动方向是用户真实意图（他要看后面还是回看），惯性只是余速，两者偶尔不同向
            //（例如上滑后手指微回带）；以拖动为准，速度只在拖动方向未知时兜底
            //（程序滚动、或刚进页面还没拖过）。
            val direction = if (lastDirection != 0f) lastDirection else available.y
            if (direction == 0f) return Velocity.Zero
            val target = if (direction < 0f) state.heightOffsetLimit else 0f
            if (state.heightOffset != target) {
                animate(
                    initialValue = state.heightOffset,
                    targetValue = target,
                    animationSpec = snapAnimationSpec,
                ) { value, _ ->
                    state.heightOffset = value
                }
            }
            return Velocity.Zero
        }
    }
}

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
    // 会让 behavior 每帧重建、lastDirection 被清零。用 rememberUpdatedState 包一层，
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
