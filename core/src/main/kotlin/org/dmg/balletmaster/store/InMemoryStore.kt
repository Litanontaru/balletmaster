package org.dmg.balletmaster.store

import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

class InMemoryStore : Store {
    private sealed interface Entry {
        data class Text(val value: String) : Entry
        data class Number(val value: Long) : Entry
        data class Fields(val values: Map<String, String>) : Entry
    }

    private val lock = ReentrantReadWriteLock()
    private val map = HashMap<String, Entry>()

    override fun get(key: String): Result<String?> = lock.read {
        when (val entry = map[key]) {
            null -> Result.success(null)
            is Entry.Text -> Result.success(entry.value)
            else -> wrongType(key, "String", entry)
        }
    }

    override fun set(key: String, value: String?): Result<Boolean> = lock.write {
        if (value == null) map.remove(key) else map[key] = Entry.Text(value)
        Result.success(true)
    }

    override fun exists(key: String): Result<Boolean> = lock.read {
        Result.success(map.containsKey(key))
    }

    override fun compareAndSet(key: String, expected: String?, newValue: String?): Result<Boolean> = lock.write {
        val current = map[key]
        val matches = when {
            expected == null -> current == null
            current is Entry.Text -> current.value == expected
            current == null -> false
            else -> return wrongType(key, "String", current)
        }
        if (matches) {
            if (newValue == null) map.remove(key) else map[key] = Entry.Text(newValue)
        }
        Result.success(matches)
    }

    override fun getLong(key: String): Result<Long?> = lock.read {
        when (val entry = map[key]) {
            null -> Result.success(null)
            is Entry.Number -> Result.success(entry.value)
            else -> wrongType(key, "Long", entry)
        }
    }

    override fun setIfAbsent(key: String, value: Long): Result<Boolean> = lock.write {
        if (map.containsKey(key)) {
            Result.success(false)
        } else {
            map[key] = Entry.Number(value)
            Result.success(true)
        }
    }

    override fun setIfLessThan(key: String, threshold: Long, newValue: Long): Result<Boolean> = lock.write {
        when (val current = map[key]) {
            null -> Result.success(false)
            is Entry.Number -> {
                if (current.value < threshold) {
                    map[key] = Entry.Number(newValue)
                    Result.success(true)
                } else {
                    Result.success(false)
                }
            }
            else -> wrongType(key, "Long", current)
        }
    }

    override fun compareAndSet(key: String, expected: Long, newValue: Long?): Result<Boolean> = lock.write {
        when (val current = map[key]) {
            null -> Result.success(false)
            is Entry.Number -> {
                val matches = current.value == expected
                if (matches) {
                    if (newValue == null) map.remove(key) else map[key] = Entry.Number(newValue)
                }
                Result.success(matches)
            }
            else -> wrongType(key, "Long", current)
        }
    }

    override fun setFields(key: String, fields: Map<String, String>): Result<Boolean> = lock.write {
        if (fields.isEmpty()) {
            map.remove(key)
        } else {
            map[key] = Entry.Fields(LinkedHashMap(fields))
        }
        Result.success(true)
    }

    override fun getFields(key: String): Result<Map<String, String>?> = lock.read {
        when (val entry = map[key]) {
            null -> Result.success(null)
            is Entry.Fields -> Result.success(LinkedHashMap(entry.values))
            else -> wrongType(key, "Fields", entry)
        }
    }

    override fun getField(keys: Collection<String>, field: String): Result<Map<String, String?>> {
        if (keys.isEmpty()) return Result.success(emptyMap())
        return lock.read {
            val result = LinkedHashMap<String, String?>(keys.size)
            for (key in keys) {
                when (val entry = map[key]) {
                    null -> result[key] = null
                    is Entry.Fields -> result[key] = entry.values[field]
                    else -> return wrongType(key, "Fields", entry)
                }
            }
            Result.success(result)
        }
    }

    private fun wrongType(key: String, expected: String, actual: Entry): Result<Nothing> =
        Result.failure(
            IllegalStateException("WRONGTYPE for key='$key': expected $expected, actual=${actual.javaClass.simpleName}")
        )
}
