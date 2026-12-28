package com.bydmate.app.navdata

import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo

/** Extracts guidance widgets from a Navigator a11y tree into NavGuidance.
 *  View ids are package-relative (the .inhouse / .rustore builds prefix them with their
 *  own package), so the prefix is derived from the root node. Every found node is
 *  recycled after reading: the a11y feed fires many times per second and the framework
 *  node pool is finite on DiLink (Codex fix 5). */
@Suppress("TooManyFunctions") // the parse plus one probe per field-diagnostics log line
object NavA11yExtractor {
    private const val TAG = "NavA11yExtractor"
    @Volatile private var readingSecondLayout = false

    /** The maneuver image; read by the parse and by [probeManeuver]. */
    private const val MANEUVER_ID = "image_maneuverballoon_maneuver"
    internal const val DISTANCE_ID = "text_maneuverballoon_distance"
    internal const val METRICS_ID = "text_maneuverballoon_metrics"
    private const val NEXT_STREET_ID = "text_nextstreet"
    internal const val STATUS_ID = "status_panel_text"
    internal const val ETA_TIME_ID = "textview_eta_time"
    /** Read here and by NaviScreenReader's on-demand read, like the four above. */
    internal const val EXIT_NUMBER_ID = "exit_number_text"
    internal const val ETA_DISTANCE_ID = "textview_eta_distance"
    internal const val SPEED_LIMIT_ID = "text_speedlimit"
    /** The Navigator's second guidance layout (ids as Denza Lab reads them on a projected Navigator):
     *  issue #199, on the Han cluster the balloon leaves the window about a kilometre before a turn. */
    private const val NEXT_MANEUVER_ID = "next_maneuver_image"
    private const val NEXT_DISTANCE_ID = "next_maneuver_distance_value"
    private const val NEXT_UNIT_ID = "next_maneuver_distance_unit"
    /** Same layout family; whether it is the next maneuver or the one after is unknown, so it is
     *  only counted, never read. */
    private const val UPCOMING_ID = "next_upcoming_maneuver"
    /** The widgets the parse decides guidance by, counted by [countIds] under these names. */
    private val TRACED_IDS = listOf(
        "maneuver" to MANEUVER_ID, "distance" to DISTANCE_ID, "metrics" to METRICS_ID,
        "nextstreet" to NEXT_STREET_ID, "status" to STATUS_ID, "eta" to ETA_TIME_ID,
        "next" to NEXT_MANEUVER_ID, "nextdist" to NEXT_DISTANCE_ID, "upcoming" to UPCOMING_ID,
    )
    /** Children of the maneuver node and extras keys per node the unknown-maneuver probe lists. */
    private const val MAX_PROBE_CHILDREN = 6
    private const val MAX_PROBE_EXTRAS = 8

    private data class NodeRead(val value: String?, val found: Boolean)

    sealed class ReadResult {
        object NotNavigator : ReadResult()
        data class NoGuidance(val hasGuidanceWidgets: Boolean = false) : ReadResult()
        data class Guidance(val data: NavGuidance) : ReadResult()

        override fun toString(): String = this::class.java.simpleName
    }

    internal fun resetForTest() {
        readingSecondLayout = false
    }

    fun read(root: AccessibilityNodeInfo?): ReadResult {
        if (root == null) return ReadResult.NotNavigator
        val pkg = root.packageName?.toString() ?: return ReadResult.NotNavigator
        if (pkg !in NavPackages.GUIDANCE_SOURCES) return ReadResult.NotNavigator
        return if (readingSecondLayout) readSecondFirst(root, pkg) else readPrimaryFirst(root, pkg)
    }

    /** Gate-first read starting with the balloon layout: auxiliary fields are queried only when
     *  at least one gate field carries text, so free-drive pays only the 5 gate IPCs. */
    private fun readPrimaryFirst(root: AccessibilityNodeInfo, pkg: String): ReadResult {
        val maneuver = readDesc(root, "$pkg:id/$MANEUVER_ID")
        val distance = readText(root, "$pkg:id/$DISTANCE_ID")
        val nextStreet = readText(root, "$pkg:id/$NEXT_STREET_ID")
        if (maneuver.value != null || distance.value != null || nextStreet.value != null) {
            parsePrimary(root, pkg, maneuver, distance, nextStreet)?.let { return it }
        }
        val nextManeuver = readDesc(root, "$pkg:id/$NEXT_MANEUVER_ID")
        val nextDistance = readText(root, "$pkg:id/$NEXT_DISTANCE_ID")
        if (nextManeuver.value != null || nextDistance.value != null) {
            parseSecond(root, pkg, nextManeuver, nextDistance, nextStreet.value)?.let { return it }
        }
        val hasWidgets = maneuver.found || distance.found || nextStreet.found ||
            nextManeuver.found || nextDistance.found
        return ReadResult.NoGuidance(hasGuidanceWidgets = hasWidgets)
    }

