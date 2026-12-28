package koris

import kotlin.test.*
import kotlinx.serialization.json.*

class BinaryTest {
    @Test fun admissionRefusalIsExactAndRedacted() {
        fun checkFailure(code: Int, text: String, expected: WriteFailure) {
            val data = text.encodeToByteArray()
            val failure = assertFailsWith<KorisException> {
                Binary.reply(byteArrayOf(0, code.toByte(), 0, 0, 0, data.size.toByte()) + data)
            }
            assertEquals("koris error $code", failure.message)
            assertEquals(expected, WriteFailure.classify(failure))
        }
        checkFailure(8, "proposal queue saturated", WriteFailure.RejectedBeforeRaft)
        checkFailure(8, "request capacity exhausted", WriteFailure.RejectedBeforeRaft)
        checkFailure(8, "proposal queue saturated!", WriteFailure.Capacity)
        checkFailure(8, "response too large", WriteFailure.Capacity)
        checkFailure(14, "proposal queue saturated", WriteFailure.OutcomeUnknown)
        checkFailure(4, "", WriteFailure.OutcomeUnknown)
        checkFailure(3, "", WriteFailure.Other)
        assertEquals(WriteFailure.OutcomeUnknown, WriteFailure.classify(Exception("closed")))
    }

    // Compact Put is outbound only. Check its wire layout independently of the SDK writer.
    private fun validatePut(data: ByteArray) {
        var pos = 0
        fun length(width: Int): Long {
            var n = 0L
            repeat(width) { n = n * 256 + (data[pos++].toInt() and 255) }
            return n
        }
        val flag = length(1)
        require(flag in 0L..1L)
        val key = length(2)
        require(key in 1L..(data.size - pos).toLong())
        pos += key.toInt()
        val value = length(4)
        require(pos + value + flag * 8 == data.size.toLong())
    }

    @Test fun limits() {
        val max = 1024 * 1024
        for (n in listOf(max - 1, max)) {
            val b = Binary.put(byteArrayOf(1), ByteArray(n - 8))
            assertEquals(n, b.size)
            validatePut(b)
        }
        val over = ByteArray(max + 1)
        assertEquals(8, assertFailsWith<KorisException> { Binary.put(byteArrayOf(1), ByteArray(max - 7)) }.code)
        assertEquals(8, assertFailsWith<KorisException> { Binary.reply(over) }.code)
        assertEquals(8, assertFailsWith<KorisException> { Binary.push(over) }.code)
    }

    @Test fun exactReplyAndPushLimits() {
        fun int32(n: Int) = ByteArray(4) { (n ushr (24 - it * 8)).toByte() }
        for (n in listOf(Binary.LIMIT - 1, Binary.LIMIT)) {
            fun record(length: Int): ByteArray {
                val text = length - 9
                return byteArrayOf(7,0,1,15,5) + int32(text) + ByteArray(text) { 97 }
            }
            val reply = Binary.reply(byteArrayOf(0,0) + record(n - 2))
            assertEquals(n - 11, reply.getValue("message").jsonPrimitive.content.length)
            val push = Binary.push(byteArrayOf(0,0,0,0,0,0,0,1,1) + record(n - 9))
            assertEquals(n - 18, push.getValue("result").jsonObject.getValue("message").jsonPrimitive.content.length)
        }
        assertEquals(ErrorCode.PermissionDenied, assertFailsWith<KorisException> {
            Binary.reply(byteArrayOf(0,7,0,0,0,0))
        }.status)
        assertFails { Binary.reply(byteArrayOf(0,17,0,0,0,0)) }
    }

    @Test fun wireVectors() {
        // Byte-for-byte copy of koris-protocol/vectors.tsv
        val vectors = """
hello 00010001000000000000000f
put 00000864656d6f2f6b65790000000576616c7565
range 07000101080000000161
badput 8000016100000000
badput 000001610000000000
badput 00000161ffffffff
bad 07000201000100
bad 0500000001ff
bad 06ffff
bad 07000000
bad ff
hint 00000000000000010200000003
badpush 00000000000000010200000000
badpush 0000000000000001040011
""".trim()
        for (line in vectors.lines()) {
            val (kind,hex) = line.split(" ")
            val b = hex.hexToByteArray()
            when (kind) {
                "hello" -> assertContentEquals(b,Binary.hello)
                "range" -> {
                    val v = buildJsonObject { put("key","YQ==") }
                    assertContentEquals(b,Binary.request(BizType.KvRange,v))
                    assertEquals(v,Binary.record(b))
                }
                "put" -> assertContentEquals(b,Binary.request(BizType.KvPut,buildJsonObject {
                    put("key","demo/key".encoded())
                    put("value","value".encoded())
                }))
                "hint" -> assertEquals(3,Binary.push(b).getValue("result").jsonObject.getValue("batches").jsonPrimitive.int)
                "badpush" -> assertFails { Binary.push(b) }
                "bad" -> assertFails { Binary.record(b) }
                "badput" -> assertFails { validatePut(b) }
                else -> fail("unrecognized vector")
            }
        }
        assertEquals(BizType.entries.size, BizType.entries.map { it.code }.distinct().size)
    }
}
