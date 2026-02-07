package com.example.messcomm.internal.mesh

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.util.Log
import com.example.messcomm.internal.model.RoutedPacket
import com.example.messcomm.internal.protocol.BitchatPacket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class BluetoothConnectionManager(
    private val context: Context,
    private val myPeerID: String,
    private val fragmentManager: FragmentManager
) : PowerManagerDelegate {

    companion object {
        private const val TAG = "BluetoothConnectionManager"
        private const val MAX_CONNECTIONS = 8
    }

    private val bluetoothManager: BluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager.adapter

    private val connectionScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val permissionManager = BluetoothPermissionManager(context)
    private val powerManager = PowerManager(context.applicationContext)
    private val connectionTracker = BluetoothConnectionTracker(connectionScope, powerManager)
    private val packetBroadcaster = BluetoothPacketBroadcaster(connectionScope, connectionTracker, fragmentManager, myPeerID)

    private val componentDelegate = object : BluetoothConnectionManagerDelegate {
        override fun onPacketReceived(packet: BitchatPacket, peerID: String, device: BluetoothDevice?) {
            if (peerID == myPeerID) return
            
            device?.let { bluetoothDevice ->
                val currentRSSI = connectionTracker.getBestRSSI(bluetoothDevice.address)
                if (currentRSSI != null) {
                    delegate?.onRSSIUpdated(bluetoothDevice.address, currentRSSI)
                }
            }
            
            delegate?.onPacketReceived(packet, peerID, device)
        }

        override fun onDeviceConnected(device: BluetoothDevice) {
            enforceConnectionLimit()
            delegate?.onDeviceConnected(device)
        }

        override fun onDeviceDisconnected(device: BluetoothDevice) {
            delegate?.onDeviceDisconnected(device)
        }

        override fun onRSSIUpdated(deviceAddress: String, rssi: Int) {
            delegate?.onRSSIUpdated(deviceAddress, rssi)
        }
    }

    private val serverManager = BluetoothGattServerManager(
        context, connectionScope, connectionTracker, permissionManager, powerManager, componentDelegate, myPeerID
    )
    
    private val clientManager = BluetoothGattClientManager(
        context, connectionScope, connectionTracker, permissionManager, powerManager, componentDelegate
    )

    private var isActive = false
    var delegate: BluetoothConnectionManagerDelegate? = null
    val addressPeerMap get() = connectionTracker.addressPeerMap

    init {
        powerManager.delegate = this
    }

    private fun enforceConnectionLimit() {
        if (!isActive) return

        val connectedDevices = connectionTracker.getConnectedDevices()
        if (connectedDevices.size > MAX_CONNECTIONS) {
            val toEvict = connectedDevices.values
                .sortedBy { it.rssi }
                .take(connectedDevices.size - MAX_CONNECTIONS)

            toEvict.forEach { conn ->
                Log.d(TAG, "Evicting connection ${conn.device.address} to enforce limit")
                if (conn.isClient) {
                    conn.gatt?.disconnect()
                } else {
                    serverManager.disconnectDevice(conn.device)
                }
            }
        }
    }

    fun startServices(): Boolean {
        Log.i(TAG, "Starting Bluetooth services")

        if (!permissionManager.hasBluetoothPermissions()) {
            Log.e(TAG, "Missing Bluetooth permissions")
            return false
        }

        if (bluetoothAdapter?.isEnabled != true) {
            Log.e(TAG, "Bluetooth is not enabled")
            return false
        }

        try {
            isActive = true

            connectionScope.launch {
                connectionTracker.start()
                powerManager.start()

                if (!serverManager.start()) {
                    Log.e(TAG, "Failed to start server manager")
                    this@BluetoothConnectionManager.isActive = false
                    return@launch
                }

                if (!clientManager.start()) {
                    Log.e(TAG, "Failed to start client manager")
                    this@BluetoothConnectionManager.isActive = false
                    return@launch
                }

                Log.i(TAG, "Bluetooth services started successfully")
            }

            return true

        } catch (e: Exception) {
            Log.e(TAG, "Failed to start Bluetooth services: ${e.message}")
            isActive = false
            return false
        }
    }

    fun stopServices() {
        Log.i(TAG, "Stopping Bluetooth services")
        isActive = false

        connectionScope.launch {
            clientManager.stop()
            serverManager.stop()
            powerManager.stop()
            connectionTracker.stop()
            connectionScope.cancel()
            Log.i(TAG, "All Bluetooth services stopped")
        }
    }

    fun isReusable(): Boolean {
        return connectionScope.isActive
    }

    fun broadcastPacket(routed: RoutedPacket) {
        if (!isActive) return
        packetBroadcaster.broadcastPacket(
            routed,
            serverManager.getGattServer(),
            serverManager.getCharacteristic()
        )
    }

    fun sendToPeer(peerID: String, routed: RoutedPacket): Boolean {
        if (!isActive) return false
        return packetBroadcaster.sendToPeer(
            peerID,
            routed,
            serverManager.getGattServer(),
            serverManager.getCharacteristic()
        )
    }

    fun sendPacketToPeer(peerID: String, packet: BitchatPacket): Boolean {
        if (!isActive) return false
        return packetBroadcaster.sendPacketToPeer(
            RoutedPacket(packet),
            peerID,
            serverManager.getGattServer(),
            serverManager.getCharacteristic()
        )
    }

    fun cancelTransfer(transferId: String): Boolean {
        return packetBroadcaster.cancelTransfer(transferId)
    }

    fun setNicknameResolver(resolver: (String) -> String?) {
        packetBroadcaster.setNicknameResolver(resolver)
    }

    fun getConnectedDeviceCount(): Int = connectionTracker.getConnectedDeviceCount()

    fun connectToAddress(address: String): Boolean = clientManager.connectToAddress(address)

    fun disconnectDevice(address: String) {
        connectionTracker.disconnectDevice(address)
    }

    fun getDebugInfo(): String {
        return buildString {
            appendLine("=== Bluetooth Connection Manager ===")
            appendLine("Active: $isActive")
            appendLine("Bluetooth Enabled: ${bluetoothAdapter?.isEnabled}")
            appendLine("Has Permissions: ${permissionManager.hasBluetoothPermissions()}")
            appendLine("GATT Server Active: ${serverManager.getGattServer() != null}")
            appendLine()
            appendLine(powerManager.getPowerInfo())
            appendLine()
            appendLine(connectionTracker.getDebugInfo())
        }
    }

    override fun onPowerModeChanged(newMode: PowerManager.PowerMode) {
        Log.i(TAG, "Power mode changed to: $newMode")
        connectionScope.launch {
            serverManager.restartAdvertising()
            clientManager.restartScanning()
            enforceConnectionLimit()
        }
    }

    override fun onScanStateChanged(shouldScan: Boolean) {
        clientManager.onScanStateChanged(shouldScan)
    }
}

interface BluetoothConnectionManagerDelegate {
    fun onPacketReceived(packet: BitchatPacket, peerID: String, device: BluetoothDevice?)
    fun onDeviceConnected(device: BluetoothDevice)
    fun onDeviceDisconnected(device: BluetoothDevice)
    fun onRSSIUpdated(deviceAddress: String, rssi: Int)
}