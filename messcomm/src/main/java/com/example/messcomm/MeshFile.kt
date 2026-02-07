package com.example.messcomm

/**
 * File representation for transfers.
 */
data class MeshFile(
    val path: String,                    // Local file path
    val name: String,                    // Display filename
    val mimeType: String,                // MIME type
    val size: Long                       // Size in bytes
)
