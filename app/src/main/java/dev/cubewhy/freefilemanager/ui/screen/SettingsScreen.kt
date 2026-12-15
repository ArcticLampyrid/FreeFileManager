package dev.cubewhy.freefilemanager.ui.screen

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Update
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.cubewhy.freefilemanager.R
import dev.cubewhy.freefilemanager.backend.BackendMode
import dev.cubewhy.freefilemanager.ui.components.DirectoryPickerDialog
import dev.cubewhy.freefilemanager.ui.components.DirectoryPickerRoot
import dev.cubewhy.freefilemanager.ui.components.PredictiveBackContainer
import dev.cubewhy.freefilemanager.ui.state.BackButtonBehavior
import dev.cubewhy.freefilemanager.ui.state.PaneSide
import dev.cubewhy.freefilemanager.util.performTickHapticFeedback
import dev.cubewhy.freefilemanager.vfs.VfsManager
import dev.cubewhy.freefilemanager.vfs.VfsUri
import dev.cubewhy.freefilemanager.vfs.remote.KnownSshHost
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    selectedMode: BackendMode,
    availability: Map<BackendMode, Boolean>,
    customSuPath: String,
    leftHomeUri: VfsUri,
    rightHomeUri: VfsUri,
    showHidden: Boolean,
    vfsManager: VfsManager,
    calculateChecksumRemotely: Boolean,
    autoCheckUpdates: Boolean,
    isCheckingUpdate: Boolean,
    autoBackupOnSave: Boolean,
    autoBackupOnRemote: Boolean,
    backButtonBehavior: BackButtonBehavior,
    storageRoots: List<DirectoryPickerRoot> = emptyList(),
    remoteSearchEnabled: Boolean,
    multithreadedCompression: Boolean,
    compressionThreads: Int,
    maxCompressionThreads: Int,
    knownSshHosts: List<KnownSshHost>,
    onRemoveKnownSshHost: (String) -> Unit,
    onClearKnownSshHosts: () -> Unit,
    onMessage: (String) -> Unit,
    onSelectMode: (BackendMode) -> Unit,
    onSetCustomSuPath: (String) -> Unit,
    onSetHomeUri: (PaneSide, VfsUri) -> Unit,
    onToggleRemoteChecksum: (Boolean) -> Unit,
    onToggleAutoCheckUpdates: (Boolean) -> Unit,
    onToggleAutoBackupOnSave: (Boolean) -> Unit,
    onToggleAutoBackupOnRemote: (Boolean) -> Unit,
    onToggleRemoteSearch: (Boolean) -> Unit,
    onToggleMultithreadedCompression: (Boolean) -> Unit,
    onSetCompressionThreads: (Int) -> Unit,
    onSelectBackButtonBehavior: (BackButtonBehavior) -> Unit,
    onCheckForUpdates: () -> Unit,
    onBack: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    var showAbout by remember { mutableStateOf(false) }
    var pickingHomeForPane by remember { mutableStateOf<PaneSide?>(null) }
    var showSuPathDialog by remember { mutableStateOf(false) }
    var backBehaviorExpanded by remember { mutableStateOf(false) }
    var showKnownSshHosts by remember { mutableStateOf(false) }

    val selectedLabel = backendTitle(selectedMode)
    val selectedDesc = backendDescription(selectedMode)
    val isAvailable = availability[selectedMode] ?: (selectedMode == BackendMode.NO_ROOT)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back)
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Text(
                text = stringResource(R.string.settings_backend_section),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(12.dp))

            ExposedDropdownMenuBox(
                expanded = expanded,
                onExpandedChange = { expanded = !expanded }
            ) {
                OutlinedTextField(
                    value = selectedLabel,
                    onValueChange = {},
                    readOnly = true,
                    label = { Text(stringResource(R.string.backend_select_label)) },
                    trailingIcon = {
                        ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
                    },
                    modifier = Modifier
                        .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                        .fillMaxWidth()
                )
                ExposedDropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false }
                ) {
                    BackendMode.entries.forEach { mode ->
                        val modeAvailable = availability[mode] ?: (mode == BackendMode.NO_ROOT)
                        DropdownMenuItem(
                            text = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = backendTitle(mode),
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = if (modeAvailable) {
                                            stringResource(R.string.backend_status_available)
                                        } else {
                                            stringResource(R.string.backend_status_unavailable)
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (modeAvailable) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.error
                                        }
                                    )
                                }
                            },
                            onClick = {
                                expanded = false
                                onSelectMode(mode)
                            }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (isAvailable) {
                        stringResource(R.string.backend_status_available)
                    } else {
                        stringResource(R.string.backend_status_unavailable)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isAvailable) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    }
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = selectedDesc,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showSuPathDialog = true }
                    .padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Terminal,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_custom_su_path_title),
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = customSuPath.ifBlank {
                            stringResource(R.string.settings_custom_su_path_auto)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

            Text(
                text = stringResource(R.string.settings_home_section),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(6.dp))

            HomeDirectoryRow(
                title = stringResource(R.string.settings_home_left_pane),
                path = leftHomeUri.displayPath(),
                onClick = { pickingHomeForPane = PaneSide.LEFT }
            )

            HomeDirectoryRow(
                title = stringResource(R.string.settings_home_right_pane),
                path = rightHomeUri.displayPath(),
                onClick = { pickingHomeForPane = PaneSide.RIGHT }
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

            Text(
                text = stringResource(R.string.settings_navigation_section),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(12.dp))

            ExposedDropdownMenuBox(
                expanded = backBehaviorExpanded,
                onExpandedChange = { backBehaviorExpanded = !backBehaviorExpanded }
            ) {
                OutlinedTextField(
                    value = backBehaviorTitle(backButtonBehavior),
                    onValueChange = {},
                    readOnly = true,
                    label = { Text(stringResource(R.string.settings_back_behavior_label)) },
                    trailingIcon = {
                        ExposedDropdownMenuDefaults.TrailingIcon(expanded = backBehaviorExpanded)
                    },
                    modifier = Modifier
                        .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                        .fillMaxWidth()
                )
                ExposedDropdownMenu(
                    expanded = backBehaviorExpanded,
                    onDismissRequest = { backBehaviorExpanded = false }
                ) {
                    BackButtonBehavior.entries.forEach { behavior ->
                        DropdownMenuItem(
                            text = { Text(backBehaviorTitle(behavior)) },
                            onClick = {
                                backBehaviorExpanded = false
                                onSelectBackButtonBehavior(behavior)
                            }
                        )
                    }
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

            Text(
                text = stringResource(R.string.settings_backup_section),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(6.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleAutoBackupOnSave(!autoBackupOnSave) }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_auto_backup_title),
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.settings_auto_backup_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = autoBackupOnSave,
                    onCheckedChange = onToggleAutoBackupOnSave
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = autoBackupOnSave) {
                        onToggleAutoBackupOnRemote(!autoBackupOnRemote)
                    }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_auto_backup_remote_title),
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (autoBackupOnSave) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        }
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.settings_auto_backup_remote_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (autoBackupOnSave) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                        }
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = autoBackupOnRemote,
                    enabled = autoBackupOnSave,
                    onCheckedChange = onToggleAutoBackupOnRemote
                )
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

            Text(
                text = stringResource(R.string.settings_checksum_section),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(6.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleRemoteChecksum(!calculateChecksumRemotely) }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_remote_checksum_title),
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.settings_remote_checksum_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = calculateChecksumRemotely,
                    onCheckedChange = onToggleRemoteChecksum
                )
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

            Text(
                text = stringResource(R.string.settings_search_section),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(6.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleRemoteSearch(!remoteSearchEnabled) }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_remote_search_title),
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.settings_remote_search_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = remoteSearchEnabled,
                    onCheckedChange = onToggleRemoteSearch
                )
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

            Text(
                text = stringResource(R.string.settings_compression_section),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(6.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleMultithreadedCompression(!multithreadedCompression) }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_multithreaded_compression_title),
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.settings_multithreaded_compression_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = multithreadedCompression,
                    onCheckedChange = onToggleMultithreadedCompression
                )
            }

            if (maxCompressionThreads >= 2) {
                val haptic = LocalHapticFeedback.current
                val clampedThreads = compressionThreads.coerceIn(2, maxCompressionThreads)

                AnimatedVisibility(
                    visible = multithreadedCompression,
                    enter = expandVertically(
                        animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing),
                        expandFrom = Alignment.Top
                    ) + fadeIn(animationSpec = tween(durationMillis = 120)),
                    exit = shrinkVertically(
                        animationSpec = tween(durationMillis = 140, easing = FastOutSlowInEasing),
                        shrinkTowards = Alignment.Top
                    ) + fadeOut(animationSpec = tween(durationMillis = 100))
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp, bottom = 8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.settings_compression_threads_title),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            AnimatedContent(
                                targetState = clampedThreads,
                                transitionSpec = {
                                    val direction = if (targetState >= initialState) 1 else -1
                                    (slideInVertically(
                                        animationSpec = tween(
                                            durationMillis = 160,
                                            easing = FastOutSlowInEasing
                                        )
                                    ) { fullHeight -> direction * fullHeight } +
                                            fadeIn(animationSpec = tween(durationMillis = 140)))
                                        .togetherWith(
                                            slideOutVertically(
                                                animationSpec = tween(
                                                    durationMillis = 160,
                                                    easing = FastOutSlowInEasing
                                                )
                                            ) { fullHeight -> -direction * fullHeight } +
                                                    fadeOut(animationSpec = tween(durationMillis = 120))
                                        )
                                        .using(SizeTransform(clip = true))
                                },
                                label = "compression_threads_text"
                            ) { count ->
                                Text(
                                    text = stringResource(
                                        R.string.settings_compression_threads_value,
                                        count
                                    ),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        Slider(
                            value = clampedThreads.toFloat(),
                            onValueChange = { raw ->
                                val nextThreads = raw.roundToInt().coerceIn(2, maxCompressionThreads)
                                if (nextThreads != clampedThreads) {
                                    haptic.performTickHapticFeedback()
                                    onSetCompressionThreads(nextThreads)
                                }
                            },
                            valueRange = 2f..maxCompressionThreads.toFloat(),
                            steps = (maxCompressionThreads - 3).coerceAtLeast(0),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

            Text(
                text = stringResource(R.string.settings_security_section),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(6.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showKnownSshHosts = true }
                    .padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Fingerprint,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.ssh_known_hosts_title),
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = if (knownSshHosts.isEmpty()) {
                            stringResource(R.string.ssh_known_hosts_empty)
                        } else {
                            stringResource(R.string.ssh_known_hosts_count, knownSshHosts.size)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

            Text(
                text = stringResource(R.string.settings_update_section),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(6.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleAutoCheckUpdates(!autoCheckUpdates) }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_auto_update_title),
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.settings_auto_update_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = autoCheckUpdates,
                    onCheckedChange = onToggleAutoCheckUpdates
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !isCheckingUpdate) { onCheckForUpdates() }
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Update,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_check_update_now),
                        style = MaterialTheme.typography.bodyLarge
                    )
                    if (isCheckingUpdate) {
                        Text(
                            text = stringResource(R.string.update_checking),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (isCheckingUpdate) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showAbout = true }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_about),
                        style = MaterialTheme.typography.titleSmall
                    )
                    Text(
                        text = stringResource(R.string.settings_about_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (showAbout) {
            PredictiveBackContainer(onBack = { showAbout = false }) {
                AboutScreen(onBack = { showAbout = false })
            }
        }

        if (showKnownSshHosts) {
            PredictiveBackContainer(onBack = { showKnownSshHosts = false }) {
                SshKnownHostsScreen(
                    hosts = knownSshHosts,
                    onRemoveHost = onRemoveKnownSshHost,
                    onClearAll = onClearKnownSshHosts,
                    onMessage = onMessage,
                    onBack = { showKnownSshHosts = false }
                )
            }
        }

        pickingHomeForPane?.let { targetPane ->
            val initialDir = if (targetPane == PaneSide.LEFT) leftHomeUri else rightHomeUri
            DirectoryPickerDialog(
                initialDir = initialDir,
                showHidden = showHidden,
                vfsManager = vfsManager,
                requireWritable = false,
                storageRoots = storageRoots,
                onDismiss = { pickingHomeForPane = null },
                onSelect = { selectedUri ->
                    pickingHomeForPane = null
                    onSetHomeUri(targetPane, selectedUri)
                }
            )
        }

        if (showSuPathDialog) {
            var draft by remember(customSuPath) { mutableStateOf(customSuPath) }
            AlertDialog(
                onDismissRequest = { showSuPathDialog = false },
                title = { Text(stringResource(R.string.settings_custom_su_path_title)) },
                text = {
                    Column {
                        OutlinedTextField(
                            value = draft,
                            onValueChange = { draft = it },
                            singleLine = true,
                            label = { Text(stringResource(R.string.settings_custom_su_path_label)) },
                            placeholder = { Text(stringResource(R.string.settings_custom_su_path_hint)) },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = stringResource(R.string.settings_custom_su_path_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showSuPathDialog = false
                            onSetCustomSuPath(draft)
                        }
                    ) {
                        Text(stringResource(R.string.action_confirm))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showSuPathDialog = false }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            )
        }
    }
}

@Composable
private fun backBehaviorTitle(behavior: BackButtonBehavior): String = when (behavior) {
    BackButtonBehavior.HISTORY_STACK -> stringResource(R.string.settings_back_behavior_history)
    BackButtonBehavior.PARENT_DIRECTORY -> stringResource(R.string.settings_back_behavior_parent)
}

@Composable
private fun HomeDirectoryRow(
    title: String,
    path: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Default.Home,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = path,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun backendTitle(mode: BackendMode): String = when (mode) {
    BackendMode.NO_ROOT -> stringResource(R.string.backend_no_root)
    BackendMode.ROOT -> stringResource(R.string.backend_root)
    BackendMode.SHIZUKU -> stringResource(R.string.backend_shizuku)
}

@Composable
private fun backendDescription(mode: BackendMode): String = when (mode) {
    BackendMode.NO_ROOT -> stringResource(R.string.backend_no_root_desc)
    BackendMode.ROOT -> stringResource(R.string.backend_root_desc)
    BackendMode.SHIZUKU -> stringResource(R.string.backend_shizuku_desc)
}