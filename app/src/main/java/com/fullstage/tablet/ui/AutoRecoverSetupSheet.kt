package com.fullstage.tablet.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fullstage.tablet.service.AccessibilityKeeper
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AutoRecoverSetupSheet(
    isShizukuReady: Boolean,
    writeSecureSettingsGranted: Boolean,
    lastGrantErrorProvider: () -> String?,
    onGrantViaShizuku: suspend () -> Boolean,
    onDismiss: () -> Unit,
    onVerified: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var grantedNow by remember(writeSecureSettingsGranted) {
        mutableStateOf(
            writeSecureSettingsGranted || AccessibilityKeeper.hasWriteSecureSettings(context)
        )
    }
    var statusMessage by remember { mutableStateOf(lastGrantErrorProvider()) }
    var isBusy by remember { mutableStateOf(false) }

    val adbCommand = "adb shell pm grant ${context.packageName} android.permission.WRITE_SECURE_SETTINGS"

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = "Auto-Recover App Monitor",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "Xiaomi HyperOS aggressively closes Accessibility Services in the background. Granting WRITE_SECURE_SETTINGS once lets FullStage automatically turn App Monitor back on — even after a reboot.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (grantedNow) {
                        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerLow
                    }
                )
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (grantedNow) Icons.Default.CheckCircle else Icons.Default.Warning,
                        contentDescription = null,
                        tint = if (grantedNow) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        modifier = Modifier.size(22.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (grantedNow) {
                                "WRITE_SECURE_SETTINGS Granted"
                            } else {
                                "WRITE_SECURE_SETTINGS Not Granted Yet"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = if (grantedNow) {
                                "FullStage can recover App Monitor automatically whenever HyperOS kills it."
                            } else {
                                "Grant once via Shizuku (below) or ADB from a computer."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (!grantedNow) {
                // Method 1: Shizuku 1-tap grant
                Text(
                    text = "Option 1: Grant on Tablet via Shizuku",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Make sure 'USB debugging (Security settings)' is ON inside Developer Options on Xiaomi HyperOS, then tap Grant via Shizuku.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(
                    onClick = {
                        scope.launch {
                            isBusy = true
                            val ok = onGrantViaShizuku()
                            grantedNow = ok || AccessibilityKeeper.hasWriteSecureSettings(context)
                            statusMessage = if (grantedNow) {
                                "Permission granted! Auto-Recover is ready."
                            } else {
                                lastGrantErrorProvider()
                                    ?: "Blocked by HyperOS. Enable Developer Options → USB debugging (Security settings), or use Option 2 (ADB)."
                            }
                            isBusy = false
                        }
                    },
                    enabled = isShizukuReady && !isBusy,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        when {
                            isBusy -> "Granting..."
                            isShizukuReady -> "1-Tap Grant via Shizuku"
                            else -> "Connect Shizuku First"
                        }
                    )
                }

                // Method 2: PC ADB one-time command
                HorizontalDivider()
                Text(
                    text = "Option 2: One-Time PC ADB Command",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "If your Xiaomi tablet does not allow toggling 'USB debugging (Security settings)', run this once from a computer (persists across reboots):",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest
                ) {
                    Text(
                        text = adbCommand,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace
                    )
                }
                OutlinedButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(adbCommand))
                        statusMessage = "Copied ADB command to clipboard."
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Copy ADB Command")
                }
            }

            // HyperOS Keep-Alive Shortcuts (stops Xiaomi from force-stopping FullStage in the first place)
            HorizontalDivider()
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "HyperOS Keep-Alive Checklist (Recommended)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Text(
                text = "• Turn ON Background Autostart + No Restrictions battery.\n• Enable 'Hide from Recents' (or lock FullStage in Recent Apps with the padlock icon) so Clear All doesn't stop it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { AccessibilityKeeper.openHyperOsAutoStartSettings(context) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("HyperOS Autostart")
                }
                OutlinedButton(
                    onClick = { AccessibilityKeeper.openAppInfoSettings(context) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("App Info & Battery")
                }
            }

            if (!statusMessage.isNullOrBlank()) {
                Text(
                    text = statusMessage!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (grantedNow) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onDismiss) {
                    Text("Close")
                }
                Spacer(modifier = Modifier.size(8.dp))
                Button(
                    onClick = {
                        val checkNow = AccessibilityKeeper.hasWriteSecureSettings(context)
                        grantedNow = checkNow
                        if (checkNow) {
                            onVerified()
                        } else {
                            statusMessage = "Permission is still not granted yet. Run Option 1 or Option 2 first."
                        }
                    }
                ) {
                    Text("Verify & Enable")
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}
