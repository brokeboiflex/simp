package com.anytech.simp.providers.ui

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiValidationTest {
    private fun obj(json: String) = JsonParser.parseString(json).asJsonObject

    private fun expectInvalid(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test fun treeRejectsNullsUnknownsAndBadBounds() {
        val defaults = UiValidation.parseTree(obj("{}"))
        assertEquals("compact", defaults.format)
        assertEquals(30, defaults.maxDepth)
        assertEquals(250, defaults.maxNodes)
        assertFalse(defaults.singleWindow)

        expectInvalid { UiValidation.parseTree(obj("""{"format":null}""")) }
        expectInvalid { UiValidation.parseTree(obj("""{"unknown":1}""")) }
        expectInvalid { UiValidation.parseTree(obj("""{"format":"xml"}""")) }
        expectInvalid { UiValidation.parseTree(obj("""{"maxDepth":0}""")) }
        expectInvalid { UiValidation.parseTree(obj("""{"maxDepth":51}""")) }
        expectInvalid { UiValidation.parseTree(obj("""{"maxNodes":501}""")) }
        expectInvalid { UiValidation.parseTree(obj("""{"maxNodes":1.5}""")) }
        expectInvalid { UiValidation.parseTree(obj("""{"packageName":"bad pkg!"}""")) }
    }

    @Test fun findRequiresSelectorAndRejectsNodeAddressing() {
        val ok = UiValidation.parseFind(obj("""{"textContains":"Send","limit":10}"""))
        assertEquals(10, ok.limit)
        expectInvalid { UiValidation.parseFind(obj("{}")) }
        expectInvalid { UiValidation.parseFind(obj("""{"snapshotId":"s","nodeId":1}""")) }
        expectInvalid { UiValidation.parseFind(obj("""{"text":"x","index":0}""")) }
        expectInvalid { UiValidation.parseFind(obj("""{"resourceId":"bad\nid"}""")) }
        expectInvalid { UiValidation.parseFind(obj("""{"text":null}""")) }
    }

    @Test fun tapEnforcesMutuallyExclusiveModesAndModifiers() {
        assertTrue(UiValidation.parseTap(obj("""{"snapshotId":"abc","nodeId":1}""")).target is TapTarget.Node)
        assertTrue(UiValidation.parseTap(obj("""{"x":10,"y":20}""")).target is TapTarget.Coords)
        val sel = UiValidation.parseTap(obj("""{"text":"OK","index":2,"longPress":true}"""))
        assertEquals(600L, sel.durationMs)
        assertEquals(2, (sel.target as TapTarget.Selector).index)

        expectInvalid { UiValidation.parseTap(obj("{}")) }
        expectInvalid { UiValidation.parseTap(obj("""{"snapshotId":"abc"}""")) }
        expectInvalid { UiValidation.parseTap(obj("""{"x":10}""")) }
        expectInvalid { UiValidation.parseTap(obj("""{"x":10,"y":20,"text":"OK"}""")) }
        expectInvalid { UiValidation.parseTap(obj("""{"x":10,"y":20,"fallbackToGesture":false}""")) }
        expectInvalid { UiValidation.parseTap(obj("""{"snapshotId":"abc","nodeId":1,"index":0}""")) }
        expectInvalid { UiValidation.parseTap(obj("""{"text":"OK","longPress":true,"doubleTap":true}""")) }
        expectInvalid { UiValidation.parseTap(obj("""{"text":"OK","doubleTap":true,"durationMs":50}""")) }
        expectInvalid { UiValidation.parseTap(obj("""{"text":"OK","longPress":true,"durationMs":200}""")) }
    }

    @Test fun typeSeparatesInputTextFromSelectorsAndModes() {
        val focused = UiValidation.parseType(obj("""{"text":"hello"}"""))
        assertTrue(focused.target is TypeTarget.Focused)
        assertEquals("replace", focused.mode)
        assertEquals("hello", focused.text)

        val replaceEmpty = UiValidation.parseType(obj("""{"text":"","mode":"replace"}"""))
        assertEquals("", replaceEmpty.text)

        val clear = UiValidation.parseType(obj("""{"mode":"clear","hint":"Password"}"""))
        assertTrue(clear.target is TypeTarget.Selector)
        assertNull(clear.text)

        expectInvalid { UiValidation.parseType(obj("""{"mode":"clear","text":"x"}""")) }
        expectInvalid { UiValidation.parseType(obj("""{"mode":"append","text":""}""")) }
        expectInvalid { UiValidation.parseType(obj("""{"mode":"append"}""")) }
        expectInvalid { UiValidation.parseType(obj("""{"text":"a\u0000b"}""")) }
        expectInvalid { UiValidation.parseType(obj("""{"text":"hi","index":1}""")) }
        expectInvalid { UiValidation.parseType(obj("""{"snapshotId":"s","nodeId":1,"hint":"Email","text":"hi"}""")) }
    }

    @Test fun scrollGestureWaitAndScreenshotRulesMatchSpec() {
        assertEquals(1, UiValidation.parseScroll(obj("""{"direction":"down"}""")).steps)
        assertEquals(10, UiValidation.parseScroll(obj("""{"direction":"down","findTextContains":"Item"}""")).steps)
        expectInvalid { UiValidation.parseScroll(obj("""{"direction":"diagonal"}""")) }
        expectInvalid { UiValidation.parseScroll(obj("""{"direction":"down","snapshotId":"s"}""")) }
        expectInvalid { UiValidation.parseScroll(obj("""{"direction":"down","timeoutMs":500}""")) }

        val gesture = UiValidation.parseGesture(
            obj("""{"strokes":[{"points":[{"x":1,"y":2},{"x":3,"y":4}],"startTimeMs":1000,"durationMs":500}]}"""),
        )
        assertEquals(1500L, gesture.totalDurationMs)
        expectInvalid {
            UiValidation.parseGesture(
                obj("""{"strokes":[{"points":[{"x":1,"y":2}],"startTimeMs":10000,"durationMs":6000}]}"""),
            )
        }
        expectInvalid {
            UiValidation.parseGesture(
                obj("""{"strokes":[{"points":[{"x":1,"y":2,"z":3}],"durationMs":50}]}"""),
            )
        }

        val idle = UiValidation.parseWait(obj("""{"state":"idle","quietPeriodMs":300,"timeoutMs":1000}"""))
        assertEquals(300L, idle.quietPeriodMs)
        expectInvalid { UiValidation.parseWait(obj("""{"state":"idle","text":"x"}""")) }
        expectInvalid { UiValidation.parseWait(obj("""{"state":"idle","pollIntervalMs":200}""")) }
        expectInvalid { UiValidation.parseWait(obj("""{"state":"idle","quietPeriodMs":1200,"timeoutMs":1000}""")) }
        expectInvalid { UiValidation.parseWait(obj("""{"state":"present"}""")) }
        expectInvalid { UiValidation.parseWait(obj("""{"state":"gone","text":"x","quietPeriodMs":200}""")) }

        val shot = UiValidation.parseScreenshot(obj("{}"))
        assertEquals("webp", shot.format)
        assertEquals(1024, shot.maxDimension)
        assertEquals(70, shot.quality)
        assertEquals(72_000, shot.maxBytes)
        expectInvalid { UiValidation.parseScreenshot(obj("""{"format":"png"}""")) }
        expectInvalid { UiValidation.parseScreenshot(obj("""{"maxBytes":95000}""")) }
    }

    @Test fun globalWakeAndServiceValidationMatchSpec() {
        val wake = UiValidation.parseGlobal(obj("""{"action":"wake"}"""))
        assertEquals("wake", wake.action)
        assertEquals(UiActions.GLOBAL_ACTION_WAKE, wake.actionId)
        assertEquals(24, wake.minApiLevel)
        expectInvalid { UiValidation.parseGlobal(obj("""{"action":"sleep"}""")) }
        expectInvalid { UiValidation.parseGlobal(obj("""{"action":null}""")) }
        expectInvalid { UiValidation.parseGlobal(obj("""{"action":"wake","extra":1}""")) }

        assertTrue(UiValidation.parseService(obj("""{"enabled":true}""")).enabled)
        assertFalse(UiValidation.parseService(obj("""{"enabled":false}""")).enabled)
        expectInvalid { UiValidation.parseService(obj("{}")) }
        expectInvalid { UiValidation.parseService(obj("""{"enabled":null}""")) }
        expectInvalid { UiValidation.parseService(obj("""{"enabled":"true"}""")) }
        expectInvalid { UiValidation.parseService(obj("""{"enabled":1}""")) }
        expectInvalid { UiValidation.parseService(obj("""{"enabled":false,"extra":true}""")) }
    }
}
