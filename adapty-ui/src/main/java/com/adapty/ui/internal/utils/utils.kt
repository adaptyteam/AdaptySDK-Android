@file:OptIn(InternalAdaptyApi::class)

package com.adapty.ui.internal.utils

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.provider.Settings
import android.util.TypedValue
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.core.content.ContextCompat
import com.adapty.internal.utils.InternalAdaptyApi
import com.adapty.models.AdaptyEligibility.ELIGIBLE
import com.adapty.models.AdaptyPaywallProduct
import com.adapty.models.AdaptyProductDiscountPhase
import com.adapty.ui.AdaptyUI
import com.adapty.ui.AdaptyUI.FlowConfiguration.Asset
import com.adapty.ui.R
import com.adapty.ui.internal.mapping.element.Assets
import com.adapty.ui.internal.script.FlowStateHandlers
import com.adapty.ui.internal.script.JsLiteralWriter
import com.adapty.ui.internal.script.SDKGlobals
import com.adapty.ui.internal.script.StateAccessor
import com.adapty.ui.internal.script.StateHandler
import com.adapty.ui.internal.store.deliverHeldAppMessages
import com.adapty.utils.AdaptyLogLevel
import com.adapty.utils.AdaptyLogLevel.Companion.ERROR
import com.adapty.utils.AdaptyLogLevel.Companion.VERBOSE
import com.adapty.utils.AdaptyLogLevel.Companion.WARN
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

internal fun Context.getCurrentLocale() =
    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        resources.configuration.locales.get(0)
    } else {
        resources.configuration.locale
    })
        ?: Locale.getDefault().also {
            log(WARN) { "Failed to get locale from resources. Falling back to default." }
        }

internal fun Context.areAnimationsDisabled() =
    runCatching {
        Settings.Global.getFloat(
            contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }.getOrDefault(false)

internal fun AdaptyPaywallProduct.firstDiscountOfferOrNull(): AdaptyProductDiscountPhase? {
    return subscriptionDetails?.let { subDetails ->
        subDetails.introductoryOfferPhases.firstOrNull()?.takeIf { subDetails.introductoryOfferEligibility == ELIGIBLE }
    }
}

internal fun getProductGroupKey(groupId: String) = "group_${groupId}"

internal fun Context.getActivityOrNull(): Activity? {
    var context = this
    while (context is ContextWrapper) {
        if (context is Activity) return context
        context = context.baseContext
    }
    log(ERROR) { "$LOG_PREFIX couldn't get Activity from $this" }
    return null
}

internal fun Context.getProgressCustomColorOrNull(): Int? {
    val typedValue = TypedValue()
    if (!theme.resolveAttribute(R.attr.adapty_progressIndicatorColor, typedValue, true))
        return null
    return when (typedValue.type) {
        in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT ->
            typedValue.data
        TypedValue.TYPE_REFERENCE ->
            kotlin.runCatching {
                ContextCompat.getColor(this, typedValue.resourceId)
            }.getOrNull()
        else -> null
    }
}

internal inline fun <T> withAdaptyUIActivated(body: () -> T): T {
    return runCatching { body() }.getOrElse { e ->
        if (e is NullPointerException) {
            log(WARN) { "$LOG_PREFIX Ensuring AdaptyUI initialization..." }
            ensureAdaptyUIInitialized()
            body()
        } else {
            throw e
        }
    }
}

private fun ensureAdaptyUIInitialized() {
    AdaptyUI
}

@InternalAdaptyApi
@Composable
public inline fun <reified T: Asset> Assets.getAsset(assetId: String): Asset.Composite<T>? {
    val customAsset = getAsset(assetId, true)?.let { it as? T }
    val defaultAsset = getAsset(assetId, false)?.let { it as? T }

    return when {
        customAsset != null && defaultAsset != null -> Asset.Composite(customAsset, defaultAsset)
        defaultAsset != null -> Asset.Composite(defaultAsset)
        else -> null
    }
}

@PublishedApi
@Composable
internal fun Assets.getAsset(assetId: String, isCustom: Boolean): Asset? {
    if (!isCustom) {
        val asset = if (!isSystemInDarkTheme())
            get(assetId)
        else
            get("${assetId}${DARK_THEME_ASSET_SUFFIX}") ?: get(assetId)
        return resolveFallbackChain(asset)
    }
    return getAsset("${assetId}${CUSTOM_ASSET_SUFFIX}", false)
}

internal fun <V> Map<String, V>.getRtlAware(key: String, isRtl: Boolean): V? =
    (if (isRtl) get("$key$RTL_VARIANT_SUFFIX") else null) ?: get(key)

private fun Assets.resolveFallbackChain(asset: Asset?): Asset? {
    if (asset !is Asset.Unknown) return asset
    val visited = mutableSetOf<String>()
    var current: Asset? = asset
    while (current is Asset.Unknown) {
        val fallbackAssetId = current.fallbackAssetId ?: return null
        if (!visited.add(fallbackAssetId)) return null
        current = get(fallbackAssetId)
    }
    return current
}

internal fun FlowStateHandlers.requestPresentation(
    viewConfiguration: AdaptyUI.FlowConfiguration,
): CompletableJob {
    val request = Job()
    viewConfiguration.runtimeState.stateHandlers = this
    viewConfiguration.runtimeState.presented = true
    viewConfiguration.runtimeState.presentationRequest.set(request)
    return request
}

internal fun AdaptyUI.FlowConfiguration.pinOnScreen() {
    runtimeState.onScreenPins.incrementAndGet()
}

internal fun AdaptyUI.FlowConfiguration.unpinFromScreen() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        runtimeState.onScreenPins.updateAndGet { (it - 1).coerceAtLeast(0) }
    } else {
        val pins = runtimeState.onScreenPins
        while (true) {
            val current = pins.get()
            if (current <= 0 || pins.compareAndSet(current, current - 1)) return
        }
    }
}

