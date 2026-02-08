package com.example.messcomm.internal.mesh

import com.example.messcomm.internal.model.RoutedPacket
import com.example.messcomm.internal.protocol.BitchatPacket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

@OptIn(ExperimentalStdlibApi::class)
class PacketRelayManager(private val myPeerID: String) {
    
    companion object {
        private const val TAG = "PacketRelayManager"
        private const val SEEN_PACKET_WINDOW_MS = 300_000L // 5 minutes
    }
    
    private val seenPackets = ConcurrentHashMap<String, Long>()
    var delegate: PacketRelayManagerDelegate? = null
    private val relayScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    
    suspend fun handlePacketRelay(routed: RoutedPacket) {
        val packet = routed.packet
        val peerID = routed.peerID ?: return
        
        if (isPacketAddressedToMe(packet)) return
        if (peerID == myPeerID) return
        
        val packetHash = calculatePacketHash(packet)
        val now = System.currentTimeMillis()
        val lastSeen = seenPackets[packetHash]
        if (lastSeen != null && (now - lastSeen) < SEEN_PACKET_WINDOW_MS) {
            return
        }
        seenPackets[packetHash] = now
        
        if (packet.ttl == 0u.toUByte()) {
            return
        }
        
        val relayPacket = packet.copy(ttl = (packet.ttl - 1u).toUByte())
        
        delegate?.broadcastPacket(RoutedPacket(relayPacket, peerID, routed.relayAddress))
        
        cleanupSeenPackets()
    }
    
    fun isPacketAddressedToMe(packet: BitchatPacket): Boolean {
        val recipientID = packet.recipientID ?: return false
        
        val broadcastRecipient = delegate?.getBroadcastRecipient()
        if (broadcastRecipient != null && recipientID.contentEquals(broadcastRecipient)) {
            return false
        }
        
        val recipientIDString = recipientID.toHexString()
        return recipientIDString == myPeerID
    }
    
    private fun calculatePacketHash(packet: BitchatPacket): String {
        val data = if (packet.signature != null) {
            packet.signature!!
        } else {
            val encoded = try {
                com.example.messcomm.internal.protocol.BinaryProtocol.encode(packet)
            } catch (e: Exception) {
                return ""
            }
            encoded
        }
        
        return try {
            MessageDigest.getInstance("SHA-256")
                .digest(data)
                .joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            ""
        }
    }
    
    private fun cleanupSeenPackets() {
        if (seenPackets.size < 1000) return
        
        val now = System.currentTimeMillis()
        val toRemove = seenPackets.filterValues { (now - it) > SEEN_PACKET_WINDOW_MS }.keys
        toRemove.forEach { seenPackets.remove(it) }
    }
    
    fun getDebugInfo(): String {
        return buildString {
            appendLine("=== Packet Relay Manager ===")
            appendLine("Seen Packets: ${seenPackets.size}")
            appendLine("My Peer ID: $myPeerID")
        }
    }
    
    fun shutdown() {
        relayScope.cancel()
        seenPackets.clear()
    }
}

interface PacketRelayManagerDelegate {
    fun getNetworkSize(): Int
    fun getBroadcastRecipient(): ByteArray
    fun broadcastPacket(routed: RoutedPacket)
    fun sendToPeer(peerID: String, routed: RoutedPacket): Boolean
}
