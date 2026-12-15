package dev.cubewhy.freefilemanager.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.cubewhy.freefilemanager.R
import dev.cubewhy.freefilemanager.archive.ArchiveBackend
import dev.cubewhy.freefilemanager.archive.CompressionAlgorithm
import dev.cubewhy.freefilemanager.archive.CompressionLevelSpec
import dev.cubewhy.freefilemanager.task.ActiveTaskState
import dev.cubewhy.freefilemanager.ui.state.SortMode
import dev.cubewhy.freefilemanager.util.ByteSizeFormatter
import dev.cubewhy.freefilemanager.util.performTickHapticFeedback
import dev.cubewhy.freefilemanager.vfs.CreatePathCheck
import dev.cubewhy.freefilemanager.vfs.VfsNode
import dev.cubewhy.freefilemanager.viewer.FileOpener
import dev.cubewhy.freefilemanager.viewer.FileOpenerRegistry
import dev.cubewhy.freefilemanager.viewer.ThumbnailLoader
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

@Composable
fun ConfirmDeleteDialog(
    targets: List<VfsNode>,
    openerRegistry: FileOpenerRegistry? = null,
    thumbnailLoader: ThumbnailLoader? = null,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    val sortedTargets = remember(targets) {
        targets.sortedWith(
            compareBy<VfsNode> { !it.isDirectory }.thenBy { it.name.lowercase(java.util.Locale.US) }
        )
    }
    val hasFolders = remember(sortedTargets) { sortedTargets.any { it.isDirectory } }
    val totalKnownFileSize = remember(sortedTargets) {
        sortedTargets.filterNot { it.isDirectory }.sumOf { it.size.coerceAtLeast(0L) }
    }
    val hasMixedParents = remember(sortedTargets) {
        sortedTargets.map { it.uri.displayPath().substringBeforeLast('/', "") }.distinct().size > 1
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.action_delete)) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = if (sortedTargets.size == 1) {
                        stringResource(R.string.dialog_delete_summary_single)
                    } else {
                        stringResource(R.string.dialog_delete_summary_multiple, sortedTargets.size)
                    },
                    style = MaterialTheme.typography.bodyMedium
                )

                if (hasFolders) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.dialog_delete_folder_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                if (totalKnownFileSize > 0L && sortedTargets.size > 1) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = ByteSizeFormatter.format(totalKnownFileSize),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp)
                            .padding(vertical = 4.dp)
                    ) {
                        items(sortedTargets, key = { it.uri.toUriString() }) { node ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (openerRegistry != null && thumbnailLoader != null) {
                                    FileNodeIcon(
                                        node = node,
                                        openerRegistry = openerRegistry,
                                        thumbnailLoader = thumbnailLoader,
                                        size = 24.dp
                                    )
                                } else {
                                    val opener = remember(node.uri, node.name, node.isDirectory, openerRegistry) {
                                        if (node.isDirectory) null else openerRegistry?.findDefaultOpener(node)
                                    }
                                    val icon = if (node.isDirectory) {
                                        Icons.Default.Folder
                                    } else {
                                        opener?.fileIcon ?: Icons.AutoMirrored.Filled.InsertDriveFile
                                    }
                                    val tint = if (node.isDirectory) {
                                        Color(0xFFFFB300)
                                    } else {
                                        opener?.fileIconTint ?: MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                    Icon(
                                        imageVector = icon,
                                        contentDescription = null,
                                        tint = tint,
                                        modifier = Modifier.size(24.dp)
                                    )
                                }

                                Spacer(modifier = Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = node.name,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val subtitle = buildString {
                                        append(
                                            if (node.isDirectory) {
                                                stringResource(R.string.dialog_delete_item_folder)
                                            } else {
                                                ByteSizeFormatter.format(node.size.coerceAtLeast(0L))
                                            }
                                        )
                                        if (hasMixedParents) {
                                            val parent = node.uri.displayPath().substringBeforeLast('/', "")
                                            if (parent.isNotEmpty()) {
                                                append(" · ")
                                                append(parent)
                                            }
                                        }
                                    }
                                    Text(
                                        text = subtitle,
                                        fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    text = stringResource(R.string.action_delete),
                    color = MaterialTheme.colorScheme.error
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

@Composable
fun OpenWithDialog(
    node: VfsNode,
    openers: List<FileOpener>,
    onDismiss: () -> Unit,
    onSelectOpener: (FileOpener) -> Unit,
    onOpenWithSystem: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${stringResource(R.string.dialog_open_with_title)}: ${node.name}") },
        text = {
            Column {
                OpenWithRow(
                    icon = Icons.AutoMirrored.Filled.OpenInNew,
                    label = stringResource(R.string.action_open_system),
                    onClick = onOpenWithSystem
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                openers.forEach { opener ->
                    OpenWithRow(
                        icon = opener.icon,
                        label = stringResource(opener.labelRes),
                        onClick = { onSelectOpener(opener) }
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

@Composable
private fun OpenWithRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
fun CompressDialog(
    defaultName: String,
    backends: List<ArchiveBackend>,
    onDismiss: () -> Unit,
    onConfirm: (
        backend: ArchiveBackend,
        name: String,
        algorithm: CompressionAlgorithm,
        compressionLevel: Int?,
        password: String?,
        splitSizeBytes: Long?
    ) -> Unit
) {
    if (backends.isEmpty()) return

    var name by remember { mutableStateOf(defaultName) }
    var selectedBackend by remember { mutableStateOf(backends.first()) }
    var selectedAlgorithm by remember(selectedBackend) {
        mutableStateOf(
            selectedBackend.capabilities.compression?.defaultAlgorithm
                ?: CompressionAlgorithm.STORE
        )
    }

    val caps = selectedBackend.capabilities.compression ?: return
    val levelSpec = selectedBackend.compressionLevelSpec(selectedAlgorithm)
    var compressionLevel by remember(selectedBackend, selectedAlgorithm) {
        mutableIntStateOf(levelSpec?.defaultLevel ?: 0)
    }

    var advancedExpanded by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var confirmPassword by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    var splitSizeMb by remember { mutableStateOf("") }

    val hasAdvancedOptions =
        caps.supportsPassword ||
                caps.supportsSplit ||
                caps.supportedAlgorithms.size > 1 ||
                levelSpec != null
    val isPasswordValid =
        !caps.supportsPassword || passwordVisible || password == confirmPassword

    val arrowRotation by animateFloatAsState(
        targetValue = if (advancedExpanded) 180f else 0f,
        animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing),
        label = "advanced_arrow_rotation"
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dialog_compress_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.dialog_archive_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(12.dp))

                ArchiveFormatDropdown(
                    selectedBackend = selectedBackend,
                    backends = backends,
                    onSelectBackend = { backend ->
                        selectedBackend = backend
                        selectedAlgorithm =
                            backend.capabilities.compression?.defaultAlgorithm
                                ?: CompressionAlgorithm.STORE
                    }
                )

                if (hasAdvancedOptions) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { advancedExpanded = !advancedExpanded }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.compress_advanced),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f)
                        )
                        Icon(
                            imageVector = Icons.Default.ExpandMore,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.rotate(arrowRotation)
                        )
                    }

                    AnimatedVisibility(
                        visible = advancedExpanded,
                        enter = expandVertically(
                            animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing),
                            expandFrom = Alignment.Top
                        ) + fadeIn(animationSpec = tween(durationMillis = 120)),
                        exit = shrinkVertically(
                            animationSpec = tween(durationMillis = 140, easing = FastOutSlowInEasing),
                            shrinkTowards = Alignment.Top
                        ) + fadeOut(animationSpec = tween(durationMillis = 100))
                    ) {
                        AnimatedVisibility(
                            visible = advancedExpanded,
                            enter = expandVertically(
                                animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing),
                                expandFrom = Alignment.Top
                            ) + fadeIn(animationSpec = tween(durationMillis = 120)),
                            exit = shrinkVertically(
                                animationSpec = tween(durationMillis = 140, easing = FastOutSlowInEasing),
                                shrinkTowards = Alignment.Top
                            ) + fadeOut(animationSpec = tween(durationMillis = 100))
                        ) {
                            CompressAdvancedOptions(
                                supportedAlgorithms = caps.supportedAlgorithms,
                                selectedAlgorithm = selectedAlgorithm,
                                onSelectAlgorithm = { selectedAlgorithm = it },
                                levelScopeKey = selectedBackend.id to selectedAlgorithm,
                                levelSpec = levelSpec,
                                compressionLevel = compressionLevel,
                                onCompressionLevelChange = { compressionLevel = it },
                                supportsPassword = caps.supportsPassword,
                                password = password,
                                onPasswordChange = { password = it },
                                confirmPassword = confirmPassword,
                                onConfirmPasswordChange = { confirmPassword = it },
                                passwordVisible = passwordVisible,
                                onPasswordVisibleChange = { passwordVisible = it },
                                supportsSplit = caps.supportsSplit,
                                splitSizeMb = splitSizeMb,
                                onSplitSizeChange = { input ->
                                    if (input.all { it.isDigit() }) splitSizeMb = input
                                }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val resolvedLevel = levelSpec?.let { spec ->
                        compressionLevel.coerceIn(spec.min, spec.max)
                    }
                    val pwd = if (caps.supportsPassword && password.isNotEmpty()) password else null
                    val splitBytes = if (caps.supportsSplit) {
                        splitSizeMb.toLongOrNull()?.takeIf { it > 0L }?.times(1024L * 1024L)
                    } else {
                        null
                    }
                    onConfirm(selectedBackend, name, selectedAlgorithm, resolvedLevel, pwd, splitBytes)
                },
                enabled = name.isNotBlank() && isPasswordValid
            ) {
                Text(stringResource(R.string.action_compress))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ArchiveFormatDropdown(
    selectedBackend: ArchiveBackend,
    backends: List<ArchiveBackend>,
    onSelectBackend: (ArchiveBackend) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = !expanded }
    ) {
        OutlinedTextField(
            value = selectedBackend.displayName,
            onValueChange = {},
            readOnly = true,
            label = { Text(stringResource(R.string.dialog_archive_format)) },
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
            backends.forEach { backend ->
                DropdownMenuItem(
                    text = { Text(backend.displayName) },
                    onClick = {
                        onSelectBackend(backend)
                        expanded = false
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CompressAdvancedOptions(
    supportedAlgorithms: List<CompressionAlgorithm>,
    selectedAlgorithm: CompressionAlgorithm,
    onSelectAlgorithm: (CompressionAlgorithm) -> Unit,
    levelScopeKey: Any,
    levelSpec: CompressionLevelSpec?,
    compressionLevel: Int,
    onCompressionLevelChange: (Int) -> Unit,
    supportsPassword: Boolean,
    password: String,
    onPasswordChange: (String) -> Unit,
    confirmPassword: String,
    onConfirmPasswordChange: (String) -> Unit,
    passwordVisible: Boolean,
    onPasswordVisibleChange: (Boolean) -> Unit,
    supportsSplit: Boolean,
    splitSizeMb: String,
    onSplitSizeChange: (String) -> Unit
) {
    var algorithmExpanded by remember { mutableStateOf(false) }

    Column(modifier = Modifier.padding(top = 6.dp)) {
        if (supportedAlgorithms.size > 1) {
            ExposedDropdownMenuBox(
                expanded = algorithmExpanded,
                onExpandedChange = { algorithmExpanded = !algorithmExpanded }
            ) {
                OutlinedTextField(
                    value = selectedAlgorithm.label,
                    onValueChange = {},
                    readOnly = true,
                    label = { Text(stringResource(R.string.compress_algorithm)) },
                    trailingIcon = {
                        ExposedDropdownMenuDefaults.TrailingIcon(expanded = algorithmExpanded)
                    },
                    modifier = Modifier
                        .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                        .fillMaxWidth()
                )
                ExposedDropdownMenu(
                    expanded = algorithmExpanded,
                    onDismissRequest = { algorithmExpanded = false }
                ) {
                    supportedAlgorithms.forEach { algo ->
                        DropdownMenuItem(
                            text = { Text(algo.label) },
                            onClick = {
                                onSelectAlgorithm(algo)
                                algorithmExpanded = false
                            }
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
        }

        if (levelSpec != null) {
            val haptic = LocalHapticFeedback.current
            val clampedLevel = compressionLevel.coerceIn(levelSpec.min, levelSpec.max)

            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.compress_level),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    key(levelScopeKey) {
                        AnimatedContent(
                            targetState = clampedLevel,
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
                            label = "compression_level_text"
                        ) { level ->
                            val ratio = (level - levelSpec.min).toFloat() /
                                    (levelSpec.max - levelSpec.min).toFloat()
                            val tierLabel = when {
                                level == levelSpec.min || ratio <= 0.15f ->
                                    stringResource(R.string.compress_level_fastest)
                                ratio < 0.45f ->
                                    stringResource(R.string.compress_level_fast)
                                ratio < 0.70f ->
                                    stringResource(R.string.compress_level_normal)
                                level < levelSpec.max ->
                                    stringResource(R.string.compress_level_high)
                                else ->
                                    stringResource(R.string.compress_level_max)
                            }
                            Text(
                                text = stringResource(
                                    R.string.compress_level_value,
                                    tierLabel,
                                    level
                                ),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
                Slider(
                    value = clampedLevel.toFloat(),
                    onValueChange = { raw ->
                        val nextLevel = raw.roundToInt().coerceIn(levelSpec.min, levelSpec.max)
                        if (nextLevel != clampedLevel) {
                            haptic.performTickHapticFeedback()
                            onCompressionLevelChange(nextLevel)
                        }
                    },
                    valueRange = levelSpec.min.toFloat()..levelSpec.max.toFloat(),
                    steps = levelSpec.steps,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
        }

        if (supportsPassword) {
            val showMismatchError =
                !passwordVisible && confirmPassword.isNotEmpty() && password != confirmPassword

            OutlinedTextField(
                value = password,
                onValueChange = onPasswordChange,
                label = { Text(stringResource(R.string.compress_password)) },
                singleLine = true,
                visualTransformation = if (passwordVisible) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = if (passwordVisible && !supportsSplit) {
                        ImeAction.Done
                    } else {
                        ImeAction.Next
                    }
                ),
                trailingIcon = {
                    IconButton(onClick = { onPasswordVisibleChange(!passwordVisible) }) {
                        Icon(
                            imageVector = if (passwordVisible) {
                                Icons.Default.VisibilityOff
                            } else {
                                Icons.Default.Visibility
                            },
                            contentDescription = stringResource(
                                if (passwordVisible) {
                                    R.string.compress_hide_password
                                } else {
                                    R.string.compress_show_password
                                }
                            )
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )

            AnimatedVisibility(
                visible = !passwordVisible,
                enter = expandVertically(
                    animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing),
                    expandFrom = Alignment.Top
                ) + fadeIn(animationSpec = tween(durationMillis = 120)),
                exit = shrinkVertically(
                    animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing),
                    shrinkTowards = Alignment.Top
                ) + fadeOut(animationSpec = tween(durationMillis = 100))
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = confirmPassword,
                        onValueChange = onConfirmPasswordChange,
                        label = { Text(stringResource(R.string.compress_confirm_password)) },
                        singleLine = true,
                        isError = showMismatchError,
                        supportingText = if (showMismatchError) {
                            { Text(stringResource(R.string.compress_password_mismatch)) }
                        } else {
                            null
                        },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            imeAction = if (supportsSplit) ImeAction.Next else ImeAction.Done
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
        }

        if (supportsSplit) {
            OutlinedTextField(
                value = splitSizeMb,
                onValueChange = onSplitSizeChange,
                label = { Text(stringResource(R.string.compress_split_size_mb)) },
                placeholder = { Text(stringResource(R.string.compress_split_hint)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Done
                ),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
fun TaskProgressDialog(
    task: ActiveTaskState,
    onHide: () -> Unit,
    onCancel: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onHide,
        title = { Text(task.title) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (task.currentItem.isNotEmpty()) {
                    Text(
                        text = task.currentItem,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                }
                if (task.isIndeterminate) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(
                        progress = { task.progressFraction },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "${task.progressPercent}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onHide) {
                Text(stringResource(R.string.action_hide))
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

@Composable
fun SortDialog(
    current: SortMode,
    onDismiss: () -> Unit,
    onSelect: (SortMode) -> Unit
) {
    val items = listOf(
        SortMode.NAME_ASC to stringResource(R.string.sort_name_asc),
        SortMode.NAME_DESC to stringResource(R.string.sort_name_desc),
        SortMode.SIZE_DESC to stringResource(R.string.sort_size_desc),
        SortMode.DATE_DESC to stringResource(R.string.sort_date_desc)
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dialog_sort_title)) },
        text = {
            Column {
                items.forEach { (mode, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(mode) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = current == mode, onClick = { onSelect(mode) })
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = label)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

@Composable
fun CreateEntryDialog(
    existingEntries: List<VfsNode>,
    onValidatePath: suspend (String) -> CreatePathCheck,
    onDismiss: () -> Unit,
    onCreate: (name: String, isDirectory: Boolean) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var asyncCheck by remember { mutableStateOf<CreatePathCheck?>(null) }

    val trimmed = name.trim()
    val hasTrailingSlash = trimmed.endsWith("/")

    val localCheck = remember(trimmed, existingEntries) {
        if (trimmed.isEmpty()) {
            CreatePathCheck.Empty
        } else if (trimmed.startsWith("/") || trimmed.contains('\\') || trimmed.contains('\u0000')) {
            CreatePathCheck.InvalidPath
        } else {
            val withoutTrailing = trimmed.trimEnd('/')
            val segments =
                if (withoutTrailing.isEmpty()) emptyList() else withoutTrailing.split('/')
            if (segments.isEmpty() || segments.any { it.isEmpty() || it == "." || it == ".." }) {
                CreatePathCheck.InvalidPath
            } else {
                val firstExisting = existingEntries.firstOrNull {
                    !it.isParentEntry && it.name == segments.first()
                }
                when {
                    segments.size == 1 && firstExisting != null -> {
                        if (firstExisting.isDirectory) CreatePathCheck.TargetDirectoryExists
                        else CreatePathCheck.TargetFileExists
                    }

                    segments.size > 1 && firstExisting != null && !firstExisting.isDirectory -> {
                        CreatePathCheck.IntermediateIsFile(segments.first())
                    }

                    else -> null
                }
            }
        }
    }

    LaunchedEffect(trimmed, localCheck) {
        if (localCheck != null) {
            asyncCheck = localCheck
            return@LaunchedEffect
        }
        asyncCheck = null
        kotlinx.coroutines.delay(120L.milliseconds)
        asyncCheck = onValidatePath(trimmed)
    }

    val effectiveCheck = localCheck ?: asyncCheck ?: CreatePathCheck.Available
    val canCreateFile = !hasTrailingSlash && effectiveCheck == CreatePathCheck.Available
    val canCreateFolder = effectiveCheck == CreatePathCheck.Available ||
            effectiveCheck == CreatePathCheck.TargetDirectoryExists

    val isError = effectiveCheck is CreatePathCheck.InvalidPath ||
            effectiveCheck is CreatePathCheck.TargetFileExists ||
            effectiveCheck is CreatePathCheck.IntermediateIsFile

    val supportingMessage = when (effectiveCheck) {
        CreatePathCheck.Empty, CreatePathCheck.Available -> null
        CreatePathCheck.InvalidPath -> stringResource(R.string.create_error_invalid_path)
        CreatePathCheck.TargetFileExists -> stringResource(R.string.create_error_file_exists)
        CreatePathCheck.TargetDirectoryExists -> stringResource(R.string.create_error_folder_exists_for_file)
        is CreatePathCheck.IntermediateIsFile -> stringResource(
            R.string.create_error_intermediate_is_file,
            effectiveCheck.segment
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dialog_new_title)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.dialog_name_label)) },
                placeholder = { Text(stringResource(R.string.create_path_hint)) },
                singleLine = true,
                isError = isError,
                supportingText = supportingMessage?.let { msg -> { Text(msg) } },
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.action_cancel))
                }
                Row {
                    TextButton(
                        onClick = { onCreate(name, false) },
                        enabled = canCreateFile
                    ) {
                        Text(stringResource(R.string.dialog_new_file))
                    }
                    TextButton(
                        onClick = { onCreate(name, true) },
                        enabled = canCreateFolder
                    ) {
                        Text(stringResource(R.string.dialog_new_folder))
                    }
                }
            }
        },
        dismissButton = null
    )
}

@Composable
fun CreateFolderDialog(
    existingEntries: List<VfsNode>,
    onValidatePath: suspend (String) -> CreatePathCheck,
    onDismiss: () -> Unit,
    onCreate: (name: String) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var asyncCheck by remember { mutableStateOf<CreatePathCheck?>(null) }

    val trimmed = name.trim()

    val localCheck = remember(trimmed, existingEntries) {
        if (trimmed.isEmpty()) {
            CreatePathCheck.Empty
        } else if (trimmed.startsWith("/") || trimmed.contains('\\') || trimmed.contains('\u0000')) {
            CreatePathCheck.InvalidPath
        } else {
            val withoutTrailing = trimmed.trimEnd('/')
            val segments =
                if (withoutTrailing.isEmpty()) emptyList() else withoutTrailing.split('/')
            if (segments.isEmpty() || segments.any { it.isEmpty() || it == "." || it == ".." }) {
                CreatePathCheck.InvalidPath
            } else {
                val firstExisting = existingEntries.firstOrNull {
                    !it.isParentEntry && it.name == segments.first()
                }
                when {
                    segments.size == 1 && firstExisting != null -> {
                        if (firstExisting.isDirectory) CreatePathCheck.TargetDirectoryExists
                        else CreatePathCheck.TargetFileExists
                    }

                    segments.size > 1 && firstExisting != null && !firstExisting.isDirectory -> {
                        CreatePathCheck.IntermediateIsFile(segments.first())
                    }

                    else -> null
                }
            }
        }
    }

    LaunchedEffect(trimmed, localCheck) {
        if (localCheck != null) {
            asyncCheck = localCheck
            return@LaunchedEffect
        }
        asyncCheck = null
        kotlinx.coroutines.delay(120L.milliseconds)
        asyncCheck = onValidatePath(trimmed)
    }

    val effectiveCheck = localCheck ?: asyncCheck ?: CreatePathCheck.Available
    val canCreate = effectiveCheck == CreatePathCheck.Available

    val isError = effectiveCheck is CreatePathCheck.InvalidPath ||
            effectiveCheck is CreatePathCheck.TargetFileExists ||
            effectiveCheck is CreatePathCheck.TargetDirectoryExists ||
            effectiveCheck is CreatePathCheck.IntermediateIsFile

    val supportingMessage = when (effectiveCheck) {
        CreatePathCheck.Empty, CreatePathCheck.Available -> null
        CreatePathCheck.InvalidPath -> stringResource(R.string.create_error_invalid_path)
        CreatePathCheck.TargetFileExists -> stringResource(R.string.create_error_file_exists)
        CreatePathCheck.TargetDirectoryExists -> stringResource(R.string.editor_save_as_target_is_dir)
        is CreatePathCheck.IntermediateIsFile -> stringResource(
            R.string.create_error_intermediate_is_file,
            effectiveCheck.segment
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.action_new_folder)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.dialog_name_label)) },
                singleLine = true,
                isError = isError,
                supportingText = supportingMessage?.let { msg -> { Text(msg) } },
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onCreate(trimmed) },
                enabled = canCreate
            ) {
                Text(stringResource(R.string.action_create))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}