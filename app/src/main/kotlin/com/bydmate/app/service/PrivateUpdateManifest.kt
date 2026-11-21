package com.bydmate.app.service

import org.bouncycastle.asn1.ASN1Encoding
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

class PrivateUpdateVerificationException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** A v1 release whose original payload bytes matched the configured signing key. */
class PrivateUpdateManifest private constructor(
    val versionCode: Int,
    val versionName: String,
    private val artifact: Artifact,
    val expiresAtMs: Long,
    val releaseNotes: String,
    private val verificationKey: PublicKey,
) {
    val apkBytes: Long get() = artifact.bytes
    val sha256: String get() = artifact.sha256
    val apkPath: String get() = artifact.path
    val minSdk: Int get() = artifact.minSdk
    val schemaVersion: Int get() = 1
    val channel: String get() = CHANNEL
    val packageName: String get() = PACKAGE_NAME
    val abis: List<String> get() = ABIS
    val apkUrl: String get() = ORIGIN + apkPath

    internal fun requireUnexpired(nowMs: Long) {
        verifyUpdate(nowMs >= 0 && expiresAtMs > nowMs && expiresAtMs - nowMs <= MAX_VALIDITY_MS) {
            "Update expiry is outside the allowed window"
        }
    }

    private data class Artifact(val bytes: Long, val sha256: String, val path: String, val minSdk: Int)

    class Verifier(pinnedSpki: ByteArray, private val nowMs: () -> Long = System::currentTimeMillis) {
        private val publicKey = readPinnedKey(pinnedSpki)

        /** The caller owns the stream. Always verify the raw bytes before parsing the payload. */
        fun verify(envelope: InputStream): PrivateUpdateManifest {
            val json = ManifestJson(readBounded(envelope, MAX_ENVELOPE_BYTES)).readObject(ENVELOPE_FIELDS)
            val payload = decodeBase64Url(json.string("payload"), MAX_PAYLOAD_BYTES)
            val signature = decodeBase64Url(json.string("signature"), MAX_SIGNATURE_BYTES)
            verifyUpdate(isCanonicalSignature(signature)) { "Invalid update signature encoding" }
            val valid = try {
                Signature.getInstance(SIGNATURE_ALGORITHM).run {
                    initVerify(publicKey)
                    update(payload)
                    verify(signature)
                }
            } catch (e: GeneralSecurityException) {
                throw PrivateUpdateVerificationException("Could not verify update signature", e)
            }
            verifyUpdate(valid) { "Update signature does not match the pinned key" }
            return readPayload(payload, publicKey).apply { requireUnexpired(nowMs()) }
        }

        internal fun requireVerifiedByPin(manifest: PrivateUpdateManifest) {
            verifyUpdate(publicKey.encoded.contentEquals(manifest.verificationKey.encoded)) {
                "Update manifest was verified against a different key"
            }
        }
    }

    companion object {
        const val ORIGIN = "https://bobs-mac-mini-openclaw.tail3549c7.ts.net:9444"
        const val MANIFEST_URL = "$ORIGIN/manifest.json"
        const val MAX_ENVELOPE_BYTES = 16 * 1024
        const val MAX_APK_BYTES = 512L * 1024 * 1024
        const val CHANNEL = "bydmate-mini"
        const val PACKAGE_NAME = "com.bydmate.app"
        private val ABIS = listOf("arm64-v8a")
        private const val MAX_PAYLOAD_BYTES = 8 * 1024
        private const val MAX_SIGNATURE_BYTES = 72
        private const val MAX_NOTES_BYTES = 4096
        private const val MAX_VALIDITY_MS = 14 * 24 * 60 * 60 * 1000L
        private const val SIGNATURE_ALGORITHM = "SHA256withECDSA"

        private val VERSION_NAME = Regex("[A-Za-z0-9.-]{1,32}")
        internal val SHA256 = Regex("[0-9a-f]{64}")
        private val BASE64_URL = Regex("[A-Za-z0-9_-]+")
        private val P256_ORDER = BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)
        private val ENVELOPE_FIELDS = setOf("payload", "signature")
        private val PAYLOAD_FIELDS = setOf(
            "schemaVersion", "channel", "packageName", "versionCode", "versionName", "apkBytes",
            "sha256", "apkPath", "minSdk", "abis", "expiresAtMs", "releaseNotes",
        )

        private fun readPayload(payload: ByteArray, publicKey: PublicKey): PrivateUpdateManifest {
            val json = ManifestJson(payload).readObject(PAYLOAD_FIELDS)
            json.integer("schemaVersion", 1L..1L)
            verifyUpdate(json.string("channel") == CHANNEL) { "Wrong update channel" }
            verifyUpdate(json.string("packageName") == PACKAGE_NAME) { "Wrong update package" }
            verifyUpdate(json.strings("abis") == ABIS) { "Wrong update ABI" }

            val versionName = json.string("versionName")
            val sha256 = json.string("sha256")
            val apkPath = json.string("apkPath")
            val notes = json.string("releaseNotes")
            verifyUpdate(VERSION_NAME.matches(versionName)) { "Invalid update version name" }
            verifyUpdate(SHA256.matches(sha256) && apkPath == "/apk/$sha256.apk") { "Invalid update APK path or digest" }
            verifyUpdate(notes.toByteArray(Charsets.UTF_8).size <= MAX_NOTES_BYTES && notes.none(::invalidNoteChar)) {
                "Invalid update release notes"
            }

            return PrivateUpdateManifest(
                versionCode = json.integer("versionCode", 1L..Int.MAX_VALUE.toLong()).toInt(),
                versionName = versionName,
                artifact = Artifact(
                    bytes = json.integer("apkBytes", 1..MAX_APK_BYTES),
                    sha256 = sha256,
                    path = apkPath,
                    minSdk = json.integer("minSdk", 29L..100L).toInt(),
                ),
                expiresAtMs = json.integer("expiresAtMs", 1..Long.MAX_VALUE),
                releaseNotes = notes,
                verificationKey = publicKey,
            )
        }

        private fun invalidNoteChar(char: Char): Boolean =
            char.isISOControl() && char != '\n' && char != '\r' && char != '\t'

        private fun readPinnedKey(spki: ByteArray): PublicKey = try {
            val info = SubjectPublicKeyInfo.getInstance(spki)
            verifyUpdate(
                info.algorithm.algorithm == X9ObjectIdentifiers.id_ecPublicKey &&
                    info.algorithm.parameters == X9ObjectIdentifiers.prime256v1 &&
                    info.getEncoded(ASN1Encoding.DER).contentEquals(spki),
            ) { "Update pin must be a DER P-256 SPKI public key" }
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))
        } catch (e: GeneralSecurityException) {
            throw PrivateUpdateVerificationException("Invalid update public key", e)
        } catch (e: IllegalArgumentException) {
            throw PrivateUpdateVerificationException("Invalid update public key encoding", e)
        }

        private fun decodeBase64Url(value: String, maxBytes: Int): ByteArray {
            verifyUpdate(value.length <= (maxBytes * 4 + 2) / 3 && BASE64_URL.matches(value)) {
                "Invalid update base64url field"
            }
            val bytes = try {
                Base64.getUrlDecoder().decode(value)
            } catch (e: IllegalArgumentException) {
                throw PrivateUpdateVerificationException("Invalid update base64url encoding", e)
            }
            verifyUpdate(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == value) {
                "Noncanonical update base64url encoding"
            }
            return bytes
        }

        private fun isCanonicalSignature(bytes: ByteArray): Boolean = try {
            val sequence = ASN1Sequence.getInstance(bytes)
            sequence.size() == 2 && (0..1).map { ASN1Integer.getInstance(sequence.getObjectAt(it)).value }.let { ints ->
                ints.all { it.signum() > 0 && it < P256_ORDER } &&
                    DERSequence(ints.map(::ASN1Integer).toTypedArray()).encoded.contentEquals(bytes)
            }
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}

