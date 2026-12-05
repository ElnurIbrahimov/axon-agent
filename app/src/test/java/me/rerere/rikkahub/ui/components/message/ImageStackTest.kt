package me.rerere.rikkahub.ui.components.message

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Images in a message: consecutive ones are one block, drawn as one card or a fanned stack. */
class ImageStackTest {

    private fun image(url: String) = UIMessagePart.Image(url = url)
    private fun text(s: String) = UIMessagePart.Text(s)
    private fun doc(name: String) = UIMessagePart.Document(url = "file:///$name", fileName = name)

    private fun drawn(parts: List<UIMessagePart>, fold: Boolean = false) =
        parts.groupMessageParts(foldNarration = fold).map { DrawnBlock(it) }

    private fun ImageLayout.indices() = blocks.map { (it.block as? MessagePartBlock.ContentBlock)?.index ?: -1 }

    @Test
    fun `consecutive images are one run and any other part ends a run`() {
        val parts = listOf(
            text("look"),
            image("a"), image("b"), image("c"),
            doc("report.pdf"),
            image("d"),
            text("and these"),
            image("e"), image("f"),
        )
        val layout = imageLayout(drawn(parts), MessageRole.ASSISTANT)
        assertEquals(listOf(1, 5, 7), layout.runs.keys.toList())
        assertEquals(listOf("a", "b", "c"), layout.runs.getValue(1).map { it.url })
        assertEquals(listOf("d"), layout.runs.getValue(5).map { it.url })
        assertEquals(listOf("e", "f"), layout.runs.getValue(7).map { it.url })
        assertEquals("only the first image of a run is drawn, the run draws the rest", listOf(0, 1, 4, 5, 6, 7), layout.indices())
    }

    @Test
    fun `a message without images has no runs`() {
        val layout = imageLayout(drawn(listOf(text("hi"), doc("a.txt"))), MessageRole.ASSISTANT)
        assertTrue(layout.runs.isEmpty())
        assertEquals(listOf(0, 1), layout.indices())
    }

    @Test
    fun `the owner's words go below his images, as a separate bubble`() {
        // The composer puts the text first; on screen the images sit above it.
        val layout = imageLayout(drawn(listOf(text("just a test"), image("a"), image("b"), image("c"))), MessageRole.USER)
        assertEquals(listOf(1, 0), layout.indices())
        assertEquals(listOf("a", "b", "c"), layout.runs.getValue(1).map { it.url })
    }

    @Test
    fun `his images are one stack even with a file attached between them`() {
        val layout = imageLayout(drawn(listOf(text("see"), image("a"), doc("report.pdf"), image("b"))), MessageRole.USER)
        assertEquals(listOf("a", "b"), layout.runs.getValue(1).map { it.url })
        assertEquals(listOf(1, 0, 2), layout.indices())
    }

    @Test
    fun `a reply keeps its own order`() {
        val layout = imageLayout(drawn(listOf(text("here it is"), image("a"))), MessageRole.ASSISTANT)
        assertEquals(listOf(0, 1), layout.indices())
    }

    @Test
    fun `a reply's images that end up side by side once its steps fold are one stack`() {
        val parts = listOf(
            UIMessagePart.Reasoning(reasoning = "drawing"),
            image("a"),
            UIMessagePart.Tool(toolCallId = "call-1", toolName = "t", input = "{}"),
            image("b"),
        )
        val layout = imageLayout(drawn(parts, fold = true), MessageRole.ASSISTANT)
        assertEquals(listOf("a", "b"), layout.runs.getValue(1).map { it.url })
        assertEquals(2, layout.blocks.size)
    }

    @Test
    fun `text folding away between images does not split them, shown text does`() {
        val a = MessagePartBlock.ContentBlock(image("a"), 0)
        val words = MessagePartBlock.ContentBlock(text("let me make another"), 1)
        val b = MessagePartBlock.ContentBlock(image("b"), 2)
        val folded = imageLayout(listOf(DrawnBlock(a), DrawnBlock(words, shown = false), DrawnBlock(b)), MessageRole.ASSISTANT)
        assertEquals(listOf("a", "b"), folded.runs.getValue(0).map { it.url })
        assertEquals(listOf(0, 1), folded.indices())

        val shown = imageLayout(listOf(DrawnBlock(a), DrawnBlock(words), DrawnBlock(b)), MessageRole.ASSISTANT)
        assertEquals(listOf(0, 2), shown.runs.keys.toList())
    }

