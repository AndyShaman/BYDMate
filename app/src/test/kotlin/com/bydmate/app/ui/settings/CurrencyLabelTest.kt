package com.bydmate.app.ui.settings

import com.bydmate.app.data.repository.SettingsRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class CurrencyLabelTest {

    private val ru = Locale("ru")

    @Test
    fun `known currency with distinct symbol formats symbol, code, and localized JDK name`() {
        val expectedName = java.util.Currency.getInstance("RUB").getDisplayName(ru)
        assertTrue(expectedName.isNotBlank())
        assertEquals(
            "₽ · RUB · $expectedName",
            CurrencyLabel.of(SettingsRepository.Currency("RUB", "₽"), ru),
        )
    }

    @Test
    fun `known currency whose symbol equals code does not repeat code`() {
        val expectedName = java.util.Currency.getInstance("BYN").getDisplayName(ru)
        assertTrue(expectedName.isNotBlank())
        assertEquals(
            "BYN · $expectedName",
            CurrencyLabel.of(SettingsRepository.Currency("BYN", "BYN"), ru),
        )
    }

    @Test
    fun `custom currency returns its symbol alone`() {
        assertEquals(
            "сомони",
            CurrencyLabel.of(SettingsRepository.Currency(SettingsRepository.CUSTOM_CURRENCY_CODE, "сомони"), ru),
        )
    }

    @Test
    fun `unknown currency code falls back to symbol and code`() {
        assertEquals(
            "x · XYZ",
            CurrencyLabel.of(SettingsRepository.Currency("XYZ", "x"), ru),
        )
    }
}
