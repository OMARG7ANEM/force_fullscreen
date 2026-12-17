package com.fullstage.tablet.ui

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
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
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fullstage.tablet.BuildConfig
import com.fullstage.tablet.data.AppProfile
import com.fullstage.tablet.data.GlobalSettings
import com.fullstage.tablet.data.OrientationMode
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
    val recentPackages by viewModel.recentPackages.collectAsState()
    val shizukuStatus by viewModel.shizukuStatus.collectAsState()
    val permissions by viewModel.permissions.collectAsState()
    val installedApps by viewModel.installedApps.collectAsState()
    val isLoadingApps by viewModel.isLoadingApps.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()
    val filterTab by viewModel.filterTab.collectAsState()

    var editingApp by remember { mutableStateOf<InstalledApp?>(null) }
    var showShizukuGuide by remember { mutableStateOf(false) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var showAutoRecoverSheet by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    LaunchedEffect(settings.hideFromRecents) {
        val activity = context as? Activity ?: return@LaunchedEffect
        val am = activity.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        runCatching {
            am?.appTasks?.forEach { it.setExcludeFromRecents(settings.hideFromRecents) }
        }
    }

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

    val installedByPkg = remember(installedApps) {
        installedApps.associateBy { it.packageName }
    }

    val recentInstalledCount = remember(recentPackages, installedByPkg) {
        recentPackages.count { it in installedByPkg }
    }

    val filteredApps = remember(installedApps, installedByPkg, profiles, recentPackages, searchQuery, filterTab) {
        val q = searchQuery.trim().lowercase()
        val baseList = when (filterTab) {
            AppFilterTab.RECENT -> recentPackages.mapNotNull { installedByPkg[it] }
            AppFilterTab.ENABLED -> installedApps
                .filter { profiles[it.packageName]?.enabled == true }
                .sortedBy { it.label.lowercase() }
            AppFilterTab.ALL -> installedApps.sortedWith(
                compareByDescending<InstalledApp> { profiles[it.packageName]?.enabled == true }
                    .thenBy { it.label.lowercase() }
            )
        }
        if (q.isEmpty()) {
            baseList
        } else {
            baseList.filter { app ->
                app.label.lowercase().contains(q) || app.packageName.lowercase().contains(q)
            }
        }
    }

    val enabledCount = remember(profiles) { profiles.values.count { it.enabled } }
    val refreshRateLabel = remember(viewModel.displayRefreshRateHz) { "${viewModel.displayRefreshRateHz}Hz" }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("FullStage", fontWeight = FontWeight.Bold)
                        Text(
                            text = if (settings.masterEnabled) {
                                "$enabledCount app(s) forced • " +
                                    if (shizukuStatus == ShizukuStatus.READY) "Shizuku $refreshRateLabel" else "Overlay Mode"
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
                        Icon(Icons.Default.Settings, contentDescription = "FullStage settings & backup")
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
            // Auto-collapsible Engine & Permissions Banner
            item {
                EngineStatusCard(
                    shizukuStatus = shizukuStatus,
                    permissions = permissions,
                    autoRecoverEnabled = settings.autoRecoverAccessibility,
                    refreshRateLabel = refreshRateLabel,
                    onRequestShizuku = { viewModel.requestShizukuPermission() },
                    onShowShizukuGuide = { showShizukuGuide = true },
                    onOpenOverlaySettings = onOpenOverlaySettings,
                    onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                    onRequestIgnoreBatteryOptimizations = onRequestIgnoreBatteryOptimizations,
                    onOpenAutoRecoverSetup = { showAutoRecoverSheet = true }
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
                                    val countText = when (tab) {
                                        AppFilterTab.ENABLED -> " ($enabledCount)"
                                        AppFilterTab.RECENT -> if (recentInstalledCount > 0) " ($recentInstalledCount)" else ""
                                        AppFilterTab.ALL -> ""
                                    }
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
                            text = when (filterTab) {
                                AppFilterTab.ENABLED ->
                                    "No apps enabled yet. Switch to 'All Apps' or 'Recent' to pick apps to force fullscreen."
                                AppFilterTab.RECENT ->
                                    "Apps you open on your tablet will appear right here for instant 1-tap setup."
                                AppFilterTab.ALL ->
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
                        refreshRateLabel = refreshRateLabel,
                        getCachedIcon = { viewModel.getCachedIcon(it) },
                        loadIconAsync = { viewModel.loadIconAsync(it) },
                        onToggle = { enabled ->
                            viewModel.toggleAppEnabled(appInfo.packageName, enabled)
                        },
                        onQuickLaunch = {
                            val active = profile ?: viewModel.repository.getOrCreateDefaultProfile(appInfo.packageName)
                            viewModel.saveAndLaunchApp(active.copy(enabled = true))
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
            refreshRateLabel = refreshRateLabel,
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
            settings = settings,
            profileCount = profiles.size,
            writeSecureSettingsGranted = permissions.writeSecureSettingsGranted,
            onDefaultOrientationChange = { viewModel.setDefaultOrientationMode(it) },
            onToggleInstantLaunch = { viewModel.setInstantLaunchEnabled(it) },
            onTogglePersistentNotification = { viewModel.setPersistentNotificationEnabled(it) },
            onToggleAutoRecover = { enabled ->
                if (enabled && !permissions.writeSecureSettingsGranted) {
                    showSettingsDialog = false
                    showAutoRecoverSheet = true
                } else {
                    viewModel.setAutoRecoverAccessibility(enabled)
                }
            },
            onOpenAutoRecoverSetup = {
                showSettingsDialog = false
                showAutoRecoverSheet = true
            },
            onToggleHideFromRecents = { viewModel.setHideFromRecents(it) },
            onToggleDeveloperTools = { viewModel.setDeveloperToolsEnabled(it) },
            onExportBackup = {
                showSettingsDialog = false
                exportLauncher.launch("fullstage-backup.json")
            },
            onImportBackup = {
                showSettingsDialog = false
                importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
            },
            onResetDisplayNow = {
                showSettingsDialog = false
                scope.launch {
                    val ok = viewModel.emergencyResetDisplay()
                    snackbarHostState.showSnackbar(
                        if (ok) "Display rotation and defaults restored."
                        else "Shizuku is not connected — unable to reset display."
                    )
                }
            },
            onDismiss = { showSettingsDialog = false }
        )
    }

    if (showAutoRecoverSheet) {
        AutoRecoverSetupSheet(
            isShizukuReady = shizukuStatus == ShizukuStatus.READY,
            writeSecureSettingsGranted = permissions.writeSecureSettingsGranted,
            lastGrantErrorProvider = { viewModel.shizukuEngine.lastSecureGrantError },
            onGrantViaShizuku = { viewModel.grantWriteSecureSettingsViaShizuku() },
            onDismiss = { showAutoRecoverSheet = false },
            onVerified = {
                viewModel.refreshSystemState()
                viewModel.setAutoRecoverAccessibility(true)
                showAutoRecoverSheet = false
                scope.launch {
                    snackbarHostState.showSnackbar("Auto-Recover App Monitor enabled.")
                }
            }
        )
    }

    if (showShizukuGuide) {
        ShizukuGuideDialog(
            refreshRateLabel = refreshRateLabel,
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
    autoRecoverEnabled: Boolean,
    refreshRateLabel: String,
    onRequestShizuku: () -> Unit,
    onShowShizukuGuide: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestIgnoreBatteryOptimizations: () -> Unit,
    onOpenAutoRecoverSetup: () -> Unit
) {
    val allReady = shizukuStatus == ShizukuStatus.READY && permissions.allCoreReady
    var userExpanded by remember { mutableStateOf(false) }
    val showDetails = !allReady || userExpanded

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { userExpanded = !userExpanded },
        colors = CardDefaults.cardColors(
            containerColor = if (allReady) {
                MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            }
        )
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = if (allReady) Icons.Default.CheckCircle else Icons.Default.Warning,
                        contentDescription = null,
                        tint = if (allReady) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = if (allReady) {
                            "All Systems Ready • Shizuku $refreshRateLabel"
                        } else {
                            "Setup Required — Engine & Permissions"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Icon(
                    imageVector = if (showDetails) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    contentDescription = if (showDetails) "Collapse" else "Expand"
                )
            }

            AnimatedVisibility(visible = showDetails) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val shizukuReady = shizukuStatus == ShizukuStatus.READY
                        AssistChip(
                            onClick = {
                                when (shizukuStatus) {
                                    ShizukuStatus.PERMISSION_REQUIRED -> onRequestShizuku()
                                    else -> onShowShizukuGuide()
                                }
                            },
                            label = {
                                Text(
                                    when (shizukuStatus) {
                                        ShizukuStatus.READY -> "Shizuku: Connected"
                                        ShizukuStatus.CONNECTING -> "Shizuku: Connecting..."
                                        ShizukuStatus.PERMISSION_REQUIRED -> "Shizuku: Tap to Authorize"
                                        ShizukuStatus.NOT_INSTALLED_OR_STOPPED -> "Shizuku: Setup"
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

                        AssistChip(
                            onClick = onOpenAccessibilitySettings,
                            label = {
                                Text(
                                    if (permissions.accessibilityEnabled) "App Monitor: Active" else "Enable App Monitor"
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

                        AssistChip(
                            onClick = onOpenOverlaySettings,
                            label = {
                                Text(
                                    if (permissions.overlayGranted) "Overlay: Granted" else "Grant Overlay"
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

                        AssistChip(
                            onClick = onRequestIgnoreBatteryOptimizations,
                            label = {
                                Text(
                                    if (permissions.batteryUnrestricted) "Keep Alive: Protected" else "Protect Background"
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

                        val autoRecoverActive = permissions.writeSecureSettingsGranted && autoRecoverEnabled
                        AssistChip(
                            onClick = onOpenAutoRecoverSetup,
                            label = {
                                Text(
                                    if (autoRecoverActive) "Auto-Recover: Active" else "Auto-Recover: Setup"
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = if (autoRecoverActive) Icons.Default.CheckCircle else Icons.Default.Info,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        )
                    }

                    if (!allReady) {
                        Text(
                            text = "Grant Shizuku, App Monitor, Overlay, and Protect Background for smooth $refreshRateLabel fullscreen even after clearing Recent Apps.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AppRowCard(
    appInfo: InstalledApp,
    profile: AppProfile?,
    refreshRateLabel: String,
    getCachedIcon: (String) -> Bitmap?,
    loadIconAsync: suspend (String) -> Bitmap?,
    onToggle: (Boolean) -> Unit,
    onQuickLaunch: () -> Unit,
    onClick: () -> Unit
) {
    val isEnabled = profile?.enabled == true
    var iconBitmap by remember(appInfo.packageName) {
        mutableStateOf(getCachedIcon(appInfo.packageName))
    }

    LaunchedEffect(appInfo.packageName) {
        if (iconBitmap == null) {
            iconBitmap = loadIconAsync(appInfo.packageName)
        }
    }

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
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val bmp = iconBitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = appInfo.label,
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(10.dp))
                )
            } else {
                Surface(
                    modifier = Modifier.size(42.dp),
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer
                ) {}
            }

            Spacer(modifier = Modifier.width(12.dp))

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
                        "${profile.orientationMode.label} • $refreshRateLabel"
                    } else {
                        appInfo.packageName
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (isEnabled) {
                IconButton(onClick = onQuickLaunch) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = "Launch ${appInfo.label}",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }

            Switch(
                checked = isEnabled,
                onCheckedChange = onToggle
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FullStageSettingsDialog(
    settings: GlobalSettings,
    profileCount: Int,
    writeSecureSettingsGranted: Boolean,
    onDefaultOrientationChange: (OrientationMode) -> Unit,
    onToggleInstantLaunch: (Boolean) -> Unit,
    onTogglePersistentNotification: (Boolean) -> Unit,
    onToggleAutoRecover: (Boolean) -> Unit,
    onOpenAutoRecoverSetup: () -> Unit,
    onToggleHideFromRecents: (Boolean) -> Unit,
    onToggleDeveloperTools: (Boolean) -> Unit,
    onExportBackup: () -> Unit,
    onImportBackup: () -> Unit,
    onResetDisplayNow: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("FullStage Settings") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Default Preset for New Apps
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Default Rotation for Newly Added Apps",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OrientationMode.entries.forEach { mode ->
                            FilterChip(
                                selected = settings.defaultOrientationMode == mode,
                                onClick = { onDefaultOrientationChange(mode) },
                                label = { Text(mode.label) }
                            )
                        }
                    }
                }

                HorizontalDivider()

                // Backup & Restore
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

                // Instant Zero-Flash Launch (Pre-Arm on Home Screen)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "Instant Zero-Flash Launch",
                            style = MaterialTheme.typography.bodyLarge
                        )
                        Text(
                            text = "Pre-arms live orientation on the Home Screen so apps open instantly in landscape or portrait without a 1s flip.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.instantLaunchEnabled,
                        onCheckedChange = onToggleInstantLaunch
                    )
                }

                // Persistent Background Notification (OFF by default — App Monitor + Shizuku whitelist keep it alive cleanly)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "Background Notification",
                            style = MaterialTheme.typography.bodyLarge
                        )
                        Text(
                            text = "Off by default. Turn on only if HyperOS kills FullStage in the background.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.persistentNotificationEnabled,
                        onCheckedChange = onTogglePersistentNotification
                    )
                }

                // Auto-Recover App Monitor (WRITE_SECURE_SETTINGS)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenAutoRecoverSetup() },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "Auto-Recover App Monitor",
                            style = MaterialTheme.typography.bodyLarge
                        )
                        Text(
                            text = if (writeSecureSettingsGranted) {
                                "Permission granted. Automatically re-enables Accessibility if HyperOS kills it."
                            } else {
                                "Tap to grant WRITE_SECURE_SETTINGS via Shizuku or ADB so HyperOS can't keep it off."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.autoRecoverAccessibility && writeSecureSettingsGranted,
                        onCheckedChange = onToggleAutoRecover
                    )
                }

                // Hide from Recents
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "Hide from Recents",
                            style = MaterialTheme.typography.bodyLarge
                        )
                        Text(
                            text = "Prevents swiping FullStage away in Recent Apps from stopping it.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.hideFromRecents,
                        onCheckedChange = onToggleHideFromRecents
                    )
                }

                // Developer Tools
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
                            text = "Show Diagnostics & Shizuku Console buttons inside app sheets.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.developerToolsEnabled,
                        onCheckedChange = onToggleDeveloperTools
                    )
                }

                HorizontalDivider()

                OutlinedButton(
                    onClick = onResetDisplayNow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Reset Display Rotation Now")
                }

                Text(
                    text = "FullStage v${BuildConfig.VERSION_NAME} • Add both 'FullStage' and 'Rotate Now' tiles to Quick Settings for 1-tap control.",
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
    refreshRateLabel: String,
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
                    "Shizuku unlocks native HyperOS fullscreen (`miui_embedding_window`) and 4-way zero-overlay $refreshRateLabel rotation."
                )
                Text("1. Open Shizuku and make sure it says 'Shizuku is running'.")
                Text("2. Tap 'Retry / Authorize' below to grant FullStage permission.")
                Text("3. Set Shizuku Battery Saver to 'No restrictions' so it stays active until reboot.")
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
