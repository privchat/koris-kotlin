package koris

import neton.openssl.OpenSsl
import kotlin.io.encoding.Base64

/** Canonical SHA-256 pins for leaf SubjectPublicKeyInfo, in addition to CA and SAN checks. */
class SpkiPins(values: Collection<String>) {
    private val pins = values.toSet().also {
        require(it.isNotEmpty() && it.all { pin ->
            pin.length == 44 && Base64.decode(pin).let { bytes ->
                bytes.size == 32 && Base64.encode(bytes) == pin
            }
        }) { "Expected base64 SHA-256 SPKI pins" }
    }

    internal fun verify(leaf: ByteArray) {
        check(Base64.encode(OpenSsl.sha256(subjectKey(leaf))) in pins) { "Koris SPKI mismatch" }
    }
}

internal expect fun subjectKey(leaf: ByteArray): ByteArray