internal fun AdaptyUI.FlowConfiguration.completePresentationRequest(request: CompletableJob) {
    runtimeState.presentationRequest.compareAndSet(request, null)
    request.complete()
}

internal fun FlowStateHandlers.initializeFlowStateAsync(
    viewConfiguration: AdaptyUI.FlowConfiguration,
    sdkEnvJson: String,
    sdkProductsJson: String,
    presentation: Boolean = true,
    callback: () -> Unit,
) {
    val initialization = Job()
    viewConfiguration.runtimeState.stateHandlers = this
    if (presentation) viewConfiguration.runtimeState.presented = true
    val slot = viewConfiguration.runtimeState.initialization
    val previous = slot.getAndSet(initialization)
    viewConfiguration.runtimeState.presentationRequest.getAndSet(null)?.complete()
    suspend {
        previous?.join()
        initialize(viewConfiguration, sdkEnvJson, sdkProductsJson)
    }.startCoroutine(Continuation(EmptyCoroutineContext) {
        slot.compareAndSet(initialization, null)
        initialization.complete()
        deliverHeldAppMessages(viewConfiguration, this)
        callback()
    })
}

internal fun FlowStateHandlers.startFlowStateAtConfiguration(
    viewConfiguration: AdaptyUI.FlowConfiguration,
    sdkEnvJson: String,
) {
    val mode = viewConfiguration.mode
    val sdkProductsJson = if (mode is FlowMode.Live)
        SDKGlobals.buildStaticSDKProductsJson(mode.flow)
    else
        SDKGlobals.buildSDKProductsJson(emptyMap())
    initializeFlowStateAsync(viewConfiguration, sdkEnvJson, sdkProductsJson, presentation = false) {
        log(VERBOSE) { "$LOG_PREFIX startFlowStateAtConfiguration: ${viewConfiguration.id} started" }
    }
}

internal suspend fun StateHandler.initializeFlowState(
    viewConfiguration: AdaptyUI.FlowConfiguration,
    sdkEnvJson: String,
    sdkProductsJson: String,
) {
    if (stateOwner === viewConfiguration) {
        log(VERBOSE) { "$LOG_PREFIX initializeFlowState: VM already holds this flow's state, keeping it" }
        return
    }
    (stateOwner as? AdaptyUI.FlowConfiguration)?.let { previousOwner ->
        collectStateSnapshot()?.let { snapshot ->
            log(VERBOSE) { "$LOG_PREFIX initializeFlowState: snapshotting outgoing flow state (${snapshot.size} keys)" }
            previousOwner.runtimeState.jsSnapshot = snapshot
        }
    }
    stateOwner = null

    log(VERBOSE) { "$LOG_PREFIX initializeFlowState: dropping the previous action handler before re-init" }
    setActionHandler(null)

    val snapshot = viewConfiguration.runtimeState.jsSnapshot
    val restoring = snapshot != null && viewConfiguration.runtimeState.restorableNavigation != null
    reset()
    injectSDKGlobals(sdkEnvJson, sdkProductsJson, viewConfiguration.startPayload)
    val injectedVirtualCurrencies = injectVirtualCurrencies(viewConfiguration)
    if (restoring) setActionsSuppressed(true)
    loadScript(viewConfiguration.initialScript)
    if (sdkProductsJson != "{}") sendProductsLoaded()
    if (snapshot != null) {
        log(VERBOSE) { "$LOG_PREFIX initializeFlowState: restoring saved flow state (${snapshot.size} keys)" }
        applyStateSnapshot(snapshot)
    }
    if (restoring) setActionsSuppressed(false)
    stateOwner = viewConfiguration
    catchUpVirtualCurrencies(viewConfiguration, injectedVirtualCurrencies)
}

internal suspend fun StateHandler.injectVirtualCurrencies(config: AdaptyUI.FlowConfiguration): Map<String, Long>? =
    config.runtimeState.profileCache.virtualCurrencies.value.also { updateVirtualCurrencies(it) }

internal suspend fun StateHandler.catchUpVirtualCurrencies(config: AdaptyUI.FlowConfiguration, injected: Map<String, Long>?) {
    val current = config.runtimeState.profileCache.virtualCurrencies.value
    if (current != injected) updateVirtualCurrencies(current)
}

internal suspend fun StateHandler.sendProductsLoaded() {
    sendSDKEvent(JsLiteralWriter.writeEvent(mapOf("id" to UUID.randomUUID().toString(), "name" to "productsLoaded")))
}

internal fun StateHandler.adoptFlowStateForConfigChange(
    previous: AdaptyUI.FlowConfiguration,
    next: AdaptyUI.FlowConfiguration,
) {
    log(VERBOSE) { "$LOG_PREFIX adoptFlowStateForConfigChange: handing flow state over to the re-created configuration instance" }
    next.runtimeState.adoptFrom(previous.runtimeState)
    if (stateOwner === previous) stateOwner = next
}

private val logExecutor = Executors.newSingleThreadExecutor()

@InternalAdaptyApi
public fun log(messageLogLevel: AdaptyLogLevel, msg: () -> String) {
    logExecutor.execute { com.adapty.internal.utils.log(messageLogLevel, msg) }
}