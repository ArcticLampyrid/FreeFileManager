package dev.cubewhy.freefilemanager.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.cubewhy.freefilemanager.R
import dev.cubewhy.freefilemanager.task.ConflictAction
import dev.cubewhy.freefilemanager.task.ConflictDecision
import dev.cubewhy.freefilemanager.task.ConflictPrompt
import dev.cubewhy.freefilemanager.vfs.VfsNode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun FileConflictDialog(
    prompt: ConflictPrompt,
    onDecision: (ConflictDecision) -> Unit,
    onCancelTask: () -> Unit
) {
    var applyToAll by remember(prompt) { mutableStateOf(false) }
    var customName by remember(prompt) { mutableStateOf(prompt.suggestedAutoRename) }
    val isDirConflict = prompt.isDirConflict
    val isTypeMismatch = prompt.isTypeMismatch

    AlertDialog(
        onDismissRequest = {},
        title = {
            Text(
                text = stringResource(
                    if (isDirConflict) R.string.conflict_dir_title else R.string.conflict_title
                )
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                if (prompt.contentDiffersNote) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.conflict_content_differs),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                }

                if (isTypeMismatch) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.conflict_type_mismatch),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                }

                Text(
                    text = prompt.destination.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(bottom = 8.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ConflictNodeCard(
                        header = stringResource(R.string.conflict_source),
                        node = prompt.source,
                        highlightNewer = prompt.source.lastModified > prompt.destination.lastModified,
                        modifier = Modifier.weight(1f)
                    )
                    ConflictNodeCard(
                        header = stringResource(R.string.conflict_destination),
                        node = prompt.destination,
                        highlightNewer = prompt.destination.lastModified > prompt.source.lastModified,
                        modifier = Modifier.weight(1f)
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = customName,
                        onValueChange = { customName = it },
                        label = { Text(stringResource(R.string.conflict_rename_label)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    FilledTonalButton(
                        onClick = {
                            onDecision(
                                ConflictDecision(
                                    action = ConflictAction.CUSTOM_RENAME,
                                    applyToAll = false,
                                    customName = customName
                                )
                            )
                        },
                        enabled = customName.isNotBlank() && customName.trim() != prompt.destination.name
                    ) {
                        Text(stringResource(R.string.conflict_custom_rename))
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (!isTypeMismatch) {
                        FilledTonalButton(
                            onClick = {
                                onDecision(ConflictDecision(ConflictAction.OVERWRITE, applyToAll))
                            }
                        ) {
                            Text(
                                stringResource(
                                    if (isDirConflict) R.string.conflict_merge else R.string.conflict_overwrite
                                )
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            onDecision(ConflictDecision(ConflictAction.SKIP, applyToAll))
                        }
                    ) {
                        Text(stringResource(R.string.conflict_skip))
                    }
                    OutlinedButton(
                        onClick = {
                            onDecision(ConflictDecision(ConflictAction.AUTO_RENAME, applyToAll))
                        }
                    ) {
                        Text(stringResource(R.string.conflict_auto_rename, prompt.suggestedAutoRename))
                    }
                    if (!isDirConflict && !isTypeMismatch) {
                        if (prompt.allowKeepNewer) {
                            OutlinedButton(
                                onClick = {
                                    onDecision(
                                        ConflictDecision(
                                            ConflictAction.KEEP_NEWER,
                                            applyToAll
                                        )
                                    )
                                }
                            ) {
                                Text(stringResource(R.string.conflict_keep_newer))
                            }
                        }
                        if (prompt.allowSkipIfIdentical) {
                            OutlinedButton(
                                onClick = {
                                    onDecision(ConflictDecision(ConflictAction.SKIP_IF_IDENTICAL, applyToAll))
                                }
                            ) {
                                Text(stringResource(R.string.conflict_skip_identical))
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { applyToAll = !applyToAll }
                ) {
                    Checkbox(checked = applyToAll, onCheckedChange = { applyToAll = it })
                    Text(
                        text = stringResource(R.string.conflict_apply_all),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onCancelTask) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

@Composable
private fun ConflictNodeCard(
    header: String,
    node: VfsNode,
    highlightNewer: Boolean,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.small,
        tonalElevation = 2.dp,
        border = if (highlightNewer) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
        } else {
            null
        }
    ) {
        Column(modifier = Modifier.padding(8.dp)) {
            Text(
                text = header,
                style = MaterialTheme.typography.labelSmall,
                color = if (highlightNewer) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (node.isDirectory) {
                    stringResource(R.string.meta_directory)
                } else {
                    formatConflictSize(node.size)
                },
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (node.lastModified > 0L) {
                Text(
                    text = formatConflictDate(node.lastModified),
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private fun formatConflictSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "%.1f KB".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024) return "%.2f MB".format(mb)
    return "%.2f GB".format(mb / 1024.0)
}

private fun formatConflictDate(millis: Long): String {
    return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))
}