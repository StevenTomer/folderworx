package org.folderworx.ui

import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.folderworx.net.GoogleKey
import org.folderworx.net.GoogleSignIn
import org.folderworx.net.Server
import java.io.IOException

private class Step(val text: String, val page: String, val copy: String? = null)

private const val CONSOLE = "https://console.cloud.google.com"
private fun steps(tap: String, tapStart: String) = listOf(
    Step("Make a project with any name, and see that it is chosen at the top of each of the next pages.", "$CONSOLE/projectcreate", "FolderWorX"),
    Step("$tapStart “Enable” to turn on Google Drive for it.", "$CONSOLE/apis/library/drive.googleapis.com"),
    Step("$tapStart “Get started”. Enter a name and your e-mail address, and choose “External”.", "$CONSOLE/auth/overview", "FolderWorX"),
    Step("$tapStart “Add or remove scopes”, paste this line at the bottom, then $tap “Add to table”, “Update” and “Save”.", "$CONSOLE/auth/scopes", GoogleSignIn.SCOPE),
    Step("$tapStart “Publish app”, or you would have to sign in again every week. Google then says that the app requires verification. You can ignore that: nothing has to be submitted. If it asks for a home page or a privacy policy first, enter this address on its “Branding” page.", "$CONSOLE/auth/audience", "https://github.com/StevenTomer/folderworx"),
    Step("$tapStart “Create client”, choose the type “Desktop app”, and download the JSON file it offers at the end. Google shows it only once.", "$CONSOLE/auth/clients"),
)

/** Leads through making a key of one's own at Google, and signs in with it. */
@Composable
fun GoogleDialog(model: BrowserModel, existing: Server?, note: String?, close: () -> Unit) {
    val platform = model.graph.platform
    val links = LocalUriHandler.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var key by remember { mutableStateOf(existing?.let { s -> model.graph.servers.stored(s.id)?.privateKey }?.let { runCatching { GoogleKey.parse(it) }.getOrNull() }) }
    var help by remember { mutableStateOf(false) }
    var pasted by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf(note) }
    val waiting = model.signIn
    var plain by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { plain = model.graph.servers.vault.isPlain } }
    val done = { model.stopSignIn(); close() }

    fun browse(page: String) = try { links.openUri(page) } catch (_: IllegalArgumentException) { problem = "There is no browser on this device." }

    fun go(k: GoogleKey) {
        problem = null
        pasted = ""
        model.signInToGoogle(existing, k, ::browse, { if (!platform.networkWhileHidden) lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) } }) { problem = it }
    }

    val pick = platform.filePicker(20_000) { bytes ->
        try {
            key = GoogleKey.parse(bytes.decodeToString())
            problem = null
        } catch (e: IOException) {
            problem = e.message
        }
    }

    AlertDialog(
        onDismissRequest = { if (waiting == null) done() }, title = { Text("Google Drive") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (waiting != null) {
                    Text("Sign in in the browser, then come back here.")
                    Text("Google warns that it hasn’t verified the app. That is because the key is your own: ${platform.tap} “Advanced”, then “Go to FolderWorX (unsafe)”, and allow access to Google Drive.")
                    Text("If the browser ends on a page that can’t be reached, copy its address and paste it here:", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(pasted, { pasted = it; if (it.isNotBlank()) problem = if (waiting.offer(it)) null else "That is not the address from this sign-in." }, Modifier.fillMaxWidth(), label = { Text("Address from the browser") }, singleLine = true)
                } else if (key != null) {
                    Text(if (existing != null) existing.user else "The key is ready. Now sign in with your Google account.")
                    Button({ go(key!!) }, Modifier.fillMaxWidth()) { Text(if (existing != null) "Sign in again" else "Sign in with Google") }
                    TextButton({ pick() }) { Text("Use another key file…") }
                } else {
                    Text("Google only lets an app see a whole Drive with a key. You make your own, which is free and takes about ten minutes, once. It is kept encrypted on this device, and works on your other devices too.")
                    if (plain) PlainNote()
                    Button({ pick() }, Modifier.fillMaxWidth()) { Text("Choose key file…") }
                    if (!help) TextButton({ help = true }) { Text("I don’t have one yet") } else {
                        if (!platform.hasMouse) Text("This is easier on a computer: open console.cloud.google.com there and copy the file over afterwards.", style = MaterialTheme.typography.bodySmall)
                        steps(platform.tap, platform.tap.replaceFirstChar { it.uppercase() }).forEachIndexed { i, s ->
                            Text("${i + 1}. ${s.text}")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton({ browse(s.page) }) { Text("Open page ${i + 1}") }
                                s.copy?.let { c -> TextButton({ scope.launch { clipboard.setClipEntry(platform.clip(c)) } }) { Text(if (c.startsWith("https")) "Copy address" else "Copy “$c”") } }
                            }
                        }
                        Text("Then choose the downloaded file above. Don’t give it to anyone.")
                    }
                }
            }
        },
        confirmButton = {
            Row {
                if (existing != null && waiting == null) TextButton({ done(); model.removeServer(existing) }) { Text("Remove") }
                TextButton(done) { Text("Cancel") }
            }
        },
    )
}
