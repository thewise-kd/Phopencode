package io.github.thewisekd.phopencode.lock

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.thewisekd.phopencode.R

@Composable
internal fun LockOverlay(ready: Boolean, unlock: () -> Unit) {
    BackHandler { /* Never pop a protected destination. */ }
    Surface(Modifier.fillMaxSize().testTag(LockTags.COVER)) {
        Column(
            modifier = Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = null)
            Text(stringResource(R.string.app_name), Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium)
            Button(
                onClick = unlock,
                enabled = ready,
                modifier = Modifier.sizeIn(minHeight = 48.dp, minWidth = 48.dp).testTag(LockTags.UNLOCK),
            ) { Text(stringResource(R.string.app_lock_unlock)) }
        }
    }
}
