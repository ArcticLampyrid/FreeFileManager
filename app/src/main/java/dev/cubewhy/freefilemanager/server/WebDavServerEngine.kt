package dev.cubewhy.freefilemanager.server

import android.util.Base64
import android.webkit.MimeTypeMap
import dev.cubewhy.freefilemanager.vfs.VfsManager
import dev.cubewhy.freefilemanager.vfs.VfsNode
import dev.cubewhy.freefilemanager.vfs.VfsUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

class WebDavServerEngine(
    private val vfsManager: VfsManager,
    private val config: ServerConfig
) {
    private val guard = ServerPathGuard(vfsManager, config)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    fun start() {
        val ss = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress("0.0.0.0", config.webDavPort))
        }
        serverSocket = ss
        acceptJob = scope.launch {
            while (isActive && !ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                launch { handleConnection(client) }
            }
        }
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptJob?.cancel()
        scope.cancel()
    }

    private suspend fun handleConnection(socket: Socket) = withContext(Dispatchers.IO) {
        try {
            socket.soTimeout = 120_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())

            val requestLine = readAsciiLine(input) ?: return@withContext
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                sendSimpleResponse(output, 400, "Bad Request")
                return@withContext
            }
            val method = parts[0].uppercase(Locale.US)
            val rawTarget = parts[1].substringBefore('?')

            val headers = linkedMapOf<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase(Locale.US)
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                }
            }

            if (!checkAuth(headers["authorization"])) {
                sendSimpleResponse(
                    output,
                    401,
                    "Unauthorized",
                    extraHeaders = mapOf("WWW-Authenticate" to "Basic realm=\"FFM WebDAV\"")
                )
                return@withContext
            }

            val virtualPath = decodeRequestPath(rawTarget)

            when (method) {
                "OPTIONS" -> handleOptions(output)
                "PROPFIND" -> {
                    drainRequestBody(input, headers)
                    handlePropfind(virtualPath, headers["depth"] ?: "1", output)
                }
                "GET", "HEAD" -> handleGetOrHead(virtualPath, method == "HEAD", headers["range"], output)
                "PUT" -> handlePut(virtualPath, headers, input, output)
                "MKCOL" -> {
                    drainRequestBody(input, headers)
                    handleMkcol(virtualPath, output)
                }
                "DELETE" -> {
                    drainRequestBody(input, headers)
                    handleDelete(virtualPath, output)
                }
                "MOVE" -> {
                    drainRequestBody(input, headers)
                    handleMoveOrCopy(virtualPath, headers, isMove = true, output)
                }
                "COPY" -> {
                    drainRequestBody(input, headers)
                    handleMoveOrCopy(virtualPath, headers, isMove = false, output)
                }
                "LOCK" -> {
                    drainRequestBody(input, headers)
                    if (guard.permissions.readOnly) {
                        sendSimpleResponse(output, 403, "Forbidden")
                    } else {
                        val token = "opaquelocktoken:${UUID.randomUUID()}"
                        val xml = """<?xml version="1.0" encoding="utf-8"?>
<D:prop xmlns:D="DAV:"><D:lockdiscovery><D:activelock>
<D:locktype><D:write/></D:locktype>
<D:lockscope><D:exclusive/></D:lockscope>
<D:depth>0</D:depth>
<D:timeout>Second-600</D:timeout>
<D:locktoken><D:href>$token</D:href></D:locktoken>
</D:activelock></D:lockdiscovery></D:prop>""".toByteArray(Charsets.UTF_8)
                        sendBytesResponse(
                            output, 200, "OK", "application/xml; charset=utf-8", xml,
                            extraHeaders = mapOf("Lock-Token" to "<$token>")
                        )
                    }
                }
                "UNLOCK" -> {
                    drainRequestBody(input, headers)
                    sendSimpleResponse(output, 204, "No Content")
                }
                "PROPPATCH" -> {
                    drainRequestBody(input, headers)
                    if (guard.permissions.readOnly) {
                        sendSimpleResponse(output, 403, "Forbidden")
                    } else {
                        val href = encodeHref(virtualPath, isDir = false)
                        val xml = """<?xml version="1.0" encoding="utf-8"?>
<D:multistatus xmlns:D="DAV:"><D:response><D:href>$href</D:href>
<D:propstat><D:prop/><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
</D:response></D:multistatus>""".toByteArray(Charsets.UTF_8)
                        sendBytesResponse(output, 207, "Multi-Status", "application/xml; charset=utf-8", xml)
                    }
                }
                else -> sendSimpleResponse(output, 405, "Method Not Allowed")
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun checkAuth(authHeader: String?): Boolean {
        if (config.allowAnonymous) return true
        if (authHeader.isNullOrBlank() || !authHeader.startsWith("Basic ", ignoreCase = true)) {
            return false
        }
        val decoded = runCatching {
            String(Base64.decode(authHeader.substring(6).trim(), Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull() ?: return false
        val colon = decoded.indexOf(':')
        if (colon < 0) return false
        return guard.authenticate(decoded.substring(0, colon), decoded.substring(colon + 1))
    }

    private fun handleOptions(output: OutputStream) {
        val methods = buildList {
            add("OPTIONS")
            add("GET")
            add("HEAD")
            add("PROPFIND")
            if (guard.permissions.canUpload) {
                add("PUT")
                add("MKCOL")
                add("COPY")
            }
            if (guard.permissions.canDelete) add("DELETE")
            if (guard.permissions.canRenameMove) add("MOVE")
            if (!guard.permissions.readOnly) {
                add("LOCK")
                add("UNLOCK")
                add("PROPPATCH")
            }
        }.joinToString(", ")

        sendSimpleResponse(
            output,
            200,
            "OK",
            extraHeaders = mapOf(
                "DAV" to if (guard.permissions.readOnly) "1" else "1, 2",
                "Allow" to methods,
                "MS-Author-Via" to "DAV"
            )
        )
    }

    private suspend fun handlePropfind(virtualPath: String, depth: String, output: OutputStream) {
        val uri = guard.toVfsUri(virtualPath)
        if (uri == null) {
            sendSimpleResponse(output, 403, "Forbidden")
            return
        }
        val selfNode = runCatching { vfsManager.stat(uri) }.getOrNull()
        if (selfNode == null && virtualPath != "/") {
            sendSimpleResponse(output, 404, "Not Found")
            return
        }
        val effectiveSelf = selfNode ?: VfsNode(
            uri = uri,
            name = "",
            isDirectory = true,
            lastModified = System.currentTimeMillis()
        )

        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="utf-8"?>""")
        sb.append("""<D:multistatus xmlns:D="DAV:">""")
        sb.append(buildDavResponseXml(virtualPath, effectiveSelf))

        if (effectiveSelf.isDirectory && depth != "0") {
            val children = runCatching { guard.listChildren(virtualPath) }.getOrDefault(emptyList()).orEmpty()
            for (child in children) {
                val childPath = if (virtualPath == "/") "/${child.name}" else "${virtualPath.trimEnd('/')}/${child.name}"
                sb.append(buildDavResponseXml(childPath, child))
            }
        }

        sb.append("</D:multistatus>")
        sendBytesResponse(
            output,
            207,
            "Multi-Status",
            "application/xml; charset=utf-8",
            sb.toString().toByteArray(Charsets.UTF_8)
        )
    }

    private suspend fun handleGetOrHead(
        virtualPath: String,
        headOnly: Boolean,
        rangeHeader: String?,
        output: OutputStream
    ) = withContext(Dispatchers.IO) {
        val uri = guard.toVfsUri(virtualPath)
        if (uri == null) {
            sendSimpleResponse(output, 403, "Forbidden")
            return@withContext
        }
        val node = runCatching { vfsManager.stat(uri) }.getOrNull()
        if (node == null && virtualPath != "/") {
            sendSimpleResponse(output, 404, "Not Found")
            return@withContext
        }
        if (node == null || node.isDirectory) {
            val children = runCatching { guard.listChildren(virtualPath) }.getOrDefault(emptyList()).orEmpty()
            val html = buildDirectoryHtml(virtualPath, children).toByteArray(Charsets.UTF_8)
            if (headOnly) {
                sendSimpleResponse(
                    output, 200, "OK",
                    extraHeaders = mapOf(
                        "Content-Type" to "text/html; charset=utf-8",
                        "Content-Length" to html.size.toString()
                    )
                )
            } else {
                sendBytesResponse(output, 200, "OK", "text/html; charset=utf-8", html)
            }
            return@withContext
        }

        val totalSize = node.size.coerceAtLeast(0L)
        val mime = guessMimeType(node.name)
        val lastMod = formatHttpDate(node.lastModified)

        var start = 0L
        var end = (totalSize - 1L).coerceAtLeast(0L)
        var isPartial = false

        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=") && totalSize > 0L) {
            val rangeSpec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
            val dash = rangeSpec.indexOf('-')
            if (dash >= 0) {
                val startPart = rangeSpec.substring(0, dash).trim()
                val endPart = rangeSpec.substring(dash + 1).trim()
                if (startPart.isEmpty() && endPart.isNotEmpty()) {
                    val suffix = endPart.toLongOrNull() ?: 0L
                    start = (totalSize - suffix).coerceAtLeast(0L)
                    end = totalSize - 1L
                    isPartial = true
                } else if (startPart.isNotEmpty()) {
                    start = startPart.toLongOrNull() ?: 0L
                    end = endPart.toLongOrNull()?.coerceAtMost(totalSize - 1L) ?: (totalSize - 1L)
                    isPartial = true
                }
            }
            if (isPartial && (start !in 0L..end || start >= totalSize)) {
                sendSimpleResponse(
                    output, 416, "Range Not Satisfiable",
                    extraHeaders = mapOf("Content-Range" to "bytes */$totalSize")
                )
                return@withContext
            }
        }

        val contentLength = if (totalSize == 0L) 0L else (end - start + 1L)
        val statusCode = if (isPartial) 206 else 200
        val statusText = if (isPartial) "Partial Content" else "OK"

        val headerSb = StringBuilder()
        headerSb.append("HTTP/1.1 $statusCode $statusText\r\n")
        headerSb.append("Content-Type: $mime\r\n")
        headerSb.append("Content-Length: $contentLength\r\n")
        headerSb.append("Accept-Ranges: bytes\r\n")
        headerSb.append("Last-Modified: $lastMod\r\n")
        if (isPartial) {
            headerSb.append("Content-Range: bytes $start-$end/$totalSize\r\n")
        }
        headerSb.append("Connection: close\r\n\r\n")
        output.write(headerSb.toString().toByteArray(Charsets.ISO_8859_1))
        output.flush()

        if (!headOnly && contentLength > 0L) {
            vfsManager.openInputStream(uri).use { stream ->
                if (start > 0L) skipFully(stream, start)
                val buf = ByteArray(64 * 1024)
                var remaining = contentLength
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val read = stream.read(buf, 0, toRead)
                    if (read == -1) break
                    output.write(buf, 0, read)
                    remaining -= read
                }
                output.flush()
            }
        }
    }

    private suspend fun handlePut(
        virtualPath: String,
        headers: Map<String, String>,
        input: InputStream,
        output: OutputStream
    ) {
        if (!guard.permissions.canUpload) {
            sendSimpleResponse(output, 403, "Forbidden")
            return
        }
        val uri = guard.toVfsUri(virtualPath)
        if (uri == null || virtualPath == "/" || !vfsManager.isWritable(uri)) {
            sendSimpleResponse(output, 403, "Forbidden")
            return
        }

        if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
            withContext(Dispatchers.IO) {
                output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                output.flush()
            }
        }

        val existed = runCatching { vfsManager.exists(uri) }.getOrDefault(false)
        val isChunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
        val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L

        runCatching {
            vfsManager.openOutputStream(uri).use { dst ->
                if (isChunked) {
                    copyChunkedBody(input, dst)
                } else if (contentLength > 0L) {
                    copyFixedLength(input, dst, contentLength)
                }
                dst.flush()
            }
        }.onSuccess {
            if (existed) sendSimpleResponse(output, 204, "No Content")
            else sendSimpleResponse(output, 201, "Created")
        }.onFailure {
            sendSimpleResponse(output, 500, "Internal Server Error")
        }
    }

    private suspend fun handleMkcol(virtualPath: String, output: OutputStream) {
        if (!guard.permissions.canUpload) {
            sendSimpleResponse(output, 403, "Forbidden")
            return
        }
        val split = guard.splitParentAndName(virtualPath)
        if (split == null || !vfsManager.isWritable(split.first)) {
            sendSimpleResponse(output, 403, "Forbidden")
            return
        }
        val targetUri = vfsManager.resolve(split.first, split.second)
        if (runCatching { vfsManager.exists(targetUri) }.getOrDefault(false)) {
            sendSimpleResponse(output, 405, "Method Not Allowed")
            return
        }
        runCatching { vfsManager.createDirectory(split.first, split.second) }
            .onSuccess { sendSimpleResponse(output, 201, "Created") }
            .onFailure { sendSimpleResponse(output, 409, "Conflict") }
    }

    private suspend fun handleDelete(virtualPath: String, output: OutputStream) {
        if (!guard.permissions.canDelete) {
            sendSimpleResponse(output, 403, "Forbidden")
            return
        }
        val uri = guard.toVfsUri(virtualPath)
        if (uri == null || virtualPath == "/" || !vfsManager.isWritable(uri)) {
            sendSimpleResponse(output, 403, "Forbidden")
            return
        }
        if (!runCatching { vfsManager.exists(uri) }.getOrDefault(false)) {
            sendSimpleResponse(output, 404, "Not Found")
            return
        }
        runCatching { vfsManager.delete(uri) }
            .onSuccess { sendSimpleResponse(output, 204, "No Content") }
            .onFailure { sendSimpleResponse(output, 500, "Internal Server Error") }
    }

    private suspend fun handleMoveOrCopy(
        sourceVirtual: String,
        headers: Map<String, String>,
        isMove: Boolean,
        output: OutputStream
    ) {
        val allowed = if (isMove) guard.permissions.canRenameMove else guard.permissions.canUpload
        if (!allowed) {
            sendSimpleResponse(output, 403, "Forbidden")
            return
        }
        val rawDest = headers["destination"]
        if (rawDest.isNullOrBlank()) {
            sendSimpleResponse(output, 400, "Bad Request")
            return
        }
        val normalizedSource = guard.normalizeCanonicalVirtualPath(sourceVirtual)
        val destPathRaw = extractDestinationPath(rawDest)
        val normalizedDest = guard.normalizeCanonicalVirtualPath(decodeRequestPath(destPathRaw))
        val overwrite = !headers["overwrite"].equals("F", ignoreCase = true)

        if (normalizedSource == "/") {
            sendSimpleResponse(output, 403, "Forbidden")
            return
        }

        val srcUri = guard.toVfsUri(normalizedSource)
        val dstUri = guard.toVfsUri(normalizedDest)
        val dstSplit = guard.splitParentAndName(normalizedDest)
        if (srcUri == null || dstUri == null || dstSplit == null) {
            sendSimpleResponse(output, 403, "Forbidden")
            return
        }

        val srcNode = runCatching { vfsManager.stat(srcUri) }.getOrNull()
        if (srcNode == null) {
            sendSimpleResponse(output, 404, "Not Found")
            return
        }

        if (guard.isOverlapping(normalizedSource, normalizedDest, srcUri, dstUri)) {
            sendSimpleResponse(output, 403, "Forbidden")
            return
        }

        val dstParentNode = runCatching { vfsManager.stat(dstSplit.first) }.getOrNull()
        if (dstParentNode == null || !dstParentNode.isDirectory) {
            sendSimpleResponse(output, 409, "Conflict")
            return
        }
        if (!vfsManager.isWritable(dstSplit.first)) {
            sendSimpleResponse(output, 403, "Forbidden")
            return
        }

        val dstExists = runCatching { vfsManager.exists(dstUri) }.getOrDefault(false)
        if (dstExists && !overwrite) {
            sendSimpleResponse(output, 412, "Precondition Failed")
            return
        }
        if (dstExists && (!guard.permissions.canDelete || !vfsManager.isWritable(dstUri))) {
            sendSimpleResponse(output, 403, "Forbidden")
            return
        }

        val dstRootLocation = guard.canonicalizeUri(dstUri)
        if (!isMove && srcNode.isDirectory) {
            val validTree = runCatching {
                validateCopySourceTree(srcNode, dstRootLocation, mutableSetOf())
            }.getOrDefault(false)
            if (!validTree) {
                sendSimpleResponse(output, 403, "Forbidden")
                return
            }
        }

        runCatching {
            if (dstExists) vfsManager.delete(dstUri)
            if (isMove) {
                val moved = vfsManager.providerFor(srcUri).moveDirect(srcUri, dstSplit.first, dstSplit.second)
                if (!moved) {
                    copyNodeToExactTarget(
                        source = srcNode,
                        targetParent = dstSplit.first,
                        targetName = dstSplit.second,
                        dstRootLocation = dstRootLocation,
                        visitedCanonicalDirs = mutableSetOf()
                    )
                    vfsManager.delete(srcUri)
                }
            } else {
                copyNodeToExactTarget(
                    source = srcNode,
                    targetParent = dstSplit.first,
                    targetName = dstSplit.second,
                    dstRootLocation = dstRootLocation,
                    visitedCanonicalDirs = mutableSetOf()
                )
            }
        }.onSuccess {
            if (dstExists) sendSimpleResponse(output, 204, "No Content")
            else sendSimpleResponse(output, 201, "Created")
        }.onFailure {
            sendSimpleResponse(output, 500, "Internal Server Error")
        }
    }

    private suspend fun validateCopySourceTree(
        source: VfsNode,
        dstRootLocation: ServerPathGuard.CanonicalLocation,
        visitedCanonicalDirs: MutableSet<ServerPathGuard.CanonicalLocation>
    ): Boolean {
        val srcLocation = guard.canonicalizeUri(source.uri)
        if (guard.locationsOverlap(srcLocation, dstRootLocation)) {
            return false
        }
        if (!source.isDirectory) return true
        if (!visitedCanonicalDirs.add(srcLocation)) {
            return false
        }
        return try {
            val children = vfsManager.list(source.uri).filterNot { it.isParentEntry }
            for (child in children) {
                if (!validateCopySourceTree(child, dstRootLocation, visitedCanonicalDirs)) {
                    return false
                }
            }
            true
        } finally {
            visitedCanonicalDirs.remove(srcLocation)
        }
    }

    private suspend fun copyNodeToExactTarget(
        source: VfsNode,
        targetParent: VfsUri,
        targetName: String,
        dstRootLocation: ServerPathGuard.CanonicalLocation,
        visitedCanonicalDirs: MutableSet<ServerPathGuard.CanonicalLocation>
    ) {
        val srcLocation = guard.canonicalizeUri(source.uri)
        if (guard.locationsOverlap(srcLocation, dstRootLocation)) {
            throw IllegalArgumentException("Overlapping source and destination")
        }
        if (source.isDirectory) {
            if (!visitedCanonicalDirs.add(srcLocation)) {
                throw IllegalArgumentException("Cyclic directory link detected")
            }
            try {
                val destDir = vfsManager.createDirectory(targetParent, targetName)
                val children = vfsManager.list(source.uri).filterNot { it.isParentEntry }
                for (child in children) {
                    copyNodeToExactTarget(
                        source = child,
                        targetParent = destDir,
                        targetName = child.name,
                        dstRootLocation = dstRootLocation,
                        visitedCanonicalDirs = visitedCanonicalDirs
                    )
                }
            } finally {
                visitedCanonicalDirs.remove(srcLocation)
            }
        } else {
            val destUri = vfsManager.resolve(targetParent, targetName)
            vfsManager.openInputStream(source.uri).use { i ->
                vfsManager.openOutputStream(destUri).use { o -> i.copyTo(o, 64 * 1024) }
            }
        }
    }

    private fun extractDestinationPath(rawDest: String): String {
        val parsedPath = runCatching { URI(rawDest).rawPath }.getOrNull()
        if (!parsedPath.isNullOrEmpty()) return parsedPath

        val withoutQuery = rawDest.substringBefore('#').substringBefore('?')
        val schemeIdx = withoutQuery.indexOf("://")
        if (schemeIdx >= 0) {
            val pathStart = withoutQuery.indexOf('/', schemeIdx + 3)
            return if (pathStart >= 0) withoutQuery.substring(pathStart) else "/"
        }
        return withoutQuery
    }

    private fun buildDavResponseXml(virtualPath: String, node: VfsNode): String {
        val href = encodeHref(virtualPath, node.isDirectory)
        val displayName = escapeXml(node.name.ifEmpty { "/" })
        val lastMod = formatHttpDate(node.lastModified)
        val resourceType = if (node.isDirectory) "<D:collection/>" else ""
        val sizeTag = if (node.isDirectory) "" else "<D:getcontentlength>${node.size.coerceAtLeast(0L)}</D:getcontentlength>"
        val contentTypeTag = if (node.isDirectory) "" else "<D:getcontenttype>${escapeXml(guessMimeType(node.name))}</D:getcontenttype>"
        return """<D:response>
<D:href>$href</D:href>
<D:propstat>
<D:prop>
<D:displayname>$displayName</D:displayname>
<D:resourcetype>$resourceType</D:resourcetype>
<D:getlastmodified>$lastMod</D:getlastmodified>
$sizeTag
$contentTypeTag
</D:prop>
<D:status>HTTP/1.1 200 OK</D:status>
</D:propstat>
</D:response>"""
    }

    private fun buildDirectoryHtml(virtualPath: String, children: List<VfsNode>): String {
        val sb = StringBuilder()
        sb.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Index of ${escapeXml(virtualPath)}</title></head><body>")
        sb.append("<h2>Index of ${escapeXml(virtualPath)}</h2><hr><ul>")
        if (virtualPath != "/") {
            val parent = guard.normalizeVirtualPath(virtualPath, "..")
            sb.append("<li><a href=\"${encodeHref(parent, true)}\">../</a></li>")
        }
        for (child in children.sortedWith(compareBy<VfsNode> { !it.isDirectory }.thenBy { it.name.lowercase() })) {
            val childPath = if (virtualPath == "/") "/${child.name}" else "${virtualPath.trimEnd('/')}/${child.name}"
            val href = encodeHref(childPath, child.isDirectory)
            val label = escapeXml(if (child.isDirectory) "${child.name}/" else child.name)
            sb.append("<li><a href=\"$href\">$label</a></li>")
        }
        sb.append("</ul><hr></body></html>")
        return sb.toString()
    }

    private fun decodeRequestPath(rawPath: String): String {
        val decoded = runCatching {
            URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(rawPath)
        return guard.normalizeVirtualPath("/", decoded)
    }

    private fun encodeHref(virtualPath: String, isDir: Boolean): String {
        val normalized = guard.normalizeVirtualPath("/", virtualPath)
        if (normalized == "/") return "/"
        val encoded = normalized.trimStart('/').split('/').joinToString("/") { seg ->
            URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
        return if (isDir) "/$encoded/" else "/$encoded"
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun guessMimeType(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isEmpty()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private fun formatHttpDate(millis: Long): String {
        val df = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
        }
        return df.format(Date(if (millis > 0L) millis else System.currentTimeMillis()))
    }

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            }
            if (b == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.ISO_8859_1)
            }
            baos.write(b)
            prev = b
        }
    }

    private fun drainRequestBody(input: InputStream, headers: Map<String, String>) {
        val len = headers["content-length"]?.toLongOrNull() ?: 0L
        if (len > 0L) {
            skipFully(input, len)
        }
    }

    private fun copyFixedLength(input: InputStream, dst: OutputStream, length: Long) {
        val buf = ByteArray(64 * 1024)
        var remaining = length
        while (remaining > 0L) {
            val read = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (read == -1) break
            dst.write(buf, 0, read)
            remaining -= read
        }
    }

    private fun copyChunkedBody(input: InputStream, dst: OutputStream) {
        while (true) {
            val sizeLine = readAsciiLine(input)?.substringBefore(';')?.trim() ?: break
            val chunkSize = sizeLine.toLongOrNull(16) ?: break
            if (chunkSize == 0L) {
                while (true) {
                    val trailer = readAsciiLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            copyFixedLength(input, dst, chunkSize)
            readAsciiLine(input)
        }
    }

    private fun skipFully(input: InputStream, bytes: Long) {
        var remaining = bytes
        val buf = ByteArray(8192)
        while (remaining > 0L) {
            val read = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (read == -1) break
            remaining -= read
        }
    }

    private fun sendSimpleResponse(
        output: OutputStream,
        code: Int,
        reason: String,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $code $reason\r\n")
        sb.append("Content-Length: 0\r\n")
        for ((k, v) in extraHeaders) sb.append("$k: $v\r\n")
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun sendBytesResponse(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $code $reason\r\n")
        sb.append("Content-Type: $contentType\r\n")
        sb.append("Content-Length: ${body.size}\r\n")
        for ((k, v) in extraHeaders) sb.append("$k: $v\r\n")
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }
}