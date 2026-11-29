package io.github.localfiles.app.ml.worker

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager

class ThermalGuard(private val context: Context) {

    data class ThermalState(val shouldYield: Boolean, val label: String)

    fun check(): ThermalState {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val status = pm.currentThermalStatus
            if (status >= PowerManager.THERMAL_STATUS_MODERATE) {
                val label = when (status) {
                    PowerManager.THERMAL_STATUS_MODERATE -> "Moderate (Yielding)"
                    PowerManager.THERMAL_STATUS_SEVERE -> "Severe (Yielding)"
                    else -> "Hot (Yielding)"
                }
                return ThermalState(shouldYield = true, label = label)
            }
        }

        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenthsC = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        if (tenthsC > 395) {
            return ThermalState(shouldYield = true, label = "${tenthsC / 10.0}°C (Yielding)")
        }
        return ThermalState(shouldYield = false, label = if (tenthsC > 0) "${tenthsC / 10.0}°C Nominal" else "Nominal")
    }

    fun isCharging(): Boolean {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }
}
