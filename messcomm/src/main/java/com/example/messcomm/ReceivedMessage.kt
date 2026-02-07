package com.example.messcomm

/**
 * Received message metadata.
 */
data class ReceivedMessage(
    val messageID: String,               // Unique message ID
    val senderID: String,                // Sender peer ID
    val senderNickname: String,          // Sender display name
    val content: String,                 // Message text
    val timestamp: Long,                 // Send timestamp
    val isPrivate: Boolean               // True if encrypted private message
)
