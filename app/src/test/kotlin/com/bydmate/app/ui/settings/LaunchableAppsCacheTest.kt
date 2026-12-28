package com.bydmate.app.ui.settings

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import com.bydmate.app.ui.components.LaunchableAppsCache
import com.bydmate.app.ui.components.queryLaunchableApps
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class LaunchableAppsCacheTest {

    @Before
    fun setUp() {
        LaunchableAppsCache.clearForTest()
    }

    @After
    fun tearDown() {
        LaunchableAppsCache.clearForTest()
    }

    private fun fakeContext(
        entries: List<Pair<String, String>>,
        queryCounter: AtomicInteger,
        selfPackage: String = "com.bydmate.app",
    ): Context {
        val pm = mockk<PackageManager>()
        val resolved = entries.map { (pkg, label) ->
            mockk<ResolveInfo>().also { ri ->
                ri.activityInfo = ActivityInfo().apply { packageName = pkg }
                every { ri.loadLabel(pm) } returns label
            }
        }
        every { pm.queryIntentActivities(any(), any<Int>()) } answers {
            queryCounter.incrementAndGet()
            resolved
        }
        return mockk {
            every { packageManager } returns pm
            every { packageName } returns selfPackage
        }
    }

    @Test
    fun `caches result within TTL with zero repeat PackageManager queries`() {
        var nowMs = 1_000L
        LaunchableAppsCache.clockMs = { nowMs }
        val calls = AtomicInteger(0)
        val ctx = fakeContext(
            entries = listOf(
                "com.example.zeta" to "Zeta",
                "com.bydmate.app" to "BYDMate",
                "com.example.alpha" to "alpha",
                "com.example.alpha" to "alpha duplicate",
            ),
            queryCounter = calls,
        )

        assertNull(LaunchableAppsCache.peek())

        val first = queryLaunchableApps(ctx)
        assertEquals(1, calls.get())
        assertEquals(listOf("com.example.alpha", "com.example.zeta"), first.map { it.packageName })
        assertNotNull(LaunchableAppsCache.peek())

        // Advance within 60s TTL -> must be a pure cache hit
        nowMs += LaunchableAppsCache.TTL_MS - 1L
        val second = queryLaunchableApps(ctx)
        assertEquals(1, calls.get())
        assertEquals(first, second)
        assertEquals(first, LaunchableAppsCache.peek())
    }

    @Test
    fun `expires after 60s TTL and refreshes on next query`() {
        var nowMs = 10_000L
        LaunchableAppsCache.clockMs = { nowMs }
        val calls = AtomicInteger(0)
        val ctx = fakeContext(
            entries = listOf("com.example.maps" to "Maps"),
            queryCounter = calls,
        )

        queryLaunchableApps(ctx)
        assertEquals(1, calls.get())

        nowMs += LaunchableAppsCache.TTL_MS
        assertNull("Expired cache must return null on peek()", LaunchableAppsCache.peek())

        queryLaunchableApps(ctx)
        assertEquals(2, calls.get())
    }

    @Test
    fun `clearForTest drops cached entries`() {
        LaunchableAppsCache.clockMs = { 5_000L }
        val calls = AtomicInteger(0)
        val ctx = fakeContext(
            entries = listOf("com.example.music" to "Music"),
            queryCounter = calls,
        )

        queryLaunchableApps(ctx)
        assertNotNull(LaunchableAppsCache.peek())

        LaunchableAppsCache.clearForTest()
        assertNull(LaunchableAppsCache.peek())
    }
}
