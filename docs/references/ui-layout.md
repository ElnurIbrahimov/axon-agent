# UI layout

Where things live after the 2026-11-03 Paper & Clay redesign, and the rules behind the look.

## Look

- **Theme.** `clay` (`ui/theme/presets/ClayTheme.kt`) is the default: warm paper, a terracotta
  accent, no neutral greys, polished in light and dark. Existing installs were switched to it
  once (`claySwitchApplied`). Presets, custom themes, wallpaper colours (off by default) and
  black mode stay in Theme settings.
- **Surfaces.** `MaterialTheme.appSurfaces` (`ui/theme/AppSurfaces.kt`) holds what `ColorScheme`
  has no slot for: card, card shadow and border, raised fill, user bubble, accent container,
  hairline, eight icon tints and the code block. A preset may ship its own; every other scheme
  (custom, wallpaper, black mode) derives them.
- **Type.** Source Serif 4 for display, headline and titleLarge (page titles, the greeting,
  dialog titles), Inter for everything else, JetBrains Mono for code. Licences are in
  `assets/licenses/`.
- **Shape.** `AppShapes`: 8 for chips and inline code, 12 for rows and menu items, 16 for code
  blocks and small cards, 20 for cards, 28 for sheets, the composer and dialogs. The user bubble
  is 20/20/6/20.
- **Depth.** Only floating things get `Modifier.softShadow()`, a warm layered shadow (a hairline
  in dark mode): cards, the composer, sheets, menus, the jump pill. Everything else is flat on
  the paper.
- **Motion and haptics.** Presses ease to 97% (`Modifier.pressScale`). Send and approve confirm,
  deny rejects, switches tick (`AppHaptics`). Both respect the system "remove animations"
  setting.

## Pages

Every page is an `AppPage` (`ui/components/ui/AppPage.kt`): a large serif title that collapses
to a compact bar, the back arrow, actions, the paper background, a 16dp margin and the insets
handled once. `compact = true` pins a one-row bar for a WebView, a terminal or an editor.
`PageFrameGuardTest` fails on `Scaffold`, stock top bars, stock `Card` and bare `TextButton`
under `ui/pages`, `ui/activity`, `workflow/ui`, `ui/components` (outside the kit's own
`ui/components/ui`) and `browser`. Its allowlist holds five entries with reasons: the chat
page's own header, safe mode, chat export images, and the in-app browser's frame and address
bar.

## Parts kit

| Use | Instead of |
|---|---|
| `AppPage` | `Scaffold` + `TopAppBar` |
| `AppCardGroup` with `row(...)` (Claude-style tiles 2dp apart: plain outline icon, title, a grey second line with the status or else the subtitle, chevron or switch) | flat rows, `ListItem` stacks |
| `AppCard` | `material3.Card`, `OutlinedCard`, `ElevatedCard` |
| `AppPrimaryButton`, `AppSecondaryButton`, `AppQuietButton`, `AppDangerButton` | `TextButton`, `OutlinedButton`, `FilledTonalButton` |
| `RikkaConfirmDialog(destructive = …)` | a hand-built yes/no `AlertDialog` |
| `AppBottomSheet` with `AppSheetItem` rows | `ModalBottomSheet` |
| `AppDropdownMenu` / `AppMenuItem(destructive = …)` | `DropdownMenu` / `DropdownMenuItem` |
| `AppTabs` | a `TabRow` for two or three peer views |
| `EmptyState(icon, text, actionLabel, onAction)` | a bare sentence |
| `Switch` (`ui/components/ui/Switch.kt`) | `material3.Switch` |
| `AppTextField` (raised fill, no border at rest, terracotta ring on focus, label above; same arguments as the stock field) | `OutlinedTextField` |
| `AppFilterChip` (raised pill, soft accent with a tick when on) | `FilterChip` |
| `AppSegmentedButton` inside the stock segmented rows | `SegmentedButton` |
| `AppTabRow` / `AppScrollableTabRow` (short rounded terracotta mark, hairline divider) | `SecondaryTabRow` / `SecondaryScrollableTabRow` |
| `AppToaster` (one bottom card) and `AppSnackbarHost` (Undo pages, same card) | `Toaster` options per call, `SnackbarHost` |
| `SkeletonList` while a list page loads | a centred spinner |
| `pressScale(interactionSource)` on anything tappable (gives about 3dp, by size) | a fixed 0.97 scale |
| `AppHaptics`: confirm, reject, toggle, tick (steps, tabs, arrows), threshold (swipes), longPress (before deleting) | raw `performHapticFeedback` |

`PageFrameGuardTest` fails when a page uses one of the stock parts named above (text field, chip, segmented button, tab row, snackbar host).

Red is for actions that delete or overwrite something.

## Sidebar

From top to bottom:
- The assistant's name in serif (tap to switch assistant).
- "Search chats" (the title filter) with "Search everything".
- Rows: Today, Runs, Library, Me, and More (Stats, Images, Assistants). People and Ideas left
  More for the Me page's tabs (see Me below); an old pin on either is skipped. The
  Translator page is gone (a message still translates from its action row): its old route
  opens Today, an old pin on it is skipped, and the Translate home-screen shortcut is removed.
