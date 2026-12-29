package com.adapty.internal.data.cloud

import androidx.annotation.RestrictTo
import com.adapty.errors.AdaptyError
import com.adapty.internal.data.cache.CacheRepository
import com.adapty.internal.data.models.AnalyticsData
import com.adapty.internal.data.models.AnalyticsEvent
import com.adapty.internal.data.models.AnalyticsEvent.Priority
import com.adapty.internal.data.models.AnalyticsEvent.Companion.RETAIN_LIMIT
import com.adapty.internal.data.models.AnalyticsEvent.Companion.SEND_LIMIT
import com.adapty.internal.data.models.AnalyticsEvent.Companion.SEND_SIZE_LIMIT_BYTES
import com.adapty.internal.utils.*
import com.adapty.utils.AdaptyLogLevel.Companion.ERROR
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection.HTTP_ENTITY_TOO_LARGE

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
internal class AnalyticsEventQueueDispatcher(
    private val cacheRepository: CacheRepository,
    private val gson: Gson,
    private val httpClient: HttpClient,
    private val mainRequestFactory: MainRequestFactory,
    private val netConfigManager: NetConfigManager,
    private val lifecycleManager: LifecycleManager,
    private val dataLocalSemaphore: Semaphore,
    private val retryAfterErrorDelayMillis: Long = RETRY_AFTER_ERROR_DELAY_MILLIS,
) {

    private val sendSignals = Channel<Unit>(Channel.CONFLATED)

    private val highPriorityEventsRecorded = Channel<Unit>(Channel.CONFLATED)

    private val delayedSendLock = Any()
    private var delayedSend: Job? = null

    private val highPriorityEventsDeliveredChannel = Channel<Unit>(Channel.CONFLATED)

    val highPriorityEventsDelivered = highPriorityEventsDeliveredChannel.receiveAsFlow()

    init {
        startProcessingEvents()
    }

    fun addToQueue(event: AnalyticsEvent) {
        when (event.priority) {
            Priority.SYSTEM -> sendLater()
            Priority.HIGH -> {
                highPriorityEventsRecorded.trySend(Unit)
                sendNow()
            }
            else -> sendNow()
        }
    }

    fun sendStoredEvents() {
        sendNow()
    }

    private fun sendNow() {
        synchronized(delayedSendLock) {
            delayedSend?.cancel()
            delayedSend = null
        }
        sendSignals.trySend(Unit)
    }

    private fun sendLater() {
        synchronized(delayedSendLock) {
            if (delayedSend != null) return
            delayedSend = execute {
                delay(SYSTEM_EVENTS_SEND_DELAY_MILLIS)
                synchronized(delayedSendLock) {
                    ensureActive()
                    delayedSend = null
                }
                sendSignals.trySend(Unit)
            }
        }
    }

    private fun startProcessingEvents() {
        execute {
            for (signal in sendSignals) {
                lifecycleManager.onActivateAllowed().first()
                sendUntilNothingIsStored()
            }
        }
    }

    private suspend fun sendUntilNothingIsStored() {
        while (true) {
            val interval = try {
                sendNextEvents()
                if (!hasStoredEvents()) return
                NEXT_SEND_DELAY_MILLIS
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (e !is AdaptyError)
                    Logger.log(ERROR) { "Analytics events were not sent, will be retried: $e" }
                retryAfterErrorDelayMillis
            }
            pause(interval)
        }
    }

    private suspend fun pause(interval: Long) {
        withTimeoutOrNull(interval) { highPriorityEventsRecorded.receive() }
    }

    private suspend fun sendNextEvents() {
        val (processedEvents, isDelivered) = flow {
            val excludedEvents = fetchEventsExcludedFromSending()
            highPriorityEventsRecorded.tryReceive()
            val batch = prepareData(excludedEvents)
            emit(batch.processedEvents to sendData(batch))
        }
            .retryIfNecessary(DEFAULT_RETRY_COUNT)
            .single()
        removeProcessedEvents(processedEvents)
        if (isDelivered && Priority.HIGH in processedEvents)
            highPriorityEventsDeliveredChannel.trySend(Unit)
    }

    private suspend fun hasStoredEvents() =
        dataLocalSemaphore.withPermit {
            Priority.values().any { priority -> cacheRepository.getAnalyticsData(priority).events.isNotEmpty() }
        }

    private fun fetchEventsExcludedFromSending() : List<String> {
        return netConfigManager.getConfig().eventsExcludedFromSending
    }

    private class Batch(
        val filteredEvents: List<AnalyticsEvent>,
        val sizeInBytes: Int,
        val processedEvents: Map<Priority, List<AnalyticsEvent>>,
    )

    private suspend fun prepareData(
        excludedEvents: List<String>,
    ): Batch {
        val filteredEvents = mutableListOf<AnalyticsEvent>()
        val processedEvents = mutableMapOf<Priority, List<AnalyticsEvent>>()
        var sizeInBytes = 0
        var isFull = false

        dataLocalSemaphore.withPermit {
            for (priority in Priority.values()) {
                val events = cacheRepository.getAnalyticsData(priority).events
                    .sortedBy { event -> event.ordinal }
                var processedCount = 0
                for (event in events) {
                    isFull = isFull || filteredEvents.size >= SEND_LIMIT
                    if (isFull)
                        break
                    if (event.eventName !in excludedEvents) {
                        val eventSize = gson.toJson(event).toByteArray().size
                        if (filteredEvents.isNotEmpty() && sizeInBytes + eventSize > SEND_SIZE_LIMIT_BYTES) {
                            isFull = true
                            break
                        }
                        filteredEvents.add(event)
                        sizeInBytes += eventSize
                    }
                    processedCount++
                }
                if (processedCount > 0)
                    processedEvents[priority] = events.take(processedCount)
            }
        }

        return Batch(filteredEvents, sizeInBytes, processedEvents)
    }

    private fun sendData(batch: Batch): Boolean {
        if (batch.filteredEvents.isEmpty()) return true

        try {
            httpClient.newCall<Unit>(
                mainRequestFactory.sendAnalyticsEventsRequest(batch.filteredEvents),
                Unit::class.java
            )
        } catch (e: Response.Error) {
            if (e.backendError?.responseCode != HTTP_ENTITY_TOO_LARGE || batch.sizeInBytes <= SEND_SIZE_LIMIT_BYTES)
                throw e
            Logger.log(ERROR) {
                "Event ${batch.filteredEvents.first().eventName} is too large (${batch.sizeInBytes} bytes) and will not be sent"
            }
            return false
        }
        return true
    }

    private suspend fun removeProcessedEvents(
        processedEvents: Map<Priority, List<AnalyticsEvent>>,
    ) {
        dataLocalSemaphore.withPermit {
            processedEvents.forEach { (priority, events) ->
                val data = cacheRepository.getAnalyticsData(priority)
                cacheRepository.saveAnalyticsData(
                    AnalyticsData(
                        data.events.subtract(events)
                            .sortedBy { event -> event.ordinal }
                            .takeLast(RETAIN_LIMIT).toMutableList(),
                        data.prevOrdinal,
                    ),
                    priority,
                )
            }
        }
    }

    private companion object {
        const val SYSTEM_EVENTS_SEND_DELAY_MILLIS = 1000L
        const val NEXT_SEND_DELAY_MILLIS = 1000L
        const val RETRY_AFTER_ERROR_DELAY_MILLIS = 20_000L
    }
}
