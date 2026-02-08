package com.example.messcomm.internal.sync

import android.util.Log
import com.example.messcomm.internal.model.RequestSyncPacket
import com.example.messcomm.internal.protocol.BitchatPacket
import com.example.messcomm.internal.protocol.MessageType
import com.example.messcomm.internal.protocol.SpecialRecipients
import com.example.messcomm.internal.util.AppConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

class GossipSyncManager(
    private val myPeerID: String,
    private val scope: CoroutineScope
) {
    interface Delegate {
        fun sendPacket(packet: BitchatPacket)
        fun sendPacketToPeer(peerID: String, packet: BitchatPacket)
        fun signPacketForBroadcast(packet: BitchatPacket): BitchatPacket
    }

    companion object {
        private const val TAG = "GossipSyncManager"
        private const val SYNC_INTERVAL_MS = 30_000L
        private const val CLEANUP_INTERVAL_MS = 300_000L
        private const val MAX_STORED_PACKETS = 100
    }

    var delegate: Delegate? = null
    
    private val messages = LinkedHashMap<String, BitchatPacket>()
    private val latestAnnouncementByPeer = ConcurrentHashMap<String, Pair<String, BitchatPacket>>()
    
    private var periodicJob: Job? = null
    private var cleanupJob: Job? = null

    fun start() {
        periodicJob?.cancel()
        periodicJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    delay(SYNC_INTERVAL_MS)
                    sendRequestSync()
                } catch (e: Exception) {
                    Log.e(TAG, "Periodic sync error: ${e.message}")
                }
            }
        }

        cleanupJob?.cancel()
        cleanupJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    delay(CLEANUP_INTERVAL_MS)
                    pruneStaleAnnouncements()
                } catch (e: Exception) {
                    Log.e(TAG, "Periodic cleanup error: ${e.message}")
                }
            }
        }
    }

    fun stop() {
        periodicJob?.cancel()
        periodicJob = null
        cleanupJob?.cancel()
        cleanupJob = null
    }

    fun scheduleInitialSync(delayMs: Long = 5_000L) {
        scope.launch(Dispatchers.IO) {
            delay(delayMs)
            sendRequestSync()
        }
    }

    fun onPublicPacketSeen(packet: BitchatPacket) {
        val mt = MessageType.fromValue(packet.type)
        val isBroadcastMessage = (mt == MessageType.MESSAGE &&
            (packet.recipientID == null || packet.recipientID.contentEquals(SpecialRecipients.BROADCAST)))
        val isAnnouncement = (mt == MessageType.ANNOUNCE)
        
        if (!isBroadcastMessage && !isAnnouncement) return

        val idBytes = PacketIdUtil.computeIdBytes(packet)
        val id = idBytes.joinToString("") { "%02x".format(it) }

        if (isBroadcastMessage) {
            synchronized(messages) {
                messages[id] = packet
                while (messages.size > MAX_STORED_PACKETS) {
                    val it = messages.entries.iterator()
                    if (it.hasNext()) {
                        it.next()
                        it.remove()
                    } else break
                }
            }
        } else if (isAnnouncement) {
            val now = System.currentTimeMillis()
            val age = now - packet.timestamp.toLong()
            if (age > AppConstants.Mesh.STALE_PEER_TIMEOUT_MS) {
                return
            }
            
            val sender = packet.senderID.joinToString("") { "%02x".format(it) }
            latestAnnouncementByPeer[sender] = id to packet
            
            while (latestAnnouncementByPeer.size > MAX_STORED_PACKETS) {
                val it = latestAnnouncementByPeer.entries.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                } else break
            }
        }
    }

    private fun sendRequestSync() {
        val payload = buildGcsPayload()

        val packet = BitchatPacket(
            type = MessageType.REQUEST_SYNC.value,
            senderID = hexStringToByteArray(myPeerID),
            timestamp = System.currentTimeMillis().toULong(),
            payload = payload,
            ttl = 0u
        )
        
        val signed = delegate?.signPacketForBroadcast(packet) ?: packet
        delegate?.sendPacket(signed)
    }

    fun handleRequestSync(fromPeerID: String, request: RequestSyncPacket) {
        val sorted = GCSFilter.decodeToSortedSet(request.p, request.m, request.data)
        
        fun mightContain(id: ByteArray): Boolean {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            md.update(id)
            val d = md.digest()
            var x = 0L
            for (i in 0 until 8) {
                x = (x shl 8) or (d[i].toLong() and 0xFF)
            }
            val v = (x and 0x7fff_ffff_ffff_ffffL) % request.m
            return GCSFilter.contains(sorted, v)
        }

        for ((_, pair) in latestAnnouncementByPeer.entries) {
            val (id, pkt) = pair
            val idBytes = hexToBytes(id)
            if (!mightContain(idBytes)) {
                val toSend = pkt.copy(ttl = 0u)
                delegate?.sendPacketToPeer(fromPeerID, toSend)
            }
        }

        val toSendMsgs = synchronized(messages) { messages.values.toList() }
        for (pkt in toSendMsgs) {
            val idBytes = PacketIdUtil.computeIdBytes(pkt)
            if (!mightContain(idBytes)) {
                val toSend = pkt.copy(ttl = 0u)
                delegate?.sendPacketToPeer(fromPeerID, toSend)
            }
        }
    }

    private fun hexStringToByteArray(hexString: String): ByteArray {
        val result = ByteArray(8) { 0 }
        var tempID = hexString
        var index = 0
        while (tempID.length >= 2 && index < 8) {
            val hexByte = tempID.substring(0, 2)
            val byte = hexByte.toIntOrNull(16)?.toByte()
            if (byte != null) result[index] = byte
            tempID = tempID.substring(2)
            index++
        }
        return result
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = if (hex.length % 2 == 0) hex else "0$hex"
        val out = ByteArray(clean.length / 2)
        var i = 0
        while (i < clean.length) {
            out[i/2] = clean.substring(i, i+2).toInt(16).toByte()
            i += 2
        }
        return out
    }

    private fun buildGcsPayload(): ByteArray {
        val list = ArrayList<BitchatPacket>()
        
        for ((_, pair) in latestAnnouncementByPeer) {
            list.add(pair.second)
        }
        
        synchronized(messages) {
            list.addAll(messages.values)
        }
        
        list.sortByDescending { it.timestamp.toLong() }

        val takeN = minOf(MAX_STORED_PACKETS, list.size)
        if (takeN <= 0) {
            return RequestSyncPacket(p = 20, m = 1, data = ByteArray(0)).encode()
        }
        
        val ids = list.take(takeN).map { pkt -> PacketIdUtil.computeIdBytes(pkt) }
        val params = GCSFilter.buildFilter(ids, 512, 0.01)
        val mVal = if (params.m <= 0L) 1 else params.m
        return RequestSyncPacket(p = params.p, m = mVal, data = params.data).encode()
    }

    private fun pruneStaleAnnouncements() {
        val now = System.currentTimeMillis()
        val stalePeers = mutableListOf<String>()

        for ((peerID, pair) in latestAnnouncementByPeer.entries) {
            val pkt = pair.second
            val age = now - pkt.timestamp.toLong()
            if (age > AppConstants.Mesh.STALE_PEER_TIMEOUT_MS) {
                stalePeers.add(peerID)
            }
        }

        if (stalePeers.isEmpty()) return

        for (peerID in stalePeers) {
            removeAnnouncementForPeer(peerID)
        }
    }

    fun removeAnnouncementForPeer(peerID: String) {
        val key = peerID.lowercase()
        latestAnnouncementByPeer.remove(key)

        val idsToRemove = mutableListOf<String>()
        synchronized(messages) {
            for ((id, message) in messages) {
                val sender = message.senderID.joinToString("") { "%02x".format(it) }
                if (sender == key) {
                    idsToRemove.add(id)
                }
            }
        }
        
        synchronized(messages) {
            for (id in idsToRemove) {
                messages.remove(id)
            }
        }
    }
}
