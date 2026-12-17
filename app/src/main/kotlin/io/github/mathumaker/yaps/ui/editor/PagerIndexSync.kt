package io.github.mathumaker.yaps.ui.editor

import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.abs

/**
 * Keeps a tab's page pager and the editor's page index in step, both ways:
 * - the index changed elsewhere (tab switch, PC arrow keys) -> the pager scrolls there
 *   (animated for a nearby page when [animate], else a jump);
 * - the user swiped and the pager settled -> [onSettled].
 *
 * While the pager is being steered to an index, the pages it passes or stops on half way (when
 * a newer index cancels the scroll, e.g. a key held down) are not reported back: reporting them
 * used to pull the index back and made PC arrow-key paging skip or bounce.
 */
@Composable
internal fun SyncPagerWithPageIndex(
    pagerState: PagerState,
    pageIndex: Int,
    pageCount: Int,
    animate: Boolean,
    onSettled: (Int) -> Unit,
) {
    val steeringTo = remember(pagerState) { mutableIntStateOf(-1) }
    val latestOnSettled by rememberUpdatedState(onSettled)
    LaunchedEffect(pagerState, pageIndex, pageCount) {
        if (pageCount <= 0) return@LaunchedEffect
        val target = pageIndex.coerceIn(0, pageCount - 1)
        // A user swipe in progress wins; its settle reports the new page.
        if (pagerState.isScrollInProgress && steeringTo.intValue < 0) return@LaunchedEffect
        if (pagerState.currentPage == target && pagerState.currentPageOffsetFraction == 0f) {
            steeringTo.intValue = -1
            return@LaunchedEffect
        }
        steeringTo.intValue = target
        if (animate && abs(pagerState.currentPage - target) <= 2) {
            pagerState.animateScrollToPage(target)
        } else {
            pagerState.scrollToPage(target)
        }
        // Not reached when a newer index cancelled this scroll: that one is steering now.
        steeringTo.intValue = -1
    }
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }
            .distinctUntilChanged()
            .collect { settled ->
                if (steeringTo.intValue >= 0) return@collect
                if (settled in 0 until pagerState.pageCount) latestOnSettled(settled)
            }
    }
}
