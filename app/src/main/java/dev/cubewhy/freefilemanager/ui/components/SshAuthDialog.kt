package dev.cubewhy.freefilemanager.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.cubewhy.freefilemanager.R
import dev.cubewhy.freefilemanager.vfs.remote.protocols.SshAuthSessionState
import dev.cubewhy.freefilemanager.vfs.remote.protocols.SshHostKeyPrompt

private val URL_REGEX = Regex("""https?://\S+""")

@Composable
fun SshAuthDialog(
    state: SshAuthSessionState,
    onHostKeyDecision: (Boolean) -> Unit,
    onSubmitChallenge: (Array<String>) -> Unit,
    onCancel: () -> Unit
) {
    val hostKeyPrompt = state.hostKeyPrompt
    if (hostKeyPrompt != null) {
        SshHostKeyDialog(
            prompt = hostKeyPrompt,
            onTrust = { onHostKeyDecision(true) },
            onCancel = { onHostKeyDecision(false) }
        )
        return
    }

    val challenge = state.activeChallenge
    if (challenge != null) {
        SshChallengeDialog(
            state = state,
            onSubmitChallenge = onSubmitChallenge,
            onCancel = onCancel,
        )
    }
}

@Composable
fun SshChallengeDialog(
    state: SshAuthSessionState,
    onSubmitChallenge: (Array<String>) -> Unit,
    onCancel: () -> Unit
) {
    val challenge = state.activeChallenge
    val answers = remember(challenge) {
        mutableStateListOf<String>().apply {
            repeat(challenge?.fields?.size ?: 0) { add("") }
        }
    }

    val linkColor = MaterialTheme.colorScheme.primary
    val logAnnotated = remember(state.logs, linkColor) {
        buildLinkifiedLog(state.logs.joinToString("\n\n"), linkColor)
    }

    AlertDialog(
        onDismissRequest = onCancel,
        title = {
            Column {
                Text(stringResource(R.string.ssh_auth_title))
                Text(
                    text = state.host,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (state.logs.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 200.dp)
                            .background(
                                MaterialTheme.colorScheme.surfaceContainerHighest,
                                RoundedCornerShape(8.dp)
                            )
                            .verticalScroll(rememberScrollState())
                            .padding(10.dp)
                    ) {
                        SelectionContainer {
                            Text(
                                text = logAnnotated,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 17.sp
                            )
                        }
                    }
                }

                if (challenge != null) {
                    challenge.fields.forEachIndexed { index, field ->
                        OutlinedTextField(
                            value = answers.getOrElse(index) { "" },
                            onValueChange = { if (index < answers.size) answers[index] = it },
                            label = { Text(field.prompt.trim().trimEnd(':')) },
                            singleLine = true,
                            visualTransformation = if (field.echo) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.ssh_auth_waiting),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (challenge != null) {
                TextButton(onClick = { onSubmitChallenge(answers.toTypedArray()) }) {
                    Text(stringResource(R.string.action_confirm))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

private fun buildLinkifiedLog(
    raw: String,
    linkColor: androidx.compose.ui.graphics.Color
): AnnotatedString = buildAnnotatedString {
    var cursor = 0
    for (match in URL_REGEX.findAll(raw)) {
        if (match.range.first > cursor) {
            append(raw.substring(cursor, match.range.first))
        }
        val url = match.value.trimEnd('.', ',', ')', ']')
        val start = length
        append(url)
        addLink(
            LinkAnnotation.Url(
                url = url,
                styles = TextLinkStyles(
                    style = SpanStyle(
                        color = linkColor,
                        textDecoration = TextDecoration.Underline
                    )
                )
            ),
            start = start,
            end = start + url.length
        )
        cursor = match.range.first + url.length
    }
    if (cursor < raw.length) {
        append(raw.substring(cursor))
    }
}

@Composable
private fun SshHostKeyDialog(
    prompt: SshHostKeyPrompt,
    onTrust: () -> Unit,
    onCancel: () -> Unit
) {
    val isChanged = prompt.isChanged
    AlertDialog(
        onDismissRequest = onCancel,
        icon = {
            Icon(
                imageVector = if (isChanged) Icons.Default.Warning else Icons.Default.Fingerprint,
                contentDescription = null,
                tint = if (isChanged) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.primary
                }
            )
        },
        title = {
            Text(
                text = stringResource(
                    if (isChanged) {
                        R.string.ssh_host_key_changed_title
                    } else {
                        R.string.ssh_host_key_verify_title
                    }
                ),
                color = if (isChanged) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = stringResource(
                        if (isChanged) {
                            R.string.ssh_host_key_changed_message
                        } else {
                            R.string.ssh_host_key_verify_message
                        },
                        prompt.hostKeyId
                    ),
                    style = MaterialTheme.typography.bodyMedium
                )

                if (isChanged && prompt.previousFingerprintSha256 != null) {
                    FingerprintInfoCard(
                        label = stringResource(R.string.ssh_host_key_previous_label),
                        keyType = prompt.previousKeyType.orEmpty(),
                        fingerprint = prompt.previousFingerprintSha256,
                        isWarning = false
                    )
                }

                FingerprintInfoCard(
                    label = stringResource(
                        if (isChanged) {
                            R.string.ssh_host_key_new_label
                        } else {
                            R.string.ssh_host_key_fingerprint_label
                        }
                    ),
                    keyType = prompt.keyType,
                    fingerprint = prompt.fingerprintSha256,
                    isWarning = isChanged
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onTrust,
                colors = if (isChanged) {
                    ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                } else {
                    ButtonDefaults.textButtonColors()
                }
            ) {
                Text(
                    stringResource(
                        if (isChanged) {
                            R.string.ssh_host_key_action_overwrite
                        } else {
                            R.string.ssh_host_key_action_trust
                        }
                    )
                )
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
private fun FingerprintInfoCard(
    label: String,
    keyType: String,
    fingerprint: String,
    isWarning: Boolean
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                if (isWarning) {
                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                },
                RoundedCornerShape(8.dp)
            )
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = if (isWarning) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.primary
            }
        )
        if (keyType.isNotBlank()) {
            Text(
                text = keyType,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Text(
            text = fingerprint,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            lineHeight = 16.sp
        )
    }
}