    /** Gate-first read starting with the second layout when it was active on the previous tick. */
    private fun readSecondFirst(root: AccessibilityNodeInfo, pkg: String): ReadResult {
        val nextManeuver = readDesc(root, "$pkg:id/$NEXT_MANEUVER_ID")
        val nextDistance = readText(root, "$pkg:id/$NEXT_DISTANCE_ID")
        if (nextManeuver.value != null || nextDistance.value != null) {
            val nextStreet = textOf(root, "$pkg:id/$NEXT_STREET_ID")
            parseSecond(root, pkg, nextManeuver, nextDistance, nextStreet)?.let { return it }
        }
        val maneuver = readDesc(root, "$pkg:id/$MANEUVER_ID")
        val distance = readText(root, "$pkg:id/$DISTANCE_ID")
        val nextStreet = readText(root, "$pkg:id/$NEXT_STREET_ID")
        if (maneuver.value != null || distance.value != null || nextStreet.value != null) {
            parsePrimary(root, pkg, maneuver, distance, nextStreet)?.let { return it }
        }
        val hasWidgets = nextManeuver.found || nextDistance.found ||
            maneuver.found || distance.found || nextStreet.found
        return ReadResult.NoGuidance(hasGuidanceWidgets = hasWidgets)
    }

    private fun parsePrimary(
        root: AccessibilityNodeInfo,
        pkg: String,
        maneuver: NodeRead,
        distance: NodeRead,
        nextStreet: NodeRead,
    ): ReadResult.Guidance? {
        val raw = NavGuidanceParser.RawFields(
            maneuverDesc = maneuver.value,
            exitNumber = textOf(root, "$pkg:id/$EXIT_NUMBER_ID"),
            distance = distance.value,
            distanceUnit = textOf(root, "$pkg:id/$METRICS_ID"),
            nextStreet = nextStreet.value,
            statusPanel = textOf(root, "$pkg:id/$STATUS_ID"),
            etaTime = descOrTextOf(root, "$pkg:id/$ETA_TIME_ID"),
            etaDistance = textOf(root, "$pkg:id/$ETA_DISTANCE_ID"),
            speedLimit = textOf(root, "$pkg:id/$SPEED_LIMIT_ID"),
        )
        val parsed = NavGuidanceParser.parse(raw) ?: return null
        noteLayout(secondLayout = false)
        // #325: Navigator 24.x shows the maneuver node without a description; already known from maneuver.found.
        val undescribed = maneuver.value == null && maneuver.found
        return ReadResult.Guidance(if (undescribed) parsed.copy(maneuverUndescribed = true) else parsed)
    }

    private fun parseSecond(
        root: AccessibilityNodeInfo,
        pkg: String,
        nextManeuver: NodeRead,
        nextDistance: NodeRead,
        nextStreetValue: String?,
    ): ReadResult.Guidance? {
        // exitNumber is the balloon's: dropped (and not queried), or a stale one turns the turn into a roundabout exit.
        val raw = NavGuidanceParser.RawFields(
            maneuverDesc = nextManeuver.value,
            exitNumber = null,
            distance = nextDistance.value,
            distanceUnit = textOf(root, "$pkg:id/$NEXT_UNIT_ID"),
            nextStreet = nextStreetValue,
            statusPanel = textOf(root, "$pkg:id/$STATUS_ID"),
            etaTime = descOrTextOf(root, "$pkg:id/$ETA_TIME_ID"),
            etaDistance = textOf(root, "$pkg:id/$ETA_DISTANCE_ID"),
            speedLimit = textOf(root, "$pkg:id/$SPEED_LIMIT_ID"),
        )
        val parsed = NavGuidanceParser.parse(raw) ?: return null
        noteLayout(secondLayout = true)
        return ReadResult.Guidance(parsed)
    }

