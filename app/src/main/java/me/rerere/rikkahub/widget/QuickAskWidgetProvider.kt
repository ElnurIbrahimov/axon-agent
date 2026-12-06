package me.rerere.rikkahub.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.rerere.rikkahub.ACTION_OPEN_RUNS
import me.rerere.rikkahub.R
import me.rerere.rikkahub.QuickActionGatewayActivity
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.CommitmentDao
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.EXTRA_OPEN_COMMITMENTS
import me.rerere.rikkahub.ui.activity.QuickAskActivity
import me.rerere.rikkahub.ui.components.ui.namedGreetingRes
import me.rerere.rikkahub.ui.pages.commitments.CommitmentsVM
import me.rerere.rikkahub.ui.pages.commitments.DueWhen
import me.rerere.rikkahub.ui.pages.commitments.dueWhen
import me.rerere.rikkahub.utils.toLocalString
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

/**
 * Home-screen widget, "Today at a glance": a sheet of Clay paper with a serif greeting, the next
 * thing due, a sage dot while an agent runs, the most recent chat, and two pills: Ask (the quick
 * ask window) and Today. Short sizes drop rows instead of clipping the pills ([WidgetSize]).
 * Refreshed when a turn finishes or is stopped, and every 30 minutes for the greeting and the
 * due line.
 */