    @Test
    fun `the cards fan in only for a message arriving now`() {
        val now = 1_000_000L
        assertTrue("still streaming", imageStackFresh(createdAtMs = now - 600_000L, nowMs = now, streaming = true))
        assertTrue("just sent", imageStackFresh(createdAtMs = now - 2_000L, nowMs = now, streaming = false))
        assertFalse("an old chat opens settled", imageStackFresh(createdAtMs = now - 60_000L, nowMs = now, streaming = false))
        assertFalse("a clock that went backwards", imageStackFresh(createdAtMs = now + 5_000L, nowMs = now, streaming = false))
    }

    @Test
    fun `an image still arriving is drawn as a placeholder`() {
        assertTrue(isImageLoading(""))
        assertTrue(isImageLoading("data:image/png;base64,"))
        assertTrue(isImageLoading("data:image/png;base64,  "))
        assertFalse(isImageLoading("data:image/png;base64,iVBORw0KGgo"))
        assertFalse(isImageLoading("file:///data/a.png"))
    }

    @Test
    fun `the count label shows for two or more images`() {
        assertFalse(imageCountLabelShown(1))
        assertTrue(imageCountLabelShown(2))
        assertTrue(imageCountLabelShown(5))
    }

    @Test
    fun `up to three cards fan out behind the top one, leaning toward the middle of the screen`() {
        assertEquals(emptyList<Float>(), fanAngles(count = 1, leansLeft = true))
        assertEquals(listOf(-5f), fanAngles(count = 2, leansLeft = true))
        assertEquals(listOf(-5f, -10f, -15f), fanAngles(count = 5, leansLeft = true))
        assertEquals("a reply's stack is the mirror image", listOf(5f, 10f, 15f), fanAngles(count = 9, leansLeft = false))
    }

    @Test
    fun `one image is a large card, a reply's at today's readable size`() {
        assertEquals(DpSize(260.dp, 320.dp), imageCardBounds(MessageRole.USER, count = 1))
        assertEquals(DpSize(320.dp, 260.dp), imageCardBounds(MessageRole.ASSISTANT, count = 1))
        assertEquals(DpSize(220.dp, 280.dp), imageCardBounds(MessageRole.USER, count = 5))
        assertEquals(DpSize(220.dp, 280.dp), imageCardBounds(MessageRole.ASSISTANT, count = 3))
    }

    @Test
    fun `a card takes the image's shape within its bounds`() {
        val bounds = DpSize(260.dp, 320.dp)
        assertEquals("a square photo fills the width", DpSize(260.dp, 260.dp), imageCardSize(1f, bounds))
        assertEquals("a tall photo is held by the height", DpSize(240.dp, 320.dp), imageCardSize(0.75f, bounds))
        assertEquals("a wide photo", DpSize(260.dp, 130.dp), imageCardSize(2f, bounds))
        assertEquals("a panorama is cropped, never a sliver", DpSize(260.dp, 130.dp), imageCardSize(8f, bounds))
        assertEquals("a very tall strip is cropped too", DpSize(160.dp, 320.dp), imageCardSize(0.1f, bounds))
        assertEquals("unknown yet: a 4:5 card", DpSize(256.dp, 320.dp), imageCardSize(0f, bounds))
    }

    @Test
    fun `the fan reaches out only on its own side`() {
        val none = fanOverhang(width = 220f, height = 280f, angles = emptyList(), nudge = 6f)
        assertEquals(FanOverhang(0f, 0f, 0f, 0f), none)

        val user = fanOverhang(width = 220f, height = 280f, angles = fanAngles(5, leansLeft = true), nudge = 6f)
        assertTrue("the owner's fan leans left", user.left > 20f)
        assertEquals(0f, user.right, 0.01f)
        assertTrue("the tilted corners dip below the top card", user.bottom > 0f)

        val reply = fanOverhang(width = 220f, height = 280f, angles = fanAngles(5, leansLeft = false), nudge = 6f)
        assertEquals("mirrored", user.left, reply.right, 0.01f)
        assertEquals(0f, reply.left, 0.01f)
        assertEquals(user.bottom, reply.bottom, 0.01f)
    }
}
