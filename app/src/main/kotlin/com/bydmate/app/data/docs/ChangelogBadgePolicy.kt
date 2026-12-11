package com.bydmate.app.data.docs

import com.bydmate.app.data.local.LocalePreferences

/**
 * Quiet post-update badge policy for the built-in "What's New" screen.
 * Clean installs seed the current version quietly; upgrades show a badge until opened.
 */
object ChangelogBadgePolicy {

    private val SEMVER_REGEX = Regex("""^v?(\d+)\.(\d+)(?:\.(\d+))?(?:-([A-Za-z0-9.-]+))?$""")
    private val PRE_RELEASE_TOKEN_REGEX = Regex("""\d+|[^\d]+""")

    private data class ParsedVersion(
        val major: Int,
        val minor: Int,
        val patch: Int,
        val preRelease: String?,
    ) : Comparable<ParsedVersion> {
        override fun compareTo(other: ParsedVersion): Int {
            if (major != other.major) return major.compareTo(other.major)
            if (minor != other.minor) return minor.compareTo(other.minor)
            if (patch != other.patch) return patch.compareTo(other.patch)
            return when {
                preRelease == null && other.preRelease == null -> 0
                preRelease == null -> 1
                other.preRelease == null -> -1
                else -> comparePreRelease(preRelease, other.preRelease)
            }
        }
    }

    fun compareVersions(a: String, b: String): Int {
        val parsedA = parseSemver(a)
        val parsedB = parseSemver(b)
        if (parsedA != null && parsedB != null) {
            return parsedA.compareTo(parsedB)
        }
        return a.trim().compareTo(b.trim())
    }

    fun shouldShowUpdateBadge(
        lastSeenVersion: String?,
        currentVersion: String,
        setupCompleted: Boolean,
    ): Boolean {
        if (parseSemver(currentVersion) == null) return false
        if (!setupCompleted) return false
        if (lastSeenVersion.isNullOrBlank()) return true
        if (parseSemver(lastSeenVersion) == null) return true
        return compareVersions(currentVersion, lastSeenVersion) > 0
    }

    fun evaluateAndSeedIfCleanInstall(
        localePrefs: LocalePreferences,
        currentVersion: String,
        setupCompleted: Boolean,
        isUpgrade: Boolean = false,
    ): Boolean {
        val lastSeen = localePrefs.getLastSeenChangelogVersion()
        if (!setupCompleted) {
            if (lastSeen == null && !isUpgrade && parseSemver(currentVersion) != null) {
                localePrefs.setLastSeenChangelogVersion(currentVersion.trim())
            }
            return false
        }
        return shouldShowUpdateBadge(
            lastSeenVersion = lastSeen,
            currentVersion = currentVersion,
            setupCompleted = true,
        )
    }

    private fun parseSemver(raw: String?): ParsedVersion? {
        val trimmed = raw?.trim().orEmpty()
        val match = SEMVER_REGEX.matchEntire(trimmed) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: return null
        val patch = match.groupValues[3].ifEmpty { "0" }.toIntOrNull() ?: return null
        val pre = match.groupValues[4].takeIf { it.isNotEmpty() }
        return ParsedVersion(major, minor, patch, pre)
    }

    private fun comparePreRelease(a: String, b: String): Int {
        val partsA = a.split('.')
        val partsB = b.split('.')
        val limit = minOf(partsA.size, partsB.size)
        for (i in 0 until limit) {
            val cmp = comparePreReleaseSegment(partsA[i], partsB[i])
            if (cmp != 0) return cmp
        }
        return partsA.size.compareTo(partsB.size)
    }

    private fun comparePreReleaseSegment(a: String, b: String): Int {
        val tokensA = PRE_RELEASE_TOKEN_REGEX.findAll(a).map { it.value }.toList()
        val tokensB = PRE_RELEASE_TOKEN_REGEX.findAll(b).map { it.value }.toList()
        val limit = minOf(tokensA.size, tokensB.size)
        for (i in 0 until limit) {
            val ta = tokensA[i]
            val tb = tokensB[i]
            val cmp = if (ta[0].isDigit() && tb[0].isDigit()) {
                compareNumericStrings(ta, tb)
            } else {
                ta.compareTo(tb)
            }
            if (cmp != 0) return cmp
        }
        return tokensA.size.compareTo(tokensB.size)
    }

    private fun compareNumericStrings(a: String, b: String): Int {
        val normA = a.trimStart('0').ifEmpty { "0" }
        val normB = b.trimStart('0').ifEmpty { "0" }
        if (normA.length != normB.length) return normA.length.compareTo(normB.length)
        return normA.compareTo(normB)
    }
}
