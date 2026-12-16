@file:OptIn(InternalAdaptyApi::class)
@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package com.adapty.ui

import android.app.Activity
import android.content.Context
import android.view.View
import android.view.ViewGroup.LayoutParams
import androidx.annotation.ColorInt
import androidx.annotation.AnyThread
import androidx.annotation.UiThread
import androidx.javascriptengine.JavaScriptSandbox
import com.adapty.Adapty
import com.adapty.internal.di.Dependencies
import com.adapty.internal.data.models.DeviceInfo
import com.adapty.internal.data.models.FlowRequestLocale
import com.adapty.internal.di.Dependencies.inject
import com.adapty.internal.utils.DEFAULT_PLACEMENT_LOCALE
import com.adapty.internal.utils.DEFAULT_PLACEMENT_TIMEOUT
import com.adapty.internal.utils.HashingHelper
import com.adapty.internal.utils.InternalAdaptyApi
import com.adapty.internal.utils.profileLatest
import com.adapty.internal.utils.profileUpdates
import com.adapty.internal.utils.MetaInfoRetriever
import com.adapty.models.AdaptyFlow
import com.adapty.models.AdaptyOnboarding
import com.adapty.models.AdaptyPaywallProduct
import com.adapty.models.AdaptyWebPresentation
import com.adapty.ui.internal.cache.CacheCleanupService
import com.adapty.ui.internal.cache.CacheFileManager
import com.adapty.ui.internal.cache.MediaCacheConfigManager
import com.adapty.ui.internal.cache.MediaDownloader
import com.adapty.ui.internal.cache.MediaFetchService
import com.adapty.ui.internal.cache.MediaSaver
import com.adapty.ui.internal.cache.SingleMediaHandlerFactory
import com.adapty.ui.internal.localization.resolve
import com.adapty.ui.internal.mapping.viewconfig.ViewConfigurationMapper
import com.adapty.ui.internal.script.JSStateHandler
import com.adapty.ui.internal.script.JSStateMachine
import com.adapty.ui.internal.script.JSActionBridge
import com.adapty.ui.internal.script.FlowStateHandlers
import com.adapty.ui.internal.store.sendProfileDidChange
import com.adapty.ui.internal.profile.FlowProfileFeed
import com.adapty.ui.internal.script.SDKGlobals
import com.adapty.ui.internal.script.StartPayload
import com.adapty.ui.internal.store.FlowRuntimeState
import com.adapty.ui.internal.store.sendApplicationMessage
import com.adapty.ui.internal.ui.element.BoxElement
import com.adapty.ui.internal.ui.element.UIElement
import com.adapty.ui.internal.utils.AdaptyUiVideoAccessor
import com.adapty.ui.internal.utils.ContentWrapper
import com.adapty.ui.internal.utils.LOG_PREFIX
import com.adapty.ui.internal.utils.LOG_PREFIX_ERROR
import com.adapty.ui.internal.utils.FlowMode
import com.adapty.ui.internal.utils.VisualValue
import com.adapty.ui.internal.utils.log
import com.adapty.ui.internal.utils.startFlowStateAtConfiguration
import com.adapty.ui.listeners.AdaptyFlowDefaultEventListener
import com.adapty.ui.listeners.AdaptyFlowEventListener
import com.adapty.ui.listeners.AdaptyUiObserverModeHandler
import com.adapty.ui.listeners.AdaptyUiTagResolver
import com.adapty.ui.listeners.AdaptyUiTimerResolver
import com.adapty.ui.onboardings.AdaptyOnboardingConfiguration
import com.adapty.ui.onboardings.AdaptyOnboardingView
import com.adapty.ui.onboardings.internal.serialization.MetaParamsParser
import com.adapty.ui.onboardings.internal.serialization.OnboardingActionsParser
import com.adapty.ui.onboardings.internal.serialization.OnboardingCommonDeserializer
import com.adapty.ui.onboardings.internal.serialization.OnboardingCommonEventParser
import com.adapty.ui.onboardings.internal.serialization.OnboardingEventsParser
import com.adapty.ui.onboardings.internal.serialization.OnboardingStateUpdatedParamsParser
import com.adapty.ui.onboardings.listeners.AdaptyOnboardingEventListener
import com.adapty.utils.AdaptyLogLevel.Companion.ERROR
import com.adapty.utils.AdaptyResult
import com.adapty.utils.AdaptyLogLevel.Companion.VERBOSE
import com.adapty.utils.ResultCallback
import com.adapty.utils.TimeInterval
import com.adapty.utils.days
import com.google.gson.Gson
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

public object AdaptyUI {

