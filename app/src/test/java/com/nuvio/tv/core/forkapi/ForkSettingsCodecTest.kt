package com.nuvio.tv.core.forkapi

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForkSettingsCodecTest {

    private fun obj(s: String) = JsonParser.parseString(s).asJsonObject

    @Test
    fun existingKeyKeepsItsType() {
        val w = ForkSettingsCodec.plan(obj("""{"buffer":5,"big":7,"on":"true"}"""),
            mapOf("buffer" to "int", "big" to "long", "on" to "boolean"))
        assertEquals(ForkSettingsCodec.Write("buffer", "int", 5), w[0])
        assertEquals(ForkSettingsCodec.Write("big", "long", 7L), w[1])
        assertEquals(ForkSettingsCodec.Write("on", "boolean", true), w[2])
    }

    @Test(expected = ForkSettingsCodec.WriteError::class)
    fun refusesTypeChangeOfExistingKey() {
        ForkSettingsCodec.plan(obj("""{"buffer":{"type":"long","value":5}}"""), mapOf("buffer" to "int"))
    }

    @Test(expected = ForkSettingsCodec.WriteError::class)
    fun newKeyBareNumberNeedsType() {
        ForkSettingsCodec.plan(obj("""{"fresh":5}"""), emptyMap())
    }

    @Test
    fun newKeyInference() {
        val w = ForkSettingsCodec.plan(obj("""{"a":true,"b":"x","c":["p","q"],"d":{"type":"float","value":1.5}}"""), emptyMap())
        assertEquals(listOf("boolean", "string", "stringSet", "float"), w.map { it.type })
        assertEquals(setOf("p", "q"), w[2].value)
        assertEquals(1.5f, w[3].value)
    }

    @Test(expected = ForkSettingsCodec.WriteError::class)
    fun intOverflowRefused() {
        ForkSettingsCodec.plan(obj("""{"n":3000000000}"""), mapOf("n" to "int"))
    }

    @Test
    fun applySetsAndRemoves() {
        val prefs = mutablePreferencesOf(
            intPreferencesKey("n") to 1,
            stringPreferencesKey("gone") to "x"
        )
        val writes = ForkSettingsCodec.plan(obj("""{"n":9,"s":["a"],"b":false}"""), mapOf("n" to "int"))
        ForkSettingsCodec.apply(prefs, writes, listOf("gone", "missing"))
        assertEquals(9, prefs[intPreferencesKey("n")])
        assertEquals(setOf("a"), prefs[stringSetPreferencesKey("s")])
        assertEquals(false, prefs[booleanPreferencesKey("b")])
        assertNull(prefs[stringPreferencesKey("gone")])
    }

    @Test
    fun rendersWithSecretsMasked() {
        val prefs = mutablePreferencesOf(
            stringPreferencesKey("torbox_api_key") to "abcdef",
            longPreferencesKey("buffer_ms") to 3000L
        )
        val masked = ForkSettingsCodec.render(prefs, reveal = false)
        assertEquals("••••(6)", masked["torbox_api_key"]!!["value"])
        assertEquals(3000L, masked["buffer_ms"]!!["value"])
        assertEquals("long", masked["buffer_ms"]!!["type"])
        assertEquals("abcdef", ForkSettingsCodec.render(prefs, reveal = true)["torbox_api_key"]!!["value"])
        assertTrue(ForkSettingsCodec.isSecret("trakt_access_token"))
        assertFalse(ForkSettingsCodec.isSecret("player_preference"))
    }
}
