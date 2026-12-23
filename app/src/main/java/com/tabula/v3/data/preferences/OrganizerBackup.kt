package com.tabula.v3.data.preferences

import android.content.SharedPreferences
import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import java.io.InputStream
import java.io.StringWriter
import java.security.MessageDigest
import java.util.UUID

internal class BackupField(val default: Any, val parse: (String) -> Any)
internal fun backupSwitch(default: Boolean) = BackupField(default) { it.toBooleanStrict() }
internal fun backupInt(default: Int, range: IntRange) =
    BackupField(default) { it.toInt().also { n -> require(n in range) } }
internal fun backupFloat(default: Float, range: ClosedFloatingPointRange<Float>) =
    BackupField(default) { it.toFloat().also { n -> require(n in range) } }
internal inline fun <reified E : Enum<E>> backupChoice(default: E, exclude: E? = null) =
    BackupField(default.name) { value -> value.also { require(enumValueOf<E>(it) != exclude) } }

internal class OrganizerBackupStore(
    private val prefs: SharedPreferences,
    private val reviewed: String,
    private val pinned: String,
    private val retained: String,
    private val fields: Map<String, BackupField>,
) {
    fun snapshot(): OrganizerBackup {
        val values = prefs.all
        val settings = fields.mapValues { (key, field) ->
            val value = values[key] ?: field.default
            // Includes legacy themes that are no longer a selectable choice.
            runCatching { field.parse(value.toString()) }.getOrDefault(field.default).toString()
        }
        return OrganizerBackup(settings, prefs.getLong(reviewed, 0L))
    }

    private fun validate(file: OrganizerBackup): Map<String, Any> {
        require(file.settings.keys == fields.keys)
        require(file.reviewed in 0..1_000_000_000_000L)
        return fields.mapValues { (key, field) ->
            val value = file.settings.getValue(key)
            field.parse(value).also { require(it.toString() == value) }
        }
    }

    fun read(input: InputStream): OrganizerBackup = OrganizerBackup.read(input).also { validate(it) }

    // Only the local matcher supplies names and IDs. Neither is a field in the file.
    fun restore(
        file: OrganizerBackup,
        pins: Set<String>,
        kept: Set<String>,
        commit: (SharedPreferences.Editor) -> Boolean = { it.commit() }
    ) = synchronized(OrganizerBackupStore::class.java) {
        val changes = validate(file).toMutableMap()
        val before = prefs.all
        changes[reviewed] = maxOf(file.reviewed, prefs.getLong(reviewed, 0L))
        if (pins.isNotEmpty()) changes[pinned] = prefs.getStringSet(pinned, null).orEmpty() + pins
        if (kept.isNotEmpty()) changes[retained] = prefs.getStringSet(retained, null).orEmpty() + kept

        fun write(values: Map<String, *>) = prefs.edit().apply {
            for (key in changes.keys) {
                when (val value = values[key]) {
                    null -> remove(key)
                    is String -> putString(key, value)
                    is Boolean -> putBoolean(key, value)
                    is Int -> putInt(key, value)
                    is Float -> putFloat(key, value)
                    is Long -> putLong(key, value)
                    is Set<*> -> putStringSet(key, value.map { it as String }.toSet())
                    else -> error("Unsupported preference")
                }
            }
        }
        try {
            check(commit(write(changes)))
        } catch (error: Exception) {
            // A failed disk commit can already have replaced the in-memory map.
            if (!runCatching { write(before).commit() }.getOrDefault(false)) throw BackupRollbackFailure()
            throw error
        }
    }
}

internal class BackupRollbackFailure : Exception()

internal fun backupDigest(salt: String): MessageDigest =
    MessageDigest.getInstance("SHA-256").apply { update(salt.toByteArray()) }

internal fun ByteArray.backupHex(): String = buildString {
    val digits = "0123456789abcdef"
    for (b in this@backupHex) {
        append(digits[(b.toInt() ushr 4) and 15])
        append(digits[b.toInt() and 15])
    }
}

internal data class OrganizerBackup(
    val settings: Map<String, String>,
    val reviewed: Long,
    val salt: String = UUID.randomUUID().toString(),
    val pins: Set<String> = emptySet(),
    val kept: Set<String> = emptySet(),
) {
    fun albumHash(name: String) = backupDigest(salt).digest(name.toByteArray()).backupHex()

    private fun json(checksum: String?): String {
        val output = StringWriter()
        JsonWriter(output).use { writer ->
            writer.beginObject()
            writer.name("format").value(FORMAT)
            writer.name("salt").value(salt)
            writer.name("reviewed").value(reviewed.toString())
            writer.name("settings").beginObject()
            settings.toSortedMap().forEach { (key, value) -> writer.name(key).value(value) }
            writer.endObject()
            fun list(key: String, hashes: Set<String>) {
                writer.name(key).beginArray()
                hashes.sorted().forEach { writer.value(it) }
                writer.endArray()
            }
            list("pins", pins)
            list("kept", kept)
            if (checksum != null) writer.name("sha256").value(checksum)
            writer.endObject()
        }
        return output.toString()
    }

    private fun checksum() = backupDigest("").digest(json(null).toByteArray()).backupHex()

    fun encode(): ByteArray {
        require(pins.size + kept.size <= MAX_ROWS)
        return json(checksum()).toByteArray().also { require(it.size <= MAX_BYTES) }
    }

    companion object {
        const val MAX_ROWS = 10_000
        private const val MAX_BYTES = 1_048_576
        private const val FORMAT = "tabula-organizer/1"
        private val pinPattern = Regex("[a-f0-9]{64}")
        private val keptPattern = Regex("[1-9][0-9]{0,17}:[a-f0-9]{64}")

        // Fixed, shallow grammar. Never recursively parse arbitrary objects from a provider.
        fun read(input: InputStream): OrganizerBackup {
            val bytes = ByteArray(MAX_BYTES + 1)
            var count = 0
            while (true) {
                val n = input.read(bytes, count, bytes.size - count)
                if (n < 0) break
                require(n > 0)
                count += n
                require(count <= MAX_BYTES)
            }
            return JsonReader(bytes.decodeToString(0, count, throwOnInvalidSequence = true).reader()).use { r ->
                fun key(name: String) = require(r.nextName() == name)
                fun string(): String {
                    require(r.peek() == JsonToken.STRING)
                    return r.nextString().also { require(it.length <= 100) }
                }
                fun list(pattern: Regex): Set<String> = buildSet {
                    r.beginArray()
                    while (r.hasNext()) {
                        val hash = string()
                        require(size < MAX_ROWS && hash.matches(pattern) && add(hash))
                    }
                    r.endArray()
                }
                r.beginObject()
                key("format")
                require(string() == FORMAT)
                key("salt")
                val salt = string()
                require(UUID.fromString(salt).toString() == salt)
                key("reviewed")
                val countText = string()
                val reviewed = countText.toLong()
                require(reviewed.toString() == countText)
                key("settings")
                r.beginObject()
                val settings = buildMap<String, String> {
                    while (r.hasNext()) {
                        val name = r.nextName()
                        require(name.length <= 80 && size < 64 && put(name, string()) == null)
                    }
                }
                r.endObject()
                key("pins")
                val pins = list(pinPattern)
                key("kept")
                val kept = list(keptPattern)
                require(pins.size + kept.size <= MAX_ROWS)
                val file = OrganizerBackup(settings, reviewed, salt, pins, kept)
                key("sha256")
                require(string() == file.checksum())
                r.endObject()
                require(r.peek() == JsonToken.END_DOCUMENT)
                file
            }
        }
    }
}
