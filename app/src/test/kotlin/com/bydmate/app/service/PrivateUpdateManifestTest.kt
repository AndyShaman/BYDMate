package com.bydmate.app.service

import com.bydmate.app.service.PrivateUpdateTestData.key
import com.bydmate.app.service.PrivateUpdateTestData.payload
import com.bydmate.app.service.PrivateUpdateTestData.signedEnvelope
import com.bydmate.app.service.PrivateUpdateTestData.verifier
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class PrivateUpdateManifestTest {
    @Test
    fun acceptsCommittedFixture() {
        val manifest = readFixture()
        assertEquals(602, manifest.versionCode)
        assertEquals("6.2", manifest.versionName)
        assertEquals("Zażółć gęślą jaźń\n🚗\tBYDMate", manifest.releaseNotes)
        assertEquals(22L, manifest.apkBytes)
        assertEquals(setOf("arm64-v8a"), manifest.abis.toSet())
        assertEquals("https://bobs-mac-mini-openclaw.tail3549c7.ts.net:9444/manifest.json", PrivateUpdateManifest.MANIFEST_URL)
        assertEquals("${PrivateUpdateManifest.ORIGIN}/apk/${manifest.sha256}.apk", manifest.apkUrl)
    }

    @Test
    fun acceptsNodeFixtureOverride() {
        val override = System.getenv("BYDMATE_UPDATE_TEST_FIXTURE")
        val manifest = readFixture(override?.let(::File))
        assertEquals("bydmate-mini", manifest.channel)
        assertEquals("com.bydmate.app", manifest.packageName)
    }

    @Test
    fun rejectsTamperedPayloadAndWrongVerificationKey() {
        val envelope = JSONObject(String(signedEnvelope(), Charsets.UTF_8))
        envelope.put("payload", base64Url(payload().replace("6.2", "6.3").toByteArray()))
        rejects(envelope.toString().toByteArray())
        assertThrows(PrivateUpdateVerificationException::class.java) {
            verifier(testKey("secp256r1")).verify(signedEnvelope().inputStream())
        }
    }

    @Test
    fun rejectsWrongCurveAndMalformedSpki() {
        for (spki in listOf(testKey("secp384r1").public.encoded, byteArrayOf(0), key.public.encoded + 0.toByte())) {
            assertThrows(PrivateUpdateVerificationException::class.java) {
                PrivateUpdateManifest.Verifier(spki)
            }
        }
    }

    @Test
    fun rejectsMalformedDerAndRawSignatures() {
        val envelope = JSONObject(String(signedEnvelope(), Charsets.UTF_8))
        val valid = decodeBase64Url(envelope.getString("signature"))
        for (bad in listOf(valid + 0.toByte(), valid.copyOf(valid.size - 1), ByteArray(64))) {
            envelope.put("signature", base64Url(bad))
            rejects(envelope.toString().toByteArray())
        }
    }

    @Test
    fun acceptsOnlyCanonicalUnpaddedBase64Url() {
        val json = generateSequence(payload()) { "$it " }.first { it.toByteArray().size % 3 != 0 }
        val envelope = JSONObject(String(signedEnvelope(json), Charsets.UTF_8))
        val original = envelope.getString("payload")
        for (bad in listOf("$original=", "$original\n", "/$original", "+$original", "", alternateTailBits(original))) {
            envelope.put("payload", bad)
            rejects(envelope.toString().toByteArray())
        }
    }

    @Test
    fun requiresExactEnvelopeShape() {
        val envelope = String(signedEnvelope(), Charsets.UTF_8)
        for (bad in listOf(
            envelope.replaceFirst("{", """{"payload":"AA","""),
            envelope.replaceFirst("{", """{"payl\u006fad":"AA","""),
            envelope.replaceFirst("{", """{"extra":"AA","""),
            envelope.replaceFirst("signature", "sig"),
            """{"payload":1,"signature":"AA"}""",
            envelope.dropLast(1) + ",}",
            "$envelope {}",
            "\uFEFF$envelope",
            "\u000B$envelope",
        )) {
            rejects(bad.toByteArray())
        }
    }

    @Test
    fun requiresExactPayloadShape() {
        val valid = payload()
        for (bad in listOf(
            valid.replaceFirst("{", """{"versionCode":602,"""),
            valid.replaceFirst("{", """{"version\u0043ode":602,"""),
            valid.replaceFirst("{", """{"extra":{"key":1},"""),
            valid.replace("releaseNotes", "notes"),
            payload(notes = "").replace("\"releaseNotes\":\"\"", "\"releaseNotes\":null"),
            valid.dropLast(1) + ",}",
            "$valid true",
            valid.replace("\"6.2\"", "'6.2'"),
            valid.replace("\"6.2\"", "\"6\\'2\""),
        )) {
            rejects(signedEnvelope(bad))
        }
    }

    @Test
    fun rejectsMalformedUtf8InEnvelopeAndSignedPayload() {
        val malformed = listOf(
            byteArrayOf(0xC0.toByte(), 0xAF.toByte()),
            byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()),
            byteArrayOf(0xE2.toByte(), 0x82.toByte()),
        )
        for (invalid in malformed) {
            rejects(invalid + signedEnvelope())
            val prefix = payload(notes = "").dropLast(2).toByteArray()
            rejects(signedEnvelope(prefix + invalid + "\"}".toByteArray()))
        }
    }

    @Test
    fun enforcesBothByteLimitsBeforeParsing() {
        val envelope = signedEnvelope()
        check(envelope.size < 16 * 1024)
        val atEnvelopeLimit = envelope + ByteArray(16 * 1024 - envelope.size) { 0x20 }
        verify(atEnvelopeLimit)
        rejects(atEnvelopeLimit + 0x20.toByte())

        val valid = payload().toByteArray()
        val atPayloadLimit = valid + ByteArray(8 * 1024 - valid.size) { 0x20 }
        verify(signedEnvelope(atPayloadLimit))
        rejects(signedEnvelope(atPayloadLimit + 0x20.toByte()))
    }

    @Test
    fun acceptsInclusiveNumericBoundariesAndEmptyNotes() {
        verify(signedEnvelope(payload(version = "1", bytes = "1", minSdk = "29", notes = ""))).let {
            assertEquals(1, it.versionCode)
            assertEquals(1L, it.apkBytes)
            assertEquals(29, it.minSdk)
            assertEquals("", it.releaseNotes)
        }
        verify(signedEnvelope(payload(version = "2147483647", bytes = "536870912", minSdk = "100"))).let {
            assertEquals(Int.MAX_VALUE, it.versionCode)
            assertEquals(536870912L, it.apkBytes)
            assertEquals(100, it.minSdk)
        }
    }

    @Test
    fun rejectsNonIntegerAndOutOfRangeNumericFields() {
        for (bad in listOf("0", "-1", "0602", "+602", "602.0", "602e0", "\"602\"", "false", "2147483648")) {
            rejects(signedEnvelope(payload(version = bad)))
        }
        for (bad in listOf("0", "536870913", "9223372036854775808", "2.2e1")) {
            rejects(signedEnvelope(payload(bytes = bad)))
        }
        for (bad in listOf("28", "101", "\"29\"", "29.0")) {
            rejects(signedEnvelope(payload(minSdk = bad)))
        }
        for (bad in listOf("0", "2", "1.0", "\"1\"")) {
            rejects(signedEnvelope(payload().replace("\"schemaVersion\":1", "\"schemaVersion\":$bad")))
        }
    }

    @Test
    fun requiresFixedChannelPackageAbiAndDigestPath() {
        val valid = payload()
        for (bad in listOf(
            valid.replace("bydmate-mini", "upstream"),
            valid.replace("com.bydmate.app", "com.bydmate.other"),
            valid.replace("arm64-v8a", "x86_64"),
            valid.replace("[\"arm64-v8a\"]", "[]"),
            valid.replace("[\"arm64-v8a\"]", "[\"arm64-v8a\",\"arm64-v8a\"]"),
            valid.replace("[\"arm64-v8a\"]", "\"arm64-v8a\""),
            valid.replace("/apk/", "https://example.invalid/apk/"),
            valid.replace("/apk/", "/apk/../"),
            valid.replace(".apk", ".apk?foo=bar"),
            valid.replace(APK_SHA256, APK_SHA256.uppercase()),
            valid.replace(APK_SHA256, "a".repeat(63)),
            valid.replace(APK_SHA256, "z".repeat(64)),
            valid.replace("/apk/$APK_SHA256", "/apk/${"0".repeat(64)}"),
        )) {
            rejects(signedEnvelope(bad))
        }
    }

    @Test
    fun validatesVersionNameAndReleaseNotes() {
        val allowed = "x".repeat(28) + "9.-Z"
        assertEquals(allowed, verify(signedEnvelope(payload().replace("6.2", allowed))).versionName)
        for (bad in listOf("", "x".repeat(33), "1_2", "é", "1/2", "v 1")) {
            rejects(signedEnvelope(payload().replace("6.2", bad)))
        }

        val notes = "🚗".repeat(1024)
        assertEquals(notes, verify(signedEnvelope(payload(notes = notes))).releaseNotes)
        assertEquals("🚗\r\n\t", verify(signedEnvelope(payload(notes = "\\uD83D\\uDE97\\r\\n\\t"))).releaseNotes)
        for (bad in listOf(notes + "a", "\\u0000", "\\u007F", "\\u0085", "\\b", "\\f", "\\uD800", "\\uDC00", "\n")) {
            rejects(signedEnvelope(payload(notes = bad)))
        }
    }

    @Test
    fun expiryIsExclusiveAndLimitedToFourteenDays() {
        val max = TEST_NOW_MS + 14 * 24 * 60 * 60 * 1000L
        verify(signedEnvelope(payload(expires = (TEST_NOW_MS + 1).toString())))
        verify(signedEnvelope(payload(expires = max.toString())))
        for (bad in listOf(TEST_NOW_MS - 1, TEST_NOW_MS, max + 1, Long.MAX_VALUE)) {
            rejects(signedEnvelope(payload(expires = bad.toString())))
        }
        rejects(signedEnvelope(payload(expires = "\"$max\"")))
        rejects(signedEnvelope(payload(expires = "$max.0")))
    }

    private fun verify(envelope: ByteArray) = verifier(key).verify(envelope.inputStream())

    private fun rejects(envelope: ByteArray) {
        assertThrows(PrivateUpdateVerificationException::class.java) { verify(envelope) }
    }

    private fun readFixture(file: File? = null): PrivateUpdateManifest {
        val input = if (file == null) {
            checkNotNull(javaClass.getResourceAsStream("/private-updates/v1-fixture.json"))
        } else {
            file.inputStream()
        }
        val fixture = JSONObject(input.use(InputStream::readBytes).toString(Charsets.UTF_8))
        return PrivateUpdateManifest.Verifier(decodeBase64Url(fixture.getString("publicKeySpki"))) {
            fixture.getLong("nowMs")
        }.verify(fixture.getJSONObject("envelope").toString().byteInputStream())
    }

    private fun alternateTailBits(value: String): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        check(value.length % 4 in 2..3)
        return value.dropLast(1) + alphabet[alphabet.indexOf(value.last()) + 1]
    }
}

