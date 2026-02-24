package com.example.messcomm

import android.content.Context
import android.util.Log
import com.example.messcomm.internal.mesh.BluetoothMeshDelegate
import com.example.messcomm.internal.mesh.BluetoothMeshService
import com.example.messcomm.internal.mesh.BluetoothPermissionManager
import com.example.messcomm.internal.model.BitchatFilePacket
import com.example.messcomm.internal.model.BitchatMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class MeshService(private val context: Context) {
    
    companion object {
        private const val TAG = "MeshService"
        private const val MAX_FILE_SIZE = 50 * 1024 * 1024L // 50MB
        private const val CHUNK_SIZE = 255 // bytes per chunk
    }
    
    private val internalService = BluetoothMeshService(context)
    private val permissionManager = BluetoothPermissionManager(context)
    private val favoritePeers = mutableSetOf<String>()
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var listener: MeshServiceListener? = null
    private var nickname: String? = null

    // File transfer assembler: (transferID) -> FileTransfer
    private data class FileTransfer(
        val senderID: String,
        val senderNickname: String,
        val fileName: String,
        val fileSize: Long,
        val mimeType: String,
        val isPrivate: Boolean,
        val chunks: MutableList<ByteArray> = mutableListOf(),
        var receivedBytes: Int = 0
    )
    private val activeTransfers = mutableMapOf<String, FileTransfer>()
    
    init {
        internalService.delegate = object : BluetoothMeshDelegate {
            override fun didReceiveMessage(message: BitchatMessage) {
                // Handle file/image/audio chunks - assemble and deliver when complete
                if (message.type == com.example.messcomm.internal.model.BitchatMessageType.File ||
                    message.type == com.example.messcomm.internal.model.BitchatMessageType.Image ||
                    message.type == com.example.messcomm.internal.model.BitchatMessageType.Audio) {

                    serviceScope.launch(Dispatchers.IO) {
                        handleFileChunk(message)
                    }
                    return
                }

                // Handle regular text messages
                serviceScope.launch {
                    listener?.onMessageReceived(
                        ReceivedMessage(
                            messageID = message.id,
                            senderID = message.senderPeerID ?: message.sender,
                            senderNickname = message.sender,
                            content = message.content,
                            timestamp = message.timestamp.time,
                            isPrivate = message.isPrivate
                        )
                    )
                }
            }
            
            override fun didUpdatePeerList(peers: List<String>) {
                // Notify listener about peer discoveries and disconnections
                serviceScope.launch {
                    try {
                        val currentPeerInfos = peers.mapNotNull { peerID ->
                            internalService.getPeerInfo(peerID)
                        }

                        currentPeerInfos.forEach { internalPeer ->
                            val peerInfo = PeerInfo(
                                id = internalPeer.id,
                                nickname = internalPeer.nickname,
                                isConnected = internalPeer.isConnected,
                                isDirectConnection = internalPeer.isDirectConnection,
                                isVerified = internalPeer.isVerifiedNickname,
                                lastSeen = internalPeer.lastSeen
                            )

                            if (internalPeer.isConnected) {
                                listener?.onPeerDiscovered(peerInfo)
                            } else {
                                listener?.onPeerDisconnected(peerInfo.id)
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error processing peer list update: ${e.message}", e)
                    }
                }
            }
            
            override fun didReceiveChannelLeave(channel: String, fromPeer: String) {
                // Not exposed in public API
            }
            
            override fun didReceiveDeliveryAck(messageID: String, recipientPeerID: String) {
                serviceScope.launch {
                    listener?.onDeliveryConfirmed(messageID, recipientPeerID)
                }
            }
            
            override fun didReceiveReadReceipt(messageID: String, recipientPeerID: String) {
                // Not exposed in public API
            }
            
            override fun didReceiveVerifyChallenge(peerID: String, payload: ByteArray, timestampMs: Long) {
                // Not exposed in public API
            }
            
            override fun didReceiveVerifyResponse(peerID: String, payload: ByteArray, timestampMs: Long) {
                // Not exposed in public API
            }
            
            override fun decryptChannelMessage(encryptedContent: ByteArray, channel: String): String? {
                // Not exposed in public API
                return null
            }
            
            override fun getNickname(): String? {
                return nickname
            }
            
            override fun isFavorite(peerID: String): Boolean {
                return favoritePeers.contains(peerID)
            }
        }
    }
    
    private suspend fun handleFileChunk(message: BitchatMessage) {
        try {
            // Decode file packet from message content
            val contentBytes = message.content.toByteArray(Charsets.ISO_8859_1)
            val filePacket = BitchatFilePacket.decode(contentBytes) ?: run {
                Log.e(TAG, "Failed to decode file packet")
                return
            }

            val senderID = message.senderPeerID ?: message.sender
            val transferID = "${senderID}_${filePacket.fileName}_${filePacket.fileSize}"

            // Prepare completed file outside synchronized block
            val completedFile: ReceivedFile? = synchronized(activeTransfers) {
                var transfer = activeTransfers[transferID]

                if (transfer == null) {
                    // New transfer
                    transfer = FileTransfer(
                        senderID = senderID,
                        senderNickname = message.sender,
                        fileName = filePacket.fileName,
                        fileSize = filePacket.fileSize,
                        mimeType = filePacket.mimeType,
                        isPrivate = message.isPrivate
                    )
                    activeTransfers[transferID] = transfer
                    Log.d(TAG, "📦 New file transfer: ${filePacket.fileName} (${filePacket.fileSize} bytes)")
                }

                // Add chunk
                transfer.chunks.add(filePacket.content)
                transfer.receivedBytes += filePacket.content.size

                Log.d(TAG, "📊 Progress: ${transfer.receivedBytes}/${transfer.fileSize} bytes (${transfer.chunks.size} chunks)")

                // Check if complete
                if (transfer.receivedBytes >= transfer.fileSize) {
                    Log.i(TAG, "✅ File transfer complete: ${transfer.fileName}")

                    // Assemble all chunks
                    val completeData = ByteArray(transfer.receivedBytes)
                    var offset = 0
                    transfer.chunks.forEach { chunk ->
                        chunk.copyInto(completeData, offset)
                        offset += chunk.size
                    }

                    // Remove from active transfers
                    activeTransfers.remove(transferID)

                    // Return completed file
                    ReceivedFile(
                        transferID = transferID,
                        senderID = transfer.senderID,
                        senderNickname = transfer.senderNickname,
                        fileName = transfer.fileName,
                        mimeType = transfer.mimeType,
                        data = completeData,
                        timestamp = System.currentTimeMillis(),
                        isPrivate = transfer.isPrivate
                    )
                } else {
                    null
                }
            }

            // Notify listener outside synchronized block
            if (completedFile != null) {
                withContext(Dispatchers.Main) {
                    listener?.onFileReceived(completedFile)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error handling file chunk: ${e.message}", e)
        }
    }

    fun setListener(listener: MeshServiceListener?) {
        this.listener = listener
    }
    
    fun initialize(nickname: String): Boolean {
        return try {
            if (nickname.length > 15) {
                Log.w(TAG, "Nickname truncated to 15 characters")
            }
            this.nickname = nickname.take(15)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Initialization failed: ${e.message}", e)
            serviceScope.launch {
                listener?.onError("Initialization failed: ${e.message}", isFatal = true)
            }
            false
        }
    }
    
    fun startMesh(): Boolean {
        return try {
            if (!permissionManager.hasRequiredPermissions()) {
                Log.w(TAG, "Missing required Bluetooth permissions")
                serviceScope.launch {
                    listener?.onError("Missing Bluetooth permissions", isFatal = false)
                }
                return false
            }
            
            internalService.startServices()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start mesh: ${e.message}", e)
            serviceScope.launch {
                listener?.onError("Failed to start mesh: ${e.message}", isFatal = false)
            }
            false
        }
    }
    
    fun stopMesh() {
        try {
            internalService.stopServices()
            serviceScope.cancel()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping mesh: ${e.message}", e)
        }
    }
    
    fun sendPublicMessage(content: String): String {
        val messageID = UUID.randomUUID().toString()
        try {
            internalService.sendMessage(content)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send public message: ${e.message}", e)
            serviceScope.launch {
                listener?.onError("Failed to send message: ${e.message}", isFatal = false)
            }
        }
        return messageID
    }
    
    fun sendPrivateMessage(peerID: String, content: String): String {
        val messageID = UUID.randomUUID().toString()
        try {
            val peerInfo = internalService.getPeerInfo(peerID)
            val peerNickname = peerInfo?.nickname ?: "Unknown"
            internalService.sendPrivateMessage(content, peerID, peerNickname, messageID)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send private message: ${e.message}", e)
            serviceScope.launch {
                listener?.onError("Failed to send private message: ${e.message}", isFatal = false)
            }
        }
        return messageID
    }
    
    fun sendFile(peerID: String, file: MeshFile, onProgress: ((Int, Int) -> Unit)? = null): String {
        val transferID = UUID.randomUUID().toString()

        if (file.size > MAX_FILE_SIZE) {
            throw IllegalArgumentException("File exceeds 50MB limit")
        }

        serviceScope.launch(Dispatchers.IO) {
            try {
                val fileData = File(file.path).readBytes()
                val totalChunks = (fileData.size + CHUNK_SIZE - 1) / CHUNK_SIZE

                for (chunkIndex in 0 until totalChunks) {
                    val start = chunkIndex * CHUNK_SIZE
                    val end = minOf(start + CHUNK_SIZE, fileData.size)
                    val chunkData = fileData.copyOfRange(start, end)

                    val filePacket = BitchatFilePacket(
                        fileName = file.name,
                        fileSize = file.size,
                        mimeType = file.mimeType,
                        content = chunkData
                    )

                    internalService.sendFilePrivate(peerID, filePacket)

                    withContext(Dispatchers.Main) {
                        onProgress?.invoke(chunkIndex + 1, totalChunks)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send file: ${e.message}", e)
                withContext(Dispatchers.Main) {
                    listener?.onError("Failed to send file: ${e.message}", isFatal = false)
                }
            }
        }

        return transferID
    }

    fun sendFilePublic(file: MeshFile, onProgress: ((Int, Int) -> Unit)? = null): String {
        val transferID = UUID.randomUUID().toString()

        if (file.size > MAX_FILE_SIZE) {
            throw IllegalArgumentException("File exceeds 50MB limit")
        }

        serviceScope.launch(Dispatchers.IO) {
            try {
                val fileData = File(file.path).readBytes()
                val totalChunks = (fileData.size + CHUNK_SIZE - 1) / CHUNK_SIZE

                for (chunkIndex in 0 until totalChunks) {
                    val start = chunkIndex * CHUNK_SIZE
                    val end = minOf(start + CHUNK_SIZE, fileData.size)
                    val chunkData = fileData.copyOfRange(start, end)

                    val filePacket = BitchatFilePacket(
                        fileName = file.name,
                        fileSize = file.size,
                        mimeType = file.mimeType,
                        content = chunkData
                    )

                    internalService.sendFileBroadcast(filePacket)

                    withContext(Dispatchers.Main) {
                        onProgress?.invoke(chunkIndex + 1, totalChunks)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send public file: ${e.message}", e)
                withContext(Dispatchers.Main) {
                    listener?.onError("Failed to send public file: ${e.message}", isFatal = false)
                }
            }
        }

        return transferID
    }
    
    fun markPeerAsFavorite(peerID: String) {
        favoritePeers.add(peerID)
    }
    
    fun removePeerFromFavorites(peerID: String) {
        favoritePeers.remove(peerID)
    }

    fun getActivePeers(): List<PeerInfo> {
        return try {
            val peerNicknames = internalService.getPeerNicknames()
            peerNicknames.keys.mapNotNull { peerID ->
                internalService.getPeerInfo(peerID)?.let { internalPeer ->
                    PeerInfo(
                        id = internalPeer.id,
                        nickname = internalPeer.nickname,
                        isConnected = internalPeer.isConnected,
                        isDirectConnection = internalPeer.isDirectConnection,
                        isVerified = internalPeer.isVerifiedNickname,
                        lastSeen = internalPeer.lastSeen
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get active peers: ${e.message}", e)
            emptyList()
        }
    }
    
    fun getDebugInfo(): String {
        return try {
            val peers = getActivePeers()
            val connectedCount = peers.count { it.isConnected }
            buildString {
                appendLine("=== Mesh Service Debug ===")
                appendLine("My Peer ID: ${internalService.myPeerID}")
                appendLine("Nickname: ${nickname ?: "Not set"}")
                appendLine("Total Peers: ${peers.size}")
                appendLine("Connected Peers: $connectedCount")
                appendLine("Favorites: ${favoritePeers.size}")
                if (peers.isNotEmpty()) {
                    appendLine("\nActive Peers:")
                    peers.forEach { peer ->
                        val status = if (peer.isConnected) "CONNECTED" else "OFFLINE"
                        val connection = if (peer.isDirectConnection) "DIRECT" else "RELAY"
                        appendLine("  - ${peer.id} (${peer.nickname}) - $status/$connection")
                    }
                }
            }
        } catch (e: Exception) {
            "Error getting debug info: ${e.message}"
        }
    }
}
