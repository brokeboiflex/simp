package com.anytech.simp.providers.screen

import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ScreenValidationTest {
    private fun json(raw: String): JsonObject = JsonParser.parseString(raw).asJsonObject

    private fun assertRejects(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun parseStartAppliesDefaultsAndPreservesSessionIdCase() {
        val parsed = ScreenValidation.parseStart(json("""{"sessionId":"Scr_MixCase-01"}"""))
        assertEquals("Scr_MixCase-01", parsed.sessionId)
        assertEquals("h264", parsed.codec)
        assertEquals(1280, parsed.maxSize)
        assertEquals(30, parsed.maxFps)
        assertEquals(4_000_000, parsed.bitRate)
        assertTrue(parsed.control)
        assertTrue(parsed.wake)
    }

    @Test
    fun parseStartAcceptsAllValidBounds() {
        val minId = "aB09_---" // 8 chars
        val maxId = "Z".repeat(64)

        val minParsed = ScreenValidation.parseStart(
            json(
                """{
                    "sessionId":"$minId",
                    "codec":"h264",
                    "maxSize":240,
                    "maxFps":1,
                    "bitRate":100000,
                    "control":false,
                    "wake":false
                }""",
            ),
        )
        assertEquals(minId, minParsed.sessionId)
        assertEquals("h264", minParsed.codec)
        assertEquals(240, minParsed.maxSize)
        assertEquals(1, minParsed.maxFps)
        assertEquals(100_000, minParsed.bitRate)
        assertFalse(minParsed.control)
        assertFalse(minParsed.wake)

        val maxParsed = ScreenValidation.parseStart(
            json(
                """{
                    "sessionId":"$maxId",
                    "codec":"h265",
                    "maxSize":4096,
                    "maxFps":120,
                    "bitRate":50000000,
                    "control":true,
                    "wake":true
                }""",
            ),
        )
        assertEquals(maxId, maxParsed.sessionId)
        assertEquals("h265", maxParsed.codec)
        assertEquals(4096, maxParsed.maxSize)
        assertEquals(120, maxParsed.maxFps)
        assertEquals(50_000_000, maxParsed.bitRate)
        assertTrue(maxParsed.control)
        assertTrue(maxParsed.wake)
    }

    @Test
    fun parseStartRejectsInvalidSessionIdsBoundsTypesNullsAndUnknownFields() {
        val invalidPayloads = listOf(
            """{}""",
            """{"sessionId":"short77"}""",
            """{"sessionId":"${"x".repeat(65)}"}""",
            """{"sessionId":"bad.dot.id"}""",
            """{"sessionId":"bad/slash"}""",
            """{"sessionId":"bad space"}""",
            """{"sessionId":12345678}""",
            """{"sessionId":null}""",
            """{"sessionId":"valid_id_01","codec":"av1"}""",
            """{"sessionId":"valid_id_01","codec":"H264"}""",
            """{"sessionId":"valid_id_01","codec":null}""",
            """{"sessionId":"valid_id_01","maxSize":239}""",
            """{"sessionId":"valid_id_01","maxSize":4097}""",
            """{"sessionId":"valid_id_01","maxSize":720.5}""",
            """{"sessionId":"valid_id_01","maxSize":"720"}""",
            """{"sessionId":"valid_id_01","maxSize":null}""",
            """{"sessionId":"valid_id_01","maxFps":0}""",
            """{"sessionId":"valid_id_01","maxFps":121}""",
            """{"sessionId":"valid_id_01","maxFps":29.97}""",
            """{"sessionId":"valid_id_01","maxFps":true}""",
            """{"sessionId":"valid_id_01","maxFps":null}""",
            """{"sessionId":"valid_id_01","bitRate":99999}""",
            """{"sessionId":"valid_id_01","bitRate":50000001}""",
            """{"sessionId":"valid_id_01","bitRate":99999999999999999999}""",
            """{"sessionId":"valid_id_01","bitRate":null}""",
            """{"sessionId":"valid_id_01","control":"true"}""",
            """{"sessionId":"valid_id_01","control":1}""",
            """{"sessionId":"valid_id_01","control":null}""",
            """{"sessionId":"valid_id_01","wake":"false"}""",
            """{"sessionId":"valid_id_01","wake":null}""",
            """{"sessionId":"valid_id_01","audio":false}""",
            """{"sessionId":"valid_id_01","unknownField":true}""",
        )
        for (raw in invalidPayloads) {
            assertRejects { ScreenValidation.parseStart(json(raw)) }
        }
    }

    @Test
    fun parseStopValidatesSessionIdAndRejectsUnknownOrNullFields() {
        val ok = ScreenValidation.parseStop(json("""{"sessionId":"scr_stop_Case01"}"""))
        assertEquals("scr_stop_Case01", ok.sessionId)

        for (bad in listOf(
            """{}""",
            """{"sessionId":null}""",
            """{"sessionId":"short"}""",
            """{"sessionId":"${"a".repeat(65)}"}""",
            """{"sessionId":"bad:colon"}""",
            """{"sessionId":"scr_stop_Case01","force":true}""",
            """{"sessionId":"scr_stop_Case01","extra":null}""",
        )) {
            assertRejects { ScreenValidation.parseStop(json(bad)) }
        }
    }

    @Test
    fun sanitizeReasonAndSessionEventBuilderMatchSpecConstraints() {
        assertNull(ScreenValidation.sanitizeReason(null))
        assertNull(ScreenValidation.sanitizeReason("   \r\n\t\u0000  "))
        assertEquals(
            "Encoder failed: line 2 detail",
            ScreenValidation.sanitizeReason("  Encoder failed:\r\n  line 2\u0000detail  "),
        )

        // Truncating right across a UTF-16 surrogate pair boundary never leaves an unpaired high surrogate.
        val prefix511 = "a".repeat(511)
        val withEmojiAtBoundary = prefix511 + "\uD83D\uDCF1extra"
        val sanitized = ScreenValidation.sanitizeReason(withEmojiAtBoundary)!!
        assertEquals(511, sanitized.length)
        assertFalse(sanitized.last().isHighSurrogate())

        val activeEvent = ScreenValidation.buildSessionEventData(
            sessionId = "scr_01JXYZ89ABCDEF",
            state = "active",
            codec = "h264",
            width = 576,
            height = 1280,
            control = true,
            reason = null,
        )
        assertEquals("scr_01JXYZ89ABCDEF", activeEvent.get("sessionId").asString)
        assertEquals("active", activeEvent.get("state").asString)
        assertEquals("h264", activeEvent.get("codec").asString)
        assertEquals(576, activeEvent.get("width").asInt)
        assertEquals(1280, activeEvent.get("height").asInt)
        assertTrue(activeEvent.get("control").asBoolean)
        assertFalse(activeEvent.has("reason"))
        for ((_, v) in activeEvent.entrySet()) {
            assertFalse(v is JsonNull || v.isJsonNull)
        }
    }
}
