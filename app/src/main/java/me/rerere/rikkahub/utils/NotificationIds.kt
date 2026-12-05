package me.rerere.rikkahub.utils

/**
 * One place for fixed notification ids, so two features never share one. Two did: the nightly
 * memory reminder reused the safe-backup "backup shrank" warning's id (742_002), so either could
 * silently replace the other, and the trigger-filter notice (50_999) sat inside the budget-alert
 * range. New fixed ids go here; [FIXED] is checked for clashes by a test.
 */
object NotificationIds {
    const val SAFE_BACKUP = 742_001
    const val SAFE_BACKUP_SHRANK = 742_002
    const val MEMORY_DREAM = 742_003
    const val TRIGGER_FILTER_UNAVAILABLE = 49_999

    /** Budget alerts use `BUDGET_ALERT_BASE + (conversation hash and BUDGET_ALERT_MASK)`. */
    const val BUDGET_ALERT_BASE = 50_000
    const val BUDGET_ALERT_MASK = 0x3FFF
    val BUDGET_ALERT_RANGE = BUDGET_ALERT_BASE..(BUDGET_ALERT_BASE + BUDGET_ALERT_MASK)

    /**
     * A background run's foreground notice: `BACKGROUND_RUN_BASE + (work id hash and MASK)`.
     * Every run shared 2003, so two at once had one notice, and the first to finish took the
     * other's away.
     */
    const val BACKGROUND_RUN_BASE = 2_100_000
    const val BACKGROUND_RUN_MASK = 0xFFF
    val BACKGROUND_RUN_RANGE = BACKGROUND_RUN_BASE..(BACKGROUND_RUN_BASE + BACKGROUND_RUN_MASK)

    fun backgroundRun(workId: java.util.UUID): Int = BACKGROUND_RUN_BASE + (workId.hashCode() and BACKGROUND_RUN_MASK)

    val FIXED: List<Int> = listOf(SAFE_BACKUP, SAFE_BACKUP_SHRANK, MEMORY_DREAM, TRIGGER_FILTER_UNAVAILABLE)
}
