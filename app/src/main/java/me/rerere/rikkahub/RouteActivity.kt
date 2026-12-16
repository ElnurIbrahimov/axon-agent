package me.rerere.rikkahub

import androidx.compose.material3.LoadingIndicator
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.core.graphics.drawable.toDrawable
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.dokar.sonner.rememberToasterState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.rerere.rikkahub.assist.ScreenContextCapture
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.DEFAULT_CODEX_PROVIDER_ID
import me.rerere.rikkahub.data.datastore.DEFAULT_GEMINI_OAUTH_PROVIDER_ID
import me.rerere.rikkahub.data.db.DatabaseMigrationTracker
import me.rerere.rikkahub.data.db.MigrationState
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.activity.SafeModeActivity
import me.rerere.rikkahub.security.blocksScreenContext
import me.rerere.rikkahub.security.isTrustedQuickActionCaller
import me.rerere.rikkahub.security.providerSettingsAllowed
import me.rerere.rikkahub.security.quickActionRefused
import me.rerere.rikkahub.ui.ConfigureAppImageLoader
import me.rerere.rikkahub.ui.components.RestoreGate
import me.rerere.rikkahub.ui.components.ui.AccessibilityRequiredDialog
import me.rerere.rikkahub.ui.components.ui.TTSController
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalASRState
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalSharedTransitionScope
import me.rerere.rikkahub.ui.context.LocalTTSState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.components.ui.AppToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.hooks.PageTransitions
import me.rerere.rikkahub.ui.hooks.pageFrameDecorator
import me.rerere.rikkahub.ui.theme.AppMotion
import me.rerere.rikkahub.ui.theme.LocalThemeReveal
import me.rerere.rikkahub.ui.theme.rememberThemeRevealState
import me.rerere.rikkahub.ui.theme.themeReveal
import me.rerere.rikkahub.ui.hooks.readBooleanPreference
import me.rerere.rikkahub.ui.hooks.readColorMode
import me.rerere.rikkahub.ui.hooks.readStringPreference
import me.rerere.rikkahub.ui.hooks.rememberCustomTtsState
import me.rerere.rikkahub.ui.hooks.rememberCustomAsrState
import me.rerere.rikkahub.ui.pages.assistant.AssistantPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantBasicPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantCompanionPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantDetailPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantExtensionsPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantLocalToolPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantMcpPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantMemoryPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantPromptPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantRequestPage
import me.rerere.rikkahub.ui.pages.backup.BackupPage
import me.rerere.rikkahub.ui.pages.chat.ChatPage
import me.rerere.rikkahub.ui.pages.debug.DebugPage
import me.rerere.rikkahub.ui.pages.developer.DeveloperPage
import me.rerere.rikkahub.ui.pages.extensions.PromptPage
import me.rerere.rikkahub.ui.pages.extensions.QuickMessagesPage
import me.rerere.rikkahub.ui.pages.extensions.skills.SkillDetailPage
import me.rerere.rikkahub.ui.pages.extensions.skills.SkillsPage
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceDetailPage
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceFileEditorPage
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspacePage
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalPage
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.rikkahub.ui.pages.library.LibraryPage
import me.rerere.rikkahub.ui.pages.library.LibraryTab
import me.rerere.rikkahub.ui.pages.personal.MePage
import me.rerere.rikkahub.ui.pages.personal.MeTab
import me.rerere.rikkahub.ui.pages.today.HubTab
import me.rerere.rikkahub.ui.pages.today.TodayHubPage
import me.rerere.rikkahub.ui.pages.imggen.ImageGenPage
import me.rerere.rikkahub.ui.pages.log.LogPage
import me.rerere.rikkahub.ui.pages.search.SearchPage
import me.rerere.rikkahub.ui.pages.setting.SettingAboutPage
import me.rerere.rikkahub.ui.pages.setting.SettingAccessibilityPage
import me.rerere.rikkahub.ui.pages.setting.SettingNotificationsPage
import me.rerere.rikkahub.ui.pages.setting.SettingPermissionsPage
import me.rerere.rikkahub.ui.pages.setting.SettingPreferencesNotificationPage
import me.rerere.rikkahub.ui.pages.setting.SettingPreferencesGeneralPage
import me.rerere.rikkahub.ui.pages.setting.SettingPreferencesNetworkPage
import me.rerere.rikkahub.ui.pages.setting.SettingPreferencesUIPage
import me.rerere.rikkahub.ui.pages.setting.SettingThemePage
import me.rerere.rikkahub.ui.pages.setting.SettingFilesPage
import me.rerere.rikkahub.ui.pages.setting.SettingMcpPage
import me.rerere.rikkahub.ui.pages.setting.mcp.McpServerDetailPage
import me.rerere.rikkahub.ui.pages.setting.SettingModelPage
import me.rerere.rikkahub.ui.pages.setting.SettingPage
import me.rerere.rikkahub.ui.pages.setting.SettingProviderDetailPage
import me.rerere.rikkahub.ui.pages.setting.SettingProviderPage
import me.rerere.rikkahub.ui.pages.setting.SettingSearchDetailPage
import me.rerere.rikkahub.ui.pages.setting.SettingSearchPage
import me.rerere.rikkahub.ui.pages.setting.SettingsGroupPage
import me.rerere.rikkahub.ui.pages.setting.SettingsSearchPage
import me.rerere.rikkahub.ui.pages.setting.SettingAssistPage
import me.rerere.rikkahub.ui.pages.setting.SettingSpeechPage
import me.rerere.rikkahub.ui.pages.setting.SettingVideoGenPage
import me.rerere.rikkahub.ui.pages.setting.SettingTelegramPage
import me.rerere.rikkahub.ui.pages.setting.SettingWebPage
import me.rerere.rikkahub.ui.pages.share.handler.ShareHandlerPage
import me.rerere.rikkahub.ui.pages.stats.StatsPage
import me.rerere.rikkahub.ui.pages.webview.WebViewPage
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.AxonTheme
import me.rerere.rikkahub.ui.theme.isAppDark
import me.rerere.rikkahub.utils.CrashHandler
import me.rerere.rikkahub.utils.isSafeConversationId
import me.rerere.rikkahub.utils.openUsageAccessSettings
import me.rerere.rikkahub.utils.resolveInitialChatStack
import okhttp3.OkHttpClient
import org.koin.android.ext.android.inject
import org.koin.compose.koinInject
import android.content.ClipboardManager
import android.widget.Toast
import kotlin.uuid.Uuid

private const val TAG = "RouteActivity"

