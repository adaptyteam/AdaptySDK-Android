@file:OptIn(InternalAdaptyApi::class)

package com.adapty.ui.internal.store

import com.adapty.internal.utils.InternalAdaptyApi
import com.adapty.ui.AdaptyUI
import com.adapty.ui.internal.script.JsLiteralWriter
import com.adapty.ui.internal.utils.LOG_PREFIX
import com.adapty.ui.internal.utils.LOG_PREFIX_ERROR
import com.adapty.ui.internal.utils.log
import com.adapty.utils.AdaptyLogLevel.Companion.ERROR
import com.adapty.utils.AdaptyLogLevel.Companion.VERBOSE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import java.util.UUID

internal fun sendProfileDidChange(
    config: AdaptyUI.FlowConfiguration,
    scope: CoroutineScope,
    id: String = UUID.randomUUID().toString(),
) {
    val name = "profileDidChange"
    val stateHandlers = config.runtimeState.stateHandlers
    if (stateHandlers?.runningStateOf(config) == null) {
        log(VERBOSE) { "$LOG_PREFIX $name $id not sent: the flow's JS state is not running" }
        return
    }
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        config.runtimeState.appMessageOrder.withLock {
            try {
                yield()
                val stateHandler = stateHandlers.awaitRunningStateOf(config) ?: run {
                    log(VERBOSE) { "$LOG_PREFIX $name $id dropped: the flow's JS state is no longer running" }
                    return@withLock
                }
                stateHandler.updateVirtualCurrencies(config.runtimeState.profileCache.virtualCurrencies.value)
                val event = Effect.SendSDKEvent.ProfileDidChange(id)
                stateHandler.sendSDKEvent(JsLiteralWriter.writeEvent(event.jsEventFields()))
                log(VERBOSE) { "$LOG_PREFIX $name $id sent" }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                log(ERROR) { "$LOG_PREFIX_ERROR $name $id failed: ${e.localizedMessage}" }
            }
        }
    }
}
