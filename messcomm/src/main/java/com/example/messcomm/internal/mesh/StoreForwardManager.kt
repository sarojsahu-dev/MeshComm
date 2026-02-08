package com.example.messcomm.internal.mesh

import android.util.Log
import com.example.messcomm.internal.protocol.BitchatPacket
import com.example.messcomm.internal.protocol.MessageType
import com.example.messcomm.internal.util.AppConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
@OptIn(ExperimentalStdlibApi::class)
class StoreForwardManager {
    
    companion object {
        private const val TAG = "StoreForwardManager"
    }
    
    private data class StoredMessage(
        val packet: BitchatPacket,
        val timestamp: Long,
        val messageID: String,
        val isForFavorite: Boolean
    )
    
    private val messageCache = Collections.synchronizedList(mutableListOf<StoredMessage>())
    private val favoriteMessageQueue = ConcurrentHashMap<String, MutableList<StoredMessage>>()
    private val deliveredMessages = Collections.synchronizedSet(mutableSetOf<String>())
    private val cachedMessagesSentToPeer = Collections.synchronizedSet(mutableSetOf<String>())
    
    var delegate: StoreForwardManagerDelegate? = null
    private val managerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    
    init {
        startPeriodicCleanup()
    }
    
    fun cacheMessage(packet: BitchatPacket, messageID: String) {
        if (packet.type == MessageType.NOISE_HANDSHAKE.value ||
            packet.type == MessageType.ANNOUNCE.value ||
            packet.type == MessageType.LEAVE.value) {
            return
        }
        
        val recipientPeerID = packet.recipientID?.toHexString()
        if (recipientPeerID.isNullOrEmpty()) return
        
        val isForFavorite = delegate?.isFavorite(recipientPeerID) ?: false
        
        val storedMessage = StoredMessage(
            packet = packet,
            timestamp = System.currentTimeMillis(),
            messageID = messageID,
            isForFavorite = isForFavorite
        )
        
        if (isForFavorite) {
            if (!favoriteMessageQueue.containsKey(recipientPeerID)) {
                favoriteMessageQueue[recipientPeerID] = mutableListOf()
            }
            favoriteMessageQueue[recipientPeerID]?.add(storedMessage)
            
            if (favoriteMessageQueue[recipientPeerID]?.size ?: 0 > AppConstants.StoreForward.MAX_CACHED_MESSAGES_FAVORITES) {
                favoriteMessageQueue[recipientPeerID]?.removeAt(0)
            }
        } else {
            messageCache.add(storedMessage)
            
            if (messageCache.size > AppConstants.StoreForward.MAX_CACHED_MESSAGES) {
                messageCache.removeAt(0)
            }
        }
    }
    
    fun sendCachedMessages(peerID: String) {
        if (cachedMessagesSentToPeer.contains(peerID)) {
            return
        }
        
        cachedMessagesSentToPeer.add(peerID)
        
        managerScope.launch {
            val messagesToSend = mutableListOf<StoredMessage>()
            
            favoriteMessageQueue[peerID]?.let { favoriteMessages ->
                val undeliveredFavorites = favoriteMessages.filter { !deliveredMessages.contains(it.messageID) }
                messagesToSend.addAll(undeliveredFavorites)
                favoriteMessageQueue.remove(peerID)
            }
            
            val recipientMessages = messageCache.filter { storedMessage ->
                !deliveredMessages.contains(storedMessage.messageID) &&
                storedMessage.packet.recipientID?.toHexString() == peerID
            }
            messagesToSend.addAll(recipientMessages)
            
            messagesToSend.sortBy { it.timestamp }
            
            val messageIDsToRemove = messagesToSend.map { it.messageID }
            deliveredMessages.addAll(messageIDsToRemove)
            
            messagesToSend.forEachIndexed { index, storedMessage ->
                delay(index * 10L)
                delegate?.sendPacket(storedMessage.packet)
            }
            
            messageCache.removeAll { messageIDsToRemove.contains(it.messageID) }
        }
    }
    
    fun shouldCacheForPeer(recipientPeerID: String): Boolean {
        val isOffline = !(delegate?.isPeerOnline(recipientPeerID) ?: false)
        val isRecipientFavorite = delegate?.isFavorite(recipientPeerID) ?: false
        return isOffline && isRecipientFavorite
    }
    
    fun markMessageAsDelivered(messageID: String) {
        deliveredMessages.add(messageID)
    }
    
    fun getCachedMessageCount(peerID: String): Int {
        val favoriteCount = favoriteMessageQueue[peerID]?.size ?: 0
        val regularCount = messageCache.count { storedMessage ->
            storedMessage.packet.recipientID?.toHexString() == peerID
        }
        return favoriteCount + regularCount
    }
    
    fun getDebugInfo(): String {
        return buildString {
            appendLine("=== Store-Forward Manager ===")
            appendLine("Regular Cache: ${messageCache.size}/${AppConstants.StoreForward.MAX_CACHED_MESSAGES}")
            appendLine("Favorite Queues: ${favoriteMessageQueue.size}")
            favoriteMessageQueue.forEach { (peerID, messages) ->
                appendLine("  - $peerID: ${messages.size} messages")
            }
            appendLine("Delivered Messages: ${deliveredMessages.size}")
        }
    }
    
    private fun startPeriodicCleanup() {
        managerScope.launch {
            while (isActive) {
                delay(AppConstants.StoreForward.CLEANUP_INTERVAL_MS)
                cleanupMessageCache()
                cleanupDeliveredMessages()
            }
        }
    }
    
    private fun cleanupMessageCache() {
        val cutoffTime = System.currentTimeMillis() - AppConstants.StoreForward.MESSAGE_CACHE_TIMEOUT_MS
        val sizeBefore = messageCache.size
        val removed = messageCache.removeAll { !it.isForFavorite && it.timestamp < cutoffTime }
        
        if (removed) {
            val removedCount = sizeBefore - messageCache.size
            Log.d(TAG, "Cleaned up $removedCount old cached messages")
        }
    }
    
    private fun cleanupDeliveredMessages() {
        if (deliveredMessages.size > 1000) {
            deliveredMessages.clear()
        }
        
        if (cachedMessagesSentToPeer.size > 200) {
            cachedMessagesSentToPeer.clear()
        }
    }
    
    fun clearAllCache() {
        messageCache.clear()
        favoriteMessageQueue.clear()
        deliveredMessages.clear()
        cachedMessagesSentToPeer.clear()
    }
    
    fun shutdown() {
        managerScope.cancel()
        clearAllCache()
    }
}

interface StoreForwardManagerDelegate {
    fun isFavorite(peerID: String): Boolean
    fun isPeerOnline(peerID: String): Boolean
    fun sendPacket(packet: BitchatPacket)
}