    /**
     * Right after receiving [FlowConfiguration], you can create the corresponding
     * [AdaptyFlowView] to display it afterwards.
     *
     * This method should be called only on UI thread.
     *
     * @param[activity] An [Activity] instance.
     *
     * @param[flowConfiguration] A [FlowConfiguration] object containing information
     * about the visual part of the flow. To load it, use the [AdaptyUI.getFlowConfiguration] method.
     *
     * @param[products] Optional [AdaptyPaywallProduct] list. Pass this value in order to optimize
     * the display time of the products on the screen. If you pass `null`, `AdaptyUI` will
     * automatically fetch the required products.
     *
     * @param[eventListener] An object that implements the [AdaptyFlowEventListener] interface.
     * Use it to respond to different events happening inside the purchase screen.
     * Also you can extend [AdaptyFlowDefaultEventListener] so you don't need to override all the methods.
     *
     * @param[insets] You can override the default window inset handling by specifying the [AdaptyFlowInsets].
     *
     * @param[customAssets] If you are going to use custom assets functionality, pass [AdaptyCustomAssets] here.
     *
     * @param[tagResolver] If you are going to use custom tags functionality, pass the resolver function here.
     *
     * @param[timerResolver] If you are going to use custom timer functionality, pass the resolver function here.
     *
     * @param[observerModeHandler] If you use Adapty in [Observer mode](https://adapty.io/docs/observer-vs-full-mode),
     * pass the [AdaptyUiObserverModeHandler] implementation to handle purchases on your own.
     *
     * @param[customElementsResolver] Supplies the content of the flow's `custom` elements. When set,
     * it replaces the resolver set with [setCustomElementsResolver] for this view.
     *
     * @return An [AdaptyFlowView] object, representing the requested flow screen.
     */
    @JvmStatic
    @JvmOverloads
    @UiThread
    public fun getFlowView(
        activity: Activity,
        flowConfiguration: FlowConfiguration,
        products: List<AdaptyPaywallProduct>?,
        eventListener: AdaptyFlowEventListener,
        insets: AdaptyFlowInsets = AdaptyFlowInsets.Unspecified,
        customAssets: AdaptyCustomAssets = AdaptyCustomAssets.Empty,
        tagResolver: AdaptyUiTagResolver = AdaptyUiTagResolver.Default,
        timerResolver: AdaptyUiTimerResolver = AdaptyUiTimerResolver.Default,
        observerModeHandler: AdaptyUiObserverModeHandler? = null,
        customElementsResolver: AdaptyCustomElementsResolver? = null,
    ): AdaptyFlowView {
        return AdaptyFlowView(activity).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            showFlow(
                flowConfiguration,
                products,
                eventListener,
                insets,
                customAssets,
                tagResolver,
                timerResolver,
                observerModeHandler,
                customElementsResolver,
            )
        }
    }

    @Deprecated("Starting Adapty SDK 4.0.0, Onboarding Feature is deprecated. Please consider migrating to Flows")
    @Suppress("DEPRECATION")
    @JvmStatic
    @JvmOverloads
    @UiThread
    public fun getOnboardingView(
        activity: Activity,
        viewConfig: AdaptyOnboardingConfiguration,
        eventListener: AdaptyOnboardingEventListener,
        safeAreaPaddings: Boolean = true,
    ): AdaptyOnboardingView {
        return AdaptyOnboardingView(activity).apply {
            id = View.generateViewId()
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            show(viewConfig, eventListener, safeAreaPaddings)
        }
    }

    /**
     * If you are using the [Flow Builder](https://adapty.io/docs/adapty-flow-builder),
     * you can use this method to get a configuration object for your flow.
     *
     * Should not be called before [Adapty.activate]
     *
     * @param[flow] The [AdaptyFlow] for which you want to get a configuration.
     *
     * @param[preferredLocales] Locale identifiers (BCP 47, e.g. `en-US`) in order of preference.
     * The best matching flow localization is used; with an empty list, the built-in resolvers
     * use the default localization of the flow. To follow the app locales:
     * `LocaleListCompat.getAdjustedDefault().toLanguageTags().split(",")`. Below API 33, a language
     * set with `AppCompatDelegate.setApplicationLocales` is applied only when the first
     * `AppCompatActivity` is created, so take the list after that, not in `Application.onCreate`.
     *
     * @param[localizationStrategy] How the flow localization is chosen for [preferredLocales],
     * see [AdaptyUiLocalizationStrategy]. [AdaptyUiLocalizationStrategy.Auto] by default. Without
     * a match, the default localization of the flow is used.
     *
     * @param[loadTimeout] This value limits the timeout for this method. The minimum value is 1 second.
     * If a timeout is not required, you can pass [TimeInterval.INFINITE].
     *
     * @param[customLayoutId] If the flow defines custom layouts, the id of the layout to render.
     * If `null`, the layout is chosen automatically based on the current device.
     *
     * @param[startPayload] Data for the flow script, which reads it as `SDKEnv.startPayload`
     * when it starts; with `null`, `SDKEnv` has no `startPayload`. The value is copied at this
     * call. To change the data while the flow runs, use [FlowConfiguration.sendAppMessage].
     * Values: as in the `payload` of [FlowConfiguration.sendAppMessage].
     *
     * @param[callback] A result containing the [FlowConfiguration] object.
     *
     * @see <a href="https://adapty.io/docs/adapty-flow-builder">Flows</a>
     */
    @JvmStatic
    @JvmOverloads
    public fun getFlowConfiguration(
        flow: AdaptyFlow,
        preferredLocales: List<String>,
        localizationStrategy: AdaptyUiLocalizationStrategy = AdaptyUiLocalizationStrategy.Auto,
        loadTimeout: TimeInterval = DEFAULT_PLACEMENT_TIMEOUT,
        customLayoutId: String? = null,
        startPayload: Map<String, Any?>? = null,
        callback: ResultCallback<FlowConfiguration>
    ) {
        getFlowConfigurationInternal(flow, preferredLocales, localizationStrategy, loadTimeout, customLayoutId, deviceInfoOverride = null, startPayload = startPayload, callback = callback)
    }

    @Deprecated(
        message = "Pass preferredLocales: LocaleListCompat.getAdjustedDefault().toLanguageTags().split(\",\") to show the flow in the app's languages, or emptyList() to use the flow's default localization.",
        level = DeprecationLevel.ERROR,
    )
    @JvmStatic
    @JvmOverloads
    public fun getFlowConfiguration(
        flow: AdaptyFlow,
        locale: String? = null,
        loadTimeout: TimeInterval = DEFAULT_PLACEMENT_TIMEOUT,
        customLayoutId: String? = null,
        callback: ResultCallback<FlowConfiguration>
    ) {
        getFlowConfigurationInternal(flow, listOfNotNull(locale), AdaptyUiLocalizationStrategy.Auto, loadTimeout, customLayoutId, deviceInfoOverride = null, callback = callback)
    }

    @JvmSynthetic
    internal fun getFlowConfigurationInternal(
        flow: AdaptyFlow,
        preferredLocales: List<String>,
        localizationStrategy: AdaptyUiLocalizationStrategy,
        loadTimeout: TimeInterval,
        customLayoutId: String?,
        deviceInfoOverride: DeviceInfo?,
        startPayload: Map<String, Any?>? = null,
        callback: ResultCallback<FlowConfiguration>,
    ) {
        val preferredLocales = preferredLocales.map(String::trim).filter(String::isNotEmpty)
        val startPayload = startPayload?.let(StartPayload::of)
        Adapty.getFlowViewConfiguration(
            flow,
            loadTimeout,
            customLayoutId,
            deviceInfoOverride,
            resolveRequestLocale = { locales, defaultLocale ->
                localizationStrategy.resolve(
                    preferredLocales,
                    AdaptyUiLocalizationSource(locales, defaultLocale),
                    isLegacyFormat = false,
                )
            },
            transform = { rawConfig, requestLocale, layoutId ->
                val localeId = when (requestLocale) {
                    is FlowRequestLocale.Resolved -> requestLocale.locale
                    FlowRequestLocale.Unresolved -> localizationStrategy.resolve(
                        preferredLocales,
                        viewConfigMapper.mapToLocalizationSource(rawConfig),
                        viewConfigMapper.isLegacyFormat(rawConfig),
                    )
                } ?: DEFAULT_PLACEMENT_LOCALE
                log(VERBOSE) { "$LOG_PREFIX getFlowConfiguration: preferredLocales = $preferredLocales, strategy = $localizationStrategy, requestLocale = $requestLocale -> $localeId" }
                viewConfigMapper.map(rawConfig, flow, layoutId, localeId).also(::followProfile)
            },
            callback = { result ->
                if (result is AdaptyResult.Success) {
                    result.value.startPayload = startPayload
                    startScript(result.value)
                }
                callback.onResult(result)
            },
        )
    }

    private fun startScript(configuration: FlowConfiguration, stateHandlers: FlowStateHandlers? = null) {
        runCatching {
            val stateHandlers = stateHandlers ?: Dependencies.injectInternal<FlowStateHandlers>()
            if (!stateHandlers.startsAtConfiguration) return
            val sdkEnvJson = SDKGlobals.buildSDKEnvJson(
                Dependencies.injectInternal<MetaInfoRetriever>(),
                Dependencies.injectInternal<Context>(),
                configuration.mode, configuration.formatLocale, configuration.locale, configuration.isRightToLeft,
            )
            stateHandlers.startFlowStateAtConfiguration(configuration, sdkEnvJson)
        }.onFailure { e ->
            log(ERROR) { "$LOG_PREFIX_ERROR the flow script of ${configuration.id} didn't start: ${e.localizedMessage}" }
        }
    }

    @Deprecated("Starting Adapty SDK 4.0.0, Onboarding Feature is deprecated. Please consider migrating to Flows")
    @JvmStatic
    @JvmOverloads
    public fun getOnboardingConfiguration(
        onboarding: AdaptyOnboarding,
        externalUrlsPresentation: AdaptyWebPresentation = AdaptyWebPresentation.InAppBrowser,
    ): AdaptyOnboardingConfiguration {
        return AdaptyOnboardingConfiguration(onboarding, externalUrlsPresentation)
    }

    private fun followProfile(config: FlowConfiguration) {
        runCatching { Dependencies.injectInternal<FlowProfileFeed>().register(config) }
            .onFailure { e -> log(ERROR) { "$LOG_PREFIX_ERROR ${config.id}: can't follow the profile: ${e.localizedMessage}" } }
    }

    private fun preloadMedia(rawConfig: Map<String, Any>) {
        runCatching {
            val (configId, urls) = viewConfigMapper.mapToMediaUrls(rawConfig)
            mediaFetchService.preloadMedia(configId, urls)
        }
    }

    public sealed class Action {
        public object Close : Action()
        public class OpenUrl(public val url: String, public val presentation: AdaptyWebPresentation = AdaptyWebPresentation.ExternalBrowser) : Action()
        /**
         * A custom action of the flow.
         *
         * @property[customId] The id of the custom action, set on a button of the flow or passed by
         * the flow script to `SDK.userCustomAction`.
         * @property[arguments] The `arguments` object the flow script passed with the action, or
         * `null` if there was none. Values are JSON values: [String], [Boolean], [Long] for integral
         * numbers, [Double] for other numbers, `null`, [List], and [Map] with [String] keys.
         */
        public class Custom(
            public val customId: String,
            public val arguments: Map<String, Any?>? = null,
        ) : Action()
    }

    public class FlowConfiguration internal constructor(
        /**
         * The id of the flow's UI configuration.
         */
        public val id: String,
        @get:JvmSynthetic internal val mode: FlowMode,
        /**
         * The id of the localization the flow is shown in, as the flow lists it (for example
         * `"en"` or `"pt-BR"`). It is the one [AdaptyUI.getFlowConfiguration] chose with its
         * `localizationStrategy` from `preferredLocales`, and can differ from the requested one:
         * a fallback, the flow's default localization, or the result of a custom resolver.
         */
        public val locale: String,
        /**
         * Whether the localization the flow is shown in ([locale]) is right-to-left.
         */
        public val isRightToLeft: Boolean,
        @get:JvmSynthetic internal val formatLocale: java.util.Locale,
        @get:JvmSynthetic internal val assets: Map<String, Asset>,
        @get:JvmSynthetic internal val texts: Map<String, TextItem>,
        @get:JvmSynthetic internal val screens: ScreenBundle,
        @get:JvmSynthetic internal val navigators: Map<String, NavigatorConfig>,
        @get:JvmSynthetic internal val initialScript: String,
        @get:JvmSynthetic internal val showPurchaseLoader: Boolean,
        @get:JvmSynthetic internal val showRestoreLoader: Boolean,
        @get:JvmSynthetic internal val isLegacyFormat: Boolean = false,
    ) {
        @get:JvmSynthetic internal val runtimeState: FlowRuntimeState = FlowRuntimeState()

        @Volatile
        @get:JvmSynthetic @set:JvmSynthetic
        internal var startPayload: StartPayload? = null

        @JvmOverloads
        public fun prepareForReuse(startPayload: Map<String, Any?>? = null) {
            if (startPayload != null) this.startPayload = StartPayload.of(startPayload)
            runtimeState.reuseGeneration.incrementAndGet()
            runtimeState.presented = false
            val stateHandlers = runtimeState.stateHandlers
            stateHandlers?.release(this)
            runtimeState.clear()
            runtimeState.presentationRequest.getAndSet(null)?.complete()
            if (stateHandlers != null) startScript(this, stateHandlers)
        }

        /**
         * Sends a message to the flow script: its `handleSDKEvent` receives
         * `{ id, name: "applicationMsg", payload }`, where `id` is generated by the SDK.
         *
         * The script starts when [AdaptyUI.getFlowConfiguration] delivers this configuration, and
         * [prepareForReuse] restarts it. A message sent while the script is still loading is delivered
         * once it has loaded. The flow does not have to be on screen: a flow not presented yet, or a
         * closed flow presented again, shows the values the script set.
         *
         * A message sent while the script is not running (for example, after the SDK released the
         * flow's state to free memory) is held and delivered once the script starts again. If too many
         * messages are held, the oldest are dropped with a warning in the log. A message not delivered
         * by the time [prepareForReuse] is called is dropped: the restarted script never receives it.
         *
         * Messages sent from one thread arrive in the order of the calls. Prefer messages that change
         * the flow's state: actions the script performs while the flow is closed (opening a screen,
         * closing the flow) run only when it is presented again.
         *
         * [payload] values can be `null`, `String`, `Boolean`, numbers, `Map` with `String` keys,
         * `List` and arrays, nested in any way. Any other value (including a map with a non-string
         * key) is replaced with `null`.
         *
         * Returns immediately and never throws; the script runs in the background.
         */
        public fun sendAppMessage(payload: Map<String, Any?>) {
            sendAppMessage(UUID.randomUUID().toString(), payload)
        }

        @JvmSynthetic
        internal fun sendAppMessage(id: String, payload: Map<String, Any?>) {
            runCatching {
                sendApplicationMessage(
                    config = this,
                    stateHandlers = runtimeState.stateHandlers,
                    payload = payload,
                    id = id,
                )
            }.onFailure { e -> log(ERROR) { "$LOG_PREFIX_ERROR sendAppMessage failed: ${e.localizedMessage}" } }
        }

        /**
         * @suppress
         */
        public sealed class Asset(internal val customId: String?) {

            public class Composite<T: Asset>(
                public val main: T,
                public val fallback: T? = null,
            ) {
                internal inline fun <reified T: Asset> cast(): Composite<T> = this as Composite<T>
                internal inline fun <reified T: Asset> castOrNull(): Composite<T>? = if (this.main is T) cast() else null
            }

            public class Color internal constructor(
                @ColorInt internal val value: Int,
                customId: String? = null,
            ): Filling.Local(customId)

            public class Gradient internal constructor(
                internal val type: Type,
                internal val values: List<Value>,
                internal val points: Points,
                customId: String? = null,
                internal val sweepAngle: Float = 0f,
            ): Filling.Local(customId) {

                internal enum class Type { LINEAR, RADIAL, CONIC }

                internal class Value(
                    val p: Float,
                    val color: Color,
                ) {
                    operator fun component1() = p
                    operator fun component2() = color
                }

                internal class Points(
                    val x0: Float,
                    val y0: Float,
                    val x1: Float,
                    val y1: Float,
                ) {
                    operator fun component1(): Float = x0
                    operator fun component2(): Float = y0
                    operator fun component3(): Float = x1
                    operator fun component4(): Float = y1
                }
            }

            public class Font internal constructor(
                internal val familyName: String,
                internal val resources: List<String>,
                internal val weight: Int,
                internal val isItalic: Boolean,
                internal val size: Float,
                @ColorInt internal val color: Int?,
                internal val letterSpacing: Float?,
                internal val lineHeight: Float?,
                customId: String? = null,
            ): Asset(customId)

            public class Image internal constructor(
                internal val source: Source,
                customId: String? = null,
            ): Filling.Local(customId) {

                public sealed class Source {
                    public class Uri internal constructor(internal val uri: android.net.Uri): Source()
                    public class Base64Str internal constructor(internal val imageBase64: String?): Source()
                    public class AndroidAsset internal constructor(internal val path: String): Source()
                    public class Bitmap internal constructor(internal val bitmap: android.graphics.Bitmap): Source()
                }

                internal enum class Dimension { WIDTH, HEIGHT }

                internal enum class ScaleType { FIT_MIN, FIT_MAX }
            }

            public class RemoteImage internal constructor(
                internal val url: String,
                internal val preview: Image?,
                customId: String? = null,
            ): Filling(customId)

            public class Video internal constructor(
                public val source: Source,
                internal val vRes: Int = 0,
                internal val hRes: Int = 0,
                customId: String? = null,
            ): Filling(customId) {
                internal val ratio: Float?
                    get() = if (hRes > 0 && vRes > 0) hRes.toFloat() / vRes.toFloat() else null

                public sealed class Source {
                    public class Uri internal constructor(public val uri: android.net.Uri): Source() {
                        override fun equals(other: Any?): Boolean {
                            if (this === other) return true
                            if (javaClass != other?.javaClass) return false

                            other as Uri

                            return uri == other.uri
                        }

                        override fun hashCode(): Int {
                            return uri.hashCode()
                        }
                    }
                    public class AndroidAsset(public val path: String): Source() {
                        override fun equals(other: Any?): Boolean {
                            if (this === other) return true
                            if (javaClass != other?.javaClass) return false

                            other as AndroidAsset

                            return path == other.path
                        }

                        override fun hashCode(): Int {
                            return path.hashCode()
                        }
                    }
                }
            }

            public sealed class Filling(customId: String?): Asset(customId) {
                public sealed class Local(customId: String?): Filling(customId)
            }

            internal class Unknown internal constructor(
                internal val fallbackAssetId: String?,
                customId: String? = null,
            ): Asset(customId)

            internal class Data internal constructor(
                internal val format: String,
                internal val value: ByteArray?,
                internal val url: String?,
                customId: String? = null,
            ): Asset(customId)
        }

        @InternalAdaptyApi
        public class TextItem internal constructor(
            internal val value: RichText,
            internal val fallback: RichText?,
        )

        /**
         * @suppress
         */
        @InternalAdaptyApi
        public class RichText internal constructor(internal val items: List<Item>) {
            internal constructor(item: Item): this(listOf(item))

            public sealed class Item(internal val attrs: Attributes?, internal val actions: List<com.adapty.ui.internal.ui.element.Action> = emptyList()) {
                public class Text internal constructor(internal val text: String, attrs: Attributes?, actions: List<com.adapty.ui.internal.ui.element.Action> = emptyList()): Item(attrs, actions)
                public class Image internal constructor(internal val imageAssetId: String, attrs: Attributes?, actions: List<com.adapty.ui.internal.ui.element.Action> = emptyList()): Item(attrs, actions)
                public class Tag internal constructor(internal val tag: String, attrs: Attributes?, actions: List<com.adapty.ui.internal.ui.element.Action> = emptyList(), internal val converterName: String? = null, internal val converterParams: Map<String, Any?>? = null): Item(attrs, actions)
            }

            internal class Attributes constructor(
                val fontAssetId: VisualValue?,
                val size: Float?,
                val strikethrough: Boolean,
                val underline: Boolean,
                val textColor: VisualValue?,
                val background: VisualValue?,
                val imageTint: VisualValue?,
                val letterSpacing: Float? = null,
            )
        }

        internal class ScreenBundle(
            val screens: Map<String, Screen>,
            val initialState: Map<String, Any>,
        )

        internal data class NavigatorConfig(
            val background: VisualValue,
            val content: UIElement,
            val order: Int,
            val overlays: List<com.adapty.ui.internal.ui.element.OverlayItem> = emptyList(),
            val onOutsideTap: List<com.adapty.ui.internal.ui.element.Action> = emptyList(),
            val onSystemBack: List<com.adapty.ui.internal.ui.element.Action>? = null,
            val onFocusChange: List<com.adapty.ui.internal.ui.element.Action>? = null,
            val onWillAppear: List<com.adapty.ui.internal.ui.element.Action>? = null,
            val onDidAppear: List<com.adapty.ui.internal.ui.element.Action>? = null,
            val onWillDisappear: List<com.adapty.ui.internal.ui.element.Action>? = null,
            val onDidDisappear: List<com.adapty.ui.internal.ui.element.Action>? = null,
            val appearance: Map<String, com.adapty.ui.internal.ui.attributes.AppearanceAnimation> = emptyMap(),
            val transitions: Map<String, com.adapty.ui.internal.ui.attributes.ScreenTransition> = emptyMap(),
        )

        /**
         * @suppress
         */
        @InternalAdaptyApi
        public sealed class Screen(
            internal val onSystemBack: List<com.adapty.ui.internal.ui.element.Action>? = null,
            internal val onOutsideTap: List<com.adapty.ui.internal.ui.element.Action>? = null,
            internal val onFocusChange: List<com.adapty.ui.internal.ui.element.Action>? = null,
            internal val onWillAppear: List<com.adapty.ui.internal.ui.element.Action>? = null,
            internal val onDidAppear: List<com.adapty.ui.internal.ui.element.Action>? = null,
            internal val onWillDisappear: List<com.adapty.ui.internal.ui.element.Action>? = null,
            internal val onDidDisappear: List<com.adapty.ui.internal.ui.element.Action>? = null,
            internal val contentScrollValue: com.adapty.ui.internal.utils.TwoWayBinding? = null,
            internal val footerScrollValue: com.adapty.ui.internal.utils.TwoWayBinding? = null,
            internal val overlays: List<com.adapty.ui.internal.ui.element.OverlayItem> = emptyList(),
            internal val backgrounds: List<com.adapty.ui.internal.ui.element.OverlayItem> = emptyList(),
        ) {
            public class Plain internal constructor(
                internal val content: UIElement,
                onSystemBack: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onOutsideTap: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onFocusChange: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onWillAppear: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onDidAppear: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onWillDisappear: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onDidDisappear: List<com.adapty.ui.internal.ui.element.Action>? = null,
                contentScrollValue: com.adapty.ui.internal.utils.TwoWayBinding? = null,
                footerScrollValue: com.adapty.ui.internal.utils.TwoWayBinding? = null,
                overlays: List<com.adapty.ui.internal.ui.element.OverlayItem> = emptyList(),
                backgrounds: List<com.adapty.ui.internal.ui.element.OverlayItem> = emptyList(),
            ): Screen(onSystemBack, onOutsideTap, onFocusChange, onWillAppear, onDidAppear, onWillDisappear, onDidDisappear, contentScrollValue, footerScrollValue, overlays, backgrounds)
            public class Hero internal constructor(
                internal val cover: BoxElement,
                internal val contentWrapper: ContentWrapper,
                internal val footer: UIElement?,
                onSystemBack: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onOutsideTap: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onFocusChange: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onWillAppear: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onDidAppear: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onWillDisappear: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onDidDisappear: List<com.adapty.ui.internal.ui.element.Action>? = null,
                contentScrollValue: com.adapty.ui.internal.utils.TwoWayBinding? = null,
                footerScrollValue: com.adapty.ui.internal.utils.TwoWayBinding? = null,
                overlays: List<com.adapty.ui.internal.ui.element.OverlayItem> = emptyList(),
                backgrounds: List<com.adapty.ui.internal.ui.element.OverlayItem> = emptyList(),
            ): Screen(onSystemBack, onOutsideTap, onFocusChange, onWillAppear, onDidAppear, onWillDisappear, onDidDisappear, contentScrollValue, footerScrollValue, overlays, backgrounds)
            public class Transparent internal constructor(
                internal val cover: BoxElement?,
                internal val content: UIElement,
                internal val footer: UIElement?,
                onSystemBack: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onOutsideTap: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onFocusChange: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onWillAppear: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onDidAppear: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onWillDisappear: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onDidDisappear: List<com.adapty.ui.internal.ui.element.Action>? = null,
                contentScrollValue: com.adapty.ui.internal.utils.TwoWayBinding? = null,
                footerScrollValue: com.adapty.ui.internal.utils.TwoWayBinding? = null,
                overlays: List<com.adapty.ui.internal.ui.element.OverlayItem> = emptyList(),
                backgrounds: List<com.adapty.ui.internal.ui.element.OverlayItem> = emptyList(),
            ): Screen(onSystemBack, onOutsideTap, onFocusChange, onWillAppear, onDidAppear, onWillDisappear, onDidDisappear, contentScrollValue, footerScrollValue, overlays, backgrounds)
            public class Flat internal constructor(
                internal val cover: BoxElement?,
                internal val contentWrapper: ContentWrapper,
                internal val footer: UIElement?,
                onSystemBack: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onOutsideTap: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onFocusChange: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onWillAppear: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onDidAppear: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onWillDisappear: List<com.adapty.ui.internal.ui.element.Action>? = null,
                onDidDisappear: List<com.adapty.ui.internal.ui.element.Action>? = null,
                contentScrollValue: com.adapty.ui.internal.utils.TwoWayBinding? = null,
                footerScrollValue: com.adapty.ui.internal.utils.TwoWayBinding? = null,
                overlays: List<com.adapty.ui.internal.ui.element.OverlayItem> = emptyList(),
                backgrounds: List<com.adapty.ui.internal.ui.element.OverlayItem> = emptyList(),
            ): Screen(onSystemBack, onOutsideTap, onFocusChange, onWillAppear, onDidAppear, onWillDisappear, onDidDisappear, contentScrollValue, footerScrollValue, overlays, backgrounds)
        }
    }

    /**
     * Sets the resolver that supplies the content of `custom` elements for every flow view not
     * given its own resolver. Flows already on screen pick it up. Pass `null` to remove it.
     */
    @JvmStatic
    public fun setCustomElementsResolver(resolver: AdaptyCustomElementsResolver?) {
        CustomElementsRegistry.globalResolver = resolver
    }

    @JvmStatic
    public fun configureMediaCache(config: MediaCacheConfiguration) {
        log(VERBOSE) { "$LOG_PREFIX #AdaptyMediaCache# configure: diskStorageSizeLimit = ${config.diskStorageSizeLimit}, diskCacheValidityTime = ${config.diskCacheValidityTime}" }
        val cacheConfigManager = runCatching { Dependencies.injectInternal<MediaCacheConfigManager>() }.getOrNull() ?: run {
            log(ERROR) { "$LOG_PREFIX #AdaptyMediaCache# couldn't be configured. Adapty was not initialized" }
            return
        }
        cacheConfigManager.currentCacheConfig = config
    }

    public class MediaCacheConfiguration private constructor(
        public val diskStorageSizeLimit: Long,
        public val diskCacheValidityTime: TimeInterval,
    ) {

        private companion object {
            private const val DEFAULT_DISK_STORAGE_SIZE_LIMIT_BYTES = 100L * 1024 * 1024
            private val DEFAULT_DISK_CACHE_VALIDITY_TIME = 7.days
        }

        public class Builder {

            private var diskStorageSizeLimit: Long = DEFAULT_DISK_STORAGE_SIZE_LIMIT_BYTES

            private var diskCacheValidityTime: TimeInterval = DEFAULT_DISK_CACHE_VALIDITY_TIME

            public fun overrideDiskStorageSizeLimit(limitInBytes: Long): Builder {
                diskStorageSizeLimit = limitInBytes
                return this
            }

            public fun overrideDiskCacheValidityTime(time: TimeInterval): Builder {
                diskCacheValidityTime = time
                return this
            }

            public fun build(): MediaCacheConfiguration =
                MediaCacheConfiguration(diskStorageSizeLimit, diskCacheValidityTime)
        }
    }

    @JvmStatic
    public fun clearMediaCache(strategy: ClearCacheStrategy) {
        log(VERBOSE) { "$LOG_PREFIX #AdaptyMediaCache# clear: ${strategy.name}" }
        val cacheCleanupService = runCatching { Dependencies.injectInternal<CacheCleanupService>() }.getOrNull() ?: run {
            log(ERROR) { "$LOG_PREFIX #AdaptyMediaCache# couldn't clear cache. Adapty was not initialized" }
            return
        }

        when (strategy) {
            ClearCacheStrategy.CLEAR_ALL -> cacheCleanupService.clearAll()
            ClearCacheStrategy.CLEAR_EXPIRED_ONLY -> cacheCleanupService.clearExpired()
        }
    }

    public enum class ClearCacheStrategy {
        CLEAR_ALL,
        CLEAR_EXPIRED_ONLY
    }

    init {
        initAllDeps()
    }

    private fun initAllDeps() {
        val adaptyUiVideoAccessor = AdaptyUiVideoAccessor()
        Dependencies.contribute(
            setOf(
                ViewConfigurationMapper::class to Dependencies.singleVariantDiObject({
                    val videoMapperFn = adaptyUiVideoAccessor.createVideoMapperFnOrNull()
                    ViewConfigurationMapper.createDefault(videoMapperFn)
                }),
                MediaCacheConfigManager::class to Dependencies.singleVariantDiObject({
                    MediaCacheConfigManager()
                }),
                AdaptyUiVideoAccessor::class to Dependencies.singleVariantDiObject({
                    adaptyUiVideoAccessor
                }),
                OnboardingCommonDeserializer::class to Dependencies.singleVariantDiObject({
                    val metaParamsParser = MetaParamsParser()
                    val onboardingStateUpdatedParamsParser = OnboardingStateUpdatedParamsParser()
                    val onboardingEventsParser = OnboardingEventsParser(metaParamsParser)
                    val onboardingActionsParser = OnboardingActionsParser(metaParamsParser, onboardingStateUpdatedParamsParser)
                    val onboardingCommonEventParser = OnboardingCommonEventParser(onboardingEventsParser)
                    OnboardingCommonDeserializer(
                        onboardingActionsParser, onboardingCommonEventParser,
                    )
                }),
            )
        )

        val appContext = runCatching { Dependencies.injectInternal<Context>() }.getOrNull()

        if (appContext == null) {
            Dependencies.onInitialDepsCreated = {
                contributeDepsOnAdaptyReady(Dependencies.injectInternal<Context>())
            }
        } else {
            contributeDepsOnAdaptyReady(appContext)
        }
    }

    private fun contributeDepsOnAdaptyReady(appContext: Context) {
        val gson = Dependencies.injectInternal<Gson>("base")
        val stateHandlers = if (runCatching { JavaScriptSandbox.isSupported() }.getOrDefault(false)) {
            FlowStateHandlers.Isolated(appContext, gson)
        } else {
            FlowStateHandlers.Shared(
                JSStateHandler(JSStateMachine(appContext, JSActionBridge(gson), gson), gson)
            )
        }
        Dependencies.contribute(
            listOf(
                CacheFileManager::class to Dependencies.singleVariantDiObject({
                    CacheFileManager(appContext, Dependencies.injectInternal<HashingHelper>())
                }),
                CacheCleanupService::class to Dependencies.singleVariantDiObject({
                    CacheCleanupService(
                        Dependencies.injectInternal<CacheFileManager>(),
                        Dependencies.injectInternal<MediaCacheConfigManager>(),
                    )
                }),
                MediaFetchService::class to Dependencies.singleVariantDiObject({
                    val cacheFileManager = Dependencies.injectInternal<CacheFileManager>()
                    val mediaDownloader = MediaDownloader()
                    val mediaSaver = MediaSaver(cacheFileManager)
                    val singleMediaHandlerFactory =
                        SingleMediaHandlerFactory(
                            mediaDownloader,
                            mediaSaver,
                            cacheFileManager,
                            Dependencies.injectInternal<CacheCleanupService>(),
                        )
                    MediaFetchService(singleMediaHandlerFactory)
                }),
                FlowStateHandlers::class to Dependencies.singleVariantDiObject({
                    stateHandlers
                }),
            )
        )
        val adaptyUiVideoAccessor = Dependencies.injectInternal<AdaptyUiVideoAccessor>()
        adaptyUiVideoAccessor.provideDeps(appContext)?.let { deps ->
            Dependencies.contribute(deps)
        }
        val profileScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val profileFeed = FlowProfileFeed(
            latestProfile = ::profileLatest,
            balancesChanged = { config -> sendProfileDidChange(config, profileScope) },
        )
        Dependencies.contribute(
            listOf(FlowProfileFeed::class to Dependencies.singleVariantDiObject({ profileFeed }))
        )
        profileFeed.observe(profileUpdates(), profileScope)
    }

    private val viewConfigMapper: ViewConfigurationMapper by inject()

    private val mediaFetchService: MediaFetchService by inject()
}