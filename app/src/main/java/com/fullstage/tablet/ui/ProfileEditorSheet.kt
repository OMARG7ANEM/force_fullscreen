package com.fullstage.tablet.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fullstage.tablet.data.AppProfile
import com.fullstage.tablet.data.AspectRatioMode
import com.fullstage.tablet.data.ForceMode
import com.fullstage.tablet.data.FullscreenStrategy
import com.fullstage.tablet.data.OrientationMode
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ProfileEditorSheet(
    appInfo: InstalledApp,
    initialProfile: AppProfile,
    shizukuReady: Boolean,
    developerToolsEnabled: Boolean,
    onDismiss: () -> Unit,
    onSave: (AppProfile) -> Unit,
    onReset: () -> Unit,
    onLaunchTest: (AppProfile) -> Unit,
    onRunDiagnostics: suspend (String) -> String,
    onRunMiuiTest: suspend (String, String) -> String,
    onRunConsole: suspend (String) -> String,
    onDiscoverHyperOs: suspend (String) -> String
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var draft by remember(initialProfile) { mutableStateOf(initialProfile) }
    var diagnosticsText by remember { mutableStateOf<String?>(null) }
    var showConsole by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = appInfo.label,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = appInfo.packageName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = draft.enabled,
                    onCheckedChange = { draft = draft.copy(enabled = it) }
                )
            }

            HorizontalDivider()

            // Fullscreen Strategy
            SectionHeader("Fullscreen Engine (Zero Overlay • 120Hz)", draft.strategy.description)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FullscreenStrategy.entries.filter { it.visibleInUi }.forEach { strategy ->
                    FilterChip(
                        selected = draft.strategy == strategy,
                        onClick = { draft = draft.copy(strategy = strategy) },
                        label = { Text(strategy.label) }
                    )
                }
            }

            // Engine Mode
            SectionHeader("Engine Mode", draft.forceMode.description)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ForceMode.entries.forEach { mode ->
                    FilterChip(
                        selected = draft.forceMode == mode,
                        onClick = { draft = draft.copy(forceMode = mode) },
                        label = { Text(mode.label) }
                    )
                }
            }

            // Rotation Behavior inside the app (works natively via Shizuku sensor — zero overlays!)
            SectionHeader(
                "Rotation Inside App",
                when (draft.orientationMode) {
                    OrientationMode.SENSOR_LANDSCAPE ->
                        "Stays full-screen horizontal and auto-flips between left & right landscape when you flip the tablet."
                    OrientationMode.FULL_SENSOR ->
                        "Rotates freely between full-screen landscape AND portrait as you physically turn your tablet."
                    OrientationMode.LANDSCAPE ->
                        "Locked to Landscape Left while this app is open."
                    OrientationMode.REVERSE_LANDSCAPE ->
                        "Locked to Landscape Right while this app is open."
                }
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OrientationMode.entries.forEach { mode ->
                    FilterChip(
                        selected = draft.orientationMode == mode,
                        onClick = { draft = draft.copy(orientationMode = mode) },
                        label = { Text(mode.label) }
                    )
                }
            }

            // Per-App DPI / UI Scale Slider
            SectionHeader(
                "UI Scale (DPI): ${draft.dpiScalePercent}%" +
                    if (draft.dpiScalePercent == 100) " (Off • Smoothest)" else "",
                "Keep at 100% for zero lag. Lower to 80%–90% only if an app's buttons clip vertically in landscape."
            )
            Slider(
                value = draft.dpiScalePercent.toFloat(),
                onValueChange = { raw ->
                    val snapped = ((raw / 5f).roundToInt() * 5).coerceIn(65, 115)
                    draft = draft.copy(dpiScalePercent = snapped)
                },
                valueRange = 65f..115f,
                steps = 9
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("65%", style = MaterialTheme.typography.labelSmall)
                Text("85%", style = MaterialTheme.typography.labelSmall)
                Text("100% (Native)", style = MaterialTheme.typography.labelSmall)
                Text("115%", style = MaterialTheme.typography.labelSmall)
            }

            HorizontalDivider()

            ToggleRow(
                title = "Lock Landscape While Open (Zero Overlay)",
                subtitle = "Keeps display horizontal while this app is active and automatically unlocks tablet rotation the moment you exit.",
                checked = draft.lockLandscapeWhileOpen,
                onCheckedChange = { draft = draft.copy(lockLandscapeWhileOpen = it) }
            )

            ToggleRow(
                title = "Force Resizable Activities",
                subtitle = "Lets non-resizable apps expand cleanly to fill the tablet display.",
                checked = draft.forceResizable,
                onCheckedChange = { draft = draft.copy(forceResizable = it) }
            )

            ToggleRow(
                title = "Floating Quick-Toggle Pill",
                subtitle = "Off by default for maximum 120Hz smoothness. Turn on temporarily while tuning DPI.",
                checked = draft.showFloatingToggle,
                onCheckedChange = { draft = draft.copy(showFloatingToggle = it) }
            )

            Spacer(modifier = Modifier.height(4.dp))

            // Developer tools row (only shown when Developer Tools is enabled in FullStage Settings)
            if (shizukuReady && developerToolsEnabled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = {
                            scope.launch {
                                diagnosticsText = onRunDiagnostics(appInfo.packageName)
                            }
                        }
                    ) {
                        Text("Diagnostics")
                    }
                    TextButton(onClick = { showConsole = true }) {
                        Text("Console")
                    }
                }
            }

            // Primary actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onReset) {
                    Text("Reset")
                }
                Spacer(modifier = Modifier.weight(1f))
                OutlinedButton(
                    onClick = {
                        onLaunchTest(draft.copy(enabled = true))
                    }
                ) {
                    Text("Save & Test")
                }
                Button(onClick = { onSave(draft) }) {
                    Text("Save")
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }

    if (showConsole) {
        ConsoleDialog(
            packageName = appInfo.packageName,
            onRunCommand = onRunConsole,
            onDiscover = onDiscoverHyperOs,
            onDismiss = { showConsole = false }
        )
    }

    diagnosticsText?.let { report ->
        AlertDialog(
            onDismissRequest = { diagnosticsText = null },
            title = { Text("HyperOS & Android 17 Diagnostics") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(
                            "Scale 0" to "set-scale ${appInfo.packageName} 0",
                            "Scale 1" to "set-scale ${appInfo.packageName} 1",
                            "Scale 2" to "set-scale ${appInfo.packageName} 2",
                            "No Sys Override" to "disable-system-override ${appInfo.packageName}"
                        ).forEach { (label, cmd) ->
                            FilterChip(
                                selected = false,
                                onClick = {
                                    scope.launch {
                                        val out = onRunMiuiTest(appInfo.packageName, cmd)
                                        diagnosticsText = "$ $cmd\n$out\n\n$report"
                                    }
                                },
                                label = { Text(label) }
                            )
                        }
                    }
                    Text(
                        text = report,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(report))
                    }
                ) {
                    Text("Copy")
                }
            },
            confirmButton = {
                TextButton(onClick = { diagnosticsText = null }) {
                    Text("Close")
                }
            }
        )
    }
}

@Composable
private fun SectionHeader(title: String, subtitle: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
