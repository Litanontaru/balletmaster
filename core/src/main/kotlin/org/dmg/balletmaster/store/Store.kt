package org.dmg.balletmaster.store

/**
 * Portable key-value storage abstraction for Balletmaster.
 *
 * Guarantees required by Core:
 * - All write operations are strictly single-key atomic and linearizable (primary-only in replicated backends).
 * - [getField] reads a single field across a collection of keys as an atomic snapshot;
 *   for clustered backends (e.g., Redis Cluster), atomicity is required for keys sharing the same
 *   `{<operation>:<operationId>:<attempt>}` hash tag.
 * - Storage failures must be returned as [Result.failure] rather than thrown.
 */
interface Store {
    // --- Plain string KV (:input, config:*) ---

    /**
     * Retrieves the string value associated with [key], or `null` if the key does not exist.
     */
    fun get(key: String): Result<String?>

    /**
     * Unconditionally sets a string [value] under [key]. If [value] is `null`, removes [key].
     */
    fun set(key: String, value: String?): Result<Boolean>

    /**
     * Checks whether [key] exists in the store regardless of its entry type (string, long, or fields).
     */
    fun exists(key: String): Result<Boolean>

    /**
     * Atomically updates [key] to [newValue] (or removes it if [newValue] is `null`)
     * if and only if the current value matches [expected] (`null` expects the key to be absent).
     */
    fun compareAndSet(key: String, expected: String?, newValue: String?): Result<Boolean>

    // --- Long lease values (:timeout) ---

    /**
     * Retrieves the [Long] value associated with [key], or `null` if the key does not exist.
     */
    fun getLong(key: String): Result<Long?>

    /**
     * Atomically sets [key] to [value] if and only if [key] does not currently exist.
     */
    fun setIfAbsent(key: String, value: Long): Result<Boolean>

    /**
     * Atomically updates [key] to [newValue] if and only if [key] currently exists
     * with a [Long] value strictly less than [threshold].
     */
    fun setIfLessThan(key: String, threshold: Long, newValue: Long): Result<Boolean>

    /**
     * Atomically updates [key] to [newValue] (or removes it if [newValue] is `null`)
     * if and only if [key] currently exists with a [Long] value equal to [expected].
     */
    fun compareAndSet(key: String, expected: Long, newValue: Long?): Result<Boolean>

    // --- Structured field records (:output -> status + payload) ---

    /**
     * Atomically replaces all fields stored at [key] with [fields].
     * If [fields] is empty, removes [key].
     */
    fun setFields(key: String, fields: Map<String, String>): Result<Boolean>

    /**
     * Retrieves all fields stored at [key], or `null` if [key] does not exist.
     */
    fun getFields(key: String): Result<Map<String, String>?>

    /**
     * Atomically reads a single [field] across all [keys] as a consistent snapshot.
     * Each requested key is present in the returned map, mapped to `null` if the key
     * or the requested field does not exist.
     */
    fun getField(keys: Collection<String>, field: String): Result<Map<String, String?>>
}
