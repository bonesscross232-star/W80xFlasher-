package dev.w801.flasher.serial

import java.io.ByteArrayOutputStream

/**
 * LNK1 v1 wire codec. UART is a byte stream; callers may feed arbitrary
 * fragments and this parser preserves incomplete frames between calls.
 */
object UartLinkProtocol {
    const val HEADER_SIZE = 24
    const val MAX_PAYLOAD = 2048
    const val VERSION = 1

    enum class Type(val id: Int) {
        HELLO(0x01), START(0x02), STARTED(0x03), DATA(0x04),
        ACK(0x05), NAK(0x06), STATUS(0x07), STOP(0x08),
        RESULT(0x09), ERROR(0x0A);

        companion object {
            fun fromId(id: Int) = values().firstOrNull { it.id == id }
        }
    }

    data class Frame(
        val type: Type,
        val flags: Int,
        val testId: Long,
        val sequence: Long,
        val payload: ByteArray
    )

    data class Counters(
        val generatedFrames: Long,
        val uartWriteCalls: Long,
        val uartWriteBytesReturned: Long,
        val txDoneBytes: Long,
        val ackedFrames: Long,
        val retries: Long,
        val ackTimeouts: Long,
        val nakReceived: Long,
        val protocolErrors: Long
    )

    class Parser {
        private val pending = ByteArrayOutputStream()
        var badHeaders: Long = 0
            private set
        var badPayloads: Long = 0
            private set
        var discardedBytes: Long = 0
            private set
        var lastErrorDescription: String? = null
            private set
        var firstFeedErrorDescription: String? = null
            private set

        @Synchronized
        fun feed(bytes: ByteArray): List<Frame> {
            firstFeedErrorDescription = null
            if (bytes.isNotEmpty()) pending.write(bytes)
            val out = ArrayList<Frame>()
            while (true) {
                val data = pending.toByteArray()
                val magic = findMagic(data)
                if (magic < 0) {
                    val keep = longestMagicSuffix(data)
                    val discard = data.size - keep
                    if (discard > 0) {
                        replace(data.copyOfRange(discard, data.size))
                        discardedBytes += discard
                    }
                    break
                }
                if (magic > 0) {
                    replace(data.copyOfRange(magic, data.size))
                    discardedBytes += magic
                    continue
                }
                if (data.size < HEADER_SIZE) break

                val version = u8(data, 4)
                val type = Type.fromId(u8(data, 5))
                val flags = u16(data, 6)
                val testId = u32(data, 8)
                val sequence = u32(data, 12)
                val length = u16(data, 16)
                val expectedHeaderCrc = u16(data, 18)
                val actualHeaderCrc = crc16(data, 0, 18)
                if (version != VERSION || type == null || flags != 0 ||
                    length > MAX_PAYLOAD || actualHeaderCrc != expectedHeaderCrc) {
                    badHeaders++
                    lastErrorDescription = "HEADER_CRC_OR_FIELDS version=$version type_id=${u8(data, 5)} flags=$flags test_id=0x${testId.toString(16)} sequence=$sequence length=$length expected_header_crc=0x${expectedHeaderCrc.toString(16)} actual_header_crc=0x${actualHeaderCrc.toString(16)}"
                    if (firstFeedErrorDescription == null) firstFeedErrorDescription = lastErrorDescription
                    replace(data.copyOfRange(1, data.size))
                    discardedBytes++
                    continue
                }
                val total = HEADER_SIZE + length
                if (data.size < total) break
                val payload = data.copyOfRange(HEADER_SIZE, total)
                val expectedPayloadCrc = u32(data, 20)
                val actualPayloadCrc = if (payload.isEmpty()) 0L else crc32(payload)
                if (expectedPayloadCrc != actualPayloadCrc) {
                    badPayloads++
                    lastErrorDescription = "PAYLOAD_CRC type=${type} test_id=0x${testId.toString(16)} sequence=$sequence length=$length expected_payload_crc=0x${expectedPayloadCrc.toString(16)} actual_payload_crc=0x${actualPayloadCrc.toString(16)}"
                    if (firstFeedErrorDescription == null) firstFeedErrorDescription = lastErrorDescription
                    replace(data.copyOfRange(total, data.size))
                    discardedBytes += total
                    continue
                }
                out += Frame(type, flags, testId, sequence, payload)
                replace(data.copyOfRange(total, data.size))
            }
            return out
        }

