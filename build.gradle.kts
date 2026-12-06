// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.android.test) apply false
}

// improve-10 M56 - run the JVM suites with a small fork pool so the gate's test stage stops
// being serial. Audit 2026-10-18 P2.2.3 - fixed at 2 instead of reading
// Runtime.availableProcessors() at configuration time (a configuration-cache input that
// changed cacheability across machines); override with RIKKAHUB_TEST_FORKS when a beefier
// CI host wants more.
subprojects {
    tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
        maxParallelForks = providers.environmentVariable("RIKKAHUB_TEST_FORKS")
            .map { it.toIntOrNull()?.coerceIn(1, 8) ?: 2 }
            .getOrElse(2)
        // Gradle's default 512 MB per fork ran out during the full Robolectric suite (2026-12-04).
        maxHeapSize = "1536m"
        // A fork that runs out of heap must fail, not wedge: on the first full Linux CI run a
        // test worker hit OutOfMemoryError and sat silent for 34 minutes until verify.sh's 60-min
        // limit killed the whole tests stage (verify-fast run 47567948154). Exiting turns that
        // into an immediate, attributable failure. Only a JVM-raised OOM triggers it; tests that
        // construct or throw OutOfMemoryError themselves are unaffected.
        jvmArgs("-XX:+ExitOnOutOfMemoryError")
        // A fresh JVM every 100 test classes. That OOM exit fired in verify-fast run 47583097200's
        // coverage re-run after 8442 of the ~9015 :app tests, near the end of what that fork had
        // to run, which points at state that piles up across test classes in one JVM (static
        // caches in the Robolectric sandbox, work tests leave running). Capping each JVM bounds
        // it whatever it is (:app runs ~16 JVMs instead of 2); it also keeps a leaked coroutine
        // from failing tests more than 100 classes later.
        forkEvery = 100
        // Robolectric downloads its Android framework jar (android-all-instrumented, ~150 MB) itself
        // when a test JVM first needs it, from robolectric.dependency.repo.url (Maven Central by
        // default), and checks it against that repository's .sha512. Maven Central answered CI
        // runners' requests for it with 429 Too Many Requests and a Retry-After of 14+ hours, which
        // failed all 373 Robolectric test classes of verify-fast run 47588665382. CI points it at
        // Google's mirror of Maven Central through ROBOLECTRIC_REPO_URL; unset, nothing changes.
        providers.environmentVariable("ROBOLECTRIC_REPO_URL").orNull?.let { url ->
            systemProperty("robolectric.dependency.repo.url", url)
        }
        // Say WHY a test failed in the log itself (assertion message + stack trace), not only the
        // exception class and line: the JUnit XML lives in a CI artifact that is not always at hand.
        testLogging {
            events(org.gradle.api.tasks.testing.logging.TestLogEvent.FAILED)
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showCauses = true
            showStackTraces = true
        }
        // FULL prints an exception's causes but never its suppressed exceptions, and that is where
        // kotlinx-coroutines-test puts what "UncaughtExceptionsBeforeTest" is about: a coroutine
        // an earlier test left running failed after that test ended. Print them (at most 5 per
        // failure, 40 lines each) so the log names the leaking code, not just the test it hit.
        addTestListener(object : TestListener {
            override fun beforeSuite(suite: TestDescriptor) {}
            override fun afterSuite(suite: TestDescriptor, result: TestResult) {}
            override fun beforeTest(testDescriptor: TestDescriptor) {}
            override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {
                result.exceptions.flatMap { it.suppressed.asList() }.take(5).forEach { suppressed ->
                    val lines = suppressed.stackTraceToString().trimEnd().lines()
                    println("    ${testDescriptor.className} > ${testDescriptor.name}, suppressed:")
                    lines.take(40).forEach { println("        $it") }
                    if (lines.size > 40) println("        ... ${lines.size - 40} more lines")
                }
            }
        })
    }
}
