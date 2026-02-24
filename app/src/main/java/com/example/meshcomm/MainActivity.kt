package com.example.meshcomm

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import coil.compose.AsyncImage
import com.example.messcomm.MeshFile
import com.example.messcomm.MeshService
import com.example.messcomm.MeshServiceListener
import com.example.messcomm.PeerInfo
import com.example.messcomm.ReceivedFile
import com.example.messcomm.ReceivedMessage
import com.example.meshcomm.ui.theme.MeshCommTheme
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

/**
 * MeshComm SDK Test Harness
 *
 * Purpose: Manual verification of MeshService SDK functionality
 * - BLE peer discovery (Android ↔ iOS)
 * - Public message broadcast
 * - Private message encryption
 * - File/image transfer
 * - Delivery ACKs
 *
 * This is NOT production code - this is a test verification app.
 */
class MainActivity : ComponentActivity() {

    companion object {
        private const val TAG = "MeshCommTestHarness"
        private const val PERMISSION_REQUEST_CODE = 100
    }

    // SDK instance (lazily initialized after permissions granted)
    private var meshService: MeshService? = null

    // UI State
    private val peers = mutableStateListOf<PeerInfo>()
    private val messages = mutableStateListOf<ChatMessage>()
    private var selectedPeer by mutableStateOf<PeerInfo?>(null)
    private var permissionsGranted by mutableStateOf(false)
    private var meshStarted by mutableStateOf(false)
    private var statusText by mutableStateOf("Ready")
    private var nickname by mutableStateOf("User${Random().nextInt(9999)}")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        Log.i(TAG, "=== MeshComm SDK Test Harness Started ===")

