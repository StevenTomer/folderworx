package org.folderworx.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.folderworx.ui.BrowserModel
import org.folderworx.ui.CodeDialog
import org.folderworx.ui.DeviceRow
import java.io.IOException

/** Open on both devices, they find each other. */
@Composable
fun DesktopDeviceDialog(model: BrowserModel, radio: LinuxRadio?, close: () -> Unit) {
    val links = model.graph.links
    val scope = rememberCoroutineScope()
    var looking by remember { mutableStateOf(radio != null) }
    var round by remember { mutableIntStateOf(0) }
    var calling by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var bluetooth by remember { mutableStateOf<String?>(null) }
    var near by remember { mutableStateOf(emptyList<LinuxRadio.Near>()) }
    val question by links.question.collectAsState()
    val arrived by links.arrived.collectAsState()
    val here by links.nearby.collectAsState()

    DisposableEffect(Unit) {
        links.arrived.value = null
        links.expecting = true
        onDispose { links.expecting = false }
    }
    if (radio != null) {
        DisposableEffect(Unit) {
            scope.launch(Dispatchers.IO) { radio.refresh(); radio.show(true) }
            onDispose { model.graph.scope.launch(Dispatchers.IO) { radio.show(false) } }
        }
        // Looking around and connecting at once disturb each other.
        LaunchedEffect(round, calling) {
            if (calling != null) return@LaunchedEffect
            looking = true
            bluetooth = try {
                runInterruptible(Dispatchers.IO) { radio.search(14) { near = it } }
                null
            } catch (e: IOException) { e.message }
            looking = false
        }
    }
    LaunchedEffect(arrived) { arrived?.let { links.arrived.value = null; close(); model.openDevice(it) } }

    question?.let { CodeDialog(it); return }

    fun connect(name: String, how: () -> Unit) {
        calling = name
        problem = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { how() }
            } catch (e: IOException) {
                problem = e.message
            } catch (_: Exception) {
                problem = "The connection did not work. Try again."
            }
            calling = null
        }
    }

    AlertDialog(
        onDismissRequest = close, title = { Text("Connect a device") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (calling != null) Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    Text("Connecting to $calling…", Modifier.padding(start = 14.dp))
                } else {
                    Text("Open this on your other device too: FolderWorX, “Connect a device”. Then click its name here, or tap the name of this PC there.")
                    Text("The other device sees this one as “${links.myName}”.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (looking || radio == null && here.isEmpty()) "Looking for devices…" else if (near.isEmpty() && here.isEmpty()) "No devices found" else "Nearby devices", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                        if (looking || radio == null && here.isEmpty()) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else if (radio != null) TextButton({ round++ }) { Text("Look again") }
                    }
                    here.forEach { d -> DeviceRow(d.name, "On this network") { connect(d.name) { links.connect(d) } } }
                    near.forEach { d -> DeviceRow(d.name, "Bluetooth") { connect(d.name) { links.connect(d.address) } } }
                    bluetooth?.let { Text("$it Devices are only found on the same network, if they have FolderWorX 0.5 or newer.", style = MaterialTheme.typography.bodySmall) }
                }
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(close) { Text("Cancel") } },
    )
}
