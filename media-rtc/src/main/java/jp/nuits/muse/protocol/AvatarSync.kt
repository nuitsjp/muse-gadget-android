package jp.nuits.muse.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

data class AvatarAssets(
    val revision: String = "",
    val stillFile: File? = null,
    val idleClip: File? = null,
    val wakingClip: File? = null,
    val workingClip: File? = null,
    val stillVersion: Long = 0L,
    val idleVersion: Long = 0L,
    val ownerKey: String = "",
) {
    val hasAnyMedia: Boolean
        get() = (stillFile?.isFile == true) || (idleClip?.isFile == true) ||
            (wakingClip?.isFile == true) || (workingClip?.isFile == true)
}

object AvatarSync {
    private const val IDENTITY_PATH = "/api/gadget/identity"
    private const val AVATAR_PREFIX = "/api/gadget/identity/avatar?"
    private const val RANGE_CHUNK_BYTES = 262_144
    private const val MAX_STILL_BYTES = 4 * 1024 * 1024
    private const val MAX_CLIP_BYTES = 8 * 1024 * 1024
    private val versionSeq = AtomicLong(0L)
    private val diskLock = Any()
    private val syncMutex = Mutex()


    private data class Asset(val file: File, val url: String, val etag: String?, val version: Long)
    private data class Cache(val owner: String, val revision: String = "", val files: Map<String, Asset> = emptyMap()) {
        fun assets() = AvatarAssets(revision, files["still"]?.file, files["idle"]?.file,
            files["waking"]?.file, files["working"]?.file,
            files["still"]?.version ?: 0L, files["idle"]?.version ?: 0L, owner)
    }
    private val kinds = listOf("still", "idle", "waking", "working")

    private fun avatarDir(baseDir: File): File = File(baseDir, "avatar")
    private fun manifestFile(baseDir: File): File = File(avatarDir(baseDir), "manifest.json")

    internal fun shouldFetchAsset(
        remoteUrl: String?,
        cachedUrl: String,
        currentFile: File?,
        revision: String,
        cachedRevision: String,
    ): Boolean {
        if (remoteUrl == null) return false
        if (currentFile == null || !currentFile.isFile || currentFile.length() <= 0L) return true
        if (revision.isEmpty() || revision != cachedRevision) return true
        return remoteUrl != cachedUrl
    }


    private fun cached(base: File, owner: String): Cache {
        val manifest = manifestFile(base)
        if (!manifest.isFile || owner.isBlank()) return Cache(owner)
        return try {
            val json = strictObject(manifest.readText())
            if (json.opt("owner_key") != owner) return Cache(owner)
            val files = mutableMapOf<String, Asset>()
            for (kind in kinds) {
                val row = json.optJSONObject(kind) ?: continue
                val name = row.getString("file")
                if (!name.matches(Regex("$kind-[a-f0-9-]{36}\\.(bin|mp4)"))) continue
                val file = File(avatarDir(base), name)
                if (!file.isFile || file.length() <= 0L) continue
                val version = row.getLong("version")
                versionSeq.updateAndGet { maxOf(it, version) }
                files[kind] = Asset(file, row.getString("url"), row.opt("etag") as? String, version)
            }
            Cache(owner, json.getString("revision"), files)
        } catch (_: Exception) {
            Cache(owner)
        }
    }

