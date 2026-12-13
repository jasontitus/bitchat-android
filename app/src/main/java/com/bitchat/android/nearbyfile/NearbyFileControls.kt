package com.bitchat.android.nearbyfile

import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.window.Popup
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bitchat.android.noise.AuthenticatedNoiseSession
import com.bitchat.android.service.MeshServiceHolder
import com.bitchat.android.services.ContactIdentityResolver as Id
import com.bitchat.android.nearbyfile.NearbyFiles.Stage
import java.util.UUID

/** Resolve only mesh identities. A saved contact must match the full authenticated fingerprint. */
private fun matches(conversation: String?, peer: String, fingerprint: String): Boolean =
    conversation != null && (conversation.equals(peer, true) ||
        Id.fingerprintFromContactConversationId(conversation) == fingerprint ||
        (Id.isNoiseKeyHex(conversation) && Id.bytesFromHex(conversation)?.let(Id::fingerprintHex) == fingerprint))

@Composable
internal fun NearbyFileInvitation(conversation: String?, names: Map<String, String>, open: (String) -> Unit) {
    val files = MeshServiceHolder.meshService?.nearbyFiles ?: return
    val state by files.status.collectAsStateWithLifecycle()
    if (state.stage == Stage.OFFERED && !matches(conversation, state.peer, state.fingerprint)) {
        // A remote offer must never trap the user in a modal dialog.
        val invitation = state
        Popup(alignment = Alignment.TopCenter) {
            ElevatedCard(Modifier.statusBarsPadding().padding(12.dp)) {
                Column(Modifier.padding(12.dp)) {
                    Text("${names[invitation.peer] ?: invitation.peer} wants to share ${invitation.name}.", maxLines = 3)
                    Row {
                        TextButton(onClick = { invitation.id?.let(files::cancel) }) { Text("Decline") }
                        TextButton(onClick = {
                            if (files.status.value.id == invitation.id) open(invitation.peer)
                        }) { Text("Open chat") }
                    }
                }
            }
        }
    }
}

@Composable
internal fun NearbyFileControls(conversation: String) {
    val files = MeshServiceHolder.meshService?.nearbyFiles ?: return
    val state by files.status.collectAsStateWithLifecycle()
    val peers by files.peers.collectAsStateWithLifecycle()
    val owner = peers.entries.firstOrNull { matches(conversation, it.key, Id.fingerprintHex(it.value.remoteStaticKey)) }
    val current = state.stage != Stage.IDLE && matches(conversation, state.peer, state.fingerprint)
    if (!current && owner == null) return
    key(conversation, files) {
        var pickedFor by remember { mutableStateOf<Pair<String, AuthenticatedNoiseSession>?>(null) }
        var saving by remember { mutableStateOf<UUID?>(null) }
        var permissionAction by remember { mutableStateOf<(() -> Unit)?>(null) }
        var denied by remember { mutableStateOf(false) }
        val ctx = LocalContext.current
        val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) permissionAction?.invoke() else denied = true
            permissionAction = null
        }
        fun localNetwork(action: () -> Unit) {
            val perm = "android.permission.ACCESS_LOCAL_NETWORK"
            if (Build.VERSION.SDK_INT >= 37 && ctx.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
                permissionAction = action
                permission.launch(perm)
            } else action()
        }
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val target = pickedFor
            pickedFor = null
            if (uri != null && target != null) files.offer(target.first, target.second, uri)
        }
        val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            saving?.let { if (uri != null) files.save(it, uri) }
            saving = null
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            if (denied) Text("Allow local network access to share files over Wi-Fi.")
            if (current) {
                val id = state.id ?: return@Column
                val filename = state.name
                if (state.name.isNotEmpty()) Text("${state.name} · ${android.text.format.Formatter.formatFileSize(ctx, state.bytes)}")
                Text(when (state.stage) {
                    Stage.PREPARING -> "Preparing an encrypted copy…"
                    Stage.WAITING -> "Waiting for the recipient to accept…"
                    Stage.OFFERED -> "Incoming nearby file"
                    Stage.CONNECTING -> "Looking for the sender on the local network…"
                    Stage.SAVING -> "Saving…"
                    else -> state.message
                })
                if (state.stage == Stage.TRANSFERRING && state.progress > 0) LinearProgressIndicator(progress = { state.progress })
                Row {
                    when (state.stage) {
                        Stage.OFFERED -> TextButton(onClick = { localNetwork { files.accept(id) } }) { Text("Accept") }
                        Stage.SAVE -> TextButton(onClick = { saving = id; exporter.launch(filename) }) { Text("Save file") }
                        else -> Unit
                    }
                    if (state.stage == Stage.DONE) TextButton(onClick = files::dismiss) { Text("Dismiss") }
                    else if (state.stage != Stage.SAVING) TextButton(onClick = { files.cancel(id) }) {
                        Text(when (state.stage) { Stage.OFFERED -> "Decline"; Stage.SAVE -> "Discard"; else -> "Cancel" })
                    }
                }
            } else if (owner != null) {
                TextButton(enabled = state.stage in setOf(Stage.IDLE, Stage.DONE), onClick = {
                    localNetwork { pickedFor = owner.key to owner.value; picker.launch(arrayOf("*/*")) }
                }) { Text("Send nearby file") }
            }
        }
    }
}
