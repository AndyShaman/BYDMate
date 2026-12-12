package com.bydmate.docs

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Build-time Gradle task generating JSON documentation assets under docs/ for
 * bundled What's New and User Guide screens.
 */
abstract class GenerateInAppDocsTask : DefaultTask() {

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val changelogRu: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val changelogEn: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val guideRu: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val guideEn: RegularFileProperty

    @get:Input
    abstract val failOnPrivateTerms: Property<Boolean>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val docsDir = outputDir.get().dir("docs").asFile
        docsDir.mkdirs()

        val strict = failOnPrivateTerms.get()

        val ruChangelogFile = changelogRu.get().asFile
        val enChangelogFile = changelogEn.get().asFile
        val ruGuideFile = guideRu.get().asFile
        val enGuideFile = guideEn.get().asFile

        writeDoc(
            docsDir = docsDir,
            fileName = "changelog_ru.json",
            json = InAppDocsGenerator.generateChangelogJson(
                markdown = ruChangelogFile.readText(Charsets.UTF_8),
                lang = "ru",
                sourceName = ruChangelogFile.name,
                failOnPrivateTerms = strict,
                strictMinMajorVersion = 4,
            ),
            strict = strict,
        )

        writeDoc(
            docsDir = docsDir,
            fileName = "changelog_en.json",
            json = InAppDocsGenerator.generateChangelogJson(
                markdown = enChangelogFile.readText(Charsets.UTF_8),
                lang = "en",
                sourceName = enChangelogFile.name,
                failOnPrivateTerms = strict,
                strictMinMajorVersion = null,
            ),
            strict = strict,
        )

        writeDoc(
            docsDir = docsDir,
            fileName = "guide_ru.json",
            json = InAppDocsGenerator.generateGuideJson(
                markdown = ruGuideFile.readText(Charsets.UTF_8),
                lang = "ru",
                sourceName = ruGuideFile.name,
                failOnPrivateTerms = strict,
                validateAnchors = true,
            ),
            strict = strict,
        )

        writeDoc(
            docsDir = docsDir,
            fileName = "guide_en.json",
            json = InAppDocsGenerator.generateGuideJson(
                markdown = enGuideFile.readText(Charsets.UTF_8),
                lang = "en",
                sourceName = enGuideFile.name,
                failOnPrivateTerms = strict,
                validateAnchors = true,
            ),
            strict = strict,
        )
    }

    private fun writeDoc(docsDir: File, fileName: String, json: String, strict: Boolean) {
        if (strict) {
            InAppDocsGenerator.assertNoPrivateTermsInJson(json, fileName)
        }
        File(docsDir, fileName).writeText(json, Charsets.UTF_8)
    }
}
