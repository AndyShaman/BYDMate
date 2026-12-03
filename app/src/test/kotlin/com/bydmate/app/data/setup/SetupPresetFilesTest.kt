package com.bydmate.app.data.setup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class SetupPresetFilesTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun samplePreset(name: String = "Трасса") = SetupPreset(
        name = name,
        values = mapOf(
            SetupField.APP_LANGUAGE to SetupValue.Str("ru"),
            SetupField.HUD_ENABLED to SetupValue.Bool(true),
        ),
    )

    @Test fun `slug transliterates Cyrillic and drops accents`() {
        assertEquals("trassa", SetupPresetFiles.slug("Трасса"))
        assertEquals("shchet_ezh", SetupPresetFiles.slug("Щёт ёж"))
        assertEquals("zolta_lodz", SetupPresetFiles.slug("Żółta łódź"))
        assertEquals("moy_preset_1", SetupPresetFiles.slug("Мой пресет №1!"))
    }

    @Test fun `slug caps length at 40 and falls back to preset`() {
        val long = SetupPresetFiles.slug("Очень длинное название конфигурации для дальних поездок")
        assertTrue(long.length <= 40)
        assertFalse(long.endsWith("_"))

        assertEquals("preset", SetupPresetFiles.slug(""))
        assertEquals("preset", SetupPresetFiles.slug("   "))
        assertEquals("preset", SetupPresetFiles.slug("!@#$%^&*()"))
        assertEquals("preset", SetupPresetFiles.slug("高速模式"))
    }

    @Test fun `freeFile generates base name then _2 and _3 on collisions`() {
        val dir = tmp.newFolder("Download")
        val f1 = SetupPresetFiles.freeFile(dir, "Трасса")
        assertEquals("bydmate_setup_trassa.json", f1.name)
        f1.writeText("{}")

        val f2 = SetupPresetFiles.freeFile(dir, "Трасса")
        assertEquals("bydmate_setup_trassa_2.json", f2.name)
        f2.writeText("{}")

        val f3 = SetupPresetFiles.freeFile(dir, "Трасса")
        assertEquals("bydmate_setup_trassa_3.json", f3.name)
    }

    @Test fun `writeTo creates missing dir, writes parseable preset and leaves no tmp file`() {
        val parent = tmp.newFolder("Root")
        val targetDir = File(parent, "nested/presets")
        assertFalse(targetDir.exists())

        val written = SetupPresetFiles.writeTo(targetDir, samplePreset("Трасса"), "4.6.0")
        assertTrue(targetDir.exists())
        assertTrue(written.exists())
        assertEquals("bydmate_setup_trassa.json", written.name)
        assertEquals(listOf(written.name), targetDir.list()!!.toList())

        val parsed = SetupPresetCodec.parse(written.readText())
        assertTrue(parsed is SetupPresetParseResult.Ok)
        assertEquals("Трасса", (parsed as SetupPresetParseResult.Ok).preset.name)
    }

    @Test fun `readLimited enforces 64 KiB boundary`() {
        assertEquals(64 * 1024, SetupPresetFiles.MAX_FILE_BYTES)
        val dir = tmp.newFolder("Limits")

        val exactText = "a".repeat(SetupPresetFiles.MAX_FILE_BYTES)
        val exactFile = File(dir, "bydmate_setup_exact.json").apply { writeText(exactText) }
        assertEquals(exactText, SetupPresetFiles.readLimited(exactFile))

        val overFile = File(dir, "bydmate_setup_over.json").apply {
            writeBytes(ByteArray(SetupPresetFiles.MAX_FILE_BYTES + 1) { 'a'.code.toByte() })
        }
        assertNull(SetupPresetFiles.readLimited(overFile))
    }

    @Test fun `listPresetFiles scans root and direct non-hidden subfolders newest first`() {
        val dir = tmp.newFolder("Download")
        val rootPreset = File(dir, "bydmate_setup_root.json").apply {
            writeText("{}")
            setLastModified(1_000L)
        }
        val telegramDir = File(dir, "Telegram").apply { mkdirs() }
        val tgPreset = File(telegramDir, "bydmate_setup_tg.json").apply {
            writeText("{}")
            setLastModified(3_000L)
        }
        val otherSubdir = File(dir, "Shared").apply { mkdirs() }
        val sharedPreset = File(otherSubdir, "bydmate_setup_shared.json").apply {
            writeText("{}")
            setLastModified(2_000L)
        }

        // Ignored entries: hidden subfolder, 2-level nested subfolder, non-preset files, temp files.
        val hiddenDir = File(dir, ".hidden").apply { mkdirs() }
        File(hiddenDir, "bydmate_setup_hidden.json").writeText("{}")

        val deepDir = File(telegramDir, "sub").apply { mkdirs() }
        File(deepDir, "bydmate_setup_deep.json").writeText("{}")

        File(dir, "bydmate_rule_foo.json").writeText("{}")
        File(dir, ".bydmate_setup_tmp.json.tmp").writeText("{}")
        File(dir, "bydmate_setup_readme.txt").writeText("{}")

        val listed = SetupPresetFiles.listPresetFiles(dir)
        assertEquals(
            listOf(tgPreset.absolutePath, sharedPreset.absolutePath, rootPreset.absolutePath),
            listed.map { it.absolutePath },
        )
    }

    @Test fun `writeTo rejects serialized preset exceeding MAX_FILE_BYTES without leaving a file behind`() {
        val dir = tmp.newFolder("Oversized")
        val longSegment = "a".repeat(1200)
        val packages = (1..64).map { "com.example.$longSegment.p$it" }
        val preset = SetupPreset(
            name = "Oversized",
            values = mapOf(SetupField.WIDGET_HIDE_IN_APPS to SetupValue.StrList(packages)),
        )
        assertTrue(SetupPresetCodec.exportJson(preset, "4.6.0").toByteArray(Charsets.UTF_8).size > SetupPresetFiles.MAX_FILE_BYTES)

        assertThrows(IOException::class.java) {
            SetupPresetFiles.writeTo(dir, preset, "4.6.0")
        }
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }
}
