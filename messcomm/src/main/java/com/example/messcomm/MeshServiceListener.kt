package com.example.messcomm

/**
 * Callbacks for mesh service events.
 * All callbacks are invoked on the MAIN thread.
 */
interface MeshServiceListener {
    
    /**
     * Called when a new peer is discovered and authenticated.
     * 
     * @param peer Newly discovered peer information
     * 
     * Threading: Main thread
     * Guarantee: Called exactly once per unique peer session
     * Timing: After Noise handshake completes (~100-500ms after BLE connection)
     */
    fun onPeerDiscovered(peer: PeerInfo)
    
    /**
     * Called when a peer disconnects or times out.
     * 
     * @param peerID Peer that disconnected
     * 
     * Threading: Main thread
     * Guarantee: Called when peer unreachable for > 3 minutes
     * Note: May reconnect later (onPeerDiscovered called again)
     */
    fun onPeerDisconnected(peerID: String)
    
    /**
     * Called when a text message is received.
     * 
     * @param message Received message with metadata
     * 
     * Threading: Main thread
     * Guarantee: Called exactly once per unique messageID
     * Timing: Immediately after packet decryption (private) or reception (public)
     */
    fun onMessageReceived(message: ReceivedMessage)
    
    /**
     * Called when a file transfer is complete.
     * 
     * @param file Received file with complete data
     * 
     * Threading: Main thread, but file.data may be large (block if processing)
     * Guarantee: Called only when all chunks received and reassembled
     * Timing: After last chunk received (may be seconds to minutes after first chunk)
     */
    fun onFileReceived(file: ReceivedFile)
    
    /**
     * Called when delivery confirmation (ACK) received for private message.
     * 
     * @param messageID Message that was delivered
     * @param peerID Peer who confirmed receipt
     * 
     * Threading: Main thread
     * Guarantee: Best-effort, may never be called if ACK lost
     * Timing: Within seconds of peer receiving message (if connected)
     * Note: NOT called for public/broadcast messages
     */
    fun onDeliveryConfirmed(messageID: String, peerID: String)
    
    /**
     * Called when an error occurs.
     * 
     * @param error Error description
     * @param isFatal If true, service stopped and must be restarted
     * 
     * Threading: Main thread
     * Examples: BLE permission denied, Bluetooth disabled, crypto failure
     */
    fun onError(error: String, isFatal: Boolean)
}
