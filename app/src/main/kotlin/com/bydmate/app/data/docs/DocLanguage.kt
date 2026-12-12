package com.bydmate.app.data.docs

import java.util.Locale

/** Language bucket for bundled in-app documentation assets (RU and EN). */
enum class DocLanguage(val code: String) {
    RU("ru"),
    EN("en");

    companion object {
        fun forAppLanguage(languageTag: String?): DocLanguage {
            val primary = languageTag
                ?.trim()
                ?.lowercase(Locale.ROOT)
                ?.substringBefore('-')
                ?.substringBefore('_')
                .orEmpty()
            return when (primary) {
                "", "ru", "be" -> RU
                else -> EN
            }
        }

        fun fromCode(code: String?): DocLanguage =
            when (code?.trim()?.lowercase(Locale.ROOT)) {
                "ru" -> RU
                "en" -> EN
                else -> forAppLanguage(code)
            }
    }
}
