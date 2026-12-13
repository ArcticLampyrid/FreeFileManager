package dev.cubewhy.freefilemanager.search

import dev.cubewhy.freefilemanager.vfs.VfsManager
import dev.cubewhy.freefilemanager.vfs.VfsNode
import dev.cubewhy.freefilemanager.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

class VfsSearchEngine(private val vfsManager: VfsManager) {
    fun search(request: SearchRequest): Flow<SearchProgressState> {
        val fastPath = vfsManager.searchFastPath(request) ?: return searchGeneric(request)
        return channelFlow {
            try {
                fastPath.collect { send(it) }
            } catch (_: UnsupportedOperationException) {
                searchGeneric(request).collect { send(it) }
            }
        }
    }

    fun searchGeneric(request: SearchRequest): Flow<SearchProgressState> = channelFlow {
        val startTime = System.currentTimeMillis()
        val nameMatcher =
            buildNameMatcher(request.nameQuery, request.nameMatchMode, request.nameMatchCase)
        val contentMatcher = buildContentMatcher(
            request.contentQuery,
            request.contentUseRegex,
            request.contentMatchCase
        )
        val hasContentFilter = contentMatcher != null
        val rootDisplay = request.rootUri.displayPath().trimEnd('/')

        val scanned = AtomicInteger(0)
        val hits = Collections.synchronizedList(ArrayList<SearchHit>())
        val done = AtomicBoolean(false)

        val emitterJob = launch {
            while (!done.get()) {
                delay(60L.milliseconds)
                val snapshot = synchronized(hits) { hits.toList() }
                send(
                    SearchProgressState(
                        isRunning = true,
                        scannedCount = scanned.get(),
                        hits = snapshot,
                        elapsedMs = System.currentTimeMillis() - startTime
                    )
                )
            }
        }

        try {
            val dirQueue = Channel<VfsUri>(Channel.UNLIMITED)
            val inFlight = AtomicInteger(1)
            val visitedLocalDirs = ConcurrentHashMap.newKeySet<String>()

            if (request.rootUri.scheme == VfsUri.SCHEME_LOCAL) {
                runCatching { File(request.rootUri.path).canonicalPath }.getOrNull()
                    ?.let { visitedLocalDirs.add(it) }
            }
            dirQueue.trySend(request.rootUri)

            val workerCount = if (request.includeSubdirectories) {
                Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
            } else {
                1
            }

            coroutineScope {
                repeat(workerCount) {
                    launch(Dispatchers.IO) {
                        for (dirUri in dirQueue) {
                            try {
                                currentCoroutineContext().ensureActive()
                                val children = runCatching { vfsManager.listLight(dirUri) }
                                    .getOrDefault(emptyList())

                                for (node in children) {
                                    currentCoroutineContext().ensureActive()
                                    if (node.isParentEntry) continue
                                    if (!request.includeHidden && node.name.startsWith(".")) continue

                                    scanned.incrementAndGet()

                                    if (node.isDirectory && request.includeSubdirectories) {
                                        val shouldDescend =
                                            if (node.uri.scheme == VfsUri.SCHEME_LOCAL) {
                                                val canonical = runCatching {
                                                    File(node.uri.path).canonicalPath
                                                }.getOrDefault(node.uri.path)
                                                visitedLocalDirs.add(canonical)
                                            } else {
                                                true
                                            }
                                        if (shouldDescend) {
                                            inFlight.incrementAndGet()
                                            dirQueue.trySend(node.uri)
                                        }
                                    }

                                    if (!nameMatcher(node.name)) continue

                                    if (hasContentFilter) {
                                        if (node.isDirectory || node.size == 0L) continue
                                        val match =
                                            scanFileContent(node, contentMatcher) ?: continue
                                        val rel =
                                            buildRelativePath(rootDisplay, node.uri.displayPath())
                                        hits.add(
                                            SearchHit(
                                                node = node,
                                                relativePath = rel,
                                                matchLineNumber = match.first,
                                                matchPreview = match.second
                                            )
                                        )
                                    } else {
                                        val rel =
                                            buildRelativePath(rootDisplay, node.uri.displayPath())
                                        hits.add(SearchHit(node = node, relativePath = rel))
                                    }
                                }
                            } finally {
                                if (inFlight.decrementAndGet() == 0) {
                                    dirQueue.close()
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            done.set(true)
            emitterJob.cancel()
        }

        val finalHits = synchronized(hits) { hits.toList() }
        send(
            SearchProgressState(
                isRunning = false,
                scannedCount = scanned.get(),
                hits = finalHits,
                elapsedMs = System.currentTimeMillis() - startTime
            )
        )
    }.flowOn(Dispatchers.IO)

    private fun buildNameMatcher(
        query: String,
        mode: NameMatchMode,
        matchCase: Boolean
    ): (String) -> Boolean {
        if (query.isEmpty()) return { true }
        val ignoreCase = !matchCase
        return when (mode) {
            NameMatchMode.CONTAINS -> { name -> name.contains(query, ignoreCase = ignoreCase) }
            NameMatchMode.STARTS_WITH -> { name -> name.startsWith(query, ignoreCase = ignoreCase) }
            NameMatchMode.ENDS_WITH -> { name -> name.endsWith(query, ignoreCase = ignoreCase) }
            NameMatchMode.EXACT -> { name -> name.equals(query, ignoreCase = ignoreCase) }
            NameMatchMode.WILDCARD -> { name ->
                val regex = wildcardToRegex(query, ignoreCase)
                regex.matches(name)
            }

            NameMatchMode.REGEX -> { name ->
                val options = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
                val regex = Regex(query, options)
                regex.containsMatchIn(name)
            }
        }
    }

    private fun buildContentMatcher(
        query: String,
        useRegex: Boolean,
        matchCase: Boolean
    ): ((String) -> Boolean)? {
        if (query.isEmpty()) return null
        val ignoreCase = !matchCase
        return if (useRegex) { line ->
            val options = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
            val regex = Regex(query, options)
            regex.containsMatchIn(line)
        } else {
            { line -> line.contains(query, ignoreCase = ignoreCase) }
        }
    }

    private suspend fun scanFileContent(
        node: VfsNode,
        matcher: (String) -> Boolean
    ): Pair<Int, String>? {
        return runCatching {
            vfsManager.openInputStream(node.uri).use { raw ->
                BufferedReader(
                    InputStreamReader(
                        BufferedInputStream(raw, 64 * 1024),
                        Charsets.UTF_8
                    ), 64 * 1024
                ).use { reader ->
                    var lineNum = 0
                    while (true) {
                        if ((lineNum and 0xFF) == 0) {
                            currentCoroutineContext().ensureActive()
                        }
                        val line = reader.readLine() ?: break
                        lineNum++
                        if (matcher(line)) {
                            return@use lineNum to line.trim().take(120)
                        }
                    }
                    null
                }
            }
        }.getOrNull()
    }

    private fun wildcardToRegex(pattern: String, ignoreCase: Boolean): Regex {
        val sb = StringBuilder(pattern.length + 16)
        sb.append('^')
        for (ch in pattern) {
            when (ch) {
                '*' -> sb.append(".*")
                '?' -> sb.append('.')
                '.', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|', '\\' -> {
                    sb.append('\\').append(ch)
                }

                else -> sb.append(ch)
            }
        }
        sb.append('$')
        val options = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
        return Regex(sb.toString(), options)
    }

    private fun buildRelativePath(rootDisplay: String, fullDisplay: String): String {
        if (rootDisplay.isEmpty() || rootDisplay == "/") return fullDisplay
        return fullDisplay.removePrefix(rootDisplay).trimStart('/').ifEmpty { fullDisplay }
    }

    companion object {
        internal fun buildNameMatcher(
            query: String,
            mode: NameMatchMode,
            matchCase: Boolean
        ): (String) -> Boolean {
            if (query.isEmpty()) return { true }
            val ignoreCase = !matchCase
            return when (mode) {
                NameMatchMode.CONTAINS -> { name -> name.contains(query, ignoreCase = ignoreCase) }
                NameMatchMode.STARTS_WITH -> { name -> name.startsWith(query, ignoreCase = ignoreCase) }
                NameMatchMode.ENDS_WITH -> { name -> name.endsWith(query, ignoreCase = ignoreCase) }
                NameMatchMode.EXACT -> { name -> name.equals(query, ignoreCase = ignoreCase) }
                NameMatchMode.WILDCARD -> { name ->
                    val options = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
                    val regex = Regex(wildcardToRegexPattern(query), options)
                    regex.matches(name)
                }
                NameMatchMode.REGEX -> { name ->
                    val options = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
                    val regex = Regex(query, options)
                    regex.containsMatchIn(name)
                }
            }
        }

        internal fun wildcardToRegexPattern(pattern: String): String {
            val sb = StringBuilder(pattern.length + 16)
            sb.append('^')
            for (ch in pattern) {
                when (ch) {
                    '*' -> sb.append(".*")
                    '?' -> sb.append('.')
                    '.', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|', '\\' -> {
                        sb.append('\\').append(ch)
                    }
                    else -> sb.append(ch)
                }
            }
            sb.append('$')
            return sb.toString()
        }
    }
}