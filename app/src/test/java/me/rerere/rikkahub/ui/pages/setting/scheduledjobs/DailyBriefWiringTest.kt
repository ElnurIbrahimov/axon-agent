package me.rerere.rikkahub.ui.pages.setting.scheduledjobs

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the Daily brief preset wiring: screen entry point, VM creation path, builder contract. */
class DailyBriefWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `starter row and dialog are wired in the scheduled jobs screen`() {
        val screen = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/scheduledjobs/ScheduledJobsScreen.kt").readText().replace("\r\n", "\n")
        assertTrue(screen.contains("R.string.scheduled_jobs_brief_card_title"))
        assertTrue(screen.contains("DailyBriefStarterRow(onClick = { showBriefDialog = true })"))
        assertTrue(screen.contains("vm.createDailyBrief(briefHour, briefMinute, briefCity, briefEnableCalendar, briefEnableWeather, briefJobName)"))
        assertTrue(screen.contains("val briefJobName = stringResource(R.string.scheduled_jobs_brief_card_title)"))
        assertTrue(screen.contains("TimePickerDialog("))
    }

    @Test
    fun `view model creates and schedules through the cron machinery`() {
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/scheduledjobs/ScheduledJobsViewModel.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("fun createDailyBrief("))
        assertTrue(vm.contains("DailyBriefJob.build("))
        assertTrue(vm.contains("repository.upsert(job)"))
        assertTrue(vm.contains("scheduler.cancel(job.id)"))
        assertTrue(vm.contains("scheduler.schedule(job)"))
        assertTrue(vm.contains("LocalToolOption.Calendar"))
        assertTrue(vm.contains("LocalToolOption.Weather"))
    }

    @Test
    fun `preset builder keeps the stable id and skip catchup`() {
        val brief = repoFile("app/src/main/java/me/rerere/rikkahub/data/brief/DailyBriefJob.kt").readText().replace("\r\n", "\n")
        assertTrue(brief.contains("const val JOB_ID = \"daily-brief\""))
        assertTrue(brief.contains("catchup = \"skip\""))
        assertTrue(brief.contains("mode = \"llm\""))
        // UI-04: the display name arrives localized from the caller, never hardcoded here.
        assertTrue(brief.contains("name: String,"))
        assertTrue(brief.contains("name = name,"))
    }
}
