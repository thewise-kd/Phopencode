package io.github.thewisekd.phopencode.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class PortKnockTest {
    private val tcp = PortKnockStep(12345, PortKnockProtocol.TCP)
    private val udp = PortKnockStep(54321, PortKnockProtocol.UDP)

    @Test
    fun `steps accept TCP and UDP over the full port range`() {
        assertEquals(setOf(PortKnockProtocol.TCP, PortKnockProtocol.UDP), PortKnockProtocol.entries.toSet())
        for (protocol in PortKnockProtocol.entries) {
            for (port in listOf(1, 65535)) {
                val step = PortKnockStep(port, protocol)
                assertEquals(port, step.port)
                assertEquals(protocol, step.protocol)
            }
            assertFailsWith<IllegalArgumentException> { PortKnockStep(0, protocol) }
            assertFailsWith<IllegalArgumentException> { PortKnockStep(65536, protocol) }
        }
    }

    @Test
    fun `a single opening step defaults to no close and the standard delays`() {
        val config = PortKnockConfig(listOf(tcp))

        assertEquals(emptyList(), config.closeSteps)
        assertEquals(150, config.stepDelayMillis)
        assertEquals(400, config.postKnockDelayMillis)
        assertEquals(PortKnockConfig.DEFAULT_STEP_DELAY_MILLIS, config.stepDelayMillis)
        assertEquals(PortKnockConfig.DEFAULT_POST_KNOCK_DELAY_MILLIS, config.postKnockDelayMillis)
    }

    @Test
    fun `opening is required and each sequence independently allows up to eight steps`() {
        assertEquals(8, PortKnockConfig.MAX_STEPS)
        val full = List(8) { tcp }
        val config = PortKnockConfig(full, full)

        assertEquals(full, config.openSteps)
        assertEquals(full, config.closeSteps)
        assertFailsWith<IllegalArgumentException> { PortKnockConfig(emptyList(), full) }
        assertFailsWith<IllegalArgumentException> { PortKnockConfig(full + udp) }
        assertFailsWith<IllegalArgumentException> { PortKnockConfig(full, full + udp) }
    }

    @Test
    fun `each delay includes zero and its own upper bound`() {
        assertEquals(2_000, PortKnockConfig.MAX_STEP_DELAY_MILLIS)
        assertEquals(5_000, PortKnockConfig.MAX_POST_KNOCK_DELAY_MILLIS)
        val steps = listOf(udp)
        val zero = PortKnockConfig(steps, stepDelayMillis = 0, postKnockDelayMillis = 0)
        val max = PortKnockConfig(steps, stepDelayMillis = 2_000, postKnockDelayMillis = 5_000)

        assertEquals(0, zero.stepDelayMillis)
        assertEquals(0, zero.postKnockDelayMillis)
        assertEquals(2_000, max.stepDelayMillis)
        assertEquals(5_000, max.postKnockDelayMillis)
        for (delay in listOf(-1, 2_001)) {
            assertFailsWith<IllegalArgumentException> { PortKnockConfig(steps, stepDelayMillis = delay) }
        }
        for (delay in listOf(-1, 5_001)) {
            assertFailsWith<IllegalArgumentException> { PortKnockConfig(steps, postKnockDelayMillis = delay) }
        }
    }

    @Test
    fun `sequences are immutable snapshots preserving order and repeated steps`() {
        val open = mutableListOf(tcp, udp, tcp)
        val close = mutableListOf(udp, tcp)
        val config = PortKnockConfig(open, close)
        open.clear()
        close.reverse()

        assertEquals(listOf(tcp, udp, tcp), config.openSteps)
        assertEquals(listOf(udp, tcp), config.closeSteps)
        for (steps in listOf(config.openSteps, config.closeSteps)) {
            if (steps is MutableList<*>) {
                assertFailsWith<UnsupportedOperationException> { steps.clear() }
            }
        }
    }

    @Test
    fun `value equality accounts for ordered steps, ports, protocols and both delays`() {
        val open = listOf(tcp, udp)
        val close = listOf(udp, tcp)
        val config = PortKnockConfig(open, close)
        val equal = PortKnockConfig(open.map { it.copy() }, close.map { it.copy() })

        assertEquals(config, equal)
        assertEquals(config.hashCode(), equal.hashCode())
        assertNotEquals(config, PortKnockConfig(open.reversed(), close))
        assertNotEquals(config, PortKnockConfig(open, close.reversed()))
        assertNotEquals(config, PortKnockConfig(listOf(tcp.copy(port = 1), udp), close))
        assertNotEquals(config, PortKnockConfig(listOf(tcp.copy(protocol = PortKnockProtocol.UDP), udp), close))
        assertNotEquals(config, PortKnockConfig(open, close, stepDelayMillis = 0))
        assertNotEquals(config, PortKnockConfig(open, close, postKnockDelayMillis = 0))
    }

    @Test
    fun `printing masks steps and reveals only sequence lengths`() {
        val config = PortKnockConfig(listOf(tcp, udp), listOf(udp))

        assertEquals("PortKnockStep(***)", tcp.toString())
        assertEquals("PortKnockStep(***)", udp.toString())
        assertEquals("PortKnockConfig(openSteps=2, closeSteps=1)", config.toString())
    }
}
