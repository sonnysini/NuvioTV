package com.nuvio.tv.core.forkapi

// Fork feature (sonnysini): pure read/write logic for the settings API (unit-tested).

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive

internal object ForkSettingsCodec {

    val TYPES = listOf("boolean", "int", "long", "float", "double", "string", "stringSet")

    private val SECRET = Regex(
        "(?i)(token|secret|password|passwd|api_?key|apikey|cookie|credential|jwt|bearer|pin_hash|pin$|private_?key)"
    )

    fun isSecret(key: String): Boolean = SECRET.containsMatchIn(key)

    fun typeOf(value: Any?): String = when (value) {
        is Boolean -> "boolean"
        is Int -> "int"
        is Long -> "long"
        is Float -> "float"
        is Double -> "double"
        is String -> "string"
        is Set<*> -> "stringSet"
        is ByteArray -> "bytes"
        null -> "null"
        else -> value.javaClass.simpleName
    }

    private fun mask(value: Any?): Any? = when (value) {
        is String -> if (value.isEmpty()) "" else "••••(${value.length})"
        is Set<*> -> "••••(${value.size} items)"
        null -> null
        else -> "••••"
    }

    /** key -> {type, value}; secrets masked unless [reveal]. Sorted by key. */
    fun render(entries: Map<String, Any?>, reveal: Boolean): Map<String, Map<String, Any?>> =
        entries.toSortedMap().mapValues { (key, value) ->
            val shown: Any? = when {
                !reveal && isSecret(key) -> mask(value)
                value is ByteArray -> "base64:" + java.util.Base64.getEncoder().encodeToString(value)
                value is Set<*> -> value.map { it.toString() }.sorted()
                else -> value
            }
            linkedMapOf("type" to typeOf(value), "value" to shown)
        }

    fun render(prefs: Preferences, reveal: Boolean): Map<String, Map<String, Any?>> =
        render(prefs.asMap().mapKeys { it.key.name }, reveal)

    class WriteError(message: String) : IllegalArgumentException(message)

    /** One requested write: target type plus the already-converted value. */
    data class Write(val key: String, val type: String, val value: Any)

    /**
     * Turns the JSON "set" object into typed writes.
     * Existing key: its current type wins (an explicit different type is refused, the app would crash
     * reading it). New key: needs {"type":..,"value":..}, except true/false (boolean), strings (string)
     * and string arrays (stringSet). Bare numbers on new keys are refused: int vs long is ambiguous.
     */
    fun plan(set: JsonObject, existingTypes: Map<String, String>): List<Write> =
        set.entrySet().map { (key, raw) ->
            if (key.isBlank()) throw WriteError("empty key")
            val explicit = (raw as? JsonObject)?.takeIf { it.has("value") }
            val requested = explicit?.get("type")?.takeIf { !it.isJsonNull }?.asString
            val element: JsonElement = explicit?.get("value") ?: raw
            val existing = existingTypes[key]
            if (requested != null && requested !in TYPES) throw WriteError("$key: unknown type '$requested' (${TYPES.joinToString()})")
            if (existing != null && requested != null && existing != requested) {
                throw WriteError("$key: is $existing, refusing to write $requested")
            }
            if (existing == "bytes") throw WriteError("$key: byte values are not writable")
            val type = existing ?: requested ?: inferNewType(key, element)
            Write(key, type, convert(key, type, element))
        }

    private fun inferNewType(key: String, element: JsonElement): String {
        if (element is JsonArray) return "stringSet"
        val p = element as? JsonPrimitive ?: throw WriteError("$key: unsupported value")
        return when {
            p.isBoolean -> "boolean"
            p.isString -> "string"
            else -> throw WriteError("$key: new key with a number needs {\"type\":\"int|long|float|double\",\"value\":..}")
        }
    }

    private fun convert(key: String, type: String, element: JsonElement): Any {
        fun prim(): JsonPrimitive = element as? JsonPrimitive ?: throw WriteError("$key: $type expected")
        return try {
            when (type) {
                "boolean" -> prim().let {
                    if (it.isBoolean) it.asBoolean
                    else when (it.asString.lowercase()) { "true", "1" -> true; "false", "0" -> false; else -> throw WriteError("$key: boolean expected") }
                }
                "int" -> prim().asString.toBigDecimal().intValueExact()
                "long" -> prim().asString.toBigDecimal().longValueExact()
                "float" -> prim().asString.toFloat()
                "double" -> prim().asString.toDouble()
                "string" -> if (element is JsonPrimitive) element.asString else element.toString()
                "stringSet" -> (element as? JsonArray ?: throw WriteError("$key: array expected"))
                    .map { it.asString }.toSet()
                else -> throw WriteError("$key: unknown type $type")
            }
        } catch (e: WriteError) {
            throw e
        } catch (e: Exception) {
            throw WriteError("$key: not a valid $type (${e.message})")
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun apply(prefs: MutablePreferences, writes: List<Write>, remove: Collection<String>) {
        val byName = prefs.asMap().keys.associateBy { it.name }
        remove.forEach { name -> byName[name]?.let { prefs.remove(it) } }
        writes.forEach { w ->
            when (w.type) {
                "boolean" -> prefs[booleanPreferencesKey(w.key)] = w.value as Boolean
                "int" -> prefs[intPreferencesKey(w.key)] = w.value as Int
                "long" -> prefs[longPreferencesKey(w.key)] = w.value as Long
                "float" -> prefs[floatPreferencesKey(w.key)] = w.value as Float
                "double" -> prefs[doublePreferencesKey(w.key)] = w.value as Double
                "string" -> prefs[stringPreferencesKey(w.key)] = w.value as String
                "stringSet" -> prefs[stringSetPreferencesKey(w.key)] = w.value as Set<String>
            }
        }
    }

    fun parseRemove(body: JsonObject): List<String> =
        (body.get("remove") as? JsonArray)?.map { it.asString }.orEmpty()

    fun parseSet(body: JsonObject): JsonObject = body.getAsJsonObject("set") ?: JsonObject()
}
