package com.bydmate.app.voice

/** Native speech-recognition runtime backing an [AsrModelSpec]. */
enum class AsrEngineKind {
    /** sherpa-onnx NeMo CTC (GigaAM v3 / v4 for RU and EN). */
    GIGAAM_CTC,

    /** sherpa-onnx NeMo Canary 180M (legacy Spanish model kept for smooth migration). */
    CANARY,

    /** Native libtinyasr_jni.so (dkaraush/tinyasr) for non-RU/EN languages. */
    TINYASR,
}

/**
 * On-device speech-recognition model descriptor.
 * Each spec unpacks into `filesDir/asr/<dirName>` and shares `filesDir/asr/silero_vad.onnx`
 * (plus `filesDir/asr/tinyasr_silero_vad.onnx` when [isTinyAsr] is true).
 */
@Suppress("LongParameterList")
data class AsrModelSpec(
    val id: String,
    val dirName: String,
    val url: String,
    val archiveBytes: Long,
    val archiveSha256: String?,
    val sizeMb: Int,
    val requiredFreeBytes: Long,
    val engine: AsrEngineKind = AsrEngineKind.GIGAAM_CTC,
    val tinyAsrLang: String? = null,
) {
    val isCanary: Boolean get() = engine == AsrEngineKind.CANARY
    val isTinyAsr: Boolean get() = engine == AsrEngineKind.TINYASR

    companion object {
        const val TINYASR_COMMIT = "39021c5372df3d311c9968583c60331e03ab097b"
        const val TINYASR_BASE_URL =
            "https://raw.githubusercontent.com/dkaraush/tinyasr/$TINYASR_COMMIT/models/"
        const val TINYASR_VAD_URL = "${TINYASR_BASE_URL}silero_vad.onnx.gz"
        const val TINYASR_VAD_ARCHIVE_SHA256 =
            "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13"

        private const val TINYASR_REQUIRED_FREE_BYTES = 120L * 1024 * 1024

        val GIGAAM_V3_RU = AsrModelSpec(
            id = "gigaam-v3-ru",
            dirName = "gigaam-v3-ru",
            url = GigaAmModelManager.MODEL_URL,
            archiveBytes = GigaAmModelManager.MODEL_ARCHIVE_BYTES,
            archiveSha256 = null,
            sizeMb = 226,
            requiredFreeBytes = GigaAmModelManager.REQUIRED_FREE_BYTES,
        )

        val GIGAAM_V4_RU_EN = AsrModelSpec(
            id = "gigaam-v4-ru-en",
            dirName = "gigaam-v4-ru-en",
            url = "https://github.com/AndyShaman/BYDMate/releases/download/asr-gigaam-v4/" +
                "sherpa-onnx-nemo-ctc-gigaam-v4-ru-en-int8.tar.bz2",
            archiveBytes = 160_261_337L,
            archiveSha256 = "6191bd6a3f666b4cdeb449d7629b08875de0aaf40afd512426fc27a31b3d064e",
            sizeMb = 153,
            requiredFreeBytes = 450L * 1024 * 1024,
        )

        /** Legacy Spanish model kept in [ALL] so existing installs keep working until TinyASR arrives. */
        val CANARY_ES = AsrModelSpec(
            id = "canary-es",
            dirName = "canary-es",
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
                "sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8.tar.bz2",
            archiveBytes = 153_692_328L,
            archiveSha256 = "7a38ed8b13f014ad632b09ff8d22e0c6f1359dd046af9235d281dfae841b9ab9",
            sizeMb = 147,
            requiredFreeBytes = 380L * 1024 * 1024,
            engine = AsrEngineKind.CANARY,
        )

        val TINYASR_ES = tinyAsr(
            id = "tinyasr-es",
            file = "en-es-it-pt.tzf.gz",
            archiveBytes = 32_201_841L,
            archiveSha256 = "7f2dcfcf16abd076769291aff538afa48ae08697c1ec69b90c7b9896f28b2e20",
            sizeMb = 31,
            lang = "es",
        )

        val TINYASR_PL = tinyAsr(
            id = "tinyasr-pl",
            file = "pl-cs-sk.tzf.gz",
            archiveBytes = 31_813_790L,
            archiveSha256 = "571550b959e5214de3d8426db75cf108eda63bb532795200c32f0838fbb91849",
            sizeMb = 30,
            lang = "pl",
        )

        val TINYASR_RO = tinyAsr(
            id = "tinyasr-ro",
            file = "ro-sq.tzf.gz",
            archiveBytes = 36_809_390L,
            archiveSha256 = "3ded1e7a2330cf38ebabbf1521d90f91ab6f3c32fbf01be009910fc190546d91",
            sizeMb = 35,
            lang = "ro",
        )

        val TINYASR_UK = tinyAsr(
            id = "tinyasr-uk",
            file = "en-ru-uk.tzf.gz",
            archiveBytes = 33_400_935L,
            archiveSha256 = "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53",
            sizeMb = 32,
            lang = "uk",
        )

        val TINYASR_KK = tinyAsr(
            id = "tinyasr-kk",
            file = "kk-ky.tzf.gz",
            archiveBytes = 37_766_871L,
            archiveSha256 = "8cebf29c2f128fbbeed46a93681f47303dc80d0418a723671ba56fe2c2da1f06",
            sizeMb = 36,
            lang = "kk",
        )

        val TINYASR_UZ = tinyAsr(
            id = "tinyasr-uz",
            file = "uz.tzf.gz",
            archiveBytes = 34_192_850L,
            archiveSha256 = "525696fb30a35ca5adb5615faec55553f451b9c2aa5401b33fa15bec2ae833b6",
            sizeMb = 33,
            lang = "uz-Latn",
        )

        val TINYASR_AR = tinyAsr(
            id = "tinyasr-ar",
            file = "ar.tzf.gz",
            archiveBytes = 31_288_207L,
            archiveSha256 = "5fe1ead077de58c3ad899b9ca8f25bf64797872ca8f8a380d41a8ed927e8cbb4",
            sizeMb = 30,
            lang = "ar",
        )

        val TINYASR_DE = tinyAsr(
            id = "tinyasr-de",
            file = "fr-de.tzf.gz",
            archiveBytes = 32_274_593L,
            archiveSha256 = "bad824503ae2250abab9004e36e863746e540209e01200a2294314e185a6b226",
            sizeMb = 31,
            lang = "de",
        )

        val TINYASR_TR = tinyAsr(
            id = "tinyasr-tr",
            file = "tr-az.tzf.gz",
            archiveBytes = 31_313_514L,
            archiveSha256 = "84120b4649fa4d0d44888ef149d03cac9e4cdfd895d3dd17739f07cc63c85f67",
            sizeMb = 30,
            lang = "tr",
        )

        val ALL: List<AsrModelSpec> = listOf(
            GIGAAM_V3_RU,
            GIGAAM_V4_RU_EN,
            CANARY_ES,
            TINYASR_ES,
            TINYASR_PL,
            TINYASR_RO,
            TINYASR_UK,
            TINYASR_KK,
            TINYASR_UZ,
            TINYASR_AR,
            TINYASR_DE,
            TINYASR_TR,
        )

        @Suppress("LongParameterList")
        private fun tinyAsr(
            id: String,
            file: String,
            archiveBytes: Long,
            archiveSha256: String,
            sizeMb: Int,
            lang: String,
        ): AsrModelSpec = AsrModelSpec(
            id = id,
            dirName = id,
            url = TINYASR_BASE_URL + file,
            archiveBytes = archiveBytes,
            archiveSha256 = archiveSha256,
            sizeMb = sizeMb,
            requiredFreeBytes = TINYASR_REQUIRED_FREE_BYTES,
            engine = AsrEngineKind.TINYASR,
            tinyAsrLang = lang,
        )

        fun byId(id: String?): AsrModelSpec? = ALL.firstOrNull { it.id == id }

        /** Target on-device recognition model for [language]. */
        fun forLanguage(language: VoiceLanguage): AsrModelSpec = when (language) {
            VoiceLanguage.RU, VoiceLanguage.EN -> GIGAAM_V4_RU_EN
            VoiceLanguage.ES -> TINYASR_ES
            VoiceLanguage.PL -> TINYASR_PL
            VoiceLanguage.RO -> TINYASR_RO
            VoiceLanguage.UK -> TINYASR_UK
            VoiceLanguage.KK -> TINYASR_KK
            VoiceLanguage.UZ -> TINYASR_UZ
            VoiceLanguage.AR -> TINYASR_AR
            VoiceLanguage.DE -> TINYASR_DE
            VoiceLanguage.TR -> TINYASR_TR
        }

        /**
         * Recognition model to run for [language] given what is ready on disk:
         * Russian keeps running an existing v3 install until v4 arrives; Spanish keeps running
         * an existing Canary 180M install until TinyASR arrives. Every other language runs [forLanguage].
         */
        fun runnableForLanguage(
            language: VoiceLanguage,
            isReady: (AsrModelSpec) -> Boolean,
        ): AsrModelSpec {
            val target = forLanguage(language)
            return when {
                language == VoiceLanguage.RU && !isReady(target) && isReady(GIGAAM_V3_RU) -> GIGAAM_V3_RU
                language == VoiceLanguage.ES && !isReady(target) && isReady(CANARY_ES) -> CANARY_ES
                else -> target
            }
        }
    }
}
