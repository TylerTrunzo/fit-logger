package com.fitlogger.app.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat

internal data class BondedDevice(val name: String, val address: String)

internal sealed interface Bonded {
    data class Found(val devices: List<BondedDevice>) : Bonded
    data class Problem(val message: String) : Bonded
}

internal fun hasPermission(context: Context, permission: String) =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

/** Paired Bluetooth devices. Call only once BLUETOOTH_CONNECT is granted. */
@SuppressLint("MissingPermission")
internal fun loadBonded(context: Context): Bonded {
    val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        ?: return Bonded.Problem("This phone has no Bluetooth adapter.")
    if (!adapter.isEnabled) return Bonded.Problem("Bluetooth is off. Turn it on, then come back.")
    return try {
        Bonded.Found(adapter.bondedDevices.map { BondedDevice(it.name ?: it.address, it.address) }.sortedBy { it.name })
    } catch (e: SecurityException) {
        Bonded.Problem("Bluetooth permission was revoked.")
    }
}

/** A drop-down of [devices]; [noneLabel] (when not null) adds an entry that selects the empty address. */
@Composable
internal fun DevicePicker(
    devices: List<BondedDevice>,
    selected: String?,
    placeholder: String,
    onSelect: (String) -> Unit,
    enabled: Boolean = true,
    noneLabel: String? = null,
) {
    var open by remember { mutableStateOf(false) }
    val chosen = devices.firstOrNull { it.address == selected }
    Box {
        OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
            Text(chosen?.let { "${it.name} (${it.address})" } ?: placeholder)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (noneLabel != null) {
                DropdownMenuItem(text = { Text(noneLabel) }, onClick = { onSelect(""); open = false })
            }
            devices.forEach { d ->
                DropdownMenuItem(text = { Text("${d.name} (${d.address})") }, onClick = { onSelect(d.address); open = false })
            }
        }
    }
}
