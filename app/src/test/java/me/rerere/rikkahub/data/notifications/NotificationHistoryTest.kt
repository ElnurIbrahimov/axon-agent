package me.rerere.rikkahub.data.notifications

import android.app.Application
import android.app.Notification
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.room.Room
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.ai.tools.local.execTool
import me.rerere.rikkahub.data.ai.tools.local.listRecentNotificationsTool
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.service.FORWARD_MARKER
import me.rerere.rikkahub.service.RikkaNotificationListenerService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/**
 * v65 - notifications are kept 3 days in the database, so the history survives a restart:
 * written when posted, never for password/authenticator apps or apps he left out, pruned
 * after 3 days, and list_recent_notifications reads it back after the service is recreated.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NotificationHistoryTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: AppDatabase
    private lateinit var store: NotificationHistoryStore
    private var leftOut = emptySet<String>()

    @Before
    fun setUp() {
        me.rerere.rikkahub.bootRestoreGate.complete(Unit)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        store = NotificationHistoryStore(db.notificationHistoryDao()) { leftOut }
        startKoin { modules(module { single { store } }) }
    }

    @After
    fun tearDown() {
        stopKoin()
        db.close()
    }

    private fun rows() = runBlocking { db.notificationHistoryDao().since(0L, 1_000) }

    private fun entry(
        pkg: String,
        title: String,
        text: String,
        key: String = "0|$pkg|1|null|10001",
        postTimeMs: Long = NOW,
        ongoing: Boolean = false,
    ) = NotificationEntry(
        key = key, packageName = pkg, label = pkg, title = title, text = text, subText = "",
        postTimeMs = postTimeMs, actionTitles = listOf("Reply", "Mark as read"), ongoing = ongoing,
    )

    private fun posted(pkg: String, title: String, text: String, id: Int = 7, postTimeMs: Long = NOW): StatusBarNotification {
        val notification = Notification.Builder(context, "chat")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(text)
            .setSubText("Family")
            .build()
        return StatusBarNotification(pkg, pkg, id, null, 10001, 0, 0, notification, Process.myUserHandle(), postTimeMs)
    }

    private fun awaitRows(n: Int) = runBlocking {
        withTimeout(5_000) { while (db.notificationHistoryDao().since(0L, 100).size < n) delay(20) }
    }

    @Test
    fun `a posted notification is written to the history`() {
        val service = Robolectric.buildService(RikkaNotificationListenerService::class.java).create().get()
        try {
            service.onNotificationPosted(posted("com.whatsapp", "Ali", "Are you coming tonight?"))
            awaitRows(1)
            val row = rows().single()
            assertEquals("com.whatsapp", row.packageName)
            assertEquals("Ali", row.title)
            assertEquals("Are you coming tonight?", row.text)
            assertEquals("Family", row.subText)
            assertEquals(NOW, row.postTimeMs)
            assertEquals("the in-memory ring still has it", 1, service.recent.value.size)
        } finally {
            service.onDestroy()
        }
    }

    @Test
    fun `password and authenticator apps and the apps he left out are never written`() = runBlocking {
        leftOut = setOf("com.mybank.app")
        assertFalse(store.record(entry("com.authy.android", "Authy", "Code 492817")))
        assertFalse(store.record(entry("com.google.android.apps.authenticator2", "Google", "Code 113355")))
        assertFalse(store.record(entry("com.bitwarden.android", "Bitwarden", "Vault unlocked")))
        assertFalse(store.record(entry("com.mybank.app", "Bank", "Card payment 40 AZN")))
        assertTrue(store.record(entry("com.whatsapp", "Ali", "Are you coming?")))
        assertEquals(listOf("com.whatsapp"), rows().map { it.packageName })
    }

    @Test
    fun `leaving an app out forgets what was kept from it`() = runBlocking {
        store.record(entry("com.mybank.app", "Bank", "Card payment 40 AZN"))
        store.record(entry("com.whatsapp", "Ali", "Are you coming?"))
        store.forgetPackage("com.mybank.app")
        assertEquals(listOf("com.whatsapp"), rows().map { it.packageName })
    }

    @Test
    fun `updates of one notification keep each new message, not repeats or progress ticks`() = runBlocking {
        val key = "0|com.whatsapp|3|null|10001"
        store.record(entry("com.whatsapp", "Ali", "Are you coming?", key = key, postTimeMs = NOW))
        store.record(entry("com.whatsapp", "Ali", "Are you coming?", key = key, postTimeMs = NOW + 1_000))
        store.record(entry("com.whatsapp", "Ali", "I'm outside", key = key, postTimeMs = NOW + 2_000))
        val download = "0|com.android.providers.downloads|9|null|10001"
        store.record(entry("com.android.providers.downloads", "report.pdf", "10%", key = download, ongoing = true))
        store.record(entry("com.android.providers.downloads", "report.pdf", "80%", key = download, ongoing = true))
        assertEquals(listOf("Are you coming?", "I'm outside", "80%"), rows().sortedBy { it.id }.map { it.text })
    }

    @Test
    fun `entries older than 3 days are pruned`() = runBlocking {
        store.record(entry("com.whatsapp", "Ali", "Old news", key = "a", postTimeMs = NOW - 3 * DAY - 60_000))
        store.record(entry("com.whatsapp", "Ali", "Still fresh", key = "b", postTimeMs = NOW - 2 * DAY))
        assertEquals(1, store.prune(nowMs = NOW))
        assertEquals(listOf("Still fresh"), rows().map { it.text })
        assertEquals(3 * DAY, NotificationHistoryStore.RETENTION_MS)
    }

    /**
     * Wave 2 (Z1-C m2): the prune ran only at app start and in the charging-and-idle maintenance,
     * so an OTP could stay on disk past 3 days. The hourly nudge pass prunes too, before anything
     * else (nudges off or automations paused included).
     */
    @Test
    fun `the hourly nudge pass prunes entries older than 3 days`() = runBlocking {
        val now = System.currentTimeMillis()
        store.record(entry("com.bank", "Code", "Your code is 123456", key = "old", postTimeMs = now - 4L * 24 * 60 * 60 * 1000))
        store.record(entry("com.chat", "Mom", "Call me", key = "new", postTimeMs = now - 60_000))
        assertEquals(2, rows().size)

        val worker = androidx.work.testing.TestListenableWorkerBuilder<me.rerere.rikkahub.service.CommitmentNudgeWorker>(context).build()
        worker.doWork()

        assertEquals(listOf("Call me"), rows().map { it.text })
    }

    @Test
    fun `list_recent_notifications still lists them after the service is recreated`() {
        val tool = listRecentNotificationsTool(store)
        val now = System.currentTimeMillis()
        val first = Robolectric.buildService(RikkaNotificationListenerService::class.java).create().get()
        first.onListenerConnected()
        first.onNotificationPosted(posted("com.whatsapp", "Ali", "Are you coming tonight?", id = 1, postTimeMs = now - 60_000))
        first.onNotificationPosted(posted("org.telegram.messenger", "Leyla", "Call me back", id = 2, postTimeMs = now - 30_000))
        awaitRows(2)
        first.onDestroy()

        // Killed: no listener, but the stored history still answers (and says access is off).
        val offline = execTool(tool, "{}")
        assertTrue(offline, offline.contains("Are you coming tonight?") && offline.contains("Call me back"))
        assertTrue(offline, offline.contains("notification_listener_not_bound"))

        val second = Robolectric.buildService(RikkaNotificationListenerService::class.java).create().get()
        second.onListenerConnected()
        try {
            assertTrue("the new service's ring starts empty", second.recent.value.isEmpty())
            val all = Json.parseToJsonElement(execTool(tool, "{}")).jsonObject
            val texts = all.getValue("notifications").jsonArray.map { it.jsonObject.getValue("text").jsonPrimitive.content }
            assertEquals("oldest first, as the ring was", listOf("Are you coming tonight?", "Call me back"), texts)
            val oldest = all.getValue("notifications").jsonArray.first().jsonObject
            assertEquals("com.whatsapp", oldest.getValue("package").jsonPrimitive.content)
            assertEquals("Family", oldest.getValue("sub_text").jsonPrimitive.content)
            assertFalse(all.toString().contains("notification_listener_not_bound"))

            val byPackage = execTool(tool, """{"package_name":"TELEGRAM"}""")
            assertTrue(byPackage, byPackage.contains("Call me back") && !byPackage.contains("Are you coming"))
            val since = execTool(tool, """{"since_unix_ms":${now - 45_000}}""")
            assertTrue(since, since.contains("Call me back") && !since.contains("Are you coming"))
            val one = Json.parseToJsonElement(execTool(tool, """{"limit":1}""")).jsonObject
            assertEquals("the newest one", listOf("Call me back"), one.getValue("notifications").jsonArray.map { it.jsonObject.getValue("text").jsonPrimitive.content })
        } finally {
            second.onDestroy()
        }
    }

    @Test
    fun `with nothing stored the listing falls back to the ring, still without hidden apps`() {
        leftOut = setOf("com.mybank.app")
        val service = Robolectric.buildService(RikkaNotificationListenerService::class.java).create().get()
        service.onListenerConnected()
        try {
            val now = System.currentTimeMillis()
            service.onNotificationPosted(posted("com.mybank.app", "Bank", "Card payment 40 AZN", id = 1, postTimeMs = now))
            service.onNotificationPosted(posted("com.authy.android", "Authy", "Code 492817", id = 2, postTimeMs = now))
            service.onNotificationPosted(posted("com.whatsapp", "Ali", "Are you coming tonight?", id = 3, postTimeMs = now))
            awaitRows(1)
            // Nothing stored, as right after a restore: the ring answers.
            runBlocking { db.notificationHistoryDao().deleteBefore(Long.MAX_VALUE) }
            assertEquals(3, service.recent.value.size)
            val out = execTool(listRecentNotificationsTool(store), "{}")
            assertTrue(out, out.contains("Are you coming tonight?") && out.contains("total_in_buffer"))
            assertFalse("an app he left out stays hidden: $out", out.contains("Card payment"))
            assertFalse("a password/authenticator app stays hidden: $out", out.contains("492817"))
        } finally {
            service.onDestroy()
        }
    }

    @Test
    fun `an update that lands late never replaces a newer one`() = runBlocking {
        val download = "0|com.android.providers.downloads|9|null|10001"
        store.record(entry("com.android.providers.downloads", "report.pdf", "80%", key = download, postTimeMs = NOW + 2_000, ongoing = true))
        assertFalse(store.record(entry("com.android.providers.downloads", "report.pdf", "10%", key = download, postTimeMs = NOW + 1_000, ongoing = true)))
        val chat = "0|com.whatsapp|3|null|10001"
        store.record(entry("com.whatsapp", "Ali", "I'm outside", key = chat, postTimeMs = NOW + 2_000))
        assertFalse(store.record(entry("com.whatsapp", "Ali", "Are you coming?", key = chat, postTimeMs = NOW + 1_000)))
        assertEquals(listOf("80%", "I'm outside"), rows().sortedBy { it.id }.map { it.text })
    }

    @Test
    fun `group summaries and echoes of our own Telegram forwards are not kept`() {
        val service = Robolectric.buildService(RikkaNotificationListenerService::class.java).create().get()
        try {
            val summary = Notification.Builder(context, "chat")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("WhatsApp")
                .setContentText("4 messages from 2 chats")
                .setGroup("messages")
                .setGroupSummary(true)
                .build()
            service.onNotificationPosted(
                StatusBarNotification("com.whatsapp", "com.whatsapp", 1, null, 10001, 0, 0, summary, Process.myUserHandle(), NOW),
            )
            service.onNotificationPosted(posted("org.telegram.messenger", "Axon", "${FORWARD_MARKER}WhatsApp] Ali: hi", id = 2))
            service.onNotificationPosted(posted("com.whatsapp", "Ali", "Are you coming tonight?", id = 3))
            awaitRows(1)
            Thread.sleep(300) // the two skipped posts had their turn (writes run in order)
            assertEquals(listOf("Are you coming tonight?"), rows().map { it.text })
        } finally {
            service.onDestroy()
        }
    }

    @Test
    fun `one notification keeps at most its newest 20 rows`() = runBlocking {
        val key = "0|com.whatsapp|3|null|10001"
        for (i in 1..25) store.record(entry("com.whatsapp", "Family", "message $i", key = key, postTimeMs = NOW + i))
        assertEquals((6..25).map { "message $it" }, rows().sortedBy { it.postTimeMs }.map { it.text })
    }

    @Test
    fun `the prune also drops what was kept from an app he has since left out`() = runBlocking {
        store.record(entry("com.mybank.app", "Bank", "Card payment 40 AZN"))
        store.record(entry("com.whatsapp", "Ali", "Are you coming?"))
        leftOut = setOf("com.mybank.app")
        store.prune(nowMs = NOW)
        assertEquals(listOf("com.whatsapp"), rows().map { it.packageName })
    }

    @Test
    fun `an app filter finds a match behind thousands of newer rows`() {
        val now = System.currentTimeMillis()
        runBlocking { store.record(entry("com.whatsapp", "Ali", "Old but wanted", key = "w", postTimeMs = now - DAY)) }
        db.openHelper.writableDatabase.execSQL(
            "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 5100) " +
                "INSERT INTO notification_history (`key`, package_name, label, title, text, sub_text, post_time_ms, action_titles) " +
                "SELECT 'k' || i, 'com.news', 'News', 'Headline', 'story ' || i, '', ${now - 600_000} + i, '[]' FROM n",
        )
        val out = execTool(listRecentNotificationsTool(store), """{"package_name":"whatsapp"}""")
        assertTrue(out, out.contains("Old but wanted"))
    }

    @Test
    fun `an app filter matches a non-Latin app name`() {
        val now = System.currentTimeMillis()
        runBlocking {
            store.record(entry("ru.sberbankmobile", "Платёж", "Оплата 500 ₽", postTimeMs = now - 60_000).copy(label = "Сбербанк"))
            store.record(entry("com.whatsapp", "Ali", "Are you coming?", postTimeMs = now - 30_000))
        }
        for (needle in listOf("Сбербанк", "сбербанк", "Сбер")) {
            val out = execTool(listRecentNotificationsTool(store), """{"package_name":"$needle"}""")
            assertTrue("$needle: $out", out.contains("Оплата 500") && !out.contains("Are you coming"))
        }
    }

    @Test
    @SQLiteMode(SQLiteMode.Mode.LEGACY)
    fun `an app filter folds every letter of a non-Latin app name`() {
        // Capitals past the first letter: SQLite's lower() leaves them as they are. The phone's
        // bundled SQLite has no ICU, like the legacy mode here (the default native mode folds them).
        val folded = db.openHelper.readableDatabase.query("SELECT lower('ВКонтакте')").use { it.moveToFirst(); it.getString(0) }
        assertEquals("this SQLite folds ASCII only, as on the phone", "ВКонтакте", folded)
        val now = System.currentTimeMillis()
        runBlocking {
            store.record(entry("com.vkontakte.android", "Маша", "Привет из ВК", key = "vk", postTimeMs = now - 90_000).copy(label = "ВКонтакте"))
            store.record(entry("ru.vtb24.mobilebanking", "ВТБ", "Списание 200 ₽", key = "vtb", postTimeMs = now - 60_000).copy(label = "ВТБ"))
            store.record(entry("com.whatsapp", "Ali", "Are you coming?", postTimeMs = now - 30_000))
        }
        for ((needle, wanted) in listOf("вконтакте" to "Привет из ВК", "ВКОНТАКТЕ" to "Привет из ВК", "втб" to "Списание 200")) {
            val out = execTool(listRecentNotificationsTool(store), """{"package_name":"$needle"}""")
            assertTrue("$needle: $out", out.contains(wanted) && !out.contains("Are you coming"))
        }
    }

    @Test
    fun `the reported total counts only the last 3 days`() = runBlocking {
        val now = System.currentTimeMillis()
        store.record(entry("com.whatsapp", "Ali", "Stale", key = "s", postTimeMs = now - 4 * DAY))
        store.record(entry("com.whatsapp", "Ali", "Fresh", key = "f", postTimeMs = now - DAY))
        val out = Json.parseToJsonElement(execTool(listRecentNotificationsTool(store), "{}")).jsonObject
        assertEquals(1, out.getValue("total_in_history").jsonPrimitive.content.toInt())
        assertEquals(listOf("Fresh"), out.getValue("notifications").jsonArray.map { it.jsonObject.getValue("text").jsonPrimitive.content })
    }

    @Test
    fun `the apps seen in the history are offered with their names`() = runBlocking {
        store.record(entry("com.android.mms", "+994 50 000 00 00", "Code 1234").copy(label = "Messages"))
        store.record(entry("com.whatsapp", "Ali", "Hi").copy(label = "WhatsApp"))
        assertEquals(mapOf("com.android.mms" to "Messages", "com.whatsapp" to "WhatsApp"), store.seenApps())
    }

    private companion object {
        const val NOW = 1_764_600_000_000L
        const val DAY = 24L * 60 * 60 * 1000
    }
}
