package com.fullstage.tablet.ui

import android.os.Build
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fullstage.tablet.data.AppProfile
import com.fullstage.tablet.data.AspectRatioMode
import com.fullstage.tablet.data.ForceMode
import com.fullstage.tablet.data.OrientationMode
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ProfileEditorSheet(
    appInfo: InstalledApp,
    initialProfile: AppProfile,
    shizukuReady: Boolean,
    onDismiss: () -> Unit,
    onSave: (AppProfile) -> Unit,
    onReset: () -> Unit,
    onLaunchTest: (AppProfile) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var draft by remember(initialProfile) { mutableStateOf(initialProfile) }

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

            // Orientation Mode
            SectionHeader(
                "Landscape Orientation",
                "Forces portrait-locked apps into your chosen landscape orientation."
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

            // Aspect Ratio Override (Android 14+ via Shizuku)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                SectionHeader(
                    "Native Aspect Ratio (Android 14+ • Shizuku)",
                    if (shizukuReady) {
                        "Removes black sidebars using Android's official per-app aspect ratio override."
                    } else {
                        "Connect Shizuku to apply Android's native fullscreen aspect ratio override."
                    }
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AspectRatioMode.entries.forEach { mode ->
                        FilterChip(
                            selected = draft.aspectRatioMode == mode,
                            onClick = { draft = draft.copy(aspectRatioMode = mode) },
                            label = { Text(mode.label) }
                        )
                    }
                }
            }

            // Per-App DPI / UI Scale Slider
            SectionHeader(
                "UI Scale (DPI): ${draft.dpiScalePercent}%",
                if (shizukuReady) {
                    "Lower values (80%–90%) shrink buttons & text slightly so tall portrait layouts fit cleanly in landscape without clipping."
                } else {
                    "Requires Shizuku. Automatically restores your tablet's normal DPI when you leave this app."
                }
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
                Text("65% (More fits)", style = MaterialTheme.typography.labelSmall)
                Text("90% (Balanced)", style = MaterialTheme.typography.labelSmall)
                Text("100% (Default)", style = MaterialTheme.typography.labelSmall)
                Text("115% (Larger)", style = MaterialTheme.typography.labelSmall)
            }

            HorizontalDivider()

            // Switches
            ToggleRow(
                title = "Force Resizable Activities",
                subtitle = "Lets non-resizable apps expand to fill the screen cleanly (Shizuku).",
                checked = draft.forceResizable,
                onCheckedChange = { draft = draft.copy(forceResizable = it) }
            )

            ToggleRow(
                title = "Floating Quick-Toggle Pill",
                subtitle = "Shows a tiny draggable pill to pause or tweak DPI live inside this app.",
                checked = draft.showFloatingToggle,
                onCheckedChange = { draft = draft.copy(showFloatingToggle = it) }
            )

            Spacer(modifier = Modifier.height(4.dp))

            // Actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onReset) {
                    Text("Reset")
                }
                Spacer(modifier = Modifier.weight(1f))
                OutlinedButton(
                    onClick = {
                        val enabledDraft = draft.copy(enabled = true)
                        onLaunchTest(enabledDraft)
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
