package dev.cubewhy.freefilemanager.editor

import android.graphics.Typeface
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FormatIndentIncrease
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.automirrored.filled.WrapText
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FindReplace
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.SaveAs
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SubdirectoryArrowLeft
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.cubewhy.freefilemanager.R
import dev.cubewhy.freefilemanager.ui.components.DirectoryPickerRoot
import dev.cubewhy.freefilemanager.ui.state.SortMode
import dev.cubewhy.freefilemanager.vfs.VfsManager
import dev.cubewhy.freefilemanager.vfs.VfsUri
import dev.cubewhy.freefilemanager.viewer.FileOpenerRegistry
import dev.cubewhy.freefilemanager.viewer.ThumbnailLoader
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.event.SelectionChangeEvent
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.EditorSearcher
import kotlinx.coroutines.launch
import java.util.regex.Pattern

@Composable
fun TextEditorScreen(
    session: TextEditorSession,
    vfsManager: VfsManager,
    openerRegistry: FileOpenerRegistry,
    thumbnailLoader: ThumbnailLoader,
    showHidden: Boolean,
    fallbackSaveDir: VfsUri,
    storageRoots: List<DirectoryPickerRoot> = emptyList(),
    initialSortMode: SortMode = SortMode.NAME_ASC
) {
    val uiState by session.state.collectAsState()
    val activeBuffer = uiState.activeBuffer
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    val savedMsg = stringResource(R.string.msg_saved)
    val savedAllMsg = stringResource(R.string.editor_saved_all)

    var toolbarMenuExpanded by remember { mutableStateOf(false) }
    var drawerMenuExpanded by remember { mutableStateOf(false) }

    var editorRef by remember { mutableStateOf<CodeEditor?>(null) }
    var boundTarget by remember { mutableStateOf<Triple<CodeEditor, String, Long>?>(null) }
    val isBindingContent = remember { mutableStateOf(false) }
    val latestActiveBuffer by rememberUpdatedState(activeBuffer)

    val isDark = isSystemInDarkTheme()
    val colorSchemeColors = MaterialTheme.colorScheme
    val soraColorScheme = remember(isDark, colorSchemeColors) {
        EditorColorSchemeFactory.create(
            isDark = isDark,
            surfaceArgb = colorSchemeColors.surface.toArgb(),
            surfaceContainerArgb = colorSchemeColors.surfaceContainer.toArgb(),
            onSurfaceArgb = colorSchemeColors.onSurface.toArgb(),
            onSurfaceVariantArgb = colorSchemeColors.onSurfaceVariant.toArgb(),
            primaryArgb = colorSchemeColors.primary.toArgb(),
            outlineVariantArgb = colorSchemeColors.outlineVariant.toArgb()
        )
    }

    var searchQuery by remember { mutableStateOf("") }
    var replaceQuery by remember { mutableStateOf("") }
    var searchMatchCase by remember { mutableStateOf(false) }
    var searchRegex by remember { mutableStateOf(false) }
    var showReplaceRow by remember { mutableStateOf(false) }

    fun snapshotCurrentEditorToSession() {
        val editor = editorRef ?: return
        val buf = latestActiveBuffer ?: return
        if (buf.isLoading) return
        val cursor = editor.cursor
        session.updateCursorAndScroll(
            bufferId = buf.id,
            line = cursor.rightLine,
            column = cursor.rightColumn,
            leftLine = cursor.leftLine,
            leftColumn = cursor.leftColumn,
            rightLine = cursor.rightLine,
            rightColumn = cursor.rightColumn,
            selectedChars = (cursor.right - cursor.left).coerceAtLeast(0),
            scrollX = editor.offsetX,
            scrollY = editor.offsetY,
            recordJumpIfFar = false
        )
    }

    fun jumpToLocation(line: Int, column: Int) {
        val editor = editorRef ?: return
        val maxLine = (editor.text.lineCount - 1).coerceAtLeast(0)
        val safeLine = line.coerceIn(0, maxLine)
        val maxCol = editor.text.getColumnCount(safeLine)
        val safeCol = column.coerceIn(0, maxCol)
        isBindingContent.value = true
        try {
            editor.setSelection(safeLine, safeCol)
        } finally {
            isBindingContent.value = false
        }
        snapshotCurrentEditorToSession()
    }

    var searchWholeWord by remember { mutableStateOf(false) }

    fun runEditorSearch(
        query: String,
        matchCase: Boolean,
        wholeWord: Boolean,
        useRegex: Boolean
    ) {
        val editor = editorRef ?: return
        if (query.isEmpty()) {
            editor.searcher.stopSearch()
            return
        }
        runCatching {
            val effectiveRegex = useRegex || wholeWord
            val effectiveQuery = when {
                wholeWord && useRegex -> "(?<!\\w)(?:$query)(?!\\w)"
                wholeWord -> "(?<!\\w)${Pattern.quote(query)}(?!\\w)"
                else -> query
            }
            val options = EditorSearcher.SearchOptions(!matchCase, effectiveRegex)
            editor.searcher.search(effectiveQuery, options)
        }
    }

    val density = LocalDensity.current
    val view = LocalView.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val configuration = LocalConfiguration.current

    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val statusTopPx = WindowInsets.statusBars.getTop(density)
    val screenHeightPx = with(density) { LocalWindowInfo.current.containerDpSize.height.toPx() }
    val toolbarMenuMaxHeight = with(density) {
        ((screenHeightPx - imeBottomPx - statusTopPx - 72.dp.toPx())
            .coerceAtLeast(180.dp.toPx())).toDp()
    }

    fun hideSoftKeyboard() {
        keyboardController?.hide()
        val imm = view.context.getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        snapshotCurrentEditorToSession()
        session.persistNow()
    }

    LaunchedEffect(uiState.isSearchVisible) {
        if (!uiState.isSearchVisible) {
            editorRef?.searcher?.stopSearch()
        } else if (searchQuery.isNotEmpty()) {
            runEditorSearch(searchQuery, searchMatchCase, searchWholeWord, searchRegex)
        }
    }

    LaunchedEffect(editorRef, activeBuffer?.id, activeBuffer?.revision, activeBuffer?.isLoading) {
        val editor = editorRef ?: return@LaunchedEffect
        val buf = activeBuffer ?: return@LaunchedEffect
        if (buf.isLoading) return@LaunchedEffect

        val target = Triple(editor, buf.id, buf.revision)
        if (boundTarget != target) {
            isBindingContent.value = true
            try {
                editor.searcher.stopSearch()
                editor.setText(buf.content)
                editor.text.isUndoEnabled = true
                session.bindEditorContent(buf.id, editor.text)
                editor.isEditable = buf.isWritable
                editor.isWordwrap = buf.softWrap
                editor.tabWidth = buf.indent.size
                editor.lineSeparator = buf.lineBreak.soraSeparator
                editor.setEditorLanguage(
                    SyntaxRegistry.createLanguage(
                        buf.syntaxId,
                        buf.indent.useTabs
                    )
                )

                val maxLine = (editor.text.lineCount - 1).coerceAtLeast(0)
                val lLine = buf.selectionLeftLine.coerceIn(0, maxLine)
                val rLine = buf.selectionRightLine.coerceIn(0, maxLine)
                val lCol = buf.selectionLeftColumn.coerceIn(0, editor.text.getColumnCount(lLine))
                val rCol = buf.selectionRightColumn.coerceIn(0, editor.text.getColumnCount(rLine))
                if (lLine == rLine && lCol == rCol) {
                    editor.setSelection(rLine, rCol)
                } else {
                    editor.setSelectionRegion(lLine, lCol, rLine, rCol)
                }
                editor.scroller.startScroll(buf.scrollX, buf.scrollY, 0, 0, 0)
                session.updateUndoRedoState(buf.id, editor.canUndo(), editor.canRedo())
                boundTarget = target
            } finally {
                isBindingContent.value = false
            }
        }
    }

    LaunchedEffect(
        editorRef,
        activeBuffer?.syntaxId,
        activeBuffer?.softWrap,
        activeBuffer?.indent,
        activeBuffer?.lineBreak,
        activeBuffer?.isWritable
    ) {
        val editor = editorRef ?: return@LaunchedEffect
        val buf = activeBuffer ?: return@LaunchedEffect
        if (buf.isLoading) return@LaunchedEffect
        editor.isEditable = buf.isWritable
        editor.isWordwrap = buf.softWrap
        editor.tabWidth = buf.indent.size
        editor.lineSeparator = buf.lineBreak.soraSeparator
        editor.setEditorLanguage(SyntaxRegistry.createLanguage(buf.syntaxId, buf.indent.useTabs))
    }

    LaunchedEffect(editorRef, soraColorScheme) {
        editorRef?.colorScheme = soraColorScheme
    }

    DisposableEffect(Unit) {
        onDispose {
            snapshotCurrentEditorToSession()
            session.persistNow()
            editorRef?.release()
            editorRef = null
        }
    }

    BackHandler(enabled = drawerState.isOpen) {
        scope.launch { drawerState.close() }
    }

    BackHandler(enabled = !drawerState.isOpen && uiState.dialog == EditorDialogState.None) {
        snapshotCurrentEditorToSession()
        session.requestBackExit()
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = drawerState.isOpen,
        drawerContent = {
            ModalDrawerSheet(modifier = Modifier.width(280.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.editor_buffers_title),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f)
                    )
                    Box {
                        IconButton(onClick = {
                            drawerMenuExpanded = true
                        }) {
                            Icon(
                                Icons.Default.MoreVert,
                                contentDescription = stringResource(R.string.cd_drawer_menu)
                            )
                        }
                        DropdownMenu(
                            expanded = drawerMenuExpanded,
                            onDismissRequest = { drawerMenuExpanded = false },
                            modifier = Modifier.heightIn(max = toolbarMenuMaxHeight)
                        ) {
                            DropdownMenuItem(
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.Save,
                                        contentDescription = null
                                    )
                                },
                                text = { Text(stringResource(R.string.editor_save_all)) },
                                onClick = {
                                    drawerMenuExpanded = false
                                    session.saveAllBuffers(savedAllMsg)
                                }
                            )
                        }
                    }
                }
                HorizontalDivider()

                if (uiState.buffers.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.editor_no_buffers),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        items(uiState.buffers, key = { it.id }) { buffer ->
                            val isSelected = buffer.id == activeBuffer?.id
                            NavigationDrawerItem(
                                icon = {
                                    Icon(
                                        Icons.Default.Description,
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp)
                                    )
                                },
                                label = {
                                    Column {
                                        Text(
                                            text = if (buffer.isModified) "* ${buffer.name}" else buffer.name,
                                            fontWeight = if (buffer.isModified) FontWeight.SemiBold else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = buffer.uri.displayPath(),
                                            fontSize = 10.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                },
                                selected = isSelected,
                                badge = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (buffer.isPinned) {
                                            Icon(
                                                imageVector = Icons.Filled.PushPin,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier
                                                    .padding(end = 2.dp)
                                                    .size(14.dp)
                                            )
                                        }
                                        IconButton(
                                            onClick = {
                                                snapshotCurrentEditorToSession()
                                                session.requestCloseBuffer(buffer.id)
                                            },
                                            modifier = Modifier.size(28.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.Close,
                                                contentDescription = stringResource(R.string.action_cancel),
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                },
                                onClick = {
                                    snapshotCurrentEditorToSession()
                                    session.switchBuffer(buffer.id)
                                    scope.launch { drawerState.close() }
                                }
                            )
                        }
                    }
                }
            }
        }
    ) {
        Scaffold(
            topBar = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        shadowElevation = 2.dp
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .statusBarsPadding()
                                .height(48.dp)
                                .padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(
                                onClick = {
                                    snapshotCurrentEditorToSession()
                                    scope.launch { drawerState.open() }
                                }
                            ) {
                                Icon(
                                    Icons.Default.Menu,
                                    contentDescription = stringResource(R.string.cd_editor_drawer)
                                )
                            }

                            Spacer(modifier = Modifier.weight(1f))

                            val isPinned = activeBuffer?.isPinned == true
                            IconButton(
                                onClick = { session.togglePinActiveBuffer() },
                                enabled = activeBuffer != null
                            ) {
                                Icon(
                                    imageVector = if (isPinned) Icons.Filled.PushPin else Icons.Outlined.PushPin,
                                    contentDescription = stringResource(R.string.cd_keep_in_editor),
                                    tint = if (isPinned) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }

                            IconButton(
                                onClick = {
                                    val editor = editorRef ?: return@IconButton
                                    val buf = activeBuffer ?: return@IconButton
                                    editor.undo()
                                    session.updateUndoRedoState(
                                        buf.id,
                                        editor.canUndo(),
                                        editor.canRedo()
                                    )
                                },
                                enabled = activeBuffer?.canUndo == true
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.Undo,
                                    contentDescription = stringResource(R.string.cd_undo)
                                )
                            }

                            IconButton(
                                onClick = {
                                    val editor = editorRef ?: return@IconButton
                                    val buf = activeBuffer ?: return@IconButton
                                    editor.redo()
                                    session.updateUndoRedoState(
                                        buf.id,
                                        editor.canUndo(),
                                        editor.canRedo()
                                    )
                                },
                                enabled = activeBuffer?.canRedo == true
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.Redo,
                                    contentDescription = stringResource(R.string.cd_redo)
                                )
                            }

                            IconButton(
                                onClick = { session.saveActiveBuffer(savedMsg) },
                                enabled = activeBuffer?.isWritable == true && activeBuffer.isLoading.not()
                            ) {
                                Icon(
                                    Icons.Default.Save,
                                    contentDescription = stringResource(R.string.cd_save),
                                    tint = if (activeBuffer?.isModified == true) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )
                            }

                            Box {
                                IconButton(onClick = {
                                    hideSoftKeyboard()
                                    toolbarMenuExpanded = true
                                }) {
                                    Icon(
                                        Icons.Default.Menu,
                                        contentDescription = stringResource(R.string.cd_editor_menu)
                                    )
                                }
                                DropdownMenu(
                                    expanded = toolbarMenuExpanded,
                                    onDismissRequest = { toolbarMenuExpanded = false }
                                ) {
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(
                                                Icons.Default.SaveAs,
                                                contentDescription = null
                                            )
                                        },
                                        text = { Text(stringResource(R.string.editor_save_as)) },
                                        onClick = {
                                            toolbarMenuExpanded = false
                                            snapshotCurrentEditorToSession()
                                            session.openDialog(EditorDialogState.SaveAs)
                                        }
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(
                                                Icons.Default.Refresh,
                                                contentDescription = null
                                            )
                                        },
                                        text = { Text(stringResource(R.string.editor_reload)) },
                                        onClick = {
                                            toolbarMenuExpanded = false
                                            session.reloadActiveBuffer()
                                        }
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(
                                                Icons.Default.TextFields,
                                                contentDescription = null
                                            )
                                        },
                                        text = { Text(stringResource(R.string.editor_reload_charset)) },
                                        onClick = {
                                            toolbarMenuExpanded = false
                                            session.openDialog(
                                                EditorDialogState.CharsetPicker(CharsetDialogMode.RELOAD)
                                            )
                                        }
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(
                                                Icons.Default.TextFields,
                                                contentDescription = null
                                            )
                                        },
                                        text = { Text(stringResource(R.string.editor_save_charset)) },
                                        onClick = {
                                            toolbarMenuExpanded = false
                                            session.openDialog(
                                                EditorDialogState.CharsetPicker(CharsetDialogMode.SAVE)
                                            )
                                        }
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(
                                                Icons.Default.SubdirectoryArrowLeft,
                                                contentDescription = null
                                            )
                                        },
                                        text = { Text(stringResource(R.string.editor_set_linebreak)) },
                                        onClick = {
                                            toolbarMenuExpanded = false
                                            session.openDialog(EditorDialogState.LineBreakPicker)
                                        }
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(
                                                Icons.Default.Search,
                                                contentDescription = null
                                            )
                                        },
                                        text = { Text(stringResource(R.string.action_search)) },
                                        onClick = {
                                            toolbarMenuExpanded = false
                                            session.toggleSearch()
                                        }
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(
                                                Icons.Default.Code,
                                                contentDescription = null
                                            )
                                        },
                                        text = { Text(stringResource(R.string.editor_syntax)) },
                                        onClick = {
                                            toolbarMenuExpanded = false
                                            session.openDialog(EditorDialogState.SyntaxPicker)
                                        }
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(
                                                Icons.AutoMirrored.Filled.Undo,
                                                contentDescription = null
                                            )
                                        },
                                        text = { Text(stringResource(R.string.editor_prev_position)) },
                                        enabled = activeBuffer?.canJumpBack == true,
                                        onClick = {
                                            toolbarMenuExpanded = false
                                            activeBuffer?.let { buf ->
                                                session.popPreviousPosition(buf.id)?.let { loc ->
                                                    jumpToLocation(loc.line, loc.column)
                                                }
                                            }
                                        }
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(
                                                Icons.AutoMirrored.Filled.Redo,
                                                contentDescription = null
                                            )
                                        },
                                        text = { Text(stringResource(R.string.editor_next_position)) },
                                        enabled = activeBuffer?.canJumpForward == true,
                                        onClick = {
                                            toolbarMenuExpanded = false
                                            activeBuffer?.let { buf ->
                                                session.popNextPosition(buf.id)?.let { loc ->
                                                    jumpToLocation(loc.line, loc.column)
                                                }
                                            }
                                        }
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(
                                                Icons.Default.MyLocation,
                                                contentDescription = null
                                            )
                                        },
                                        text = { Text(stringResource(R.string.editor_goto_line)) },
                                        onClick = {
                                            toolbarMenuExpanded = false
                                            session.openDialog(EditorDialogState.GotoLine)
                                        }
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(
                                                Icons.AutoMirrored.Filled.WrapText,
                                                contentDescription = null
                                            )
                                        },
                                        text = { Text(stringResource(R.string.editor_soft_wrap)) },
                                        trailingIcon = if (activeBuffer?.softWrap == true) {
                                            { Icon(Icons.Default.Check, contentDescription = null) }
                                        } else null,
                                        onClick = {
                                            toolbarMenuExpanded = false
                                            session.toggleSoftWrap()
                                        }
                                    )
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(
                                                Icons.AutoMirrored.Filled.FormatIndentIncrease,
                                                contentDescription = null
                                            )
                                        },
                                        text = { Text(stringResource(R.string.editor_indent)) },
                                        onClick = {
                                            toolbarMenuExpanded = false
                                            session.openDialog(EditorDialogState.IndentSettings)
                                        }
                                    )
                                }
                            }
                        }
                    }

                    if (activeBuffer != null) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            tonalElevation = 1.dp
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(34.dp)
                                    .padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    text = if (activeBuffer.isModified) "*${activeBuffer.name}" else activeBuffer.name,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .weight(1f)
                                        .clickable {
                                            session.openDialog(EditorDialogState.FileInfo)
                                        }
                                        .padding(vertical = 4.dp)
                                )

                                Text(
                                    text = activeBuffer.formatCursorPosition(),
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    modifier = Modifier
                                        .clickable {
                                            session.openDialog(EditorDialogState.GotoLine)
                                        }
                                        .padding(horizontal = 4.dp, vertical = 4.dp)
                                )

                                Text(
                                    text = activeBuffer.charset.displayName,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    modifier = Modifier
                                        .clickable {
                                            session.openDialog(
                                                EditorDialogState.CharsetPicker(CharsetDialogMode.CHOOSE_ACTION)
                                            )
                                        }
                                        .padding(horizontal = 4.dp, vertical = 4.dp)
                                )
                            }
                        }
                        HorizontalDivider()
                    }

                    AnimatedVisibility(visible = uiState.isSearchVisible) {
                        EditorSearchPanel(
                            query = searchQuery,
                            replaceText = replaceQuery,
                            matchCase = searchMatchCase,
                            useRegex = searchRegex,
                            showReplace = showReplaceRow,
                            wholeWord = searchWholeWord,
                            onQueryChange = { q ->
                                searchQuery = q
                                runEditorSearch(q, searchMatchCase, searchWholeWord, searchRegex)
                            },
                            onReplaceTextChange = { replaceQuery = it },
                            onToggleMatchCase = {
                                searchMatchCase = !searchMatchCase
                                runEditorSearch(
                                    searchQuery,
                                    searchMatchCase,
                                    searchWholeWord,
                                    searchRegex
                                )
                            },
                            onToggleWholeWord = {
                                searchWholeWord = !searchWholeWord
                                runEditorSearch(
                                    searchQuery,
                                    searchMatchCase,
                                    searchWholeWord,
                                    searchRegex
                                )
                            },
                            onToggleRegex = {
                                searchRegex = !searchRegex
                                runEditorSearch(
                                    searchQuery,
                                    searchMatchCase,
                                    searchWholeWord,
                                    searchRegex
                                )
                            },
                            onToggleShowReplace = { showReplaceRow = !showReplaceRow },
                            onPrevious = {
                                activeBuffer?.let { session.recordExplicitJump(it.id) }
                                editorRef?.searcher?.gotoPrevious()
                            },
                            onNext = {
                                activeBuffer?.let { session.recordExplicitJump(it.id) }
                                editorRef?.searcher?.gotoNext()
                            },
                            onReplaceOne = {
                                runCatching { editorRef?.searcher?.replaceCurrentMatch(replaceQuery) }
                            },
                            onReplaceAll = {
                                runCatching { editorRef?.searcher?.replaceAll(replaceQuery) }
                            },
                            onClose = { session.closeSearch() }
                        )
                    }
                }
            },
            bottomBar = {
                EditorSymbolBar(
                    indentLabel = stringResource(R.string.editor_indent_symbol),
                    enabled = activeBuffer?.isWritable == true && activeBuffer.isLoading.not(),
                    onInsertIndent = {
                        val editor = editorRef ?: return@EditorSymbolBar
                        val indentText = activeBuffer?.indent?.indentText() ?: "    "
                        editor.insertText(indentText, indentText.length)
                    },
                    onInsertSymbol = { sym ->
                        val editor = editorRef ?: return@EditorSymbolBar
                        editor.insertText(sym, sym.length)
                    }
                )
            }
        ) { padding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        CodeEditor(ctx).apply {
                            typefaceText = Typeface.MONOSPACE
                            typefaceLineNumber = Typeface.MONOSPACE
                            setTextSize(13f)
                            colorScheme = soraColorScheme

                            subscribeAlways(ContentChangeEvent::class.java) {
                                if (isBindingContent.value) return@subscribeAlways
                                val buf = latestActiveBuffer ?: return@subscribeAlways
                                if (buf.isLoading) return@subscribeAlways
                                session.onContentModified(buf.id, canUndo(), canRedo())
                            }

                            subscribeAlways(SelectionChangeEvent::class.java) {
                                if (isBindingContent.value) return@subscribeAlways
                                val buf = latestActiveBuffer ?: return@subscribeAlways
                                if (buf.isLoading) return@subscribeAlways
                                val cur = cursor
                                session.updateCursorAndScroll(
                                    bufferId = buf.id,
                                    line = cur.rightLine,
                                    column = cur.rightColumn,
                                    leftLine = cur.leftLine,
                                    leftColumn = cur.leftColumn,
                                    rightLine = cur.rightLine,
                                    rightColumn = cur.rightColumn,
                                    selectedChars = (cur.right - cur.left).coerceAtLeast(0),
                                    scrollX = offsetX,
                                    scrollY = offsetY,
                                    recordJumpIfFar = true
                                )
                            }

                            editorRef = this
                        }
                    }
                )

                if (activeBuffer?.isLoading == true) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator()
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = stringResource(R.string.editor_loading),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else if (activeBuffer?.error != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surface),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = activeBuffer.error,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            }
        }
    }

    if (uiState.dialog == EditorDialogState.SaveAs && activeBuffer != null) {
        val startDir = vfsManager.parentOf(activeBuffer.uri) ?: fallbackSaveDir
        SaveAsScreen(
            initialDir = startDir,
            initialFileName = activeBuffer.name,
            showHidden = showHidden,
            vfsManager = vfsManager,
            openerRegistry = openerRegistry,
            thumbnailLoader = thumbnailLoader,
            storageRoots = storageRoots,
            initialSortMode = initialSortMode,
            onDismiss = { session.dismissDialog() },
            onConfirm = { targetDir, fileName ->
                session.saveActiveAs(targetDir, fileName, savedMsg)
            }
        )
    }

    if (activeBuffer != null) {
        when (val dialog = uiState.dialog) {
            EditorDialogState.None, EditorDialogState.SaveAs -> Unit
            EditorDialogState.FileInfo -> EditorFileInfoDialog(
                buffer = activeBuffer,
                onDismiss = { session.dismissDialog() }
            )

            EditorDialogState.GotoLine -> GotoLineDialog(
                maxLine = activeBuffer.content.lineCount.coerceAtLeast(1),
                currentLine = activeBuffer.cursorLine,
                currentColumn = activeBuffer.cursorColumn,
                onDismiss = { session.dismissDialog() },
                onConfirm = { line, col ->
                    session.dismissDialog()
                    session.recordExplicitJump(activeBuffer.id)
                    jumpToLocation(line, col)
                }
            )

            is EditorDialogState.CharsetPicker -> CharsetPickerDialog(
                mode = dialog.mode,
                current = activeBuffer.charset,
                onDismiss = { session.dismissDialog() },
                onReloadWithCharset = { cs -> session.reloadActiveBuffer(forcedCharset = cs) },
                onSaveWithCharset = { cs -> session.saveActiveWithCharset(cs, savedMsg) }
            )

            EditorDialogState.LineBreakPicker -> LineBreakDialog(
                current = activeBuffer.lineBreak,
                onDismiss = { session.dismissDialog() },
                onSelect = { session.setLineBreak(it) }
            )

            EditorDialogState.SyntaxPicker -> SyntaxPickerDialog(
                currentSyntaxId = activeBuffer.syntaxId,
                onDismiss = { session.dismissDialog() },
                onSelect = { session.setSyntax(it) }
            )

            EditorDialogState.IndentSettings -> IndentSettingsDialog(
                current = activeBuffer.indent,
                onAutoDetect = { session.detectIndentForActiveBuffer() },
                onDismiss = { session.dismissDialog() },
                onConfirm = { session.setIndent(it) }
            )

            is EditorDialogState.UnsavedPrompt -> UnsavedChangesDialog(
                prompt = dialog,
                onSave = { session.confirmUnsavedSave() },
                onDiscard = { session.confirmUnsavedDiscard() },
                onCancel = { session.dismissDialog() }
            )
        }
    }
}

