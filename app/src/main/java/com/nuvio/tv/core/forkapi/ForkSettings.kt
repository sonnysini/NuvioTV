package com.nuvio.tv.core.forkapi

// Fork feature (sonnysini): every app setting through the LAN API.
//
//   GET  /settings                      profiles + every settings store (profile-scoped and device)
//   GET  /settings/<store>?profile=N    all keys {type,value}; secrets masked unless &reveal=1
//   POST /settings/<store>?profile=N    {"set":{"key":value | {"type":"int","value":5}}, "remove":["key"]}
//   GET  /prefs, /prefs/<name>, POST /prefs/<name>   same for the app's SharedPreferences files
//
// Profile stores go through the app's own ProfileDataStoreFactory instances, so screens update live
// and the profile-settings sync pushes the change to the account like a change made on the TV.

import android.content.Context
import android.content.SharedPreferences
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.torrent.torrentDataStore
import com.nuvio.tv.data.local.DeviceLocalPlayerPreferences
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.debugDataStore
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface ForkSettingsEntryPoint {
    fun profileDataStoreFactory(): ProfileDataStoreFactory
    fun profileManager(): ProfileManager
    fun deviceLocalPlayerPreferences(): DeviceLocalPlayerPreferences
}

internal class ForkSettings(private val context: Context) {

    private val deps by lazy {
        EntryPointAccessors.fromApplication(context, ForkSettingsEntryPoint::class.java)
    }

    /** Stores created outside the factory: reachable only through their own instance. */
    private val deviceStores: Map<String, () -> DataStore<Preferences>> = mapOf(
        "torrent_settings" to { context.torrentDataStore },
        "debug_settings" to { context.debugDataStore },
        "device_local_player_prefs" to { deps.deviceLocalPlayerPreferences().store }
    )

    /** Standalone stores not exposed (profile list, locks, onboarding, sessions): never open a 2nd instance. */
    private val hiddenStores = setOf(
        "app_onboarding", "auth_session_notice_store", "profile_lock_state", "profile_settings",
        "sentry_settings", "tv_channel_prefs", "member_access"
    )

    private val nameOk = Regex("^[a-z0-9_]+$")
    private val profileSuffix = Regex("^(.+)_p(\\d+)$")

    private fun datastoreDir() = File(context.filesDir, "datastore")

    private fun <T> io(block: suspend () -> T): T = runBlocking(Dispatchers.IO) { withTimeout(8_000) { block() } }

    fun activeProfile(): Int = deps.profileManager().activeProfileId.value

    private fun profileIds(): List<Int> = deps.profileManager().profiles.value.map { it.id }.ifEmpty { listOf(1) }

    /** feature name -> profile ids that have a file for it. */
    private fun profileFeatures(): Map<String, Set<Int>> {
        val out = sortedMapOf<String, MutableSet<Int>>()
        datastoreDir().listFiles()?.forEach { f ->
            if (!f.name.endsWith(".preferences_pb")) return@forEach
            val base = f.name.removeSuffix(".preferences_pb")
            val m = profileSuffix.matchEntire(base)
            val (feature, pid) = if (m != null) m.groupValues[1] to m.groupValues[2].toInt() else base to 1
            if (feature in hiddenStores || feature in deviceStores) return@forEach
            out.getOrPut(feature) { sortedSetOf() }.add(pid)
        }
        return out
    }

    fun index(): Map<String, Any?> {
        val pm = deps.profileManager()
        return linkedMapOf(
            "activeProfile" to activeProfile(),
            "profiles" to pm.profiles.value.map { mapOf("id" to it.id, "name" to it.name) },
            "profileStores" to profileFeatures().map { (name, ids) -> mapOf("name" to name, "profiles" to ids) },
            "deviceStores" to deviceStores.keys.sorted(),
            "sharedPrefs" to sharedPrefNames(),
            "usage" to listOf(
                "GET  /settings/<store>?profile=N&reveal=1",
                "POST /settings/<store>?profile=N  {\"set\":{\"key\":value|{\"type\":\"int\",\"value\":5}},\"remove\":[\"key\"]}",
                "GET|POST /prefs/<name>  (SharedPreferences, same body)"
            )
        )
    }

    private fun resolve(name: String, profileParam: String?): Pair<DataStore<Preferences>, Int?> {
        if (!nameOk.matches(name) || name in hiddenStores) throw ForkSettingsCodec.WriteError("unknown store '$name'")
        deviceStores[name]?.let { return it() to null }
        val pid = profileParam?.toIntOrNull() ?: activeProfile()
        if (pid !in profileIds()) throw ForkSettingsCodec.WriteError("unknown profile $pid (have ${profileIds()})")
        if (name !in profileFeatures()) throw ForkSettingsCodec.WriteError("unknown store '$name' (see GET /settings)")
        return deps.profileDataStoreFactory().get(pid, name) to pid
    }

