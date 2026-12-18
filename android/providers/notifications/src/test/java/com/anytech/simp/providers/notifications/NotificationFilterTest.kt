package com.anytech.simp.providers.notifications

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class NotificationFilterTest {
    private val selfPkg = "com.anytech.simp"

    @Test
    fun selfPackageIsAlwaysExcludedEvenWhenExplicitlyAllowed() {
        val config = FilterConfig(allowPackages = listOf(selfPkg, "com.example.chat"))
        assertFalse(NotificationFilter.allowsPackage(selfPkg, selfPkg, config))
        assertFalse(NotificationFilter.matchesNotification(selfPkg, selfPkg, ongoing = false, config = config))
        assertFalse(NotificationFilter.matchesNotification(selfPkg, selfPkg, ongoing = false, config = config, includeOngoingOverride = true))
        assertTrue(NotificationFilter.allowsPackage(selfPkg, "com.example.chat", config))
    }

    @Test
    fun blankAndInvalidPackageNamesAreExcluded() {
        val config = FilterConfig()
        assertFalse(NotificationFilter.allowsPackage(selfPkg, "", config))
        assertFalse(NotificationFilter.allowsPackage(selfPkg, "   ", config))
        assertFalse(NotificationFilter.allowsPackage(selfPkg, "com.bad/pkg", config))
        assertFalse(NotificationFilter.allowsPackage(selfPkg, "a".repeat(257), config))
    }

    @Test
    fun allowAndDenyPrecedence() {
        val defaultConfig = FilterConfig()
        assertTrue(NotificationFilter.allowsPackage(selfPkg, "com.example.mail", defaultConfig))

        val allowOnly = FilterConfig(allowPackages = listOf("com.example.mail", "com.example.chat"))
        assertTrue(NotificationFilter.allowsPackage(selfPkg, "com.example.mail", allowOnly))
        assertFalse(NotificationFilter.allowsPackage(selfPkg, "com.example.other", allowOnly))

        val denyOverridesAllow = FilterConfig(
            allowPackages = listOf("com.example.mail", "com.example.chat"),
            denyPackages = listOf("com.example.mail"),
        )
        assertFalse(NotificationFilter.allowsPackage(selfPkg, "com.example.mail", denyOverridesAllow))
        assertTrue(NotificationFilter.allowsPackage(selfPkg, "com.example.chat", denyOverridesAllow))
    }

    @Test
    fun ongoingFilteringAndOverride() {
        val defaultConfig = FilterConfig()
        assertFalse(defaultConfig.includeOngoing)
        assertTrue(NotificationFilter.matchesNotification(selfPkg, "com.example.app", ongoing = false, config = defaultConfig))
        assertFalse(NotificationFilter.matchesNotification(selfPkg, "com.example.app", ongoing = true, config = defaultConfig))
        assertTrue(
            NotificationFilter.matchesNotification(
                selfPkg,
                "com.example.app",
                ongoing = true,
                config = defaultConfig,
                includeOngoingOverride = true,
            ),
        )

        val includeOngoingConfig = FilterConfig(includeOngoing = true, denyPackages = listOf("com.example.denied"))
        assertTrue(NotificationFilter.matchesNotification(selfPkg, "com.example.app", ongoing = true, config = includeOngoingConfig))
        assertFalse(
            NotificationFilter.matchesNotification(
                selfPkg,
                "com.example.app",
                ongoing = true,
                config = includeOngoingConfig,
                includeOngoingOverride = false,
            ),
        )
        assertFalse(
            NotificationFilter.matchesNotification(
                selfPkg,
                "com.example.denied",
                ongoing = false,
                config = includeOngoingConfig,
                includeOngoingOverride = true,
            ),
        )
    }

    @Test
    fun validateAndMergeUpdatesSubsetAndPreservesUnchangedFields() {
        val initial = FilterConfig(
            allowPackages = listOf("com.example.one"),
            denyPackages = listOf("com.example.bad"),
            includeOngoing = false,
            maxTextLength = 500,
        )

        val step1 = NotificationFilter.validateAndMerge(
            initial,
            JsonParser.parseString("""{"includeOngoing": true, "maxTextLength": 1024}""").asJsonObject,
        )
        assertEquals(listOf("com.example.one"), step1.allowPackages)
        assertEquals(listOf("com.example.bad"), step1.denyPackages)
        assertTrue(step1.includeOngoing)
        assertEquals(1024, step1.maxTextLength)

        val step2 = NotificationFilter.validateAndMerge(
            step1,
            JsonParser.parseString("""{"allowPackages": [], "denyPackages": ["com.a_1-b.c"]}""").asJsonObject,
        )
        assertEquals(emptyList<String>(), step2.allowPackages)
        assertEquals(listOf("com.a_1-b.c"), step2.denyPackages)
        assertTrue(step2.includeOngoing)
        assertEquals(1024, step2.maxTextLength)
    }

    @Test
    fun validateAndMergeAcceptsBoundaryValues() {
        val maxPackages = JsonArray().apply {
            repeat(NotificationFilter.MAX_PACKAGES) { i -> add("com.example.app_$i") }
        }
        val paramsMin = JsonObject().apply {
            add("allowPackages", maxPackages)
            addProperty("maxTextLength", NotificationFilter.MIN_TEXT_LENGTH)
        }
        val mergedMin = NotificationFilter.validateAndMerge(FilterConfig(), paramsMin)
        assertEquals(100, mergedMin.allowPackages.size)
        assertEquals(64, mergedMin.maxTextLength)

        val paramsMax = JsonObject().apply {
            addProperty("maxTextLength", NotificationFilter.MAX_TEXT_LENGTH)
        }
        val mergedMax = NotificationFilter.validateAndMerge(mergedMin, paramsMax)
        assertEquals(2000, mergedMax.maxTextLength)
    }

    @Test
    fun validateAndMergeRejectsInvalidInputs() {
        val current = FilterConfig()

        // Empty params
        assertRejects { NotificationFilter.validateAndMerge(current, JsonObject()) }

        // Unknown keys
        assertRejects {
            NotificationFilter.validateAndMerge(current, JsonParser.parseString("""{"extra": true}""").asJsonObject)
        }
        assertRejects {
            NotificationFilter.validateAndMerge(
                current,
                JsonParser.parseString("""{"includeOngoing": true, "unknown": 1}""").asJsonObject,
            )
        }

        // > 100 packages
        val tooMany = JsonObject().apply {
            add("allowPackages", JsonArray().apply { repeat(101) { i -> add("com.example.pkg$i") } })
        }
        assertRejects { NotificationFilter.validateAndMerge(current, tooMany) }

        val tooManyDeny = JsonObject().apply {
            add("denyPackages", JsonArray().apply { repeat(101) { i -> add("com.example.pkg$i") } })
        }
        assertRejects { NotificationFilter.validateAndMerge(current, tooManyDeny) }

        // Bad package names and types
        for (bad in listOf("", "com.bad pkg", "com.bad/pkg", "com.bad@pkg", "a".repeat(257))) {
            val obj = JsonObject().apply { add("allowPackages", JsonArray().apply { add(bad) }) }
            assertRejects { NotificationFilter.validateAndMerge(current, obj) }
        }
        assertRejects {
            NotificationFilter.validateAndMerge(current, JsonParser.parseString("""{"allowPackages": "com.example.a"}""").asJsonObject)
        }
        assertRejects {
            NotificationFilter.validateAndMerge(current, JsonParser.parseString("""{"denyPackages": [123]}""").asJsonObject)
        }
        assertRejects {
            NotificationFilter.validateAndMerge(current, JsonParser.parseString("""{"allowPackages": null}""").asJsonObject)
        }

        // Duplicates
        assertRejects {
            NotificationFilter.validateAndMerge(
                current,
                JsonParser.parseString("""{"allowPackages": ["com.example.a", "com.example.a"]}""").asJsonObject,
            )
        }
        assertRejects {
            NotificationFilter.validateAndMerge(
                current,
                JsonParser.parseString("""{"denyPackages": ["com.example.a", "com.example.b", "com.example.a"]}""").asJsonObject,
            )
        }

        // maxTextLength bounds and types
        assertRejects { NotificationFilter.validateAndMerge(current, JsonParser.parseString("""{"maxTextLength": 63}""").asJsonObject) }
        assertRejects { NotificationFilter.validateAndMerge(current, JsonParser.parseString("""{"maxTextLength": 2001}""").asJsonObject) }
        assertRejects { NotificationFilter.validateAndMerge(current, JsonParser.parseString("""{"maxTextLength": 500.5}""").asJsonObject) }
        assertRejects { NotificationFilter.validateAndMerge(current, JsonParser.parseString("""{"maxTextLength": "500"}""").asJsonObject) }
        assertRejects { NotificationFilter.validateAndMerge(current, JsonParser.parseString("""{"maxTextLength": true}""").asJsonObject) }
        assertRejects { NotificationFilter.validateAndMerge(current, JsonParser.parseString("""{"maxTextLength": null}""").asJsonObject) }
        assertRejects {
            NotificationFilter.validateAndMerge(current, JsonObject().apply { addProperty("maxTextLength", 128.25) })
        }
        assertRejects {
            NotificationFilter.validateAndMerge(current, JsonParser.parseString("""{"maxTextLength": 1e9999999}""").asJsonObject)
        }

        // includeOngoing non-boolean
        assertRejects { NotificationFilter.validateAndMerge(current, JsonParser.parseString("""{"includeOngoing": "true"}""").asJsonObject) }
        assertRejects { NotificationFilter.validateAndMerge(current, JsonParser.parseString("""{"includeOngoing": 1}""").asJsonObject) }
        assertRejects { NotificationFilter.validateAndMerge(current, JsonParser.parseString("""{"includeOngoing": null}""").asJsonObject) }
    }

    @Test
    fun validateListParamsAndDismissKey() {
        val defaults = NotificationFilter.validateListParams(JsonObject())
        assertNull(defaults.packageName)
        assertFalse(defaults.includeOngoing)
        assertEquals(50, defaults.limit)

        val custom = NotificationFilter.validateListParams(
            JsonParser.parseString("""{"packageName": "com.example.app", "includeOngoing": true, "limit": 100}""").asJsonObject,
        )
        assertEquals("com.example.app", custom.packageName)
        assertTrue(custom.includeOngoing)
        assertEquals(100, custom.limit)

        assertRejects { NotificationFilter.validateListParams(JsonParser.parseString("""{"unknown": 1}""").asJsonObject) }
        assertRejects { NotificationFilter.validateListParams(JsonParser.parseString("""{"packageName": "bad pkg"}""").asJsonObject) }
        assertRejects { NotificationFilter.validateListParams(JsonParser.parseString("""{"includeOngoing": "false"}""").asJsonObject) }
        assertRejects { NotificationFilter.validateListParams(JsonParser.parseString("""{"limit": 0}""").asJsonObject) }
        assertRejects { NotificationFilter.validateListParams(JsonParser.parseString("""{"limit": 101}""").asJsonObject) }
        assertRejects { NotificationFilter.validateListParams(JsonParser.parseString("""{"limit": 10.5}""").asJsonObject) }

        assertEquals(
            "0|com.example.app|42|null|10001",
            NotificationFilter.validateDismissKey(
                JsonParser.parseString("""{"key": "0|com.example.app|42|null|10001"}""").asJsonObject,
            ),
        )
        assertRejects { NotificationFilter.validateDismissKey(JsonObject()) }
        assertRejects { NotificationFilter.validateDismissKey(JsonParser.parseString("""{"key": ""}""").asJsonObject) }
        assertRejects { NotificationFilter.validateDismissKey(JsonParser.parseString("""{"key": "   "}""").asJsonObject) }
        assertRejects {
            NotificationFilter.validateDismissKey(JsonObject().apply { addProperty("key", "k".repeat(513)) })
        }
        assertRejects {
            NotificationFilter.validateDismissKey(JsonObject().apply { addProperty("key", "bad\nkey") })
        }
        assertRejects {
            NotificationFilter.validateDismissKey(JsonObject().apply { addProperty("key", "bad\rkey") })
        }
        assertRejects {
            NotificationFilter.validateDismissKey(JsonObject().apply { addProperty("key", "bad\u0000key") })
        }
        assertRejects {
            NotificationFilter.validateDismissKey(JsonObject().apply { add("key", JsonNull.INSTANCE) })
        }
        assertRejects {
            NotificationFilter.validateDismissKey(JsonParser.parseString("""{"key": "ok", "extra": 1}""").asJsonObject)
        }
    }

    @Test
    fun validateActionParamsAcceptsButtonAndMultiLineReplyAndBoundaries() {
        val buttonZero = NotificationFilter.validateActionParams(
            JsonParser.parseString("""{"key": "0|com.example.chat|7|dm|10001", "actionIndex": 0}""").asJsonObject,
        )
        assertEquals("0|com.example.chat|7|dm|10001", buttonZero.key)
        assertEquals(0, buttonZero.actionIndex)
        assertNull(buttonZero.replyText)

        val buttonMax = NotificationFilter.validateActionParams(
            JsonParser.parseString("""{"key": "k-max", "actionIndex": 19}""").asJsonObject,
        )
        assertEquals("k-max", buttonMax.key)
        assertEquals(19, buttonMax.actionIndex)
        assertNull(buttonMax.replyText)

        val multiLineReply = NotificationFilter.validateActionParams(
            JsonObject().apply {
                addProperty("key", "k-reply")
                addProperty("actionIndex", 2)
                addProperty("replyText", "Line 1\nLine 2\r\n  indented  ")
            },
        )
        assertEquals("k-reply", multiLineReply.key)
        assertEquals(2, multiLineReply.actionIndex)
        assertEquals("Line 1\nLine 2\r\n  indented  ", multiLineReply.replyText)

        val maxLenReply = "r".repeat(NotificationFilter.MAX_REPLY_TEXT_LENGTH)
        val atMax = NotificationFilter.validateActionParams(
            JsonObject().apply {
                addProperty("key", "k-maxlen")
                addProperty("actionIndex", 1)
                addProperty("replyText", maxLenReply)
            },
        )
        assertEquals(maxLenReply, atMax.replyText)
    }

    @Test
    fun validateActionParamsRejectsInvalidInputs() {
        // Unknown keys
        assertRejects {
            NotificationFilter.validateActionParams(
                JsonParser.parseString("""{"key": "k-1", "actionIndex": 0, "extra": true}""").asJsonObject,
            )
        }

        // Invalid key
        assertRejects { NotificationFilter.validateActionParams(JsonParser.parseString("""{"actionIndex": 0}""").asJsonObject) }
        assertRejects { NotificationFilter.validateActionParams(JsonParser.parseString("""{"key": "", "actionIndex": 0}""").asJsonObject) }
        assertRejects { NotificationFilter.validateActionParams(JsonParser.parseString("""{"key": "   ", "actionIndex": 0}""").asJsonObject) }
        assertRejects {
            NotificationFilter.validateActionParams(
                JsonObject().apply {
                    addProperty("key", "k".repeat(513))
                    addProperty("actionIndex", 0)
                },
            )
        }
        assertRejects {
            NotificationFilter.validateActionParams(
                JsonObject().apply {
                    addProperty("key", "bad\nkey")
                    addProperty("actionIndex", 0)
                },
            )
        }
        assertRejects {
            NotificationFilter.validateActionParams(
                JsonObject().apply {
                    addProperty("key", "bad\rkey")
                    addProperty("actionIndex", 0)
                },
            )
        }
        assertRejects {
            NotificationFilter.validateActionParams(
                JsonObject().apply {
                    addProperty("key", "bad\u0000key")
                    addProperty("actionIndex", 0)
                },
            )
        }
        assertRejects {
            NotificationFilter.validateActionParams(
                JsonObject().apply {
                    add("key", JsonNull.INSTANCE)
                    addProperty("actionIndex", 0)
                },
            )
        }

        // Invalid actionIndex
        assertRejects { NotificationFilter.validateActionParams(JsonParser.parseString("""{"key": "k-1"}""").asJsonObject) }
        assertRejects { NotificationFilter.validateActionParams(JsonParser.parseString("""{"key": "k-1", "actionIndex": -1}""").asJsonObject) }
        assertRejects { NotificationFilter.validateActionParams(JsonParser.parseString("""{"key": "k-1", "actionIndex": 20}""").asJsonObject) }
        assertRejects { NotificationFilter.validateActionParams(JsonParser.parseString("""{"key": "k-1", "actionIndex": 1.5}""").asJsonObject) }
        assertRejects { NotificationFilter.validateActionParams(JsonParser.parseString("""{"key": "k-1", "actionIndex": "0"}""").asJsonObject) }
        assertRejects { NotificationFilter.validateActionParams(JsonParser.parseString("""{"key": "k-1", "actionIndex": true}""").asJsonObject) }
        assertRejects { NotificationFilter.validateActionParams(JsonParser.parseString("""{"key": "k-1", "actionIndex": null}""").asJsonObject) }
        assertRejects { NotificationFilter.validateActionParams(JsonParser.parseString("""{"key": "k-1", "actionIndex": 1e9999999}""").asJsonObject) }

        // Invalid replyText
        assertRejects {
            NotificationFilter.validateActionParams(
                JsonObject().apply {
                    addProperty("key", "k-1")
                    addProperty("actionIndex", 0)
                    add("replyText", JsonNull.INSTANCE)
                },
            )
        }
        assertRejects {
            NotificationFilter.validateActionParams(
                JsonParser.parseString("""{"key": "k-1", "actionIndex": 0, "replyText": 123}""").asJsonObject,
            )
        }
        assertRejects {
            NotificationFilter.validateActionParams(
                JsonParser.parseString("""{"key": "k-1", "actionIndex": 0, "replyText": true}""").asJsonObject,
            )
        }
        assertRejects {
            NotificationFilter.validateActionParams(
                JsonParser.parseString("""{"key": "k-1", "actionIndex": 0, "replyText": ""}""").asJsonObject,
            )
        }
        assertRejects {
            NotificationFilter.validateActionParams(
                JsonParser.parseString("""{"key": "k-1", "actionIndex": 0, "replyText": "   \n\r\t  "}""").asJsonObject,
            )
        }
        assertRejects {
            NotificationFilter.validateActionParams(
                JsonObject().apply {
                    addProperty("key", "k-1")
                    addProperty("actionIndex", 0)
                    addProperty("replyText", "bad\u0000reply")
                },
            )
        }
        assertRejects {
            NotificationFilter.validateActionParams(
                JsonObject().apply {
                    addProperty("key", "k-1")
                    addProperty("actionIndex", 0)
                    addProperty("replyText", "a".repeat(NotificationFilter.MAX_REPLY_TEXT_LENGTH + 1))
                },
            )
        }
    }

    @Test
    fun jsonRoundTripAndCorruptFallback() {
        val original = FilterConfig(
            allowPackages = listOf("com.example.a", "com.example.b"),
            denyPackages = listOf("com.example.c"),
            includeOngoing = true,
            maxTextLength = 750,
        )
        val json = NotificationFilter.toJson(original)
        assertEquals(original, NotificationFilter.fromJson(json.toString()))

        assertEquals(FilterConfig(), NotificationFilter.fromJson(null))
        assertEquals(FilterConfig(), NotificationFilter.fromJson(""))
        assertEquals(FilterConfig(), NotificationFilter.fromJson("not json"))
        assertEquals(FilterConfig(), NotificationFilter.fromJson("[1,2,3]"))
    }

    private fun assertRejects(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
