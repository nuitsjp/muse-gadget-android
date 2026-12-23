package jp.nuits.muse.protocol

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class NdjsonTest {
    @Test fun handlesEverySplitIncludingMultibyteAndCrLf() = runBlocking {
        val bytes = "\r\n {\"a\":\"☎😀\"}\r\n\t\n{\"a\":\"b\"}\n".encodeToByteArray()
        for (at in 0..bytes.size) {
            val reader = NdjsonReader(100)
            val values = mutableListOf<String>()
            for (chunk in listOf(bytes.copyOf(at), bytes.copyOfRange(at, bytes.size))) {
                reader.feed(chunk) { values.add(it.getString("a")) }
            }
            reader.finish()
            assertEquals(listOf("☎😀", "b"), values)
        }
    }

    @Test fun boundsCountLfAndRejectTruncationInvalidJsonAndUtf8() {
        runBlocking { NdjsonReader(3).feed("{}\n".encodeToByteArray()) { true } }
        assertThrows(Exception::class.java) {
            runBlocking { NdjsonReader(2).feed("{}\n".encodeToByteArray()) { true } }
        }
        for (input in listOf("{}", "[]\n", "1\n", "{x:1}\n", "{'x':0}\n", "{}{}\n", "/*x*/{}\n",
            "{\"x\":1,}\n", "{\"x\":true} bad\n", "  ").map(String::encodeToByteArray) +
            listOf("{\"x\":\"".encodeToByteArray() + byteArrayOf(-1) + "\"}\n".encodeToByteArray())) {
            assertThrows(Exception::class.java) {
                runBlocking {
                    val reader = NdjsonReader(32)
                    reader.feed(input) { true }
                    reader.finish()
                }
            }
        }
    }
}
