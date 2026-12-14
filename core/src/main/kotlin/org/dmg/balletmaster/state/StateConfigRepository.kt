package org.dmg.balletmaster.state

import com.fasterxml.jackson.core.type.TypeReference
import org.dmg.balletmaster.StepId
import org.dmg.balletmaster.logging.StateLog
import org.dmg.balletmaster.logging.logStoreError
import org.dmg.balletmaster.store.Store
import org.dmg.balletmaster.store.escapeKeySegment
import org.dmg.balletmaster.util.plus

private val VERSIONS_TYPE = object : TypeReference<List<String>>() {}

interface StateConfigRepository {
    fun <S : StepId, STATE : Any> save(config: StateConfig<S, STATE>): Result<Boolean>

    fun <S : StepId, STATE : Any> get(
        operationName: String,
        version: String,
        stepClass: Class<S>,
        stateClass: Class<STATE>
    ): Result<StateConfig<S, STATE>?>

    fun getVersions(operationName: String): Result<List<String>>

    fun <S : StepId, STATE : Any> getLatest(
        operationName: String,
        versionPrefix: String = "",
        stepClass: Class<S>,
        stateClass: Class<STATE>
    ): Result<StateConfig<S, STATE>?> =
        getVersions(operationName) + { versions ->
            versions
                .filter { it.startsWith(versionPrefix) }
                .maxWithOrNull(VersionComparator)
                ?.let { get(operationName, it, stepClass, stateClass) }
                ?: Result.success(null)
        }
}

class StoreStateConfigRepository(
    private val store: Store,
    private val serializer: StateConfigSerializer = StateConfigSerializer()
) : StateConfigRepository {

    override fun <S : StepId, STATE : Any> save(config: StateConfig<S, STATE>): Result<Boolean> =
        (saveEntry(
            key = configKey(config.operationName, config.version),
            json = serializer.serialize(config),
            operationName = config.operationName,
            storeOp = "state_config_save"
        ) + { saved ->
            if (saved) registerVersion(config) else Result.success(false)
        }).onSuccess { saved ->
            if (saved) StateLog.configSaved(config.operationName, config.version, config.rules.size)
        }

    private fun registerVersion(config: StateConfig<*, *>): Result<Boolean> {
        val key = versionsKey(config.operationName)
        repeat(MAX_VERSION_CAS_ATTEMPTS) {
            val currentJson = store.get(key)
                .logStoreError(config.operationName, "state_versions_get", key)
                .getOrElse { return Result.failure(it) }
            val versions = currentJson?.let { serializer.mapper.readValue(it, VERSIONS_TYPE) } ?: emptyList()
            if (config.version in versions) {
                return Result.success(true)
            }
            val updatedJson = serializer.mapper.writeValueAsString(versions + config.version)
            val updated = store.compareAndSet(key, currentJson, updatedJson)
                .logStoreError(config.operationName, "state_versions_save", key)
                .getOrElse { return Result.failure(it) }
            if (updated) {
                return Result.success(true)
            }
        }
        return Result.failure(
            IllegalStateException(
                "Failed to register version '${config.version}' for operation='${config.operationName}' after $MAX_VERSION_CAS_ATTEMPTS CAS attempts"
            )
        )
    }

    private fun saveEntry(key: String, json: String, operationName: String, storeOp: String): Result<Boolean> =
        store.set(key, json).logStoreError(operationName, storeOp, key)

    override fun <S : StepId, STATE : Any> get(
        operationName: String,
        version: String,
        stepClass: Class<S>,
        stateClass: Class<STATE>
    ): Result<StateConfig<S, STATE>?> =
        configKey(operationName, version).let { key ->
            store.get(key)
                .logStoreError(operationName, "state_config_get", key)
                .map { json -> json?.let { serializer.deserialize(it, stepClass, stateClass) } }
        }

    override fun getVersions(operationName: String): Result<List<String>> =
        versionsKey(operationName).let { key ->
            store.get(key)
                .logStoreError(operationName, "state_versions_get", key)
                .map { json -> json?.let { serializer.mapper.readValue(it, VERSIONS_TYPE) } ?: emptyList() }
        }

    private fun configKey(operationName: String, version: String) =
        "config:data:${escapeKeySegment(operationName)}:${escapeKeySegment(version)}"

    private fun versionsKey(operationName: String) =
        "config:versions:${escapeKeySegment(operationName)}"

    private companion object {
        const val MAX_VERSION_CAS_ATTEMPTS = 32
    }
}

inline fun <reified S : StepId, reified STATE : Any> StateConfigRepository.get(
    operationName: String,
    version: String
): Result<StateConfig<S, STATE>?> = get(operationName, version, S::class.java, STATE::class.java)

inline fun <reified S : StepId, reified STATE : Any> StateConfigRepository.getLatest(
    operationName: String,
    versionPrefix: String = ""
): Result<StateConfig<S, STATE>?> = getLatest(operationName, versionPrefix, S::class.java, STATE::class.java)
