package me.rerere.rikkahub.reliability

import me.rerere.rikkahub.data.ai.tools.withEffect
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

/**
 * Phase 14 — Reliability bundle, surfaced as LLM tools so the assistant can drive the
 * checker / bug-reporter from chat without a new Settings page (matches the project's
 * existing chat-driven config pattern).
 *
 * Two tools:
 *   - `check_app_updates` — read-only. Hits GitHub Releases, compares the latest tag
 *     against BuildConfig.VERSION_NAME, returns either "up to date" or details about
 *     the newer release including the html_url for download.
 *   - `generate_bug_report` — side-effecting (writes a file to cache). Builds a redacted
 *     ZIP and returns its path. The user / assistant can then attach it to an email,
 *     telegram_send_document, or share via intent.
 *
 * Both are gated by the per-assistant `Reliability` Local Tools toggle.
 */

/**
 * This branch is never pushed, so `ExTV/rikkahub-agent` releases belong to
 * the upstream project, not to this build. Comparing a local version against that feed produced
 * "you are 90 versions behind" - a comparison between two unrelated version lines.
 *
 * Local builds carry a `-myagent` suffix; anything else is treated as upstream-shaped, where the
 * feed is meaningful.
 */
internal fun isLocalForkBuild(versionName: String): Boolean =
    versionName.contains("-myagent", ignoreCase = true)

fun checkAppUpdatesTool(checker: GitHubReleaseChecker): Tool = Tool(
    name = "check_app_updates",
    description = """
        Check GitHub Releases for a newer version of rikkahub-agent than the one currently
        installed. Read-only. Returns the current version, the latest tag, whether an update
        is available, the release URL, and the release body for context. Use when the user
        asks "any updates?" or to schedule a periodic update reminder via cron. On a local
        fork build this reports local_build instead, because the upstream feed does not
        describe this build.
    """.trimIndent().replace("\n", " "),
    parameters = { InputSchema.Obj(properties = buildJsonObject {}, required = emptyList()) },
    execute = {
        // A local fork build must not claim to be behind someone else's
        // release line; the upstream feed does not describe it.
        val currentVersion = me.rerere.rikkahub.BuildConfig.VERSION_NAME
        val payload = if (isLocalForkBuild(currentVersion)) {
            buildJsonObject {
                put("local_build", true)
                put("update_available", false)
                put("current", currentVersion)
                put(
                    "note",
                    "This is a local build of a fork. The GitHub release feed belongs to the " +
                        "upstream project, so it does not describe this build and an update " +
                        "check does not apply - sync from your own git remote instead.",
                )
            }
        } else {
            when (val result = checker.check()) {
                is GitHubReleaseChecker.CheckResult.Available -> buildJsonObject {
                    put("update_available", true)
                    put("current", result.current)
                    put("latest", result.latest.tag_name)
                    put("name", result.latest.name)
                    put("url", result.latest.html_url)
                    put("published_at", result.latest.published_at)
                    put("body", result.latest.body)
                }
                is GitHubReleaseChecker.CheckResult.UpToDate -> buildJsonObject {
                    put("update_available", false)
                    put("current", result.current)
                    put("latest", result.latest.tag_name)
                }
                is GitHubReleaseChecker.CheckResult.Failed -> buildJsonObject {
                    put("error", "check_failed")
                    put("detail", result.message)
                }
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)

fun generateBugReportTool(context: Context, builder: BugReportBuilder): Tool = Tool(
    name = "generate_bug_report",
    description = "Build a bug-report ZIP: last ~5000 lines of secret-redacted logcat + app/device/Android version + a README listing what's excluded (conversations, tokens, hosts, memories all stay private). Returns absolute path + content:// URI for ACTION_SEND share. File lives in app cache.",
    parameters = { InputSchema.Obj(properties = buildJsonObject {}, required = emptyList()) },
    needsApproval = { true },
    execute = {
        val zip = builder.build()
        val authority = "${context.packageName}.fileprovider"
        val uri = runCatching {
            FileProvider.getUriForFile(context, authority, zip)
        }.getOrNull()
        val payload = buildJsonObject {
            put("path", zip.absolutePath)
            put("size_bytes", zip.length())
            if (uri != null) put("content_uri", uri.toString())
            put("share_intent_action", Intent.ACTION_SEND)
            put("mime_type", "application/zip")
        // The report is a ZIP on disk; check it exists and is non-empty rather
        // than trusting the builder's return. An empty bundle is the failure the user would discover
        // only after attaching it to a bug report.
        }.withEffect(me.rerere.rikkahub.data.ai.tools.readbackEffect(zip.isFile && zip.length() > 0, true))
        listOf(UIMessagePart.Text(payload.toString()))
    },
)
