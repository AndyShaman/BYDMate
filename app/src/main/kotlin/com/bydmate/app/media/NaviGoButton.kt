package com.bydmate.app.media

import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.navdata.NavPackages

/**
 * The start-guidance button — the one the driver presses to turn a built route into active
 * guidance — read and pressed through the a11y tree the HUD already walks.
 *
 * Matched by TEXT, never by the coordinates uiautomator reports: they move with the window
 * (split panes, cluster projection). The text node itself is not clickable on the 2026 build,
 * so the click goes to the nearest clickable ancestor.
 *
 * The labels differ per navigator (2026-12): Yandex says «Поехали», the Organic Maps route
 * screen carries «Начать» (p2p_start; "Start" in non-Russian locales) — the only Maps.me family
 * member with a route screen the navigate action can produce, the Google builds open the point
 * only. The caller passes the texts for the navigator the chain resolved to; the default keeps
 * the Yandex labels.
 */
object NaviGoButton {

    /** Start-button labels of a navigator id: Yandex «Поехали», Organic Maps «Начать»/"Start". */
    fun textsFor(navigator: String?): List<String> = when (navigator) {
        RouteNavigatorUris.MAPSME -> listOf("Начать", "Start")
        else -> listOf("Поехали")
    }

    /** Is the route-preview screen with the start button on it right now? */
    fun visible(root: AccessibilityNodeInfo?, texts: List<String> = textsFor(null)): Boolean =
        root != null && node(root, texts) != null

    /** Presses it; false when the button is not there or the framework refused the click. */
    fun click(root: AccessibilityNodeInfo?, texts: List<String> = textsFor(null)): Boolean {
        val target = root?.let { node(it, texts) }
        if (target == null) {
            Log.i(TAG, "go button: not on screen")
            return false
        }
        val (clicked, hops, clickable) = clickNode(target)
        Log.i(TAG, "go button: click=$clicked hops=$hops clickable=${clickable.isClickable}")
        return clicked
    }

    /**
     * Presses the positive button of an Organic Maps dialog shown on the route start — the
     * «Навигация возможна только из текущего местоположения… перестроить?» confirm and the
     * first-run «при движении по маршруту помните…» disclaimer (live 2026-12-26). Only the
     * Organic Maps window is ever inspected and only confirmed OK/Accept labels are clicked:
     * unrelated dialogs (e.g. "Download") are left unclicked while [dialogVisible] still reports
     * them so the caller surfaces BLOCKED instead of mistaking the dialog for active guidance.
     */
    fun acceptDialog(root: AccessibilityNodeInfo?): Boolean {
        val target = root?.let { dialogButton(it, requireKnownConfirm = true) }
        if (target == null) return false
        val (clicked, hops, clickable) = clickNode(target)
        Log.i(TAG, "dialog: accept=$clicked hops=$hops clickable=${clickable.isClickable}")
        return clicked
    }

    /** Is any Organic Maps AlertDialog (android:id/button1) on screen right now? */
    fun dialogVisible(root: AccessibilityNodeInfo?): Boolean =
        root?.let { dialogButton(it, requireKnownConfirm = false) } != null

    /** Positive button (android:id/button1) in an Organic Maps dialog; when [requireKnownConfirm]
     *  is true, restricts to verified «ОК»/OK and «ПРИНЯТЬ»/Accept labels. */
    private fun dialogButton(
        root: AccessibilityNodeInfo,
        requireKnownConfirm: Boolean,
    ): AccessibilityNodeInfo? {
        if (root.packageName?.toString() !in NavPackages.ORGANIC_MAPS) return null
        val nodes = runCatching { root.findAccessibilityNodeInfosByViewId(DIALOG_POSITIVE_ID) }.getOrNull()
            ?: return null
        val eligible = if (requireKnownConfirm) {
            nodes.filter { node -> isKnownConfirmLabel(runCatching { node.text?.toString() }.getOrNull()) }
        } else {
            nodes
        }
        return eligible.firstOrNull { node -> runCatching { node.isEnabled }.getOrDefault(false) }
            ?: eligible.firstOrNull()
    }

    /** True only for the two verified OM confirm button labels («ОК»/OK, «ПРИНЯТЬ»/Accept). */
    internal fun isKnownConfirmLabel(text: String?): Boolean = matches(text, KNOWN_CONFIRM_LABELS)

    /** Clicks [target] or its nearest clickable ancestor; returns (clicked, hops, node used). */
    private fun clickNode(target: AccessibilityNodeInfo): Triple<Boolean, Int, AccessibilityNodeInfo> {
        var candidate: AccessibilityNodeInfo? = target
        var hops = 0
        while (candidate != null && !candidate.isClickable && hops < PARENT_HOPS) {
            candidate = runCatching { candidate?.parent }.getOrNull()
            hops++
        }
        val clickable = candidate ?: target
        val clicked = runCatching {
            clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrDefault(false)
        return Triple(clicked, hops, clickable)
    }

    /** Pure match the node lookup uses: [text] is one of [texts], spaces and case ignored. */
    fun matches(text: String?, texts: List<String>): Boolean {
        if (text == null) return false
        val stripped = text.replace(" ", "")
        return texts.any { label ->
            stripped.equals(label.replace(" ", ""), ignoreCase = true)
        }
    }

    /** The start-button text node for [texts], compared without case or spaces. */
    private fun node(root: AccessibilityNodeInfo, texts: List<String>): AccessibilityNodeInfo? =
        runCatching {
            for (label in texts) {
                val found = root.findAccessibilityNodeInfosByText(label)?.firstOrNull { candidate ->
                    matches(candidate.text?.toString(), texts)
                }
                if (found != null) return@runCatching found
            }
            null
        }.getOrNull()

    private const val TAG = "NaviGoButton"

    /** How far up from the text node to look for the clickable button around it. */
    private const val PARENT_HOPS = 6

    /** Platform AlertDialog positive button («ОК», «ПРИНЯТЬ», "OK", "ACCEPT"). */
    private const val DIALOG_POSITIVE_ID = "android:id/button1"

    private val KNOWN_CONFIRM_LABELS = listOf("ОК", "OK", "ПРИНЯТЬ", "ACCEPT")
}