- Today and Runs open the Activity page (`TodayHubPage`): one page titled "Today" with three tabs,
  Today, Timeline and Runs. The Today tab's "All" links for Running and Today so far switch tabs
  in place; Due and Calls open Commitments and Journal. The Runs tab is the agent activity list,
  and its Research chip swaps in the research history (report sheet, delete, clear finished in
  the top bar). The top bar has the tab's own button (refresh, the monthly recap, clear
  finished) and Stats. The old Today, Timeline, Agent activity, Research and History routes all
  open this page on their tab; the separate History page is gone (Recents with undo and Search
  everything cover it). `TodayHubPageTest` covers the tabs.
- The folder chips, shown only when folders exist. "New folder" is also in the move-to-folder
  sheet.
- The chats under one Recents heading, with Pinned above it only while a chat is pinned
  (`ChatSection`). Each row leads with a speech-bubble icon. The current chat sits on a raised
  pill, and a running job shows a pulsing terracotta dot.
- At the bottom, the backup-due banner, then the profile and the settings gear on the left and
  a high-contrast "+ New chat" pill on the right.

`SidebarTest` covers the rows, More, the search, the header, the sections, the row actions and
the bottom bar.

## Settings

`ui/pages/setting/SettingsTree.kt` is the one map. The home shows the search bar, the current
assistant (with "All assistants") and eight groups: Models & providers, Chat & appearance,
Search & research, Automation, Connections, Privacy & safety, Backup & data and About. Each
group page draws its rows from the tree, with status values: provider count, theme, enabled
jobs, backup age, Telegram on or off, MCP servers connected, always-allowed tools and chat
files.

The settings search is generated from the same tree (`settingsSearchIndex`). To add a setting,
add a `SettingsRow`; `SettingsTreeTest` fails when a `Screen.Setting*` route is missing or
listed twice.

## Library

`Screen.Library(tab)` holds the artifact gallery and the favourites as two tabs.
`Screen.Artifacts` opens it on the Artifacts tab.

## Me

`Screen.Me(tab)` (`ui/pages/personal/MePage.kt`) is one page titled "Me" with six scrolling
tabs: Commitments (the sidebar row opens here), Journal, Ideas, People, Knows you and Memory
review. Each tab is the old page's body (`CommitmentsBody`, `JournalBody`, `IdeasBody`,
`EntitiesBody`, `KnowsYouBody`, `MemoryReviewBody`) and builds its ViewModel the first time it
is shown, so opening Me does not start the weekly memory check. The old routes
(`Screen.Commitments`, `Journal`, `Ideas`, `Entities`, `KnowsYou`, `MemoryReview`) stay and open
Me on their tab, so Today's links, the nudge and journal notifications, the widget and intents
keep working. The Commitments gear and + sit in the top bar and the + button only on that tab.
Links between tabs switch in place: an idea from the journal opens Journal, and Memory review's
"may be two people" card and its open loops open People and Commitments. Memory review's undo
snackbar is the page's and outlives a tab switch; its Done still closes the page. A tab keeps
its scroll and filters while another is shown. `MePageTest` covers the tabs.

## Chat

- **One answer per turn.** `groupMessageParts(foldNarration = true)`
  (`ui/components/message/ChatMessageCot.kt`) is used for assistant messages in the chat. Every
  reasoning or tool step of the message goes into ONE block, at the position of the first folded
  part. Text written before the last step becomes `ThinkingStep.NarrationStep` inside that block;
  text after the last step is the answer. If no text follows the last step (an answer, then a
  memory-save tool), the last text stays the answer. Images, files and skill webview cards keep
  their place, and blank text is dropped. User messages and the export path group without folding.
- **The steps line.** A block with tool steps collapses to one line with a terracotta dot
  (`ChatMessageStepsSummary`): "Worked through N steps · K blocked · tool names", or
  "Working · <current step>" with a shimmer while the steps are the newest part of the message.
  Tapping it opens every step beside a thin rule. A pending approval holds it open.
- **Header.** The chat title in serif, with "assistant · model" under it. The codex quota and the
  context meter are soft accent chips that yield as the header narrows. The Ask-panel and options
  actions stay, next to a round "+" for a new chat. Tapping the title opens this chat's options
  (`ChatOptionsSheet`): Rename, Memory for this chat, Room, Wallpaper.
- **Empty chat.** "Good evening, <name>" in serif and up to three soft starter chips.
- **Messages.** The user bubble is `appSurfaces.userBubble` (the opacity setting is kept).
  Replies sit plain on the paper; the optional assistant bubble uses the card colour. Citations
  sit on the accent container. Code blocks use `appSurfaces.codeBlock`, the medium shape and the
  warm Clay syntax palette (every token at 4.5:1 or more).
- **Approvals.** A soft card with a plain title, one line of detail and labelled answers: Allow,
  Allow in this chat, Always (only when the policy permits it) and Deny (which asks for a reason).
- **Composer.** A floating card with the soft shadow and no outline in light mode. The search
  toggle sits on the accent when it is on, and the round terracotta send button gives a confirm
  haptic. The jump-to-latest pill and the date separators are card pills.
- **Streaming.** Replies are paced by `StreamPacer` (`ui/components/message`), and fresh words
  fade via `LocalStreamTail` / `fadeTail` (`ui/components/richtext/StreamTail.kt`).
