package org.dmg.balletmaster

import org.dmg.balletmaster.context.CallContextManager
import org.dmg.balletmaster.context.ContextImpl
import org.dmg.balletmaster.context.ExecutionState
import org.dmg.balletmaster.context.LockWaitPolicy
import org.dmg.balletmaster.context.StepLock
import org.dmg.balletmaster.context.StepStorage
import org.dmg.balletmaster.context.SystemTimeSource
import org.dmg.balletmaster.context.TimeSource
import org.dmg.balletmaster.logging.ExecutionLog
import org.dmg.balletmaster.state.StateConfig
import org.dmg.balletmaster.state.StateConfigBuilder
import org.dmg.balletmaster.state.StateConfigRepository
import org.dmg.balletmaster.state.StoreStateConfigRepository
import org.dmg.balletmaster.state.processStates
import org.dmg.balletmaster.store.JacksonPayloadCodec
import org.dmg.balletmaster.store.PayloadCodec
import org.dmg.balletmaster.store.Store

class BalletMaster(
    private val store: Store,
    private val callContextManager: CallContextManager,
    private val stateConfigRepository: StateConfigRepository = StoreStateConfigRepository(store),
    private val timeSource: TimeSource = SystemTimeSource,
    private val lockWaitPolicy: LockWaitPolicy = LockWaitPolicy.DEFAULT,
    private val payloadCodec: PayloadCodec = JacksonPayloadCodec()
) {
    fun start(): Step<Unit> {
        val state = ExecutionState(callContextManager::get)
        val log = ExecutionLog(state)
        val storage = StepStorage(store, state, log, payloadCodec)
        val lock = StepLock(store, state, log, timeSource, lockWaitPolicy)
        val context = ContextImpl(state, log, storage, lock, callContextManager::off, callContextManager::setSuffix, timeSource)
        return Step(context, log)
    }

    fun <S : StepId, STATE : Any> defineStates(
        operationName: String,
        version: String,
        init: StateConfigBuilder<S, STATE>.() -> Unit
    ): StateConfig<S, STATE> =
        processStates(operationName, version, init).also {
            check(stateConfigRepository.save(it).getOrThrow()) {
                "Failed to save StateConfig for operation='$operationName', version='$version'"
            }
        }
}