@Composable
private fun EditorSearchPanel(
    query: String,
    replaceText: String,
    matchCase: Boolean,
    wholeWord: Boolean,
    useRegex: Boolean,
    showReplace: Boolean,
    onQueryChange: (String) -> Unit,
    onReplaceTextChange: (String) -> Unit,
    onToggleMatchCase: () -> Unit,
    onToggleWholeWord: () -> Unit,
    onToggleRegex: () -> Unit,
    onToggleShowReplace: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onReplaceOne: () -> Unit,
    onReplaceAll: () -> Unit,
    onClose: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 2.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    placeholder = {
                        Text(
                            stringResource(R.string.editor_search_find),
                            fontSize = 12.sp
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onPrevious, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Default.KeyboardArrowUp, contentDescription = null)
                }
                IconButton(onClick = onNext, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = null)
                }
                IconButton(onClick = onToggleShowReplace, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Default.FindReplace, contentDescription = null)
                }
                IconButton(onClick = onClose, modifier = Modifier.size(34.dp)) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = stringResource(R.string.action_cancel)
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = matchCase,
                    onClick = onToggleMatchCase,
                    label = { Text("Aa", fontSize = 11.sp) }
                )
                FilterChip(
                    selected = wholeWord,
                    onClick = onToggleWholeWord,
                    label = {
                        Text(
                            stringResource(R.string.editor_search_whole_word),
                            fontSize = 11.sp
                        )
                    }
                )
                FilterChip(
                    selected = useRegex,
                    onClick = onToggleRegex,
                    label = { Text(".*", fontSize = 11.sp) }
                )
            }

            if (showReplace) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = replaceText,
                        onValueChange = onReplaceTextChange,
                        placeholder = {
                            Text(
                                stringResource(R.string.editor_search_replace),
                                fontSize = 12.sp
                            )
                        },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onReplaceOne) {
                        Text(stringResource(R.string.editor_search_replace_one), fontSize = 12.sp)
                    }
                    TextButton(onClick = onReplaceAll) {
                        Text(stringResource(R.string.editor_search_replace_all), fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun EditorSymbolBar(
    indentLabel: String,
    enabled: Boolean,
    onInsertIndent: () -> Unit,
    onInsertSymbol: (String) -> Unit
) {
    val symbols = remember { listOf("/", "+", "-", "*", "=", "<", ">") }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 3.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .height(42.dp)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            SymbolKeyButton(
                label = indentLabel,
                enabled = enabled,
                onClick = onInsertIndent
            )
            symbols.forEach { sym ->
                SymbolKeyButton(
                    label = sym,
                    enabled = enabled,
                    onClick = { onInsertSymbol(sym) }
                )
            }
        }
    }
}

@Composable
private fun SymbolKeyButton(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .height(34.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            }
        )
    }
}