package me.rerere.rikkahub.browser

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.skills.js.JsSkillRunner
import java.io.File

/**
 * Skill pages in the in-app browser, served from each skill's own https origin
 * (`<skill>-<hash>.appassets.androidplatform.net/skill/…`, the origin [JsSkillRunner] already
 * runs skill scripts on) instead of as file:// documents.
 *
 * A file:// page needed the browser's file access switched on, including file-from-file access,
 * so a skill's page could XHR any file the app can read - the chat database included - and send
 * it off. Served this way, a page reaches only its own skill's folder, and the browser never
 * enables file access at all.
 */
internal const val SKILL_PAGE_PATH = "/skill/"

private const val SKILL_ORIGIN_SUFFIX = ".appassets.androidplatform.net"

/** The URL [page] (inside [skillDir]) is served from, with [query] appended; null if outside. */
internal fun skillPageUrl(skillDir: File, page: File, query: String = ""): String? {
    val root = runCatching { skillDir.canonicalFile }.getOrNull() ?: return null
    val target = runCatching { page.canonicalFile }.getOrNull() ?: return null
    val rel = target.relativeToOrNull(root)?.invariantSeparatorsPath ?: return null
    if (rel.isEmpty() || rel.startsWith("..")) return null
    return "https://${JsSkillRunner.skillOriginHost(root.name)}$SKILL_PAGE_PATH$rel$query"
}

/** The skill folder a request to the skill origin [host] is served from, or null. */
internal fun skillDirForHost(skillsRoot: File, host: String): File? =
    skillsRoot.listFiles()?.firstOrNull { it.isDirectory && JsSkillRunner.skillOriginHost(it.name) == host }

/**
 * An older message's file:// link to a skill page, as the URL the page is served from now; null
 * when the file is not inside a skill.
 */
internal fun skillPageUrlFromFileUrl(fileUrl: String, skillsRoot: File): String? {
    if (!fileUrl.startsWith("file://", ignoreCase = true)) return null
    val body = fileUrl.substring("file://".length)
    val pathOnly = body.substringBefore('?').substringBefore('#')
    val query = body.substring(pathOnly.length)
    val root = runCatching { skillsRoot.canonicalFile }.getOrNull() ?: return null
    val file = runCatching { File(pathOnly).canonicalFile }.getOrNull() ?: return null
    val rel = file.relativeToOrNull(root)?.invariantSeparatorsPath ?: return null
    if (rel.isEmpty() || rel.startsWith("..")) return null
    return skillPageUrl(File(root, rel.substringBefore('/')), file, query)
}

internal fun skillsRootOf(context: Context): File = context.filesDir.resolve(FileFolders.SKILLS)

/** The response for a request to a skill origin, or null when [url] is not one. */
internal fun serveSkillPage(context: Context, url: Uri?): WebResourceResponse? {
    val host = url?.host ?: return null
    if (!host.endsWith(SKILL_ORIGIN_SUFFIX)) return null
    val path = url.path
    val dir = skillDirForHost(skillsRootOf(context), host)
    if (path == null || !path.startsWith(SKILL_PAGE_PATH) || dir == null) return notFound()
    return runCatching {
        WebViewAssetLoader.InternalStoragePathHandler(context, dir).handle(path.removePrefix(SKILL_PAGE_PATH))
    }.getOrNull() ?: notFound()
}

private fun notFound() = WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), null)
