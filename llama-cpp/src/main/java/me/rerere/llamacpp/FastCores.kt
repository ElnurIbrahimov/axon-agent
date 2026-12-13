package me.rerere.llamacpp

import java.io.File
import java.io.IOException

/**
 * The cores llama.cpp computes on. A phone's CPU has clusters of cores at different speeds, and a
 * matrix product split across threads finishes with its slowest thread, so a thread on a small core
 * holds the others back. The fast cores are the cores whose top clock (cpufreq's
 * `cpuinfo_max_freq`) is above the slowest cluster's: cpu4 to cpu7 on the S22 Ultra's Snapdragon
 * 8 Gen 1, whose four small cores are cpu0 to cpu3. A phone with more of them than
 * [MAX_THREADS] keeps the fastest: ggml hands a strict mask's cores to its threads in ascending
 * order, so with five fast cores and four threads the top core (the prime core, cpu7 on a
 * Snapdragon 8 Gen 2 or 3) was the one left out.
 */
object FastCores {

    /** At most this many threads whatever the core count: writing a reply is bound by memory
     *  bandwidth, which four fast cores already take, so a fifth thread would mostly wait. */
    const val MAX_THREADS = 4

    /** Where Linux describes each core. */
    private const val CPU_DIR = "/sys/devices/system/cpu"

    /** This device's fast cores, read once. */
    val onThisDevice: List<Int> by lazy { of(File(CPU_DIR)) }

    /**
     * The fast cores of the CPU [cpuDir] (/sys/devices/system/cpu) describes, at most [MAX_THREADS],
     * lowest first. Empty when no clock can be read (an emulator has no cpufreq) or every core
     * reaches the same one: then no core is singled out and the system places the threads.
     */
    fun of(cpuDir: File): List<Int> = fastest(maxClocks(cpuDir))

    /** The threads to compute with: one for each fast core, or for each core when none is known, at
     *  most [MAX_THREADS]. */
    fun threadsFor(fastCores: List<Int>, cpuCount: Int): Int =
        (if (fastCores.isEmpty()) cpuCount else fastCores.size).coerceIn(1, MAX_THREADS)

    /** Each core's top clock in kHz, by core number, for the cores whose clock can be read. */
    internal fun maxClocks(cpuDir: File): Map<Int, Long> =
        cpuDir.listFiles().orEmpty()
            .mapNotNull { coreNumber(it.name) }
            .mapNotNull { core -> readClock(File(cpuDir, "cpu$core/cpufreq/cpuinfo_max_freq"))?.let { core to it } }
            .toMap()

    /**
     * The cores above the slowest top clock among [maxClocks], lowest first. Of more than
     * [MAX_THREADS], the ones with the highest top clock, and of two with the same clock the
     * higher-numbered one, which on a phone is the bigger core.
     */
    internal fun fastest(maxClocks: Map<Int, Long>): List<Int> {
        val slowest = maxClocks.values.minOrNull() ?: return emptyList()
        return maxClocks.filterValues { it > slowest }.entries
            .sortedWith(compareByDescending<Map.Entry<Int, Long>> { it.value }.thenByDescending { it.key })
            .take(MAX_THREADS)
            .map { it.key }
            .sorted()
    }

    /** N for a directory named cpuN; null for anything else there (cpufreq, cpuidle, online...). */
    private fun coreNumber(name: String): Int? {
        val digits = name.removePrefix("cpu")
        return if (digits.length < name.length && digits.isNotEmpty() && digits.all(Char::isDigit)) digits.toIntOrNull() else null
    }

    /** A positive clock from [file], or null when it is missing or cannot be read: an unknown core
     *  is simply left out. */
    private fun readClock(file: File): Long? =
        try {
            file.readText().trim().toLongOrNull()?.takeIf { it > 0 }
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        }
}