class QuickAskWidgetProvider : AppWidgetProvider(), KoinComponent {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val pending = goAsync()
        // While a staged restore or the pre-update copy runs, the widget is drawn without its
        // live rows ([widgetSnapshot] is null), so this broadcast is not held open for the whole
        // copy; it is drawn again once the gate opens.
        if (!bootRestoreGate.isCompleted) {
            val appContext = context.applicationContext
            CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
                bootRestoreGate.await()
                notifyStateChanged(appContext)
            }
        }
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val snapshot = runCatching { widgetSnapshot(context) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
                appWidgetIds.forEach { widgetId ->
                    appWidgetManager.updateAppWidget(widgetId, render(context, appWidgetManager, widgetId, snapshot))
                }
            } finally {
                pending.finish()
            }
        }
    }

    /** A resize below API 31 picks its rows from the new height; 31+ chooses from the size map itself. */
    override fun onAppWidgetOptionsChanged(context: Context, appWidgetManager: AppWidgetManager, appWidgetId: Int, newOptions: Bundle) {
        onUpdate(context, appWidgetManager, intArrayOf(appWidgetId))
    }

    private fun render(context: Context, manager: AppWidgetManager, widgetId: Int, snapshot: WidgetSnapshot?): RemoteViews =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            RemoteViews(
                WidgetSize.entries.associate { size ->
                    SizeF(WIDGET_MIN_WIDTH_DP, size.fromHeightDp.toFloat()) to views(context, snapshot, size)
                },
            )
        } else {
            val height = manager.getAppWidgetOptions(widgetId).getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT)
            views(context, snapshot, widgetSizeFor(height))
        }

    private fun views(context: Context, snapshot: WidgetSnapshot?, size: WidgetSize): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.quick_ask_widget)
        views.setOnClickPendingIntent(R.id.widget_quick_ask, quickAskIntent(context))
        views.setOnClickPendingIntent(R.id.widget_today, todayIntent(context))
        views.setOnClickPendingIntent(R.id.widget_greeting, todayIntent(context))
        views.setOnClickPendingIntent(R.id.widget_next_due, commitmentsIntent(context))
        views.setOnClickPendingIntent(R.id.widget_status, runsIntent(context))
        views.setOnClickPendingIntent(R.id.widget_running_dot, runsIntent(context))
        val shown = if (size == WidgetSize.MINI) View.GONE else View.VISIBLE
        views.setViewVisibility(R.id.widget_header, shown)
        views.setViewVisibility(R.id.widget_next_due, shown)
        if (snapshot != null) {
            views.setTextViewText(R.id.widget_greeting, snapshot.greeting)
            views.setTextViewText(R.id.widget_status, snapshot.statusText)
            views.setViewVisibility(R.id.widget_running_dot, if (snapshot.running) View.VISIBLE else View.GONE)
            views.setTextViewText(R.id.widget_next_due, snapshot.nextDue ?: context.getString(R.string.widget_nothing_due))
            views.setTextViewText(R.id.widget_recent, snapshot.recentTitle.orEmpty())
            snapshot.recentConversationId?.let { id ->
                views.setOnClickPendingIntent(R.id.widget_recent, recentChatIntent(context, id))
            }
        }
        val showRecent = size == WidgetSize.TALL && !snapshot?.recentTitle.isNullOrBlank()
        views.setViewVisibility(R.id.widget_recent, if (showRecent) View.VISIBLE else View.GONE)
        return views
    }

    private data class WidgetSnapshot(
        val greeting: String,
        val statusText: String,
        val running: Boolean,
        val nextDue: String?,
        val recentTitle: String?,
        val recentConversationId: String?,
    )

    /** Null until the restore gate opens: reading the chat service before then would open the database early. */
    private suspend fun widgetSnapshot(context: Context): WidgetSnapshot? {
        if (!bootRestoreGate.isCompleted) return null
        // Load-guarded read: the placeholder settings matched no
        // conversations and blanked the widget's recent-chat row on cold widget updates.
        val settings = get<SettingsStore>().settingsFlowRaw.first()
        val generating = get<ChatService>().generatingConversationIds().size
        val recent = get<ConversationRepository>()
            .getRecentConversations(settings.assistantId, limit = 1)
            .firstOrNull()
        val statusText = if (generating > 0) {
            context.getString(R.string.widget_status_generating, generating)
        } else {
            context.getString(R.string.widget_status_idle)
        }
        val name = settings.displaySetting.userNickname.ifBlank { context.getString(R.string.user_default_name) }
        return WidgetSnapshot(
            greeting = context.getString(namedGreetingRes(Calendar.getInstance().get(Calendar.HOUR_OF_DAY)), name),
            statusText = statusText,
            running = generating > 0,
            nextDue = nextDueLine(context),
            recentTitle = recent?.title?.takeIf { it.isNotBlank() },
            recentConversationId = recent?.id?.toString(),
        )
    }

    /** "Due today · Call Ilqar"; null when nothing open has a date (or the ledger can't be read). */
    private suspend fun nextDueLine(context: Context): String? {
        val rows = try {
            get<CommitmentDao>().activeOnce()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "widget: commitments not read", e)
            return null
        }
        val next = CommitmentsVM.nextDue(rows) ?: return null
        val dueAt = next.dueAt ?: return null
        val zone = ZoneId.systemDefault()
        val date = Instant.ofEpochMilli(dueAt).atZone(zone).toLocalDate()
        val today = LocalDate.now(zone)
        val day = date.toLocalString(includeYear = date.year != today.year)
        val whenText = when (dueWhen(date, today)) {
            DueWhen.OVERDUE -> context.getString(R.string.commitments_due_overdue)
            DueWhen.TODAY -> context.getString(R.string.commitments_due_today)
            DueWhen.TOMORROW -> context.getString(R.string.commitments_due_tomorrow)
            DueWhen.LATER -> day
        }
        return context.getString(R.string.widget_next_due, whenText, next.text)
    }

    companion object {
        private const val TAG = "QuickAskWidget"

        internal const val REQUEST_WIDGET_QUICK_ASK = 4201
        internal const val REQUEST_WIDGET_TODAY = 4202
        internal const val REQUEST_WIDGET_RECENT_CHAT = 4203
        internal const val REQUEST_WIDGET_COMMITMENTS = 4204
        internal const val REQUEST_WIDGET_RUNS = 4205

        /**
         * The Today pill's deep link: RouteActivity opens the Today page when this extra is set.
         * (Read by RouteActivity's deep-link table; until it is, the pill opens the app.)
         */
        const val EXTRA_OPEN_TODAY = "openToday"

        /**
         * The size map is keyed by height alone: every entry claims the same token width, so a
         * launcher that reports a 3-cell widget a little under its minWidth still picks by height.
         */
        private const val WIDGET_MIN_WIDTH_DP = 1f

        internal fun quickAskIntent(context: Context): PendingIntent {
            val intent = Intent(context, QuickAskActivity::class.java)
            return PendingIntent.getActivity(
                context,
                REQUEST_WIDGET_QUICK_ASK,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /** Today replaces the old Voice button: voice is not part of Axon. */
        internal fun todayIntent(context: Context): PendingIntent {
            val intent = Intent(context, RouteActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                putExtra(EXTRA_OPEN_TODAY, true)
            }
            return PendingIntent.getActivity(
                context,
                REQUEST_WIDGET_TODAY,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /** The due line opens the commitment ledger (the deep link the nudge notification uses). */
        internal fun commitmentsIntent(context: Context): PendingIntent {
            val intent = Intent(context, RouteActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                putExtra(EXTRA_OPEN_COMMITMENTS, true)
            }
            return PendingIntent.getActivity(
                context,
                REQUEST_WIDGET_COMMITMENTS,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /** The running status (and its sage dot) opens Runs, through the non-exported gateway (own-process nonce). */
        internal fun runsIntent(context: Context): PendingIntent {
            val intent = Intent(context, QuickActionGatewayActivity::class.java).apply {
                action = ACTION_OPEN_RUNS
            }
            return PendingIntent.getActivity(
                context,
                REQUEST_WIDGET_RUNS,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        internal fun recentChatIntent(context: Context, conversationId: String): PendingIntent {
            val intent = Intent(context, RouteActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                putExtra("conversationId", conversationId)
            }
            return PendingIntent.getActivity(
                context,
                REQUEST_WIDGET_RECENT_CHAT,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * Re-render every placed widget; called when a turn finishes or is
         * stopped, so the status line reflects reality without a polling schedule.
         */
        internal fun notifyStateChanged(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, QuickAskWidgetProvider::class.java))
            if (ids.isEmpty()) return
            context.sendBroadcast(
                Intent(context, QuickAskWidgetProvider::class.java).apply {
                    action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
                },
            )
        }
    }
}

/**
 * Which rows fit: [MINI] is the two pills alone; [REGULAR] adds the greeting row and the next due
 * line; [TALL] adds the most recent chat. [fromHeightDp] is the smallest height each one needs.
 */
internal enum class WidgetSize(val fromHeightDp: Int) {
    MINI(0),
    REGULAR(92),
    TALL(170),
}

/** The rows a widget [heightDp] tall can show; an unknown height (0) gets the regular set. */
internal fun widgetSizeFor(heightDp: Int): WidgetSize = when {
    heightDp <= 0 -> WidgetSize.REGULAR
    heightDp >= WidgetSize.TALL.fromHeightDp -> WidgetSize.TALL
    heightDp >= WidgetSize.REGULAR.fromHeightDp -> WidgetSize.REGULAR
    else -> WidgetSize.MINI
}
