@file:OptIn(InternalAdaptyApi::class)

package com.adapty.internal

import android.app.Activity
import android.content.ContentResolver
import android.net.Uri
import androidx.annotation.RestrictTo
import com.adapty.errors.AdaptyError
import com.adapty.errors.AdaptyErrorCode
import com.adapty.errors.AdaptyPreloadPlacementsError
import com.adapty.errors.AdaptyErrorCode.LOGGING_OUT_UNIDENTIFIED_USER
import com.adapty.errors.AdaptyErrorCode.NO_PURCHASES_TO_RESTORE
import com.adapty.errors.AdaptyErrorCode.WRONG_PARAMETER
import com.adapty.internal.data.cloud.AnalyticsEventQueueDispatcher
import com.adapty.internal.data.cloud.AnalyticsTracker
import com.adapty.internal.data.models.DeviceInfo
import com.adapty.internal.data.models.FlowRequestLocale
import com.adapty.internal.data.models.AnalyticsEvent
import com.adapty.internal.data.models.AnalyticsEvent.SDKMethodRequestData
import com.adapty.internal.data.models.AnalyticsEvent.SDKMethodResponseData
import com.adapty.internal.data.models.StoreMessagesOutcome
import com.adapty.internal.data.models.StoreMessagesTrigger
import com.adapty.internal.domain.AuthInteractor
import com.adapty.internal.domain.FlowInteractor
import com.adapty.internal.domain.OnboardingInteractor
import com.adapty.internal.domain.PaywallInteractor
import com.adapty.internal.domain.ProfileInteractor
import com.adapty.internal.domain.PurchasesInteractor
import com.adapty.internal.domain.AdaptyAttributionInteractor
import com.adapty.internal.utils.*
import com.adapty.listeners.OnInstallationDetailsListener
import com.adapty.listeners.OnProfileUpdatedListener
import com.adapty.models.*
import com.adapty.utils.AdaptyLogLevel.Companion.ERROR
import com.adapty.utils.AdaptyResult
import com.adapty.utils.TimeInterval
import com.adapty.utils.ErrorCallback
import com.adapty.utils.FileLocation
import com.adapty.utils.ResultCallback
import com.adapty.utils.TransactionInfo
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.*
import java.lang.ref.WeakReference
import java.util.Locale

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
internal class AdaptyInternal(
    private val authInteractor: AuthInteractor,
    private val profileInteractor: ProfileInteractor,
    private val purchasesInteractor: PurchasesInteractor,
    private val paywallInteractor: PaywallInteractor,
    private val onboardingInteractor: OnboardingInteractor,
    private val adaptyAttributionInteractor: AdaptyAttributionInteractor,
    private val analyticsTracker: AnalyticsTracker,
    private val analyticsEventQueueDispatcher: AnalyticsEventQueueDispatcher,
    private val lifecycleAwareRequestRunner: LifecycleAwareRequestRunner,
    private val lifecycleManager: LifecycleManager,
    private val adaptyUiAccessor: AdaptyUiAccessor,
    private val flowInteractor: FlowInteractor,
    private val isObserverMode: Boolean,
    private val ipAddressCollectionDisabled: Boolean,
    private val adaptyAttributionEnabled: Boolean,
    private val storeMessagesHandling: AdaptyConfig.StoreMessagesHandling,
) {

    var onProfileUpdatedListener: OnProfileUpdatedListener? = null
        set(value) {
            execute {
                profileInteractor
                    .subscribeOnProfileChanges()
                    .catch { }
                    .onEach { runOnMain { value?.onProfileReceived(it) } }
                    .collect()
            }
            field = value
        }

    var onInstallationDetailsListener: OnInstallationDetailsListener? = null
        set(value) {
            execute {
                adaptyAttributionInteractor
                    .subscribeOnInstallRegistration()
                    .catch { }
                    .onEach { result ->
                        runOnMain {
                            value?.let {
                                when (result) {
                                    is AdaptyResult.Success -> value.onInstallationDetailsSuccess(result.value)
                                    is AdaptyResult.Error -> value.onInstallationDetailsFailure(result.error)
                                }
                            }
                        }
                    }
                    .collect()
            }
            field = value
        }

    fun init(appKey: String) {
        if (adaptyAttributionEnabled) {
            adaptyAttributionInteractor.handleFirstLaunch()
        }
        authInteractor.handleAppKey(appKey)
        analyticsEventQueueDispatcher.sendStoredEvents()
        if (storeMessagesHandling == AdaptyConfig.StoreMessagesHandling.AUTO) {
            lifecycleManager.activityStartCallback = LifecycleManager.ActivityStartCallback { activity ->
                showStoreMessagesOnActivityStart(activity)
            }
        }
        lifecycleManager.init()
    }

    fun getProfile(
        callback: ResultCallback<AdaptyProfile>
    ) {
        val requestEvent = SDKMethodRequestData.create("get_profile")
        analyticsTracker.trackSystemEvent(requestEvent)
        execute {
            profileInteractor
                .getProfile()
                .onSingleResult { result ->
                    analyticsTracker.trackSystemEvent(
                        SDKMethodResponseData.create(requestEvent, result.errorOrNull())
                    )
                    callback.onResult(result)
                }
                .collect()
        }
    }

    fun updateProfile(
        params: AdaptyProfileParameters,
        callback: ErrorCallback
    ) {
        val requestEvent = SDKMethodRequestData.create("update_profile")
        analyticsTracker.trackSystemEvent(requestEvent)
        execute {
            profileInteractor
                .updateProfile(params)
                .onSingleResult { result ->
                    analyticsTracker.trackSystemEvent(
                        SDKMethodResponseData.create(requestEvent, result.errorOrNull())
                    )
                    callback.onResult(result.errorOrNull())
                }
                .collect()
        }
    }

    fun activate(
        customerUserId: String?,
        obfuscatedAccountId: String?,
        callback: ErrorCallback? = null,
        isInitialActivation: Boolean = true,
    ) {
        val requestEvent =
            if (isInitialActivation)
                SDKMethodRequestData.Activate.create(isObserverMode, ipAddressCollectionDisabled, customerUserId != null, storeMessagesHandling)
            else
                SDKMethodRequestData.create("logout")
        analyticsTracker.trackSystemEvent(requestEvent)
        authInteractor.prepareAuthDataToSync(customerUserId, obfuscatedAccountId)

        execute {
            authInteractor
                .activateOrIdentify()
                .onSingleResult { result ->
                    analyticsTracker.trackSystemEvent(
                        SDKMethodResponseData.create(requestEvent, result.errorOrNull())
                    )
                    callback?.onResult(result.errorOrNull())
                    if (isInitialActivation) {
                        setupStartRequests()
                        handleNewSession()
                    }
                }
                .collect()
        }
        execute { paywallInteractor.getProductsOnStart().catch { }.collect() }
    }

    fun identify(customerUserId: String, obfuscatedAccountId: String?, callback: ErrorCallback) {
        val requestEvent = SDKMethodRequestData.create("identify")
        analyticsTracker.trackSystemEvent(requestEvent)
        if (customerUserId.isBlank()) {
            val errorMessage = "customerUserId should not be empty"
            Logger.log(ERROR) { errorMessage }
            val e = AdaptyError(
                message = errorMessage,
                adaptyErrorCode = WRONG_PARAMETER
            )
            analyticsTracker.trackSystemEvent(
                SDKMethodResponseData.create(requestEvent, e)
            )
            callback.onResult(e)
            return
        } else if (customerUserId == authInteractor.getCustomerUserId()) {
            analyticsTracker.trackSystemEvent(
                SDKMethodResponseData.create(requestEvent, null)
            )
            callback.onResult(null)
            return
        }

        authInteractor.prepareAuthDataToSync(customerUserId, obfuscatedAccountId)

        execute {
            authInteractor
                .activateOrIdentify()
                .onSingleResult { result ->
                    analyticsTracker.trackSystemEvent(
                        SDKMethodResponseData.create(requestEvent, result.errorOrNull())
                    )
                    callback.onResult(result.errorOrNull())
                }
                .collect()
        }
    }

    fun logout(callback: ErrorCallback) {
        if (authInteractor.getCustomerUserId() == null) {
            val requestEvent = SDKMethodRequestData.create("logout")
            val errorMessage = "Logout cannot be called for an unidentified user"
            Logger.log(ERROR) { errorMessage }
            val e = AdaptyError(
                message = errorMessage,
                adaptyErrorCode = LOGGING_OUT_UNIDENTIFIED_USER,
            )
            analyticsTracker.trackSystemEvent(
                SDKMethodResponseData.create(requestEvent, e)
            )
            callback.onResult(e)
            return
        }
        authInteractor.clearDataOnLogout()
        activate(null, null, callback, false)
    }

    fun makePurchase(
        activity: Activity,
        product: AdaptyPaywallProduct,
        params: AdaptyPurchaseParameters,
        callback: ResultCallback<AdaptyPurchaseResult>
    ) {
        val requestEvent = SDKMethodRequestData.MakePurchase.create(product)
        analyticsTracker.trackSystemEvent(requestEvent)
        execute {
            purchasesInteractor.makePurchase(activity, product, params)
                .onSingleResult { result ->
                    analyticsTracker.trackSystemEvent(
                        SDKMethodResponseData.create(requestEvent, result.errorOrNull())
                    )
                    callback.onResult(result)
                }
                .collect()
        }
    }

    fun showStoreMessages(activity: Activity) {
        val requestEvent = SDKMethodRequestData.create("show_store_messages")
        analyticsTracker.trackSystemEvent(requestEvent)
        val hostActivity = WeakReference(activity)
        execute {
            purchasesInteractor.showStoreMessages(hostActivity, StoreMessagesTrigger.EXPLICIT)
                .onEach { outcome ->
                    val rejection = (outcome as? StoreMessagesOutcome.Rejected)?.let { rejected ->
                        AdaptyError(
                            message = "Play Market request failed on show in-app messages: responseCode=${rejected.billingResponseCode}",
                            adaptyErrorCode = AdaptyErrorCode.fromBilling(rejected.billingResponseCode),
                        )
                    }
                    analyticsTracker.trackSystemEvent(SDKMethodResponseData.create(requestEvent, rejection))
                }
                .catch { error ->
                    analyticsTracker.trackSystemEvent(SDKMethodResponseData.create(requestEvent, error.asAdaptyError()))
                }
                .collect()
        }
    }

    private fun showStoreMessagesOnActivityStart(activity: Activity) {
        val hostActivity = WeakReference(activity)
        execute {
            purchasesInteractor.showStoreMessages(hostActivity, StoreMessagesTrigger.AUTOMATIC)
                .catch { }
                .collect()
        }
    }

    @Suppress("DEPRECATION")
    fun restorePurchases(callback: ResultCallback<AdaptyProfile>) {
        val requestEvent = SDKMethodRequestData.create("restore_purchases")
        analyticsTracker.trackSystemEvent(requestEvent)
        execute {
            purchasesInteractor
                .restorePurchases()
                .catch { error ->
                    if ((error as? AdaptyError)?.adaptyErrorCode == NO_PURCHASES_TO_RESTORE) {
                        emitAll(profileInteractor.getProfile())
                    } else {
                        throw error
                    }
                }
                .onSingleResult { result ->
                    analyticsTracker.trackSystemEvent(
                        SDKMethodResponseData.create(requestEvent, result.errorOrNull())
                    )
                    callback.onResult(result)
                }
                .collect()
        }
    }

    fun getFlow(
        id: String,
        fetchPolicy: AdaptyPlacementFetchPolicy,
        loadTimeout: TimeInterval,
        callback: ResultCallback<AdaptyFlow>
    ) {
        val requestEvent = SDKMethodRequestData.GetFlow.create(id, fetchPolicy, loadTimeout.toMillis())
        analyticsTracker.trackSystemEvent(requestEvent)
        execute {
            flowInteractor
                .getFlow(id, fetchPolicy, loadTimeout.coerceAtLeast(MIN_PLACEMENT_TIMEOUT).toMillis())
                .onSingleResult { result ->
                    analyticsTracker.trackSystemEvent(
                        SDKMethodResponseData.create(requestEvent, result.errorOrNull())
                    )
                    callback.onResult(result)
                }
                .collect()
        }
    }

    fun getFlowForDefaultAudience(
        id: String,
        fetchPolicy: AdaptyPlacementFetchPolicy,
        callback: ResultCallback<AdaptyFlow>
    ) {
        val requestEvent = SDKMethodRequestData.create("get_flow_for_default_audience")
        analyticsTracker.trackSystemEvent(requestEvent)
        execute {
            flowInteractor
                .getFlowUntargeted(id, fetchPolicy)
                .onSingleResult { result ->
                    analyticsTracker.trackSystemEvent(
                        SDKMethodResponseData.create(requestEvent, result.errorOrNull())
                    )
                    callback.onResult(result)
                }
                .collect()
        }
    }

    fun preloadFlows(
        placementIds: List<String>,
        loadTimeout: TimeInterval,
        callback: ErrorCallback,
    ) {
        val requestEvent = SDKMethodRequestData.PreloadPlacements.create(placementIds, null, loadTimeout.toMillis(), "preload_flows")
        analyticsTracker.trackSystemEvent(requestEvent)
        preloadPlacements(placementIds, requestEvent, callback) { placementId ->
            flowInteractor.preloadFlow(placementId, loadTimeout.coerceAtLeast(MIN_PLACEMENT_TIMEOUT).toMillis())
        }
    }

    fun preloadOnboardings(
        placementIds: List<String>,
        locale: String,
        loadTimeout: TimeInterval,
        callback: ErrorCallback,
    ) {
        val requestEvent = SDKMethodRequestData.PreloadPlacements.create(placementIds, locale, loadTimeout.toMillis(), "preload_onboardings")
        analyticsTracker.trackSystemEvent(requestEvent)
        preloadPlacements(placementIds, requestEvent, callback) { placementId ->
            onboardingInteractor.preloadOnboarding(placementId, locale, loadTimeout.coerceAtLeast(MIN_PLACEMENT_TIMEOUT).toMillis())
        }
    }

    fun preloadFlowsForDefaultAudience(
        placementIds: List<String>,
        callback: ErrorCallback,
    ) {
        val requestEvent = SDKMethodRequestData.PreloadPlacements.create(placementIds, null, null, "preload_flows_for_default_audience")
        analyticsTracker.trackSystemEvent(requestEvent)
        preloadPlacements(placementIds, requestEvent, callback) { placementId ->
            flowInteractor.preloadFlowUntargeted(placementId)
        }
    }

    fun preloadOnboardingsForDefaultAudience(
        placementIds: List<String>,
        locale: String,
        callback: ErrorCallback,
    ) {
        val requestEvent = SDKMethodRequestData.PreloadPlacements.create(placementIds, locale, null, "preload_onboardings_for_default_audience")
        analyticsTracker.trackSystemEvent(requestEvent)
        preloadPlacements(placementIds, requestEvent, callback) { placementId ->
            onboardingInteractor.preloadOnboardingUntargeted(placementId, locale)
        }
    }

    private fun preloadPlacements(
        placementIds: List<String>,
        requestEvent: SDKMethodRequestData,
        callback: ErrorCallback,
        fetchOne: (placementId: String) -> Flow<*>,
    ) {
        execute {
            val ids = placementIds.mapNotNullTo(linkedSetOf()) { id -> id.trim().takeIf { it.isNotEmpty() } }
            val preloadErrors = ids
                .map { id ->
                    async {
                        var error: AdaptyError? = null
                        fetchOne(id)
                            .catch { e -> error = e.asAdaptyError() }
                            .collect()
                        id to error
                    }
                }
                .awaitAll()
                .mapNotNull { (id, error) -> error?.let { id to it } }
                .toMap()

            val error = preloadErrors.takeIf { it.isNotEmpty() }?.let { errors -> AdaptyPreloadPlacementsError(errors) }
            analyticsTracker.trackSystemEvent(SDKMethodResponseData.create(requestEvent, error))
            runOnMain { callback.onResult(error) }
        }
    }

    fun <T> getFlowViewConfiguration(
        flow: AdaptyFlow,
        loadTimeout: TimeInterval,
        customLayoutId: String?,
        deviceInfoOverride: DeviceInfo?,
        resolveRequestLocale: suspend (locales: List<String>, defaultLocale: String?) -> String?,
        transform: suspend (rawConfig: Map<String, Any>, requestLocale: FlowRequestLocale, layoutId: String) -> T,
        callback: ResultCallback<T>,
    ) {
        val requestEvent = SDKMethodRequestData.create("get_flow_builder")
        analyticsTracker.trackSystemEvent(requestEvent)
        if (!flow.hasViewConfiguration) {
            val errorMessage = "View configuration has not been found for the requested flow"
            Logger.log(ERROR) { errorMessage }
            val e = AdaptyError(
                message = errorMessage,
                adaptyErrorCode = WRONG_PARAMETER
            )
            analyticsTracker.trackSystemEvent(
                SDKMethodResponseData.create(requestEvent, e)
            )
            callback.onResult(AdaptyResult.Error(e))
            return
        }
        execute {
            flowInteractor
                .getViewConfiguration(flow, loadTimeout.coerceAtLeast(MIN_PLACEMENT_TIMEOUT).toMillis(), customLayoutId, deviceInfoOverride, resolveRequestLocale)
                .map { (rawConfig, requestLocale, layoutId) ->
                    adaptyUiAccessor.preloadMedia(rawConfig)
                    transform(rawConfig, requestLocale, layoutId)
                }
                .onSingleResult { result ->
                    analyticsTracker.trackSystemEvent(
                        SDKMethodResponseData.create(requestEvent, result.errorOrNull())
                    )
                    callback.onResult(result)
                }
                .collect()
        }
    }

    fun logShowFlow(flow: AdaptyFlow, callback: ErrorCallback?) {
        analyticsTracker.trackEvent(
            "flow_showed",
            mutableMapOf<String, Any>(
                "variation_id" to flow.variationId
            ).apply {
                flow.layoutsConfiguration?.versionId?.let { versionId ->
                    put("flow_version_id", versionId)
                }
            },
            completion = callback,
        )
    }

    fun logFlowEvent(
        flow: AdaptyFlow,
        versionId: String,
        layoutId: String,
        eventProperties: Map<String, Any>,
        callback: ErrorCallback?,
    ) {
        analyticsTracker.trackEvent(
            AnalyticsEvent.FLOW_EVENT,
            mutableMapOf<String, Any>(
                "variation_id" to flow.variationId,
                "flow_version_id" to versionId,
                "flow_layout_id" to layoutId,
                "event_properties" to eventProperties,
            ),
            completion = callback,
        )
    }

    fun getPaywallProducts(
        flow: AdaptyFlow,
        callback: ResultCallback<List<AdaptyPaywallProduct>>
    ) {
        val requestEvent = SDKMethodRequestData.GetPaywallProducts.create(flow.placement.id)
        analyticsTracker.trackSystemEvent(requestEvent)
        execute {
            paywallInteractor
                .getPaywallProducts(flow)
                .onSingleResult { result ->
                    analyticsTracker.trackSystemEvent(
                        SDKMethodResponseData.create(requestEvent, result.errorOrNull())
                    )
                    callback.onResult(result)
                }
                .collect()
        }
    }

    fun getPaywallProducts(
        paywall: AdaptyFlowPaywall,
        callback: ResultCallback<List<AdaptyPaywallProduct>>
    ) {
        val requestEvent = SDKMethodRequestData.GetPaywallProducts.create(paywall.placement.id)
        analyticsTracker.trackSystemEvent(requestEvent)
        execute {
            paywallInteractor
                .getPaywallProducts(paywall)
                .onSingleResult { result ->
                    analyticsTracker.trackSystemEvent(
                        SDKMethodResponseData.create(requestEvent, result.errorOrNull())
                    )
                    callback.onResult(result)
                }
                .collect()
        }
    }

    fun getOnboarding(
        id: String,
        locale: String,
        fetchPolicy: AdaptyPlacementFetchPolicy,
        loadTimeout: TimeInterval,
        callback: ResultCallback<AdaptyOnboarding>
    ) {
        val requestEvent = SDKMethodRequestData.GetOnboarding.create(id, locale, fetchPolicy, loadTimeout.toMillis())
        analyticsTracker.trackSystemEvent(requestEvent)
        execute {
            onboardingInteractor
                .getOnboarding(id, locale, fetchPolicy, loadTimeout.coerceAtLeast(MIN_PLACEMENT_TIMEOUT).toMillis())
                .onSingleResult { result ->
                    analyticsTracker.trackSystemEvent(
                        SDKMethodResponseData.create(requestEvent, result.errorOrNull())
                    )
                    callback.onResult(result)
                }
                .collect()
        }
    }

    fun getOnboardingForDefaultAudience(
        id: String,
        locale: String,
        fetchPolicy: AdaptyPlacementFetchPolicy,
        callback: ResultCallback<AdaptyOnboarding>
    ) {
        val requestEvent = SDKMethodRequestData.GetUntargetedOnboarding.create(id, locale, fetchPolicy)
        analyticsTracker.trackSystemEvent(requestEvent)
        execute {
            onboardingInteractor
                .getOnboardingUntargeted(id, locale, fetchPolicy)
                .onSingleResult { result ->
                    analyticsTracker.trackSystemEvent(
                        SDKMethodResponseData.create(requestEvent, result.errorOrNull())
                    )
                    callback.onResult(result)
                }
                .collect()
        }
    }

    fun setFallback(source: FileLocation, callback: ErrorCallback?) {
        val requestEvent = SDKMethodRequestData.create("set_fallback")
        analyticsTracker.trackSystemEvent(requestEvent)
        if (source is FileLocation.Uri) {
            val scheme = source.uri.scheme?.lowercase(Locale.ENGLISH)
            if (scheme.orEmpty() !in setOf(ContentResolver.SCHEME_ANDROID_RESOURCE, ContentResolver.SCHEME_CONTENT, ContentResolver.SCHEME_FILE)) {
                val errorMessage = "The fallback file URI has an unsupported scheme: $scheme"
                Logger.log(ERROR) { errorMessage }
                val e = AdaptyError(
                    message = errorMessage,
                    adaptyErrorCode = WRONG_PARAMETER
                )
                analyticsTracker.trackSystemEvent(
                    SDKMethodResponseData.create(requestEvent, e)
                )
                callback?.onResult(e)
                return
            }
        }
        execute {
            paywallInteractor
                .setFallback(source)
                .onSingleResult { result ->
                    val error = result.errorOrNull()
                    analyticsTracker.trackSystemEvent(
                        SDKMethodResponseData.create(requestEvent, error)
                    )
                    callback?.onResult(error)
                }
                .collect()
        }
    }

    fun logShowOnboardingInternal(
        onboarding: AdaptyOnboarding,
        screenName: String?,
        screenOrder: Int,
        isLastScreen: Boolean,
    ) {
        onboardingInteractor.logShowOnboardingInternal(onboarding, screenName, screenOrder, isLastScreen)
    }

    fun updateExternalAttribution(
        attribution: Map<String, Any>,
        provider: String,
        callback: ErrorCallback,
    ) {
        updateExternalAttribution(provider, callback) { profileInteractor.updateExternalAttribution(attribution, provider) }
    }

    fun updateExternalAttribution(
        attributionJson: String,
        provider: String,
        callback: ErrorCallback,
    ) {
        updateExternalAttribution(provider, callback) { profileInteractor.updateExternalAttribution(attributionJson, provider) }
    }

    private fun updateExternalAttribution(
        provider: String,
        callback: ErrorCallback,
        updateFlow: () -> Flow<Unit>,
    ) {
        val requestEvent = SDKMethodRequestData.UpdateExternalAttribution.create(provider)
        analyticsTracker.trackSystemEvent(requestEvent)
        execute {
            updateFlow()
                .onSingleResult { result ->
                    analyticsTracker.trackSystemEvent(
                        SDKMethodResponseData.create(requestEvent, result.errorOrNull())
                    )
                    callback.onResult(result.errorOrNull())
                }
                .collect()
        }
    }

    fun setIntegrationIdentifiers(identifiers: List<AdaptyIntegrationIdentifier>, callback: ErrorCallback) {
        val requestEvent = SDKMethodRequestData.SetIntegrationId.create(identifiers.toKeyValueMap())
        analyticsTracker.trackSystemEvent(requestEvent)
        execute {
            profileInteractor
                .setIntegrationIdentifiers(identifiers)
                .onSingleResult { result ->
                    analyticsTracker.trackSystemEvent(
                        SDKMethodResponseData.create(requestEvent, result.errorOrNull())
                    )
                    callback.onResult(result.errorOrNull())
                }
                .collect()
        }
    }

    fun getCurrentInstallationStatus(callback: ResultCallback<AdaptyInstallationStatus>) {
        val requestEvent = SDKMethodRequestData.create("get_current_installation_status")
        analyticsTracker.trackSystemEvent(requestEvent)
        execute {
            adaptyAttributionInteractor
                .getCurrentInstallationStatus()
                .onSingleResult { result ->
                    analyticsTracker.trackSystemEvent(
                        SDKMethodResponseData.create(requestEvent, result.errorOrNull())
                    )
                    callback.onResult(result)
                }
                .collect()
        }
    }

    fun reportTransaction(
        transactionInfo: TransactionInfo,
        variationId: String?,
        callback: ResultCallback<AdaptyProfile>,
    ) {
        val requestEvent = SDKMethodRequestData.ReportTransaction.create(transactionInfo, variationId)
        analyticsTracker.trackSystemEvent(requestEvent)
        if (transactionInfo is TransactionInfo.Purchase && transactionInfo.purchase.orderId == null) {
            val errorMessage = "orderId in Purchase should not be null"
            Logger.log(ERROR) { errorMessage }
            val e = AdaptyError(
                message = errorMessage,
                adaptyErrorCode = WRONG_PARAMETER
            )
            analyticsTracker.trackSystemEvent(
                SDKMethodResponseData.create(requestEvent, e)
            )
            callback.onResult(AdaptyResult.Error(e))
            return
        }
        execute {
            purchasesInteractor
                .reportTransaction(transactionInfo, variationId)
                .onSingleResult { result ->
                    analyticsTracker.trackSystemEvent(
                        SDKMethodResponseData.create(requestEvent, result.errorOrNull())
                    )
                    callback.onResult(result)
                }
                .collect()
        }
    }

    @Suppress("DEPRECATION")
    private fun setupStartRequests() {
        execute {
            profileInteractor
                .subscribeOnEventsForStartRequests()
                .onEach { (newProfileIdDuringThisSession, _) ->
                    if (newProfileIdDuringThisSession)
                        runOnMain { lifecycleAwareRequestRunner.restart() }
                }
                .flatMapMerge { (newProfileIdDuringThisSession, newCustomerUserIdDuringThisSession) ->
                    mutableListOf<Flow<*>>(
                        profileInteractor.syncMetaOnStart().catch { }
                    ).apply {
                        if ((newProfileIdDuringThisSession || newCustomerUserIdDuringThisSession)) {
                            add(
                                purchasesInteractor.syncPurchasesOnStart()
                                    .catch { error ->
                                        if ((error as? AdaptyError)?.adaptyErrorCode == NO_PURCHASES_TO_RESTORE) {
                                            emitAll(profileInteractor.getProfileOnStart().catch { })
                                        }
                                    }
                            )
                        }
                    }.merge()
                }
                .catch { }
                .collect()
        }
    }

    fun createWebPaywallUrl(
        product: AdaptyPaywallProduct,
        callback: ResultCallback<Uri>,
    ) {
        runCatching {
            val url = paywallInteractor.createWebPaywallUrl(product)
            callback.onResult(AdaptyResult.Success(url))
        }.getOrElse { e ->
            callback.onResult(AdaptyResult.Error(e.asAdaptyError()))
        }
    }

    fun openWebPaywall(
        activity: Activity,
        product: AdaptyPaywallProduct,
        presentation: AdaptyWebPresentation,
        callback: ErrorCallback,
    ) {
        runCatching {
            paywallInteractor.openWebPaywall(activity, product, presentation)
        }.exceptionOrNull()
            .let { e ->
                callback.onResult(e?.asAdaptyError())
            }
    }

    fun createWebPaywallUrl(
        paywall: AdaptyFlowPaywall,
        callback: ResultCallback<Uri>,
    ) {
        runCatching {
            val url = paywallInteractor.createWebPaywallUrl(paywall)
            callback.onResult(AdaptyResult.Success(url))
        }.getOrElse { e ->
            callback.onResult(AdaptyResult.Error(e.asAdaptyError()))
        }
    }

    fun openWebPaywall(
        activity: Activity,
        paywall: AdaptyFlowPaywall,
        presentation: AdaptyWebPresentation,
        callback: ErrorCallback,
    ) {
        runCatching {
            paywallInteractor.openWebPaywall(activity, paywall, presentation)
        }.exceptionOrNull()
            .let { e ->
                callback.onResult(e?.asAdaptyError())
            }
    }

    private fun handleNewSession() {
        execute {
            adaptyAttributionInteractor
                .handleNewSession()
                .catch { e -> Logger.log(ERROR) { e.localizedMessage.orEmpty() } }
                .collect()
        }
    }
}