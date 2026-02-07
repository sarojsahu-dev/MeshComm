package com.example.messcomm.internal.mesh

import android.util.Log
import com.example.messcomm.internal.protocol.BitchatPacket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

class SecurityManager {
    
    companion object {
        private const val TAG = "SecurityManager"
        private const val SEEN_PACKET_WINDOW_MS = 300_000L // 5 minutes
        private const val CLEANUP_INTERVAL_MS = 300_000L // 5 minutes
    }
    
    private val seenPackets = ConcurrentHashMap<String, Long>()
    var delegate: SecurityManagerDelegate? = null
    private val managerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    
    init {
        startPeriodicCleanup()
    }
    
    fun hasSeenPacket(packet: BitchatPacket): Boolean {
        val packetHash = calculatePacketHash(packet)
        val now = System.currentTimeMillis()
        val lastSeen = seenPackets[packetHash]
        
        if (lastSeen != null && (now - lastSeen) < SEEN_PACKET_WINDOW_MS) {
            return true
        }
        
        seenPackets[packetHash] = now
        return false
    }
    
    fun markPacketAsSeen(packet: BitchatPacket) {
        val packetHash = calculatePacketHash(packet)
        seenPackets[packetHash] = System.currentTimeMillis()
    }
    
    private fun calculatePacketHash(packet: BitchatPacket): String {
        val data = if (packet.signature != null) {
            packet.signature!!
        } else {
            try {
                com.example.messcomm.internal.protocol.BinaryProtocol.encode(packet)
            } catch (e: Exception) {
                return ""
            }
        }
        
        return try {
            MessageDigest.getInstance("SHA-256")
                .digest(data)
                .joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            ""
        }
    }
    
    fun getDebugInfo(): String {
        return buildString {
            appendLine("=== Security Manager ===")
            appendLine("Seen Packets: ${seenPackets.size}")
        }
    }
    
    private fun startPeriodicCleanup() {
        managerScope.launch {
            while (isActive) {
                delay(CLEANUP_INTERVAL_MS)
                cleanupOldData()
            }
        }
    }
    
    private fun cleanupOldData() {
        val cutoffTime = System.currentTimeMillis() - SEEN_PACKET_WINDOW_MS
        val toRemove = seenPackets.filterValues { it < cutoffTime }.keys
        toRemove.forEach { seenPackets.remove(it) }
        
        if (toRemove.isNotEmpty()) {
            Log.d(TAG, "Cleaned up ${toRemove.size} old packet hashes")
        }
    }
    
    fun clearAllData() {
        seenPackets.clear()
    }
    
    fun shutdown() {
        managerScope.cancel()
        clearAllData()
    }
}

interface SecurityManagerDelegate {
    fun onKeyExchangeCompleted(peerID: String, peerPublicKeyData: ByteArray)
    fun sendHandshakeResponse(peerID: String, response: ByteArray)
    fun getPeerInfo(peerID: String): PeerInfo?
}
