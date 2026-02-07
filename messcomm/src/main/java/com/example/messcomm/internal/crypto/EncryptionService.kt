package com.example.messcomm.internal.crypto

import android.content.Context
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

class EncryptionService(private val context: Context) {

    companion object {
        private const val TAG = "EncryptionService"
        private const val REKEY_AGE_MS = 3_600_000L // 1 hour
        private const val REKEY_MESSAGE_COUNT = 1000
    }

    private val noiseService: NoiseEncryptionService by lazy { NoiseEncryptionService(context) }
    private val sessionMetadata = ConcurrentHashMap<String, SessionMetadata>()
    
    private data class SessionMetadata(
        val establishedAt: Long,
        var messageCount: Int
    )

    var delegate: EncryptionServiceDelegate? = null

    init {
        noiseService.onPeerAuthenticated = { peerID, fingerprint ->
            sessionMetadata[peerID] = SessionMetadata(
                establishedAt = System.currentTimeMillis(),
                messageCount = 0
            )
            delegate?.onSessionEstablished(peerID, fingerprint)
        }

        noiseService.onHandshakeRequired = { peerID ->
            delegate?.onHandshakeRequired(peerID)
        }
    }

    fun getCombinedPublicKeyData(): ByteArray {
        return noiseService.getStaticPublicKeyData()
    }

    fun getStaticPublicKey(): ByteArray {
        return noiseService.getStaticPublicKeyData()
    }

    fun getSigningPublicKey(): ByteArray {
        return noiseService.getSigningPublicKeyData()
    }

    fun signData(data: ByteArray): ByteArray? {
        return noiseService.signData(data)
    }

    fun verifyEd25519Signature(signature: ByteArray, data: ByteArray, publicKeyBytes: ByteArray): Boolean {
        return noiseService.verifySignature(signature, data, publicKeyBytes)
    }

    fun hasEstablishedSession(peerID: String): Boolean {
        return noiseService.hasEstablishedSession(peerID)
    }

    fun getPeerFingerprint(peerID: String): String? {
        return noiseService.getPeerFingerprint(peerID)
    }

    fun initiateHandshake(peerID: String): ByteArray? {
        return noiseService.initiateHandshake(peerID)
    }

    fun processHandshakeMessage(data: ByteArray, peerID: String): ByteArray? {
        return noiseService.processHandshakeMessage(data, peerID)
    }

    fun encrypt(data: ByteArray, peerID: String): ByteArray? {
        val encrypted = noiseService.encrypt(data, peerID)
        
        if (encrypted != null) {
            sessionMetadata[peerID]?.let { metadata ->
                metadata.messageCount++
                
                val age = System.currentTimeMillis() - metadata.establishedAt
                if (age > REKEY_AGE_MS || metadata.messageCount >= REKEY_MESSAGE_COUNT) {
                    delegate?.onRekeyRequired(peerID)
                }
            }
        } else {
            delegate?.onEncryptFailed(peerID)
        }
        
        return encrypted
    }

    fun decrypt(data: ByteArray, peerID: String): ByteArray? {
        val decrypted = noiseService.decrypt(data, peerID)
        
        if (decrypted != null) {
            sessionMetadata[peerID]?.let { metadata ->
                metadata.messageCount++
                
                val age = System.currentTimeMillis() - metadata.establishedAt
                if (age > REKEY_AGE_MS || metadata.messageCount >= REKEY_MESSAGE_COUNT) {
                    delegate?.onRekeyRequired(peerID)
                }
            }
        } else {
            delegate?.onDecryptFailed(peerID)
        }
        
        return decrypted
    }

    fun removePeer(peerID: String) {
        sessionMetadata.remove(peerID)
        noiseService.removePeer(peerID)
    }

    fun initiateRekey(peerID: String): ByteArray? {
        sessionMetadata.remove(peerID)
        return noiseService.initiateRekey(peerID)
    }

    fun getIdentityFingerprint(): String {
        return noiseService.getIdentityFingerprint()
    }

    fun clearPersistentIdentity() {
        sessionMetadata.clear()
        noiseService.clearPersistentIdentity()
    }

    fun getDebugInfo(): String {
        return buildString {
            appendLine("=== Encryption Service ===")
            appendLine("Active Sessions: ${sessionMetadata.size}")
            sessionMetadata.forEach { (peerID, metadata) ->
                val age = (System.currentTimeMillis() - metadata.establishedAt) / 1000
                appendLine("  - $peerID: ${metadata.messageCount} msgs, ${age}s old")
            }
        }
    }

    fun shutdown() {
        sessionMetadata.clear()
        noiseService.shutdown()
    }
}

interface EncryptionServiceDelegate {
    fun onSessionEstablished(peerID: String, fingerprint: String)
    fun onHandshakeRequired(peerID: String)
    fun onRekeyRequired(peerID: String)
    fun onEncryptFailed(peerID: String)
    fun onDecryptFailed(peerID: String)
}
