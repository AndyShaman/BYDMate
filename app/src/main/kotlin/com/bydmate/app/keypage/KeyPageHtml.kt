package com.bydmate.app.keypage

/** Builds the minimal inline-CSS HTML pages served to the phone browser. Never writes the key into HTML. */
internal object KeyPageHtml {

    private const val CSS =
        "body{font-family:-apple-system,system-ui,sans-serif;margin:0;padding:24px 16px;" +
            "background:#111;color:#f5f5f5;max-width:480px;margin-inline:auto}" +
            "h1{font-size:22px;margin:0 0 20px}" +
            "label{display:block;font-size:15px;margin:14px 0 6px;color:#ccc}" +
            "input{width:100%;box-sizing:border-box;font-size:16px;padding:14px 12px;" +
            "border-radius:10px;border:1px solid #444;background:#1e1e1e;color:#fff}" +
            "button{width:100%;margin-top:22px;font-size:17px;font-weight:600;padding:15px;" +
            "border:0;border-radius:10px;background:#2f80ed;color:#fff}" +
            ".err{background:#4a1c1c;color:#ffd6d6;padding:12px;border-radius:8px;margin:0 0 16px}" +
            ".ok{background:#193d28;color:#d6ffe4;padding:14px;border-radius:8px;font-size:16px}"

    fun renderForm(
        slot: KeySlot,
        texts: KeyPageTexts,
        error: String? = null,
        reflectedUrl: String = "",
        reflectedModel: String = "",
    ): String = buildString {
        appendHead(texts.title, texts.lang)
        append("<h1>").append(escapeHtml(texts.title)).append("</h1>")
        if (!error.isNullOrEmpty()) {
            append("<p class=\"err\">").append(escapeHtml(error)).append("</p>")
        }
        append("<form method=\"post\">")
        if (slot == KeySlot.CUSTOM) {
            append("<label for=\"url\">").append(escapeHtml(texts.urlLabel)).append("</label>")
            append("<input id=\"url\" name=\"url\" type=\"url\" value=\"")
                .append(escapeHtml(reflectedUrl))
                .append("\" autocomplete=\"off\" autocapitalize=\"off\" spellcheck=\"false\" required>")
            append("<label for=\"model\">").append(escapeHtml(texts.modelLabel)).append("</label>")
            append("<input id=\"model\" name=\"model\" type=\"text\" value=\"")
                .append(escapeHtml(reflectedModel))
                .append("\" autocomplete=\"off\" autocapitalize=\"off\" spellcheck=\"false\" required>")
        }
        val inputType = if (slot == KeySlot.WEBHOOK_URL) "url" else "password"
        append("<label for=\"key\">").append(escapeHtml(texts.keyLabel)).append("</label>")
        append(
            "<input id=\"key\" name=\"key\" type=\"$inputType\" " +
                "autocomplete=\"off\" autocapitalize=\"off\" spellcheck=\"false\" required>"
        )
        append("<button type=\"submit\">").append(escapeHtml(texts.submitButton)).append("</button>")
        append("</form></body></html>")
    }

    fun renderAccepted(texts: KeyPageTexts, message: String): String = buildString {
        appendHead(texts.title, texts.lang)
        append("<h1>").append(escapeHtml(texts.title)).append("</h1>")
        append("<p class=\"ok\">").append(escapeHtml(message)).append("</p>")
        append("</body></html>")
    }

    fun escapeHtml(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    private fun StringBuilder.appendHead(title: String, lang: String) {
        val safeLang = lang.trim().ifBlank { "en" }
        append("<!DOCTYPE html><html lang=\"").append(escapeHtml(safeLang)).append("\"><head>")
        append("<meta charset=\"utf-8\">")
        append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        append("<title>").append(escapeHtml(title)).append("</title>")
        append("<style>").append(CSS).append("</style>")
        append("</head><body>")
    }
}
