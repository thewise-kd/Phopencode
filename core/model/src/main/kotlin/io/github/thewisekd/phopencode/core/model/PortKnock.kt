package io.github.thewisekd.phopencode.core.model

import java.util.Collections
import java.util.Objects

enum class PortKnockProtocol { TCP, UDP }

data class PortKnockStep(val port: Int, val protocol: PortKnockProtocol) {
    init {
        require(port in 1..65535)
    }

    override fun toString(): String = "PortKnockStep(***)"
}

/** A secret sequence. Only its [SecretRef] belongs in a [ServerProfile]. */
class PortKnockConfig(
    openSteps: List<PortKnockStep>,
    closeSteps: List<PortKnockStep> = emptyList(),
    val stepDelayMillis: Int = DEFAULT_STEP_DELAY_MILLIS,
    val postKnockDelayMillis: Int = DEFAULT_POST_KNOCK_DELAY_MILLIS,
) {
    val openSteps: List<PortKnockStep> = Collections.unmodifiableList(ArrayList(openSteps))
    val closeSteps: List<PortKnockStep> = Collections.unmodifiableList(ArrayList(closeSteps))

    init {
        require(this.openSteps.size in 1..MAX_STEPS)
        require(this.closeSteps.size <= MAX_STEPS)
        require(stepDelayMillis in 0..MAX_STEP_DELAY_MILLIS)
        require(postKnockDelayMillis in 0..MAX_POST_KNOCK_DELAY_MILLIS)
    }

    override fun equals(other: Any?): Boolean = other is PortKnockConfig &&
        openSteps == other.openSteps && closeSteps == other.closeSteps &&
        stepDelayMillis == other.stepDelayMillis && postKnockDelayMillis == other.postKnockDelayMillis

    override fun hashCode(): Int = Objects.hash(openSteps, closeSteps, stepDelayMillis, postKnockDelayMillis)

    override fun toString(): String = "PortKnockConfig(openSteps=${openSteps.size}, closeSteps=${closeSteps.size})"

    companion object {
        const val MAX_STEPS: Int = 8
        const val MAX_STEP_DELAY_MILLIS: Int = 2_000
        const val MAX_POST_KNOCK_DELAY_MILLIS: Int = 5_000
        const val DEFAULT_STEP_DELAY_MILLIS: Int = 150
        const val DEFAULT_POST_KNOCK_DELAY_MILLIS: Int = 400
    }
}
