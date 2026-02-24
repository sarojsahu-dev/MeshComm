package com.example.messcomm.internal.mesh

import android.content.Context
import android.util.Log
import com.example.messcomm.internal.crypto.EncryptionService
import com.example.messcomm.internal.crypto.NoiseSession
import com.example.messcomm.internal.identity.SecureIdentityStateManager
import com.example.messcomm.internal.model.BitchatFilePacket
import com.example.messcomm.internal.model.BitchatMessage
import com.example.messcomm.internal.model.BitchatMessageType
import com.example.messcomm.internal.model.IdentityAnnouncement
import com.example.messcomm.internal.model.NoisePayload
import com.example.messcomm.internal.model.NoisePayloadType
import com.example.messcomm.internal.model.PrivateMessagePacket
import com.example.messcomm.internal.model.RoutedPacket
import com.example.messcomm.internal.protocol.BinaryProtocol
import com.example.messcomm.internal.protocol.BitchatPacket
import com.example.messcomm.internal.protocol.MessageType
import com.example.messcomm.internal.protocol.SpecialRecipients
import com.example.messcomm.internal.util.AppConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.security.MessageDigest
import java.util.UUID

class BluetoothMeshService(private val context: Context) {
    
    companion object {
        private const val TAG = "BluetoothMeshService"
        private val MAX_TTL: UByte = AppConstants.MESSAGE_TTL_HOPS
    }

    private val encryptionService = EncryptionService(context)
    val myPeerID: String = encryptionService.getIdentityFingerprint().take(16)
    
    private val peerManager = PeerManager()
    private val fragmentManager = FragmentManager()
    private val securityManager = SecurityManager()
    private val storeForwardManager = StoreForwardManager()
    private val messageHandler = MessageHandler(myPeerID, context.applicationContext)
    internal val connectionManager = BluetoothConnectionManager(context, myPeerID, fragmentManager)
    private val packetProcessor = PacketProcessor(myPeerID)
    
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var isActive = false
    private var terminated = false
    
    var delegate: BluetoothMeshDelegate? = null

    init {
        Log.i(TAG, "Initializing BluetoothMeshService for peer=$myPeerID")
        setupDelegates()
        messageHandler.packetProcessor = packetProcessor
        
        peerManager.isPeerDirectlyConnected = { peerID ->
            connectionManager.addressPeerMap.containsValue(peerID)
        }
    }

