package dev.cubewhy.freefilemanager.ui.components

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Shortcut
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.BookmarkRemove
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.cubewhy.freefilemanager.R
import dev.cubewhy.freefilemanager.ui.state.PaneSide
import dev.cubewhy.freefilemanager.vfs.VfsNode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileContextBottomSheet(
    pane: PaneSide,
    node: VfsNode,
    canChangePermissions: Boolean,
    canCreateSymlink: Boolean,
    isBookmarked: Boolean,
    onDismiss: () -> Unit,
    onCopy: () -> Unit,
    onMove: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onMultiSelect: () -> Unit,
    onOpenWith: () -> Unit,
    onCompress: () -> Unit,
    onPermissions: () -> Unit,
    onToggleBookmark: () -> Unit,
    onShare: () -> Unit,
    onChecksum: () -> Unit,
    onGoToTarget: () -> Unit,
    onCreateSymlink: () -> Unit,
    onCreateSymlinkCustom: () -> Unit
) {
    val density = LocalDensity.current
    val maxSheetHeight = with(density) {
        (LocalWindowInfo.current.containerSize.height * 0.80f).toDp()
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scrollState = rememberScrollState()

    val directionIcon = if (pane == PaneSide.LEFT) {
        Icons.AutoMirrored.Filled.ArrowForward
    } else {
        Icons.AutoMirrored.Filled.ArrowBack
    }
    val copyLabel = if (pane == PaneSide.LEFT) {
        stringResource(R.string.action_copy_to_right)
    } else {
        stringResource(R.string.action_copy_to_left)
    }
    val moveLabel = if (pane == PaneSide.LEFT) {
        stringResource(R.string.action_move_to_right)
    } else {
        stringResource(R.string.action_move_to_left)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = maxSheetHeight)
                .navigationBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = when {
                        node.isBrokenSymlink -> Icons.Default.LinkOff
                        node.isDirectory -> Icons.Default.Folder
                        else -> Icons.AutoMirrored.Filled.InsertDriveFile
                    },
                    contentDescription = null,
                    tint = when {
                        node.isBrokenSymlink -> MaterialTheme.colorScheme.error
                        node.isDirectory -> Color(0xFFFFB300)
                        else -> MaterialTheme.colorScheme.primary
                    },
                    modifier = Modifier.size(28.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = node.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = node.uri.displayPath(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(scrollState)
            ) {
                if (node.isSymlink) {
                    val targetDisplay = when {
                        node.isBrokenSymlink && !node.symlinkTarget.isNullOrEmpty() ->
                            stringResource(R.string.meta_symlink_broken_target, node.symlinkTarget)
                        !node.symlinkTarget.isNullOrEmpty() -> node.symlinkTarget
                        node.isBrokenSymlink -> stringResource(R.string.meta_symlink_broken)
                        else -> "-"
                    }
                    MetadataRow(
                        label = stringResource(R.string.meta_symlink_target),
                        value = targetDisplay,
                        monospace = true
                    )
                }

                val permDisplay = when {
                    node.permissions.isNotEmpty() && node.octalMode.isNotEmpty() ->
                        "${node.permissions} (${node.octalMode})"
                    node.permissions.isNotEmpty() -> node.permissions
                    else -> "-"
                }
                MetadataRow(
                    label = stringResource(R.string.meta_permissions),
                    value = permDisplay,
                    monospace = true
                )
                if (node.owner.isNotEmpty()) {
                    MetadataRow(
                        label = stringResource(R.string.meta_owner),
                        value = node.owner,
                        monospace = true
                    )
                }
                MetadataRow(
                    label = stringResource(R.string.meta_size),
                    value = when {
                        node.isBrokenSymlink -> stringResource(R.string.meta_symlink_broken)
                        node.isDirectory -> stringResource(R.string.meta_directory)
                        else -> formatBytes(node.size)
                    }
                )
                MetadataRow(
                    label = stringResource(R.string.meta_modified),
                    value = if (node.lastModified > 0L) formatDateTime(node.lastModified) else "-"
                )

                Spacer(modifier = Modifier.height(6.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(4.dp))

                SheetActionItem(
                    icon = Icons.Default.ContentCopy,
                    trailingIcon = directionIcon,
                    label = copyLabel,
                    onClick = onCopy
                )
                SheetActionItem(
                    icon = Icons.AutoMirrored.Filled.DriveFileMove,
                    trailingIcon = directionIcon,
                    label = moveLabel,
                    onClick = onMove
                )
                SheetActionItem(
                    icon = Icons.Default.DriveFileRenameOutline,
                    label = stringResource(R.string.action_rename),
                    onClick = onRename
                )
                SheetActionItem(
                    icon = Icons.Default.Checklist,
                    label = stringResource(R.string.action_multi_select),
                    onClick = onMultiSelect
                )
                if (!node.isDirectory && !node.isBrokenSymlink) {
                    SheetActionItem(
                        icon = Icons.AutoMirrored.Filled.OpenInNew,
                        label = stringResource(R.string.action_open_with),
                        onClick = onOpenWith
                    )
                    SheetActionItem(
                        icon = Icons.Default.Share,
                        label = stringResource(R.string.action_share),
                        onClick = onShare
                    )
                    SheetActionItem(
                        icon = Icons.Default.Fingerprint,
                        label = stringResource(R.string.action_checksum),
                        onClick = onChecksum
                    )
                }
                if (node.isSymlink && !node.isBrokenSymlink) {
                    SheetActionItem(
                        icon = Icons.AutoMirrored.Filled.Shortcut,
                        label = stringResource(R.string.action_go_to_target),
                        onClick = onGoToTarget
                    )
                }
                if (canCreateSymlink) {
                    SheetActionItem(
                        icon = Icons.Default.Link,
                        trailingIcon = directionIcon,
                        label = stringResource(R.string.action_create_symlink),
                        onClick = onCreateSymlink,
                        onLongClick = onCreateSymlinkCustom
                    )
                }
                SheetActionItem(
                    icon = Icons.Default.FolderZip,
                    label = stringResource(R.string.action_compress),
                    onClick = onCompress
                )
                if (canChangePermissions) {
                    SheetActionItem(
                        icon = Icons.Default.AdminPanelSettings,
                        label = stringResource(R.string.action_permissions),
                        onClick = onPermissions
                    )
                }
                SheetActionItem(
                    icon = if (isBookmarked) Icons.Default.BookmarkRemove else Icons.Default.BookmarkAdd,
                    label = stringResource(
                        if (isBookmarked) R.string.action_remove_bookmark else R.string.action_add_bookmark
                    ),
                    onClick = onToggleBookmark
                )
                SheetActionItem(
                    icon = Icons.Default.Delete,
                    label = stringResource(R.string.action_delete),
                    tint = MaterialTheme.colorScheme.error,
                    onClick = onDelete
                )
            }
        }
    }
}

@Composable
private fun MetadataRow(
    label: String,
    value: String,
    monospace: Boolean = false
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(96.dp)
        )
        Text(
            text = value,
            fontSize = 12.sp,
            fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun SheetActionItem(
    icon: ImageVector,
    label: String,
    trailingIcon: ImageVector? = null,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null
) {
    val haptic = LocalHapticFeedback.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick?.let { callback ->
                    {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        callback()
                    }
                }
            )
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(16.dp))
        Text(
            text = label,
            color = tint,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f)
        )
        if (trailingIcon != null) {
            Icon(
                imageVector = trailingIcon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "%.1f KB (%d B)".format(kb, bytes)
    val mb = kb / 1024.0
    if (mb < 1024) return "%.2f MB".format(mb)
    return "%.2f GB".format(mb / 1024.0)
}

private fun formatDateTime(millis: Long): String {
    return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))
}