        @Synchronized
        fun reset() {
            pending.reset()
            badHeaders = 0
            badPayloads = 0
            discardedBytes = 0
            lastErrorDescription = null
            firstFeedErrorDescription = null
        }

        private fun replace(data: ByteArray) {
            pending.reset()
            if (data.isNotEmpty()) pending.write(data)
        }

        private fun findMagic(data: ByteArray): Int {
            for (i in 0..data.size - 4) {
                if (data[i] == 0x4C.toByte() && data[i + 1] == 0x4E.toByte() &&
                    data[i + 2] == 0x4B.toByte() && data[i + 3] == 0x31.toByte()) return i
            }
            return -1
        }

        private fun longestMagicSuffix(data: ByteArray): Int {
            val max = minOf(3, data.size)
            for (n in max downTo 1) {
                val start = data.size - n
                val magic = byteArrayOf(0x4C, 0x4E, 0x4B, 0x31)
                var match = true
                for (i in 0 until n) if (data[start + i] != magic[i]) match = false
                if (match) return n
            }
            return 0
        }
    }

    fun encode(frame: Frame): ByteArray {
        require(frame.payload.size <= MAX_PAYLOAD)
        val out = ByteArray(HEADER_SIZE + frame.payload.size)
        out[0] = 0x4C; out[1] = 0x4E; out[2] = 0x4B; out[3] = 0x31
        out[4] = VERSION.toByte()
        out[5] = frame.type.id.toByte()
        put16(out, 6, frame.flags)
        put32(out, 8, frame.testId)
        put32(out, 12, frame.sequence)
        put16(out, 16, frame.payload.size)
        put16(out, 18, crc16(out, 0, 18))
        put32(out, 20, if (frame.payload.isEmpty()) 0 else crc32(frame.payload))
        frame.payload.copyInto(out, HEADER_SIZE)
        return out
    }

    fun startPayload(): ByteArray = ByteArray(12).also {
        put32(it, 0, 10_000)
        put16(it, 4, 16)
        put16(it, 6, 20)
        put16(it, 8, 3)
        put16(it, 10, 0)
    }

    fun sequencePayload(sequence: Long): ByteArray =
        ByteArray(4).also { put32(it, 0, sequence) }

    fun expectedPattern(testId: Long, sequence: Long, length: Int): ByteArray =
        ByteArray(length) { index ->
            (testId + sequence * 31L + index * 17L + (sequence ushr 8)).toByte()
        }

    fun decodeCounters(payload: ByteArray): Counters? {
        if (payload.size != 36) return null
        return Counters(
            u32(payload, 0), u32(payload, 4), u32(payload, 8),
            u32(payload, 12), u32(payload, 16), u32(payload, 20),
            u32(payload, 24), u32(payload, 28), u32(payload, 32)
        )
    }

    fun u8(data: ByteArray, offset: Int) = data[offset].toInt() and 0xFF
    fun u16(data: ByteArray, offset: Int): Int =
        u8(data, offset) or (u8(data, offset + 1) shl 8)
    fun u32(data: ByteArray, offset: Int): Long =
        (u8(data, offset).toLong() or
            (u8(data, offset + 1).toLong() shl 8) or
            (u8(data, offset + 2).toLong() shl 16) or
            (u8(data, offset + 3).toLong() shl 24))

    fun put16(data: ByteArray, offset: Int, value: Int) {
        data[offset] = value.toByte()
        data[offset + 1] = (value ushr 8).toByte()
    }

    fun put32(data: ByteArray, offset: Int, value: Long) {
        for (i in 0..3) data[offset + i] = (value ushr (8 * i)).toByte()
    }

    fun crc16(data: ByteArray, offset: Int, length: Int): Int {
        var crc = 0xFFFF
        for (i in offset until offset + length) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
            repeat(8) { crc = if ((crc and 0x8000) != 0) ((crc shl 1) xor 0x1021) and 0xFFFF else (crc shl 1) and 0xFFFF }
        }
        return crc
    }

    fun crc32(data: ByteArray): Long {
        var crc = 0xFFFFFFFFL
        for (byte in data) {
            crc = crc xor (byte.toLong() and 0xFF)
            repeat(8) { crc = if ((crc and 1L) != 0L) (crc ushr 1) xor 0xEDB88320L else crc ushr 1 }
        }
        return crc xor 0xFFFFFFFFL
    }
}