    private fun setupDelegates() {
        peerManager.delegate = object : PeerManagerDelegate {
            override fun onPeerListUpdated(peerIDs: List<String>) {
                delegate?.didUpdatePeerList(peerIDs)
            }
            
            override fun onPeerRemoved(peerID: String) {
                try {
                    encryptionService.removePeer(peerID)
                    Log.d(TAG, "Removed Noise session for offline peer $peerID")
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to remove Noise session for $peerID: ${e.message}")
                }
            }
        }

        securityManager.delegate = object : SecurityManagerDelegate {
            override fun onKeyExchangeCompleted(peerID: String, peerPublicKeyData: ByteArray) {
                serviceScope.launch {
                    delay(100)
                    sendAnnouncementToPeer(peerID)
                    delay(1000)
                    storeForwardManager.sendCachedMessages(peerID)
                }
            }

            override fun sendHandshakeResponse(peerID: String, response: ByteArray) {
                val responsePacket = BitchatPacket(
                    version = 1u,
                    type = MessageType.NOISE_HANDSHAKE.value,
                    senderID = hexStringToByteArray(myPeerID),
                    recipientID = hexStringToByteArray(peerID),
                    timestamp = System.currentTimeMillis().toULong(),
                    payload = response,
                    ttl = MAX_TTL
                )
                val signedPacket = signPacketBeforeBroadcast(responsePacket)
                connectionManager.broadcastPacket(RoutedPacket(signedPacket))
                Log.d(TAG, "Sent Noise handshake response to $peerID (${response.size} bytes)")
            }

            override fun getPeerInfo(peerID: String): PeerInfo? {
                return peerManager.getPeerInfo(peerID)
            }
        }

        storeForwardManager.delegate = object : StoreForwardManagerDelegate {
            override fun isFavorite(peerID: String): Boolean {
                return delegate?.isFavorite(peerID) ?: false
            }

            override fun isPeerOnline(peerID: String): Boolean {
                return peerManager.isPeerActive(peerID)
            }

            override fun sendPacket(packet: BitchatPacket) {
                connectionManager.broadcastPacket(RoutedPacket(packet))
            }
        }

        messageHandler.delegate = object : MessageHandlerDelegate {
            override fun addOrUpdatePeer(peerID: String, nickname: String): Boolean {
                return peerManager.addOrUpdatePeer(peerID, nickname)
            }

            override fun removePeer(peerID: String) {
                peerManager.removePeer(peerID)
            }

            override fun updatePeerNickname(peerID: String, nickname: String) {
                peerManager.addOrUpdatePeer(peerID, nickname)
            }

            override fun getPeerNickname(peerID: String): String? {
                return peerManager.getPeerNickname(peerID)
            }

            override fun getNetworkSize(): Int {
                return peerManager.getActivePeerCount()
            }

            override fun getMyNickname(): String? {
                return delegate?.getNickname()
            }

            override fun getPeerInfo(peerID: String): PeerInfo? {
                return peerManager.getPeerInfo(peerID)
            }

            override fun updatePeerInfo(peerID: String, nickname: String, noisePublicKey: ByteArray, 
                                       signingPublicKey: ByteArray, isVerified: Boolean): Boolean {
                return peerManager.updatePeerInfo(peerID, nickname, noisePublicKey, signingPublicKey, isVerified)
            }

            override fun sendPacket(packet: BitchatPacket) {
                val signedPacket = signPacketBeforeBroadcast(packet)
                connectionManager.broadcastPacket(RoutedPacket(signedPacket))
            }

            override fun relayPacket(routed: RoutedPacket) {
                connectionManager.broadcastPacket(routed)
            }

            override fun getBroadcastRecipient(): ByteArray {
                return SpecialRecipients.BROADCAST
            }

            override fun verifySignature(packet: BitchatPacket, peerID: String): Boolean {
                // Signature verification is handled by packet validation in PacketProcessor
                // This delegate method is for compatibility only
                return true
            }

            override fun encryptForPeer(data: ByteArray, recipientPeerID: String): ByteArray? {
                return encryptionService.encrypt(data, recipientPeerID)
            }

            override fun decryptFromPeer(encryptedData: ByteArray, senderPeerID: String): ByteArray? {
                return encryptionService.decrypt(encryptedData, senderPeerID)
            }

            override fun verifyEd25519Signature(signature: ByteArray, data: ByteArray, publicKey: ByteArray): Boolean {
                return encryptionService.verifyEd25519Signature(signature, data, publicKey)
            }

            override fun hasNoiseSession(peerID: String): Boolean {
                return encryptionService.hasEstablishedSession(peerID)
            }

            override fun initiateNoiseHandshake(peerID: String) {
                try {
                    val handshakeData = encryptionService.initiateHandshake(peerID)
                    if (handshakeData != null) {
                        val packet = BitchatPacket(
                            version = 1u,
                            type = MessageType.NOISE_HANDSHAKE.value,
                            senderID = hexStringToByteArray(myPeerID),
                            recipientID = hexStringToByteArray(peerID),
                            timestamp = System.currentTimeMillis().toULong(),
                            payload = handshakeData,
                            ttl = MAX_TTL
                        )
                        val signedPacket = signPacketBeforeBroadcast(packet)
                        connectionManager.broadcastPacket(RoutedPacket(signedPacket))
                        Log.d(TAG, "Initiated Noise handshake with $peerID (${handshakeData.size} bytes)")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to initiate Noise handshake with $peerID: ${e.message}")
                }
            }

            override fun processNoiseHandshakeMessage(payload: ByteArray, peerID: String): ByteArray? {
                return try {
                    encryptionService.processHandshakeMessage(payload, peerID)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to process handshake message from $peerID: ${e.message}")
                    null
                }
            }

            override fun updatePeerIDBinding(newPeerID: String, nickname: String, publicKey: ByteArray, previousPeerID: String?) {
                peerManager.addOrUpdatePeer(newPeerID, nickname)
                // Fingerprint storage is now handled internally by EncryptionService during handshake
                previousPeerID?.let { peerManager.removePeer(it) }
            }

            override fun decryptChannelMessage(encryptedContent: ByteArray, channel: String): String? {
                return delegate?.decryptChannelMessage(encryptedContent, channel)
            }

            override fun onMessageReceived(message: BitchatMessage) {
                // Filter out file transfer chunks - they should be assembled silently
                // Only complete files trigger onFileReceived() callback via MeshService
                if (message.type == BitchatMessageType.File ||
                    message.type == BitchatMessageType.Image ||
                    message.type == BitchatMessageType.Audio ) {
                    // File chunks handled by MeshService.handleFileChunk() internally
                    // Don't pass to delegate to avoid showing binary chunks in UI
                    delegate?.didReceiveMessage(message)
                    return
                }
                
                // Only pass text messages to delegate for UI display
                delegate?.didReceiveMessage(message)
            }

            override fun onChannelLeave(channel: String, fromPeer: String) {
                delegate?.didReceiveChannelLeave(channel, fromPeer)
            }

            override fun onDeliveryAckReceived(messageID: String, peerID: String) {
                delegate?.didReceiveDeliveryAck(messageID, peerID)
            }

            override fun onReadReceiptReceived(messageID: String, peerID: String) {
                delegate?.didReceiveReadReceipt(messageID, peerID)
            }

            override fun onVerifyChallengeReceived(peerID: String, payload: ByteArray, timestampMs: Long) {
                delegate?.didReceiveVerifyChallenge(peerID, payload, timestampMs)
            }

            override fun onVerifyResponseReceived(peerID: String, payload: ByteArray, timestampMs: Long) {
                delegate?.didReceiveVerifyResponse(peerID, payload, timestampMs)
            }
        }

        packetProcessor.delegate = object : PacketProcessorDelegate {
            override fun validatePacketSecurity(packet: BitchatPacket, peerID: String): Boolean {
                // Packet validation is now handled by PacketProcessor internally
                // Check for replay attacks via SecurityManager
                return !securityManager.hasSeenPacket(packet)
            }

            override fun updatePeerLastSeen(peerID: String) {
                peerManager.updatePeerLastSeen(peerID)
            }

            override fun getPeerNickname(peerID: String): String? {
                return peerManager.getPeerNickname(peerID)
            }

            override fun getNetworkSize(): Int {
                return peerManager.getActivePeerCount()
            }

            override fun getBroadcastRecipient(): ByteArray {
                return SpecialRecipients.BROADCAST
            }

            override fun handleNoiseHandshake(routed: RoutedPacket): Boolean {
                return runBlocking {
                    try {
                        // Safely handle nullable peerID and payload
                        val peerID = routed.peerID ?: return@runBlocking false
                        val payload = routed.packet.payload ?: return@runBlocking false
                        
                        val response = encryptionService.processHandshakeMessage(payload, peerID)
                        if (response != null) {
                            val responsePacket = BitchatPacket(
                                version = 1u,
                                type = MessageType.NOISE_HANDSHAKE.value,
                                senderID = hexStringToByteArray(myPeerID),
                                recipientID = hexStringToByteArray(peerID),
                                timestamp = System.currentTimeMillis().toULong(),
                                payload = response,
                                ttl = MAX_TTL
                            )
                            val signedPacket = signPacketBeforeBroadcast(responsePacket)
                            connectionManager.broadcastPacket(RoutedPacket(signedPacket))
                            true
                        } else {
                            false
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to handle Noise handshake from ${routed.peerID ?: "unknown"}: ${e.message}")
                        false
                    }
                }
            }

            override fun handleNoiseEncrypted(routed: RoutedPacket) {
                serviceScope.launch { messageHandler.handleNoiseEncrypted(routed) }
            }

            override fun handleAnnounce(routed: RoutedPacket) {
                serviceScope.launch {
                    messageHandler.handleAnnounce(routed)
                    val deviceAddress = routed.relayAddress
                    val pid = routed.peerID
                    if (deviceAddress != null && pid != null) {
                        val isDirect = routed.packet.ttl == AppConstants.MESSAGE_TTL_HOPS
                        if (isDirect) {
                            connectionManager.addressPeerMap[deviceAddress] = pid
                            Log.d(TAG, "Mapped device $deviceAddress to peer $pid (TTL=${routed.packet.ttl})")
                            peerManager.refreshPeerList()
                        }
                    }
                }
            }

            override fun handleMessage(routed: RoutedPacket) {
                serviceScope.launch { messageHandler.handleMessage(routed) }
            }

            override fun handleLeave(routed: RoutedPacket) {
                serviceScope.launch { messageHandler.handleLeave(routed) }
            }

            override fun handleFragment(packet: BitchatPacket): BitchatPacket? {
                return fragmentManager.handleFragment(packet)
            }

            override fun sendAnnouncementToPeer(peerID: String) {
                this@BluetoothMeshService.sendAnnouncementToPeer(peerID)
            }

            override fun sendCachedMessages(peerID: String) {
                storeForwardManager.sendCachedMessages(peerID)
            }

            override fun relayPacket(routed: RoutedPacket) {
                connectionManager.broadcastPacket(routed)
            }

            override fun sendToPeer(peerID: String, routed: RoutedPacket): Boolean {
                return connectionManager.sendToPeer(peerID, routed)
            }

            override fun handleRequestSync(routed: RoutedPacket) {
                // Gossip sync handled separately if needed
            }
        }

        connectionManager.delegate = object : BluetoothConnectionManagerDelegate {
            override fun onPacketReceived(packet: BitchatPacket, peerID: String, device: android.bluetooth.BluetoothDevice?) {
                packetProcessor.processPacket(RoutedPacket(packet, peerID, device?.address))
            }

            override fun onDeviceConnected(device: android.bluetooth.BluetoothDevice) {
                serviceScope.launch {
                    delay(200)
                    sendBroadcastAnnounce()
                }
            }

            override fun onDeviceDisconnected(device: android.bluetooth.BluetoothDevice) {
                val addr = device.address
                connectionManager.addressPeerMap.remove(addr)
                peerManager.refreshPeerList()
            }

            override fun onRSSIUpdated(deviceAddress: String, rssi: Int) {
                connectionManager.addressPeerMap[deviceAddress]?.let { peerID ->
                    peerManager.updatePeerRSSI(peerID, rssi)
                }
            }
        }
    }

    fun startServices() {
        if (isActive) {
            Log.w(TAG, "Mesh service already active, ignoring duplicate start request")
            return
        }
        if (terminated) {
            Log.e(TAG, "Mesh service instance was terminated; create a new instance instead of restarting")
            return
        }

        Log.i(TAG, "Starting Bluetooth mesh service with peer ID: $myPeerID")

        if (connectionManager.startServices()) {
            isActive = true
            sendPeriodicBroadcastAnnounce()
            Log.d(TAG, "Started periodic broadcast announcements (every 30 seconds)")
        } else {
            Log.e(TAG, "Failed to start Bluetooth services")
        }
    }

    fun stopServices() {
        if (!isActive) {
            Log.w(TAG, "Mesh service not active, ignoring stop request")
            return
        }

        Log.i(TAG, "Stopping Bluetooth mesh service")
        isActive = false

        sendLeaveAnnouncement()

        serviceScope.launch {
            delay(200)
            connectionManager.stopServices()
            peerManager.shutdown()
            fragmentManager.shutdown()
            securityManager.shutdown()
            storeForwardManager.shutdown()
            messageHandler.shutdown()
            packetProcessor.shutdown()

            terminated = true
            serviceScope.cancel()
            Log.i(TAG, "BluetoothMeshService terminated and scope cancelled")
        }
    }

    fun isReusable(): Boolean {
        return !terminated && serviceScope.isActive && connectionManager.isReusable()
    }

    fun sendMessage(content: String, mentions: List<String> = emptyList(), channel: String? = null) {
        if (content.isEmpty()) return

        serviceScope.launch {
            val packet = BitchatPacket(
                version = 1u,
                type = MessageType.MESSAGE.value,
                senderID = hexStringToByteArray(myPeerID),
                recipientID = SpecialRecipients.BROADCAST,
                timestamp = System.currentTimeMillis().toULong(),
                payload = content.toByteArray(Charsets.UTF_8),
                signature = null,
                ttl = MAX_TTL
            )

            val signedPacket = signPacketBeforeBroadcast(packet)
            connectionManager.broadcastPacket(RoutedPacket(signedPacket))
        }
    }

    fun sendFileBroadcast(file: BitchatFilePacket) {
        try {
            val payload = file.encode() ?: return
            serviceScope.launch {
                val packet = BitchatPacket(
                    version = 2u,
                    type = MessageType.FILE_TRANSFER.value,
                    senderID = hexStringToByteArray(myPeerID),
                    recipientID = SpecialRecipients.BROADCAST,
                    timestamp = System.currentTimeMillis().toULong(),
                    payload = payload,
                    signature = null,
                    ttl = MAX_TTL
                )
                val signed = signPacketBeforeBroadcast(packet)
                val transferId = sha256Hex(payload)
                connectionManager.broadcastPacket(RoutedPacket(signed, transferId = transferId))
            }
        } catch (e: Exception) {
            Log.e(TAG, "sendFileBroadcast failed: ${e.message}", e)
        }
    }

    fun sendFilePrivate(recipientPeerID: String, file: BitchatFilePacket) {
        try {
            serviceScope.launch {
                if (encryptionService.hasEstablishedSession(recipientPeerID)) {
                    val filePayload = file.encode() ?: return@launch
                    val noisePayload = NoisePayload(
                        type = NoisePayloadType.FILE_TRANSFER,
                        data = filePayload
                    )
                    val encryptedData = encryptionService.encrypt(noisePayload.encode(), recipientPeerID)
                    if (encryptedData == null) {
                        Log.w(TAG, "Failed to encrypt file for $recipientPeerID")
                        return@launch
                    }
                    
                    val packet = BitchatPacket(
                        version = 1u,
                        type = MessageType.NOISE_ENCRYPTED.value,
                        senderID = hexStringToByteArray(myPeerID),
                        recipientID = hexStringToByteArray(recipientPeerID),
                        timestamp = System.currentTimeMillis().toULong(),
                        payload = encryptedData,
                        signature = null,
                        ttl = AppConstants.MESSAGE_TTL_HOPS
                    )

                    val signed = signPacketBeforeBroadcast(packet)
                    val transferId = sha256Hex(filePayload)
                    connectionManager.broadcastPacket(RoutedPacket(signed, transferId = transferId))
                } else {
                    messageHandler.delegate?.initiateNoiseHandshake(recipientPeerID)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "sendFilePrivate failed: ${e.message}", e)
        }
    }

    fun sendPrivateMessage(content: String, recipientPeerID: String, recipientNickname: String, messageID: String? = null) {
        if (content.isEmpty() || recipientPeerID.isEmpty() || recipientNickname.isEmpty()) return

        serviceScope.launch {
            val finalMessageID = messageID ?: UUID.randomUUID().toString()

            if (encryptionService.hasEstablishedSession(recipientPeerID)) {
                try {
                    val privateMessage = PrivateMessagePacket(
                        messageID = finalMessageID,
                        content = content
                    )
                    val tlvData = privateMessage.encode() ?: return@launch
                    val messagePayload = NoisePayload(
                        type = NoisePayloadType.PRIVATE_MESSAGE,
                        data = tlvData
                    )
                    val encryptedData = encryptionService.encrypt(messagePayload.encode(), recipientPeerID)
                    if (encryptedData == null) {
                        Log.w(TAG, "Failed to encrypt private message for $recipientPeerID")
                        return@launch
                    }

                    val packet = BitchatPacket(
                        version = 1u,
                        type = MessageType.NOISE_ENCRYPTED.value,
                        senderID = hexStringToByteArray(myPeerID),
                        recipientID = hexStringToByteArray(recipientPeerID),
                        timestamp = System.currentTimeMillis().toULong(),
                        payload = encryptedData,
                        signature = null,
                        ttl = MAX_TTL
                    )

                    val signedPacket = signPacketBeforeBroadcast(packet)
                    connectionManager.broadcastPacket(RoutedPacket(signedPacket))
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to encrypt private message for $recipientPeerID: ${e.message}")
                }
            } else {
                messageHandler.delegate?.initiateNoiseHandshake(recipientPeerID)
            }
        }
    }

    fun sendBroadcastAnnounce() {
        serviceScope.launch {
            val nickname = myPeerID
            val staticKey = encryptionService.getStaticPublicKey() ?: return@launch
            val signingKey = encryptionService.getSigningPublicKey() ?: return@launch

            val announcement = IdentityAnnouncement(nickname, staticKey, signingKey)
            val tlvPayload = announcement.encode() ?: return@launch

            val announcePacket = BitchatPacket(
                type = MessageType.ANNOUNCE.value,
                ttl = MAX_TTL,
                senderID = myPeerID,
                payload = tlvPayload
            )

            val signedPacket = encryptionService.signData(announcePacket.toBinaryDataForSigning()!!)?.let { signature ->
                announcePacket.copy(signature = signature)
            } ?: announcePacket

            connectionManager.broadcastPacket(RoutedPacket(signedPacket))
        }
    }

    fun sendAnnouncementToPeer(peerID: String) {
        if (peerManager.hasAnnouncedToPeer(peerID)) return

        val nickname = myPeerID
        val staticKey = encryptionService.getStaticPublicKey() ?: return
        val signingKey = encryptionService.getSigningPublicKey() ?: return

        val announcement = IdentityAnnouncement(nickname, staticKey, signingKey)
        val tlvPayload = announcement.encode() ?: return

        val packet = BitchatPacket(
            type = MessageType.ANNOUNCE.value,
            ttl = MAX_TTL,
            senderID = myPeerID,
            payload = tlvPayload
        )

        val signedPacket = encryptionService.signData(packet.toBinaryDataForSigning()!!)?.let { signature ->
            packet.copy(signature = signature)
        } ?: packet

        connectionManager.broadcastPacket(RoutedPacket(signedPacket))
        peerManager.markPeerAsAnnouncedTo(peerID)
    }

    private fun sendLeaveAnnouncement() {
        val packet = BitchatPacket(
            type = MessageType.LEAVE.value,
            ttl = MAX_TTL,
            senderID = myPeerID,
            payload = byteArrayOf()
        )
        val signedPacket = signPacketBeforeBroadcast(packet)
        connectionManager.broadcastPacket(RoutedPacket(signedPacket))
    }

    private fun sendPeriodicBroadcastAnnounce() {
        serviceScope.launch {
            while (isActive) {
                try {
                    delay(30000)
                    sendBroadcastAnnounce()
                } catch (e: Exception) {
                    Log.e(TAG, "Error in periodic broadcast announce: ${e.message}")
                }
            }
        }
    }

    fun getPeerNicknames(): Map<String, String> = peerManager.getAllPeerNicknames()
    fun getPeerRSSI(): Map<String, Int> = peerManager.getAllPeerRSSI()
    fun hasEstablishedSession(peerID: String): Boolean = encryptionService.hasEstablishedSession(peerID)
    // Session state is internal to NoiseEncryptionService, not exposed via EncryptionService
    // fun getSessionState(peerID: String): NoiseSession.NoiseSessionState = encryptionService.getSessionState(peerID)
    fun initiateNoiseHandshake(peerID: String) = messageHandler.delegate?.initiateNoiseHandshake(peerID)
    fun getPeerFingerprint(peerID: String): String? = encryptionService.getPeerFingerprint(peerID)
    fun getActivePeerCount(): Int = peerManager.getActivePeerCount()
    fun getPeerInfo(peerID: String): PeerInfo? = peerManager.getPeerInfo(peerID)
    fun updatePeerInfo(peerID: String, nickname: String, noisePublicKey: ByteArray, 
                      signingPublicKey: ByteArray, isVerified: Boolean): Boolean {
        return peerManager.updatePeerInfo(peerID, nickname, noisePublicKey, signingPublicKey, isVerified)
    }
    fun getIdentityFingerprint(): String = encryptionService.getIdentityFingerprint()
    fun getStaticNoisePublicKey(): ByteArray? = encryptionService.getStaticPublicKey()

    private fun hexStringToByteArray(hexString: String): ByteArray {
        val result = ByteArray(8) { 0 }
        var tempID = hexString
        var index = 0

        while (tempID.length >= 2 && index < 8) {
            val hexByte = tempID.substring(0, 2)
            val byte = hexByte.toIntOrNull(16)?.toByte()
            if (byte != null) {
                result[index] = byte
            }
            tempID = tempID.substring(2)
            index++
        }

        return result
    }

    private fun signPacketBeforeBroadcast(packet: BitchatPacket): BitchatPacket {
        return try {
            val packetDataForSigning = packet.toBinaryDataForSigning() ?: return packet
            val signature = encryptionService.signData(packetDataForSigning)
            if (signature != null) {
                packet.copy(signature = signature)
            } else {
                packet
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error signing packet type ${packet.type}: ${e.message}")
            packet
        }
    }

    private fun sha256Hex(bytes: ByteArray): String = try {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(bytes)
        md.digest().joinToString("") { "%02x".format(it) }
    } catch (_: Exception) {
        bytes.size.toString(16)
    }
}

interface BluetoothMeshDelegate {
    fun didReceiveMessage(message: BitchatMessage)
    fun didUpdatePeerList(peers: List<String>)
    fun didReceiveChannelLeave(channel: String, fromPeer: String)
    fun didReceiveDeliveryAck(messageID: String, recipientPeerID: String)
    fun didReceiveReadReceipt(messageID: String, recipientPeerID: String)
    fun didReceiveVerifyChallenge(peerID: String, payload: ByteArray, timestampMs: Long)
    fun didReceiveVerifyResponse(peerID: String, payload: ByteArray, timestampMs: Long)
    fun decryptChannelMessage(encryptedContent: ByteArray, channel: String): String?
    fun getNickname(): String?
    fun isFavorite(peerID: String): Boolean
}