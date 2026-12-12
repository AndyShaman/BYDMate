package com.bydmate.app.keypage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IntegrationKeySlotsTest {

    private fun assertFormError(expected: KeyFormError, slot: KeySlot, fields: Map<String, String>) {
        val result = KeyFormValidator.validate(slot, fields)
        assertTrue("Expected failure with $expected for $slot, got $result", result.isFailure)
        val ex = result.exceptionOrNull() as? KeyFormException
            ?: error("Expected KeyFormException, got ${result.exceptionOrNull()}")
        assertEquals(expected, ex.error)
    }

    private fun assertFormFails(slot: KeySlot, fields: Map<String, String>) {
        val result = KeyFormValidator.validate(slot, fields)
        assertTrue("Expected failure for $slot with $fields, got $result", result.isFailure)
        assertTrue(
            "Expected KeyFormException for $slot with $fields, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is KeyFormException,
        )
    }

    @Test
    fun `KeySlot includes existing LLM slots and new integration slots`() {
        val expected = setOf(
            KeySlot.OPENROUTER,
            KeySlot.GOOGLE,
            KeySlot.CUSTOM,
            KeySlot.MINIMAX,
            KeySlot.EXA,
            KeySlot.TELEGRAM_BOT,
            KeySlot.ABRP_TOKEN,
            KeySlot.WEBHOOK_URL,
        )
        assertEquals(expected, KeySlot.entries.toSet())
    }

    @Test
    fun `TELEGRAM_BOT trims whitespace and rejects empty or spaces inside token`() {
        assertEquals(
            Result.success(KeySubmission(key = "123456:ABC-DEF_xyz")),
            KeyFormValidator.validate(KeySlot.TELEGRAM_BOT, mapOf("key" to "  123456:ABC-DEF_xyz  ")),
        )
        assertFormError(KeyFormError.EMPTY, KeySlot.TELEGRAM_BOT, mapOf("key" to ""))
        assertFormError(KeyFormError.EMPTY, KeySlot.TELEGRAM_BOT, mapOf("key" to "   "))
        assertFormError(KeyFormError.HAS_SPACES, KeySlot.TELEGRAM_BOT, mapOf("key" to "123456:ABC DEF_xyz"))
    }

    @Test
    fun `ABRP_TOKEN accepts valid token and rejects empty or spaces`() {
        assertEquals(
            Result.success(KeySubmission(key = "abrp-token-12345")),
            KeyFormValidator.validate(KeySlot.ABRP_TOKEN, mapOf("key" to "  abrp-token-12345  ")),
        )
        assertFormError(KeyFormError.EMPTY, KeySlot.ABRP_TOKEN, mapOf("key" to ""))
        assertFormError(KeyFormError.EMPTY, KeySlot.ABRP_TOKEN, mapOf("key" to "   "))
        assertFormError(KeyFormError.HAS_SPACES, KeySlot.ABRP_TOKEN, mapOf("key" to "abrp token 12345"))
    }

    @Test
    fun `WEBHOOK_URL accepts https and loopback http URLs and trims whitespace`() {
        assertEquals(
            Result.success(KeySubmission(key = "https://example.com/hook")),
            KeyFormValidator.validate(KeySlot.WEBHOOK_URL, mapOf("key" to "https://example.com/hook")),
        )
        assertEquals(
            Result.success(KeySubmission(key = "https://example.com/hook")),
            KeyFormValidator.validate(KeySlot.WEBHOOK_URL, mapOf("key" to "  https://example.com/hook  ")),
        )
        assertEquals(
            Result.success(KeySubmission(key = "http://127.0.0.1:8080/hook")),
            KeyFormValidator.validate(KeySlot.WEBHOOK_URL, mapOf("key" to "http://127.0.0.1:8080/hook")),
        )
        assertEquals(
            Result.success(KeySubmission(key = "http://localhost:8080/hook")),
            KeyFormValidator.validate(KeySlot.WEBHOOK_URL, mapOf("key" to "http://localhost:8080/hook")),
        )
    }

    @Test
    fun `WEBHOOK_URL rejects empty, non-http schemes, non-loopback http, spaces, and malformed URLs`() {
        assertFormError(KeyFormError.EMPTY, KeySlot.WEBHOOK_URL, mapOf("key" to ""))
        assertFormError(KeyFormError.EMPTY, KeySlot.WEBHOOK_URL, mapOf("key" to "   "))

        val invalidUrls = listOf(
            "http://192.168.1.10:8080/hook",
            "ftp://example.com/hook",
            "javascript:alert(1)",
            "file:///etc/passwd",
            "https://example.com/my hook",
            "not-a-url",
            "https://",
            "http://",
            "https://bad host/hook",
        )
        invalidUrls.forEach { url ->
            assertFormFails(KeySlot.WEBHOOK_URL, mapOf("key" to url))
        }
    }
}
