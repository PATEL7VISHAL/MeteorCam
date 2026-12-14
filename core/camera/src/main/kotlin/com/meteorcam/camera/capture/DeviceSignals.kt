package com.meteorcam.camera.capture

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.os.BatteryManager
import android.os.PowerManager
import android.view.Display
import android.hardware.display.DisplayManager
import android.view.Surface

internal fun deviceRotation(context: Context): Int {
    val manager = context.getSystemService(DisplayManager::class.java) ?: return Surface.ROTATION_0
    return manager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
}

internal fun thermalLabel(context: Context): String? {
    val power = context.getSystemService(PowerManager::class.java) ?: return null
    return when (power.currentThermalStatus) {
        PowerManager.THERMAL_STATUS_NONE -> "none"
        PowerManager.THERMAL_STATUS_LIGHT -> "light"
        PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
        PowerManager.THERMAL_STATUS_SEVERE -> "severe"
        PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
        else -> "unknown(${power.currentThermalStatus})"
    }
}

internal fun batteryPercent(context: Context): Int? {
    val battery = context.getSystemService(BatteryManager::class.java) ?: return null
    val value = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    return value.takeIf { it in 0..100 }
}

internal fun readSensorTemperature(chars: CameraCharacteristics, result: CaptureResult): String? {
    val key = chars.availableCaptureResultKeys.firstOrNull { candidate ->
        val name = candidate.name.lowercase()
        "temperature" in name && "color" !in name
    } ?: return null
    return try {
        @Suppress("UNCHECKED_CAST")
        val value = result.get(key as CaptureResult.Key<Any>)
        if (value == null) "${key.name} present but null" else "${key.name}=$value"
    } catch (error: RuntimeException) {
        "${key.name} could not be read (${error.message})"
    }
}
