package com.example.messcomm.internal.mesh

import android.content.Context
import android.util.Log
import com.example.messcomm.internal.model.BitchatFilePacket
import com.example.messcomm.internal.model.BitchatMessage
import com.example.messcomm.internal.model.BitchatMessageType
import com.example.messcomm.internal.model.IdentityAnnouncement
import com.example.messcomm.internal.model.NoisePayload
import com.example.messcomm.internal.model.NoisePayloadType
import com.example.messcomm.internal.model.PrivateMessagePacket
import com.example.messcomm.internal.model.RoutedPacket
import com.example.messcomm.internal.protocol.BitchatPacket
import com.example.messcomm.internal.protocol.MessageType
import com.example.messcomm.internal.util.AppConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.util.Date
import java.util.UUID

@OptIn(ExperimentalStdlibApi::class)
class MessageHandler(private val myPeerID: String, private val appContext: Context) {
    
    companion object {
        private const val TAG = "MessageHandler"
    }
    
    var delegate: MessageHandlerDelegate? = null
    var packetProcessor: PacketProcessor? = null
    private val handlerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    suspend fun handleNoiseEncrypted(routed: RoutedPacket) {
        val packet = routed.packet
        val peerID = routed.peerID ?: return
        
        if (peerID == myPeerID) return
        
        val recipientID = packet.recipientID?.toHexString()
        if (recipientID != myPeerID) return
        
        try {
            val decryptedData = delegate?.decryptFromPeer(packet.payload, peerID) ?: return
            if (decryptedData.isEmpty()) return
            
            val noisePayload = NoisePayload.decode(decryptedData) ?: return
            
            when (noisePayload.type) {
                NoisePayloadType.PRIVATE_MESSAGE -> {
                    val privateMessage = PrivateMessagePacket.decode(noisePayload.data) ?: return
                    
                    val message = BitchatMessage(
                        id = privateMessage.messageID,
                        sender = delegate?.getPeerNickname(peerID) ?: "Unknown",
                        content = privateMessage.content,
                        timestamp = Date(packet.timestamp.toLong()),
                        isRelay = false,
                        originalSender = null,
                        isPrivate = true,
                        recipientNickname = delegate?.getMyNickname(),
                        senderPeerID = peerID,
                        mentions = null
                    )
                    
                    delegate?.onMessageReceived(message)
                    sendDeliveryAck(privateMessage.messageID, peerID)
                }
                
                NoisePayloadType.FILE_TRANSFER -> {
                    val file = BitchatFilePacket.decode(noisePayload.data) ?: return
                    val uniqueMsgId = UUID.randomUUID().toString().uppercase()
                    
                    // Encode complete file packet for reassembly in MeshService
                    val encodedContent = file.encode()?.let { 
                        String(it, Charsets.ISO_8859_1) 
                    } ?: file.fileName
                    
                    // Determine message type from MIME type
                    val messageType = when {
                        file.mimeType.startsWith("image/") -> BitchatMessageType.Image
                        file.mimeType.startsWith("audio/") -> BitchatMessageType.Audio
                        else -> BitchatMessageType.File
                    }
                    
                    val message = BitchatMessage(
                        id = uniqueMsgId,
                        sender = delegate?.getPeerNickname(peerID) ?: "Unknown",
                        content = encodedContent,
                        type = messageType,
                        timestamp = Date(packet.timestamp.toLong()),
                        isRelay = false,
                        isPrivate = true,
                        recipientNickname = delegate?.getMyNickname(),
                        senderPeerID = peerID
                    )
                    
                    delegate?.onMessageReceived(message)
                    sendDeliveryAck(uniqueMsgId, peerID)
                }
                
                NoisePayloadType.DELIVERED -> {
                    val messageID = String(noisePayload.data, Charsets.UTF_8)
                    delegate?.onDeliveryAckReceived(messageID, peerID)
                }
                
                NoisePayloadType.READ_RECEIPT -> {
                    val messageID = String(noisePayload.data, Charsets.UTF_8)
                    delegate?.onReadReceiptReceived(messageID, peerID)
                }
                
                NoisePayloadType.VERIFY_CHALLENGE -> {
                    delegate?.onVerifyChallengeReceived(peerID, noisePayload.data, packet.timestamp.toLong())
                }
                
                NoisePayloadType.VERIFY_RESPONSE -> {
                    delegate?.onVerifyResponseReceived(peerID, noisePayload.data, packet.timestamp.toLong())
                }
            }
            
        } catch (e: Exception) {
            Log.e(TAG, "Error processing Noise encrypted message from $peerID: ${e.message}")
        }
    }

