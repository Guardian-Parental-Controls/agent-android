package com.guardian.agent.files

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.Settings
import android.util.Log
import com.guardian.agent.GuardianApplication
import com.guardian.agent.telemetry.AgentRestClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URLConnection
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Background file browser jobs for the Android agent.
 *
 * The WebSocket command only acknowledges the job; filesystem work and HTTP
 * callbacks run on Dispatchers.IO. File contents move over the server's
 * bearer-authenticated transfer endpoints, never over the policy WebSocket.
 */
class FileBrowserManager(private val context: Context) {
    private val app: GuardianApplication = GuardianApplication.from(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()
    private val activeJobs = ConcurrentHashMap<String, AtomicBoolean>()
    private val publishLock = Any()

    private data class StorageRoot(
        val id: String,
        val name: String,
        val kind: String,
        val path: String,
        val removable: Boolean = false,
    )

    private class AgentException(
        val code: String,
        message: String,
        val notify: Boolean = true,
    ) : Exception(message)

    private enum class ControlState { ACTIVE, CANCELED }

    private class JobContext(
        val jobId: String,
        val operation: String,
        val token: String,
        val baseUrl: String,
        val slot: AtomicBoolean,
    ) {
        fun url(path: String = ""): String =
            "$baseUrl/agent/files/jobs/$jobId$path"
    }

    private data class ResolvedFolder(val folder: File, val root: StorageRoot)
    private data class FinalChoice(val name: String, val file: File, val replaced: Boolean)

    // ------------------------------------------------------------------
    // Command entry points
    // ------------------------------------------------------------------

    fun startJob(
        jobId: String,
        operation: String,
        token: String,
        spec: JSONObject,
        resumeOffset: Long,
    ): Boolean {
        if (!validJobId(jobId) || token.isEmpty() || token.length > 256) return false
        if (operation !in VALID_OPERATIONS) return false
        val config = app.configStore.load()
        val baseUrl = AgentRestClient.restBaseUrl(config.serverUrl)
        if (baseUrl.isBlank()) return false
        activeJobs[jobId]?.set(true)
        val slot = AtomicBoolean(false)
        activeJobs[jobId] = slot
        val job = JobContext(jobId, operation, token, baseUrl, slot)
        scope.launch {
            runJob(job, spec, resumeOffset.coerceAtLeast(0L))
        }
        return true
    }

    /** Opens the system screen where the user can grant all-files access. */
    fun openAllFilesSettings(): Boolean {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}"),
            )
        } else {
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}"),
            )
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val fallback = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                    fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(fallback)
                } else {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
                true
            } catch (_: Exception) {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun validJobId(jobId: String): Boolean =
        jobId.isNotEmpty() && jobId.length <= 64 && jobId.all { it.isLetterOrDigit() || it == '-' || it == '_' }

    private fun runJob(job: JobContext, spec: JSONObject, resumeOffset: Long) {
        try {
            val result = when (job.operation) {
                "roots" -> runRoots(job)
                "browse" -> runBrowse(job, spec)
                "search" -> runSearch(job, spec)
                "download", "preview" -> runSendFile(job, spec, resumeOffset)
                "upload" -> runUpload(job, spec, resumeOffset)
                else -> throw AgentException("invalid_request", "Unsupported file operation")
            }
            sendSuccess(job, result)
        } catch (error: AgentException) {
            if (error.notify) sendFailure(job, error.code, error.message ?: "The file operation failed")
        } catch (_: Exception) {
            Log.w(TAG, "File job failed with an unexpected error")
            sendFailure(job, "io_error", "The device could not complete the file operation")
        } finally {
            activeJobs.remove(job.jobId, job.slot)
        }
    }

    // ------------------------------------------------------------------
    // Storage roots and permission state
    // ------------------------------------------------------------------

    private fun hasReadAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }

    private fun hasWriteAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            hasReadAccess() &&
                context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }

    private fun canonicalRootPath(file: File): String {
        val path = try {
            file.canonicalPath
        } catch (_: IOException) {
            file.absolutePath
        }
        return path.trimEnd('/').ifEmpty { "/" }
    }

    private fun primaryRoot(): StorageRoot {
        val dir = Environment.getExternalStorageDirectory()
        return StorageRoot(
            id = "primary",
            name = "Device storage",
            kind = "internal",
            path = canonicalRootPath(dir),
        )
    }

    private fun primaryPathOrFallback(): String {
        return try {
            canonicalRootPath(Environment.getExternalStorageDirectory())
        } catch (_: Exception) {
            "/storage/emulated/0"
        }
    }

    private fun activeRoots(): List<StorageRoot> {
        val roots = mutableListOf<StorageRoot>()
        val primary = primaryRoot()
        roots.add(primary)
        if (!hasReadAccess() || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return roots
        val storageManager = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager ?: return roots
        try {
            for (volume in storageManager.storageVolumes) {
                val directory = volume.directory ?: continue
                val path = canonicalRootPath(directory)
                if (path == primary.path || roots.any { it.path == path }) continue
                if (!directory.exists() || !directory.isDirectory) continue
                val description = try {
                    volume.getDescription(context)
                } catch (_: Exception) {
                    null
                }?.takeIf { it.isNotBlank() } ?: "Storage"
                val id = "volume-" + Integer.toHexString(path.hashCode())
                roots.add(
                    StorageRoot(
                        id = id,
                        name = description,
                        kind = if (volume.isRemovable) "removable" else "internal",
                        path = path,
                        removable = volume.isRemovable,
                    ),
                )
            }
        } catch (_: Exception) {
            // Extra storage volumes are optional.
        }
        return roots
    }

    private fun findRoot(storageId: String): StorageRoot? {
        val roots = activeRoots()
        if (storageId.isBlank()) return roots.firstOrNull()
        return roots.firstOrNull { it.id == storageId }
    }

    private fun runRoots(job: JobContext): JSONObject {
        checkActive(job)
        val storages = JSONArray()
        val primaryPath = primaryPathOrFallback()
        if (!hasReadAccess()) {
            storages.put(
                JSONObject()
                    .put("id", "primary")
                    .put("name", "Device storage")
                    .put("kind", "internal")
                    .put("readable", false)
                    .put("writable", false)
                    .put("access_state", "permission_required")
                    .put("message", "Allow Guardian all-files access to browse and transfer shared storage."),
            )
            return JSONObject()
                .put("storages", storages)
                .put(
                    "permission_message",
                    "Android needs all-files access for shared storage. Other apps' private folders remain inaccessible.",
                )
        }
        val writeAccess = hasWriteAccess()
        val roots = activeRoots()
        if (roots.isEmpty()) {
            storages.put(
                JSONObject()
                    .put("id", "primary")
                    .put("name", "Device storage")
                    .put("kind", "internal")
                    .put("readable", false)
                    .put("writable", false)
                    .put("access_state", "unavailable")
                    .put("message", "Shared storage is not available on this device."),
            )
        } else {
            for (root in roots) {
                val directory = File(root.path)
                val ready = directory.exists() && directory.isDirectory
                storages.put(
                    JSONObject()
                        .put("id", root.id)
                        .put("name", root.name)
                        .put("kind", root.kind)
                        .put("readable", ready)
                        .put("writable", ready && writeAccess)
                        .put("access_state", if (ready) "ready" else "unavailable")
                        .put("message", if (ready) "" else "This storage is not currently available."),
                )
            }
        }
        return JSONObject()
            .put("storages", storages)
            .put(
                "permission_message",
                "Files inside other apps' Android/data and Android/obb folders are not accessible on Android.",
            )
    }

    // ------------------------------------------------------------------
    // Path safety
    // ------------------------------------------------------------------

    private fun normalizeDisplayPath(raw: String): File {
        if (raw.isEmpty() || raw.length > 4096 || raw.contains('\u0000')) {
            throw AgentException("invalid_path", "The path is not valid")
        }
        val file = File(raw)
        if (!file.isAbsolute) throw AgentException("invalid_path", "The path must be absolute")
        for (part in raw.split('/')) {
            if (part == "..") throw AgentException("invalid_path", "The path is not valid")
        }
        return file
    }

    private fun isWithinRoot(rootPath: String, path: String): Boolean {
        if (path == rootPath) return true
        val prefix = if (rootPath.endsWith("/")) rootPath else "$rootPath/"
        return path.startsWith(prefix)
    }

    private fun isBlockedSharedDir(rootPath: String, path: String): Boolean {
        val blocked = listOf(
            "$rootPath/Android/data",
            "$rootPath/Android/obb",
        )
        return blocked.any { blockedDir -> path == blockedDir || path.startsWith("$blockedDir/") }
    }

    private fun isProtectedPath(path: String, root: StorageRoot): Boolean {
        val privateDirObjects = listOf(
            context.dataDir,
            context.filesDir,
            context.cacheDir,
            context.noBackupFilesDir,
            context.codeCacheDir,
        )
        val privateDirs = mutableListOf<String>()
        for (dir in privateDirObjects) {
            privateDirs.add(
                try {
                    dir.canonicalPath
                } catch (_: IOException) {
                    dir.absolutePath
                },
            )
        }
        privateDirs.add("/data/data/${context.packageName}")
        privateDirs.add("/data/user/0/${context.packageName}")
        for (dir in privateDirs) {
            if (path == dir || path.startsWith("${dir.trimEnd('/')}/")) return true
        }
        if (isBlockedSharedDir(root.path, path)) return true
        // Protect the same restricted trees on any mounted volume under a path.
        if (path.contains("/Android/data/") || path.endsWith("/Android/data") ||
            path.contains("/Android/obb/") || path.endsWith("/Android/obb")
        ) {
            // Our own app cannot access other apps' private directories. Keep
            // those folders hidden even if a vendor build allows listing them.
            if (!path.contains("/Android/media/")) return true
        }
        val name = File(path).name
        if (isInternalTempName(name)) return true
        return false
    }

    private fun isInternalTempName(name: String): Boolean =
        name.startsWith(".guardian-upload-") && name.endsWith(".part")

    private fun resolveExisting(raw: String, root: StorageRoot, wantDir: Boolean): File {
        val requested = if (raw.isBlank()) File(root.path) else normalizeDisplayPath(raw)
        val canonical = try {
            requested.canonicalFile
        } catch (_: IOException) {
            throw AgentException("not_found", "The file or folder was not found")
        }
        if (!isWithinRoot(root.path, canonical.path)) {
            throw AgentException("invalid_path", "The path is outside the selected storage")
        }
        if (isProtectedPath(canonical.path, root)) {
            throw AgentException("permission_denied", "This location is not accessible")
        }
        if (wantDir && !canonical.isDirectory) {
            throw AgentException("invalid_path", "This is not a folder")
        }
        if (!wantDir && !canonical.isFile) {
            throw AgentException("invalid_path", "This is not a file")
        }
        return canonical
    }

    private fun resolveFolder(rawPath: String, storageId: String): ResolvedFolder {
        if (!hasReadAccess()) {
            throw AgentException("permission_denied", "Allow Guardian all-files access to browse shared storage.")
        }
        val root = findRoot(storageId) ?: throw AgentException("not_found", "The selected storage was not found")
        val folder = resolveExisting(rawPath, root, wantDir = true)
        if (!folder.canRead()) throw AgentException("permission_denied", "This folder cannot be opened")
        return ResolvedFolder(folder, root)
    }

    private fun validateFilename(name: String): Boolean {
        if (name.isEmpty() || name.toByteArray(Charsets.UTF_8).size > 255) return false
        if (name == "." || name == "..") return false
        if (name.contains('/') || name.contains('\\')) return false
        if (name.any { it.code < 32 || it.code == 127 }) return false
        return true
    }

    // ------------------------------------------------------------------
    // Entries, browse and search
    // ------------------------------------------------------------------

    private fun guessMime(name: String): String {
        val guessed = URLConnection.guessContentTypeFromName(name)
        if (!guessed.isNullOrBlank()) return guessed
        val lower = name.lowercase(Locale.ROOT)
        val ext = if (lower.contains('.')) lower.substringAfterLast('.') else ""
        return when (ext) {
            "txt", "md", "markdown", "log", "csv", "tsv", "json", "xml", "yaml", "yml", "ini",
            "conf", "cfg", "toml", "rs", "py", "js", "mjs", "cjs", "ts", "tsx", "jsx", "html", "htm",
            "css", "scss", "sh", "bash", "zsh", "c", "h", "cpp", "hpp", "java", "kt", "kts", "sql",
            "go", "rb", "php", "lua", "diff", "patch", "properties", "env", "gitignore" -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    private fun modifiedSeconds(file: File): Double {
        val millis = file.lastModified()
        return if (millis > 0L) millis / 1000.0 else 0.0
    }

    private fun entryJson(displayName: String, canonical: File): JSONObject {
        val isDirectory = canonical.isDirectory
        val readable = if (isDirectory) {
            try {
                canonical.canRead() && (canonical.listFiles() != null)
            } catch (_: SecurityException) {
                false
            }
        } else {
            canonical.canRead()
        }
        val writable = canonical.canWrite()
        return JSONObject()
            .put("name", displayName)
            .put("path", canonical.path)
            .put("kind", if (isDirectory) "directory" else "file")
            .put("size", if (isDirectory) JSONObject.NULL else canonical.length())
            .put("modified", modifiedSeconds(canonical))
            .put("mime", if (isDirectory) "application/octet-stream" else guessMime(displayName))
            .put("readable", readable)
            .put("writable", writable)
    }

    private fun breadcrumbs(root: StorageRoot, folder: File): JSONArray {
        val crumbs = JSONArray()
        crumbs.put(JSONObject().put("name", root.name).put("path", root.path))
        val rootPath = root.path
        val folderPath = folder.path
        if (folderPath != rootPath) {
            val relative = folderPath.removePrefix(rootPath).trimStart('/')
            var current = rootPath
            for (part in relative.split('/')) {
                if (part.isEmpty()) continue
                current = "$current/$part"
                crumbs.put(JSONObject().put("name", part).put("path", current))
            }
        }
        return crumbs
    }

    private fun runBrowse(job: JobContext, spec: JSONObject): JSONObject {
        checkActive(job)
        val storageId = spec.optString("storage_id", "")
        val resolved = resolveFolder(spec.optString("path", ""), storageId)
        val root = resolved.root
        val folder = resolved.folder
        val showHidden = spec.optBoolean("show_hidden", false)
        val sortKey = spec.optString("sort", "name").ifBlank { "name" }
        val descending = spec.optString("order", "asc").equals("desc", ignoreCase = true)
        val offset = (spec.optLong("offset", 0L).coerceAtLeast(0L)).toInt()
        val limit = spec.optLong("limit", 100L).coerceIn(1L, 200L).toInt()

        val children = try {
            folder.listFiles()
        } catch (_: SecurityException) {
            throw AgentException("permission_denied", "This folder cannot be opened")
        } ?: throw AgentException("permission_denied", "This folder cannot be opened")

        val entries = mutableListOf<Pair<String, JSONObject>>()
        for (child in children) {
            val name = child.name
            if (name.isEmpty() || (!showHidden && name.startsWith("."))) continue
            if (isInternalTempName(name)) continue
            val canonical = try {
                child.canonicalFile
            } catch (_: IOException) {
                continue
            }
            // Skip symlinks so a link cannot escape the selected storage.
            if (canonical.path != child.path) continue
            if (!isWithinRoot(root.path, canonical.path)) continue
            if (isProtectedPath(canonical.path, root)) continue
            if (canonical.exists()) {
                entries.add(name to entryJson(name, canonical))
            }
        }

        val comparator = Comparator<Pair<String, JSONObject>> { left, right ->
            val l = left.second
            val r = right.second
            val result = when (sortKey) {
                "size" -> l.optDouble("size", 0.0).compareTo(r.optDouble("size", 0.0))
                    .takeIf { it != 0 } ?: left.first.lowercase(Locale.ROOT).compareTo(right.first.lowercase(Locale.ROOT))
                "modified" -> l.optDouble("modified", 0.0).compareTo(r.optDouble("modified", 0.0))
                    .takeIf { it != 0 } ?: left.first.lowercase(Locale.ROOT).compareTo(right.first.lowercase(Locale.ROOT))
                "kind" -> l.optString("kind").compareTo(r.optString("kind"))
                    .takeIf { it != 0 } ?: left.first.lowercase(Locale.ROOT).compareTo(right.first.lowercase(Locale.ROOT))
                else -> left.first.lowercase(Locale.ROOT).compareTo(right.first.lowercase(Locale.ROOT))
            }
            if (descending) -result else result
        }
        entries.sortWith(comparator)

        val total = entries.size
        val page = JSONArray()
        for (index in offset until minOf(total, offset + limit)) {
            page.put(entries[index].second)
        }
        val nextOffset = if (offset + page.length() < total) offset + page.length() else null
        val result = JSONObject()
            .put("storage_id", root.id)
            .put("path", folder.path)
            .put("breadcrumbs", breadcrumbs(root, folder))
            .put("entries", page)
            .put("total", total)
        if (nextOffset != null) result.put("next_offset", nextOffset) else result.put("next_offset", JSONObject.NULL)
        return result
    }

    private fun runSearch(job: JobContext, spec: JSONObject): JSONObject {
        checkActive(job)
        val resolved = resolveFolder(spec.optString("path", ""), spec.optString("storage_id", ""))
        val root = resolved.root
        val queryRaw = spec.optString("query", "").trim()
        if (queryRaw.isEmpty()) throw AgentException("invalid_request", "A search query is required")
        val query = queryRaw.lowercase(Locale.ROOT)
        val showHidden = spec.optBoolean("show_hidden", false)
        val limit = spec.optLong("limit", 100L).coerceIn(1L, 200L).toInt()
        val started = System.nanoTime()
        var lastControl = System.nanoTime()
        var scanned = 0
        var truncated = false
        val results = mutableListOf<Pair<String, JSONObject>>()

        class Pending(val directory: File, val depth: Int)
        val stack = ArrayDeque<Pending>()
        stack.addLast(Pending(resolved.folder, 0))

        while (stack.isNotEmpty()) {
            if (System.nanoTime() - lastControl >= 250_000_000L) {
                if (checkControl(job) == ControlState.CANCELED) {
                    throw AgentException("canceled", "Canceled", notify = false)
                }
                lastControl = System.nanoTime()
                if (System.nanoTime() - started >= 8_000_000_000L) {
                    truncated = true
                    break
                }
            }
            val current = stack.removeLast()
            val children = try {
                current.directory.listFiles()
            } catch (_: SecurityException) {
                null
            } ?: continue
            children.sortBy { it.name.lowercase(Locale.ROOT) }
            for (child in children) {
                scanned += 1
                if (scanned > 20_000) {
                    truncated = true
                    break
                }
                val name = child.name
                if (!showHidden && name.startsWith(".")) continue
                if (isInternalTempName(name)) continue
                val canonical = try {
                    child.canonicalFile
                } catch (_: IOException) {
                    continue
                }
                if (canonical.path != child.path) continue
                if (!isWithinRoot(root.path, canonical.path)) continue
                if (isProtectedPath(canonical.path, root)) continue
                val isDirectory = canonical.isDirectory
                if (name.lowercase(Locale.ROOT).contains(query)) {
                    results.add(name to entryJson(name, canonical))
                    if (results.size >= limit) {
                        truncated = true
                        break
                    }
                }
                if (isDirectory && current.depth < 12) {
                    stack.addLast(Pending(canonical, current.depth + 1))
                }
                if (System.nanoTime() - lastControl >= 250_000_000L) {
                    if (checkControl(job) == ControlState.CANCELED) {
                        throw AgentException("canceled", "Canceled", notify = false)
                    }
                    lastControl = System.nanoTime()
                    if (System.nanoTime() - started >= 8_000_000_000L) {
                        truncated = true
                        break
                    }
                }
            }
            if (truncated) break
        }
        results.sortBy { it.first.lowercase(Locale.ROOT) }
        val entries = JSONArray()
        results.take(limit).forEach { entries.put(it.second) }
        return JSONObject()
            .put("query", queryRaw)
            .put("entries", entries)
            .put("scanned", scanned)
            .put("truncated", truncated)
    }

    // ------------------------------------------------------------------
    // Download / preview
    // ------------------------------------------------------------------

    private fun sha256File(file: File, job: JobContext): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var lastControl = System.nanoTime()
        File(file.path).inputStream().use { input ->
            val buffer = ByteArray(CHUNK_SIZE)
            while (true) {
                if (System.nanoTime() - lastControl >= 750_000_000L) {
                    if (checkControl(job) == ControlState.CANCELED) {
                        throw AgentException("canceled", "Canceled", notify = false)
                    }
                    lastControl = System.nanoTime()
                }
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun runSendFile(job: JobContext, spec: JSONObject, resumeOffset: Long): JSONObject {
        checkActive(job)
        if (!hasReadAccess()) {
            throw AgentException("permission_denied", "Allow Guardian all-files access to browse shared storage.")
        }
        val root = findRoot(spec.optString("storage_id", ""))
            ?: throw AgentException("not_found", "The selected storage was not found")
        val rawPath = spec.optString("path", "")
        val file = resolveExisting(rawPath, root, wantDir = false)
        val initialLength = file.length()
        val initialModified = file.lastModified()
        val maxBytes = spec.optLong("max_bytes", DEFAULT_MAX_BYTES)
        if (initialLength > maxBytes) {
            if (job.operation == "preview") {
                throw AgentException("preview_too_large", "This file is too large to preview")
            }
            throw AgentException("file_too_large", "This file exceeds the transfer size limit")
        }
        if (resumeOffset > initialLength) {
            throw AgentException("source_changed", "The file changed before the transfer could resume")
        }
        val name = file.name
        val mime = guessMime(name)
        val sha256 = sha256File(file, job)
        if (file.length() != initialLength || file.lastModified() != initialModified) {
            throw AgentException("source_changed", "The file changed while it was being prepared")
        }
        if (!reportProgress(job, resumeOffset.coerceAtMost(initialLength), initialLength)) {
            throw AgentException("canceled", "Canceled", notify = false)
        }

        var offset = resumeOffset.coerceAtMost(initialLength)
        var lastControl = System.nanoTime()
        RandomAccessFile(file, "r").use { raf ->
            val buffer = ByteArray(CHUNK_SIZE)
            while (offset < initialLength) {
                if (System.nanoTime() - lastControl >= 750_000_000L) {
                    if (checkControl(job) == ControlState.CANCELED) {
                        throw AgentException("canceled", "Canceled", notify = false)
                    }
                    lastControl = System.nanoTime()
                }
                if (file.length() != initialLength || file.lastModified() != initialModified) {
                    throw AgentException("source_changed", "The file changed during the transfer")
                }
                raf.seek(offset)
                val read = raf.read(buffer)
                if (read <= 0) throw AgentException("source_changed", "The file changed during the transfer")
                val request = Request.Builder()
                    .url(job.url("/content?offset=$offset"))
                    .header("Authorization", "Bearer ${job.token}")
                    .put(buffer.copyOf(read).toRequestBody(OCTET_STREAM))
                    .build()
                val (code, text) = executeJson(request)
                if (code in 200..299) {
                    offset += read
                    continue
                }
                if (code == 409) {
                    val body = runCatching { JSONObject(text) }.getOrNull()
                    if (body?.optString("code") == "offset_mismatch" && body.has("offset")) {
                        val serverOffset = body.optLong("offset", -1L)
                        if (serverOffset < 0L || serverOffset > initialLength) {
                            throw AgentException("source_changed", "The server has a different version of this file")
                        }
                        offset = serverOffset
                        continue
                    }
                    throw AgentException("canceled", "The operation is no longer active", notify = false)
                }
                if (code == 401 || code == 403 || code == 404 || code == 410) {
                    throw AgentException("canceled", "The operation is no longer active", notify = false)
                }
                if (code == 413) {
                    throw AgentException("file_too_large", "The file exceeds the transfer size limit", notify = false)
                }
                if (code == 0) throw AgentException("io_error", "Could not reach the Guardian server")
                throw AgentException("io_error", "The server rejected a transfer chunk")
            }
        }
        if (file.length() != initialLength || file.lastModified() != initialModified) {
            throw AgentException("source_changed", "The file changed during the transfer")
        }
        return JSONObject()
            .put("name", name)
            .put("size", initialLength)
            .put("mime", mime)
            .put("sha256", sha256)
    }

    // ------------------------------------------------------------------
    // Upload
    // ------------------------------------------------------------------

    private fun splitFilename(name: String): Pair<String, String> {
        val index = name.lastIndexOf('.')
        return if (index > 0 && index < name.length - 1) {
            name.substring(0, index) to name.substring(index)
        } else {
            name to ""
        }
    }

    private fun chooseFinalName(dir: File, desired: String, policy: String): FinalChoice {
        val existing = File(dir, desired)
        return when (policy) {
            "fail" -> {
                if (existing.exists()) {
                    throw AgentException("conflict", "A file or folder with that name already exists")
                }
                FinalChoice(desired, existing, false)
            }
            "replace" -> {
                if (existing.isDirectory) {
                    throw AgentException("conflict", "A folder with that name already exists")
                }
                FinalChoice(desired, existing, existing.exists())
            }
            else -> {
                if (!existing.exists()) return FinalChoice(desired, existing, false)
                val (base, extension) = splitFilename(desired)
                for (index in 1..5000) {
                    val candidate = "$base ($index)$extension"
                    val path = File(dir, candidate)
                    if (!path.exists()) return FinalChoice(candidate, path, false)
                }
                throw AgentException("conflict", "Could not find an available file name")
            }
        }
    }

    private fun publishPartial(job: JobContext, partial: File, dir: File, final: FinalChoice, replace: Boolean) {
        synchronized(publishLock) {
            if (job.slot.get()) {
                throw AgentException("canceled", "Canceled", notify = false)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val source = partial.toPath()
                val target = final.file.toPath()
                try {
                    if (replace) {
                        try {
                            java.nio.file.Files.move(
                                source,
                                target,
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                            )
                        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                            java.nio.file.Files.move(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                        }
                    } else {
                        java.nio.file.Files.move(source, target)
                    }
                } catch (_: java.nio.file.FileAlreadyExistsException) {
                    throw AgentException("conflict", "A file or folder with that name already exists")
                } catch (_: java.nio.file.DirectoryNotEmptyException) {
                    throw AgentException("conflict", "A folder with that name already exists")
                } catch (_: java.nio.file.NoSuchFileException) {
                    throw AgentException("io_error", "The uploaded file could not be saved")
                } catch (_: java.nio.file.FileSystemException) {
                    throw AgentException("io_error", "The uploaded file could not be saved")
                }
            } else {
                if (replace) {
                    if (final.file.exists() && !final.file.delete()) {
                        throw AgentException("io_error", "The uploaded file could not be saved")
                    }
                    if (!partial.renameTo(final.file)) {
                        throw AgentException("io_error", "The uploaded file could not be saved")
                    }
                } else {
                    if (final.file.exists()) {
                        throw AgentException("conflict", "A file or folder with that name already exists")
                    }
                    if (!partial.renameTo(final.file)) {
                        throw AgentException("io_error", "The uploaded file could not be saved")
                    }
                }
            }
        }
    }

    private fun runUpload(job: JobContext, spec: JSONObject, resumeOffset: Long): JSONObject {
        checkActive(job)
        if (!hasWriteAccess()) {
            throw AgentException("permission_denied", "Allow Guardian all-files access to save shared storage.")
        }
        val resolved = resolveFolder(spec.optString("path", ""), spec.optString("storage_id", ""))
        val root = resolved.root
        val dir = resolved.folder
        val desiredName = spec.optString("name", "")
        if (!validateFilename(desiredName)) {
            throw AgentException("invalid_request", "The file name is not valid")
        }
        val expectedSize = spec.optLong("size", 0L).coerceAtLeast(0L)
        val maxBytes = spec.optLong("max_bytes", DEFAULT_MAX_BYTES)
        if (expectedSize > maxBytes) {
            throw AgentException("file_too_large", "This file exceeds the transfer size limit")
        }
        val expectedSha = spec.optString("sha256", "").trim().lowercase(Locale.ROOT)
        val policy = when (spec.optString("conflict_policy", "rename")) {
            "fail" -> "fail"
            "replace" -> "replace"
            else -> "rename"
        }
        val existingTarget = File(dir, desiredName)
        if (policy == "fail" && existingTarget.exists()) {
            throw AgentException("conflict", "A file or folder with that name already exists")
        }
        if (policy == "replace" && existingTarget.isDirectory) {
            throw AgentException("conflict", "A folder with that name already exists")
        }
        if (!dir.canWrite()) {
            throw AgentException("permission_denied", "The destination folder is not writable")
        }
        val partial = File(dir, ".guardian-upload-${job.jobId}.part")
        if (isProtectedPath(partial.path, root)) {
            throw AgentException("permission_denied", "This location is not accessible")
        }
        val cleanupCodes = setOf(
            "canceled",
            "upload_expired",
            "file_too_large",
            "integrity_mismatch",
            "conflict",
            "invalid_request",
            "invalid_path",
            "permission_denied",
            "not_found",
        )
        try {
            var localLength = if (partial.exists()) partial.length() else 0L
            if (localLength > expectedSize) {
                partial.delete()
                localLength = 0L
            }
            var offset = minOf(localLength, resumeOffset.coerceAtLeast(0L), expectedSize)
            if (localLength > offset) {
                RandomAccessFile(partial, "rw").use { it.setLength(offset) }
            }
            RandomAccessFile(partial, "rw").use { raf ->
                raf.seek(offset)
                if (offset > 0L) {
                    if (!reportProgress(job, offset, expectedSize)) {
                        throw AgentException("canceled", "Canceled", notify = false)
                    }
                }
                var lastControl = System.nanoTime()
                while (offset < expectedSize) {
                    if (System.nanoTime() - lastControl >= 750_000_000L) {
                        if (checkControl(job) == ControlState.CANCELED) {
                            throw AgentException("canceled", "Canceled", notify = false)
                        }
                        lastControl = System.nanoTime()
                    }
                    val remaining = expectedSize - offset
                    val limit = minOf(remaining, CHUNK_SIZE.toLong()).coerceAtLeast(1L)
                    val request = Request.Builder()
                        .url(job.url("/content?offset=$offset&limit=$limit"))
                        .header("Authorization", "Bearer ${job.token}")
                        .get()
                        .build()
                    val call = client.newCall(request)
                    var code = 0
                    var bytes = ByteArray(0)
                    var serverSize: Long? = null
                    try {
                        call.execute().use { response ->
                            code = response.code
                            if (code == 200) {
                                serverSize = response.header("X-File-Size")?.trim()?.toLongOrNull()
                                bytes = response.body?.bytes() ?: ByteArray(0)
                            }
                        }
                    } catch (_: IOException) {
                        throw AgentException("io_error", "Could not reach the Guardian server")
                    }
                    if (code in 200..299) {
                        if (serverSize != null && serverSize != expectedSize) {
                            throw AgentException("integrity_mismatch", "The staged upload size did not match")
                        }
                        if (bytes.isEmpty() && remaining > 0L) {
                            throw AgentException("io_error", "The upload transfer was interrupted")
                        }
                        if (bytes.size > remaining) {
                            throw AgentException("integrity_mismatch", "The staged upload size did not match")
                        }
                        raf.write(bytes)
                        offset += bytes.size.toLong()
                        reportProgress(job, offset, expectedSize)
                        continue
                    }
                    if (code == 401 || code == 403 || code == 404 || code == 409 || code == 410) {
                        throw AgentException("upload_expired", "The staged upload is no longer available", notify = false)
                    }
                    if (code == 416) {
                        throw AgentException("integrity_mismatch", "The staged upload size did not match")
                    }
                    if (code == 413) {
                        throw AgentException("file_too_large", "This file exceeds the transfer size limit", notify = false)
                    }
                    throw AgentException("io_error", "The server rejected a content request")
                }
            }
            if (partial.length() != expectedSize) {
                throw AgentException("integrity_mismatch", "The uploaded file size did not match")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var lastControl = System.nanoTime()
            partial.inputStream().use { input ->
                val buffer = ByteArray(CHUNK_SIZE)
                while (true) {
                    if (System.nanoTime() - lastControl >= 750_000_000L) {
                        if (checkControl(job) == ControlState.CANCELED) {
                            throw AgentException("canceled", "Canceled", notify = false)
                        }
                        lastControl = System.nanoTime()
                    }
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (expectedSha.isNotEmpty() && actualSha != expectedSha) {
                throw AgentException("integrity_mismatch", "The uploaded file could not be verified")
            }
            val final = synchronized(publishLock) {
                chooseFinalName(dir, desiredName, policy)
            }
            publishPartial(job, partial, dir, final, replace = policy == "replace")
            return JSONObject()
                .put("name", final.name)
                .put("size", expectedSize)
                .put("sha256", actualSha)
                .put("replaced", final.replaced)
        } catch (error: Exception) {
            val superseded = job.slot.get()
            if (error is AgentException && (error.code in cleanupCodes || !error.notify)) {
                if (!(superseded && error.code == "canceled")) {
                    partial.delete()
                }
            }
            throw error
        }
    }

    // ------------------------------------------------------------------
    // Agent HTTP callbacks
    // ------------------------------------------------------------------

    private fun checkActive(job: JobContext) {
        if (job.slot.get()) throw AgentException("canceled", "Canceled", notify = false)
        if (checkControl(job) == ControlState.CANCELED) {
            throw AgentException("canceled", "Canceled", notify = false)
        }
    }

    private fun checkControl(job: JobContext): ControlState {
        if (job.slot.get()) return ControlState.CANCELED
        val request = Request.Builder()
            .url(job.url())
            .header("Authorization", "Bearer ${job.token}")
            .get()
            .build()
        return try {
            val call = client.newCall(request)
            call.timeout().timeout(8, TimeUnit.SECONDS)
            call.execute().use { response ->
                val code = response.code
                if (code == 401 || code == 403 || code == 404 || code == 409 || code == 410) {
                    return ControlState.CANCELED
                }
                if (!response.isSuccessful) return ControlState.ACTIVE
                val text = response.body?.string().orEmpty()
                val body = runCatching { JSONObject(text) }.getOrNull() ?: return ControlState.ACTIVE
                if (body.optBoolean("cancel_requested", false)) ControlState.CANCELED else ControlState.ACTIVE
            }
        } catch (_: IOException) {
            ControlState.ACTIVE
        }
    }

    private fun executeJson(request: Request): Pair<Int, String> {
        return try {
            client.newCall(request).execute().use { response ->
                response.code to (response.body?.string().orEmpty())
            }
        } catch (_: IOException) {
            0 to ""
        }
    }

    private fun reportProgress(job: JobContext, current: Long, total: Long): Boolean {
        val payload = JSONObject().put("current", current).put("total", total)
        val request = Request.Builder()
            .url(job.url("/progress"))
            .header("Authorization", "Bearer ${job.token}")
            .post(payload.toString().toRequestBody(JSON))
            .build()
        val (code, _) = executeJson(request)
        return code !in setOf(401, 403, 404, 409, 410, 413)
    }

    private fun sendSuccess(job: JobContext, result: JSONObject) {
        val payload = JSONObject().put("success", true).put("result", result).toString()
        for (attempt in 0 until 3) {
            val request = Request.Builder()
                .url(job.url("/result"))
                .header("Authorization", "Bearer ${job.token}")
                .post(payload.toRequestBody(JSON))
                .build()
            val (code, _) = executeJson(request)
            if (code in 200..299) return
            if (code in setOf(400, 401, 403, 404, 409, 410, 413, 422)) return
            if (attempt < 2) Thread.sleep(500)
        }
    }

    private fun sendFailure(job: JobContext, code: String, message: String) {
        val payload = JSONObject()
            .put("success", false)
            .put("error_code", code)
            .put("error_message", message)
            .toString()
        for (attempt in 0 until 3) {
            val request = Request.Builder()
                .url(job.url("/result"))
                .header("Authorization", "Bearer ${job.token}")
                .post(payload.toRequestBody(JSON))
                .build()
            val (status, _) = executeJson(request)
            if (status in 200..299 || status in setOf(400, 401, 403, 404, 409, 410)) return
            if (attempt < 2) Thread.sleep(500)
        }
    }

    companion object {
        private const val TAG = "GuardianFiles"
        private const val CHUNK_SIZE = 1024 * 1024
        private const val DEFAULT_MAX_BYTES = 2L * 1024 * 1024 * 1024
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val OCTET_STREAM = "application/octet-stream".toMediaType()
        private val VALID_OPERATIONS = setOf("roots", "browse", "search", "download", "preview", "upload")
    }
}
