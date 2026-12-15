package dev.cubewhy.freefilemanager.editor

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.cubewhy.freefilemanager.R
import dev.cubewhy.freefilemanager.ui.components.CreateFolderDialog
import dev.cubewhy.freefilemanager.ui.components.DirectoryPickerRoot
import dev.cubewhy.freefilemanager.ui.components.VfsFileBrowser
import dev.cubewhy.freefilemanager.ui.components.rememberVfsBrowserController
import dev.cubewhy.freefilemanager.ui.state.SortMode
import dev.cubewhy.freefilemanager.vfs.CreatePathCheck
import dev.cubewhy.freefilemanager.vfs.VfsManager
import dev.cubewhy.freefilemanager.vfs.VfsUri
import dev.cubewhy.freefilemanager.viewer.FileOpenerRegistry
import dev.cubewhy.freefilemanager.viewer.ThumbnailLoader
import kotlinx.coroutines.launch

@Composable
fun EditorFileInfoDialog(
    buffer: EditorBuffer,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.editor_file_info_title)) },
        text = {
            SelectionContainer {
                Column(modifier = Modifier.fillMaxWidth()) {
                    InfoField(
                        label = stringResource(R.string.editor_info_filename),
                        value = buffer.name
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    InfoField(
                        label = stringResource(R.string.editor_info_full_path),
                        value = buffer.uri.displayPath(),
                        monospace = true
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    InfoField(
                        label = stringResource(R.string.editor_info_charset),
                        value = buffer.charset.displayName
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    InfoField(
                        label = stringResource(R.string.editor_info_linebreak),
                        value = buffer.lineBreak.label
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_confirm))
            }
        }
    )
}

@Composable
private fun InfoField(
    label: String,
    value: String,
    monospace: Boolean = false
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default
        )
    }
}