    private suspend fun sendDeliveryAck(messageID: String, senderPeerID: String) {
        try {
            val ackPayload = NoisePayload(
                type = NoisePayloadType.DELIVERED,
                data = messageID.toByteArray(Charsets.UTF_8)
            )
            
            val encryptedPayload = delegate?.encryptForPeer(ackPayload.encode(), senderPeerID) ?: return
            
            val packet = BitchatPacket(
                version = 1u,
                type = MessageType.NOISE_ENCRYPTED.value,
                senderID = hexStringToByteArray(myPeerID),
                recipientID = hexStringToByteArray(senderPeerID),
                timestamp = System.currentTimeMillis().toULong(),
                payload = encryptedPayload,
                signature = null,
                ttl = AppConstants.MESSAGE_TTL_HOPS
            )
            
            delegate?.sendPacket(packet)
            
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send delivery ACK to $senderPeerID: ${e.message}")
        }
    }

    suspend fun handleAnnounce(routed: RoutedPacket): Boolean {
        val packet = routed.packet
        val peerID = routed.peerID ?: return false

        if (peerID == myPeerID) return false

        val now = System.currentTimeMillis()
        val age = now - packet.timestamp.toLong()
        if (age > AppConstants.Mesh.STALE_PEER_TIMEOUT_MS) {
            return false
        }
        
        val announcement = IdentityAnnouncement.decode(packet.payload) ?: return false
        
        var verified = false
        if (packet.signature != null) {
            verified = delegate?.verifyEd25519Signature(
                packet.signature!!,
                packet.toBinaryDataForSigning()!!,
                announcement.signingPublicKey
            ) ?: false
        }

        val existingPeer = delegate?.getPeerInfo(peerID)
        if (existingPeer != null && existingPeer.noisePublicKey != null &&
            !existingPeer.noisePublicKey!!.contentEquals(announcement.noisePublicKey)) {
            verified = false
        }

        if (!verified) {
            return false
        }
        
        val isFirstAnnounce = delegate?.updatePeerInfo(
            peerID = peerID,
            nickname = announcement.nickname,
            noisePublicKey = announcement.noisePublicKey,
            signingPublicKey = announcement.signingPublicKey,
            isVerified = true
        ) ?: false

        delegate?.updatePeerIDBinding(
            newPeerID = peerID,
            nickname = announcement.nickname,
            publicKey = announcement.noisePublicKey,
            previousPeerID = null
        )
        
        return isFirstAnnounce
    }

    suspend fun handleMessage(routed: RoutedPacket) {
        val packet = routed.packet
        val peerID = routed.peerID ?: return
        if (peerID == myPeerID) return
        
        val senderNickname = delegate?.getPeerNickname(peerID)
        if (senderNickname != null) {
            delegate?.updatePeerNickname(peerID, senderNickname)
        }
        
        val recipientID = packet.recipientID?.takeIf { !it.contentEquals(delegate?.getBroadcastRecipient()) }
        
        if (recipientID == null) {
            handleBroadcastMessage(routed)
        } else if (recipientID.toHexString() == myPeerID) {
            handlePrivateMessage(packet, peerID)
        }
    }

    private suspend fun handleBroadcastMessage(routed: RoutedPacket) {
        val packet = routed.packet
        val peerID = routed.peerID ?: return
        
        val peerInfo = delegate?.getPeerInfo(peerID)
        if (peerInfo == null || !peerInfo.isVerifiedNickname) {
            return
        }
        
        try {
            val file = BitchatFilePacket.decode(packet.payload)
            if (file != null) {
                // Encode complete file packet for reassembly
                val encodedContent = file.encode()?.let { 
                    String(it, Charsets.ISO_8859_1) 
                } ?: file.fileName
                
                // Determine message type from MIME type
                val messageType = when {
                    file.mimeType.startsWith("image/") -> BitchatMessageType.Image
                    file.mimeType.startsWith("audio/") -> BitchatMessageType.Audio
                    else -> BitchatMessageType.File
                }
                
                val message = BitchatMessage(
                    id = UUID.randomUUID().toString().uppercase(),
                    sender = delegate?.getPeerNickname(peerID) ?: "unknown",
                    content = encodedContent,
                    type = messageType,
                    senderPeerID = peerID,
                    timestamp = Date(packet.timestamp.toLong())
                )
                delegate?.onMessageReceived(message)
                return
            }

            val message = BitchatMessage(
                sender = delegate?.getPeerNickname(peerID) ?: "unknown",
                content = String(packet.payload, Charsets.UTF_8),
                senderPeerID = peerID,
                timestamp = Date(packet.timestamp.toLong())
            )
            delegate?.onMessageReceived(message)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to process broadcast message: ${e.message}")
        }
    }

