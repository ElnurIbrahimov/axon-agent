package me.rerere.llamacpp

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FastCoresTest {

    @get:Rule
    val sys = TemporaryFolder()

    /** A /sys/devices/system/cpu with one cpuN directory per entry of [clocks]; a null clock is a
     *  core without cpufreq, as on an emulator. */
    private fun cpuDir(vararg clocks: Long?): File {
        val root = sys.newFolder("cpu")
        clocks.forEachIndexed { core, clock ->
            val dir = File(root, "cpu$core").apply { mkdirs() }
            if (clock != null) {
                File(dir, "cpufreq").apply { mkdirs() }.resolve("cpuinfo_max_freq").writeText("$clock\n")
            }
        }
        // What else lives there, none of it a core.
        File(root, "cpufreq").mkdirs()
        File(root, "cpuidle").mkdirs()
        File(root, "online").writeText("0-${clocks.size - 1}\n")
        return root
    }

    @Test
    fun `the S22 Ultra's fast cores are cpu4 to cpu7, and it computes with four threads`() {
        // Snapdragon 8 Gen 1: four A510, three A710, one X2.
        val cores = FastCores.of(cpuDir(1_785_600, 1_785_600, 1_785_600, 1_785_600, 2_496_000, 2_496_000, 2_496_000, 2_995_200))
        assertEquals(listOf(4, 5, 6, 7), cores)
        assertEquals(4, FastCores.threadsFor(cores, cpuCount = 8))
    }

    @Test
    fun `two big cores over six small ones make two threads`() {
        val cores = FastCores.of(cpuDir(1_800_000, 1_800_000, 1_800_000, 1_800_000, 1_800_000, 1_800_000, 2_400_000, 2_400_000))
        assertEquals(listOf(6, 7), cores)
        assertEquals(2, FastCores.threadsFor(cores, cpuCount = 8))
    }

    @Test
    fun `without cpufreq no core is singled out and every core counts, up to four`() {
        val cores = FastCores.of(cpuDir(null, null, null, null, null, null))
        assertEquals(emptyList<Int>(), cores)
        assertEquals(4, FastCores.threadsFor(cores, cpuCount = 6))
        assertEquals(2, FastCores.threadsFor(cores, cpuCount = 2))
    }

    @Test
    fun `no cpu directory at all is no topology`() {
        assertEquals(emptyList<Int>(), FastCores.of(File(sys.root, "missing")))
    }

    @Test
    fun `cores that all reach the same clock leave the placement to the system`() {
        assertEquals(emptyList<Int>(), FastCores.of(cpuDir(2_000_000, 2_000_000, 2_000_000, 2_000_000)))
    }

    @Test
    fun `a core whose clock cannot be read is left out, the rest still count`() {
        val cores = FastCores.of(cpuDir(1_700_000, 1_700_000, null, 2_800_000, 2_800_000))
        assertEquals(listOf(3, 4), cores)
    }

    @Test
    fun `a clock that is not a number counts as unreadable`() {
        val root = cpuDir(1_700_000, 2_800_000)
        File(root, "cpu1/cpufreq/cpuinfo_max_freq").writeText("<unknown>\n")
        assertEquals(emptyList<Int>(), FastCores.of(root))
    }

    @Test
    fun `there is always at least one thread`() {
        assertEquals(1, FastCores.threadsFor(emptyList(), cpuCount = 0))
    }
}