        setContent {
            MeshCommTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    TestHarnessUI()
                }
            }
        }

        // Check initial permissions
        checkPermissions()
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "=== Activity Destroyed - Stopping Mesh ===")
        meshService?.stopMesh()
    }

    // ============================================================
    // PERMISSION HANDLING
    // ============================================================

    private fun checkPermissions() {
        val requiredPermissions = getRequiredPermissions()
        val allGranted = requiredPermissions.all { permission ->
            ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        }

        permissionsGranted = allGranted
        Log.i(TAG, "Permissions check: ${if (allGranted) "ALL GRANTED" else "MISSING"}")

        if (!allGranted) {
            val missing = requiredPermissions.filter {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
            Log.w(TAG, "Missing permissions: ${missing.joinToString()}")
            statusText = "⚠️ Permissions required"
        }
    }

    /**
     * Verify runtime permissions and return list of missing permissions
     */
    private fun verifyRuntimePermissions(): List<String> {
        val requiredPermissions = getRequiredPermissions()
        return requiredPermissions.filter { permission ->
            ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED
        }
    }

    private fun getRequiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Android 13+ (API 33+)
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.READ_MEDIA_IMAGES
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Android 12 (API 31-32)
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.READ_EXTERNAL_STORAGE
            )
        } else {
            // Android 11 and below
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.READ_EXTERNAL_STORAGE
            )
        }
    }

    private fun requestPermissions() {
        val permissions = getRequiredPermissions()
        Log.i(TAG, "Requesting permissions: ${permissions.joinToString()}")
        ActivityCompat.requestPermissions(this, permissions, PERMISSION_REQUEST_CODE)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == PERMISSION_REQUEST_CODE) {
            // Log individual permission results
            permissions.forEachIndexed { index, permission ->
                val granted = grantResults.getOrNull(index) == PackageManager.PERMISSION_GRANTED
                Log.i(TAG, "Permission $permission: ${if (granted) "GRANTED" else "DENIED"}")
            }

            // Re-verify all permissions
            val missingPermissions = verifyRuntimePermissions()
            val allGranted = missingPermissions.isEmpty()
            permissionsGranted = allGranted

            if (allGranted) {
                Log.i(TAG, "✅ All permissions GRANTED")
                statusText = "Permissions granted! Initialize mesh."
            } else {
                Log.w(TAG, "❌ Some permissions DENIED: ${missingPermissions.joinToString()}")
                statusText = "⚠️ Permissions denied - cannot start mesh"
            }
        }
    }

    // ============================================================
    // MESH SERVICE INITIALIZATION
    // ============================================================

    private fun initializeMesh() {
        // Re-verify permissions before initializing
        val missingPermissions = verifyRuntimePermissions()
        if (missingPermissions.isNotEmpty()) {
            Log.w(TAG, "Cannot initialize - missing permissions: ${missingPermissions.joinToString()}")
            statusText = "⚠️ Grant permissions first"
            permissionsGranted = false
            return
        }

        if (meshService != null) {
            Log.w(TAG, "Mesh already initialized")
            return
        }

        try {
            Log.i(TAG, "🔧 Initializing MeshService with nickname: $nickname")

            meshService = MeshService(applicationContext).apply {
                setListener(meshServiceListener)

                val success = initialize(nickname)
                if (success) {
                    Log.i(TAG, "✅ MeshService initialized successfully")
                    statusText = "Mesh initialized. Ready to start."
                } else {
                    Log.e(TAG, "❌ MeshService initialization failed")
                    statusText = "⚠️ Initialization failed"
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "❌ SecurityException initializing mesh: ${e.message}", e)
            statusText = "⚠️ Permission denied: ${e.message}"
            permissionsGranted = false
        } catch (e: Exception) {
            Log.e(TAG, "❌ Exception initializing mesh: ${e.message}", e)
            statusText = "⚠️ Error: ${e.message}"
        }
    }

    private fun startMesh() {
        val service = meshService
        if (service == null) {
            Log.w(TAG, "Cannot start - mesh not initialized")
            statusText = "⚠️ Initialize mesh first"
            return
        }

        // Re-verify permissions before starting
        val missingPermissions = verifyRuntimePermissions()
        if (missingPermissions.isNotEmpty()) {
            Log.e(TAG, "❌ Missing permissions at runtime: ${missingPermissions.joinToString()}")
            statusText = "⚠️ Missing permissions: ${missingPermissions.joinToString()}"
            permissionsGranted = false
            return
        }

        try {
            Log.i(TAG, "🚀 Starting mesh network...")
            val success = service.startMesh()

            if (success) {
                meshStarted = true
                statusText = "✅ Mesh started - scanning for peers..."
                Log.i(TAG, "✅ Mesh network STARTED successfully")
            } else {
                statusText = "⚠️ Failed to start mesh"
                Log.e(TAG, "❌ Mesh start FAILED")
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "❌ SecurityException starting mesh: ${e.message}", e)
            statusText = "⚠️ Permission denied: ${e.message}"
            permissionsGranted = false
        } catch (e: Exception) {
            Log.e(TAG, "❌ Exception starting mesh: ${e.message}", e)
            statusText = "⚠️ Error: ${e.message}"
        }
    }

    private fun stopMesh() {
        try {
            Log.i(TAG, "🛑 Stopping mesh network...")
            meshService?.stopMesh()
            meshStarted = false
            peers.clear()
            statusText = "Mesh stopped"
            Log.i(TAG, "✅ Mesh network STOPPED")
        } catch (e: Exception) {
            Log.e(TAG, "❌ Exception stopping mesh: ${e.message}", e)
        }
    }

    // ============================================================
    // SDK CALLBACKS (MeshServiceListener)
    // ============================================================

    private val meshServiceListener = object : MeshServiceListener {

        override fun onPeerDiscovered(peer: PeerInfo) {
            Log.i(TAG, "👤 PEER DISCOVERED: ${peer.nickname} (ID: ${peer.id})")

            // Add to peer list if not already present
            if (peers.none { it.id == peer.id }) {
                peers.add(peer)
                Log.d(TAG, "   Added to peer list. Total peers: ${peers.size}")
            }

            statusText = "✅ ${peers.size} peer(s) connected"
        }

        override fun onPeerDisconnected(peerID: String) {
            Log.i(TAG, "👋 PEER DISCONNECTED: $peerID")

            peers.removeAll { it.id == peerID }

            // Deselect if selected peer disconnected
            if (selectedPeer?.id == peerID) {
                selectedPeer = null
            }

            statusText = "⚠️ Peer disconnected. ${peers.size} remaining"
        }

        override fun onMessageReceived(message: ReceivedMessage) {
            val msgType = if (message.isPrivate) "PRIVATE" else "PUBLIC"
            Log.i(TAG, "💬 $msgType MESSAGE from ${message.senderNickname}: ${message.content}")

            val chatMsg = ChatMessage(
                id = message.messageID,
                senderNickname = message.senderNickname,
                content = message.content,
                isPrivate = message.isPrivate,
                timestamp = message.timestamp,
                isOutgoing = false
            )

            messages.add(chatMsg)
            Log.d(TAG, "   Message added to chat. Total messages: ${messages.size}")
        }

        override fun onFileReceived(file: ReceivedFile) {
            val fileType = if (file.isPrivate) "PRIVATE" else "PUBLIC"
            Log.i(TAG, "📎 $fileType FILE RECEIVED from ${file.senderNickname}: ${file.fileName} (${file.data.size} bytes)")

            try {
                // Save file to cache directory
                val cacheFile = File(cacheDir, "received_${System.currentTimeMillis()}_${file.fileName}")
                cacheFile.writeBytes(file.data)

                val chatMsg = ChatMessage(
                    id = UUID.randomUUID().toString(),
                    senderNickname = file.senderNickname,
                    content = "[Image: ${file.fileName}]",
                    isPrivate = file.isPrivate,
                    timestamp = System.currentTimeMillis(),
                    isOutgoing = false,
                    imageUri = Uri.fromFile(cacheFile).toString()
                )

                messages.add(chatMsg)
                Log.d(TAG, "   File saved and added to chat: ${cacheFile.absolutePath}")
            } catch (e: Exception) {
                Log.e(TAG, "❌ Error saving received file: ${e.message}", e)
            }
        }

        override fun onDeliveryConfirmed(messageID: String, peerID: String) {
            Log.i(TAG, "✅ DELIVERY ACK: Message $messageID delivered to $peerID")

            // Find and update message status
            val index = messages.indexOfFirst { it.id == messageID }
            if (index >= 0) {
                val msg = messages[index]
                messages[index] = msg.copy(delivered = true)
                Log.d(TAG, "   Updated message delivery status in UI")
            }
        }

        override fun onError(error: String, isFatal: Boolean) {
            val severity = if (isFatal) "FATAL" else "ERROR"
            Log.e(TAG, "❌ SDK $severity: $error")

            statusText = "⚠️ Error: $error"

            if (isFatal) {
                meshStarted = false
            }
        }
    }

    // ============================================================
    // MESSAGE SENDING
    // ============================================================

    private fun sendPublicMessage(text: String) {
        if (text.isBlank()) return

        val service = meshService ?: run {
            Log.w(TAG, "Cannot send - mesh not initialized")
            return
        }

        try {
            Log.i(TAG, "📤 Sending PUBLIC message: $text")
            val messageID = service.sendPublicMessage(text)

            val chatMsg = ChatMessage(
                id = messageID,
                senderNickname = nickname,
                content = text,
                isPrivate = false,
                timestamp = System.currentTimeMillis(),
                isOutgoing = true
            )

            messages.add(chatMsg)
            Log.i(TAG, "✅ Public message sent (ID: $messageID)")
        } catch (e: Exception) {
            Log.e(TAG, "❌ Failed to send public message: ${e.message}", e)
        }
    }

    private fun sendPrivateMessage(text: String) {
        if (text.isBlank()) return

        val peer = selectedPeer ?: run {
            Log.w(TAG, "Cannot send private message - no peer selected")
            statusText = "⚠️ Select a peer first"
            return
        }

        val service = meshService ?: run {
            Log.w(TAG, "Cannot send - mesh not initialized")
            return
        }

        try {
            Log.i(TAG, "📤 Sending PRIVATE message to ${peer.nickname}: $text")
            val messageID = service.sendPrivateMessage(peer.id, text)

            val chatMsg = ChatMessage(
                id = messageID,
                senderNickname = nickname,
                content = text,
                isPrivate = true,
                timestamp = System.currentTimeMillis(),
                isOutgoing = true,
                recipientName = peer.nickname
            )

            messages.add(chatMsg)
            Log.i(TAG, "✅ Private message sent (ID: $messageID)")
        } catch (e: Exception) {
            Log.e(TAG, "❌ Failed to send private message: ${e.message}", e)
        }
    }

    private fun sendImage(uri: Uri) {
        val peer = selectedPeer ?: run {
            Log.w(TAG, "Cannot send image - no peer selected")
            statusText = "⚠️ Select a peer first"
            return
        }

        val service = meshService ?: run {
            Log.w(TAG, "Cannot send - mesh not initialized")
            return
        }

        try {
            // Read file from URI
            val inputStream = contentResolver.openInputStream(uri) ?: run {
                Log.e(TAG, "❌ Cannot read file from URI")
                return
            }

            val fileBytes = inputStream.readBytes()
            inputStream.close()

            // Get filename from URI
            val fileName = uri.lastPathSegment ?: "image_${System.currentTimeMillis()}.jpg"

            // Get MIME type
            val mimeType = contentResolver.getType(uri) ?: "image/jpeg"

            // Create temporary file
            val tempFile = File(cacheDir, fileName)
            tempFile.writeBytes(fileBytes)

            val meshFile = MeshFile(
                path = tempFile.absolutePath,
                name = fileName,
                size = fileBytes.size.toLong(),
                mimeType = mimeType
            )

            Log.i(TAG, "📤 Sending IMAGE to ${peer.nickname}: $fileName (${fileBytes.size} bytes)")

            // Track progress
            var progressText = ""
            val transferID = service.sendFile(peer.id, meshFile) { sent, total ->
                progressText = "Sending: $sent/$total chunks"
                statusText = progressText
                Log.d(TAG, "   Progress: $sent/$total chunks")
            }

            // Add to chat immediately
            val chatMsg = ChatMessage(
                id = transferID,
                senderNickname = nickname,
                content = "[Image: $fileName]",
                isPrivate = true,
                timestamp = System.currentTimeMillis(),
                isOutgoing = true,
                recipientName = peer.nickname,
                imageUri = uri.toString()
            )

            messages.add(chatMsg)
            Log.i(TAG, "✅ Image transfer initiated (ID: $transferID)")
            statusText = "✅ Image sent"

        } catch (e: Exception) {
            Log.e(TAG, "❌ Failed to send image: ${e.message}", e)
            statusText = "⚠️ Image send failed"
        }
    }

    private fun sendImagePublic(uri: Uri) {
        val service = meshService ?: run {
            Log.w(TAG, "Cannot send - mesh not initialized")
            return
        }

        try {
            // Read file from URI
            val inputStream = contentResolver.openInputStream(uri) ?: run {
                Log.e(TAG, "❌ Cannot read file from URI")
                return
            }

            val fileBytes = inputStream.readBytes()
            inputStream.close()

            // Get filename from URI
            val fileName = uri.lastPathSegment ?: "image_${System.currentTimeMillis()}.jpg"

            // Get MIME type
            val mimeType = contentResolver.getType(uri) ?: "image/jpeg"

            // Create temporary file
            val tempFile = File(cacheDir, fileName)
            tempFile.writeBytes(fileBytes)

            val meshFile = MeshFile(
                path = tempFile.absolutePath,
                name = fileName,
                size = fileBytes.size.toLong(),
                mimeType = mimeType
            )

            Log.i(TAG, "📤 Broadcasting IMAGE publicly: $fileName (${fileBytes.size} bytes)")

            // Track progress
            val transferID = service.sendFilePublic(meshFile) { sent, total ->
                statusText = "Broadcasting: $sent/$total chunks"
                Log.d(TAG, "   Progress: $sent/$total chunks")
            }

            // Add to chat immediately
            val chatMsg = ChatMessage(
                id = transferID,
                senderNickname = nickname,
                content = "[Image: $fileName]",
                isPrivate = false,
                timestamp = System.currentTimeMillis(),
                isOutgoing = true,
                imageUri = uri.toString()
            )

            messages.add(chatMsg)
            Log.i(TAG, "✅ Public image broadcast initiated (ID: $transferID)")
            statusText = "✅ Image broadcast to all"

        } catch (e: Exception) {
            Log.e(TAG, "❌ Failed to broadcast image: ${e.message}", e)
            statusText = "⚠️ Image broadcast failed"
        }
    }

    // ============================================================
    // COMPOSE UI
    // ============================================================

    @Composable
    fun TestHarnessUI() {
        var messageInput by remember { mutableStateOf("") }
        val listState = rememberLazyListState()
        val coroutineScope = rememberCoroutineScope()

        // Image picker launcher for private messages
        val imagePickerPrivate = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.GetContent()
        ) { uri: Uri? ->
            uri?.let { sendImage(it) }
        }

        // Image picker launcher for public broadcast
        val imagePickerPublic = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.GetContent()
        ) { uri: Uri? ->
            uri?.let { sendImagePublic(it) }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp)
        ) {
            // Header
            Text(
                text = "MeshComm SDK Test Harness",
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(bottom = 8.dp)
            )

            Text(
                text = "Nickname: $nickname",
                fontSize = 14.sp,
                color = Color.Gray,
                modifier = Modifier.padding(bottom = 4.dp)
            )

            // Status
            Text(
                text = statusText,
                fontSize = 12.sp,
                color = if (statusText.contains("✅")) Color.Green else Color.Gray,
                modifier = Modifier.padding(bottom = 16.dp)
            )

            // Permission & Control Buttons
            if (!permissionsGranted) {
                Button(
                    onClick = { requestPermissions() },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Grant Bluetooth Permissions")
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { initializeMesh() },
                        enabled = meshService == null,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Initialize")
                    }

                    Button(
                        onClick = { if (meshStarted) stopMesh() else startMesh() },
                        enabled = meshService != null,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (meshStarted) "Stop Mesh" else "Start Mesh")
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Peers Section
            Text(
                text = "Discovered Peers (${peers.size})",
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(bottom = 8.dp)
            )

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(120.dp)
                    .border(1.dp, Color.Gray, RoundedCornerShape(4.dp))
                    .padding(8.dp)
            ) {
                items(peers) { peer ->
                    PeerItem(
                        peer = peer,
                        isSelected = peer.id == selectedPeer?.id,
                        onClick = {
                            selectedPeer = if (selectedPeer?.id == peer.id) null else peer
                            Log.d(TAG, "Peer ${if (selectedPeer == null) "deselected" else "selected"}: ${peer.nickname}")
                        }
                    )
                }

                if (peers.isEmpty()) {
                    item {
                        Text(
                            text = "No peers discovered yet...",
                            fontSize = 12.sp,
                            color = Color.Gray
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Messages Section
            Text(
                text = "Messages (${messages.size})",
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(bottom = 8.dp)
            )

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .border(1.dp, Color.Gray, RoundedCornerShape(4.dp))
                    .padding(8.dp)
            ) {
                items(messages) { msg ->
                    MessageItem(msg)
                }

                if (messages.isEmpty()) {
                    item {
                        Text(
                            text = "No messages yet...",
                            fontSize = 12.sp,
                            color = Color.Gray
                        )
                    }
                }
            }

            // Auto-scroll to bottom when new message arrives
            LaunchedEffect(messages.size) {
                if (messages.isNotEmpty()) {
                    coroutineScope.launch {
                        listState.animateScrollToItem(messages.size - 1)
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Input Section
            Column {
                // Image Buttons Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // Private Image Button
                    Button(
                        onClick = {
                            imagePickerPrivate.launch("image/*")
                        },
                        enabled = meshStarted && selectedPeer != null,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF4CAF50)
                        )
                    ) {
                        Text("📷 Private Image", fontSize = 12.sp)
                    }

                    // Public Broadcast Image Button
                    Button(
                        onClick = {
                            imagePickerPublic.launch("image/*")
                        },
                        enabled = meshStarted,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF2196F3)
                        )
                    ) {
                        Text("📸 Broadcast Image", fontSize = 12.sp)
                    }
                }

                // Helper text when buttons are disabled
                if (!meshStarted || selectedPeer == null) {
                    Text(
                        text = when {
                            !meshStarted -> "⚠️ Start mesh to enable image sharing"
                            selectedPeer == null -> "⚠️ Select a peer for private images"
                            else -> ""
                        },
                        fontSize = 11.sp,
                        color = Color.Gray,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Text Input
                TextField(
                    value = messageInput,
                    onValueChange = { messageInput = it },
                    placeholder = { Text("Type a message...") },
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(8.dp))

                // Message Send Buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            sendPublicMessage(messageInput)
                            messageInput = ""
                        },
                        enabled = meshStarted && messageInput.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("📢 Public")
                    }

                    Button(
                        onClick = {
                            sendPrivateMessage(messageInput)
                            messageInput = ""
                        },
                        enabled = meshStarted && selectedPeer != null && messageInput.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("🔒 Private")
                    }
                }
            }
        }
    }

    @Composable
    fun PeerItem(peer: PeerInfo, isSelected: Boolean, onClick: () -> Unit) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .background(
                    if (isSelected) Color(0xFF90EE90) else Color.Transparent,
                    RoundedCornerShape(4.dp)
                )
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (peer.isConnected) "🟢" else "🔴",
                fontSize = 16.sp,
                modifier = Modifier.padding(end = 8.dp)
            )

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = peer.nickname,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
                Text(
                    text = peer.id.take(8) + "...",
                    fontSize = 10.sp,
                    color = Color.Gray
                )
            }

            if (isSelected) {
                Text(
                    text = "✓",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF006400)
                )
            }
        }
    }

    @Composable
    fun MessageItem(msg: ChatMessage) {
        val bgColor = when {
            msg.isOutgoing -> Color(0xFFDCF8C6) // Light green (sent)
            msg.isPrivate -> Color(0xFFE3F2FD) // Light blue (private received)
            else -> Color(0xFFF5F5F5) // Light gray (public received)
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .background(bgColor, RoundedCornerShape(8.dp))
                .padding(8.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = msg.senderNickname + if (msg.recipientName != null) " → ${msg.recipientName}" else "",
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp
                )

                Text(
                    text = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(msg.timestamp)),
                    fontSize = 10.sp,
                    color = Color.Gray
                )
            }

            // Content
            Text(
                text = msg.content,
                fontSize = 14.sp,
                modifier = Modifier.padding(vertical = 4.dp)
            )

            // Image (if present)
            msg.imageUri?.let { uri ->
                Spacer(modifier = Modifier.height(4.dp))
                AsyncImage(
                    model = uri,
                    contentDescription = "Sent/Received Image",
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp),
                    contentScale = ContentScale.Crop
                )
            }

            // Footer
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = if (msg.isPrivate) "🔒 Private" else "📢 Public",
                    fontSize = 10.sp,
                    color = Color.Gray
                )

                if (msg.isOutgoing) {
                    Text(
                        text = if (msg.delivered) "✅ Delivered" else "⏳ Sending...",
                        fontSize = 10.sp,
                        color = if (msg.delivered) Color.Green else Color.Gray
                    )
                }
            }
        }
    }
}

// ============================================================
// DATA MODELS (UI Only)
// ============================================================

/**
 * Simple chat message representation for UI display.
 * NOT part of SDK - test harness only.
 */
data class ChatMessage(
    val id: String,
    val senderNickname: String,
    val content: String,
    val isPrivate: Boolean,
    val timestamp: Long,
    val isOutgoing: Boolean,
    val recipientName: String? = null,
    val delivered: Boolean = false,
    val imageUri: String? = null
)
