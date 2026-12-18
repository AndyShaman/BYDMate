package com.bydmate.app.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoContainerFallbackTest {

    private class RecordingExec(private val codes: MutableList<Int>) : (String, String) -> Int {
        val scripts = mutableListOf<String>()
        val args = mutableListOf<String>()
        override fun invoke(script: String, arg: String): Int {
            scripts += script
            args += arg
            return codes.removeAt(0)
        }
    }

    @Test
    fun `snake_case success never tries CamelCase`() {
        val exec = RecordingExec(mutableListOf(0))
        assertTrue(autoContainerCall(16, exec))
        assertEquals(1, exec.scripts.size)
        assertTrue(exec.scripts[0].contains("auto_container"))
        assertTrue(exec.scripts[0].contains("i32 1000"))
        assertEquals("16", exec.args[0])
    }

    @Test
    fun `snake_case failure falls back to CamelCase`() {
        val exec = RecordingExec(mutableListOf(10, 0))
        assertTrue(autoContainerCall(18, exec))
        assertEquals(2, exec.scripts.size)
        assertTrue(exec.scripts[1].contains("AutoContainer"))
        assertFalse(exec.scripts[1].contains("auto_container"))
        assertTrue(exec.scripts[1].contains("i32 1000"))
        assertEquals("18", exec.args[1])
    }

    @Test
    fun `both names failing returns false`() {
        val exec = RecordingExec(mutableListOf(10, 10))
        assertFalse(autoContainerCall(0, exec))
        assertEquals(2, exec.scripts.size)
    }

    @Test
    fun `activation cmd 35 is whitelisted`() {
        val exec = RecordingExec(mutableListOf(10, 0))
        assertTrue(autoContainerCall(35, exec))
        assertEquals("35", exec.args[1])
        assertTrue(exec.scripts[1].contains("AutoContainer"))
    }

    @Test
    fun `non-whitelisted cmd throws before any exec`() {
        val exec = RecordingExec(mutableListOf())
        assertThrows(IllegalArgumentException::class.java) { autoContainerCall(17, exec) }
        // 30 resizes the cluster to the 12.3" profile and 1 detaches Qt: never sent by this app.
        assertThrows(IllegalArgumentException::class.java) { autoContainerCall(30, exec) }
        assertThrows(IllegalArgumentException::class.java) { autoContainerCall(1, exec) }
        assertEquals(0, exec.scripts.size)
    }

    @Test
    fun `shExecBoundedResult kills a hung command and returns non-zero exit code within timeout`() {
        val startMs = System.currentTimeMillis()
        val result = shExecBoundedResult("sleep 10", timeoutMs = 200L)
        val elapsedMs = System.currentTimeMillis() - startMs
        assertNotEquals(0, result.code)
        assertTrue("expected bounded timeout under 3000ms, took ${elapsedMs}ms", elapsedMs < 3_000L)

        val ok = shExecBoundedResult("echo ok", timeoutMs = 2_000L)
        assertEquals(0, ok.code)
        assertEquals("ok", ok.stdout)
    }

    @Test
    fun `parseDisplayListResult rejects non-zero exit code and truncated or empty dumpsys output`() {
        assertNull(parseDisplayListResult(CmdResult(code = -1, stdout = DisplayDumpFixtures.DILINK4)))
        assertNull(parseDisplayListResult(CmdResult(code = 1, stdout = DisplayDumpFixtures.DILINK4)))
        assertNull(parseDisplayListResult(CmdResult(code = 0, stdout = "garbled truncated output")))

        val parsed = parseDisplayListResult(CmdResult(code = 0, stdout = DisplayDumpFixtures.DILINK4))
        assertNotNull(parsed)
        assertTrue(parsed?.any { it.id == 0 } == true)
    }
}
