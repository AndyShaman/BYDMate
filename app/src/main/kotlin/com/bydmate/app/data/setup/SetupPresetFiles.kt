package com.bydmate.app.data.setup

import com.bydmate.app.data.automation.RuleShareJsonLimits
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.text.Normalizer

/** File naming, atomic writes, bounded reads, and discovery for `bydmate_setup_<slug>.json`. */
object SetupPresetFiles {
    const val FILE_PREFIX = "bydmate_setup_"
    const val FILE_SUFFIX = ".json"
    const val MAX_FILE_BYTES = 64 * 1024

    private const val SLUG_MAX = 40
    private const val READ_BUFFER_BYTES = 8 * 1024
    private const val FALLBACK_SLUG = "preset"

    private val CYRILLIC = mapOf(
        'а' to "a", 'б' to "b", 'в' to "v", 'г' to "g", 'ґ' to "g", 'д' to "d", 'е' to "e", 'ё' to "e",
        'є' to "ye", 'ж' to "zh", 'з' to "z", 'и' to "i", 'і' to "i", 'ї' to "yi", 'й' to "y", 'к' to "k",
        'л' to "l", 'м' to "m", 'н' to "n", 'о' to "o", 'п' to "p", 'р' to "r", 'с' to "s", 'т' to "t",
        'у' to "u", 'ў' to "u", 'ф' to "f", 'х' to "kh", 'ц' to "ts", 'ч' to "ch", 'ш' to "sh",
        'щ' to "shch", 'ъ' to "", 'ы' to "y", 'ь' to "", 'э' to "e", 'ю' to "yu", 'я' to "ya", 'ł' to "l",
    )

    private val COMBINING_MARKS = Regex("\\p{M}+")
    private val NON_ASCII_ALNUM = Regex("[^a-z0-9]+")

    /** Lowercase ASCII slug: Cyrillic transliterated, accents dropped, max 40 chars, fallback "preset". */
    fun slug(name: String): String {
        val latin = buildString {
            name.lowercase().forEach { c -> append(CYRILLIC[c] ?: c.toString()) }
        }
        val ascii = Normalizer.normalize(latin, Normalizer.Form.NFD).replace(COMBINING_MARKS, "")
        val cleaned = ascii.replace(NON_ASCII_ALNUM, "_").trim('_').take(SLUG_MAX).trimEnd('_')
        return cleaned.ifEmpty { FALLBACK_SLUG }
    }

    /** `bydmate_setup_<slug>.json` in [dir], or `_2`, `_3`... when that name is taken. */
    fun freeFile(dir: File, name: String): File {
        val base = FILE_PREFIX + slug(name)
        var file = File(dir, base + FILE_SUFFIX)
        var n = 2
        while (file.exists()) {
            file = File(dir, "${base}_$n$FILE_SUFFIX")
            n++
        }
        return file
    }

    /**
     * Atomically writes [preset] to a free filename inside [dir] (created if missing).
     * Uses a hidden `.tmp` sibling and renames in one step so partial writes never show up.
     */
    fun writeTo(dir: File, preset: SetupPreset, appVersion: String): File {
        val json = SetupPresetCodec.exportJson(preset, appVersion)
        val bytes = json.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_FILE_BYTES || !RuleShareJsonLimits.accepts(json)) {
            throw IOException("Preset violates size or JSON limits (${bytes.size} bytes)")
        }
        if (!dir.exists()) dir.mkdirs()
        val file = freeFile(dir, preset.name)
        val tmp = File(dir, ".${file.name}.tmp")
        try {
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) throw IOException("cannot rename ${tmp.name} to ${file.name}")
        } finally {
            tmp.delete()
        }
        return file
    }

    /** Streaming UTF-8 read of [file], returning null as soon as bytes exceed [MAX_FILE_BYTES]. */
    fun readLimited(file: File): String? {
        val out = ByteArrayOutputStream()
        file.inputStream().use { input ->
            val buffer = ByteArray(READ_BUFFER_BYTES)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                if (out.size() > MAX_FILE_BYTES) return null
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    /**
     * Preset files in [dir] and its direct non-hidden subfolders, newest first.
     */
    fun listPresetFiles(dir: File): List<File> {
        val subdirs = (dir.listFiles() ?: emptyArray()).filter { it.isDirectory && !it.name.startsWith(".") }
        return (listOf(dir) + subdirs)
            .flatMap { (it.listFiles() ?: emptyArray()).asList() }
            .filter { it.isFile && it.name.startsWith(FILE_PREFIX) && it.name.endsWith(FILE_SUFFIX) }
            .sortedByDescending { it.lastModified() }
    }
}
