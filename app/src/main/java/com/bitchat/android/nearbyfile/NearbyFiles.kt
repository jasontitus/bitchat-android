package com.bitchat.android.nearbyfile

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.DocumentsContract
import com.bitchat.android.noise.AuthenticatedNoiseSession
import com.bitchat.android.services.ContactIdentityResolver
import android.os.SystemClock
import com.bitchat.android.nearbyfile.NearbyFileProtocol as Wire
import com.bitchat.android.nearbyfile.NearbyFileProtocol.Control
import com.bitchat.android.nearbyfile.NearbyFileProtocol.Kind
import com.bitchat.android.nearbyfile.NearbyFileProtocol.Offer
import com.localswarm.app.SwarmNsd
import com.localswarm.lsmobile.Lsmobile
import com.localswarm.lsmobile.ProgressSink
import com.localswarm.lsmobile.Sharer
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.UUID

/** One consent-bound transfer. All state transitions run on Main; files live in a per-operation cache directory. */
internal class NearbyFiles(
    private val context: Context,
    private val sessionFor: (String) -> AuthenticatedNoiseSession?,
    private val send: (String, AuthenticatedNoiseSession, ByteArray) -> Boolean
) {
    enum class Stage { IDLE, PREPARING, WAITING, OFFERED, CONNECTING, TRANSFERRING, SAVE, SAVING, DONE }
    data class Status(val stage: Stage = Stage.IDLE, val peer: String = "", val id: UUID? = null,
                      val fingerprint: String = "", val name: String = "", val bytes: Long = 0, val message: String = "", val progress: Float = 0f)

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val mutable = MutableStateFlow(Status())
    val status = mutable.asStateFlow()
    private val resolver = context.contentResolver
    private val recentOffers = linkedMapOf<Pair<String, UUID>, Long>()
    private var receiptJob: Job? = null
    @Volatile private var suspended = false

    private class Transfer(val peer: String, val session: AuthenticatedNoiseSession, val id: UUID) {
        // A peer controls the wire UUID. A delayed permission or picker result must bind to this instance.
        val actionId = UUID.randomUUID()
        val accepted = CompletableDeferred<Unit>()
        val receipt = CompletableDeferred<Unit>()
        val destinations = Channel<Uri>(1)
        val fingerprint = ContactIdentityResolver.fingerprintHex(session.remoteStaticKey)
        var outgoing = false
        var job: Job? = null
    }
    private var active: Transfer? = null
    private val root = File(context.cacheDir, "nearby-private-files")
    init {
        synchronized(NearbyFiles::class.java) {
            if (!initialized) {
                root.deleteRecursively()
                initialized = true
            }
        }
    }
    private companion object { var initialized = false }

    private val supported = MutableStateFlow<Map<String, AuthenticatedNoiseSession>>(emptyMap())
    val peers = supported.asStateFlow()
    fun refreshPeer(peer: String) {
        scope.launch {
            val session = if (suspended) null else sessionFor(peer)
            supported.value = if (session == null) supported.value - peer else supported.value + (peer to session)
        }
    }

    fun receive(peer: String, session: AuthenticatedNoiseSession, bytes: ByteArray) {
        val control = Wire.decode(bytes) ?: return
        scope.launch {
            if (suspended || sessionFor(peer) != session) return@launch
            val fingerprint = ContactIdentityResolver.fingerprintHex(session.remoteStaticKey)
            val transfer = active
            val sameTransfer = transfer?.takeIf { it.id == control.id && it.fingerprint == fingerprint }
            when (control.kind) {
                Kind.OFFER -> {
                    if (sameTransfer != null) return@launch
                    val now = SystemClock.elapsedRealtime()
                    recentOffers.entries.removeAll { it.value <= now }
                    val ticket = fingerprint to control.id
                    if (recentOffers.containsKey(ticket)) return@launch
                    if (recentOffers.size >= 64) recentOffers.remove(recentOffers.keys.first())
                    recentOffers[ticket] = now + 600_000
                    if (transfer != null) {
                        send(peer, session, Control(Kind.CANCEL, control.id).encode())
                        return@launch
                    }
                    val offer = requireNotNull(control.offer)
                    val incoming = Transfer(peer, session, control.id)
                    start(incoming, Stage.OFFERED, offer.name, offer.bytes) { dir -> receiveFile(incoming, offer, dir) }
                }
                Kind.ACCEPTED -> if (sameTransfer?.outgoing == true) sameTransfer.accepted.complete(Unit)
                Kind.RECEIVED -> if (sameTransfer?.outgoing == true &&
                    mutable.value.stage in setOf(Stage.WAITING, Stage.TRANSFERRING)) {
                    sameTransfer.accepted.complete(Unit)
                    sameTransfer.receipt.complete(Unit)
                }
                Kind.CANCEL -> if (sameTransfer != null && mutable.value.stage !in setOf(Stage.SAVE, Stage.SAVING)) {
                    end("The other person declined or stopped the transfer.")
                }
            }
        }
    }

    fun offer(peer: String, session: AuthenticatedNoiseSession, uri: Uri) {
        if (suspended || active != null || sessionFor(peer) != session) return
        val transfer = Transfer(peer, session, UUID.randomUUID()).apply { outgoing = true }
        start(transfer, Stage.PREPARING, "", 0) { dir -> host(transfer, uri, dir) }
    }

    private fun start(t: Transfer, stage: Stage, name: String, bytes: Long, work: suspend (File) -> Unit) {
        active = t
        mutable.value = Status(stage, t.peer, t.actionId, t.fingerprint, name, bytes)
        val dir = File(root, UUID.randomUUID().toString())
        t.job = scope.launch {
            try {
                work(dir)
            } catch (e: TimeoutCancellationException) {
                if (active === t) failure(t, "Transfer timed out. Keep both apps open on the same local network.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (active === t) failure(t, "Could not complete the transfer. Check local network access and available storage.")
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { dir.deleteRecursively() }
            }
        }
    }

    private fun signal(t: Transfer, kind: Kind, offer: Offer? = null) {
        if (suspended) return
        val session = sessionFor(t.peer) ?: return
        if (!session.remoteStaticKey.contentEquals(t.session.remoteStaticKey)) return
        send(t.peer, session, Control(kind, t.id, offer).encode())
    }

    private fun repeatReceipt(t: Transfer) {
        receiptJob?.cancel()
        receiptJob = scope.launch {
            repeat(12) {
                signal(t, Kind.RECEIVED)
                delay(5_000)
            }
        }
    }

    private suspend fun host(t: Transfer, uri: Uri, dir: File) {
        val folder = File(dir, Wire.LABEL)
        val key = Wire.randomKey()
        val secret = Wire.newSecret()
        val (name, size) = withContext(Dispatchers.IO) {
            check(folder.mkdirs())
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            val (name, declared) = resolver.query(uri, columns, null, null, null)?.use { cursor ->
                check(cursor.moveToFirst())
                val n = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val s = cursor.getColumnIndex(OpenableColumns.SIZE)
                (if (n >= 0) cursor.getString(n) else null) to (if (s >= 0 && !cursor.isNull(s)) cursor.getLong(s) else -1L)
            } ?: error("No metadata")
            require(name != null && Wire.safeName(name))
            val temp = File(dir, "source")
            try {
                val size = if (declared >= 0) declared else {
                    requireNotNull(resolver.openInputStream(uri)).use { input ->
                        temp.outputStream().use { output ->
                            val buffer = ByteArray(65536)
                            var count = 0L
                            while (true) {
                                ensureActive()
                                val n = input.read(buffer)
                                if (n < 0) break
                                count += n
                                require(count <= Wire.MAX_BYTES)
                                output.write(buffer, 0, n)
                            }
                            count
                        }
                    }
                }
                require(folder.usableSpace >= Wire.encryptedSize(size))
                val source = if (declared >= 0) requireNotNull(resolver.openInputStream(uri)) else temp.inputStream()
                source.use { input -> File(folder, Wire.PAYLOAD).outputStream().use { Wire.transform(input, it, key, size, true) { ensureActive() } } }
                name to size
            } finally { temp.delete() }
        }
        var sharer: Sharer? = null
        val nsd = SwarmNsd(context)
        try {
            // Assign inside IO so cancellation during native hashing still releases the returned listener.
            withContext(Dispatchers.IO) { sharer = Lsmobile.startSharing(folder.path, secret) }
            val host = requireNotNull(sharer)
            nsd.register(host.swarmID(), Wire.LABEL, host.totalBytes(), host.port().toInt(), true, host.peerID(), host.chunks()) {
                scope.launch { if (active === t) failure(t, "Local network sharing is unavailable.") }
            }
            currentCoroutineContext().ensureActive()
            val offer = Offer(host.swarmID(), secret, key, size, name)
            mutable.value = mutable.value.copy(name = name, bytes = size, stage = Stage.WAITING)
            withTimeout(300_000) {
                while (!t.accepted.isCompleted) {
                    signal(t, Kind.OFFER, offer)
                    withTimeoutOrNull(5_000) { t.accepted.await() }
                }
            }
            mutable.value = mutable.value.copy(stage = Stage.TRANSFERRING, message = "Sending over the local network…")
            withTimeout(3_600_000) { t.receipt.await() }
            finish("Received and verified on the other device.")
        } finally {
            nsd.unregister()
            sharer?.stop()
        }
    }

    private suspend fun receiveFile(t: Transfer, offer: Offer, dir: File) {
        withTimeout(300_000) { t.accepted.await() }
        val acceptance = scope.launch {
            while (isActive) {
                signal(t, Kind.ACCEPTED)
                delay(5_000)
            }
        }
        try {
            download(t, offer, dir, acceptance)
        } finally {
            acceptance.cancel()
        }
    }

    private suspend fun download(t: Transfer, offer: Offer, dir: File, acceptance: Job) {
        mutable.value = mutable.value.copy(stage = Stage.CONNECTING)
        check(dir.mkdirs())
        require(dir.usableSpace >= Wire.encryptedSize(offer.bytes) + offer.bytes)
        val nsd = SwarmNsd(context)
        val found = Channel<SwarmNsd.Peer>(16)
        val tried = mutableSetOf<Pair<String, Int>>()
        val cipher = try {
            nsd.startDiscovery({ candidate ->
                if (candidate.locked && candidate.swarmID == offer.swarm &&
                    candidate.totalBytes == Wire.encryptedSize(offer.bytes)) {
                    found.trySend(candidate)
                }
            }, {})
            val deadline = SystemClock.elapsedRealtime() + 60_000
            var downloaded: File? = null
            while (downloaded == null) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                check(remaining > 0 && tried.size < 12)
                val peer = withTimeout(remaining) { found.receive() }
                if (tried.add(peer.host to peer.port)) {
                    downloaded = fetch(t, offer, dir, peer)
                }
            }
            downloaded
        } finally {
            nsd.stopDiscovery()
            found.close()
        }
        val verified = File(dir, "verified")
        withContext(Dispatchers.IO) {
            require(cipher.canonicalFile == File(dir, Wire.PAYLOAD).canonicalFile)
            cipher.inputStream().use { input -> verified.outputStream().use { Wire.transform(input, it, offer.key, offer.bytes, false) { ensureActive() } } }
            cipher.delete()
        }
        acceptance.cancel()
        repeatReceipt(t)
        mutable.value = mutable.value.copy(stage = Stage.SAVE, progress = 1f, message = "Verified. Choose where to save your copy.")
        while (true) {
            val uri = t.destinations.receive()
            mutable.value = mutable.value.copy(stage = Stage.SAVING)
            try {
                withContext(Dispatchers.IO) {
                    verified.inputStream().use { input ->
                        requireNotNull(resolver.openOutputStream(uri, "wt")).use { output ->
                            val buffer = ByteArray(65536)
                            while (true) {
                                ensureActive()
                                val n = input.read(buffer)
                                if (n < 0) break
                                output.write(buffer, 0, n)
                            }
                        }
                    }
                }
                finish("File saved.")
                return
            } catch (e: Exception) {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                }
                if (e is CancellationException) throw e
                mutable.value = mutable.value.copy(stage = Stage.SAVE, message = "Save failed. Choose a destination to retry.")
            }
        }
    }

    private suspend fun fetch(t: Transfer, offer: Offer, dir: File, peer: SwarmNsd.Peer): File? {
        val firstProgress = CompletableDeferred<Unit>()
        val result = CompletableDeferred<String?>()
        val handle = Lsmobile.startReceiveSingleFile(
            peer.host, peer.port.toLong(), offer.swarm, offer.secret, dir.path,
            Wire.LABEL, Wire.PAYLOAD, Wire.encryptedSize(offer.bytes), object : ProgressSink {
                override fun onProgress(received: Long, total: Long) {
                    if (received > 0) firstProgress.complete(Unit)
                    scope.launch {
                        if (active === t && total > 0) {
                            mutable.value = mutable.value.copy(
                                stage = Stage.TRANSFERRING, message = "Receiving over the local network…",
                                progress = (received.toDouble() / total).toFloat()
                            )
                        }
                    }
                }

                override fun onDone(path: String) { result.complete(path) }
                override fun onError(message: String) { result.complete(null) }
            }
        )
        return try {
            val ready = withTimeoutOrNull(15_000) {
                kotlinx.coroutines.selects.select<Boolean> {
                    result.onAwait { true }
                    firstProgress.onAwait { true }
                }
            } ?: false
            if (ready) withTimeout(3_600_000) { result.await()?.let(::File) } else null
        } finally {
            handle.cancel()
            // Go releases its download lock before sending a terminal callback.
            withContext(NonCancellable) { result.await() }
        }
    }

    fun accept(id: UUID) { active?.takeIf { it.actionId == id && mutable.value.stage == Stage.OFFERED }?.accepted?.complete(Unit) }
    fun save(id: UUID, uri: Uri) { active?.takeIf { it.actionId == id && mutable.value.stage == Stage.SAVE }?.destinations?.trySend(uri) }
    fun cancel(id: UUID) {
        active?.takeIf { it.actionId == id }?.let {
            if (mutable.value.stage !in setOf(Stage.SAVE, Stage.SAVING)) signal(it, Kind.CANCEL)
            end("Transfer closed.")
        }
    }
    fun dismiss() { if (active == null) mutable.value = Status() }
    fun deactivate() {
        suspended = true
        scope.launch {
            receiptJob?.cancel()
            end("")
            supported.value = emptyMap()
            mutable.value = Status()
            recentOffers.clear()
        }
    }

    fun activate() { suspended = false }

    fun cancelConversation(conversation: String) {
        val current = active ?: return
        if (conversation == current.peer || conversation == current.fingerprint ||
            ContactIdentityResolver.fingerprintFromContactConversationId(conversation) == current.fingerprint) {
            cancel(current.actionId)
        }
    }
    private fun end(message: String) { active?.job?.cancel(); finish(message) }
    private fun failure(t: Transfer, message: String) { signal(t, Kind.CANCEL); end(message) }
    private fun finish(message: String) {
        active = null
        mutable.value = mutable.value.copy(stage = Stage.DONE, message = message)
    }
}
