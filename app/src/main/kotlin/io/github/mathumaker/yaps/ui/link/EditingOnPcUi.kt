package io.github.mathumaker.yaps.ui.link

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Small pill on a Home card: the scan is checked out to a PC. */
@Composable
fun EditingOnPcBadge(hostName: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.testTag("editing_on_pc_badge"),
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.tertiaryContainer,
    ) {
        Text(
            text = "💻 Editing on $hostName",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

/** Banner on the Project screen with the Take back action. */
@Composable
fun EditingOnPcBanner(hostName: String, onTakeBack: () -> Unit, modifier: Modifier = Modifier) {
    var confirm by remember { mutableStateOf(false) }
    Surface(
        modifier = modifier.fillMaxWidth().testTag("editing_on_pc_banner"),
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "💻 Editing on $hostName",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(onClick = { confirm = true }, modifier = Modifier.testTag("take_back_btn")) {
                Text("Take back")
            }
        }
    }
    if (confirm) TakeBackDialog(hostName, onConfirm = { confirm = false; onTakeBack() }, onDismiss = { confirm = false })
}

/** Replaces the editor while the scan is checked out to a PC. */
@Composable
fun EditingOnPcScreen(hostName: String, onTakeBack: () -> Unit, onBack: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    Surface(modifier = Modifier.fillMaxSize().testTag("editing_on_pc_screen"), color = MaterialTheme.colorScheme.background) {
        Box(modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier.widthIn(max = 420.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text("💻", style = MaterialTheme.typography.displayMedium)
                Text(
                    text = "Editing on $hostName",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = "This scan is open on the PC. Changes come back to the phone when the PC checks it in. " +
                        "Unplugging is safe: nothing is lost.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Button(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth().testTag("take_back_btn")) {
                    Text("Take back on phone")
                }
                OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
                    Text("Back to scans")
                }
            }
        }
    }
    if (confirm) TakeBackDialog(hostName, onConfirm = { confirm = false; onTakeBack() }, onDismiss = { confirm = false })
}

@Composable
private fun TakeBackDialog(hostName: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Take back on phone?") },
        text = {
            Text(
                "You can edit the scan here again. If you also edit it on $hostName, the PC's version " +
                    "comes back as a separate scan named \"(PC)\". Nothing is overwritten.",
            )
        },
        confirmButton = { TextButton(onClick = onConfirm, modifier = Modifier.testTag("take_back_confirm")) { Text("Take back") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
