package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

/**
 * The chat list follows a reply by gliding (no re-measure while nothing grows, no snap when a line
 * lands), a pinned question holds when the answer shrinks at once, and rows never slide over
 * each other (the "Yesterday" chip drawn across a paragraph).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatListScrollingTest {

    @get:Rule
    val compose = createComposeRule()

    private fun Modifier.countMeasures(onMeasure: () -> Unit): Modifier = layout { measurable, constraints ->
        onMeasure()
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }

    @Test
    fun `following an idle list does not re-measure it`() {
        var measures = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val state = rememberLazyListState(initialFirstVisibleItemIndex = 9)
            rememberFollowGlide(state = state, active = true)
            LazyColumn(
                state = state,
                modifier = Modifier
                    .size(300.dp, 400.dp)
                    .countMeasures { measures++ },
            ) {
                items(10) { Box(Modifier.fillMaxWidth().height(100.dp)) }
            }
        }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        val before = compose.runOnIdle { measures }
        repeat(30) { compose.mainClock.advanceTimeByFrame() }
        val after = compose.runOnIdle { measures }
        // The per-layout requestScrollToItem this replaced measured the list on every one of them.
        assertTrue("30 idle frames measured the list ${after - before} times", after - before <= 1)
    }

    @Test
    fun `a growing reply is followed by a glide, not a snap`() {
        var lastHeight by mutableIntStateOf(100)
        var measures = 0
        lateinit var state: LazyListState
        compose.mainClock.autoAdvance = false
        compose.setContent {
            state = rememberLazyListState(initialFirstVisibleItemIndex = 9)
            rememberFollowGlide(state = state, active = true)
            LazyColumn(
                state = state,
                modifier = Modifier
                    .size(300.dp, 400.dp)
                    .countMeasures { measures++ },
            ) {
                items(9) { Box(Modifier.fillMaxWidth().height(100.dp)) }
                item { Box(Modifier.fillMaxWidth().height(lastHeight.dp)) }
            }
        }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        val before = compose.runOnIdle { measures }
        compose.runOnIdle { lastHeight = 400 }
        val gaps = mutableListOf<Float>()
        repeat(90) {
            compose.mainClock.advanceTimeByFrame()
            gaps += compose.runOnIdle { state.followGap() }
        }
        assertTrue("the growth re-measured the list (the counter works)", compose.runOnIdle { measures } > before)
        assertTrue("it had a real gap to close: ${gaps.max()}", gaps.max() > 100f)
        gaps.zipWithNext().forEach { (a, b) ->
            assertTrue("one frame moved the list from $a to $b", a - b <= a * 0.25f + 1f)
        }
        assertTrue("the end is reached: ${gaps.last()}", gaps.last() <= 1f)
    }

    @Test
    fun `a row that grows pushes the rows below at once instead of sliding under them`() {
        var firstHeight by mutableIntStateOf(100)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            LazyColumn(Modifier.size(300.dp, 400.dp)) {
                item(key = "reply") { Box(Modifier.chatRowAnimation(this).fillMaxWidth().height(firstHeight.dp).testTag("reply")) }
                item(key = "next") { Box(Modifier.chatRowAnimation(this).fillMaxWidth().height(50.dp).testTag("next")) }
            }
        }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        // A long reply's parse lands: it grows by 150 dp in one frame.
        compose.runOnIdle { firstHeight = 250 }
        repeat(2) { compose.mainClock.advanceTimeByFrame() }
        val replyBottom = compose.onNodeWithTag("reply").getUnclippedBoundsInRoot().bottom.value
        val nextTop = compose.onNodeWithTag("next").getUnclippedBoundsInRoot().top.value
        assertEquals("the next row (and its date chip) sits under the reply, not over it", replyBottom, nextTop, 0.5f)
    }

    @Test
    fun `the pinned question holds when the answer shrinks at once`() {
        val follow = FollowState().apply { onPinQuestion() }
        var answerHeight by mutableIntStateOf(200)
        var spacerPx by mutableIntStateOf(10_000)
        lateinit var state: LazyListState
        compose.setContent {
            state = rememberLazyListState(initialFirstVisibleItemIndex = 1)
            val density = LocalDensity.current
            PinHoldEffect(
                state = state,
                pinKey = "question",
                spacerKey = "end",
                follow = follow,
                slackPx = with(density) { 64.dp.roundToPx() },
            ) { room, slack -> spacerPx = room + slack }
            LazyColumn(state = state, modifier = Modifier.size(300.dp, 400.dp)) {
                item(key = "older") { Box(Modifier.fillMaxWidth().height(800.dp)) }
                item(key = "question") { Box(Modifier.fillMaxWidth().height(100.dp)) }
                item(key = "answer") { Box(Modifier.fillMaxWidth().height(answerHeight.dp)) }
                item(key = "end") { Box(Modifier.fillMaxWidth().height(with(density) { spacerPx.toDp() })) }
            }
        }
        compose.waitForIdle()
        assertEquals(0, compose.runOnIdle { questionOffset(state) })
        // The room is what the screen still needs (100 dp) plus the slack (64 dp).
        val expectedSpacer = with(compose.density) { 164.dp.roundToPx() }
        assertTrue("spacer $spacerPx, expected $expectedSpacer", abs(compose.runOnIdle { spacerPx } - expectedSpacer) <= 1)
        // The answer shrinks by 150 dp in one frame (more than the slack): the list back-fills.
        compose.runOnIdle { answerHeight = 50 }
        compose.waitForIdle()
        assertEquals("the question is back at the top", 0, compose.runOnIdle { questionOffset(state) })
    }

    private fun questionOffset(state: LazyListState): Int =
        state.layoutInfo.visibleItemsInfo.first { it.key == "question" }.offset
}
