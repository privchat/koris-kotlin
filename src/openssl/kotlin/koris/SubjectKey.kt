package koris

import kotlinx.cinterop.*
import neton.openssl.c.*

@OptIn(ExperimentalForeignApi::class)
internal actual fun subjectKey(leaf: ByteArray): ByteArray = memScoped {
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
