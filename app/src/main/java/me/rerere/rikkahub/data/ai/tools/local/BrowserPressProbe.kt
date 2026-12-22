package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.browser.BrowserController
import me.rerere.rikkahub.browser.BrowserToolDefaults
import me.rerere.rikkahub.browser.evaluateJavascriptAsync
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets.Kind
import me.rerere.rikkahub.data.ai.tools.ShellApprovalText
import me.rerere.rikkahub.data.ai.tools.isEnterKey
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The built-in browser's tools that press something on its page. */
internal val BROWSER_PRESS_TOOLS: Set<String> = setOf(
    BrowserToolDefaults.CLICK,
    BrowserToolDefaults.CLICK_AND_READ,
    BrowserToolDefaults.SUBMIT,
    BrowserToolDefaults.PRESS_KEY,
)

/** How long the page has to say what a press would hit; past that the press asks. */
internal const val PRESS_PROBE_TIMEOUT_MS = 2_000L

/** The longest button text shown and judged; a page may put anything there. */
private const val PRESS_LABEL_CHARS = 120

/** Most labels read off one control. */
private const val PRESS_LABELS = 16

/** What a cookie banner's own buttons read as; never what sends, pays or deletes. */
private val COOKIE_BANNER_KINDS = setOf(Kind.ACCEPT, Kind.GRANT, Kind.CONFIRM)

private val SEARCH_WORD = Regex("(?i)search|axtar|поиск|найти")
private val SUBMIT_WORD = Regex("(?i)submit")

/** An amount, "45.99" or "1,299.00": one word on a button, not two or three. */
private val AMOUNT = Regex("[0-9]+(?:[.,][0-9]+)+")

private val NOT_A_WORD = Regex("[^\\p{L}\\p{M}\\p{N}]+")

/** A button says what it does in its first words ("Pay $45.99 with Visa ending 1234"). */
private const val LEADING_WORDS = 3

// What the page script looks for, as patterns both JavaScript and the tests can read.

/** How a card number or its security code is named (an input's name or id). */
internal const val CARD_FIELD_NAME = "^(cc-?num|cc-?number|card-?_?num|card-?_?number|cvv2?|cvc2?|security-?_?code)"

/** An autocomplete that names a card's field, also behind a section name. */
internal const val CARD_AUTOCOMPLETE = "(^|\\s)cc-"

/** What a payment provider calls the frame its card fields sit in. */
internal const val CARD_FRAME = "\\bcard\\b|payment|stripe|braintree|adyen|checkout"

/** How a cookie banner is named, and what it says. */
internal const val COOKIE_BANNER_NAME = "cookie|onetrust|didomi|usercentrics|cybot|truste"
internal const val COOKIE_WORDS = "cookie|çərəz|куки"
private val COOKIE_WORD = Regex(COOKIE_WORDS, RegexOption.IGNORE_CASE)

/** A box that also asks for terms is no mere cookie banner. */
internal const val TERMS_WORDS = "terms|условия|şərt"

/**
 * An attribute that makes an `<a>` with a real address act when it is pressed (Rails, htmx): it is
 * then no plain link to another page. An inline onclick is not one: news sites count clicks with it.
 */
internal const val ACTING_LINK_MARK = "^(data-(turbo-)?(method|confirm)|(data-)?hx-)"

/** The page the browser tools act on: its address, and a way to run a script in it. */
internal class OpenPage(val url: String?, val run: suspend (script: String) -> String?)

/**
 * What any press tool is about to press: read off the built-in browser's page for its own press
 * tools, off the phone's screen for every other ([probeSensitiveTarget]).
 */
suspend fun probePressTarget(toolName: String, input: JsonElement, cautious: Boolean = false): SensitiveTargets.Target? =
    if (toolName in BROWSER_PRESS_TOOLS) probeBrowserTarget(toolName, input, cautious) else probeSensitiveTarget(toolName, input, cautious)

/**
 * [probeSensitiveTarget] for the built-in browser: the button a browser_click, browser_submit or
 * Enter would press on the open page, when pressing it sends, pays, deletes or accepts something.
 * Null when no page is open, or when nothing of the kind is under the press. The site's host stands
 * where an app's package would, so the card names both the button and the site.
 */
