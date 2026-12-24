package com.androidcompiler.feature.settings.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Update
import androidx.compose.material3.Button
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidcompiler.core.common.model.ThemeMode
import com.androidcompiler.core.ui.theme.LocalSpacing

@Composable
fun SettingsScreen(
    onOpenErrorLog: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel()
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val isCheckingUpdates by viewModel.isCheckingUpdates.collectAsStateWithLifecycle()
    val isApplyingUpdates by viewModel.isApplyingUpdates.collectAsStateWithLifecycle()
    val updateMessage by viewModel.updateMessage.collectAsStateWithLifecycle()
    val updateResults by viewModel.updateResults.collectAsStateWithLifecycle()
    val backgroundAllowed by viewModel.backgroundBuildsAllowed.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val spacing = LocalSpacing.current

    val inputFolderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri -> uri?.let { viewModel.setDefaultInputFolder(it) } }

    val outputFolderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri -> uri?.let { viewModel.setDefaultOutputFolder(it) } }

    val batterySettings = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { viewModel.refreshBackgroundBuilds() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = spacing.screenPadding)
    ) {
        Spacer(Modifier.height(spacing.large))

        Text(
            text = "Settings",
            style = MaterialTheme.typography.headlineMedium
        )

        Spacer(Modifier.height(spacing.medium))

        // Appearance Section
        SettingsSection(title = "Appearance") {
            Text("Theme", style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(spacing.small))
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                ThemeMode.entries.forEachIndexed { index, mode ->
                    SegmentedButton(
                        selected = settings.themeMode == mode,
                        onClick = { viewModel.setThemeMode(mode) },
                        shape = SegmentedButtonDefaults.itemShape(
                            index = index,
                            count = ThemeMode.entries.size
                        )
                    ) {
                        Text(mode.name.lowercase().replaceFirstChar { it.uppercase() })
                    }
                }
            }
        }

        Spacer(Modifier.height(spacing.medium))

        // Build node Section
        SettingsSection(title = "Build node") {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Accept builds from FleetGuardian", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "FleetGuardian can send a project to this device, have it built here and " +
                            "collect the result. Off: this device refuses them.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = settings.remoteBuildsEnabled,
                    onCheckedChange = { viewModel.setRemoteBuildsEnabled(it) }
                )
            }
            Spacer(Modifier.height(spacing.medium))
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Builds while the app is closed", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        if (backgroundAllowed) "Allowed"
                        else "Not allowed yet. Android can pause or refuse a build that arrives while " +
                            "this app is closed until battery optimisation is turned off for it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (backgroundAllowed) {
                    Icon(
                        Icons.Default.CheckCircle,
                        contentDescription = "Allowed",
                        tint = MaterialTheme.colorScheme.tertiary
                    )
                } else {
                    Button(onClick = {
                        try {
                            batterySettings.launch(
                                Intent(
                                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:${context.packageName}")
                                )
                            )
                        } catch (_: Exception) {
                            batterySettings.launch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        }
                    }) { Text("Allow") }
                }
            }
            Spacer(Modifier.height(spacing.medium))
            Text(
                viewModel.deviceSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(Modifier.height(spacing.medium))

        // Storage Section
        SettingsSection(title = "Storage") {
            OutlinedButton(
                onClick = { inputFolderPicker.launch(null) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.FolderOpen, contentDescription = null)
                Spacer(Modifier.width(spacing.small))
                Text(settings.defaultInputFolder?.let { "Input: ${it.takeLast(30)}" } ?: "Set Default Input Folder")
            }
            Spacer(Modifier.height(spacing.small))
            OutlinedButton(
                onClick = { outputFolderPicker.launch(null) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.FolderOpen, contentDescription = null)
                Spacer(Modifier.width(spacing.small))
                Text(settings.defaultOutputFolder?.let { "Output: ${it.takeLast(30)}" } ?: "Set Default Output Folder")
            }
            Spacer(Modifier.height(spacing.medium))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Incremental File Names", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Add version numbers to output files",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = settings.incrementalFileNames,
                    onCheckedChange = { viewModel.setIncrementalFileNames(it) }
                )
            }
        }

        Spacer(Modifier.height(spacing.medium))

        // Signing Section
        SettingsSection(title = "APK signing") {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Key, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary)
                Spacer(Modifier.width(spacing.small))
                Text(
                    "Debug builds are signed by Gradle with this device's own debug key, the same " +
                        "key every time. Release builds are signed only when the project sets up " +
                        "signing itself; otherwise they come out unsigned.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(Modifier.height(spacing.medium))

        // Updates Section
        SettingsSection(title = "Updates") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(spacing.small)
            ) {
                OutlinedButton(
                    onClick = { viewModel.checkForUpdates() },
                    enabled = !isCheckingUpdates && !isApplyingUpdates,
                    modifier = Modifier.weight(1f)
                ) {
                    if (isCheckingUpdates) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Default.Update, contentDescription = null)
                    }
                    Spacer(Modifier.width(4.dp))
                    Text(if (isCheckingUpdates) "Checking..." else "Check Updates")
                }
                val hasUpdates = updateResults.any { it.hasUpdate }
                if (hasUpdates) {
                    Button(
                        onClick = { viewModel.applyAllUpdates() },
                        enabled = !isApplyingUpdates,
                        modifier = Modifier.weight(1f)
                    ) {
                        if (isApplyingUpdates) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Default.SystemUpdate, contentDescription = null)
                        }
                        Spacer(Modifier.width(4.dp))
                        Text(if (isApplyingUpdates) "Updating..." else "Update All")
                    }
                }
            }
            updateMessage?.let { msg ->
                Spacer(Modifier.height(spacing.small))
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (updateResults.any { it.hasUpdate }) {
                Spacer(Modifier.height(spacing.small))
                updateResults.filter { it.hasUpdate }.forEach { info ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = info.displayName,
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                text = "${info.currentVersion} \u2192 ${info.latestVersion}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        OutlinedButton(
                            onClick = { viewModel.applySingleUpdate(info.componentId) },
                            enabled = !isApplyingUpdates
                        ) {
                            Text("Update", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(spacing.medium))

        // Diagnostics Section
        SettingsSection(title = "Diagnostics") {
            OutlinedButton(
                onClick = onOpenErrorLog,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.AutoMirrored.Filled.Article, contentDescription = null)
                Spacer(Modifier.width(spacing.small))
                Text("Crash and error log")
            }
            Spacer(Modifier.height(spacing.small))
            Text(
                "Kept on this phone. Turn it on or off there.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(Modifier.height(spacing.medium))

        // About Section
        SettingsSection(title = "About") {
            Text("Android Compiler ${viewModel.versionName}", style = MaterialTheme.typography.bodyLarge)
            Text(
                "On-device Android project compilation",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(Modifier.height(spacing.extraLarge))
    }
}

@Composable
private fun SettingsSection(
    title: String,
    content: @Composable () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        )
    ) {
        Column(modifier = Modifier.padding(LocalSpacing.current.large)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.height(LocalSpacing.current.medium))
            content()
        }
    }
}
