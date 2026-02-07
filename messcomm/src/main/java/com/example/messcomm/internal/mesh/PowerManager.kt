package com.example.messcomm.internal.mesh

import com.example.messcomm.internal.util.AppConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class PowerManager {
    
    companion object {
        private const val TAG = "PowerManager"
    }
    
    enum class PowerMode {
        NORMAL,
        POWER_SAVE,
        ULTRA_LOW
    }
    
    private var currentMode = PowerMode.NORMAL
    private val powerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var dutyCycleJob: Job? = null
    
    var delegate: PowerManagerDelegate? = null
    
    fun start() {
        startDutyCycle()
    }
    
    fun stop() {
        stopDutyCycle()
        powerScope.cancel()
    }
    
    fun setPowerMode(mode: PowerMode) {
        if (mode != currentMode) {
            currentMode = mode
            delegate?.onPowerModeChanged(currentMode)
            startDutyCycle()
        }
    }
    
    fun getCurrentMode(): PowerMode = currentMode
    
    fun getMaxConnections(): Int {
        return when (currentMode) {
            PowerMode.NORMAL -> AppConstants.Power.MAX_CONNECTIONS_NORMAL
            PowerMode.POWER_SAVE -> AppConstants.Power.MAX_CONNECTIONS_POWER_SAVE
            PowerMode.ULTRA_LOW -> AppConstants.Power.MAX_CONNECTIONS_ULTRA_LOW
        }
    }
    
    private fun startDutyCycle() {
        stopDutyCycle()
        
        val (onDuration, offDuration) = when (currentMode) {
            PowerMode.NORMAL -> AppConstants.Power.SCAN_ON_DURATION_NORMAL_MS to AppConstants.Power.SCAN_OFF_DURATION_NORMAL_MS
            PowerMode.POWER_SAVE -> AppConstants.Power.SCAN_ON_DURATION_POWER_SAVE_MS to AppConstants.Power.SCAN_OFF_DURATION_POWER_SAVE_MS
            PowerMode.ULTRA_LOW -> AppConstants.Power.SCAN_ON_DURATION_ULTRA_LOW_MS to AppConstants.Power.SCAN_OFF_DURATION_ULTRA_LOW_MS
        }
        
        dutyCycleJob = powerScope.launch {
            while (isActive) {
                delegate?.onScanStateChanged(true)
                delay(onDuration)
                
                if (isActive) {
                    delegate?.onScanStateChanged(false)
                    delay(offDuration)
                }
            }
        }
    }
    
    private fun stopDutyCycle() {
        dutyCycleJob?.cancel()
        dutyCycleJob = null
    }
    
    fun getDebugInfo(): String {
        return buildString {
            appendLine("=== Power Manager ===")
            appendLine("Current Mode: $currentMode")
            appendLine("Max Connections: ${getMaxConnections()}")
        }
    }
}

interface PowerManagerDelegate {
    fun onPowerModeChanged(newMode: PowerManager.PowerMode)
    fun onScanStateChanged(shouldScan: Boolean)
}