    private suspend fun handlePrivateMessage(packet: BitchatPacket, peerID: String) {
        try {
            if (packet.signature != null && !delegate?.verifySignature(packet, peerID)!!) {
                return
            }

            val file = BitchatFilePacket.decode(packet.payload)
            if (file != null) {
                // Encode complete file packet for reassembly
                val encodedContent = file.encode()?.let { 
                    String(it, Charsets.ISO_8859_1) 
                } ?: file.fileName
                
                // Determine message type from MIME type
                val messageType = when {
                    file.mimeType.startsWith("image/") -> BitchatMessageType.Image
                    file.mimeType.startsWith("audio/") -> BitchatMessageType.Audio
                    else -> BitchatMessageType.File
                }
                
                val message = BitchatMessage(
                    id = UUID.randomUUID().toString().uppercase(),
                    sender = delegate?.getPeerNickname(peerID) ?: "unknown",
                    content = encodedContent,
                    type = messageType,
                    senderPeerID = peerID,
                    timestamp = Date(packet.timestamp.toLong()),
                    isPrivate = true,
                    recipientNickname = delegate?.getMyNickname()
                )
                delegate?.onMessageReceived(message)
                return
            }

            val message = BitchatMessage(
                sender = delegate?.getPeerNickname(peerID) ?: "unknown",
                content = String(packet.payload, Charsets.UTF_8),
                senderPeerID = peerID,
                timestamp = Date(packet.timestamp.toLong())
            )
            delegate?.onMessageReceived(message)

        } catch (e: Exception) {
            Log.e(TAG, "Failed to process private message from $peerID: ${e.message}")
        }
    }

    suspend fun handleLeave(routed: RoutedPacket) {
        val packet = routed.packet
        val peerID = routed.peerID ?: return
        val content = String(packet.payload, Charsets.UTF_8)
        
        if (content.startsWith("#")) {
            delegate?.onChannelLeave(content, peerID)
        } else {
            delegate?.removePeer(peerID)
        }
    }

    fun getDebugInfo(): String {
        return buildString {
            appendLine("=== Message Handler ===")
            appendLine("My Peer ID: $myPeerID")
        }
    }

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

    fun shutdown() {
        handlerScope.cancel()
    }
}

interface MessageHandlerDelegate {
    fun addOrUpdatePeer(peerID: String, nickname: String): Boolean
    fun removePeer(peerID: String)
    fun updatePeerNickname(peerID: String, nickname: String)
    fun getPeerNickname(peerID: String): String?
    fun getNetworkSize(): Int
    fun getMyNickname(): String?
    fun getPeerInfo(peerID: String): PeerInfo?
    fun updatePeerInfo(peerID: String, nickname: String, noisePublicKey: ByteArray, signingPublicKey: ByteArray, isVerified: Boolean): Boolean
    
    fun sendPacket(packet: BitchatPacket)
    fun relayPacket(routed: RoutedPacket)
    fun getBroadcastRecipient(): ByteArray
    
    fun verifySignature(packet: BitchatPacket, peerID: String): Boolean
    fun encryptForPeer(data: ByteArray, recipientPeerID: String): ByteArray?
    fun decryptFromPeer(encryptedData: ByteArray, senderPeerID: String): ByteArray?
    fun verifyEd25519Signature(signature: ByteArray, data: ByteArray, publicKey: ByteArray): Boolean
    
    fun hasNoiseSession(peerID: String): Boolean
    fun initiateNoiseHandshake(peerID: String)
    fun processNoiseHandshakeMessage(payload: ByteArray, peerID: String): ByteArray?
    fun updatePeerIDBinding(newPeerID: String, nickname: String, publicKey: ByteArray, previousPeerID: String?)
    
    fun decryptChannelMessage(encryptedContent: ByteArray, channel: String): String?
    
    fun onMessageReceived(message: BitchatMessage)
    fun onChannelLeave(channel: String, fromPeer: String)
    fun onDeliveryAckReceived(messageID: String, peerID: String)
    fun onReadReceiptReceived(messageID: String, peerID: String)
    fun onVerifyChallengeReceived(peerID: String, payload: ByteArray, timestampMs: Long)
    fun onVerifyResponseReceived(peerID: String, payload: ByteArray, timestampMs: Long)
}
