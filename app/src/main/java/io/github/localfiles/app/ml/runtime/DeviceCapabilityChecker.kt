package io.github.localfiles.app.ml.runtime

import android.app.ActivityManager
import android.content.Context
import android.os.Build

data class DeviceCapabilities(
    val apiLevel: Int,
    val totalRamBytes: Long,
    val isArm64: Boolean,
    val socModel: String,
    val meetsTier2Target: Boolean,
    val estimatedNpuLabel: String
)

object DeviceCapabilityChecker {
    private const val FIVE_POINT_FIVE_GIB = 5_905_580_032L

    fun inspect(context: Context): DeviceCapabilities {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val isArm64 = Build.SUPPORTED_64_BIT_ABIS.any { it == "arm64-v8a" }
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.ifBlank { Build.HARDWARE }
        } else {
            Build.HARDWARE
        }
        val npuHint = when {
            soc.contains("SM8", ignoreCase = true) || soc.contains("SM7", ignoreCase = true) ->
                "Qualcomm Hexagon HTP (LiteRT QNN)"
            soc.contains("Tensor", ignoreCase = true) || Build.MANUFACTURER.equals("Google", true) ->
                "Google Tensor TPU (LiteRT)"
            soc.contains("MT", ignoreCase = true) || soc.contains("Dimensity", ignoreCase = true) ->
                "MediaTek APU (LiteRT NeuroPilot)"
            else -> "ARM64 NEON / GPU Fallback"
        }

        return DeviceCapabilities(
            apiLevel = Build.VERSION.SDK_INT,
            totalRamBytes = memInfo.totalMem,
            isArm64 = isArm64,
            socModel = soc,
            meetsTier2Target = memInfo.totalMem >= FIVE_POINT_FIVE_GIB && isArm64 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
            estimatedNpuLabel = npuHint
        )
    }
}