    fun read(name: String, profileParam: String?, reveal: Boolean): Map<String, Any?> {
        val (store, pid) = resolve(name, profileParam)
        val prefs = io { store.data.first() }
        return linkedMapOf(
            "store" to name,
            "profile" to (pid ?: "device"),
            "values" to ForkSettingsCodec.render(prefs, reveal)
        )
    }

    fun write(name: String, profileParam: String?, bodyText: String): Map<String, Any?> {
        val body = parseBody(bodyText)
        val (store, pid) = resolve(name, profileParam)
        val remove = ForkSettingsCodec.parseRemove(body)
        val before = io { store.data.first() }
        val existing = before.asMap().entries.associate { it.key.name to ForkSettingsCodec.typeOf(it.value) }
        val writes = ForkSettingsCodec.plan(ForkSettingsCodec.parseSet(body), existing)
        if (writes.isEmpty() && remove.isEmpty()) throw ForkSettingsCodec.WriteError("nothing to do: send {\"set\":{..}} and/or {\"remove\":[..]}")
        val after = io { store.edit { ForkSettingsCodec.apply(it, writes, remove) } }
        android.util.Log.i("ForkApi", "settings $name p=${pid ?: "device"} set=${writes.map { it.key }} remove=$remove")
        val beforeMap = before.asMap().mapKeys { it.key.name }
        val afterMap = after.asMap().mapKeys { it.key.name }
        val touched = writes.map { it.key } + remove
        return linkedMapOf(
            "store" to name,
            "profile" to (pid ?: "device"),
            "before" to ForkSettingsCodec.render(beforeMap.filterKeys { it in touched }, false),
            "after" to ForkSettingsCodec.render(afterMap.filterKeys { it in touched }, false)
        )
    }

    // ---- SharedPreferences ----

    private fun sharedPrefNames(): List<String> =
        File(context.applicationInfo.dataDir, "shared_prefs").listFiles()
            ?.filter { it.name.endsWith(".xml") }
            ?.map { it.name.removeSuffix(".xml") }
            ?.sorted().orEmpty()

    private fun sp(name: String): SharedPreferences {
        if (name !in sharedPrefNames()) throw ForkSettingsCodec.WriteError("unknown prefs '$name' (see GET /prefs)")
        return context.getSharedPreferences(name, Context.MODE_PRIVATE)
    }

    fun prefsIndex(): Map<String, Any?> = mapOf("sharedPrefs" to sharedPrefNames())

    fun readPrefs(name: String, reveal: Boolean): Map<String, Any?> =
        linkedMapOf("prefs" to name, "values" to ForkSettingsCodec.render(sp(name).all, reveal))

    @Suppress("UNCHECKED_CAST")
    fun writePrefs(name: String, bodyText: String): Map<String, Any?> {
        val body = parseBody(bodyText)
        val p = sp(name)
        val before = p.all.toMap()
        val remove = ForkSettingsCodec.parseRemove(body)
        val writes = ForkSettingsCodec.plan(ForkSettingsCodec.parseSet(body), before.mapValues { ForkSettingsCodec.typeOf(it.value) })
        if (writes.isEmpty() && remove.isEmpty()) throw ForkSettingsCodec.WriteError("nothing to do")
        writes.firstOrNull { it.type == "double" }?.let { throw ForkSettingsCodec.WriteError("${it.key}: SharedPreferences has no double") }
        val e = p.edit()
        remove.forEach { e.remove(it) }
        writes.forEach { w ->
            when (w.type) {
                "boolean" -> e.putBoolean(w.key, w.value as Boolean)
                "int" -> e.putInt(w.key, w.value as Int)
                "long" -> e.putLong(w.key, w.value as Long)
                "float" -> e.putFloat(w.key, w.value as Float)
                "string" -> e.putString(w.key, w.value as String)
                "stringSet" -> e.putStringSet(w.key, w.value as Set<String>)
            }
        }
        e.commit()
        android.util.Log.i("ForkApi", "prefs $name set=${writes.map { it.key }} remove=$remove")
        val touched = writes.map { it.key } + remove
        return linkedMapOf(
            "prefs" to name,
            "before" to ForkSettingsCodec.render(before.filterKeys { it in touched }, false),
            "after" to ForkSettingsCodec.render(p.all.filterKeys { it in touched }, false),
            "note" to "SharedPreferences: some values are read only at app start"
        )
    }

    private fun parseBody(text: String): JsonObject = runCatching { JsonParser.parseString(text).asJsonObject }
        .getOrElse { throw ForkSettingsCodec.WriteError("body must be a JSON object") }
}
