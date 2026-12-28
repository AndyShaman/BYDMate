package com.bydmate.app.voice

/**
 * True when the on-device recognition model and required shared VAD file(s) for [language]
 * are ready on disk.
 */
fun recognitionReadyFor(language: VoiceLanguage, models: AsrModels): Boolean =
    models.manager(models.runnableSpec(language)).isReady()

/**
 * Downloads the target on-device recognition model and required shared VAD file(s) for [language].
 */
suspend fun downloadRecognitionFor(
    language: VoiceLanguage,
    models: AsrModels,
    onProgress: (GigaAmModelManager.Phase, Int) -> Unit,
): Result<Unit> = models.manager(AsrModelSpec.forLanguage(language)).download(onProgress)
