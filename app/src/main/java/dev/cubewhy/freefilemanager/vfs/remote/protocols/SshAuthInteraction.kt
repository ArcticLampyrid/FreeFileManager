package dev.cubewhy.freefilemanager.vfs.remote.protocols

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class SshPromptField(
    val prompt: String,
    val echo: Boolean
)

data class SshChallenge(
    val fields: List<SshPromptField>,
    val deferred: CompletableDeferred<Array<String>?>
)

data class SshHostKeyPrompt(
    val hostKeyId: String,
    val host: String,
    val port: Int,
    val keyType: String,
    val fingerprintSha256: String,
    val previousKeyType: String? = null,
    val previousFingerprintSha256: String? = null,
    val deferred: CompletableDeferred<Boolean>
) {
    val isChanged: Boolean get() = previousFingerprintSha256 != null
}

data class SshAuthSessionState(
    val host: String,
    val logs: List<String> = emptyList(),
    val activeChallenge: SshChallenge? = null,
    val hostKeyPrompt: SshHostKeyPrompt? = null,
    val isVisible: Boolean = false,
    val onCancel: () -> Unit
)

object SshAuthInteractionManager {
    private val _session = MutableStateFlow<SshAuthSessionState?>(null)
    val session: StateFlow<SshAuthSessionState?> = _session.asStateFlow()

    fun begin(host: String, onCancel: () -> Unit): SshAuthSessionState {
        val state = SshAuthSessionState(host = host, onCancel = onCancel)
        _session.value = state
        return state
    }

    fun appendLog(text: String, showImmediately: Boolean = false) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        _session.update { current ->
            current?.copy(
                logs = current.logs + trimmed,
                isVisible = current.isVisible || showImmediately
            )
        }
    }

    fun revealIfActive() {
        _session.update { current ->
            if (current != null && current.logs.isNotEmpty()) current.copy(isVisible = true)
            else current
        }
    }

    fun requestHostKeyVerification(
        hostKeyId: String,
        host: String,
        port: Int,
        keyType: String,
        fingerprintSha256: String,
        previousKeyType: String? = null,
        previousFingerprintSha256: String? = null
    ): CompletableDeferred<Boolean> {
        val deferred = CompletableDeferred<Boolean>()
        _session.update { current ->
            current?.copy(
                hostKeyPrompt = SshHostKeyPrompt(
                    hostKeyId = hostKeyId,
                    host = host,
                    port = port,
                    keyType = keyType,
                    fingerprintSha256 = fingerprintSha256,
                    previousKeyType = previousKeyType,
                    previousFingerprintSha256 = previousFingerprintSha256,
                    deferred = deferred
                ),
                isVisible = true
            )
        }
        return deferred
    }

    fun submitHostKeyDecision(trust: Boolean) {
        val current = _session.value ?: return
        val prompt = current.hostKeyPrompt ?: return
        _session.update { state ->
            state?.copy(
                hostKeyPrompt = null,
                isVisible = state.activeChallenge != null || state.logs.isNotEmpty()
            )
        }
        prompt.deferred.complete(trust)
        if (!trust) {
            cancelCurrent()
        }
    }

    fun setChallenge(fields: List<SshPromptField>): CompletableDeferred<Array<String>?> {
        val deferred = CompletableDeferred<Array<String>?>()
        _session.update { current ->
            current?.copy(
                activeChallenge = SshChallenge(fields, deferred),
                isVisible = true
            )
        }
        return deferred
    }

    fun submitChallenge(answers: Array<String>) {
        val current = _session.value ?: return
        val challenge = current.activeChallenge ?: return
        _session.update { it?.copy(activeChallenge = null) }
        challenge.deferred.complete(answers)
    }

    fun cancelCurrent() {
        val current = _session.value ?: return
        _session.value = null
        current.hostKeyPrompt?.deferred?.complete(false)
        current.activeChallenge?.deferred?.complete(null)
        current.onCancel()
    }

    fun finish(token: SshAuthSessionState) {
        _session.update { current ->
            if (current?.onCancel === token.onCancel) {
                current.hostKeyPrompt?.deferred?.complete(false)
                current.activeChallenge?.deferred?.complete(null)
                null
            } else {
                current
            }
        }
    }
}