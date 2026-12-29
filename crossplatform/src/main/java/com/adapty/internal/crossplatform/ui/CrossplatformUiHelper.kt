@file:OptIn(InternalAdaptyApi::class)
@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package com.adapty.internal.crossplatform.ui

import android.app.Activity.OVERRIDE_TRANSITION_OPEN
import android.content.Intent
import android.os.Build
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentActivity
import com.adapty.Adapty
import com.adapty.errors.AdaptyError
import com.adapty.internal.crossplatform.ActivityProvider
import com.adapty.internal.crossplatform.R
import com.adapty.internal.utils.DEFAULT_PLACEMENT_TIMEOUT
import com.adapty.internal.utils.InternalAdaptyApi
import com.adapty.internal.utils.log
import com.adapty.models.AdaptyPaywallProduct
import com.adapty.models.AdaptyWebPresentation
import com.adapty.ui.AdaptyUI
import com.adapty.ui.onboardings.AdaptyOnboardingConfiguration
import com.adapty.utils.AdaptyLogLevel
import com.adapty.utils.AdaptyResult

class CrossplatformUiHelper internal constructor(
    private val flowUiManager: FlowUiManager,
    private val onboardingUiManager: OnboardingUiManager,
    private val isPresentationEmbedded: Boolean,
) {

    fun interface Callback<T> {
        operator fun invoke(result: T)
    }

    var activity = ActivityProvider.Empty

    var isObserverMode: Boolean
        get() = flowUiManager.isObserverMode
        set(value) {
            flowUiManager.isObserverMode = value
        }

    var uiEventsObserver: ((event: AdaptyUiEvent) -> Unit)? = null
        set(value) {
            field = value
            flowUiManager.uiEventsObserver = field
            onboardingUiManager.uiEventsObserver = field
            flushHostRequests()
        }

    fun flushHostRequests() {
        flowUiManager.flushLocalizationRequests()
    }

    fun handlePresentView(
        id: String,
        onSuccess: Callback<Unit>,
        onError: Callback<AdaptyUiBridgeError>,
    ) {
        val data = flowUiManager.getData(id) ?: kotlin.run {
            onError(AdaptyUiBridgeError.ViewNotFound(id))
            return
        }

        if (isPresentationEmbedded) {
            presentEmbedded(id, flowUiManager.shownEmbeddedView, onSuccess, onError) {
                data.dismissed = false
                AdaptyUiFlowDialogFragment.newInstance(id)
            }
            return
        }

        if (!flowUiManager.isShown) {
            activity()?.let { activity ->
                flowUiManager.isShown = true

                activity.runOnUiThread {
                    activity.startActivity(
                        Intent(activity, AdaptyUiActivity::class.java)
                            .putExtra(AdaptyUiActivity.VIEW_ID, id)
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        activity.overrideActivityTransition(
                            OVERRIDE_TRANSITION_OPEN,
                            R.anim.adapty_ui_slide_up,
                            R.anim.adapty_ui_no_anim,
                        )
                    } else {
                        activity.overridePendingTransition(
                            R.anim.adapty_ui_slide_up,
                            R.anim.adapty_ui_no_anim,
                        )
                    }
                    onSuccess(Unit)
                }
            } ?: kotlin.run {
                onError(AdaptyUiBridgeError.ViewPresentationError(id))
            }
        } else {
            onError(AdaptyUiBridgeError.ViewAlreadyPresented(id))
        }
    }

    private fun <F : DialogFragment> presentEmbedded(
        id: String,
        shownView: ShownEmbeddedView<F>,
        onSuccess: Callback<Unit>,
        onError: Callback<AdaptyUiBridgeError>,
        createFragment: () -> F,
    ) {
        val activity = activity() ?: kotlin.run {
            onError(AdaptyUiBridgeError.ViewPresentationError(id))
            return
        }
        activity.runOnUiThread {
            val host = activity as? FragmentActivity
            if (host == null || host.supportFragmentManager.isDestroyed) {
                onError(AdaptyUiBridgeError.ViewPresentationError(id))
            } else if (shownView.isShownIn(host)) {
                onError(AdaptyUiBridgeError.ViewAlreadyPresented(id))
            } else {
                val fragment = createFragment()
                shownView.set(id, host, fragment)
                fragment.showAllowingStateLoss(host.supportFragmentManager, id)
                onSuccess(Unit)
            }
        }
    }

    fun handleDismissView(
        id: String,
        destroy: Boolean,
        onSuccess: Callback<Unit>,
        onError: Callback<AdaptyUiBridgeError>,
    ) {
        if (!flowUiManager.hasData(id)) {
            onError(AdaptyUiBridgeError.ViewNotFound(id))
            return
        }
        if (isPresentationEmbedded) {
            (activity() as? FragmentActivity)?.let { activity ->
                activity.runOnUiThread {
                    val fragment =
                        activity.supportFragmentManager.findFragmentByTag(id) as? AdaptyUiFlowDialogFragment
                    if (fragment != null) {
                        flowUiManager.getData(id)?.dismissed = true
                        flowUiManager.shownEmbeddedView.clear(id)?.closed = true
                        flowUiManager.addPendingDismissCallback(id, onSuccess)
                        if (destroy) {
                            clearFlowUiDataCache(id)
                        }
                        fragment.close()
                        flowUiManager.invokePendingDismissCallbacks(id)
                    } else {
                        dismissNotPresentedView(id, destroy, onSuccess)
                    }
                }
            } ?: kotlin.run {
                dismissNotPresentedView(id, destroy, onSuccess)
            }
        } else {
            val currentActivity = flowUiManager.getCurrentView()?.context as? AdaptyUiActivity
            if (currentActivity != null && flowUiManager.currentViewId == id) {
                flowUiManager.addPendingDismissCallback(id, onSuccess)
                if (destroy) {
                    clearFlowUiDataCache(id)
                }
                currentActivity.runOnUiThread {
                    val activity = flowUiManager.getCurrentView()?.context as? AdaptyUiActivity
                    if (activity != null && !activity.isDestroyed && flowUiManager.currentViewId == id) {
                        activity.close()
                        flowUiManager.isShown = false
                    } else {
                        flowUiManager.removePendingDismissCallback(id, onSuccess)
                        onSuccess(Unit)
                    }
                }
            } else {
                dismissNotPresentedView(id, destroy, onSuccess)
            }
        }
    }

    private fun dismissNotPresentedView(id: String, destroy: Boolean, onSuccess: Callback<Unit>) {
        flowUiManager.getData(id)?.dismissed = true
        flowUiManager.shownEmbeddedView.clear(id)?.closed = true
        if (destroy) {
            clearFlowUiDataCache(id)
        }
        onSuccess(Unit)
    }

    fun handleDestroyView(
        id: String,
        onSuccess: Callback<Unit>,
        onError: Callback<AdaptyUiBridgeError>,
    ) {
        if (!flowUiManager.hasData(id)) {
            onError(AdaptyUiBridgeError.ViewNotFound(id))
            return
        }
        clearFlowUiDataCache(id)

        if (isPresentationEmbedded) {
            (activity() as? FragmentActivity)?.let { activity ->
                activity.runOnUiThread {
                    val fragment =
                        activity.supportFragmentManager.findFragmentByTag(id) as? AdaptyUiFlowDialogFragment
                    if (fragment != null) {
                        logDestroyOfPresentedView(id)
                        fragment.close()
                    }
                }
            }
        } else {
            val currentActivity = flowUiManager.getCurrentView()?.context as? AdaptyUiActivity
            if (currentActivity != null && flowUiManager.currentViewId == id) {
                logDestroyOfPresentedView(id)
                currentActivity.runOnUiThread {
                    currentActivity.close()
                    flowUiManager.isShown = false
                }
            }
        }
        onSuccess(Unit)
    }

    private fun logDestroyOfPresentedView(id: String) {
        log(AdaptyLogLevel.WARN, { "destroyFlowView: view $id is still presented, use dismissFlowView(destroy: true) instead" })
    }

    fun answerPermission(eventId: String, granted: Boolean, detail: String?) {
        flowUiManager.resolvePermission(eventId, granted, detail)
    }

    fun answerLocalization(eventId: String, result: String?) {
        flowUiManager.resolveLocalization(eventId, result)
    }

    fun observerPurchaseDidStart(eventId: String) {
        flowUiManager.resolveObserverPurchaseStart(eventId)
    }

    fun observerPurchaseDidFinish(eventId: String) {
        flowUiManager.resolveObserverPurchaseFinish(eventId)
    }

    fun observerRestoreDidStart(eventId: String) {
        flowUiManager.resolveObserverRestoreStart(eventId)
    }

    fun observerRestoreDidFinish(eventId: String) {
        flowUiManager.resolveObserverRestoreFinish(eventId)
    }

    fun handleSendAppMessage(
        id: String,
        messageId: String,
        payload: Map<String, Any?>,
        onSuccess: Callback<Unit>,
        onError: Callback<AdaptyUiBridgeError>,
    ) {
        val config = flowUiManager.getFlowConfiguration(id) ?: kotlin.run {
            onError(AdaptyUiBridgeError.ViewNotFound(id))
            return
        }
        config.sendAppMessage(messageId, payload)
        onSuccess(Unit)
    }

    fun handleShowDialog(
        id: String,
        config: AdaptyUiDialogConfig,
        onSuccess: AdaptyUiDialog.Listener,
        onError: Callback<AdaptyUiBridgeError>,
    ) {
        (flowUiManager.getCurrentView()?.context as? FragmentActivity)?.let { activity ->
            activity.runOnUiThread {
                if (activity.supportFragmentManager.isDestroyed) {
                    onError(AdaptyUiBridgeError.ViewPresentationError(id))
                    return@runOnUiThread
                }
                flowUiManager.onDialogActionListener = onSuccess
                flowUiManager.onDialogLost = { onError(AdaptyUiBridgeError.ViewPresentationError(id)) }
                AdaptyUiDialog.newInstance(config)
                    .showAllowingStateLoss(activity.supportFragmentManager, AdaptyUiDialog.TAG)
            }
        } ?: kotlin.run {
            onError(AdaptyUiBridgeError.ViewNotFound(id))
            return
        }
    }

    fun handleCreateFlowView(
        args: CreateFlowViewArgs,
        onSuccess: Callback<AdaptyUiFlowView>,
        onError: Callback<AdaptyError>,
    ) {
        AdaptyUI.getFlowConfiguration(
            args.flow,
            preferredLocales = args.preferredLocales,
            localizationStrategy = flowUiManager.localizationStrategy(args),
            loadTimeout = args.loadTimeout ?: DEFAULT_PLACEMENT_TIMEOUT,
            customLayoutId = args.customLayoutId,
            startPayload = args.startPayload,
        ) { viewConfigResult ->
            when (viewConfigResult) {
                is AdaptyResult.Success -> {
                    val viewConfig = viewConfigResult.value

                    if (args.preloadProducts) {
                        Adapty.getPaywallProducts(args.flow) { productsResult ->
                            when (productsResult) {
                                is AdaptyResult.Success -> {
                                    handleCreateViewResult(
                                        viewConfig,
                                        args,
                                        productsResult.value,
                                        onSuccess,
                                    )
                                }

                                is AdaptyResult.Error -> {
                                    handleCreateViewResult(
                                        viewConfig,
                                        args,
                                        null,
                                        onSuccess,
                                    )
                                }
                            }
                        }
                    } else {
                        handleCreateViewResult(
                            viewConfig,
                            args,
                            null,
                            onSuccess,
                        )
                    }
                }

                is AdaptyResult.Error -> {
                    onError(viewConfigResult.error)
                }
            }
        }
    }

    private fun handleCreateViewResult(
        viewConfig: AdaptyUI.FlowConfiguration,
        args: CreateFlowViewArgs,
        products: List<AdaptyPaywallProduct>? = null,
        onSuccess: Callback<AdaptyUiFlowView>,
    ) {
        val view = AdaptyUiFlowView(args.flow, locale = viewConfig.locale)

        cacheFlowUiData(
            FlowUiData(viewConfig, products, args, view)
        )

        onSuccess(view)
    }

    private fun cacheFlowUiData(flowUiData: FlowUiData) {
        flowUiManager.putData(flowUiData.view.id, flowUiData)
    }

    private fun clearFlowUiDataCache(viewId: String) {
        flowUiManager.removeData(viewId)
    }

    fun handleCreateOnboardingView(
        args: CreateOnboardingViewArgs,
        onSuccess: Callback<AdaptyUiOnboardingView>,
        onError: Callback<AdaptyError>,
    ) {
        val onboardingConfig = AdaptyUI.getOnboardingConfiguration(
            args.onboarding,
            args.externalUrlsPresentation ?: AdaptyWebPresentation.InAppBrowser,
        )

        handleCreateOnboardingViewResult(
            onboardingConfig,
            args,
            onSuccess,
        )
    }

    private fun handleCreateOnboardingViewResult(
        onboardingConfig: AdaptyOnboardingConfiguration,
        args: CreateOnboardingViewArgs,
        onSuccess: Callback<AdaptyUiOnboardingView>,
    ) {
        val onboarding = args.onboarding
        val view = AdaptyUiOnboardingView(onboarding)

        cacheOnboardingUiData(
            OnboardingUiData(onboardingConfig, view)
        )

        onSuccess(view)
    }

    private fun cacheOnboardingUiData(onboardingUiData: OnboardingUiData) {
        onboardingUiManager.putData(onboardingUiData.view.id, onboardingUiData)
    }

    fun handlePresentOnboardingView(
        id: String,
        onSuccess: Callback<Unit>,
        onError: Callback<AdaptyUiBridgeError>,
    ) {
        val data = onboardingUiManager.getData(id) ?: kotlin.run {
            onError(AdaptyUiBridgeError.ViewNotFound(id))
            return
        }

        if (isPresentationEmbedded) {
            presentEmbedded(id, onboardingUiManager.shownEmbeddedView, onSuccess, onError) {
                data.dismissed = false
                AdaptyUiOnboardingDialogFragment.newInstance(id)
            }
            return
        }

        if (!onboardingUiManager.isShown) {
            activity()?.let { activity ->
                onboardingUiManager.isShown = true

                activity.runOnUiThread {
                    activity.startActivity(
                        Intent(activity, AdaptyUiOnboardingActivity::class.java)
                            .putExtra(AdaptyUiOnboardingActivity.VIEW_ID, id)
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        activity.overrideActivityTransition(
                            OVERRIDE_TRANSITION_OPEN,
                            R.anim.adapty_ui_slide_up,
                            R.anim.adapty_ui_no_anim,
                        )
                    } else {
                        activity.overridePendingTransition(
                            R.anim.adapty_ui_slide_up,
                            R.anim.adapty_ui_no_anim,
                        )
                    }
                    onSuccess(Unit)
                }
            } ?: kotlin.run {
                onError(AdaptyUiBridgeError.ViewPresentationError(id))
            }
        } else {
            onError(AdaptyUiBridgeError.ViewAlreadyPresented(id))
        }
    }

    fun handleDismissOnboardingView(
        id: String,
        destroy: Boolean,
        onSuccess: Callback<Unit>,
        onError: Callback<AdaptyUiBridgeError>,
    ) {
        onboardingUiManager.getData(id)?.dismissed = true
        if (destroy) {
            clearOnboardingUiDataCache(id)
        }
        if (isPresentationEmbedded) {
            (activity() as? FragmentActivity)?.let { activity ->
                activity.runOnUiThread {
                    onboardingUiManager.shownEmbeddedView.clear(id)?.closed = true
                    (activity.supportFragmentManager.findFragmentByTag(id) as? AdaptyUiOnboardingDialogFragment)?.close()
                }
            } ?: kotlin.run {
                onboardingUiManager.shownEmbeddedView.clear(id)?.closed = true
                onError(AdaptyUiBridgeError.ViewNotFound(id))
                return
            }
        } else {
            (onboardingUiManager.getCurrentView()?.context as? AdaptyUiOnboardingActivity)?.let { activity ->
                activity.runOnUiThread {
                    activity.close()
                    onboardingUiManager.isShown = false
                }
            } ?: kotlin.run {
                onError(AdaptyUiBridgeError.ViewNotFound(id))
                return
            }
        }
        onSuccess(Unit)
    }

    private fun clearOnboardingUiDataCache(viewId: String) {
        onboardingUiManager.removeData(viewId)
    }
}