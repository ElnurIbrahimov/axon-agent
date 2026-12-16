package me.rerere.rikkahub.data.ai.tools

/**
 * Governance for the tool surface.
 *
 * The registry had grown to ~204 statically-declared tools (plus a handful of dynamically
 * built ones), with overlapping families (`*_shell`, `web_*`, `*_read_file`) and no budget:
 * every new tool permanently widens the model's choice space and the approval surface, and
 * even after default-deny each addition needs a policy classification. This ceiling makes
 * growth a reviewed decision instead of an accident: adding tool #221 must raise the number
 * here in the same change, which is exactly the moment to ask whether two tools should be
 * merged or one should be dropped.
 *
 * Naming scheme + family disambiguation live in `docs/references/tool-surface.md`.
 */
object ToolSurfaceBudget {

    /**
     * Statically declared tool names, constant-named browser tools included: ~221 measured
     * 2026-10-27, after the scrape learned to resolve `name = Owner.CONST`. Before that date the
     * scrape could not see the browser family at all, so the count was understated. The ceiling was
     * 230; 2026-10-31 raised it to 240 for the Termux file tools (read/write/edit, deferred -
     * one tool_search away, not in every request). Adding another tool should be a reviewed
     * decision, not an accident. 2026-11-20 raised it to 241 for `commitments` (the owner's open
     * loops, until then only on the Today page), approved with the SOTA program. 2026-12-03 raised
     * it to 244 for the three read-only email tools (`email_list_unread`, `email_search`,
     * `email_read`; his decision 2 in the productivity program), which ask in a chat, never run
     * unattended without a pin, and stay one tool_search away. 2026-12-03 raised it to 247 for the
     * three document makers (`make_document`, `make_slides`, `make_spreadsheet`; the coordinator's
     * decision 5: documents made by built-in tools on an offline engine), which only ever add a new
     * file to Documents/Axon, never run unattended, and stay one tool_search away. 2026-12-03
     * raised it to 252 for the daily-use batch: `set_alarm` and `set_timer` (a real alarm or timer
     * in his clock app; until then a "remind me" had no way to ring) and `calendar_add_event`,
     * `calendar_update_event`, `calendar_delete_event` (direct calendar edits; the intent tool
     * `create_calendar_event` only opens the Calendar app). All five work only in a turn he is
     * present for, never run unattended, and stay one tool_search away. 2026-12-07 raised it to 253
     * for `room_pass`, how a room member stays quiet (or reacts with one emoji) without writing a
     * message; it exists only in a room with company, reads and changes nothing, and is never
     * deferred there. 2026-12-08 lowered it to 246: the seven companion-keyboard tools
     * (`keyboard_type`, `keyboard_read_field`, `keyboard_delete`, `keyboard_clear`,
     * `keyboard_editor_info`, `keyboard_set_cursor`, `keyboard_select_range`) left with the
     * agent-keyboard app; `keyboard_press_key` stays as Enter only under Screen automation.
     * 2026-12-15 lowered it to 245 (B7, Crew): `room_delegate` left; a board item goes to a
     * helper through `subagent_dispatch`'s `task_id`.
     */
    const val MAX_REGISTERED_TOOLS = 245

    /** Lower-case verb_noun, 3–41 chars (e.g. `read_file`, `browser_click_and_read`). */
    val TOOL_NAME_PATTERN = Regex("^[a-z][a-z0-9_]{2,40}$")
}
