package jp.nuits.muse.audio

import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import jp.nuits.muse.protocol.Command
import jp.nuits.muse.protocol.CommandFailure
import jp.nuits.muse.protocol.JsonType
import jp.nuits.muse.protocol.LinkSession
import jp.nuits.muse.protocol.NoiseHeader
import jp.nuits.muse.protocol.Parameter
import jp.nuits.muse.protocol.ResponseSizeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean

private const val MAX_SOUND_BYTES = 512 * 1024
private const val MAX_DURATION_MS = 30_000

internal fun soundPath(path: String): String {
    val file = path.trimStart('/')
    require(file.isNotEmpty() && path.toByteArray().size <= 255 && ".." !in file.split('/'))
    require(path.none { it.code < 32 || it.code == 127 || it == '\\' })
    return buildString {
        append("/fs/raw/")
        for (byte in file.toByteArray()) {
            val c = byte.toInt().toChar()
            if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-._~/") append(c)
            else append("%%%02X".format(byte.toInt() and 255))
        }
    }
}

interface SoundPlayer {
    enum class State { IDLE, BUSY, MUTED, CLOSED }

    /** BUSY covers preparation and the entire playback, even after play() has returned. */
    val state: State
    /** Increment whenever a call, mute or user action interrupts pending sound. */
    val interruptions: Long
    /** Run beforeStart immediately before playback, after decoding or asynchronous preparation. */
    suspend fun play(mp3: ByteArray, limitMs: Int, beforeStart: () -> Unit): Int
}

private fun SoundPlayer.requireIdle() {
    when (state) {
        SoundPlayer.State.IDLE -> Unit
        SoundPlayer.State.BUSY -> throw CommandFailure("busy", "Wait until the current sound ends")
        SoundPlayer.State.MUTED -> throw CommandFailure("muted", "Sound is muted")
        SoundPlayer.State.CLOSED -> throw CommandFailure("unsupported", "The sound player is closed")
    }
}

class AndroidSoundPlayer : SoundPlayer, Closeable {
    private val main = Handler(Looper.getMainLooper())
    private class Playback(val player: MediaPlayer, val prepared: CompletableDeferred<Unit> = CompletableDeferred())
    @Volatile private var active: Playback? = null
    @Volatile private var closed = false
    private val stops = AtomicLong()
    override val interruptions get() = stops.get()
    @Volatile var muted = false
        set(value) {
            field = value
            if (value) interrupt()
        }

    /** Invalidate outstanding downloads and stop only the playback active at interruption. */
    fun interrupt() {
        val current = synchronized(this) {
            stops.incrementAndGet()
            active
        } ?: return
        if (Looper.myLooper() == main.looper) release(current) else main.post { release(current) }
    }

    override val state: SoundPlayer.State get() = when {
        closed -> SoundPlayer.State.CLOSED
        muted -> SoundPlayer.State.MUTED
        active != null -> SoundPlayer.State.BUSY
        else -> SoundPlayer.State.IDLE
    }

    private class Clip(private val bytes: ByteArray) : MediaDataSource() {
        override fun getSize() = bytes.size.toLong()
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position !in 0 until getSize()) return -1
            val start = position.toInt()
            val length = minOf(size, bytes.size - start)
            bytes.copyInto(buffer, offset, start, start + length)
            return length
        }
        override fun close() = Unit
    }

    override suspend fun play(mp3: ByteArray, limitMs: Int, beforeStart: () -> Unit): Int {
        requireIdle()
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(Clip(mp3))
            require(extractor.trackCount == 1)
            val format = extractor.getTrackFormat(0)
            require(format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_MPEG)
            require(format.getInteger(MediaFormat.KEY_SAMPLE_RATE) >= 11_000)
        } finally {
            extractor.release()
        }
        return withContext(Dispatchers.Main.immediate) {
            requireIdle()
            val player = MediaPlayer()
            val playback = Playback(player)
            active = playback
            try {
                player.setDataSource(Clip(mp3))
                player.setOnCompletionListener { release(playback) }
                player.setOnErrorListener { _, _, _ ->
                    release(playback, CommandFailure("not_mp3", "MP3 playback failed"))
                    true
                }
                player.setOnPreparedListener { playback.prepared.complete(Unit) }
                player.prepareAsync()
                playback.prepared.await()
                synchronized(this@AndroidSoundPlayer) {
                    if (closed || active !== playback) throw CommandFailure("interrupted", "Sound was stopped")
                    val duration = player.duration
                    require(duration > 0)
                    if (muted) throw CommandFailure("muted", "Sound is muted")
                    beforeStart()
                    player.start()
                    main.postDelayed({ release(playback) }, player, limitMs.toLong())
                    duration
                }
            } catch (e: Exception) {
                release(playback)
                throw e
            }
        }
    }

    private fun release(playback: Playback, error: CommandFailure? = null) {
        if (active !== playback) return
        main.removeCallbacksAndMessages(playback.player)
        active = null
        playback.player.release()
        if (!playback.prepared.isCompleted)
            playback.prepared.completeExceptionally(error ?: CommandFailure("interrupted", "Sound was stopped"))
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        interrupt()
    }
}

