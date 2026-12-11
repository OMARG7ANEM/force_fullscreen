package com.fullstage.tablet.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fullstage.tablet.BuildConfig
import com.fullstage.tablet.data.AppProfile
import com.fullstage.tablet.data.ShizukuStatus
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun FullStageScreen(
    viewModel: MainViewModel,
    onOpenOverlaySettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestIgnoreBatteryOptimizations: () -> Unit
) {
    val profiles by viewModel.profiles.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val shizukuStatus by viewModel.shizukuStatus.collectAsState()
    val permissions by viewModel.permissions.collectAsState()
    val installedApps by viewModel.installedApps.collectAsState()
    val isLoadingApps by viewModel.isLoadingApps.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()
    val filterTab by viewModel.filterTab.collectAsState()

    var editingApp by remember { mutableStateOf<InstalledApp?>(null) }
    var showShizukuGuide by remember { mutableStateOf(false) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val res = viewModel.exportBackupToUri(uri)
                val msg = res.fold(
                    onSuccess = { count -> "Exported $count app profile(s) to backup." },
                    onFailure = { err -> "Export failed: ${err.message}" }
                )
                snackbarHostState.showSnackbar(msg)
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val res = viewModel.importBackupFromUri(uri)
                val msg = res.fold(
                    onSuccess = { count -> "Restored $count app profile(s) and synced rules." },
                    onFailure = { err -> "Restore failed: ${err.message}" }
                )
                snackbarHostState.showSnackbar(msg)
            }
        }
    }

    val filteredApps = remember(installedApps, profiles, searchQuery, filterTab) {
        val q = searchQuery.trim().lowercase()
        installedApps
            .filter { app ->
                val matchesQuery = q.isEmpty() ||
                    app.label.lowercase().contains(q) ||
                    app.packageName.lowercase().contains(q)
                val matchesTab = when (filterTab) {
                    AppFilterTab.ALL -> true
                    AppFilterTab.ENABLED -> profiles[app.packageName]?.enabled == true
                }
                matchesQuery && matchesTab
            }
            .sortedWith(
                compareByDescending<InstalledApp> { profiles[it.packageName]?.enabled == true }
                    .thenBy { it.label.lowercase() }
            )
    }

    val enabledCount = remember(profiles) { profiles.values.count { it.enabled } }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("FullStage", fontWeight = FontWeight.Bold)
                        Text(
                            text = if (settings.masterEnabled) {
                                "$enabledCount app(s) forced • " + if (shizukuStatus == ShizukuStatus.READY) "Shizuku Hybrid" else "Overlay Mode"
                            } else {
                                "Paused globally"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { viewModel.refreshSystemState() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh status")
                    }
                    IconButton(onClick = { showSettingsDialog = true }) {
                        Icon(Icons.Default.Tune, contentDescription = "FullStage settings & backup")
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(end = 12.dp)
                    ) {
                        Switch(
                            checked = settings.masterEnabled,
                            onCheckedChange = { viewModel.setMasterEnabled(it) }
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Engine & Permissions Status Card
            item {
                EngineStatusCard(
                    shizukuStatus = shizukuStatus,
                    permissions = permissions,
                    onRequestShizuku = { viewModel.requestShizukuPermission() },
                    onShowShizukuGuide = { showShizukuGuide = true },
                    onOpenOverlaySettings = onOpenOverlaySettings,
                    onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                    onRequestIgnoreBatteryOptimizations = onRequestIgnoreBatteryOptimizations
                )
            }

            // Search & Filter Bar
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { viewModel.setSearchQuery(it) },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("Search installed apps...") },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { viewModel.setSearchQuery("") }) {
                                    Icon(Icons.Default.Close, contentDescription = "Clear search")
                                }
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp)
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AppFilterTab.entries.forEach { tab ->
                            FilterChip(
                                selected = filterTab == tab,
                                onClick = { viewModel.setFilterTab(tab) },
                                label = {
                                    val countText = if (tab == AppFilterTab.ENABLED) " ($enabledCount)" else ""
                                    Text("${tab.label}$countText")
                                }
                            )
                        }
                    }
                }
            }

            if (isLoadingApps) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                }
            } else if (filteredApps.isEmpty()) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (filterTab == AppFilterTab.ENABLED) {
                                "No apps enabled yet. Switch to 'All Apps' to pick apps to force fullscreen."
                            } else {
                                "No matching apps found."
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                items(
                    items = filteredApps,
                    key = { it.packageName }
                ) { appInfo ->
                    val profile = profiles[appInfo.packageName]
                    AppRowCard(
                        appInfo = appInfo,
                        profile = profile,
                        onToggle = { enabled ->
                            viewModel.toggleAppEnabled(appInfo.packageName, enabled)
                        },
                        onClick = { editingApp = appInfo }
                    )
                }
            }
        }
    }

    // Per-App Profile Editor Sheet
    editingApp?.let { target ->
        val initial = viewModel.repository.getOrCreateDefaultProfile(target.packageName)
        ProfileEditorSheet(
            appInfo = target,
            initialProfile = initial,
            shizukuReady = shizukuStatus == ShizukuStatus.READY,
            developerToolsEnabled = settings.developerToolsEnabled,
            onDismiss = { editingApp = null },
            onSave = { updated ->
                viewModel.saveProfile(updated)
                editingApp = null
            },
            onReset = {
                viewModel.resetProfile(target.packageName)
                editingApp = null
            },
            onLaunchTest = { updated ->
                editingApp = null
                viewModel.saveAndLaunchApp(updated)
            },
            onRunDiagnostics = { pkg ->
                viewModel.runDiagnostics(pkg)
            },
            onRunMiuiTest = { pkg, args ->
                viewModel.runMiuiTest(pkg, args)
            },
            onRunConsole = { cmd ->
                viewModel.shizukuEngine.runConsoleCommand(cmd)
            },
            onDiscoverHyperOs = { pkg ->
                viewModel.shizukuEngine.discoverHyperOs(pkg)
            }
        )
    }

    if (showSettingsDialog) {
        FullStageSettingsDialog(
            developerToolsEnabled = settings.developerToolsEnabled,
            profileCount = profiles.size,
            onToggleDeveloperTools = { viewModel.setDeveloperToolsEnabled(it) },
            onExportBackup = {
                showSettingsDialog = false
                exportLauncher.launch("fullstage-backup.json")
            },
            onImportBackup = {
                showSettingsDialog = false
                importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
            },
            onDismiss = { showSettingsDialog = false }
        )
    }

    if (showShizukuGuide) {
        ShizukuGuideDialog(
            onDismiss = { showShizukuGuide = false },
            onRetryConnect = {
                viewModel.requestShizukuPermission()
                showShizukuGuide = false
            },
            onOpenShizuku = {
                viewModel.openShizukuApp()
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EngineStatusCard(
    shizukuStatus: ShizukuStatus,
    permissions: PermissionState,
    onRequestShizuku: () -> Unit,
    onShowShizukuGuide: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestIgnoreBatteryOptimizations: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Engine & Permissions",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Shizuku status chip
                val shizukuReady = shizukuStatus == ShizukuStatus.READY
                AssistChip(
                    onClick = {
                        when (shizukuStatus) {
                            ShizukuStatus.PERMISSION_REQUIRED -> onRequestShizuku()
                            ShizukuStatus.NOT_INSTALLED_OR_STOPPED -> onShowShizukuGuide()
                            else -> onShowShizukuGuide()
                        }
                    },
                    label = {
                        Text(
                            when (shizukuStatus) {
                                ShizukuStatus.READY -> "Shizuku: Connected"
                                ShizukuStatus.CONNECTING -> "Shizuku: Connecting..."
                                ShizukuStatus.PERMISSION_REQUIRED -> "Shizuku: Tap to Authorize"
                                ShizukuStatus.NOT_INSTALLED_OR_STOPPED -> "Shizuku: Setup (Optional)"
                            }
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = if (shizukuReady) Icons.Default.CheckCircle else Icons.Default.Info,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                )

                // Accessibility Monitor chip
                AssistChip(
                    onClick = onOpenAccessibilitySettings,
                    label = {
                        Text(
                            if (permissions.accessibilityEnabled) {
                                "App Monitor: Active"
                            } else {
                                "Enable App Monitor"
                            }
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = if (permissions.accessibilityEnabled) Icons.Default.CheckCircle else Icons.Default.Warning,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                )

                // Overlay Permission chip
                AssistChip(
                    onClick = onOpenOverlaySettings,
                    label = {
                        Text(
                            if (permissions.overlayGranted) {
                                "Overlay: Granted"
                            } else {
                                "Grant Overlay Permission"
                            }
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = if (permissions.overlayGranted) Icons.Default.CheckCircle else Icons.Default.Warning,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                )

                // Background Keep-Alive chip
                AssistChip(
                    onClick = onRequestIgnoreBatteryOptimizations,
                    label = {
                        Text(
                            if (permissions.batteryUnrestricted) {
                                "Keep Alive: Protected"
                            } else {
                                "Protect Background"
                            }
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = if (permissions.batteryUnrestricted) Icons.Default.CheckCircle else Icons.Default.Warning,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                )
            }

            if (!permissions.accessibilityEnabled || !permissions.overlayGranted) {
                Text(
                    text = "Grant Overlay + App Monitor so FullStage can automatically force fullscreen and restore your screen when you switch apps.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun AppRowCard(
    appInfo: InstalledApp,
    profile: AppProfile?,
    onToggle: (Boolean) -> Unit,
    onClick: () -> Unit
) {
    val isEnabled = profile?.enabled == true
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = if (isEnabled) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerLowest
            }
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (appInfo.icon != null) {
                Image(
                    bitmap = appInfo.icon.asImageBitmap(),
                    contentDescription = appInfo.label,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(10.dp))
                )
            } else {
                Surface(
                    modifier = Modifier.size(44.dp),
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer
                ) {}
            }

            Spacer(modifier = Modifier.width(14.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = appInfo.label,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (isEnabled && profile != null) {
                        val dpiLabel = if (profile.dpiScalePercent == 100) "Zero-Lag" else "${profile.dpiScalePercent}% DPI"
                        "${profile.strategy.label} • $dpiLabel"
                    } else {
                        appInfo.packageName
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            IconButton(onClick = onClick) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = "Configure ${appInfo.label}"
                )
            }

            Switch(
                checked = isEnabled,
                onCheckedChange = onToggle
            )
        }
    }
}

@Composable
private fun FullStageSettingsDialog(
    developerToolsEnabled: Boolean,
    profileCount: Int,
    onToggleDeveloperTools: (Boolean) -> Unit,
    onExportBackup: () -> Unit,
    onImportBackup: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("FullStage Settings") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(
                    text = "Backup & Restore ($profileCount saved profile(s))",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onExportBackup,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Export JSON")
                    }
                    OutlinedButton(
                        onClick = onImportBackup,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Import JSON")
                    }
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "Developer Tools",
                            style = MaterialTheme.typography.bodyLarge
                        )
                        Text(
                            text = "Show Diagnostics & Shizuku Console buttons inside app profile sheets.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = developerToolsEnabled,
                        onCheckedChange = onToggleDeveloperTools
                    )
                }

                HorizontalDivider()

                Text(
                    text = "FullStage v${BuildConfig.VERSION_NAME} • Tip: Add both 'FullStage' and 'Rotate Now' tiles to Quick Settings for 1-tap control.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Done")
            }
        }
    )
}

@Composable
private fun ShizukuGuideDialog(
    onDismiss: () -> Unit,
    onRetryConnect: () -> Unit,
    onOpenShizuku: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Connect to Shizuku (No Root)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Shizuku unlocks Android's official per-app fullscreen aspect ratio and safe per-app DPI scaling so portrait apps fill your tablet without clipping buttons."
                )
                Text("1. Open Shizuku and make sure it says 'Shizuku is running'.")
                Text("2. Tap 'Retry / Authorize' below to grant FullStage permission.")
                Text("3. You can also authorize FullStage manually inside Shizuku → Authorized applications.")
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "Without Shizuku, FullStage still works in Standard Overlay mode for landscape forcing.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onOpenShizuku) {
                Text("Open Shizuku")
            }
        },
        confirmButton = {
            TextButton(onClick = onRetryConnect) {
                Text("Retry / Authorize")
            }
        }
    )
}
