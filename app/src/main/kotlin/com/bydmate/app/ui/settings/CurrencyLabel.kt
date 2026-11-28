package com.bydmate.app.ui.settings

import com.bydmate.app.data.repository.SettingsRepository
import java.util.Currency
import java.util.Locale

/** Formats a currency for the settings picker without repeating equal parts. */
object CurrencyLabel {

    private const val SEPARATOR = " · "

    fun of(currency: SettingsRepository.Currency, locale: Locale = Locale.getDefault()): String {
        if (currency.code == SettingsRepository.CUSTOM_CURRENCY_CODE) {
            return currency.symbol
        }
        val name = runCatching { Currency.getInstance(currency.code).getDisplayName(locale) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() && it != currency.code }
        return buildList {
            if (currency.symbol.isNotBlank() && currency.symbol != currency.code) {
                add(currency.symbol)
            }
            add(currency.code)
            if (name != null) {
                add(name)
            }
        }.joinToString(SEPARATOR)
    }
}
