package io.github.thewisekd.phopencode.core.storage_api

import io.github.thewisekd.phopencode.core.model.PortKnockConfig
import io.github.thewisekd.phopencode.core.model.PortKnockProtocol
import io.github.thewisekd.phopencode.core.model.PortKnockStep
import java.nio.ByteBuffer

/** Binary format for [SecretStore]. The caller owns and closes both returned and supplied values. */
object PortKnockCodec {
    // V1: version, open and close counts (one byte each), then two unsigned big-endian
    // 16-bit delays in ms. Open steps precede close steps; each is a 16-bit port and a tag.
    private const val VERSION: Byte = 1
    private const val TCP: Byte = 1
    private const val UDP: Byte = 2
    private const val HEADER_BYTES = 7
    private const val STEP_BYTES = 3

    fun encode(config: PortKnockConfig): SecretValue {
        val openCount = config.openSteps.size
        val closeCount = config.closeSteps.size
        val bytes = ByteArray(payloadSize(openCount, closeCount))
        try {
            val buffer = ByteBuffer.wrap(bytes)
            buffer.put(VERSION)
            buffer.put(openCount.toByte())
            buffer.put(closeCount.toByte())
            buffer.putShort(config.stepDelayMillis.toShort())
            buffer.putShort(config.postKnockDelayMillis.toShort())
            buffer.writeSteps(config.openSteps)
            buffer.writeSteps(config.closeSteps)
            return SecretValue.ofBytes(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    /** Throws [IllegalArgumentException] for an unsupported version or malformed payload. */
    fun decode(value: SecretValue): PortKnockConfig {
        val bytes = value.revealBytes()
        try {
            require(bytes.size >= HEADER_BYTES)
            val buffer = ByteBuffer.wrap(bytes)
            require(buffer.get() == VERSION)
            val openCount = buffer.get().toInt()
            val closeCount = buffer.get().toInt()
            require(bytes.size == payloadSize(openCount, closeCount))
            val stepDelayMillis = buffer.readUnsignedShort()
            val postKnockDelayMillis = buffer.readUnsignedShort()
            return PortKnockConfig(
                openSteps = buffer.readSteps(openCount),
                closeSteps = buffer.readSteps(closeCount),
                stepDelayMillis = stepDelayMillis,
                postKnockDelayMillis = postKnockDelayMillis,
            )
        } finally {
            bytes.fill(0)
        }
    }

    private fun payloadSize(openCount: Int, closeCount: Int): Int {
        require(openCount in 1..PortKnockConfig.MAX_STEPS)
        require(closeCount in 0..PortKnockConfig.MAX_STEPS)
        return HEADER_BYTES + STEP_BYTES * (openCount + closeCount)
    }

    private fun ByteBuffer.writeSteps(steps: List<PortKnockStep>) {
        for (step in steps) {
            putShort(step.port.toShort())
            val tag = when (step.protocol) {
                PortKnockProtocol.TCP -> TCP
                PortKnockProtocol.UDP -> UDP
            }
            put(tag)
        }
    }

    private fun ByteBuffer.readUnsignedShort(): Int = getShort().toInt() and 0xffff

    private fun ByteBuffer.readSteps(count: Int): List<PortKnockStep> = List(count) {
        val port = readUnsignedShort()
        val protocol = when (get()) {
            TCP -> PortKnockProtocol.TCP
            UDP -> PortKnockProtocol.UDP
            else -> throw IllegalArgumentException("Unknown port knock protocol")
        }
        PortKnockStep(port, protocol)
    }
}
