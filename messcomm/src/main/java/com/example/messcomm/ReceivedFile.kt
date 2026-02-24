package com.example.messcomm

/**
 * Received file metadata.
 */
data class ReceivedFile(
    val transferID: String,              // Unique transfer ID
    val senderID: String,                // Sender peer ID
    val senderNickname: String,          // Sender display name
    val fileName: String,                // Original filename
    val mimeType: String,                // MIME type
    val data: ByteArray,                 // Complete file data
    val timestamp: Long,                 // Receive timestamp
    val isPrivate: Boolean = true        // Whether file was sent privately
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as ReceivedFile

        if (transferID != other.transferID) return false
        if (senderID != other.senderID) return false
        if (senderNickname != other.senderNickname) return false
        if (fileName != other.fileName) return false
        if (mimeType != other.mimeType) return false
        if (!data.contentEquals(other.data)) return false
        if (timestamp != other.timestamp) return false
        if (isPrivate != other.isPrivate) return false

        return true
    }

    override fun hashCode(): Int {
        var result = transferID.hashCode()
        result = 31 * result + senderID.hashCode()
        result = 31 * result + senderNickname.hashCode()
        result = 31 * result + fileName.hashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + data.contentHashCode()
        result = 31 * result + timestamp.hashCode()
        result = 31 * result + isPrivate.hashCode()
        return result
    }
}