@Composable
fun GotoLineDialog(
    maxLine: Int,
    currentLine: Int,
    currentColumn: Int,
    onDismiss: () -> Unit,
    onConfirm: (line: Int, column: Int) -> Unit
) {
    var lineInput by remember { mutableStateOf((currentLine + 1).toString()) }
    var colInput by remember { mutableStateOf((currentColumn + 1).toString()) }

    fun submit() {
        val targetLine = (lineInput.toIntOrNull() ?: 1).coerceIn(1, maxLine.coerceAtLeast(1)) - 1
        val targetCol = (colInput.toIntOrNull() ?: 1).coerceAtLeast(1) - 1
        onConfirm(targetLine, targetCol)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.editor_goto_line)) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = lineInput,
                    onValueChange = { s -> if (s.all { it.isDigit() }) lineInput = s },
                    label = { Text(stringResource(R.string.editor_goto_line_label, maxLine.coerceAtLeast(1))) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Next
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedTextField(
                    value = colInput,
                    onValueChange = { s -> if (s.all { it.isDigit() }) colInput = s },
                    label = { Text(stringResource(R.string.editor_goto_column_label)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Go
                    ),
                    keyboardActions = KeyboardActions(onGo = { submit() }),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { submit() }, enabled = lineInput.isNotEmpty()) {
                Text(stringResource(R.string.action_confirm))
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
fun CharsetPickerDialog(
    mode: CharsetDialogMode,
    current: CharsetOption,
    onDismiss: () -> Unit,
    onReloadWithCharset: (CharsetOption) -> Unit,
    onSaveWithCharset: (CharsetOption) -> Unit
) {
    var selected by remember(current) { mutableStateOf(current) }

    val titleRes = when (mode) {
        CharsetDialogMode.RELOAD -> R.string.editor_reload_charset
        CharsetDialogMode.SAVE -> R.string.editor_save_charset
        CharsetDialogMode.CHOOSE_ACTION -> R.string.editor_charset_choose_action
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(titleRes)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(320.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                CharsetOption.ALL.forEach { option ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                when (mode) {
                                    CharsetDialogMode.RELOAD -> onReloadWithCharset(option)
                                    CharsetDialogMode.SAVE -> onSaveWithCharset(option)
                                    CharsetDialogMode.CHOOSE_ACTION -> selected = option
                                }
                            }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = selected.id == option.id,
                            onClick = {
                                when (mode) {
                                    CharsetDialogMode.RELOAD -> onReloadWithCharset(option)
                                    CharsetDialogMode.SAVE -> onSaveWithCharset(option)
                                    CharsetDialogMode.CHOOSE_ACTION -> selected = option
                                }
                            }
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(option.displayName)
                    }
                }
            }
        },
        confirmButton = {
            if (mode == CharsetDialogMode.CHOOSE_ACTION) {
                Row {
                    TextButton(onClick = { onReloadWithCharset(selected) }) {
                        Text(stringResource(R.string.editor_reload))
                    }
                    TextButton(onClick = { onSaveWithCharset(selected) }) {
                        Text(stringResource(R.string.editor_action_save))
                    }
                }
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
fun LineBreakDialog(
    current: LineBreak,
    onDismiss: () -> Unit,
    onSelect: (LineBreak) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.editor_set_linebreak)) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                LineBreak.entries.forEach { lb ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(lb) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = lb == current, onClick = { onSelect(lb) })
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(lb.label)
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
fun SyntaxPickerDialog(
    currentSyntaxId: String,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.editor_syntax)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(340.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                SyntaxRegistry.ALL.forEach { syntax ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(syntax.id) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = syntax.id == currentSyntaxId,
                            onClick = { onSelect(syntax.id) }
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(syntax.displayName)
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
fun IndentSettingsDialog(
    current: IndentConfig,
    onAutoDetect: () -> IndentConfig,
    onDismiss: () -> Unit,
    onConfirm: (IndentConfig) -> Unit
) {
    var useTabs by remember(current) { mutableStateOf(current.useTabs) }
    var sizeInput by remember(current) { mutableStateOf(current.size.toString()) }
    var detectedHint by remember(current) { mutableStateOf<IndentConfig?>(null) }

    val parsedSize = sizeInput.toIntOrNull()
    val isValidSize = parsedSize != null && parsedSize in 1..16

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.editor_indent)) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { useTabs = !useTabs },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(checked = useTabs, onCheckedChange = { useTabs = it })
                    Text(stringResource(R.string.editor_indent_use_tabs))
                }

                Spacer(modifier = Modifier.height(10.dp))

                Text(
                    text = stringResource(R.string.editor_indent_size),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(modifier = Modifier.height(6.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(2, 4, 8).forEach { width ->
                        FilterChip(
                            selected = parsedSize == width,
                            onClick = { sizeInput = width.toString() },
                            label = { Text(width.toString()) }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                OutlinedTextField(
                    value = sizeInput,
                    onValueChange = { input ->
                        if (input.length <= 2 && input.all { it.isDigit() }) {
                            sizeInput = input
                        }
                    },
                    label = { Text(stringResource(R.string.editor_indent_custom_label)) },
                    singleLine = true,
                    isError = sizeInput.isNotEmpty() && !isValidSize,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )

                detectedHint?.let { info ->
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = if (info.useTabs) {
                            stringResource(R.string.editor_indent_detected_tabs, info.size)
                        } else {
                            stringResource(R.string.editor_indent_detected_spaces, info.size)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        },
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = {
                        val detected = onAutoDetect()
                        useTabs = detected.useTabs
                        sizeInput = detected.size.toString()
                        detectedHint = detected
                    }
                ) {
                    Text(stringResource(R.string.editor_indent_auto_detect))
                }
                Row {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.action_cancel))
                    }
                    TextButton(
                        onClick = {
                            val size = parsedSize ?: return@TextButton
                            onConfirm(IndentConfig(useTabs = useTabs, size = size))
                        },
                        enabled = isValidSize
                    ) {
                        Text(stringResource(R.string.action_confirm))
                    }
                }
            }
        },
        dismissButton = null
    )
}
@Composable
fun UnsavedChangesDialog(
    prompt: EditorDialogState.UnsavedPrompt,
    onSave: () -> Unit,
    onDiscard: () -> Unit,
    onCancel: () -> Unit
) {
    val message = if (prompt.singleFileName != null) {
        stringResource(R.string.editor_unsaved_message, prompt.singleFileName)
    } else {
        stringResource(R.string.editor_unsaved_multiple_message, prompt.dirtyBufferIds.size)
    }

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.editor_unsaved_title)) },
        text = { Text(message) },
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onCancel) {
                    Text(stringResource(R.string.action_cancel))
                }
                Row {
                    TextButton(onClick = onDiscard) {
                        Text(
                            text = stringResource(R.string.editor_action_discard),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    TextButton(onClick = onSave) {
                        Text(stringResource(R.string.editor_action_save))
                    }
                }
            }
        },
        dismissButton = null
    )
}

internal fun isValidSaveAsFileName(raw: String): Boolean {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return false
    if (trimmed == "." || trimmed == "..") return false
    if (trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains('\u0000')) return false
    return true
}

