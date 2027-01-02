package org.folderworx.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.folderworx.net.Address
import org.folderworx.net.ConnectionQuestion
import org.folderworx.net.Found
import org.folderworx.net.HostKeyChanged
import org.folderworx.net.HostKeyUnknown
import org.folderworx.net.PasswordNeeded
import org.folderworx.net.Secrets
import org.folderworx.net.Server
import org.folderworx.net.SignInNeeded
import org.folderworx.vfs.Location
import java.util.UUID

@Composable
fun ServerDialog(model: BrowserModel, existing: Server?, typed: String, close: () -> Unit) {
    val platform = model.graph.platform
    var server by remember { mutableStateOf(existing ?: Server(UUID.randomUUID().toString(), Location.SMB, "", "")) }
    var port by remember { mutableStateOf(server.port.toString()) }
    var kept by remember { mutableStateOf<Secrets?>(null) }
    var plain by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        // The password store may have to be unlocked for this, which must not stop everything else.
        withContext(Dispatchers.IO) { model.graph.servers.vault.isPlain to existing?.let { model.graph.servers.stored(it.id) } }.let { (p, k) ->
            plain = p
            kept = k
            if (key.isEmpty()) key = k?.privateKey.orEmpty()
            if (p && existing == null) server = server.copy(askPassword = true)
        }
    }
    var more by remember { mutableStateOf(existing != null && (existing.domain.isNotEmpty() || existing.start.isNotEmpty())) }
    val net = platform.localNetwork {}
    val allowed = net.allowed
    var problem by remember { mutableStateOf<String?>(null) }
    val found = remember { mutableStateListOf<Found>() }
    val sftp = server.scheme == Location.SFTP
    val smb = server.scheme == Location.SMB
    val web = server.scheme == Location.FTP || server.scheme == Location.DAV

    val pickKey = platform.filePicker(100_000) { bytes ->
        val text = bytes.decodeToString()
        if ("PRIVATE KEY" in text) { key = text; problem = null } else problem = "That file is not a private key."
    }
    var scan by remember { mutableStateOf(0) }
    var looking by remember { mutableStateOf(false) }
    if (existing == null && allowed) LaunchedEffect(scan) {
        found.clear()
        looking = true
        platform.discover().collect { f ->
            if (f == null) { looking = false; return@collect }
            // The same computer can turn up more than once. Keep the answer that knows its name.
            val i = found.indexOfFirst { it.scheme == f.scheme && (it.host == f.host || it.name.equals(f.name, true) && f.name != "Windows computer") }
            if (i < 0) found += f else if (found[i].name == found[i].host || found[i].name == "Windows computer" && f.name != f.host) found[i] = f
        }
    }

    fun scheme(s: String) {
        if (port == Server.defaultPort(server.scheme, server.encrypted).toString()) port = Server.defaultPort(s, server.encrypted).toString()
        server = server.copy(scheme = s)
    }

    fun encrypt(on: Boolean) {
        if (port == Server.defaultPort(server.scheme, server.encrypted).toString()) port = Server.defaultPort(server.scheme, on).toString()
        server = server.copy(encrypted = on)
    }

    /** People paste whole addresses, which also say what kind of server it is. */
    fun address(text: String) {
        server = server.copy(host = text)
        val a = Address.parse(text)
        a.user?.let { server = server.copy(user = it) }
        if ("://" !in text) return
        a.scheme?.let { if (it != server.scheme) scheme(it) }
        a.encrypted?.let { if (it != server.encrypted) encrypt(it) }
        a.port?.let { port = it.toString() }
    }

    LaunchedEffect(Unit) { if (typed.isNotEmpty()) address(typed) }

    fun save() {
        val address = Address.parse(server.host)
        val host = address.host
        val start = server.start.trim().ifEmpty { address.path }
        val p = (address.port ?: port.toIntOrNull())?.takeIf { it in 1..65535 }
        problem = when {
            host.isEmpty() -> "Enter the server’s address."
            p == null -> "The port must be a number up to 65535."
            sftp && server.user.isBlank() -> "Enter a user name."
            sftp && server.useKey && key.isEmpty() -> "Choose a private key file."
            else -> null
        }
        if (problem != null) return
        val ready = server.copy(
            host = host, port = p!!, user = server.user.trim(), start = start,
            // Another computer has another identity.
            hostKey = if (existing != null && existing.host == host && existing.port == p) server.hostKey else null,
        )
        // What is saved can be out of reach at the moment. Then it must not be replaced by nothing.
        val secrets = if (existing != null && kept == null && password.isEmpty() && key.isEmpty()) null else Secrets(password.ifEmpty { kept?.password.orEmpty() }, if (ready.useKey) key else "")
        close()
        model.saveServer(ready, secrets)
    }

    AlertDialog(
        onDismissRequest = close, title = { Text(if (existing == null) "Add a server" else "Edit server") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(smb, { scheme(Location.SMB) }, { Text("Windows share (SMB)") })
                    FilterChip(sftp, { scheme(Location.SFTP) }, { Text("SFTP") })
                    FilterChip(server.scheme == Location.FTP, { scheme(Location.FTP) }, { Text("FTP") })
                    FilterChip(server.scheme == Location.DAV, { scheme(Location.DAV) }, { Text("WebDAV") })
                    if (existing == null) FilterChip(false, { model.dialog = Dialog.GoogleDrive(null) }, { Text("Google Drive") })
                }
                if (!allowed) {
                    Text("Android asks before an app may reach devices on your own network. Without it, servers at home can’t be found or opened.", style = MaterialTheme.typography.bodySmall)
                    TextButton({ net.ask() }) { Text("Allow local network") }
                }
                if (existing == null && allowed) {
                    val fitting = found.filter { it.scheme == server.scheme }.sortedBy { it.name.lowercase() }
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (looking) "Looking on your network…" else if (fitting.isEmpty()) "Nothing found on your network" else "Found on your network", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                        if (looking) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else TextButton({ scan++ }) { Text("Scan again") }
                    }
                    fitting.forEach { f ->
                        Column(Modifier.fillMaxWidth().clickable {
                            server = server.copy(scheme = f.scheme, host = f.host, port = f.port, label = f.name, encrypted = f.encrypted)
                            port = f.port.toString()
                        }.heightIn(min = 48.dp).padding(vertical = 4.dp)) {
                            Text(f.name)
                            Text(f.host, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(server.host, ::address, Modifier.weight(1f), label = { Text("Address") }, placeholder = { Text(if (server.scheme == Location.DAV) "cloud.example.com" else "192.168.0.10") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                    OutlinedTextField(port, { port = it }, Modifier.width(84.dp), label = { Text("Port") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                }
                if (server.scheme == Location.DAV) Text("For Nextcloud and most others the server’s name is enough. If it isn’t, paste the whole WebDAV address.", style = MaterialTheme.typography.bodySmall)
                if (web) {
                    Row(Modifier.fillMaxWidth().clickable { encrypt(!server.encrypted) }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(server.encrypted, { encrypt(it) })
                        Text(if (server.scheme == Location.FTP) "Encrypt the connection (FTPS)" else "Encrypt the connection (HTTPS)")
                    }
                    if (!server.encrypted) Text("Others on the network can then read the files, and usually the password too. Only do this at home.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                OutlinedTextField(
                    server.user, { server = server.copy(user = it) }, Modifier.fillMaxWidth(), label = { Text("User name") }, singleLine = true,
                    supportingText = if (sftp) null else ({ Text(if (server.scheme == Location.FTP) "Leave empty to connect anonymously" else "Leave empty to connect as a guest") }), keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                )
                if (sftp) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(!server.useKey, { server = server.copy(useKey = false) }, { Text("Password") })
                    FilterChip(server.useKey, { server = server.copy(useKey = true) }, { Text("Private key") })
                }
                if (sftp && server.useKey) TextButton({ pickKey() }) { Text(if (key.isEmpty()) "Choose key file…" else "Key loaded. Choose another…") }
                if (!server.isGuest) {
                    OutlinedTextField(
                        password, { password = it }, Modifier.fillMaxWidth(), label = { Text(if (server.useKey && sftp) "Passphrase, if the key has one" else "Password") }, singleLine = true,
                        placeholder = { if (kept?.password?.isNotEmpty() == true) Text("Unchanged") },
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                    Row(Modifier.fillMaxWidth().clickable { server = server.copy(askPassword = !server.askPassword) }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(server.askPassword, { server = server.copy(askPassword = it) })
                        Text("Ask every time instead of saving it")
                    }
                    if (plain && (!server.askPassword || sftp && server.useKey)) PlainNote()
                }
                OutlinedTextField(server.label, { server = server.copy(label = it) }, Modifier.fillMaxWidth(), label = { Text("Name in the list (optional)") }, singleLine = true)
                if (!more) TextButton({ more = true }) { Text("More options") } else {
                    OutlinedTextField(server.start, { server = server.copy(start = it) }, Modifier.fillMaxWidth(), label = { Text(if (!smb) "Start folder (optional)" else "Share and folder (optional)") }, singleLine = true)
                    if (smb) OutlinedTextField(server.domain, { server = server.copy(domain = it) }, Modifier.fillMaxWidth(), label = { Text("Domain (optional)") }, singleLine = true)
                }
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton({ save() }) { Text("Save and open") } },
        dismissButton = {
            Row {
                if (existing != null) TextButton({ close(); model.removeServer(existing) }) { Text("Remove") }
                TextButton(close) { Text("Cancel") }
            }
        },
    )
}

/** For computers without a password store. */
@Composable
internal fun PlainNote() = Text("This computer has no password store such as GNOME Keyring or KWallet. What is saved lies in a file that only your account can read, but anybody who gets hold of your disk or a backup can read it as well.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)

/** Settles whatever stands between us and the server. */
@Composable
fun ConnectionDialog(model: BrowserModel, q: ConnectionQuestion, retry: () -> Unit, close: () -> Unit) {
    when (q) {
        is PasswordNeeded -> {
            var password by remember(q) { mutableStateOf("") }
            val focus = remember { FocusRequester() }
            LaunchedEffect(q) { if (!q.server.isGuest) runCatching { focus.requestFocus() } }
            val go = { close(); model.graph.servers.forThisSession(q.server, password); if (!q.server.askPassword) model.keepPassword(q.server, password); retry() }
            AlertDialog(
                onDismissRequest = close, title = { Text(q.server.name) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (q.wrong) Text(q.message!!, color = MaterialTheme.colorScheme.error)
                        if (q.server.isGuest) Text("Guests are not welcome here. Edit the server and enter a user name.")
                        else OutlinedTextField(
                            password, { password = it }, Modifier.focusRequester(focus), label = { Text("Password for ${q.server.user}") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { go() }),
                        )
                    }
                },
                confirmButton = {
                    if (q.server.isGuest) TextButton({ model.dialog = Dialog.EditServer(model.graph.servers.find(q.server.id)) }) { Text("Edit") }
                    else TextButton(go) { Text("Connect") }
                },
                dismissButton = { TextButton(close) { Text("Cancel") } },
            )
        }
        is SignInNeeded -> GoogleDialog(model, q.server, q.message, close)
        is HostKeyUnknown -> Ask(
            "Is this your server?", if (q.server.scheme == Location.SFTP) "You are connecting to ${q.server.name} for the first time. Its fingerprint is:" else "No authority that ${model.graph.platform.name} knows vouches for the certificate of ${q.server.name}. That is usual for a server at home, but not for one on the internet. Its SHA-256 fingerprint is:", "Trust and connect", close,
            content = { Text(q.fingerprint, Modifier.padding(vertical = 8.dp), fontFamily = FontFamily.Monospace); Text(if (q.server.scheme == Location.SFTP) "On the server, “ssh-keygen -lf” with its public key file shows the same text." else "The server’s settings, or a browser on a computer you trust, show the same text.", style = MaterialTheme.typography.bodySmall) },
        ) { model.graph.servers.trust(q.server, q.fingerprint); retry() }
        is HostKeyChanged -> {
            var sure by remember(q) { mutableStateOf(false) }
            AlertDialog(
                onDismissRequest = close, title = { Text("The server’s identity has changed") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text("${q.server.name} is not showing the identity it had before. It may have been reinstalled, or something may be posing as it. Nothing was sent.", color = MaterialTheme.colorScheme.error)
                        Text("New fingerprint:", Modifier.padding(top = 8.dp))
                        Text(q.fingerprint, fontFamily = FontFamily.Monospace)
                        Row(Modifier.fillMaxWidth().clickable { sure = !sure }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(sure, { sure = it })
                            Text("I know why it changed")
                        }
                    }
                },
                confirmButton = { TextButton({ close(); model.graph.servers.trust(q.server, q.fingerprint); retry() }, enabled = sure) { Text("Trust the new identity") } },
                dismissButton = { TextButton(close) { Text("Don’t connect") } },
            )
        }
    }
}

/** Keys are small. Whatever else was picked by mistake may not be. */
fun java.io.InputStream.readAtMost(limit: Int): ByteArray {
    val buffer = ByteArray(limit)
    var n = 0
    while (n < limit) {
        val read = read(buffer, n, limit - n)
        if (read < 0) break
        n += read
    }
    return buffer.copyOf(n)
}
