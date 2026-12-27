package koris

import kotlinx.cinterop.*
import neton.openssl.OpenSsl
import neton.openssl.c.*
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

@OptIn(ExperimentalForeignApi::class)
private fun subjectKey(leaf: ByteArray): ByteArray = memScoped {
    leaf.usePinned { bytes ->
        val bio = checkNotNull(BIO_new_mem_buf(bytes.addressOf(0), leaf.size))
        val cert = try { checkNotNull(d2i_X509_bio(bio, null)) } finally { BIO_free(bio) }
        try {
            val key = checkNotNull(X509_get_X509_PUBKEY(cert))
            val size = i2d_X509_PUBKEY(key, null)
            check(size > 0)
            ByteArray(size).also { der ->
                der.usePinned {
                    val cursor = alloc<CPointerVar<UByteVar>>()
                    cursor.value = it.addressOf(0).reinterpret()
                    check(i2d_X509_PUBKEY(key, cursor.ptr) == size)
                }
            }
        } finally { X509_free(cert) }
    }
}
