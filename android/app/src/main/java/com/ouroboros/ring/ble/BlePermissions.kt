package com.ouroboros.ring.ble

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.compose.ui.platform.LocalContext

/**
 * Runtime permissions needed for BLE scan + GATT connect.
 *
 * Split is SDK-dependent:
 *   Android 12+ (S, API 31+): BLUETOOTH_SCAN + BLUETOOTH_CONNECT
 *   Android 6-11 (M..R, 23-30): ACCESS_FINE_LOCATION (legacy BLE scan)
 *
 * The legacy `BLUETOOTH` / `BLUETOOTH_ADMIN` install permissions in the
 * manifest cover the rest on pre-S devices.
 */
private fun requiredPermissions(): Array<String> {
    val core: List<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        listOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }
    // Anomaly-context notifications (Slice 5). Auto-granted pre-13;
    // requires runtime grant on API 33+.
    val notif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        listOf(Manifest.permission.POST_NOTIFICATIONS)
    } else emptyList()
    return (core + notif).toTypedArray()
}

/**
 * Holder returned by [rememberBlePermissionState]. [granted] reflects the
 * latest known state; call [request] to prompt the user when needed.
 */
class BlePermissionState internal constructor(
    val granted: Boolean,
    val request: () -> Unit,
)

@Composable
fun rememberBlePermissionState(): BlePermissionState {
    val context = LocalContext.current
    val perms = remember { requiredPermissions() }

    fun allGranted(): Boolean = perms.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    var granted by remember { mutableStateOf(allGranted()) }

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result -> granted = result.values.all { it } }

    return BlePermissionState(granted = granted, request = { launcher.launch(perms) })
}
