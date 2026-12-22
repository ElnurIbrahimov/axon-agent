package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A deleted memory leaves the "About the user" profile: its sentences are cut on the spot, with no
 * model call, and the next daily build is told what was deleted.
 */
class UserProfileForgetTest {

    @Test
    fun `synthesis prompt names what he deleted, at most twenty`() {
        val plain = buildUserProfileSynthesisPrompt(listOf("User lives in Baku"), "Lives in Baku.")
        assertFalse(plain.contains("deleted"))

        val prompt = buildUserProfileSynthesisPrompt(
            memories = listOf("User lives in Baku"),
            currentProfile = "Lives in Baku. Relocating to Bavaria.",
            removed = (1..25).map { "User is moving to city $it" },
        )
        assertTrue(prompt.contains("The user deleted these. Take them out, and anything that only repeats them:\n- User is moving to city 1\n"))
        assertTrue(prompt.contains("- User is moving to city 20\n"))
        assertFalse(prompt.contains("city 21"))
        assertTrue("the memories still follow", prompt.indexOf("- User lives in Baku") > prompt.indexOf("city 20"))
    }

    @Test
    fun `the sentence that said it goes and the others stay as they are`() {
        val profile = "Lives in Baku. Is moving to Munich. Runs version 5.5 of everything!\n- Likes tea\n- Has two cats"
        assertEquals(
            "Lives in Baku. Runs version 5.5 of everything!\n- Likes tea\n- Has two cats",
            forgetInProfile(profile, "User is moving to Munich", listOf("User lives in Baku", "User likes tea")),
        )
        assertEquals(
            "a line of a list goes with its line break",
            "Lives in Baku. Is moving to Munich. Runs version 5.5 of everything!\n- Has two cats",
            forgetInProfile(profile, "User likes tea", listOf("User lives in Baku")),
        )
    }

    @Test
    fun `what a memory that is left still says stays`() {
        val kept = listOf("User lives in Berlin with two cats")
        assertEquals(
            "Lives in Berlin.",
            forgetInProfile("Lives in Berlin. Is moving to Munich.", "User lives in Berlin and is moving to Munich", kept),
        )
        val untouched = "Lives in Berlin.  Two cats. "
        assertEquals("nothing to take out: not a character changes", untouched, forgetInProfile(untouched, "User lives in Berlin", kept))
    }

    @Test
    fun `a fact whose words other memories use one by one still goes`() {
        val kept = listOf("User visited Munich last year", "User is moving the piano")
        assertEquals(
            "Visited Munich last year.",
            forgetInProfile("Is moving to Munich. Visited Munich last year.", "User is moving to Munich", kept),
        )
    }

    @Test
    fun `a long memory is matched sentence by sentence`() {
        val deleted = "User is moving to Munich. The new flat has a balcony and a small kitchen. The lease starts in autumn."
        assertEquals("Speaks three languages.", forgetInProfile("Moving to Munich. Speaks three languages.", deleted, emptyList()))
    }

    @Test
    fun `an ending does not hide the word`() {
        assertEquals(
            "Живёт в Баку.",
            forgetInProfile(
                "Живёт в Баку. Собирается жить в Мюнхене.",
                "Пользователь переезжает в Мюнхен",
                listOf("Пользователь живёт в Баку"),
            ),
        )
    }

    @Test
    fun `a profile that said nothing else is empty`() {
        assertEquals("", forgetInProfile("Moving to Munich.", "User is moving to Munich", emptyList()))
    }
}