// Wire-up round - quick entry points (shortcuts / widget / QS tile).
const val ACTION_QUICK_ASK = "me.rerere.rikkahub.action.QUICK_ASK"
const val ACTION_NEW_CHAT = "me.rerere.rikkahub.action.NEW_CHAT"
/** Pre-filled text for the quick-ask dialog (external RUN_CHAT). */
const val EXTRA_QUICK_ASK_PREFILL = "me.rerere.rikkahub.extra.QUICK_ASK_PREFILL"
const val ACTION_ASK_CLIPBOARD = "me.rerere.rikkahub.action.ASK_CLIPBOARD"
const val ACTION_VOICE = "me.rerere.rikkahub.action.VOICE"
const val ACTION_SCREEN_CONTEXT = "me.rerere.rikkahub.action.SCREEN_CONTEXT"

/** Phase 4 - recorder notification tap: stop the session and open the review sheet. */
const val ACTION_OPEN_RECORD_REVIEW = "me.rerere.rikkahub.action.OPEN_RECORD_REVIEW"
const val ACTION_OPEN_RUNS = "me.rerere.rikkahub.action.OPEN_RUNS"
const val ACTION_OPEN_SCHEDULED_JOBS = "me.rerere.rikkahub.action.OPEN_SCHEDULED_JOBS"
/** The safe-backup attention notification opens the backup screen. */
const val ACTION_OPEN_BACKUP = "me.rerere.rikkahub.action.OPEN_BACKUP"
const val EXTRA_QUICK_ASK_TEXT = "quick_ask_text"

class RouteActivity : ComponentActivity() {
    companion object {
        const val EXTRA_OPEN_CODEX_SETTINGS = "open_codex_settings"
        const val EXTRA_OPEN_GEMINI_SETTINGS = "open_gemini_settings"
    }

    private val okHttpClient by inject<OkHttpClient>()
    private val settingsStore by inject<SettingsStore>()
    private val filesManager by inject<FilesManager>()

    /** Phase 3 - actionable accessibility setup prompt (screen-context capture failure). */
    private val showAccessibilityDialog = androidx.compose.runtime.mutableStateOf(false)

    /** The folder a damaged chat database was moved to, while he has not acknowledged it. */
    private val databaseSetAside = androidx.compose.runtime.mutableStateOf<String?>(null)
    // State, so the damaged-database notice can see which screens are open (setAsideNoticeShows).
    // The back stack is itself snapshot state (NavBackStack is a StateObject): this holds the
    // reference, set once it exists, not a plain mutable list. Internal so a test can stand in a
    // stack and drive real intents through handleIntent without composing every page.
    @Suppress("MutableCollectionMutableState")
    internal var navStack: NavBackStack<NavKey>? by mutableStateOf(null)
    private val pendingIntents = ArrayDeque<Intent>()

