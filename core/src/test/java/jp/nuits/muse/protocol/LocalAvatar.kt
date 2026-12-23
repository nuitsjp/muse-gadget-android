package jp.nuits.muse.protocol

import java.io.File

internal suspend fun LinkSession.exerciseAvatar(base: File) {
    var updates = 0
    suspend fun sync() = AvatarSync.sync(this, base, "device") { updates++ }
    val first = sync()
    check(first.revision == "1" && first.idleClip!!.readText() == "original")
    val manifest = File(base, "avatar/manifest.json")
    val saved = manifest.readText()
    for (revision in 2..7) {
        val invalid = sync()
        check(invalid.revision == "1" && invalid.idleClip!!.readText() == "original" && updates == 1 &&
            manifest.readText() == saved) { "Incomplete avatar replaced cache at revision $revision" }
    }
    val last = sync()
    val bytes = last.idleClip!!.readBytes()
    check(last.revision == "8" && bytes.size == 8 * 1024 * 1024 && updates == 2)
    check(bytes.indices.all { bytes[it].toInt() == it / 262144 + 1 })
    val set = sync()
    check(set.revision == "9" && set.stillFile!!.readText() == "picture")
    check(set.idleClip!!.readText() == "idle" && set.wakingClip!!.readText() == "waking" &&
        set.workingClip!!.readText() == "working")
    val unchanged = sync()
    check(unchanged == set.copy(revision = "10"))
    val beforeFailure = manifest.readText()
    check(sync() == unchanged && manifest.readText() == beforeFailure)
    check(AvatarSync.loadCached(base, "device") == unchanged && set.stillFile!!.readText() == "picture")
    check(manifest.parentFile!!.listFiles()!!.size == 5)
    val removed = sync()
    check(removed.revision == "12" && removed.stillFile == set.stillFile && removed.workingClip == null)
    check(sync() == removed)
    check(AvatarSync.loadCached(base, "other").hasAnyMedia.not())
}