    private fun save(base: File, cache: Cache) {
        val manifest = JSONObject().put("owner_key", cache.owner).put("revision", cache.revision)
        for ((kind, asset) in cache.files) {
            manifest.put(kind, JSONObject().put("file", asset.file.name).put("url", asset.url)
                .put("etag", asset.etag).put("version", asset.version))
        }
        val dir = avatarDir(base).apply { mkdirs() }
        val temp = File.createTempFile("manifest-", ".tmp", dir)
        try {
            temp.writeText(manifest.toString())
            Files.move(temp.toPath(), manifestFile(base).toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    private fun clearCacheLocked(baseDir: File) {
        try {
            avatarDir(baseDir).deleteRecursively()
        } catch (_: Exception) {
        }
    }

    private fun clearCacheUnlessOwnerLocked(baseDir: File, ownerKey: String) {
        if (ownerKey.isEmpty()) {
            clearCacheLocked(baseDir)
            return
        }
        val mf = manifestFile(baseDir)
        val cachedOwner = if (mf.isFile) {
            try {
                JSONObject(mf.readText(Charsets.UTF_8)).optString("owner_key", "")
            } catch (_: Exception) {
                ""
            }
        } else {
            ""
        }
        if (cachedOwner != ownerKey) {
            clearCacheLocked(baseDir)
        }
    }

    fun loadCached(baseDir: File, ownerKey: String): AvatarAssets = synchronized(diskLock) {
        cached(baseDir, ownerKey).assets()
    }

    fun clearCache(baseDir: File) = synchronized(diskLock) {
        clearCacheLocked(baseDir)
    }

    fun clearCacheUnlessOwner(baseDir: File, ownerKey: String) = synchronized(diskLock) {
        clearCacheUnlessOwnerLocked(baseDir, ownerKey)
    }

    fun reconcileAndLoadCache(baseDir: File, currentOwner: () -> String): Pair<String, AvatarAssets> =
        synchronized(diskLock) {
            val liveOwner = currentOwner()
            clearCacheUnlessOwnerLocked(baseDir, liveOwner)
            liveOwner to cached(baseDir, liveOwner).assets()
        }

    internal fun renditionSize(renditions: JSONObject?, edge: Int): Int? {
        val formats = renditions?.optJSONArray("formats") ?: return null
        if ((0 until formats.length()).none { formats.opt(it) == "webp" }) return null
        val sizes = renditions.optJSONArray("sizes") ?: return null
        val usable = (0 until sizes.length()).mapNotNull {
            val number = (sizes.opt(it) as? Number)?.toDouble() ?: return@mapNotNull null
            number.toInt().takeIf { n -> n in 1..2048 && n.toDouble() == number }
        }
        return usable.filter { it >= edge }.minOrNull() ?: usable.maxOrNull()
    }

    private fun url(variants: JSONObject, light: Boolean): String {
        for (key in if (light) listOf("light", "dark") else listOf("dark", "light")) {
            val path = variants.opt(key) as? String ?: continue
            if (path.startsWith(AVATAR_PREFIX) && path.length in (AVATAR_PREFIX.length + 1)..1023 &&
                path.all { it in '!'..'~' && it != '#' && it != '\\' }) return path
        }
        throw IOException("Invalid avatar URL")
    }

    private fun gadgetHeaders(extra: List<NoiseHeader> = emptyList()) = extra + listOf(
        NoiseHeader("x-request-id", UUID.randomUUID().toString()), NoiseHeader("x-app-id", "musegadget"),
    )

    private val rangeHeader = Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)
    private fun strongTag(value: String?) = value?.takeIf { tag ->
        tag.length in 2..95 && tag.first() == '"' && tag.last() == '"' &&
            tag.substring(1, tag.lastIndex).all { it in '!'..'~' && it != '"' && it != '\\' }
    }

    private suspend fun download(
        session: LinkSession, path: String, target: File, max: Int, previous: Asset?,
    ): Asset {
        val known = if (previous?.url == path) strongTag(previous.etag) else null
        var total: Int? = null
        var etag: String? = null
        var retries = 0
        var offset = 0
        target.outputStream().use { out ->
            while (offset < max) {
                val end = minOf(offset + RANGE_CHUNK_BYTES, total ?: max) - 1
                val headers = mutableListOf(NoiseHeader("Range", "bytes=$offset-$end"))
                if (offset == 0 && known != null) headers.add(NoiseHeader("If-None-Match", known))
                var retryAfter = 0L
                val status = withTimeoutOrNull(20_000) {
                    val stream = session.openStreamRequest("GET", path, gadgetHeaders(headers),
                        NoiseServiceType.GADGET, max, coalesce = true)
                    try {
                        stream.halfClose()
                        val code = stream.awaitStatus()
                        fun header(key: String): String? {
                            val fields = stream.responseHeaders.filter { it.key.equals(key, true) }
                            if (fields.size > 1) throw IOException("Repeated avatar header")
                            return fields.firstOrNull()?.value?.trim()
                        }
                        val tag = header("ETag")
                        if (code == 304 && offset == 0 && known != null && (tag == null || tag == known))
                            return@withTimeoutOrNull code
                        if (code == 202 && offset == 0) {
                            retryAfter = (header("Retry-After")?.toLongOrNull()?.takeIf { it > 0 } ?: 5).coerceIn(2, 60)
                            return@withTimeoutOrNull code
                        }
                        if (offset == 0) etag = tag else if (etag != tag) throw IOException("Avatar ETag changed")
                        val range = header("Content-Range")
                        val expected = when {
                            code == 206 -> {
                                val parts = rangeHeader.matchEntire(range.orEmpty())?.groupValues
                                    ?: throw IOException("Missing avatar range")
                                val size = parts[3].toIntOrNull() ?: throw IOException("Invalid avatar size")
                                val last = minOf(end, size - 1)
                                if (size !in (offset + 1)..max || total != null && total != size ||
                                    parts[1].toIntOrNull() != offset || parts[2].toIntOrNull() != last)
                                    throw IOException("Inconsistent avatar range")
                                total = size
                                last - offset + 1
                            }
                            code == 200 && offset == 0 && range == null -> null
                            else -> throw IOException("Unexpected avatar status $code")
                        }
                        val length = header("Content-Length")
                        var received = 0
                        while (true) {
                            val piece = stream.readChunk() ?: break
                            if (piece.size > (expected ?: max) - received) throw IOException("Avatar too large")
                            out.write(piece)
                            received += piece.size
                        }
                        if (received == 0 || expected != null && received != expected ||
                            length != null && length.toIntOrNull() != received) throw IOException("Incomplete avatar")
                        offset += received
                        code
                    } finally {
                        stream.close()
                    }
                } ?: throw IOException("Timed out fetching avatar")
                if (status == 304) return checkNotNull(previous)
                if (status == 202) {
                    if (++retries > 3) throw IOException("Avatar still pending")
                    delay(retryAfter * 1000)
                } else if (status == 200 || offset == total) break
            }
            out.fd.sync()
        }
        return Asset(target, path, strongTag(etag), versionSeq.incrementAndGet())
    }

    /** Publish a complete set of files together. A partial transfer never changes the manifest. */
    suspend fun sync(
        session: LinkSession,
        baseDir: File,
        ownerKey: String,
        stillEdge: Int = 466,
        preferLight: Boolean = false,
        onUpdate: (AvatarAssets) -> Unit,
    ): AvatarAssets = syncMutex.withLock {
        require(ownerKey.isNotBlank() && stillEdge > 0)
        val previous = synchronized(diskLock) {
            if (!session.isOwned()) return@withLock AvatarAssets()
            clearCacheUnlessOwnerLocked(baseDir, ownerKey)
            cached(baseDir, ownerKey)
        }
        val staged = mutableListOf<File>()
        val next = try {
            val (status, body) = session.request("GET", IDENTITY_PATH, headers = gadgetHeaders(),
                service = NoiseServiceType.GADGET, timeoutMs = 15_000)
            if (status !in 200..299) return@withLock previous.assets()
            val root = strictObject(body.decodeToString(throwOnInvalidSequence = true))
            if (root.opt("ok") != true) return@withLock previous.assets()
            val result = root.getJSONObject("result")
            val avatar = result.optJSONObject("avatar") ?: return@withLock previous.assets()
            val revision = if (!result.has("updated_ms")) "" else {
                val ms = (result.opt("updated_ms") as? Number)?.toDouble() ?: return@withLock previous.assets()
                if (ms < 0 || ms >= 9007199254740992.0 || ms != ms.toLong().toDouble()) return@withLock previous.assets()
                ms.toLong().toString()
            }
            val files = previous.files.toMutableMap()
            val variants = if (avatar.isNull("video_variants")) null else avatar.getJSONObject("video_variants")
            for (kind in kinds) {
                val still = kind == "still"
                if (still && avatar.isNull("image")) continue // A new still may be pending.
                if (!still && variants == null) continue
                if (!still && variants!!.isNull(kind)) {
                    files.remove(kind)
                    continue
                }
                val urls = if (still) avatar.getJSONObject("image") else variants!!.getJSONObject(kind)
                val source = url(urls, preferLight)
                val size = if (still) renditionSize(avatar.optJSONObject("still_renditions"), stillEdge) else null
                val path = if (size != null) "$source&size=$size&format=webp" else source
                val old = previous.files[kind]
                if (!shouldFetchAsset(path, old?.url.orEmpty(), old?.file, revision, previous.revision)) continue
                if (!session.isOwned()) return@withLock AvatarAssets()
                val extension = if (still) "bin" else "mp4"
                val dir = avatarDir(baseDir).apply { mkdirs() }
                val target = File(dir, "$kind-${UUID.randomUUID()}.$extension")
                staged.add(target)
                files[kind] = download(session, path, target, if (still) MAX_STILL_BYTES else MAX_CLIP_BYTES, old)
            }
            val updated = Cache(ownerKey, revision, files)
            if (updated == previous) return@withLock previous.assets()
            synchronized(diskLock) {
                if (!session.isOwned()) return@withLock AvatarAssets()
                if (files.values.any { !it.file.isFile }) return@withLock previous.assets()
                save(baseDir, updated)
                val keep = files.values.map { it.file }.toSet()
                staged.removeAll(keep)
                previous.files.values.filter { it.file !in keep }.forEach { it.file.delete() }
            }
            updated
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withLock if (session.isOwned()) previous.assets() else AvatarAssets()
        } finally {
            staged.forEach { it.delete() }
        }
        next.assets().also(onUpdate)
    }
}
