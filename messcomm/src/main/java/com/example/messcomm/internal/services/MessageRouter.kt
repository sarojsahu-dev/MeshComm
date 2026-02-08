package com.example.messcomm.internal.services

import android.content.Context
import android.util.Log
import com.example.messcomm.internal.mesh.BluetoothMeshService

/**
 * Routes messages within BLE mesh transport.
 * Queues messages when peers are not yet connected/session-established.
 */
class MessageRouter private constructor(
    private val context: Context,
    private var mesh: BluetoothMeshService
) {

    companion object {
        private const val TAG = "MessageRouter"

        @Volatile
        private var INSTANCE: MessageRouter? = null

        fun tryGetInstance(): MessageRouter? = INSTANCE

        fun getInstance(
            context: Context,
            mesh: BluetoothMeshService
        ): MessageRouter {
            val instance = INSTANCE ?: synchronized(this) {
                INSTANCE ?: MessageRouter(context.applicationContext, mesh).also {
                    INSTANCE = it
                }
            }
            instance.mesh = mesh
            return instance
        }
    }

    // Outbox: peerID -> queued (content, nickname, messageID)
    private val outbox =
        mutableMapOf<String, MutableList<Triple<String, String, String>>>()

    fun sendPrivate(
        content: String,
        toPeerID: String,
        recipientNickname: String,
        messageID: String
    ) {
        val hasMesh =
            mesh.getPeerInfo(toPeerID)?.isConnected == true &&
                    mesh.hasEstablishedSession(toPeerID)

        if (hasMesh) {
            Log.d(TAG, "Routing PM via mesh to $toPeerID id=${messageID.take(8)}…")
            mesh.sendPrivateMessage(content, toPeerID, recipientNickname, messageID)
        } else {
            Log.d(
                TAG,
                "Queued PM for $toPeerID (no mesh session) id=${messageID.take(8)}…"
            )
            outbox.getOrPut(toPeerID) { mutableListOf() }
                .add(Triple(content, recipientNickname, messageID))

            Log.d(TAG, "Initiating noise handshake for $toPeerID")
            mesh.initiateNoiseHandshake(toPeerID)
        }
    }

    // Note: Delivery ACKs are handled automatically by the mesh receiver.
    // Read receipts are not currently implemented in the offline mesh SDK.

    fun flushOutboxFor(peerID: String) {
        val queued = outbox[peerID] ?: return
        if (queued.isEmpty()) return

        Log.d(TAG, "Flushing outbox for ${peerID.take(8)}… count=${queued.size}")

        val iterator = queued.iterator()
        while (iterator.hasNext()) {
            val (content, nickname, messageID) = iterator.next()

            val hasMesh =
                mesh.getPeerInfo(peerID)?.isConnected == true &&
                        mesh.hasEstablishedSession(peerID)

            if (hasMesh) {
                mesh.sendPrivateMessage(content, peerID, nickname, messageID)
                iterator.remove()
                continue
            }

            // Try resolving via noise public key → mesh peer
            if (peerID.length == 64 && peerID.matches(Regex("^[0-9a-fA-F]+$"))) {
                val meshPeer = resolveMeshPeerForNoiseHex(peerID)
                if (
                    meshPeer != null &&
                    mesh.getPeerInfo(meshPeer)?.isConnected == true &&
                    mesh.hasEstablishedSession(meshPeer)
                ) {
                    mesh.sendPrivateMessage(
                        content,
                        meshPeer,
                        nickname,
                        messageID
                    )
                    iterator.remove()
                }
            }
        }

        if (queued.isEmpty()) {
            outbox.remove(peerID)
        }
    }

    fun flushAllOutbox() {
        outbox.keys.toList().forEach { flushOutboxFor(it) }
    }

    private fun resolveMeshPeerForNoiseHex(noiseHex: String): String? {
        return try {
            mesh.getPeerNicknames().keys.firstOrNull { pid ->
                val info = mesh.getPeerInfo(pid)
                val keyHex =
                    info?.noisePublicKey
                        ?.joinToString("") { "%02x".format(it) }
                keyHex?.equals(noiseHex, ignoreCase = true) == true
            }
        } catch (_: Exception) {
            null
        }
    }

    fun onPeersUpdated(peers: List<String>) {
        peers.forEach { pid ->
            flushOutboxFor(pid)
            val noiseHex =
                mesh.getPeerInfo(pid)
                    ?.noisePublicKey
                    ?.joinToString("") { "%02x".format(it) }
            noiseHex?.let { flushOutboxFor(it) }
        }
    }

    fun onSessionEstablished(peerID: String) {
        flushOutboxFor(peerID)
        val noiseHex =
            mesh.getPeerInfo(peerID)
                ?.noisePublicKey
                ?.joinToString("") { "%02x".format(it) }
        noiseHex?.let { flushOutboxFor(it) }
    }
}
