package com.example.messcomm

/**
 * Peer information with connection state.
 */
data class PeerInfo(
    val id: String,                      // Unique peer identifier (8-byte hex)
    val nickname: String,                // Display name
    val isConnected: Boolean,            // Currently connected via BLE
    val isDirectConnection: Boolean,     // True if BLE connection, false if relay
    val isVerified: Boolean,             // Signature verified
    val lastSeen: Long                   // Timestamp (milliseconds)
)