@Composable
fun SaveAsScreen(
    initialDir: VfsUri,
    initialFileName: String,
    showHidden: Boolean,
    vfsManager: VfsManager,
    openerRegistry: FileOpenerRegistry,
    thumbnailLoader: ThumbnailLoader,
    storageRoots: List<DirectoryPickerRoot> = emptyList(),
    initialSortMode: SortMode = SortMode.NAME_ASC,
    onDismiss: () -> Unit,
    onConfirm: (targetDir: VfsUri, fileName: String) -> Unit
) {
    val controller = rememberVfsBrowserController(
        initialDir = initialDir,
        showHidden = showHidden,
        vfsManager = vfsManager,
        initialSortMode = initialSortMode
    )
    val scope = rememberCoroutineScope()

    var fileName by remember(initialFileName) { mutableStateOf(initialFileName) }
    var showCreateFolderDialog by remember { mutableStateOf(false) }
    var pendingOverwriteName by remember { mutableStateOf<String?>(null) }
    var inlineError by remember { mutableStateOf<String?>(null) }
    var isCheckingTarget by remember { mutableStateOf(false) }

    val currentDir = controller.pane.uri
    val isDirWritable = vfsManager.isWritable(currentDir)
    val trimmedName = fileName.trim()
    val hasInvalidName = trimmedName.isNotEmpty() && !isValidSaveAsFileName(trimmedName)
    val canSave = isDirWritable && isValidSaveAsFileName(trimmedName) && !isCheckingTarget

    val invalidNameMsg = stringResource(R.string.rename_invalid_name)
    val targetIsDirMsg = stringResource(R.string.editor_save_as_target_is_dir)

    LaunchedEffect(currentDir, fileName) {
        inlineError = null
    }

    fun requestSave() {
        if (!canSave) return
        val targetUri = vfsManager.resolve(currentDir, trimmedName)
        scope.launch {
            isCheckingTarget = true
            try {
                val existing = runCatching { vfsManager.stat(targetUri) }.getOrNull()
                when {
                    existing == null -> {
                        val exists = runCatching { vfsManager.exists(targetUri) }.getOrDefault(false)
                        if (exists) {
                            pendingOverwriteName = trimmedName
                        } else {
                            onConfirm(currentDir, trimmedName)
                        }
                    }

                    existing.isDirectory -> {
                        inlineError = targetIsDirMsg
                    }

                    else -> {
                        pendingOverwriteName = trimmedName
                    }
                }
            } finally {
                isCheckingTarget = false
            }
        }
    }

    VfsFileBrowser(
        controller = controller,
        openerRegistry = openerRegistry,
        thumbnailLoader = thumbnailLoader,
        title = stringResource(R.string.editor_save_as_title),
        storageRoots = storageRoots,
        onDismiss = onDismiss,
        onItemClick = { node ->
            when {
                node.isBrokenSymlink -> Unit
                node.isDirectory || node.isParentEntry -> {
                    controller.navigate(node.uri, restoreScroll = node.isParentEntry)
                }

                else -> {
                    fileName = node.name
                }
            }
        },
        topBarActions = {
            IconButton(
                onClick = { showCreateFolderDialog = true },
                enabled = isDirWritable
            ) {
                Icon(
                    imageVector = Icons.Default.CreateNewFolder,
                    contentDescription = stringResource(R.string.action_new_folder)
                )
            }
        },
        bottomBar = {
            val errorText = when {
                hasInvalidName -> invalidNameMsg
                inlineError != null -> inlineError
                else -> null
            }

            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                tonalElevation = 3.dp
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .imePadding()
                        .navigationBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = fileName,
                        onValueChange = { fileName = it },
                        label = { Text(stringResource(R.string.dialog_name_label)) },
                        singleLine = true,
                        isError = errorText != null,
                        supportingText = errorText?.let { msg -> { Text(msg) } },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { requestSave() }),
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = { requestSave() },
                        enabled = canSave
                    ) {
                        Text(stringResource(R.string.editor_action_save))
                    }
                }
            }
        }
    )

    if (showCreateFolderDialog) {
        CreateFolderDialog(
            existingEntries = controller.pane.entries,
            onValidatePath = { input ->
                runCatching { vfsManager.validateCreatePath(currentDir, input) }
                    .getOrDefault(CreatePathCheck.Available)
            },
            onDismiss = { showCreateFolderDialog = false },
            onCreate = { folderName ->
                showCreateFolderDialog = false
                scope.launch {
                    runCatching {
                        vfsManager.createNestedEntry(currentDir, folderName, isDirectory = true)
                    }.onSuccess { result ->
                        controller.refresh(
                            showSpinner = false,
                            highlightUris = setOf(result.topLevelUri)
                        )
                    }.onFailure { err ->
                        inlineError = err.message ?: "Error"
                    }
                }
            }
        )
    }

    pendingOverwriteName?.let { targetName ->
        AlertDialog(
            onDismissRequest = { pendingOverwriteName = null },
            title = { Text(stringResource(R.string.editor_save_as_overwrite_title)) },
            text = {
                Text(stringResource(R.string.editor_save_as_overwrite_message, targetName))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingOverwriteName = null
                        onConfirm(currentDir, targetName)
                    }
                ) {
                    Text(
                        text = stringResource(R.string.editor_save_as_overwrite_confirm),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingOverwriteName = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}