    /** One log line per switch between the balloon and the second layout, never per read. */
    private fun noteLayout(secondLayout: Boolean) {
        if (secondLayout == readingSecondLayout) return
        readingSecondLayout = secondLayout
        Log.i(TAG, if (secondLayout) "guidance read from the second layout" else "guidance read from the balloon again")
    }

    /** Raw view of the maneuver image for the unknown-maneuver log: how many nodes carry its id,
     *  and the class and masked contentDescription of the one the parse reads (the first non-blank,
     *  else the first), then that node's other properties and its first [MAX_PROBE_CHILDREN]
     *  children's (#198: which property, if any, carries the direction). The nodes are recycled;
     *  [root] stays the caller's. */
    internal fun probeManeuver(root: AccessibilityNodeInfo): String {
        val pkg = root.packageName?.toString() ?: return "found=0"
        val nodes = runCatching { root.findAccessibilityNodeInfosByViewId("$pkg:id/$MANEUVER_ID") }
            .getOrNull().orEmpty()
        try {
            if (nodes.isEmpty()) return "found=0"
            val descs = nodes.map { runCatching { it.contentDescription?.toString() }.getOrNull() }
            val read = descs.indexOfFirst { !it.isNullOrBlank() }.coerceAtLeast(0)
            val cls = runCatching { nodes[read].className?.toString() }.getOrNull()
            return "found=${nodes.size} class=$cls desc=${maskValue(descs[read])} " +
                "node${formatNode(nodeFacts(nodes[read], withDesc = false))} ${probeChildren(nodes[read])}"
        } finally {
            recycleAll(nodes)
        }
    }

    /** `children=N` and the facts of the first [MAX_PROBE_CHILDREN]; each child is recycled. */
    private fun probeChildren(node: AccessibilityNodeInfo): String {
        val count = runCatching { node.childCount }.getOrNull() ?: return "children=?"
        val shown = (0 until minOf(count, MAX_PROBE_CHILDREN)).joinToString(" ") { i ->
            val child = runCatching { node.getChild(i) }.getOrNull() ?: return@joinToString "[$i]null"
            try {
                "[$i]${formatNode(nodeFacts(child, withDesc = true))}"
            } finally {
                @Suppress("DEPRECATION")
                runCatching { child.recycle() }
            }
        }
        return if (shown.isEmpty()) "children=$count" else "children=$count $shown"
    }

    /** What a node exposes for the probe line; every value is masked by [formatNode]. */
    internal data class NodeFacts(
        val viewId: String?,
        val className: String?,
        /** Log name -> raw value; null = the property is absent and is left out of the line. */
        val fields: List<Pair<String, String?>>,
        val drawingOrder: Int?,
        val selected: Boolean?,
        val checked: Boolean?,
        val extrasKeys: List<String>,
    )