internal inline fun verifyUpdate(condition: Boolean, message: () -> String) {
    if (!condition) throw PrivateUpdateVerificationException(message())
}

internal fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        val count = input.read(buffer, 0, minOf(buffer.size, maxBytes - output.size() + 1))
        if (count == -1) return output.toByteArray()
        verifyUpdate(count <= maxBytes - output.size()) { "Update input exceeds its byte limit" }
        output.write(buffer, 0, count)
    }
}

private class ManifestFields(private val values: Map<String, Any>) {
    fun string(name: String): String = values[name] as? String
        ?: throw PrivateUpdateVerificationException("Expected a string for update field $name")

    fun integer(name: String, range: LongRange): Long {
        val number = values[name] as? Long
        verifyUpdate(number != null && number in range) { "Expected a bounded integer for update field $name" }
        return checkNotNull(number)
    }

    fun strings(name: String): List<*> = values[name] as? List<*>
        ?: throw PrivateUpdateVerificationException("Expected an array for update field $name")
}

/** Reads the JSON subset used by v1. Both objects are flat and only the ABI field can hold an array. */
private class ManifestJson(bytes: ByteArray) {
    private val text = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: CharacterCodingException) {
        throw PrivateUpdateVerificationException("Malformed UTF-8 in update JSON", e)
    }
    private var offset = 0

    fun readObject(fields: Set<String>): ManifestFields {
        expect('{')
        val values = mutableMapOf<String, Any>()
        while (!take('}')) {
            if (values.isNotEmpty()) expect(',')
            val name = readString()
            verifyUpdate(name in fields && name !in values) { "Unknown or duplicate update JSON field" }
            expect(':')
            values[name] = when (peek()) {
                '"' -> readString()
                '[' -> readStrings()
                else -> readInteger()
            }
        }
        verifyUpdate(values.keys == fields && peek() == null) { "Missing fields or trailing update JSON data" }
        return ManifestFields(values)
    }

    private fun readStrings(): List<String> {
        expect('[')
        val strings = mutableListOf<String>()
        while (!take(']')) {
            if (strings.isNotEmpty()) expect(',')
            strings += readString()
        }
        return strings
    }

    private fun readString(): String {
        val token = readToken(STRING)
        val value = ESCAPE.replace(token.substring(1, token.length - 1)) { match ->
            when (val char = match.value[1]) {
                'u' -> match.value.substring(2).toInt(16).toChar().toString()
                'b' -> "\b"
                'f' -> "\u000c"
                'n' -> "\n"
                'r' -> "\r"
                't' -> "\t"
                else -> char.toString()
            }
        }
        verifyUpdate(Charsets.UTF_8.newEncoder().canEncode(value)) { "Invalid Unicode in update JSON string" }
        return value
    }

    private fun readInteger(): Long = readToken(INTEGER).toLongOrNull()
        ?: throw PrivateUpdateVerificationException("Update JSON integer exceeds its numeric bounds")

    private fun readToken(pattern: Regex): String {
        peek()
        val match = pattern.matchAt(text, offset)
            ?: throw PrivateUpdateVerificationException("Invalid update JSON value")
        offset = match.range.last + 1
        return match.value
    }

    private fun expect(char: Char) {
        verifyUpdate(take(char)) { "Invalid update JSON structure" }
    }

    private fun take(char: Char): Boolean {
        if (peek() != char) return false
        offset++
        return true
    }

    private fun peek(): Char? {
        while (text.getOrNull(offset) in JSON_WHITESPACE) offset++
        return text.getOrNull(offset)
    }

    companion object {
        private val JSON_WHITESPACE = setOf(' ', '\t', '\r', '\n')
        private val STRING = Regex(""""(?:[^"\\\x00-\x1F]|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*+"""")
        private val ESCAPE = Regex("""\\(?:u[0-9a-fA-F]{4}|.)""")
        private val INTEGER = Regex("-?(?:0|[1-9][0-9]*)")
    }
}
