@file:OptIn(InternalAdaptyApi::class)

package com.adapty.ui.internal.store

import com.adapty.internal.utils.InternalAdaptyApi
import com.adapty.ui.AdaptyUI
import com.adapty.ui.internal.script.FlowStateHandlers
import com.adapty.ui.internal.script.JsLiteralWriter
import com.adapty.ui.internal.script.StateHandler
import com.adapty.ui.internal.utils.LOG_PREFIX
import com.adapty.ui.internal.utils.LOG_PREFIX_ERROR
import com.adapty.ui.internal.utils.log
import com.adapty.utils.AdaptyLogLevel.Companion.ERROR
import com.adapty.utils.AdaptyLogLevel.Companion.VERBOSE
import com.adapty.utils.AdaptyLogLevel.Companion.WARN
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import java.util.UUID

private val appMessageScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

internal const val MAX_HELD_APP_MESSAGES = 16

internal class AppMessageToSend(
    val id: String,
    val payload: Map<String, Any?>,
    val generation: Int,
)

internal fun sendApplicationMessage(
    config: AdaptyUI.FlowConfiguration,
    stateHandlers: FlowStateHandlers?,
    payload: Map<String, Any?>,
    id: String = UUID.randomUUID().toString(),
    scope: CoroutineScope = appMessageScope,
) {
    val message = AppMessageToSend(id, payload, config.runtimeState.reuseGeneration.get())
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        config.runtimeState.appMessageOrder.withLock {
            yield()
            deliver(config, stateHandlers, message)
        }
    }
}

internal fun deliverHeldAppMessages(
    config: AdaptyUI.FlowConfiguration,
    stateHandlers: FlowStateHandlers,
    scope: CoroutineScope = appMessageScope,
) {
    scope.launch {
        config.runtimeState.appMessageOrder.withLock {
            if (config.runtimeState.heldAppMessages.isNotEmpty()) deliver(config, stateHandlers, null)
        }
    }
}

private suspend fun deliver(
    config: AdaptyUI.FlowConfiguration,
    stateHandlers: FlowStateHandlers?,
    message: AppMessageToSend?,
) {
    val held = config.runtimeState.heldAppMessages
    val stateHandler = try {
        stateHandlers?.awaitRunningStateOf(config)
    } catch (e: Throwable) {
        if (e is CancellationException) throw e
        log(ERROR) { "$LOG_PREFIX_ERROR applicationMsg: the flow's JS state lookup failed: ${e.localizedMessage}" }
        null
    }
    val generation = config.runtimeState.reuseGeneration.get()
    held.removeAll { stale ->
        (stale.generation != generation).also { if (it) logDroppedByReuse(stale) }
    }
    if (message != null && message.generation != generation) {
        logDroppedByReuse(message)
        return
    }
    if (stateHandler == null) {
        message ?: return
        if (held.size >= MAX_HELD_APP_MESSAGES) {
            val dropped = held.removeFirst()
            log(WARN) { "$LOG_PREFIX applicationMsg ${dropped.id} dropped: more than $MAX_HELD_APP_MESSAGES messages wait for the flow's script to start" }
        }
        held.addLast(message)
        log(VERBOSE) { "$LOG_PREFIX applicationMsg ${message.id} held: the flow's script isn't running (not presented yet, or released)" }
        return
    }
    val toSend = held.toList() + listOfNotNull(message)
    held.clear()
    toSend.forEach { send(stateHandler, it) }
}

private suspend fun send(stateHandler: StateHandler, message: AppMessageToSend) {
    try {
        val event = Effect.SendSDKEvent.AppMessage(message.id, message.payload, Effect.SendSDKEvent.AppMessage.Source.Application)
        stateHandler.sendSDKEvent(JsLiteralWriter.writeEvent(event.jsEventFields()))
        log(VERBOSE) { "$LOG_PREFIX applicationMsg ${message.id} sent" }
    } catch (e: Throwable) {
        if (e is CancellationException) throw e
        log(ERROR) { "$LOG_PREFIX_ERROR applicationMsg ${message.id} failed: ${e.localizedMessage}" }
    }
}

private fun logDroppedByReuse(message: AppMessageToSend) {
    log(WARN) { "$LOG_PREFIX applicationMsg ${message.id} dropped: sent before prepareForReuse" }
}
