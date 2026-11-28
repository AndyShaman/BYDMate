package com.bydmate.app.keypage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyFormValidatorTest {

    private fun assertFormError(expected: KeyFormError, slot: KeySlot, fields: Map<String, String>) {
        val result = KeyFormValidator.validate(slot, fields)
        assertTrue("Expected failure with $expected but got $result", result.isFailure)
        val ex = result.exceptionOrNull() as? KeyFormException
            ?: error("Expected KeyFormException, got ${result.exceptionOrNull()}")
        assertEquals(expected, ex.error)
    }

    @Test
    fun `parseUrlEncoded decodes plus, percent escapes, and UTF-8 Cyrillic`() {
        val parsed = KeyFormValidator.parseUrlEncoded(
            "key=sk-or-v1-abc%2Bdef&url=https%3A%2F%2Fx.ai%2Fv1&model=a+b",
        )
        assertEquals("sk-or-v1-abc+def", parsed["key"])
        assertEquals("https://x.ai/v1", parsed["url"])
        assertEquals("a b", parsed["model"])

        val cyrillic = KeyFormValidator.parseUrlEncoded("key=%D0%BA")
        assertEquals("к", cyrillic["key"])
    }

    @Test
    fun `openrouter trims whitespace around key`() {
        val result = KeyFormValidator.validate(KeySlot.OPENROUTER, mapOf("key" to "  sk-or-v1-abc  "))
        assertEquals(Result.success(KeySubmission(key = "sk-or-v1-abc")), result)
    }

    @Test
    fun `key validation enforces empty, spaces, max length 2048, ASCII, and allows 1-char placeholder`() {
        assertFormError(KeyFormError.EMPTY, KeySlot.OPENROUTER, mapOf("key" to ""))
        assertFormError(KeyFormError.EMPTY, KeySlot.OPENROUTER, mapOf("key" to "   "))
        assertFormError(KeyFormError.HAS_SPACES, KeySlot.OPENROUTER, mapOf("key" to "sk or"))

        assertFormError(KeyFormError.TOO_LONG, KeySlot.OPENROUTER, mapOf("key" to "a".repeat(2049)))

        val maxLenKey = "a".repeat(2048)
        assertEquals(
            Result.success(KeySubmission(key = maxLenKey)),
            KeyFormValidator.validate(KeySlot.OPENROUTER, mapOf("key" to maxLenKey)),
        )

        assertFormError(KeyFormError.NOT_ASCII, KeySlot.OPENROUTER, mapOf("key" to "ключ"))

        assertEquals(
            Result.success(KeySubmission(key = "1", baseUrl = "https://x/v1", model = "m")),
            KeyFormValidator.validate(
                KeySlot.CUSTOM,
                mapOf("key" to "1", "url" to "https://x/v1", "model" to "m"),
            ),
        )
    }

    @Test
    fun `custom validates https url, non-empty model, and trims all fields`() {
        assertFormError(
            KeyFormError.URL_NOT_HTTPS,
            KeySlot.CUSTOM,
            mapOf("key" to "k", "url" to "http://192.168.1.5:11434/v1", "model" to "m"),
        )
        assertFormError(
            KeyFormError.MODEL_EMPTY,
            KeySlot.CUSTOM,
            mapOf("key" to "k", "url" to "https://x/v1", "model" to ""),
        )

        val valid = KeyFormValidator.validate(
            KeySlot.CUSTOM,
            mapOf("key" to "k", "url" to " https://x/v1 ", "model" to " m "),
        )
        assertEquals(
            Result.success(KeySubmission(key = "k", baseUrl = "https://x/v1", model = "m")),
            valid,
        )
    }

    @Test
    fun `non-custom slots ignore url and model fields`() {
        for (slot in listOf(KeySlot.OPENROUTER, KeySlot.GOOGLE, KeySlot.MINIMAX, KeySlot.EXA)) {
            val result = KeyFormValidator.validate(
                slot,
                mapOf("key" to "sk-test", "url" to "http://not-https", "model" to ""),
            )
            assertEquals("Slot $slot should ignore url/model", Result.success(KeySubmission(key = "sk-test")), result)
        }
    }

    @Test
    fun `custom rejects invalid https url with URL_INVALID while accepting valid url`() {
        assertFormError(
            KeyFormError.URL_INVALID,
            KeySlot.CUSTOM,
            mapOf("key" to "k", "url" to "https://bad host/v1", "model" to "m"),
        )
        assertFormError(
            KeyFormError.URL_NOT_HTTPS,
            KeySlot.CUSTOM,
            mapOf("key" to "k", "url" to "http://x.com", "model" to "m"),
        )
        assertEquals(
            Result.success(KeySubmission(key = "k", baseUrl = "https://api.example.com/v1", model = "m")),
            KeyFormValidator.validate(
                KeySlot.CUSTOM,
                mapOf("key" to "k", "url" to "https://api.example.com/v1", "model" to "m"),
            ),
        )
    }
}
