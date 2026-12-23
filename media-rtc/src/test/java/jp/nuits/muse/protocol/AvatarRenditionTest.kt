package jp.nuits.muse.protocol

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AvatarRenditionTest {
    @Test fun picksSmallestCoverOrLargestBelowAndOnlyUsableWebP() {
        val variants = JSONObject().put("formats", JSONArray(listOf("webp", "jpeg")))
            .put("sizes", JSONArray(listOf(2049, 320, 0, -1, 466.25, 1024, "467", 512)))
        assertEquals(512, AvatarSync.renditionSize(variants, 466))
        assertEquals(320, AvatarSync.renditionSize(variants, 320))
        assertEquals(1024, AvatarSync.renditionSize(variants, 2048))
        assertNull(AvatarSync.renditionSize(variants.put("formats", JSONArray(listOf("png"))), 466))
        assertNull(AvatarSync.renditionSize(null, 466))
    }
}
