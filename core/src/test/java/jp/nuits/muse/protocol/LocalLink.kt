package jp.nuits.muse.protocol

import jp.nuits.muse.audio.SoundPlayer
import jp.nuits.muse.audio.soundPlayCommand
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.file.Files

/** Runs only against the Python peer bound to loopback by verify_interop.py. */
internal fun exerciseLink(port: Int): JSONObject = runBlocking {
    val dir = Files.createTempDirectory("muse-link-test").toFile()
    // The Python peer only listens on IPv4. Exercise route recovery before the upgrade.
    val client = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).dns(object : okhttp3.Dns {
        override fun lookup(hostname: String): List<java.net.InetAddress> {
            check(hostname == "link.test")
            return listOf(java.net.InetAddress.getByName("::1"), java.net.InetAddress.getByName("127.0.0.1"))
        }
    }).build()
    val store = GadgetStateStore(dir)
    store.saveNewPairing(SavedPairing("access", "refresh", "device", "", "", "", "", 0, "none", "gadget-123456"))
    store.crashReports.recordCrash()
    val registered = CompletableDeferred<Unit>()
    val unpaired = CompletableDeferred<Unit>()
    var last: LinkOutcome? = null
    val service = GadgetService(store,
        DeviceDescription("gadget-123456", "Desk", "1", guide = "Guide", capabilities = JSONObject().put("audio", true)),
        commands = {
            listOf(Command("test.echo", "Echo", mapOf("text" to Parameter(JsonType.STRING, "text"))) { it },
                soundPlayCommand(object : SoundPlayer {
                    override var state = SoundPlayer.State.IDLE
                    override var interruptions = 0L
                    override suspend fun play(mp3: ByteArray, limitMs: Int, beforeStart: () -> Unit): Int {
                        if (mp3.contentEquals("stop".encodeToByteArray())) interruptions++
                        beforeStart()
                        check(limitMs == 30_000)
                        if (mp3.size == 65540 || mp3.size == 524288) {
                            check(mp3.indices.all { mp3[it] == (it / 65536 + 1).toByte() })
                            return 31_000
                        }
                        check(mp3.contentEquals("test audio".toByteArray()))
                        state = SoundPlayer.State.BUSY
                        return 42
                    }
                }))
        },
        reportCrashes = true,
        onEvent = { event ->
            when (event) {
                is ServiceEvent.Registered -> registered.complete(Unit)
                is ServiceEvent.Disconnected -> last = event.outcome
                ServiceEvent.Unpaired -> unpaired.complete(Unit)
                else -> Unit
            }
        },
    )
    service.io = object : ServiceIO() {
        override val client = client
        override val noiseUrl = "ws://link.test:$port/v1/noise"
        override suspend fun refresh(store: GadgetStateStore, pairing: SavedPairing) =
            store.rotate(pairing) { TokenRefreshAnswer("rotated", "saved", 200) }
        override suspend fun lookup(pairing: SavedPairing): Pair<List<MuseVmEntry>, Int?> {
            check(pairing.accessToken == "rotated")
            return listOf(MuseVmEntry("", "synthetic", "", "vm", true)) to 200
        }
    }
    val connection = async { service.run() }
    try {
        withTimeout(45_000) {
            registered.await()
            val link = checkNotNull(service.session)
            link.waitRegistered()
            val reply = link.chat("Hello", "thread", voice = true).single()
            val audio = ByteArrayOutputStream()
            link.streamTts(reply.messageId) { audio.write(it) }
            link.exerciseStreamBoundaries()
            link.exerciseVmData()
            link.exerciseAvatar(dir)
            link.exerciseChat()
            link.exerciseVideo()
            store.crashReports.sendPending { error("report was not cleared") }
            val timeout = runCatching { link.request("GET", "/timeout", timeoutMs = 200) }.exceptionOrNull()
            check(timeout is TimeoutCancellationException)
            val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { link.request("GET", "/cancelled") }
            cancelled.cancelAndJoin()
            check(link.request("GET", "/unpair").first == 200)
            unpaired.await()
            check(last == LinkOutcome.UNPAIRED && service.session == null && store.loadPairing() == null)
            JSONObject().put("reply", reply.text).put("tts", audio.toString("UTF-8"))
        }
    } finally {
        service.stop()
        connection.await()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
        dir.deleteRecursively()
    }
}

private suspend fun LinkSession.exerciseStreamBoundaries() {
    for (error in listOf("early", "duplicate", "status")) {
        check(runCatching { request("GET", "/bad/$error") }.exceptionOrNull() is java.io.IOException)
        val stream = openStreamRequest("GET", "/bad/$error")
        try {
            check(runCatching {
                stream.waitResponse()
                while (stream.readChunk() != null) { }
            }.exceptionOrNull() is java.io.IOException)
        } finally { stream.close() }
    }
    val stream = openStreamRequest("POST", "/half-close")
    stream.sendBody("one".encodeToByteArray())
    val blocked = runCatching {
        stream.sendBody("cancelled".encodeToByteArray(), endBody = true) { throw CancellationException("not published") }
    }
    check(blocked.exceptionOrNull() is CancellationException)
    stream.halfClose()
    stream.halfClose()
    check(runCatching { stream.sendBody(byteArrayOf(2)) }.isFailure)
    check(stream.waitResponse() == 200)
    check(stream.readChunk()!!.decodeToString() == "after upload" && stream.readChunk() == null)
    stream.close()
    stream.close()
}

/** The generic VM requests in the SDK usage guide. The peer holds everything in memory. */
private suspend fun LinkSession.exerciseVmData() {
    val (status, body) = request("GET", "/chat/history?limit=1")
    check(status == 200 && strictObject(body.decodeToString()).getJSONArray("chat_events").length() == 1)
    val ranged = streamHttp("GET", "/fs/raw/gadget-data/a%20b.bin",
        headers = listOf(NoiseHeader("Range", "bytes=65536-65539"))) { code, stream ->
        check(code == 206 && stream.responseHeaders.contains(NoiseHeader("Content-Range", "bytes 65536-65539/65540")))
        val bytes = ByteArrayOutputStream()
        while (true) bytes.write(stream.readChunk() ?: break)
        bytes.toByteArray()
    }
    check(ranged.contentEquals(byteArrayOf(1, 2, 3, 4)))
    val multipart = ByteArrayOutputStream()
    for ((name, value) in mapOf("path" to "gadget-data/a b.bin", "overwrite" to "false", "create_parent" to "true")) {
        multipart.write("--test\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".encodeToByteArray())
    }
    multipart.write(("--test\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a b.bin\"\r\n" +
        "Content-Type: application/octet-stream\r\n\r\n").encodeToByteArray())
    multipart.write(ByteArray(70_000) { it.toByte() })
    multipart.write("\r\n--test--\r\n".encodeToByteArray())
    check(request("POST", "/fs/upload", multipart.toByteArray(),
        listOf(NoiseHeader("Content-Type", "multipart/form-data; boundary=test"))).first == 201)
}
