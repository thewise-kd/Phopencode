package io.github.thewisekd.phopencode.core.storage_api

import io.github.thewisekd.phopencode.core.model.PortKnockConfig
import io.github.thewisekd.phopencode.core.model.PortKnockProtocol.TCP
import io.github.thewisekd.phopencode.core.model.PortKnockProtocol.UDP
import io.github.thewisekd.phopencode.core.model.PortKnockStep
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PortKnockCodecTest {
    private val config = PortKnockConfig(
        openSteps = listOf(PortKnockStep(1, TCP), PortKnockStep(65535, UDP)),
        closeSteps = listOf(PortKnockStep(0x1234, TCP)),
    )
    private val versionOne = byteArrayOf(
        1, 2, 1, // version, open count, close count
        0, 150.toByte(), 1, 144.toByte(), // 150 ms, 400 ms
        0, 1, 1, -1, -1, 2, // open
        0x12, 0x34, 1, // close
    )

    @Test
    fun `version one bytes stay compatible with stored secrets`() {
        PortKnockCodec.encode(config).use { value -> assertBytes(versionOne, value) }
        SecretValue.ofBytes(versionOne).use { value ->
            assertConfig(config, PortKnockCodec.decode(value))
            assertBytes(versionOne, value)
        }
    }

    @Test
    fun `minimum and maximum sequences and delays round trip in order`() {
        val minimum = PortKnockConfig(
            openSteps = listOf(PortKnockStep(32768, UDP)),
            stepDelayMillis = 0,
            postKnockDelayMillis = 0,
        )
        val maximum = PortKnockConfig(
            openSteps = List(8) { PortKnockStep(it + 1, TCP) },
            closeSteps = List(8) { PortKnockStep(65535 - it, UDP) },
            stepDelayMillis = 2_000,
            postKnockDelayMillis = 5_000,
        )
        for (expected in listOf(minimum, maximum)) {
            val decoded = PortKnockCodec.encode(expected).use { PortKnockCodec.decode(it) }
            assertConfig(expected, decoded)
        }
    }

    @Test
    fun `rejects every truncated prefix, trailing data and oversized values`() {
        for (length in versionOne.indices) assertMalformed(versionOne.copyOf(length))
        assertMalformed(versionOne + byteArrayOf(0))
        assertMalformed(versionOne.copyOf(4_096))
    }

    @Test
    fun `rejects invalid counts even when the payload length matches`() {
        assertMalformed(versionOne.copyOf().apply { this[1] = 0; this[2] = 3 })
        val tenSteps = versionOne + ByteArray(7 * 3) { 1 }
        assertMalformed(tenSteps.copyOf().apply { this[1] = 9 })
        assertMalformed(tenSteps.copyOf().apply { this[1] = 1; this[2] = 9 })
    }

    @Test
    fun `rejects unknown versions, invalid delays, zero ports and unknown protocols`() {
        assertMalformed(versionOne.copyOf().apply { this[0] = 2 })
        assertMalformed(versionOne.copyOf().apply { this[3] = 8 })
        assertMalformed(versionOne.copyOf().apply { this[5] = 20 })
        assertMalformed(versionOne.copyOf().apply { this[8] = 0 })
        assertMalformed(versionOne.copyOf().apply { this[9] = 0 })
        assertMalformed(versionOne.copyOf().apply { this[lastIndex] = -1 })
    }

    private fun assertMalformed(bytes: ByteArray) {
        SecretValue.ofBytes(bytes).use { value ->
            assertFailsWith<IllegalArgumentException> { PortKnockCodec.decode(value) }
            assertBytes(bytes, value)
        }
    }

    private fun assertBytes(expected: ByteArray, value: SecretValue) {
        val bytes = value.revealBytes()
        try {
            assertContentEquals(expected, bytes)
        } finally {
            bytes.fill(0)
        }
    }

    private fun assertConfig(expected: PortKnockConfig, actual: PortKnockConfig) {
        assertEquals(expected.openSteps, actual.openSteps)
        assertEquals(expected.closeSteps, actual.closeSteps)
        assertEquals(expected.stepDelayMillis, actual.stepDelayMillis)
        assertEquals(expected.postKnockDelayMillis, actual.postKnockDelayMillis)
    }
}