    // Volume key listener registry — last registered handler wins
    internal val volumeKeyListeners = mutableListOf<(isVolumeUp: Boolean) -> Boolean>()

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val isVolumeUp = when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> true
                KeyEvent.KEYCODE_VOLUME_DOWN -> false
                else -> return super.dispatchKeyEvent(event)
            }
            if (volumeKeyListeners.lastOrNull()?.invoke(isVolumeUp) == true) return true
        }
        return super.dispatchKeyEvent(event)
    }

    // Apply the screenshot/recents shield on every resume so a toggle
    // takes effect as soon as the user returns to the app. The raw flow waits for real
    // disk data (never the fresh-process placeholder).
    override fun onResume() {
        super.onResume()
        lifecycleScope.launch {
            // A staged restore may still be swapping the settings file in: a store opened now
            // would keep the old one and write it back over the restored settings.
            bootRestoreGate.await()
            runCatching {
                val secure = settingsStore.settingsFlowRaw.first().displaySetting.secureWindow
                if (secure) {
                    window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                }
                // Settings an update could not fully read: the readable part was kept, the old
                // value was kept aside, and the owner hears about it once.
                val rescued = settingsStore.takeRescueNotice()
                if (rescued.isNotEmpty()) {
                    Toast.makeText(
                        this@RouteActivity,
                        getString(R.string.settings_rescued_notice, rescued.joinToString()),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
        // A damaged chat database was set aside, not deleted: he hears about it until he says so.
        lifecycleScope.launch {
            databaseSetAside.value = withContext(Dispatchers.IO) {
                me.rerere.rikkahub.data.db.CorruptDatabaseQuarantine.pendingNotice(this@RouteActivity)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The bars follow the app's own colour mode, not the phone's: enableEdgeToEdge re-runs
        // this check on every configuration change, so it reads the stored mode each time.
        val appDark = { res: Resources ->
            val systemDark = (res.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            isAppDark(readColorMode(), systemDark)
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT, appDark),
            // The library's default navigation scrims, used below API 29 only.
            navigationBarStyle = SystemBarStyle.auto(
                Color.argb(0xe6, 0xFF, 0xFF, 0xFF),
                Color.argb(0x80, 0x1b, 0x1b, 0x1b),
                appDark,
            ),
        )
        disableNavigationBarContrast()
        window.setBackgroundDrawable(
            getColor(if (appDark(resources)) R.color.axon_paper_dark else R.color.axon_paper_light).toDrawable()
        )
        super.onCreate(savedInstanceState)
        if (CrashHandler.hasCrashed(this)) {
            startActivity(Intent(this, SafeModeActivity::class.java))
            finish()
            return
        }
        if (savedInstanceState == null) {
            handleIntent(intent)
        }
        setContent {
            AxonTheme {
                // enableEdgeToEdge turns the navigation bar scrim back on with each
                // configuration change; keep it off, as onCreate set it.
                val configuration = LocalConfiguration.current
                LaunchedEffect(configuration) { disableNavigationBarContrast() }
                // The window takes the resolved page colour, so black mode and the other presets
                // match it behind transitions and the keyboard, not only Clay's paper.
                val pageBackground = MaterialTheme.colorScheme.background
                LaunchedEffect(pageBackground) { window.setBackgroundDrawable(pageBackground.toArgb().toDrawable()) }
                // A staged restore renames the database file; composing the
                // routes before it lands opens the old inode. RestoreGate holds the composition
                // (and therefore every DAO it could reach) until the swap has settled.
                RestoreGate {
                    // Application-wide image infrastructure has its
                    // own home now (ui/AppImageLoader.kt); this activity only routes. Inside the
                    // gate: the HTTP client opens the settings store (proxy settings).
                    ConfigureAppImageLoader(okHttpClient)
                    AppRoutes()

                    if (showAccessibilityDialog.value) {
                        AccessibilityRequiredDialog(
                            onOpenSetup = {
                                showAccessibilityDialog.value = false
                                navStack?.add(Screen.SettingAccessibility)
                            },
                            onDismiss = { showAccessibilityDialog.value = false },
                        )
                    }

                    // Leaving the salvage browser: a merge there may have ended the notice, so the
                    // disk decides again instead of the name kept from the last resume.
                    val salvageOpen = salvageBrowserOpen(navStack.orEmpty())
                    LaunchedEffect(salvageOpen) {
                        if (!salvageOpen) {
                            databaseSetAside.value = withContext(Dispatchers.IO) {
                                me.rerere.rikkahub.data.db.CorruptDatabaseQuarantine.pendingNotice(this@RouteActivity)
                            }
                        }
                    }
                    // Hidden while the set-aside copy is open in a salvage browser: he is already on it.
                    databaseSetAside.value?.takeIf { setAsideNoticeShows(navStack) }?.let { folder ->
                        me.rerere.rikkahub.ui.components.ui.DatabaseSetAsideDialog(
                            folder = folder,
                            onOpenBackup = {
                                me.rerere.rikkahub.data.db.CorruptDatabaseQuarantine.clearNotice(this@RouteActivity)
                                databaseSetAside.value = null
                                navStack?.add(Screen.Backup)
                            },
                            onMerge = { mergeFromSetAside(folder) },
                            onAcknowledge = {
                                me.rerere.rikkahub.data.db.CorruptDatabaseQuarantine.clearNotice(this@RouteActivity)
                                databaseSetAside.value = null
                            },
                            // Closed without an answer: hidden for now, asked again on the next return.
                            onDismissRequest = { databaseSetAside.value = null },
                        )
                    }
                }
            }
        }
    }

    /**
     * Opens the set-aside database in [folder] in the Backup Browser, as a trusted copy, so he can
     * pick the chats to merge back. The copy is zipped on IO; the set-aside files are only read.
     * The note is never cleared here: the dialog is his only way back to the copy, so only a merge
     * that brought chats back (BackupBrowser), Got it or Open backup ends it. A listing that fails
     * or a back press leaves it, and he is told again on the next return.
     */
    private fun mergeFromSetAside(folder: String) {
        databaseSetAside.value = null
        // One salvage browser at a time: a second one is a second full copy of the database.
        if (salvageBrowserOpen(navStack.orEmpty())) return
        lifecycleScope.launch {
            val archive = withContext(Dispatchers.IO) {
                runCatching { me.rerere.rikkahub.data.db.CorruptDatabaseQuarantine.salvageArchive(this@RouteActivity, folder) }
                    .onFailure { android.util.Log.w("RouteActivity", "could not open the set-aside database", it) }
                    .getOrNull()
            }
            val stack = navStack
            if (archive == null || stack == null) {
                archive?.delete()
                Toast.makeText(this@RouteActivity, R.string.db_set_aside_merge_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            if (salvageBrowserOpen(stack)) {
                archive.delete()
                return@launch
            }
            stack.add(Screen.BackupBrowser(path = archive.absolutePath, salvage = true, setAsideFolder = folder))
        }
    }

    private fun disableNavigationBarContrast() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
    }

    /**
     * Whether the sender of each new intent may trigger the gated quick actions. The activity-level
     * caller (launchedFromPackage) names whoever started the activity first, so an app sending a
     * new intent to the running activity was judged by the launcher's trust.
     */
    private val newIntentTrust = java.util.WeakHashMap<Intent, Boolean>()

    @androidx.annotation.RequiresApi(35)
    override fun onNewIntent(intent: Intent, caller: android.app.ComponentCaller) {
        newIntentTrust[intent] = isTrustedQuickActionCaller(caller.`package`)
        super.onNewIntent(intent, caller)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Below API 35 a new intent carries no caller of its own: only the in-process nonce
        // opens the gated actions for it.
        if (!newIntentTrust.containsKey(intent)) newIntentTrust[intent] = false
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        val backStack = navStack ?: run {
            // Compose hasn't created the nav back stack yet; process once it's ready.
            pendingIntents.addLast(intent)
            return
        }
        // 2026-10-11 security round (P3-1) - the quick-action family must arrive from the
        // system, this app, or the launcher; a co-resident app must not ride the exported
        // activity to trigger screen captures, clipboard reads, or recording stops.
        val action = intent.action
        // Own surfaces (QS tiles, quick-ask window, widget voice)
        // cannot present an attributable caller on API <= 33 (getCallingPackage() is null
        // for non-result starts; launchedFromPackage is 34+). They arm an in-process nonce
        // immediately before starting; a matching nonce proves the launch originated here
        // and the exported-surface gate stays intact for everyone else.
        val ownSurfaceLaunch = QuickActionHandoff.claim(
            action = action,
            nonce = intent.getStringExtra(QuickActionHandoff.EXTRA_NONCE),
        )
        val trustedCaller = newIntentTrust.remove(intent) ?: isTrustedQuickActionCaller()
        if (quickActionRefused(action, ownSurfaceLaunch, trustedCaller)) {
            Log.w(TAG, "ignoring quick action ${action} from ${callingActivity?.packageName}")
            return
        }
        // 2026-10-11 security round (P3-1b) - the assist path already refuses to capture
        // the keyguard; the shortcut path gets the same refusal.
        if (action == ACTION_SCREEN_CONTEXT) {
            if (getSystemService(KeyguardManager::class.java).blocksScreenContext()) {
                Toast.makeText(this, getString(R.string.screen_context_locked), Toast.LENGTH_SHORT).show()
                return
            }
        }
        // These two extras navigate the UI to a provider/API-key
        // screen. Unlike the quick-action set they were ungated, so any installed app could
        // force the user there with an exported start. They now require the same proof as
        // the quick actions (own-surface nonce or a trusted caller); otherwise the extras
        // are stripped and the launch falls through to the normal route.
        // The OAuth redirect's own start carries the provider-settings nonce: on Android 14 a new
        // intent to the running activity names no caller, so the extra was stripped there.
        val providerExtrasAllowed = intent.providerSettingsAllowed(ownSurfaceLaunch, trustedCaller)
        if (providerExtrasAllowed && intent.getBooleanExtra(EXTRA_OPEN_CODEX_SETTINGS, false)) {
            val destination = Screen.SettingProviderDetail(DEFAULT_CODEX_PROVIDER_ID.toString())
            if (backStack.lastOrNull() != destination) backStack.add(destination)
            intent.removeExtra(EXTRA_OPEN_CODEX_SETTINGS)
        }
        if (providerExtrasAllowed && intent.getBooleanExtra(EXTRA_OPEN_GEMINI_SETTINGS, false)) {
            val destination = Screen.SettingProviderDetail(DEFAULT_GEMINI_OAUTH_PROVIDER_ID.toString())
            if (backStack.lastOrNull() != destination) backStack.add(destination)
            intent.removeExtra(EXTRA_OPEN_GEMINI_SETTINGS)
        }
        // Stateless action -> screen decisions come from the pure
        // routing table (IntentRoutes.kt); this method only performs the side effects.
        val destination = resolveStaticActionScreen(intent.action) ?: when (intent.action) {
            Intent.ACTION_SEND -> Screen.ShareHandler(
                text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty(),
                // EXTRA_STREAM is a Parcelable Uri, not a String; reading
                // it with getStringExtra silently dropped every real image/audio/video share.
                // The camera shortcut's own photo arrives with the in-process nonce; nothing else
                // may hand over one of this app's own files. The nonce is single-shot and was
                // claimed above: a second claim here always failed and dropped the photo.
                streamUris = intent.sharedStreamUris(ownShare = ownSurfaceLaunch),
            )
            Intent.ACTION_SEND_MULTIPLE -> Screen.ShareHandler(
                text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty(),
                streamUris = intent.sharedStreamUriList(),
            )
            Intent.ACTION_PROCESS_TEXT -> Screen.ShareHandler(
                text = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty(),
            )
            // Wire-up round - quick-ask dialog (widget / shortcut).
            ACTION_QUICK_ASK -> Screen.ShareHandler(
                text = intent.getStringExtra(EXTRA_QUICK_ASK_TEXT).orEmpty(),
            )
            // Wire-up round - "new chat" shortcut: a fresh conversation id, same semantics
            // as tapping the in-app new-chat button.
            ACTION_NEW_CHAT -> Screen.Chat(Uuid.random().toString())
            // U5 - a pinned artifact: the one-time token proves Axon's own shortcut sent it.
            me.rerere.rikkahub.ui.pages.artifact.ArtifactLaunch.ACTION_OPEN_ARTIFACT ->
                me.rerere.rikkahub.ui.pages.artifact.ArtifactLaunch.claim(
                    intent.getStringExtra(me.rerere.rikkahub.ui.pages.artifact.ArtifactLaunch.EXTRA_TOKEN),
                )
            // Wire-up round - "ask clipboard" shortcut: share the current clipboard text.
            ACTION_ASK_CLIPBOARD -> {
                val clipText = getSystemService(ClipboardManager::class.java)
                    ?.primaryClip
                    ?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)
                    ?.coerceToText(this)
                    ?.toString()
                    .orEmpty()
                if (clipText.isBlank()) {
                    Toast.makeText(this, getString(R.string.shortcut_clipboard_empty), Toast.LENGTH_SHORT).show()
                    null
                } else {
                    Screen.ShareHandler(clipText)
                }
            }
            // Wire-up round - voice launch (QS tile / voice shortcut / widget): flag the
            // next chat screen to open voice mode, then show the active conversation.
            // Phase 4 - recorder notification: stop + review (claimed by the Workflows screen).
            ACTION_OPEN_RECORD_REVIEW -> {
                me.rerere.rikkahub.workflow.record.ScreenRecorder.requestStopAndReview()
                Screen.SettingWorkflows
            }
            ACTION_VOICE -> {
                me.rerere.rikkahub.utils.PendingVoiceLaunch.request()
                // The activity is exported: validate before Screen.Chat.
                intent.getStringExtra("conversationId")?.takeIf(::isSafeConversationId)?.let { Screen.Chat(it) }
            }
            // SOTA plan 5.2 - screen context: capture the current screen (accessibility
            // text summary + one screenshot) and stage both in a new chat via the share
            // flow (same pipeline as an incoming share; the user reviews before sending).
            ACTION_SCREEN_CONTEXT -> {
                lifecycleScope.launch {
                    val result = withContext(Dispatchers.Default) { ScreenContextCapture.capture() }
                    if (!result.hasContent) {
                        if (result.failure == "service_off") {
                            // Phase 3 - actionable: opens the in-app accessibility setup.
                            showAccessibilityDialog.value = true
                        } else {
                            Toast.makeText(
                                this@RouteActivity,
                                getString(R.string.screen_context_unavailable),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                        return@launch
                    }
                    // A full-screen PNG is megabytes: written off the main thread (it stalled the UI).
                    val imageUri = result.pngBytes?.let { bytes ->
                        runCatching {
                            withContext(Dispatchers.IO) { filesManager.createChatFilesByByteArrays(
                                byteArrays = listOf(bytes),
                                displayName = "screen.png",
                                mimeType = "image/png",
                            ).firstOrNull() }
                        }
                            .onFailure { Log.w("RouteActivity", "screen screenshot save failed", it) }
                            .getOrNull()
                    }
                    val target = Screen.ShareHandler(
                        // Marked as screen context at both ends: outside text to the agent's checks.
                        text = result.stagedText(
                            result.packageName?.let { me.rerere.rikkahub.service.appLabelOf(this@RouteActivity, it) },
                        ),
                        streamUris = listOfNotNull(imageUri?.toString()),
                    )
                    if (backStack.lastOrNull() != target) backStack.add(target)
                }
                null
            }
            // Deep-link precedence/validation is the pure
            // resolveDeepLinkScreen table (IntentRoutes.kt).
            else -> resolveDeepLinkScreen(
                openCommitments = intent.getBooleanExtra(me.rerere.rikkahub.service.EXTRA_OPEN_COMMITMENTS, false),
                openSkills = intent.getBooleanExtra(me.rerere.rikkahub.service.EXTRA_OPEN_SKILLS, false),
                openJournal = intent.getBooleanExtra(me.rerere.rikkahub.service.EXTRA_OPEN_JOURNAL, false),
                openResearch = intent.getBooleanExtra(me.rerere.rikkahub.service.EXTRA_OPEN_RESEARCH, false),
                openToday = intent.getBooleanExtra(me.rerere.rikkahub.widget.QuickAskWidgetProvider.EXTRA_OPEN_TODAY, false),
                conversationId = intent.getStringExtra("conversationId"),
            )
        }
        if (destination != null && backStack.lastOrNull() != destination) {
            backStack.add(destination)
        }
    }

    /**
     * 2026-10-11 security round (P3-1) - the same rule the camera shortcut uses: this app,
     * a launcher, or the shell. A null/unverified caller is
     * refused: callingPackage covers result-based starts and launchedFromPackage (API 34+)
     * covers plain starts; anything unresolved is rejected (ExternalAutomationActivity's
     * documented policy).
     */
    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    fun AppRoutes() {
        val toastState = rememberToasterState()
        val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
        val tts = rememberCustomTtsState()
        val asr = rememberCustomAsrState()
        val eventBus = koinInject<AppEventBus>()
        LaunchedEffect(tts) {
            eventBus.events.collect { event ->
                when (event) {
                    is AppEvent.Speak -> tts.speak(event.text)
                    is AppEvent.OpenUsageAccessSettings -> this@RouteActivity.openUsageAccessSettings()
                    is AppEvent.ChatGenerationUpdate -> Unit // 本 fork 使用自有的前台服务通知，不经事件总线消费
                    is AppEvent.ChatGenerationEnded -> Unit // 本 fork 使用自有的前台服务通知，不经事件总线消费
                }
            }
        }
        val migrationState by DatabaseMigrationTracker.state.collectAsStateWithLifecycle()

        // Resolve once per composition (not on every recomposition) so a later mutation of the
        // Intent's extras can't flip which rememberNavBackStack() branch below gets called.
        // Foreign apps can deliver a malformed id; reject it before it
        // reaches the nav stack (Uuid.parse throws during composition otherwise).
        val deepLinkConversationId = remember {
            intent?.getStringExtra("conversationId")?.takeIf(::isSafeConversationId)
        }
        val initialChatIds = remember {
            resolveInitialChatStack(
                deepLinkConversationId = deepLinkConversationId,
                createNewOnStart = readBooleanPreference("create_new_conversation_on_start", true),
                lastConversationId = readStringPreference("lastConversationId", null),
                newId = { Uuid.random().toString() },
            )
        }

        val backStack = if (initialChatIds.size > 1) {
            rememberNavBackStack(Screen.Chat(initialChatIds[0]), Screen.Chat(initialChatIds[1]))
        } else {
            rememberNavBackStack(Screen.Chat(initialChatIds[0]))
        }
        SideEffect {
            navStack = backStack
            while (pendingIntents.isNotEmpty()) {
                handleIntent(pendingIntents.removeFirst())
            }
        }

        // Remembered: a new Navigator per recomposition (any settings change) invalidated
        // every LocalNavController reader.
        val navigator = remember(backStack) { Navigator(backStack) }
        val savedStateDecorator = rememberSaveableStateHolderNavEntryDecorator<NavKey>()
        val viewModelDecorator = rememberViewModelStoreNavEntryDecorator<NavKey>()
        // Every page sits in a PageFrame: rounded corners as it leaves, and the container
        // transform out of (and back into) the card that opened it.
        val pageFrame = remember { pageFrameDecorator() }
        val entryDecorators = remember(savedStateDecorator, viewModelDecorator, pageFrame) {
            listOf(savedStateDecorator, viewModelDecorator, pageFrame)
        }
        // One motion system for the page transitions: the theme's springs, off with animations.
        val motion = AppMotion.current
        val transitions = remember(motion) { PageTransitions(motion) }
        val themeReveal = rememberThemeRevealState()
        SharedTransitionLayout {
            CompositionLocalProvider(
                LocalNavController provides navigator,
                LocalSharedTransitionScope provides this,
                LocalSettings provides settings,
                LocalToaster provides toastState,
                LocalTTSState provides tts,
                LocalASRState provides asr,
                LocalThemeReveal provides themeReveal,
            ) {
                AppToaster(toastState)
                TTSController()
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .semantics { testTagsAsResourceId = true }
                        // Holds the last frame, so a theme change can pour over it.
                        .themeReveal(themeReveal)
                        .background(MaterialTheme.colorScheme.background)
                ) {
                    NavDisplay(
                        backStack = backStack,
                        entryDecorators = entryDecorators,
                        modifier = Modifier.fillMaxSize(),
                        onBack = { backStack.removeLastOrNull() },
                        transitionSpec = {
                            if (backStack.size == 1) transitions.crossfade() else transitions.pushFrom(backStack.size)
                        },
                        popTransitionSpec = { transitions.popInto(backStack.size + 1) },
                        // The page follows the back swipe: it shrinks to 90%, rounds its corners
                        // and drifts toward the thumb.
                        predictivePopTransitionSpec = { swipeEdge -> transitions.predictiveBack(swipeEdge) },
                        entryProvider = entryProvider {
                            entry<Screen.Chat>(
                                // Chat to chat (a new chat, a chat from the drawer) crossfades;
                                // a chat opened from a list page slides like any other page.
                                metadata = NavDisplay.transitionSpec {
                                    if (backStack.size == 1 || backStack[backStack.lastIndex - 1] is Screen.Chat) {
                                        transitions.crossfade()
                                    } else {
                                        transitions.push()
                                    }
                                } + NavDisplay.popTransitionSpec {
                                    if (backStack.lastOrNull() is Screen.Chat) transitions.crossfade() else transitions.pop()
                                }
                            ) { key ->
                                me.rerere.rikkahub.ui.pages.chat.LockedChatGuard(conversationId = key.id) {
                                    ChatPage(
                                        // Last line of defence: never throw during
                                        // composition; a malformed id falls back to a fresh one.
                                        id = runCatching { Uuid.parse(key.id) }.getOrElse { Uuid.random() },
                                        text = key.text,
                                        files = key.files.map { it.toUri() },
                                        nodeId = key.nodeId?.let { raw -> runCatching { Uuid.parse(raw) }.getOrNull() }
                                    )
                                }
                            }

                            entry<Screen.ShareHandler> { key ->
                                ShareHandlerPage(
                                    text = key.text,
                                    images = key.streamUris,
                                )
                            }

                            entry<Screen.TodayHub> { key ->
                                TodayHubPage(initialTab = key.tab, runsKind = key.runsKind)
                            }

                            entry<Screen.Library> { key ->
                                LibraryPage(initialTab = key.tab)
                            }

                            entry<Screen.Artifacts> {
                                LibraryPage(initialTab = LibraryTab.Artifacts)
                            }



                            entry<Screen.BackgroundHealth> {
                                me.rerere.rikkahub.ui.pages.setting.BackgroundHealthPage()
                            }

                            entry<Screen.Me> { key ->
                                MePage(initialTab = key.tab)
                            }

                            // The six personal pages are tabs of the Me page; their old routes
                            // (Today's links, notifications, the widget, intents) open their tab.
                            entry<Screen.MemoryReview> {
                                MePage(initialTab = MeTab.MemoryReview)
                            }

                            entry<Screen.KnowsYou> {
                                MePage(initialTab = MeTab.KnowsYou)
                            }

                            entry<Screen.Ideas> {
                                MePage(initialTab = MeTab.Ideas)
                            }

                            entry<Screen.Today> {
                                TodayHubPage(initialTab = HubTab.Today)
                            }

                            entry<Screen.Timeline> {
                                TodayHubPage(initialTab = HubTab.Timeline)
                            }

                            entry<Screen.Commitments> {
                                MePage(initialTab = MeTab.Commitments)
                            }

                            entry<Screen.Journal> {
                                MePage(initialTab = MeTab.Journal)
                            }

                            entry<Screen.Entities> {
                                MePage(initialTab = MeTab.People)
                            }

                            entry<Screen.Assistant> {
                                AssistantPage()
                            }

                            entry<Screen.AssistantDetail> { key ->
                                AssistantDetailPage(key.id)
                            }

                            entry<Screen.AssistantBasic> { key ->
                                AssistantBasicPage(key.id)
                            }

                            entry<Screen.AssistantPrompt> { key ->
                                AssistantPromptPage(key.id)
                            }

                            entry<Screen.AssistantMemory> { key ->
                                AssistantMemoryPage(key.id)
                            }

                            entry<Screen.AssistantCompanion> { key ->
                                AssistantCompanionPage(key.id)
                            }

                            entry<Screen.AssistantRequest> { key ->
                                AssistantRequestPage(key.id)
                            }

                            entry<Screen.AssistantMcp> { key ->
                                AssistantMcpPage(key.id)
                            }

                            entry<Screen.AssistantLocalTool> { key ->
                                AssistantLocalToolPage(key.id)
                            }

                            entry<Screen.AssistantInjections> { key ->
                                AssistantExtensionsPage(key.id)
                            }

                            // The Translator page was removed; a saved back stack that still holds it opens Today.
                            entry<Screen.Translator> {
                                TodayHubPage(initialTab = HubTab.Today)
                            }

                            entry<Screen.Setting> {
                                SettingPage()
                            }

                            entry<Screen.SettingsSearch> {
                                SettingsSearchPage()
                            }

                            entry<Screen.SettingGroup> { key ->
                                SettingsGroupPage(key.id)
                            }

                            entry<Screen.Backup> {
                                BackupPage()
                            }

                            entry<Screen.BackupBrowser> { key ->
                                me.rerere.rikkahub.ui.pages.backup.browser.BackupBrowserPage(key.path, key.salvage, key.setAsideFolder)
                            }

                            entry<Screen.BackupWebDav> {
                                me.rerere.rikkahub.ui.pages.backup.CloudBackupPage(me.rerere.rikkahub.ui.pages.backup.CloudTarget.WEBDAV)
                            }

                            entry<Screen.BackupS3> {
                                me.rerere.rikkahub.ui.pages.backup.CloudBackupPage(me.rerere.rikkahub.ui.pages.backup.CloudTarget.S3)
                            }

                            entry<Screen.ImageGen> {
                                ImageGenPage()
                            }

                            entry<Screen.WebView> { key ->
                                WebViewPage(key.url, key.contentId, key.storageHost, key.artifactId)
                            }

                            entry<Screen.SettingTheme> {
                                SettingThemePage()
                            }

                            // One Theme page; SettingTheme stays as an alias for old links.
                            entry<Screen.SettingPreferencesTheme> {
                                SettingThemePage()
                            }

                            entry<Screen.SettingPreferencesNotification> {
                                SettingPreferencesNotificationPage()
                            }

                            entry<Screen.SettingPreferencesGeneral> {
                                SettingPreferencesGeneralPage()
                            }

                            entry<Screen.SettingPreferencesUI> {
                                SettingPreferencesUIPage()
                            }

                            entry<Screen.SettingPreferencesNetwork> {
                                SettingPreferencesNetworkPage()
                            }

                            entry<Screen.SettingProvider> {
                                SettingProviderPage()
                            }

                            entry<Screen.SettingProviderDetail> { key ->
                                val id = Uuid.parse(key.providerId)
                                SettingProviderDetailPage(id = id)
                            }

                            entry<Screen.SettingModels> {
                                SettingModelPage()
                            }

                            entry<Screen.SettingAbout> {
                                SettingAboutPage()
                            }

                            entry<Screen.SettingSearch> {
                                SettingSearchPage()
                            }

                            entry<Screen.SettingSearchDetail> { key ->
                                val id = Uuid.parse(key.serviceId)
                                SettingSearchDetailPage(id)
                            }

                            entry<Screen.SettingSpeech> {
                                SettingSpeechPage()
                            }

                            entry<Screen.SettingAssist> {
                                SettingAssistPage()
                            }

                            entry<Screen.SettingVideoGen> {
                                SettingVideoGenPage()
                            }
                            entry<Screen.SettingImageGen> {
                                me.rerere.rikkahub.ui.pages.setting.SettingImageGenPage()
                            }
                            entry<Screen.SettingMusicGen> {
                                me.rerere.rikkahub.ui.pages.setting.SettingMusicGenPage()
                            }

                            entry<Screen.SettingMcp> {
                                SettingMcpPage()
                            }

                            entry<Screen.SettingMcpTelemetry> { key ->
                                McpServerDetailPage(serverId = Uuid.parse(key.serverId))
                            }

                            // Crew members (B7): the assistants page showing only the crew members.
                            entry<Screen.SettingSubAgents> {
                                AssistantPage(crewOnly = true)
                            }

                            entry<Screen.SettingFiles> {
                                SettingFilesPage()
                            }

                            entry<Screen.SettingWeb> {
                                SettingWebPage()
                            }

                            entry<Screen.SettingTelegram> {
                                SettingTelegramPage()
                            }

                            entry<Screen.SettingWorkflows> {
                                me.rerere.rikkahub.workflow.ui.WorkflowsScreen()
                            }

                            entry<Screen.WorkflowDetail> { key ->
                                me.rerere.rikkahub.workflow.ui.WorkflowDetailScreen(workflowId = key.id)
                            }

                            entry<Screen.SettingScheduledJobs> {
                                me.rerere.rikkahub.ui.pages.setting.scheduledjobs.ScheduledJobsScreen()
                            }

                            entry<Screen.SettingAgentActivity> {
                                TodayHubPage(initialTab = HubTab.Runs)
                            }

                            entry<Screen.SettingResearch> {
                                TodayHubPage(initialTab = HubTab.Runs, runsKind = "research")
                            }

                            entry<Screen.ResearchReport> { key ->
                                me.rerere.rikkahub.ui.pages.research.ResearchReportPage(runId = key.runId)
                            }

                            entry<Screen.SettingStorage> {
                                me.rerere.rikkahub.ui.pages.setting.storage.StoragePage()
                            }

                            entry<Screen.SettingBrowser> {
                                me.rerere.rikkahub.ui.pages.setting.browser.SettingBrowserPage()
                            }

                            entry<Screen.SettingTermux> {
                                me.rerere.rikkahub.ui.pages.setting.termux.SettingTermuxPage()
                            }

                            entry<Screen.TermuxSessions> {
                                me.rerere.rikkahub.ui.pages.termux.TermuxSessionsPage()
                            }

                            entry<Screen.TermuxSession> { key ->
                                me.rerere.rikkahub.ui.pages.termux.TermuxSessionPage(key.name)
                            }

                            entry<Screen.SettingShizuku> {
                                me.rerere.rikkahub.ui.pages.setting.shizuku.SettingShizukuPage()
                            }

                            entry<Screen.SettingSshHosts> {
                                me.rerere.rikkahub.ui.pages.setting.sshhosts.SettingSshHostsPage()
                            }

                            entry<Screen.SettingHttpKeys> {
                                me.rerere.rikkahub.ui.pages.setting.httpkeys.SettingHttpKeysPage()
                            }

                            entry<Screen.SettingEmail> {
                                me.rerere.rikkahub.ui.pages.setting.email.SettingEmailPage()
                            }

                            entry<Screen.SettingPinnedApprovals> {
                                me.rerere.rikkahub.ui.pages.setting.scheduledjobs.SettingPinnedApprovalsPage()
                            }

                            entry<Screen.ScheduledJobDetail> { key ->
                                me.rerere.rikkahub.ui.pages.setting.scheduledjobs.ScheduledJobDetailScreen(jobId = key.id)
                            }

                            entry<Screen.SettingDoctor> {
                                me.rerere.rikkahub.ui.pages.setting.doctor.DoctorScreen()
                            }

                            entry<Screen.SettingToolApprovals> {
                                me.rerere.rikkahub.ui.pages.setting.SettingToolApprovalsPage()
                            }

                            entry<Screen.SettingAccessibility> {
                                SettingAccessibilityPage()
                            }

                            entry<Screen.SettingNotifications> {
                                SettingNotificationsPage()
                            }

                            entry<Screen.SettingPermissions> {
                                SettingPermissionsPage()
                            }

                            entry<Screen.Developer> {
                                DeveloperPage()
                            }

                            entry<Screen.Debug> {
                                me.rerere.rikkahub.ui.pages.setting.DebugPageGate(
                                    settings = settings,
                                    onRefused = { navigator.popBackStack() },
                                ) { DebugPage() }
                            }

                            entry<Screen.Log> {
                                LogPage()
                            }

                            entry<Screen.QuickMessages> {
                                QuickMessagesPage()
                            }

                            entry<Screen.Prompts> {
                                PromptPage()
                            }

                            entry<Screen.Skills> {
                                SkillsPage()
                            }

                            entry<Screen.Workspaces> {
                                WorkspacePage()
                            }

                            entry<Screen.WorkspaceDetail> { key ->
                                WorkspaceDetailPage(key.id)
                            }

                            entry<Screen.WorkspaceTerminal> { key ->
                                WorkspaceTerminalPage(key.id)
                            }

                            entry<Screen.WorkspaceFileEditor> { key ->
                                WorkspaceFileEditorPage(
                                    id = key.id,
                                    area = WorkspaceStorageArea.valueOf(key.area),
                                    path = key.path,
                                )
                            }

                            entry<Screen.SkillDetail> { key ->
                                SkillDetailPage(skillName = key.skillName)
                            }

                            entry<Screen.MessageSearch> { key ->
                                SearchPage(initialQuery = key.query)
                            }

                            entry<Screen.Stats> {
                                StatsPage()
                            }

                        }
                    )
                    if (BuildConfig.DEBUG) {
                        Text(
                            text = stringResource(R.string.debug_build_banner),
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 4.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error.copy(alpha = 0.7f)
                        )
                    }
                    AnimatedVisibility(
                        visible = migrationState is MigrationState.Migrating,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        val state = migrationState as? MigrationState.Migrating
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.95f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                LoadingIndicator()
                                Text(
                                    text = stringResource(R.string.db_migrating),
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                if (state != null) {
                                    Text(
                                        text = "v${state.from} → v${state.to}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * A Backup Browser reading the set-aside damaged database is on [backStack]. One whose copy is
 * gone (the launch sweep takes it after a restart) reads nothing and does not count.
 */
internal fun salvageBrowserOpen(
    backStack: List<NavKey>,
    exists: (String) -> Boolean = { java.io.File(it).isFile },
): Boolean = backStack.any { it is Screen.BackupBrowser && it.salvage && exists(it.path) }

/** The damaged-database notice shows once the back stack is known and no salvage browser is on it. */
internal fun setAsideNoticeShows(
    backStack: List<NavKey>?,
    exists: (String) -> Boolean = { java.io.File(it).isFile },
): Boolean = backStack != null && !salvageBrowserOpen(backStack, exists)

sealed interface Screen : NavKey {
    @Serializable
    data class Chat(
        val id: String,
        val text: String? = null,
        val files: List<String> = emptyList(),
        val nodeId: String? = null
    ) : Screen

    @Serializable
    // Shares can carry a batch (SEND_MULTIPLE): the screen holds a list
    // of stream URIs; the composer stages them all through the existing file pipeline.
    data class ShareHandler(val text: String, val streamUris: List<String> = emptyList()) : Screen

    /** Artifacts round - the saved-artifact gallery. */
    @Serializable
    data object Artifacts : Screen

    /** Library: the artifact gallery and the favourites as two tabs of one page. */
    @Serializable
    data class Library(val tab: LibraryTab = LibraryTab.Artifacts) : Screen

    /** Late or missed scheduled jobs and the phone settings behind them. */
    @Serializable
    data object BackgroundHealth : Screen

    /**
     * Me: Commitments, Journal, Ideas, People, Knows you and Memory review as tabs of one page.
     * MemoryReview, KnowsYou, Ideas, Commitments, Journal and Entities stay as keys (saved back
     * stacks, Today's links, notifications, the widget) and open this page on their tab.
     */
    @Serializable
    data class Me(val tab: MeTab = MeTab.Commitments) : Screen

    /** The weekly "What I know about you" memory check. */
    @Serializable
    data object MemoryReview : Screen

    /** "How well Axon knows you": scores of the checked day guesses, misses, gaps, redo rate, habits. */
    @Serializable
    data object KnowsYou : Screen

    /** His ideas: active, parked, dropped, realized; where each came from and what may revive it. */
    @Serializable
    data object Ideas : Screen

    /** The day at a glance: due, running, today so far, backups. */
    @Serializable
    data object Today : Screen

    /**
     * Activity: Today, the Timeline and the Runs on one page. [runsKind] opens the Runs tab on
     * a kind ("research"). Today, Timeline, SettingAgentActivity and SettingResearch
     * stay as keys (saved back stacks, notifications) and open this page on their tab.
     */
    @Serializable
    data class TodayHub(val tab: HubTab = HubTab.Today, val runsKind: String? = null) : Screen

    /** SOTA plan 1.2 - the Life Timeline: merged recent activity across surfaces. */
    @Serializable
    data object Timeline : Screen

    /** SOTA plan 2.3 - the commitment ledger surface. */
    @Serializable
    data object Commitments : Screen

    /** Phase 4 - the decision journal, day pages and recall check. */
    @Serializable
    data object Journal : Screen

    @Serializable
    data object Assistant : Screen

    @Serializable
    data class AssistantDetail(val id: String) : Screen

    @Serializable
    data class AssistantBasic(val id: String) : Screen

    @Serializable
    data class AssistantPrompt(val id: String) : Screen

    @Serializable
    data class AssistantMemory(val id: String) : Screen

    /** Backlog - People & things: entity browser over the extracted memory entities. */
    @Serializable
    data object Entities : Screen

    @Serializable
    data class AssistantCompanion(val id: String) : Screen

    @Serializable
    data class AssistantRequest(val id: String) : Screen

    @Serializable
    data class AssistantMcp(val id: String) : Screen

    @Serializable
    data class AssistantLocalTool(val id: String) : Screen

    @Serializable
    data class AssistantInjections(val id: String) : Screen

    /** The removed Translator page: kept only so a saved back stack still restores; it opens Today. */
    @Serializable
    data object Translator : Screen

    @Serializable
    data object Setting : Screen

    @Serializable
    data object SettingsSearch : Screen

    @Serializable
    data object Backup : Screen

    @Serializable
    data object SettingStorage : Screen

    @Serializable
    data class BackupBrowser(val path: String, val salvage: Boolean = false, val setAsideFolder: String = "") : Screen

    @Serializable
    data object BackupWebDav : Screen

    @Serializable
    data object BackupS3 : Screen

    @Serializable
    data object ImageGen : Screen

    @Serializable
    data class WebView(
        val url: String = "",
        val contentId: String = "",
        /** Artifacts v2 - per-document origin subdomain label (null = the shared virtual host). */
        val storageHost: String? = null,
        /** The saved artifact on screen, so it can be edited; null for pages and unsaved previews. */
        val artifactId: String? = null,
    ) : Screen

    @Serializable
    data object SettingTheme : Screen

    /** One settings group page, drawn from SettingsTree; [id] is a SettingsGroupId name. */
    @Serializable
    data class SettingGroup(val id: String) : Screen

    @Serializable
    data object SettingPreferencesTheme : Screen

    @Serializable
    data object SettingPreferencesNotification : Screen

    @Serializable
    data object SettingPreferencesGeneral : Screen

    @Serializable
    data object SettingPreferencesUI : Screen

    @Serializable
    data object SettingPreferencesNetwork : Screen

    @Serializable
    data object SettingProvider : Screen

    @Serializable
    data class SettingProviderDetail(val providerId: String) : Screen

    @Serializable
    data object SettingModels : Screen

    @Serializable
    data object SettingAbout : Screen

    @Serializable
    data object SettingSearch : Screen

    @Serializable
    data class SettingSearchDetail(val serviceId: String) : Screen

    @Serializable
    data object SettingSpeech : Screen

    @Serializable
    data object SettingAssist : Screen

    @Serializable
    data object SettingVideoGen : Screen

    @Serializable
    data object SettingImageGen : Screen

    @Serializable
    data object SettingMusicGen : Screen

    @Serializable
    data object SettingMcp : Screen

    @Serializable
    data class SettingMcpTelemetry(val serverId: String) : Screen

    @Serializable
    data object SettingSubAgents : Screen

    @Serializable
    data object SettingFiles : Screen

    @Serializable
    data object SettingWeb : Screen

    @Serializable
    data object SettingTelegram : Screen

    @Serializable
    data object SettingWorkflows : Screen

    @Serializable
    data class WorkflowDetail(val id: String) : Screen

    @Serializable
    data object SettingScheduledJobs : Screen

    @Serializable
    data object SettingAgentActivity : Screen

    @Serializable
    data object SettingResearch : Screen

    /** Research upgrade R3.5 - one finished research report, full screen. */
    @Serializable
    data class ResearchReport(val runId: String) : Screen

    @Serializable
    data object SettingBrowser : Screen

    @Serializable
    data object SettingTermux : Screen

    /** The assistant's open Termux terminal sessions, and one of them watched live. */
    @Serializable
    data object TermuxSessions : Screen

    @Serializable
    data class TermuxSession(val name: String) : Screen

    @Serializable
    data object SettingShizuku : Screen

    /** Saved SSH hosts: passwords and keys are typed here, never in the chat. */
    @Serializable
    data object SettingSshHosts : Screen

    /** API keys web_fetch fills in as {{key:NAME}}, each bound to its hosts. */
    @Serializable
    data object SettingHttpKeys : Screen

    /** One IMAP account, read-only: the app password is typed here, never in the chat. */
    @Serializable
    data object SettingEmail : Screen

    /** Every approval pinned on a scheduled job, each revocable. */
    @Serializable
    data object SettingPinnedApprovals : Screen

    @Serializable
    data class ScheduledJobDetail(val id: String) : Screen

    @Serializable
    data object SettingDoctor : Screen

    @Serializable
    data object SettingToolApprovals : Screen

    @Serializable
    data object SettingAccessibility : Screen

    @Serializable
    data object SettingNotifications : Screen

    @Serializable
    data object SettingPermissions : Screen

    @Serializable
    data object Developer : Screen

    @Serializable
    data object Debug : Screen

    @Serializable
    data object Log : Screen

    @Serializable
    data object QuickMessages : Screen

    @Serializable
    data object Prompts : Screen

    @Serializable
    data object Skills : Screen

    @Serializable
    data object Workspaces : Screen

    @Serializable
    data class WorkspaceDetail(val id: String) : Screen

    @Serializable
    data class WorkspaceTerminal(val id: String) : Screen

    @Serializable
    data class WorkspaceFileEditor(val id: String, val area: String, val path: String) : Screen

    @Serializable
    data class SkillDetail(val skillName: String) : Screen

    /** [query] arrives from the sidebar's "Search everything" so the typed words are not lost. */
    @Serializable
    data class MessageSearch(val query: String = "") : Screen

    @Serializable
    data object Stats : Screen

}

// Modern (API 33-safe) reads of a share's stream extras. Only another app's content:// streams
// pass (isSafeIncomingShareUri): a share must never copy Axon's own private files into a chat.
private fun Intent.sharedStreamUris(ownShare: Boolean = false): List<String> = listOfNotNull(
    IntentCompat.getParcelableExtra(this, Intent.EXTRA_STREAM, android.net.Uri::class.java)
        ?.toString()
).let { uris -> if (ownShare) uris else uris.safeIncomingShares() }

private fun Intent.sharedStreamUriList(): List<String> =
    (IntentCompat.getParcelableArrayListExtra(this, Intent.EXTRA_STREAM, android.net.Uri::class.java)
        ?.map { it.toString() }
        ?: emptyList()).safeIncomingShares()

private fun List<String>.safeIncomingShares(): List<String> = filter { raw ->
    me.rerere.rikkahub.utils.isSafeIncomingShareUri(raw, BuildConfig.APPLICATION_ID).also { ok ->
        if (!ok) android.util.Log.w("RouteActivity", "refused a shared stream that is not another app's content uri")
    }
}