    /** [withDesc] false for the maneuver node, whose description the line already gives;
     *  stateDescription exists from API 30. */
    private fun nodeFacts(node: AccessibilityNodeInfo, withDesc: Boolean): NodeFacts {
        fun read(get: () -> CharSequence?): String? = runCatching { get()?.toString() }.getOrNull()
        val state = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) read { node.stateDescription } else null
        return NodeFacts(
            viewId = runCatching { node.viewIdResourceName }.getOrNull(),
            className = read { node.className },
            fields = listOf(
                "text" to read { node.text },
                "desc" to if (withDesc) read { node.contentDescription } else null,
                "state" to state,
                "tooltip" to read { node.tooltipText },
                "hint" to read { node.hintText },
                "pane" to read { node.paneTitle },
            ),
            drawingOrder = runCatching { node.drawingOrder }.getOrNull(),
            selected = runCatching { node.isSelected }.getOrNull(),
            checked = runCatching { node.isChecked }.getOrNull(),
            extrasKeys = runCatching { node.extras?.keySet()?.toList() }.getOrNull().orEmpty(),
        )
    }

    /** One node for the probe line: the id without its package, the class without its package,
     *  each present field masked by [maskValue], `?` for what could not be read. */
    internal fun formatNode(facts: NodeFacts): String {
        val fields = facts.fields.filter { it.second != null }
            .joinToString("") { (name, value) -> " $name=${maskValue(value)}" }
        val extras = facts.extrasKeys.sorted().take(MAX_PROBE_EXTRAS).joinToString(",")
        return "{id=${facts.viewId?.substringAfter(":id/") ?: "?"} " +
            "cls=${facts.className?.substringAfterLast('.') ?: "?"}$fields " +
            "order=${facts.drawingOrder ?: "?"} sel=${facts.selected ?: "?"} chk=${facts.checked ?: "?"} " +
            "extras=[$extras]}"
    }

    /** A node value is kept only when it is made of maneuver vocabulary (a table phrase or only
     *  vocabulary words), else `*`: any other text may be the route's street. Its length always. */
    internal fun maskValue(raw: String?): String {
        if (raw == null) return "null"
        val words = raw.split(NavManeuverRaw.SPACES).filter { it.isNotEmpty() }
        val vocabulary = NavManeuverCodes.matchedPhrase(raw) == raw.trim().lowercase() ||
            (words.isNotEmpty() && words.all { NavManeuverCodes.isVocabularyWord(it.lowercase().replace(NavManeuverRaw.EDGE_PUNCT, "")) })
        return if (vocabulary) "\"$raw\" len=${raw.length}" else "* len=${raw.length}"
    }

    /** The window [root] is drawn in, for the no-guidance log: display (API 30+), window id,
     *  type and its active/focused flags; `?` for what cannot be read. [root] stays the caller's. */
    internal fun windowFacts(root: AccessibilityNodeInfo): String {
        val windowId = runCatching { root.windowId }.getOrNull()
        val window = runCatching { root.window }.getOrNull()
        try {
            val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { window?.displayId }.getOrNull()
            } else null
            val type = runCatching { window?.type }.getOrNull()
            val active = runCatching { window?.isActive }.getOrNull()
            val focused = runCatching { window?.isFocused }.getOrNull()
            return "display=${display ?: "?"} window=${windowId ?: "?"} type=${type ?: "?"} " +
                "active=${active ?: "?"} focused=${focused ?: "?"}"
        } finally {
            @Suppress("DEPRECATION")
            runCatching { window?.recycle() }
        }
    }

    /** How many nodes carry each id the parse decides guidance by, for the no-guidance log:
     *  counts only, `?` for a lookup that threw. The nodes are recycled; [root] stays the caller's. */
    internal fun countIds(root: AccessibilityNodeInfo): String {
        val pkg = runCatching { root.packageName?.toString() }.getOrNull()
        return TRACED_IDS.joinToString(" ", prefix = "ids[", postfix = "]") { (name, id) ->
            val nodes = runCatching { root.findAccessibilityNodeInfosByViewId("$pkg:id/$id") }.getOrNull()
            recycleAll(nodes)
            "$name=${nodes?.size ?: "?"}"
        }
    }

    /** Recycles every node of a lookup; a node that throws does not keep the rest from it. */
    private fun recycleAll(nodes: List<AccessibilityNodeInfo>?) {
        @Suppress("DEPRECATION")
        nodes?.forEach { runCatching { it.recycle() } }
    }

    private fun readText(root: AccessibilityNodeInfo, viewId: String): NodeRead =
        readNodes(root, viewId) { it.text?.toString() }

    private fun readDesc(root: AccessibilityNodeInfo, viewId: String): NodeRead =
        readNodes(root, viewId) { it.contentDescription?.toString() }

    private fun textOf(root: AccessibilityNodeInfo, viewId: String): String? =
        readText(root, viewId).value

    private fun descOrTextOf(root: AccessibilityNodeInfo, viewId: String): String? =
        readNodes(root, viewId) { it.contentDescription?.toString() ?: it.text?.toString() }.value

    private inline fun readNodes(
        root: AccessibilityNodeInfo,
        viewId: String,
        crossinline extract: (AccessibilityNodeInfo) -> String?,
    ): NodeRead = runCatching {
        val nodes = root.findAccessibilityNodeInfosByViewId(viewId) ?: return@runCatching NodeRead(null, false)
        var value: String? = null
        for (node in nodes) {
            // extract() guarded per node: a stale node throwing must not leak the rest unrecycled
            if (value == null) value = runCatching { extract(node) }.getOrNull()?.takeIf { it.isNotBlank() }
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
        NodeRead(value, nodes.isNotEmpty())
    }.getOrDefault(NodeRead(null, false))
}