internal const val TEST_NOW_MS = 1795248000000L
internal const val APK_FIXTURE = "test APK fixture bytes"
internal const val APK_SHA256 = "c68265a77182efc0c1e113a4b85c9b75e5dffe556c39695795511408db504968"

internal object PrivateUpdateTestData {
    val key: KeyPair = testKey("secp256r1")

    fun verifier(key: KeyPair) = PrivateUpdateManifest.Verifier(key.public.encoded) { TEST_NOW_MS }

    fun payload(
        version: String = "602",
        bytes: String = APK_FIXTURE.length.toString(),
        minSdk: String = "29",
        expires: String = (TEST_NOW_MS + 3600000).toString(),
        notes: String = "Notes",
    ): String = """
        {"schemaVersion":1,"channel":"bydmate-mini","packageName":"com.bydmate.app","versionCode":$version,"versionName":"6.2","apkBytes":$bytes,"sha256":"$APK_SHA256","apkPath":"/apk/$APK_SHA256.apk","minSdk":$minSdk,"abis":["arm64-v8a"],"expiresAtMs":$expires,"releaseNotes":"$notes"}
    """.trimIndent()

    fun signedEnvelope(text: String = payload()) = signedEnvelope(text.toByteArray())

    fun signedEnvelope(bytes: ByteArray, signingKey: KeyPair = key): ByteArray {
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(signingKey.private)
            update(bytes)
            sign()
        }
        return """{"payload":"${base64Url(bytes)}","signature":"${base64Url(signature)}"}""".toByteArray()
    }
}

internal fun testKey(curve: String): KeyPair = KeyPairGenerator.getInstance("EC").run {
    initialize(ECGenParameterSpec(curve))
    generateKeyPair()
}

internal fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
internal fun decodeBase64Url(value: String): ByteArray = Base64.getUrlDecoder().decode(value)
