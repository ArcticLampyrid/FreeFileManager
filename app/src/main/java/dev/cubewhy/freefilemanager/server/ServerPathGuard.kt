package dev.cubewhy.freefilemanager.server

import android.util.Log.i
import dev.cubewhy.freefilemanager.vfs.VfsManager
import dev.cubewhy.freefilemanager.vfs.VfsNode
import dev.cubewhy.freefilemanager.vfs.VfsUri
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

class ServerPathGuard(
    private val vfsManager: VfsManager,
    private val config: ServerConfig
) {
    val permissions: ServerPermissions get() = config.permissions

    fun authenticate(user: String?, pass: String?): Boolean {
        if (config.allowAnonymous) return true
        val expectedUser = config.username
        val expectedPass = config.password
        return !(user.isNullOrEmpty() || pass == null) && constantTimeEquals(user, expectedUser) && constantTimeEquals(pass, expectedPass)
    }

    fun normalizeVirtualPath(currentVirtualDir: String, rawPath: String): String {
        val combined = if (rawPath.startsWith("/")) {
            rawPath
        } else {
            "${currentVirtualDir.trimEnd('/')}/$rawPath"
        }
        val stack = ArrayDeque<String>()
        for (segment in combined.replace('\\', '/').split('/')) {
            when {
                segment.isEmpty() || segment == "." -> Unit
                segment == ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(segment)
            }
        }
        return if (stack.isEmpty()) "/" else "/" + stack.joinToString("/")
    }

    fun isHiddenPath(virtualPath: String): Boolean {
        return virtualPath.split('/').any { it.startsWith(".") && it.length > 1 }
    }

    fun toVfsUri(virtualPath: String): VfsUri? {
        val normalized = normalizeVirtualPath("/", virtualPath)
        if (isHiddenPath(normalized)) return null
        if (normalized == "/") return config.rootUri
        val segments = normalized.trimStart('/').split('/')
        var cursor = config.rootUri
        for (seg in segments) {
            if (seg.isEmpty() || seg == "." || seg == ".." || seg.contains('\u0000')) return null
            cursor = vfsManager.resolve(cursor, seg)
        }
        return cursor
    }

    fun splitParentAndName(virtualPath: String): Pair<VfsUri, String>? {
        val normalized = normalizeVirtualPath("/", virtualPath)
        if (normalized == "/" || isHiddenPath(normalized)) return null
        val trimmed = normalized.trimEnd('/')
        val lastSlash = trimmed.lastIndexOf('/')
        val parentVirtual = if (lastSlash <= 0) "/" else trimmed.substring(0, lastSlash)
        val name = trimmed.substring(lastSlash + 1)
        if (name.isEmpty() || name == "." || name == "..") return null
        val parentUri = toVfsUri(parentVirtual) ?: return null
        return parentUri to name
    }

    suspend fun listChildren(virtualPath: String): List<VfsNode>? {
        val uri = toVfsUri(virtualPath) ?: return null
        return vfsManager.list(uri).filterNot { it.isParentEntry }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }

    data class CanonicalLocation(
        val namespace: String,
        val authority: String,
        val path: String
    )

    fun normalizeCanonicalVirtualPath(path: String): String {
        val segments = ArrayDeque<String>()
        for (part in path.replace('\\', '/').split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (segments.isNotEmpty()) segments.removeLast()
                else -> segments.addLast(part)
            }
        }
        return if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
    }

    fun pathsOverlap(pathA: String, pathB: String): Boolean {
        val a = normalizeCanonicalVirtualPath(pathA)
        val b = normalizeCanonicalVirtualPath(pathB)
        return a == b ||
                a == "/" ||
                b == "/" ||
                b.startsWith("$a/") ||
                a.startsWith("$b/")
    }

    fun canonicalizeUri(uri: VfsUri): CanonicalLocation {
        return when (uri.scheme) {
            VfsUri.SCHEME_LOCAL -> CanonicalLocation(
                namespace = VfsUri.SCHEME_LOCAL,
                authority = "",
                path = resolveCanonicalLocalPath(uri.path)
            )

            VfsUri.SCHEME_SAF, VfsUri.SCHEME_REMOTE -> {
                val slashIdx = uri.path.indexOf('/')
                val authority = if (slashIdx >= 0) uri.path.substring(0, slashIdx) else uri.path
                val relativePath = if (slashIdx >= 0) uri.path.substring(slashIdx + 1) else ""
                CanonicalLocation(
                    namespace = uri.scheme,
                    authority = authority,
                    path = normalizeCanonicalVirtualPath(relativePath)
                )
            }

            VfsUri.SCHEME_ARCHIVE -> {
                val split = uri.path.lastIndexOf(VfsUri.ARCHIVE_SEPARATOR)
                if (split >= 0) {
                    val hostCanonical = canonicalizeUri(VfsUri.parse(uri.path.substring(0, split)))
                    val innerPath = uri.path.substring(split + VfsUri.ARCHIVE_SEPARATOR.length)
                    CanonicalLocation(
                        namespace = VfsUri.SCHEME_ARCHIVE,
                        authority = "${hostCanonical.namespace}|${hostCanonical.authority}|${hostCanonical.path}",
                        path = normalizeCanonicalVirtualPath(innerPath)
                    )
                } else {
                    CanonicalLocation(
                        namespace = VfsUri.SCHEME_ARCHIVE,
                        authority = "",
                        path = normalizeCanonicalVirtualPath(uri.path)
                    )
                }
            }

            else -> CanonicalLocation(
                namespace = uri.scheme.lowercase(Locale.US),
                authority = "",
                path = normalizeCanonicalVirtualPath(uri.path)
            )
        }
    }

    fun locationsOverlap(locA: CanonicalLocation?, locB: CanonicalLocation?): Boolean {
        if (locA == null || locB == null) return false
        if (locA.namespace != locB.namespace || locA.authority != locB.authority) return false
        return pathsOverlap(locA.path, locB.path)
    }

    fun urisOverlap(uriA: VfsUri, uriB: VfsUri): Boolean {
        return locationsOverlap(canonicalizeUri(uriA), canonicalizeUri(uriB))
    }

    fun isOverlapping(
        virtualA: String,
        virtualB: String,
        uriA: VfsUri,
        uriB: VfsUri
    ): Boolean {
        return pathsOverlap(virtualA, virtualB) || urisOverlap(uriA, uriB)
    }

    fun isSameCanonicalLocation(
        virtualA: String,
        virtualB: String,
        uriA: VfsUri,
        uriB: VfsUri
    ): Boolean {
        return normalizeCanonicalVirtualPath(virtualA) == normalizeCanonicalVirtualPath(virtualB) || canonicalizeUri(
            uriA
        ) == canonicalizeUri(uriB)
    }

    private fun resolveCanonicalLocalPath(path: String): String {
        val normalized = normalizeCanonicalVirtualPath(path)
        var current: File? = File(normalized)
        val trailingSegments = ArrayDeque<String>()

        while (current != null && !current.exists()) {
            val name = current.name
            if (name.isNotEmpty()) {
                trailingSegments.addFirst(name)
            }
            current = current.parentFile
        }

        val canonicalBase = runCatching { current?.canonicalPath }.getOrNull() ?: normalized
        if (trailingSegments.isEmpty()) {
            return normalizeCanonicalVirtualPath(canonicalBase)
        }

        val combined = buildString {
            append(canonicalBase.trimEnd('/'))
            for (segment in trailingSegments) {
                append('/')
                append(segment)
            }
        }
        return normalizeCanonicalVirtualPath(combined)
    }
}