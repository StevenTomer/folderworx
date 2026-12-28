package org.folderworx.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.folderworx.link.CodeQuestion
import org.folderworx.link.LinkPermissions
import java.io.IOException

private data class Near(val name: String, val address: String)

/** Things like headphones and watches can't run FolderWorX. */
@SuppressLint("MissingPermission")
private fun near(d: BluetoothDevice): Near? {
    val kind = d.bluetoothClass?.majorDeviceClass
    if (kind != null && kind != BluetoothClass.Device.Major.PHONE && kind != BluetoothClass.Device.Major.COMPUTER && kind != BluetoothClass.Device.Major.UNCATEGORIZED && kind != BluetoothClass.Device.Major.MISC) return null
    return Near(d.name ?: return null, d.address)
}

/** Open on both devices, they find each other. */
@SuppressLint("MissingPermission")
@Composable
fun DeviceDialog(model: BrowserModel, close: () -> Unit) {
    val context = LocalContext.current
    val links = model.graph.links
    val scope = rememberCoroutineScope()
    var asked by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf(!LinkPermissions.missing(context)) }
    var visible by remember { mutableStateOf<Boolean?>(null) }
    var looking by remember { mutableStateOf(false) }
    var round by remember { mutableIntStateOf(0) }
    var calling by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    val found = remember { mutableStateListOf<Near>() }
    val question by links.question.collectAsStateWithLifecycle()
    val arrived by links.arrived.collectAsStateWithLifecycle()
    val usable = LinkPermissions.bluetooth(context)

    val show = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { visible = it.resultCode > 0; round++ }
    fun showMe() {
        // This also switches Bluetooth on, after asking.
        runCatching { show.launch(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 180)) }.onFailure { visible = false }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { asked = true; ready = true }

    if (ready && usable) {
        DisposableEffect(Unit) {
            links.arrived.value = null
            links.expecting = true
            onDispose { links.expecting = false }
        }
        LaunchedEffect(Unit) { showMe() }
        DisposableEffect(round) {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            val heard = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    when (i.action) {
                        BluetoothDevice.ACTION_FOUND, BluetoothDevice.ACTION_NAME_CHANGED ->
                            IntentCompat.getParcelableExtra(i, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)?.let(::near)?.let { n ->
                                val at = found.indexOfFirst { it.address == n.address }
                                if (at < 0) found += n else found[at] = n
                            }
                        BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> looking = false
                    }
                }
            }
            ContextCompat.registerReceiver(context, heard, IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_FOUND); addAction(BluetoothDevice.ACTION_NAME_CHANGED); addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            }, ContextCompat.RECEIVER_EXPORTED)
            if (adapter?.isEnabled == true && LinkPermissions.search(context)) looking = runCatching { adapter.startDiscovery() }.getOrDefault(false)
            onDispose {
                context.unregisterReceiver(heard)
                if (LinkPermissions.search(context)) runCatching { adapter?.cancelDiscovery() }
            }
        }
    }
    LaunchedEffect(arrived) { arrived?.let { links.arrived.value = null; close(); model.openDevice(it) } }

    question?.let { q -> CodeDialog(q); return }

    AlertDialog(
        onDismissRequest = close, title = { Text("Connect a device") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when {
                    !links.hasBluetooth -> Text("This device has no Bluetooth.")
                    !ready || !usable -> {
                        Text("Your two devices find each other over Bluetooth and then copy over Wi-Fi when they can, with or without a router. Each can open and change the files of the other.")
                        Text(if (LinkPermissions.asksForLocation) "On this version of Android, looking for devices counts as asking for your location. FolderWorX does not use your location. Without it, start from the other device; copying then needs a shared Wi-Fi network, or stays on Bluetooth." else "Android asks whether FolderWorX may find and connect to nearby devices.", style = MaterialTheme.typography.bodySmall)
                        if (asked && !usable) TextButton({ context.openAppSettings() }) { Text("Allow it in Android’s settings") }
                    }
                    calling != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                        Text("Connecting to $calling…", Modifier.padding(start = 14.dp))
                    }
                    else -> {
                        Text("Open this on your other device too: FolderWorX, “Connect a device”. Then tap its name on one of them.")
                        if (visible == false) TextButton({ showMe() }) { Text("Let the other device see this one") }
                        else if (visible == true) Text("The other device sees this one as “${links.bluetoothName() ?: links.myName}”.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (LinkPermissions.search(context)) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(if (looking) "Looking for devices…" else if (found.isEmpty()) "No devices found" else "Nearby devices", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                            if (looking) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            else TextButton({ found.clear(); round++ }) { Text("Look again") }
                        }
                        if (!LinkPermissions.search(context)) Text("Without that permission, this device can’t look for others. Tap its name on the other device instead.", style = MaterialTheme.typography.bodySmall)
                        else if (Build.VERSION.SDK_INT < 31 && context.getSystemService(LocationManager::class.java)?.isLocationEnabled == false) {
                            Text("This version of Android finds nothing while Location is switched off.", style = MaterialTheme.typography.bodySmall)
                            TextButton({ runCatching { context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) } }) { Text("Location settings") }
                        }
                        found.forEach { n ->
                            Row(Modifier.fillMaxWidth().clickable {
                                calling = n.name
                                problem = null
                                scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) { links.connect(n.address) }
                                    } catch (e: IOException) {
                                        problem = e.message
                                    } catch (_: Exception) {
                                        problem = "The connection did not work. Try again."
                                    }
                                    calling = null
                                }
                            }.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Devices, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.width(14.dp))
                                Text(n.name, style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                    }
                }
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { if (links.hasBluetooth && (!ready || !usable)) TextButton({ ask.launch(LinkPermissions.needed()) }) { Text("Continue") } },
        dismissButton = { TextButton(close) { Text("Cancel") } },
    )
}

@Composable
private fun CodeDialog(q: CodeQuestion) {
    var waiting by remember(q) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = {}, title = { Text("Connect to “${q.name}”?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Check that both devices show this code:")
                Text(q.code, Modifier.align(Alignment.CenterHorizontally), style = MaterialTheme.typography.displaySmall, fontFamily = FontFamily.Monospace)
                Text(if (waiting) "Waiting for the other device…" else "Each device can then open, change and delete the files of the other. You only do this once.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton({ waiting = true; q.answer.complete(true) }, enabled = !waiting) { Text("The codes match") } },
        dismissButton = { TextButton({ q.answer.complete(false) }, enabled = !waiting) { Text("No") } },
    )
}
