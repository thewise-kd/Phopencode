package io.github.thewisekd.phopencode.feature.connect.ui.serverform

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import io.github.thewisekd.phopencode.core.model.PortKnockConfig
import io.github.thewisekd.phopencode.core.model.PortKnockProtocol
import io.github.thewisekd.phopencode.core.ui.icon.PhopencodeIcons
import io.github.thewisekd.phopencode.core.ui.theme.PhopencodeTheme
import io.github.thewisekd.phopencode.feature.connect.logic.contract.KnockForm
import io.github.thewisekd.phopencode.feature.connect.logic.contract.KnockStepInput
import io.github.thewisekd.phopencode.feature.connect.ui.R

/** Folding the editor never turns knocking off. Only the presenter holds the sequence. */
@Composable
internal fun KnockSection(
    knock: KnockForm,
    invalid: Boolean,
    needsRepair: Boolean,
    enabled: Boolean,
    onChange: (KnockForm) -> Unit,
    onSave: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val spacing = PhopencodeTheme.spacing
    val expansion = stringResource(
        if (expanded) R.string.connect_serverform_knock_expanded else R.string.connect_serverform_knock_collapsed,
    )
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = spacing.touchTarget)
            .clickable(role = Role.Button) { expanded = !expanded }
            .semantics {
                heading()
                stateDescription = expansion
            },
        horizontalArrangement = Arrangement.spacedBy(spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.connect_serverform_knock_title),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall,
        )
        Text(
            text = stringResource(
                if (knock.enabled) R.string.connect_serverform_knock_on else R.string.connect_serverform_knock_off,
            ),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Icon(
            imageVector = PhopencodeIcons.ChevronRight,
            contentDescription = null,
            modifier = Modifier.rotate(if (expanded) 90f else 0f),
        )
    }
    if (expanded) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = spacing.touchTarget)
                .toggleable(value = knock.enabled, enabled = enabled, role = Role.Switch) {
                    onChange(knock.copy(enabled = it))
                }
                .testTag(ServerFormTags.KNOCK_SWITCH),
            horizontalArrangement = Arrangement.spacedBy(spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.connect_serverform_knock_enable), modifier = Modifier.weight(1f))
            Switch(checked = knock.enabled, onCheckedChange = null, enabled = enabled)
        }
        Text(
            text = stringResource(R.string.connect_serverform_knock_note),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (knock.enabled) {
            KnockSequence(knock.openSteps, open = true, enabled = enabled, invalid = invalid) {
                onChange(knock.copy(openSteps = it))
            }
            KnockSequence(knock.closeSteps, open = false, enabled = enabled, invalid = invalid) {
                onChange(knock.copy(closeSteps = it))
            }
            FormTextField(
                value = knock.stepDelayMillis,
                onValueChange = { onChange(knock.copy(stepDelayMillis = it)) },
                label = stringResource(R.string.connect_serverform_knock_step_delay),
                tag = ServerFormTags.KNOCK_STEP_DELAY,
                error = delayError(invalid, knock.stepDelayOrNull(), PortKnockConfig.MAX_STEP_DELAY_MILLIS),
                enabled = enabled,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
            )
            FormTextField(
                value = knock.postKnockDelayMillis,
                onValueChange = { onChange(knock.copy(postKnockDelayMillis = it)) },
                label = stringResource(R.string.connect_serverform_knock_post_delay),
                tag = ServerFormTags.KNOCK_POST_DELAY,
                error = delayError(invalid, knock.postKnockDelayOrNull(), PortKnockConfig.MAX_POST_KNOCK_DELAY_MILLIS),
                enabled = enabled,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onSave() }),
            )
        }
    }
    // Keep this beside Save, outside the disclosure. Saving from the keyboard can be far above it.
    if (needsRepair || invalid) {
        val message = stringResource(
            if (needsRepair) R.string.connect_serverform_knock_repair else R.string.connect_serverform_knock_error,
        )
        val requester = remember { BringIntoViewRequester() }
        Text(
            text = message,
            modifier = Modifier.bringIntoViewRequester(requester).semantics {
                error(message)
                liveRegion = LiveRegionMode.Polite
            },
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
        )
        if (invalid) LaunchedEffect(requester) { requester.bringIntoView() }
    }
}

@Composable
private fun delayError(invalid: Boolean, value: Int?, maximum: Int): String? =
    if (invalid && value == null) {
        stringResource(R.string.connect_serverform_knock_delay_error, maximum)
    } else null

@Composable
private fun KnockSequence(
    steps: List<KnockStepInput>,
    open: Boolean,
    enabled: Boolean,
    invalid: Boolean,
    onChange: (List<KnockStepInput>) -> Unit,
) {
    Text(
        text = stringResource(
            if (open) R.string.connect_serverform_knock_open else R.string.connect_serverform_knock_close,
        ),
        modifier = Modifier.semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
    )
    steps.forEachIndexed { index, step ->
        fun replace(updated: KnockStepInput) = onChange(steps.toMutableList().apply { this[index] = updated })

        val stepName = stringResource(
            if (open) R.string.connect_serverform_knock_open_step else R.string.connect_serverform_knock_close_step,
            index + 1,
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            FormTextField(
                value = step.port,
                onValueChange = { replace(step.copy(port = it)) },
                label = stringResource(R.string.connect_serverform_knock_port, stepName),
                tag = ServerFormTags.knockPort(open, index),
                error = if (invalid && step.portOrNull() == null) {
                    stringResource(R.string.connect_serverform_error_port_invalid)
                } else null,
                enabled = enabled,
                keyboardOptions = KeyboardOptions(
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.NumberPassword,
                    imeAction = ImeAction.Next,
                ),
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.weight(1f),
            )
            if (!open || steps.size > 1) {
                IconButton(
                    onClick = { onChange(steps.filterIndexed { i, _ -> i != index }) },
                    enabled = enabled,
                ) {
                    Icon(
                        imageVector = PhopencodeIcons.Close,
                        contentDescription = stringResource(
                            if (open) R.string.connect_serverform_knock_remove_open
                            else R.string.connect_serverform_knock_remove_close,
                            index + 1,
                        ),
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            PortKnockProtocol.entries.forEach { protocol ->
                val description = stringResource(R.string.connect_serverform_knock_protocol, stepName, protocol.name)
                ChoiceRow(
                    label = protocol.name,
                    selected = step.protocol == protocol,
                    enabled = enabled,
                    onClick = { replace(step.copy(protocol = protocol)) },
                    modifier = Modifier.weight(1f).semantics { contentDescription = description },
                )
            }
        }
    }
    TextButton(
        onClick = { onChange(steps + KnockStepInput()) },
        enabled = enabled && steps.size < PortKnockConfig.MAX_STEPS,
    ) {
        val add = if (open) R.string.connect_serverform_knock_add_open else R.string.connect_serverform_knock_add_close
        Text(stringResource(add))
    }
}