private fun tooLarge(): Nothing = throw CommandFailure("too_large", "The MP3 exceeds 512 KiB")

private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)
private const val SOUND_RANGE_BYTES = 64 * 1024

private fun changed(): Nothing = throw CommandFailure("download_failed", "Incomplete or changed MP3")

private suspend fun LinkSession.downloadSound(path: String, checkPlayback: () -> Unit): ByteArray {
    val data = ByteArrayOutputStream()
    var total: Int? = null
    var etag: String? = null
    while (true) {
        checkPlayback()
        val offset = data.size()
        val count = minOf(SOUND_RANGE_BYTES, (total ?: MAX_SOUND_BYTES) - offset).coerceAtLeast(1)
        val headers = listOf(NoiseHeader("Accept", "audio/mpeg"),
            NoiseHeader("Range", "bytes=$offset-${offset + count - 1}"))
        val done = streamHttp("GET", path, headers = headers, maxBufferBytes = MAX_SOUND_BYTES) { status, stream ->
            fun header(name: String): String? {
                val fields = stream.responseHeaders.filter { it.key.equals(name, true) }
                if (fields.size > 1) changed()
                return fields.firstOrNull()?.value?.trim()
            }
            val tag = header("ETag")
            val range = header("Content-Range")
            if (offset > 0 && tag != null && tag != etag) changed()
            if (status == 416) {
                if (total != null || range != null && range != "bytes */$offset") changed()
                return@streamHttp true
            }
            if (status == 404) throw CommandFailure("not_found", "Check the MP3 path on this VM")
            if (status != 206 && !(status == 200 && offset == 0))
                throw CommandFailure("download_failed", "VM returned HTTP $status")
            if (offset == 0) etag = tag else if (tag != etag) changed()
            val length = header("Content-Length")?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: changed() }
            if (length != null && length > MAX_SOUND_BYTES - offset) tooLarge()
            if (status == 206 && (range != null || total != null)) {
                val values = contentRange.matchEntire(range.orEmpty())?.groupValues ?: changed()
                val size = values[3].toLongOrNull() ?: changed()
                if (size > MAX_SOUND_BYTES) tooLarge()
                if (size <= offset || total?.toLong()?.let { it != size } == true ||
                    values[1].toIntOrNull() != offset || values[2].toLongOrNull() != minOf(size, offset + count.toLong()) - 1)
                    changed()
                total = size.toInt()
            } else if (status == 200 && range != null) changed()
            while (true) {
                val bytes = stream.readChunk() ?: break
                if (bytes.size > MAX_SOUND_BYTES - data.size()) tooLarge()
                if (data.size() + bytes.size - offset > count) changed()
                data.write(bytes)
            }
            val received = data.size() - offset
            if (length != null && length != received.toLong()) changed()
            total?.let { if (received != minOf(count, it - offset)) changed() }
            status == 200 || received == 0 || data.size() == total
        }
        if (done) break
    }
    if (data.size() == 0) throw CommandFailure("empty", "The MP3 file is empty")
    return data.toByteArray()
}

fun LinkSession.soundPlayCommand(player: SoundPlayer): Command {
    val preparing = AtomicBoolean()
    return Command("sound.play", "Play an MP3 from this VM, up to 512 KiB and 30 seconds.",
        timeoutMs = 55_000,
        required = mapOf("path" to Parameter(JsonType.STRING, "MP3 path on the VM, e.g. workspace/chime.mp3")),
    ) { args ->
        if (!preparing.compareAndSet(false, true))
            throw CommandFailure("busy", "Another sound is being downloaded")
        try {
            val generation = player.interruptions
            fun checkPlayback() {
                if (!isReadyAndOpen) throw CommandFailure("session_changed", "The connection changed before playback")
                if (generation != player.interruptions) throw CommandFailure("interrupted", "Sound interrupted")
            }
            player.requireIdle()
            val path = try {
                soundPath(args.getString("path"))
            } catch (_: IllegalArgumentException) {
                throw CommandFailure("bad_params", "Invalid MP3 path")
            }
            val bytes = try {
                withTimeoutOrNull(45_000) { downloadSound(path, ::checkPlayback) }
                    ?: throw CommandFailure("download_failed", "MP3 download timed out")
            } catch (_: ResponseSizeException) {
                tooLarge()
            } catch (_: IOException) {
                throw CommandFailure("download_failed", "Could not download the MP3")
            }
            checkPlayback()
            val duration = try {
                player.play(bytes, MAX_DURATION_MS, ::checkPlayback)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CommandFailure) {
                throw e
            } catch (_: Exception) {
                throw CommandFailure("not_mp3", "Provide a decodable MP3 at 11 kHz or higher")
            }
            JSONObject().put("queued", true).put("bytes", bytes.size)
                .put("duration_ms", minOf(duration, MAX_DURATION_MS)).put("truncated", duration > MAX_DURATION_MS)
        } finally {
            preparing.set(false)
        }
    }
}