suspend fun probeBrowserTarget(toolName: String, input: JsonElement, cautious: Boolean = false): SensitiveTargets.Target? =
    probeBrowserTarget(toolName, input, cautious) {
        // Past its time window the tool refuses to act, so there is nothing to ask about.
        BrowserController.activeWebView()?.takeIf { BrowserController.isWithinTaskWindow() }?.let { webView ->
            OpenPage(withContext(Dispatchers.Main) { webView.url }) { webView.evaluateJavascriptAsync(it, PRESS_PROBE_TIMEOUT_MS) }
        }
    }

internal suspend fun probeBrowserTarget(
    toolName: String,
    input: JsonElement,
    cautious: Boolean,
    page: suspend () -> OpenPage?,
): SensitiveTargets.Target? {
    val script = pressProbeScriptFor(toolName, input as? JsonObject ?: return null) ?: return null
    val open = page() ?: return null
    val answer = withTimeoutOrNull(PRESS_PROBE_TIMEOUT_MS) { open.run(script) }
    return browserTargetOf(parseJsResult(answer), cautious, open.url?.toHttpUrlOrNull()?.host)
}

/** The script for this call, or null when it presses nothing (no selector, a key other than Enter). */
private fun pressProbeScriptFor(toolName: String, input: JsonObject): String? {
    fun text(key: String) = (input[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    if (toolName == BrowserToolDefaults.PRESS_KEY) {
        return text("key")?.takeIf { isEnterKey(it) }?.let { buildPressProbeScript(selector = null) }
    }
    // The tools read "12" as the twelfth line of the last snapshot; so does the check.
    return text("selector")?.let { buildPressProbeScript(numberedRefSelector(it), submits = toolName == BrowserToolDefaults.SUBMIT) }
}

/**
 * What the page said ([page]) judged like a native button. Everything in it is untrusted: it is a
 * label to show and to match, nothing more. A commitment on any of the control's labels wins; then
 * a form with card fields counts as a payment whatever its button says; then, with [cautious], the
 * wider list and a control with no words. A page that gave no usable answer always asks.
 */
internal fun browserTargetOf(page: JsonObject, cautious: Boolean, host: String?): SensitiveTargets.Target? {
    fun flag(key: String) = (page[key] as? JsonPrimitive)?.booleanOrNull == true
    if (flag("none") || flag("field")) return null
    val texts = page["labels"] as? JsonArray ?: return SensitiveTargets.Target(Kind.UNREADABLE, SensitiveTargets.NO_ANSWER_LABEL, host)
    val link = flag("link")
    val cookieBanner = flag("cookies")
    val search = flag("search")
    val control = flag("control") && !link
    val labels = texts.take(PRESS_LABELS).mapNotNull { pageLabel((it as? JsonPrimitive)?.contentOrNull) }

    fun judged(wide: Boolean) = labels.firstNotNullOfOrNull { (shown, words) ->
        // "Submit search" and a search box's "Submit" send nothing.
        val said = (if (search || SEARCH_WORD.containsMatchIn(words)) words.replace(SUBMIT_WORD, " ") else words).replace(AMOUNT, "0")
        (SensitiveTargets.classify(said, cautious = wide, link = link)
            ?: if (control && !wide) SensitiveTargets.classify(leadingWords(said), cautious = false) else null)
            ?.takeUnless { (cookieBanner || COOKIE_WORD.containsMatchIn(words)) && it in COOKIE_BANNER_KINDS }
            ?.let { SensitiveTargets.Target(it, shown, host) }
    }
    judged(wide = false)?.let { return it }
    if (flag("card") && !link) {
        return SensitiveTargets.Target(Kind.PAY, labels.firstOrNull()?.first ?: SensitiveTargets.UNREADABLE_LABEL, host)
    }
    // A chat box with no button of its own: Enter or a submit there usually sends.
    val hint = (page["hint"] as? JsonPrimitive)?.contentOrNull?.takeIf { labels.isEmpty() && !search }
    if (hint != null && MESSAGE_FIELD.containsMatchIn(hint)) return SensitiveTargets.Target(Kind.SEND, ENTER_IN_MESSAGE_LABEL, host)
    if (!cautious) return null
    judged(wide = true)?.let { return it }
    val wordless = labels.isEmpty() && flag("button") && !link && !cookieBanner && !search
    return if (wordless) SensitiveTargets.Target(Kind.UNREADABLE, SensitiveTargets.UNREADABLE_LABEL, host) else null
}

/** The first few words of a button's text: they count however long the rest is. */
private fun leadingWords(text: String): String =
    text.split(NOT_A_WORD).filter { it.isNotEmpty() }.take(LEADING_WORDS).joinToString(" ")

/**
 * A page's text for a control as (shown, judged): both cut to length; shown with its hidden
 * characters written out, judged with them taken away, so a "Pay" split by one still reads "Pay".
 * Null when it holds no letter or digit.
 */
private fun pageLabel(raw: String?): Pair<String, String>? {
    val text = raw?.trim()?.take(PRESS_LABEL_CHARS) ?: return null
    val words = StringBuilder()
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        if (!ShellApprovalText.isHidden(cp)) words.appendCodePoint(cp)
        i += Character.charCount(cp)
    }
    if (words.none { it.isLetterOrDigit() }) return null
    return ShellApprovalText.reveal(text).first.take(PRESS_LABEL_CHARS) to words.toString()
}

/**
 * The read-only script [probeBrowserTarget] runs: which control the call would press, and what that
 * control says about itself. It changes nothing on the page.
 *
 *  - A click ([selector]): the element, or the button, link or label it sits in (a click on the icon
 *    inside a button presses the button).
 *  - browser_submit ([submits]): the button itself, else its form's submit button.
 *  - Enter ([selector] null): the focused button or link, else the submit button of the form the
 *    focused field is in; `hint` names the field, for a chat box with no button of its own.
 *
 * `labels`: aria-label, text, value, title, alt; with none, what the icon inside says; with none,
 * its id, name or test id as words. `control`: a real button or acting link, not a piece of text.
 * `field`: a click that only focuses a text field. `link`: a plain link to another page, with a web
 * address and nothing that acts ([ACTING_LINK_MARK]); one without an address is a button. `card`: the
 * control's form has card fields, or a payment provider's frame (their fields sit in a frame no
 * script of ours can read); not for a tick box. `cookies`, `search`: it belongs to a cookie banner,
 * to a search box. `none`: nothing matches; the tool says so itself.
 *
 * The tools never reach inside a frame, so neither does this. Pure string builder, unit-testable
 * without a WebView, like [buildTypeScript]; tools/browser-press-probe runs it on sample pages.
 */
internal fun buildPressProbeScript(selector: String?, submits: Boolean = false): String {
    val sel = selector?.let { jsString(it) } ?: "null"
    return """(function(){
        try {
            var sel = $sel, submits = $submits, enter = sel === null, el;
            try { el = enter ? document.activeElement : document.querySelector(sel); }
            catch(e) { return JSON.stringify({none:true}); }
            if (!el || !el.closest) return JSON.stringify({none:true});
            function tag(n) { return String(n.tagName || '').toLowerCase(); }
            function attr(n, name) { return (n.getAttribute && n.getAttribute(name)) || ''; }
            function isPush(n) { return tag(n) === 'input' && ['submit','button','image','reset'].indexOf(n.type) >= 0; }
            function isButton(n) { return tag(n) === 'button' || isPush(n) || attr(n, 'role') === 'button'; }
            function isField(n) {
                var t = tag(n);
                if (isButton(n) || t === 'a') return false;
                return t === 'textarea' || t === 'select' || t === 'option' || n.isContentEditable === true ||
                    (t === 'input' && n.type !== 'checkbox' && n.type !== 'radio');
            }
            function formOf(n) { return n.form || n.closest('form'); }
            function submitOf(form) {
                var all = form ? document.querySelectorAll('button,input') : [];
                for (var i = 0; i < all.length; i++) {
                    if (all[i].form === form && (all[i].type === 'submit' || all[i].type === 'image')) return all[i];
                }
                return null;
            }
            function clean(s) { return String(s || '').replace(/\s+/g, ' ').trim().substring(0, $PRESS_LABEL_CHARS); }
            function labelsOf(n) {
                var out = [];
                function add(s) { s = clean(s); if (/[\p{L}\p{N}]/u.test(s) && out.indexOf(s) < 0 && out.length < 8) out.push(s); }
                add(attr(n, 'aria-label'));
                attr(n, 'aria-labelledby').split(/\s+/).forEach(function(id) {
                    var by = id ? document.getElementById(id) : null;
                    if (by) add(by.textContent);
                });
                add(n.innerText || n.textContent);
                if (isPush(n)) add(n.value);
                Array.prototype.forEach.call(n.labels || [], function(l) { add(l.textContent); });
                add(attr(n, 'title'));
                add(attr(n, 'alt'));
                if (!out.length) Array.prototype.forEach.call(n.querySelectorAll('[aria-label],[title],[alt],title'), function(i) {
                    add(attr(i, 'aria-label')); add(attr(i, 'title')); add(attr(i, 'alt'));
                    if (tag(i) === 'title') add(i.textContent);
                });
                if (!out.length) [n.id, attr(n, 'name'), attr(n, 'data-testid')].forEach(function(s) {
                    add(String(s || '').replace(/([a-z0-9])([A-Z])/g, '$1 $2').replace(/[_-]+/g, ' '));
                });
                return out;
            }
            function inCookieBanner(n) {
                var pressedIn = n;
                for (var i = 0; n && n !== document.body && n !== document.documentElement && i < 8; i++, n = n.parentElement) {
                    var said = String(n.innerText || '');
                    if (said.length > 1500) return false;
                    // "Privacy, Cookies" in a page's footer makes no banner of the page.
                    Array.prototype.forEach.call(n.querySelectorAll('footer,[role=contentinfo]'), function(foot) {
                        if (!foot.contains(pressedIn)) said = said.replace(String(foot.innerText || ''), ' ');
                    });
                    var named = attr(n, 'id') + ' ' + attr(n, 'class') + ' ' + attr(n, 'aria-label');
                    if (/$COOKIE_BANNER_NAME/i.test(named) || /$COOKIE_WORDS/i.test(said)) return !/$TERMS_WORDS/i.test(said);
                }
                return false;
            }
            function takesCard(form) {
                if (!form) return false;
                var named = /$CARD_FIELD_NAME/i;
                var inputs = document.querySelectorAll('input');
                for (var i = 0; i < inputs.length; i++) {
                    if (inputs[i].form !== form) continue;
                    if (/$CARD_AUTOCOMPLETE/i.test(attr(inputs[i], 'autocomplete'))) return true;
                    if (named.test(attr(inputs[i], 'name')) || named.test(attr(inputs[i], 'id'))) return true;
                }
                var frames = document.querySelectorAll('iframe');
                for (var j = 0; j < frames.length; j++) {
                    if (frames[j].closest('form') !== form) continue;
                    if (/$CARD_FRAME/i.test(attr(frames[j], 'title') + ' ' + attr(frames[j], 'name') + ' ' + attr(frames[j], 'src'))) return true;
                }
                return false;
            }
            var pressed = el, also = [];
            if (enter || (submits && !(tag(el) === 'button' && el.type === 'submit'))) {
                if (!enter || !(isButton(el) || tag(el) === 'a')) pressed = submitOf(enter ? formOf(el) : el.closest('form'));
                if (submits && isButton(el)) also.push(el);
            } else if (!submits) {
                pressed = el.closest('button,a[href],input,select,textarea,option,summary,label,[role=button],[role=link],[role=menuitem],[role=checkbox],[role=switch],[onclick]') || el;
                if (pressed !== el) also.push(el);
                if (tag(pressed) === 'label' && pressed.control) { also.push(pressed); pressed = pressed.control; }
                if (isField(pressed)) return JSON.stringify({field:true});
            }
            var form = formOf(pressed || el);
            var labels = pressed ? labelsOf(pressed) : [];
            also.forEach(function(n) { labels = labels.concat(labelsOf(n)); });
            var href = pressed && tag(pressed) === 'a' ? attr(pressed, 'href') : '';
            var link = href !== '' && href.charAt(0) !== '#' && /^https?:/i.test(pressed.href) && attr(pressed, 'role') !== 'button' &&
                !Array.prototype.some.call(pressed.attributes, function(a) { return /$ACTING_LINK_MARK/i.test(a.name); });
            var control = !!pressed && (isButton(pressed) || tag(pressed) === 'a' || attr(pressed, 'role') === 'menuitem' || pressed.hasAttribute('onclick'));
            var ticks = !!pressed && (pressed.type === 'checkbox' || pressed.type === 'radio' || tag(pressed) === 'summary');
            var hint = (enter || submits) && isField(el) ? clean(['placeholder','aria-label','aria-placeholder','data-placeholder','title','name','id'].map(function(a) { return attr(el, a); }).join(' ')) : '';
            return JSON.stringify({
                labels: labels,
                hint: hint,
                button: !!pressed,
                control: control,
                link: link,
                card: !ticks && takesCard(form),
                cookies: !!pressed && inCookieBanner(pressed),
                search: !!((pressed || el).closest('[role=search],search') || (form && (attr(form, 'role') === 'search' || form.querySelector('input[type=search]'))))
            });
        } catch(e) { return JSON.stringify({error:'js_failed', detail:String(e)}); }
    })()"""
}
