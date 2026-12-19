package com.anytech.simp.providers.data

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DataValidationTest {
    private val validStreamId = "AbCdEfGhIjKlMnOp_1234-56"

    private fun json(raw: String) = JsonParser.parseString(raw).asJsonObject

    @Test
    fun acceptsAllFifteenValidDataCommandsAndAppliesDefaults() {
        val cList = DataValidation.parse("data.contacts.list", json("{}")) as ContactsListCommand
        assertNull(cList.query)
        assertNull(cList.phone)
        assertEquals(50, cList.limit)
        assertEquals(0, cList.offset)

        val emoji200 = "\uD83C\uDF0D".repeat(200) // 400 UTF-16 code units, 200 Unicode code points
        val cListFull = DataValidation.parse(
            "data.contacts.list",
            json("""{"query":"$emoji200","phone":"+1 555-0100","limit":200,"offset":10000}"""),
        ) as ContactsListCommand
        assertEquals(200, DataValidation.codePointCount(cListFull.query!!))
        assertEquals(200, cListFull.limit)
        assertEquals(10000, cListFull.offset)

        val cUpsert = DataValidation.parse(
            "data.contacts.upsert",
            json(
                """{
                  "lookupKey":"0r1-2A4C",
                  "displayName":"Ada Lovelace",
                  "phones":[{"number":"+44 20 7946 0958"},{"number":"100","type":"other","label":"Pager"}],
                  "emails":[{"address":"ada@analytical.engine","type":"work"}],
                  "organization":{"company":"Analytical Engine","title":"Architect"},
                  "note":""
                }"""
            ),
        ) as ContactsUpsertCommand
        assertEquals("0r1-2A4C", cUpsert.lookupKey)
        val phones = requireNotNull(cUpsert.phones)
        assertEquals("mobile", phones[0].type)
        assertEquals("Pager", phones[1].label)
        assertEquals("work", requireNotNull(cUpsert.emails)[0].type)
        assertEquals("", cUpsert.note)

        val cDel = DataValidation.parse("data.contacts.delete", json("""{"lookupKey":"0r1-2A4C"}""")) as ContactsDeleteCommand
        assertEquals("0r1-2A4C", cDel.lookupKey)

        assertEquals(ClipboardGetCommand, DataValidation.parse("data.clipboard.get", json("{}")))
        val clipSet = DataValidation.parse("data.clipboard.set", json("""{"text":""}""")) as ClipboardSetCommand
        assertEquals("", clipSet.text)

        val fList = DataValidation.parse("data.files.list", json("""{"path":"/sdcard/Download"}""")) as FilesListCommand
        assertEquals(200, fList.limit)
        assertEquals(0, fList.offset)

        val fStat = DataValidation.parse("data.files.stat", json("""{"path":"/"}""")) as FilesStatCommand
        assertEquals("/", fStat.path)

        val fMkdir = DataValidation.parse("data.files.mkdir", json("""{"path":"/sdcard/SIMP"}""")) as FilesMkdirCommand
        assertTrue(fMkdir.parents)

        val fDel = DataValidation.parse("data.files.delete", json("""{"path":"/sdcard/SIMP/a.txt"}""")) as FilesDeleteCommand
        assertFalse(fDel.recursive)

        val fPull = DataValidation.parse(
            "data.files.pull",
            json("""{"path":"/sdcard/a.bin","streamId":"$validStreamId"}"""),
        ) as FilesPullCommand
        assertEquals(validStreamId, fPull.streamId)

        val fPush = DataValidation.parse(
            "data.files.push",
            json("""{"path":"/sdcard/a.bin","streamId":"$validStreamId"}"""),
        ) as FilesPushCommand
        assertEquals("overwrite", fPush.mode)
        assertTrue(fPush.parents)

        val aList = DataValidation.parse("data.apps.list", json("{}")) as AppsListCommand
        assertFalse(aList.includeSystem)
        assertEquals(200, aList.limit)
        assertEquals(0, aList.offset)

        val aLaunch = DataValidation.parse("data.apps.launch", json("""{"packageName":"com.android.settings"}""")) as AppsLaunchCommand
        assertEquals("com.android.settings", aLaunch.packageName)

        val aInstall = DataValidation.parse("data.apps.install", json("""{"streamId":"$validStreamId"}""")) as AppsInstallCommand
        assertFalse(aInstall.allowDowngrade)
        assertFalse(aInstall.grantRuntimePermissions)

        val aUninstall = DataValidation.parse("data.apps.uninstall", json("""{"packageName":"org.example.app_2","keepData":true}""")) as AppsUninstallCommand
        assertTrue(aUninstall.keepData)
    }

    @Test
    fun rejectsOutOfBoundsNullsUnknownKeysNulsAndLoneSurrogatesAcrossAllFifteenCommands() {
        val invalidCases = listOf<Pair<String, com.google.gson.JsonObject>>(
            // Contacts
            "data.contacts.list" to json("""{"query":""}"""),
            "data.contacts.list" to json("""{"query":"${"a".repeat(201)}"}"""),
            "data.contacts.list" to json("""{"query":null}"""),
            "data.contacts.list" to json("""{"phone":""}"""),
            "data.contacts.list" to json("""{"phone":"${"1".repeat(65)}"}"""),
            "data.contacts.list" to json("""{"phone":null}"""),
            "data.contacts.list" to json("""{"limit":0}"""),
            "data.contacts.list" to json("""{"limit":201}"""),
            "data.contacts.list" to json("""{"limit":1.5}"""),
            "data.contacts.list" to json("""{"limit":null}"""),
            "data.contacts.list" to json("""{"offset":-1}"""),
            "data.contacts.list" to json("""{"offset":10001}"""),
            "data.contacts.list" to json("""{"extra":true}"""),

            "data.contacts.upsert" to json("""{"displayName":"   "}"""),
            "data.contacts.upsert" to json("""{"displayName":"Ada","lookupKey":"line1\nline2"}"""),
            "data.contacts.upsert" to json("""{"displayName":"Ada","lookupKey":"   "}"""),
            "data.contacts.upsert" to json("""{"displayName":"Ada","lookupKey":null}"""),
            "data.contacts.upsert" to json("""{"displayName":"Ada","phones":[{"number":""}]}"""),
            "data.contacts.upsert" to json("""{"displayName":"Ada","phones":[{"number":"123","type":"fax"}]}"""),
            "data.contacts.upsert" to json("""{"displayName":"Ada","phones":[{"number":"123","extra":1}]}"""),
            "data.contacts.upsert" to json("""{"displayName":"Ada","emails":[{"address":"a@b\nc.com"}]}"""),
            "data.contacts.upsert" to json("""{"displayName":"Ada","emails":[{"address":"a@b.com","type":"mobile"}]}"""),
            "data.contacts.upsert" to json("""{"displayName":"Ada","organization":{"company":""}}"""),
            "data.contacts.upsert" to json("""{"displayName":"Ada","organization":{"unknown":"x"}}"""),
            "data.contacts.upsert" to json("""{"displayName":"Ada","note":null}"""),

            "data.contacts.delete" to json("""{"lookupKey":""}"""),
            "data.contacts.delete" to json("""{"lookupKey":"bad\rkey"}"""),
            "data.contacts.delete" to json("""{}"""),

            // Clipboard
            "data.clipboard.get" to json("""{"extra":1}"""),
            "data.clipboard.set" to json("""{}"""),
            "data.clipboard.set" to json("""{"text":null}"""),
            "data.clipboard.set" to json("""{"text":"${"x".repeat(32001)}"}"""),

            // Files
            "data.files.list" to json("""{"path":"relative/path"}"""),
            "data.files.list" to json("""{"path":"/${"a".repeat(4096)}"}"""),
            "data.files.list" to json("""{"path":"/sdcard","limit":0}"""),
            "data.files.list" to json("""{"path":"/sdcard","limit":501}"""),
            "data.files.list" to json("""{"path":"/sdcard","offset":50001}"""),
            "data.files.list" to json("""{"path":"/sdcard","limit":null}"""),
            "data.files.stat" to json("""{"path":"relative.txt"}"""),
            "data.files.stat" to json("""{"path":"/sdcard","follow":true}"""),
            "data.files.mkdir" to json("""{"path":"/sdcard/new","parents":null}"""),
            "data.files.mkdir" to json("""{"path":"/sdcard/new","parents":"true"}"""),
            "data.files.delete" to json("""{"path":"/"}"""),
            "data.files.delete" to json("""{"path":"/sdcard/.."}"""),
            "data.files.delete" to json("""{"path":"/sdcard","recursive":true}"""),
            "data.files.delete" to json("""{"path":"/storage/emulated/0/foo/..","recursive":true}"""),
            "data.files.delete" to json("""{"path":"/data","recursive":true}"""),
            "data.files.delete" to json("""{"path":"/system","recursive":true}"""),
            "data.files.pull" to json("""{"path":"/sdcard/a","streamId":"short_15_chars_"}"""),
            "data.files.pull" to json("""{"path":"/sdcard/a","streamId":"${"a".repeat(65)}"}"""),
            "data.files.pull" to json("""{"path":"/sdcard/a","streamId":"bad.dot.in.streamid"}"""),
            "data.files.push" to json("""{"path":"/sdcard/a","streamId":"$validStreamId","mode":"truncate"}"""),
            "data.files.push" to json("""{"path":"/sdcard/a","streamId":"$validStreamId","mode":null}"""),
            "data.files.push" to json("""{"path":"/sdcard/a","streamId":"$validStreamId","parents":null}"""),

            // Apps
            "data.apps.list" to json("""{"includeSystem":null}"""),
            "data.apps.list" to json("""{"query":""}"""),
            "data.apps.list" to json("""{"limit":501}"""),
            "data.apps.list" to json("""{"offset":10001}"""),
            "data.apps.launch" to json("""{"packageName":"settings"}"""),
            "data.apps.launch" to json("""{"packageName":"1com.example.app"}"""),
            "data.apps.launch" to json("""{"packageName":"com.my-app.foo"}"""),
            "data.apps.launch" to json("""{"packageName":"com.example."}"""),
            "data.apps.launch" to json("""{"packageName":"com.${"a".repeat(253)}"}"""),
            "data.apps.launch" to json("""{"packageName":null}"""),
            "data.apps.install" to json("""{"streamId":"too_short"}"""),
            "data.apps.install" to json("""{"streamId":"$validStreamId","allowDowngrade":null}"""),
            "data.apps.install" to json("""{"streamId":"$validStreamId","grantRuntimePermissions":"yes"}"""),
            "data.apps.uninstall" to json("""{"packageName":"com.bad-pkg"}"""),
            "data.apps.uninstall" to json("""{"packageName":"com.example.app","keepData":null}"""),
            "data.apps.uninstall" to json("""{"packageName":"com.example.app","extra":1}"""),
        )

        for ((type, badParams) in invalidCases) {
            try {
                DataValidation.parse(type, badParams)
                fail("Expected IllegalArgumentException for $type with $badParams")
            } catch (_: IllegalArgumentException) {
            }
        }

        // Explicit NUL and lone-surrogate checks (built directly on JsonObject so Gson parser cannot replace surrogates)
        val nulObj = com.google.gson.JsonObject().apply { addProperty("text", "bad\u0000nul") }
        try {
            DataValidation.parse("data.clipboard.set", nulObj)
            fail("Expected NUL byte rejection")
        } catch (_: IllegalArgumentException) {
        }

        val loneHighObj = com.google.gson.JsonObject().apply { addProperty("path", "/sdcard/bad\uD800name") }
        try {
            DataValidation.parse("data.files.stat", loneHighObj)
            fail("Expected lone high surrogate rejection")
        } catch (_: IllegalArgumentException) {
        }

        val loneLowObj = com.google.gson.JsonObject().apply { addProperty("query", "bad\uDC00low") }
        try {
            DataValidation.parse("data.contacts.list", loneLowObj)
            fail("Expected lone low surrogate rejection")
        } catch (_: IllegalArgumentException) {
        }
    }
}
