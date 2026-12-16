@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
@file:OptIn(InternalAdaptyApi::class)

package com.adapty.ui.internal.script

import android.content.Context
import com.adapty.internal.data.cloud.AnalyticsTracker
import com.adapty.internal.data.models.AnalyticsEvent
import com.adapty.internal.di.Dependencies
import com.adapty.internal.utils.InternalAdaptyApi
import com.adapty.ui.internal.utils.LOG_PREFIX
import com.adapty.ui.internal.utils.LOG_PREFIX_ERROR
import com.adapty.ui.internal.utils.log
import com.adapty.utils.AdaptyLogLevel.Companion.ERROR
import com.adapty.utils.AdaptyLogLevel.Companion.INFO
import com.adapty.utils.AdaptyLogLevel.Companion.VERBOSE
import com.adapty.utils.AdaptyLogLevel.Companion.WARN
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

internal class JSStateMachine(
    private val context: Context,
    private val jsActionBridge: JSActionBridge,
    private val gson: Gson,
) {
    @Volatile private var jsEngine: JSEngine? = null
    private val scope = CoroutineScope(Dispatchers.Default)
    private val initialized = CompletableDeferred<Unit>()
    @Volatile private var freshlyInitialized = false
    @Volatile private var closed = false
    @Volatile private var startFailure: Throwable? = null
    private val restartLock = Mutex()

    var onEngineStateLost: (() -> Unit)? = null

    fun setActionHandler(handler: ActionHandler?) {
        jsActionBridge.actionHandler = handler
    }

    fun releaseActionHandler(handler: ActionHandler) {
        if (jsActionBridge.actionHandler === handler) jsActionBridge.actionHandler = null
    }

    init {
        scope.launch {
            initialize()
        }
    }

    private suspend fun initialize() {
        try {
            startEngine()
        } catch (e: Throwable) {
            log(ERROR) { "$LOG_PREFIX_ERROR JS engine initialization failed; scripting disabled: ${e.localizedMessage}" }
            startFailure = e
        } finally {
            initialized.complete(Unit)
        }
    }

    private suspend fun startEngine() {
        val androidx = JSEngineAndroidx(context, jsActionBridge, gson)
        jsEngine = try {
            androidx.initialize()
            androidx.also { js ->
                js.onStateLost = {
                    log(WARN) { "$LOG_PREFIX JS isolate lost its state — re-setting up bridge functions" }
                    onEngineStateLost?.invoke()
                    setupBridgeFunctions()
                }
            }
        } catch (e: Throwable) {
            log(WARN) { "$LOG_PREFIX JSEngineAndroidx unavailable, falling back to JSEngineWebView: ${e.localizedMessage}" }
            reportWebViewFallback(e)
            try { androidx.close() } catch (_: Throwable) {}
            JSEngineWebView(context, jsActionBridge, gson).also { js ->
                js.onPageLost = { onEngineStateLost?.invoke() }
                js.onRendererGone = {
                    log(WARN) { "$LOG_PREFIX WebView renderer died — re-setting up bridge functions" }
                    setupBridgeFunctions()
                }
                js.initialize()
            }
        }

        freshlyInitialized = setupBridgeFunctions()
        if (closed) close()
    }

    private suspend fun restartEngine() {
        restartLock.withLock {
            if (closed) return
            val previous = startFailure ?: return
            log(INFO) { "$LOG_PREFIX Starting the JS engine again after a failed start: ${previous.localizedMessage}" }
            try {
                startEngine()
                startFailure = null
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                startFailure = e
            }
        }
        startFailure?.let { cause ->
            val message = "JS engine failed to start: ${cause.message ?: cause}"
            log(ERROR) { "$LOG_PREFIX_ERROR $message" }
            jsActionBridge.onJsError(message)
            throw IllegalStateException(message, cause)
        }
    }

    suspend fun reset() {
        jsActionBridge.reset()
        initialized.await()
        if (startFailure != null) restartEngine()
        if (freshlyInitialized) {
            freshlyInitialized = false
            return
        }
        val js = jsEngine
        try {
            js?.reset()
            loadBridgeScript()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error resetting JS engine: ${e.localizedMessage}" }
            if (js is JSEngineWebView) {
                if (e !is BootstrapSupersededException) jsActionBridge.onJsError(e.message ?: e.toString())
                throw e
            }
        }
    }

    suspend fun loadScript(script: String) {
        initialized.await()
        freshlyInitialized = false
        try {
            jsEngine?.loadScript(script)
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error loading script: ${e.localizedMessage}" }
            if (!isSandboxDead(e)) {
                jsActionBridge.onJsError(e.message ?: e.toString())
            }
            if (e is WebViewEngineException) throw e
        }
    }

    private fun reportJsErrorIfPresent(result: Any?, operation: String): Boolean {
        val message = jsErrorMessage(result) ?: return false
        log(ERROR) { "$LOG_PREFIX_ERROR JS error during $operation: $message" }
        jsActionBridge.onJsError(message)
        return true
    }

    private fun jsErrorMessage(result: Any?): String? =
        (result as? Map<*, *>)?.get(JS_ERROR_KEY) as? String

    private suspend fun setupBridgeFunctions(): Boolean =
        try {
            loadBridgeScript()
            true
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error loading bridge script: ${e.localizedMessage}" }
            false
        }

    private suspend fun loadBridgeScript() {
        val bridgeScript = """
            function log(message) {
                const rpc = { method: 'logMessageFromJS', params: [message, 'DEBUG'] };
                postToHost(rpc);
            }
            
            // SDK object - provides functions that call back to Kotlin
            var SDK = {};
            
            SDK.openUrl = function(params) {
                const rpc = { method: 'SDK.openUrl', params: params };
                postToHost(rpc);
            };
            
            SDK.userCustomAction = function(params) {
                const rpc = { method: 'SDK.userCustomAction', params: params };
                postToHost(rpc);
            };
            
            var __adapty_purchase_callbacks__ = {};
            var __adapty_purchase_seq__ = 0;
            SDK.purchaseProduct = function(params) {
                var rpcParams = {};
                for (var k in params) {
                    if (k !== 'callback') rpcParams[k] = params[k];
                }
                if (typeof params.callback === 'function') {
                    var cbId = '__purchase_' + (++__adapty_purchase_seq__);
                    __adapty_purchase_callbacks__[cbId] = params.callback;
                    rpcParams.__callback_id__ = cbId;
                }
                const rpc = { method: 'SDK.purchaseProduct', params: rpcParams };
                postToHost(rpc);
            };

            SDK.webPurchaseProduct = function(params) {
                var rpcParams = {};
                for (var k in params) {
                    if (k !== 'callback') rpcParams[k] = params[k];
                }
                if (typeof params.callback === 'function') {
                    var cbId = '__purchase_' + (++__adapty_purchase_seq__);
                    __adapty_purchase_callbacks__[cbId] = params.callback;
                    rpcParams.__callback_id__ = cbId;
                }
                const rpc = { method: 'SDK.webPurchaseProduct', params: rpcParams };
                postToHost(rpc);
            };

            var __adapty_restore_callbacks__ = {};
            var __adapty_restore_seq__ = 0;
            SDK.restorePurchases = function(params) {
                params = params || {};
                var rpcParams = {};
                for (var k in params) {
                    if (k !== 'callback') rpcParams[k] = params[k];
                }
                if (typeof params.callback === 'function') {
                    var cbId = '__restore_' + (++__adapty_restore_seq__);
                    __adapty_restore_callbacks__[cbId] = params.callback;
                    rpcParams.__callback_id__ = cbId;
                }
                const rpc = { method: 'SDK.restorePurchases', params: rpcParams };
                postToHost(rpc);
            };
            function __adapty_invoke_purchase_callback__(callbackId, response) {
                var cb = __adapty_purchase_callbacks__[callbackId];
                if (typeof cb === 'function') {
                    cb(response);
                    delete __adapty_purchase_callbacks__[callbackId];
                }
            }
            function __adapty_invoke_restore_callback__(callbackId, response) {
                var cb = __adapty_restore_callbacks__[callbackId];
                if (typeof cb === 'function') {
                    cb(response);
                    delete __adapty_restore_callbacks__[callbackId];
                }
            }
            
            SDK.closeAll = function(params) {
                const rpc = { method: 'SDK.closeAll', params: params || {} };
                postToHost(rpc);
            };
            
            SDK.onSelectProduct = function(params) {
                const rpc = { method: 'SDK.onSelectProduct', params: params };
                postToHost(rpc);
            };
            
            SDK.log = function(params) {
                const rpc = { method: 'logMessageFromJS', params: [params.message, params.level || 'DEBUG'] };
                postToHost(rpc);
            };
            
            // Screen functions
            SDK.openScreen = function(params) {
                const rpc = { method: 'SDK.openScreen', params: params };
                postToHost(rpc);
            }
            
            SDK.closeScreen = function(params) {
                const rpc = { method: 'SDK.closeScreen', params: params || {} };
                postToHost(rpc);
            }

            SDK.moveScroll = function(params) {
                const rpc = { method: 'SDK.moveScroll', params: params };
                postToHost(rpc);
            }

            SDK.changeFocus = function(params) {
                const rpc = { method: 'SDK.changeFocus', params: params };
                postToHost(rpc);
            }

            var __adapty_timer_callbacks__ = {};
            SDK.setTimer = function(params) {
                if (typeof params.callback === 'function') {
                    __adapty_timer_callbacks__[params.id] = params.callback;
                }
                var rpcParams = {};
                for (var k in params) {
                    if (k !== 'callback') rpcParams[k] = params[k];
                }
                const rpc = { method: 'SDK.setTimer', params: rpcParams };
                postToHost(rpc);
            }
            function __adapty_invoke_timer_callback__(timerId) {
                var cb = __adapty_timer_callbacks__[timerId];
                if (typeof cb === 'function') {
                    delete __adapty_timer_callbacks__[timerId];
                    cb({ timerId: timerId });
                }
            }

            // SDK.sendAnalyticsEvent / SDK.sendEvents / SDK.showAppRate — fire-and-forget
            SDK.sendAnalyticsEvent = function(params) {
                const rpc = { method: 'SDK.sendAnalyticsEvent', params: params || {} };
                postToHost(rpc);
            }
            SDK.sendEvents = function(params) {
                const rpc = { method: 'SDK.sendEvents', params: params || {} };
                postToHost(rpc);
            }
            SDK.showAppRate = function(params) {
                const rpc = { method: 'SDK.showAppRate', params: params || {} };
                postToHost(rpc);
            }

            // SDK.showAlertDialog — callback receives { actionId: string|null }
            var __adapty_alert_callbacks__ = {};
            var __adapty_alert_seq__ = 0;
            SDK.showAlertDialog = function(params) {
                var rpcParams = {};
                for (var k in params) {
                    if (k !== 'callback') rpcParams[k] = params[k];
                }
                if (typeof params.callback === 'function') {
                    var cbId = '__alert_' + (++__adapty_alert_seq__);
                    __adapty_alert_callbacks__[cbId] = params.callback;
                    rpcParams.__callback_id__ = cbId;
                }
                const rpc = { method: 'SDK.showAlertDialog', params: rpcParams };
                postToHost(rpc);
            }
            function __adapty_invoke_alert_callback__(callbackId, response) {
                var cb = __adapty_alert_callbacks__[callbackId];
                if (typeof cb === 'function') {
                    cb(response);
                    delete __adapty_alert_callbacks__[callbackId];
                }
            }

            // SDK.showRequestPermission — callback receives { permission, customArgs?, result, detailResult? }
            var __adapty_perm_callbacks__ = {};
            var __adapty_perm_seq__ = 0;
            SDK.showRequestPermission = function(params) {
                var rpcParams = {};
                for (var k in params) {
                    if (k !== 'callback') rpcParams[k] = params[k];
                }
                if (typeof params.callback === 'function') {
                    var cbId = '__perm_' + (++__adapty_perm_seq__);
                    __adapty_perm_callbacks__[cbId] = params.callback;
                    rpcParams.__callback_id__ = cbId;
                }
                const rpc = { method: 'SDK.showRequestPermission', params: rpcParams };
                postToHost(rpc);
            }
            function __adapty_invoke_permission_callback__(callbackId, response) {
                var cb = __adapty_perm_callbacks__[callbackId];
                if (typeof cb === 'function') {
                    cb(response);
                    delete __adapty_perm_callbacks__[callbackId];
                }
            }

            // SDK.getVirtualCurrencyBalance(s): synchronous, so they read the balances the SDK
            // keeps in __adapty_virtual_currencies__ (a call to native returns no value).
            // Not gated below: getters have no side effects. Each call returns new objects.
            var __adapty_virtual_currencies__ = {};
            SDK.getVirtualCurrencyBalance = function(params) {
                var currency = params ? params.currency : undefined;
                if (typeof currency !== 'string') {
                    SDK.log({ message: 'SDK.getVirtualCurrencyBalance: required parameter "currency" is missing', level: 'ERROR' });
                    return undefined;
                }
                if (!Object.prototype.hasOwnProperty.call(__adapty_virtual_currencies__, currency)) return undefined;
                return { available: __adapty_virtual_currencies__[currency].available };
            };
            SDK.getVirtualCurrencyBalances = function() {
                var result = {};
                for (var id in __adapty_virtual_currencies__) {
                    if (Object.prototype.hasOwnProperty.call(__adapty_virtual_currencies__, id)) {
                        result[id] = { available: __adapty_virtual_currencies__[id].available };
                    }
                }
                return result;
            };

            // Restore-replay gate: while a saved flow state is being restored,
            // the initial script is re-run only to re-create its functions and
            // classes — its top-level SDK side effects (openScreen, setTimer, ...)
            // must not fire. Gating inside the SDK functions (rather than dropping
            // RPCs on the Kotlin side) keeps the window race-free: the flag flips
            // in the same JS execution sequence as the script replay.
            var __adapty_suppress_actions__ = false;
            (function() {
                var gated = ['openUrl','userCustomAction','purchaseProduct','webPurchaseProduct',
                             'restorePurchases','closeAll','onSelectProduct','openScreen','closeScreen',
                             'moveScroll','changeFocus','setTimer','sendAnalyticsEvent','sendEvents',
                             'showAppRate','showAlertDialog','showRequestPermission'];
                for (var i = 0; i < gated.length; i++) {
                    (function(name) {
                        var real = SDK[name];
                        SDK[name] = function(params) {
                            if (__adapty_suppress_actions__) return;
                            return real(params);
                        };
                    })(gated[i]);
                }
            })();

            // Snapshot global keys before user script loads so refreshStateCache
            // can distinguish user-defined variables from browser/engine built-ins.
            var __adapty_baseline_keys__ = {};
            (function() {
                var g = $JS_GLOBAL_OBJECT;
                var names = Object.getOwnPropertyNames(g);
                for (var i = 0; i < names.length; i++) __adapty_baseline_keys__[names[i]] = 1;
                __adapty_baseline_keys__['__adapty_baseline_keys__'] = 1;
            })();
        """.trimIndent()

        jsEngine?.loadScript(bridgeScript)
    }

    suspend fun executeAction(funcPath: List<PathComponent>, params: Map<String, Any?>) {
        initialized.await()
        val jsEngine = this.jsEngine ?: return

        val paramsJson = gson.toJson(params)
        val script = JSPathUtils.generateCallScript(funcPath, paramsJson)

        try {
            val result = jsEngine.execute(script)
            if (reportJsErrorIfPresent(result, "action '${funcPath.joinToString(".") { it.value }}'")) return
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error executing action '${funcPath.joinToString(".") { it.value }}': ${e.localizedMessage}" }
        }
    }

    suspend fun getValue(key: String): Any? {
        initialized.await()
        val jsEngine = this.jsEngine ?: return null

        return try {
            val result = jsEngine.execute(key)
            if (reportJsErrorIfPresent(result, "getValue")) return null
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error in getValue: ${e.localizedMessage}" }
            null
        }
    }

    suspend fun hasFunction(path: List<PathComponent>): Boolean {
        initialized.await()
        val jsEngine = this.jsEngine ?: return false
        return try {
            val script = JSPathUtils.generateHasFunctionScript(path)
            val result = jsEngine.execute(script)
            if (reportJsErrorIfPresent(result, "hasFunction '${path.joinToString(".") { it.value }}'")) return false
            result == true || result == "true"
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error checking hasFunction for '${path.joinToString(".") { it.value }}': ${e.localizedMessage}" }
            false
        }
    }

    suspend fun executeScript(script: String): Any? {
        initialized.await()
        val jsEngine = this.jsEngine ?: return null
        return try {
            val result = jsEngine.execute(script)
            if (reportJsErrorIfPresent(result, "executeScript")) return null
            result
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error executing script: ${e.localizedMessage}" }
            null
        }
    }

    suspend fun injectSDKGlobals(sdkEnvJson: String, sdkProductsJson: String, startPayload: StartPayload?) {
        initialized.await()
        val jsEngine = this.jsEngine ?: return
        try {
            val setStartPayload = startPayload?.let { "__sdkEnv__.startPayload = ${it.js}; " }.orEmpty()
            val script = """
                var __sdkEnv__ = $sdkEnvJson; ${setStartPayload}Object.freeze(__sdkEnv__);
                Object.defineProperty($JS_GLOBAL_OBJECT, 'SDKEnv', { value: __sdkEnv__, writable: false, configurable: false, enumerable: false });
                var __sdkProducts__ = $sdkProductsJson; Object.freeze(__sdkProducts__);
                Object.defineProperty($JS_GLOBAL_OBJECT, 'SDKProducts', { value: __sdkProducts__, writable: false, configurable: true, enumerable: false });
            """.trimIndent()
            jsEngine.loadScript(script)
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error injecting SDK globals: ${e.localizedMessage}" }
            if (e is WebViewEngineException) {
                jsActionBridge.onJsError(e.message ?: e.toString())
                throw e
            }
        }
    }

    suspend fun updateSDKProducts(sdkProductsJson: String) {
        initialized.await()
        val jsEngine = this.jsEngine ?: return
        try {
            val script = """
                var __sdkProducts__ = $sdkProductsJson; Object.freeze(__sdkProducts__);
                Object.defineProperty($JS_GLOBAL_OBJECT, 'SDKProducts', { value: __sdkProducts__, writable: false, configurable: true, enumerable: false });
            """.trimIndent()
            jsEngine.loadScript(script)
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error updating SDKProducts: ${e.localizedMessage}" }
        }
    }

    suspend fun updateVirtualCurrencies(balancesLiteral: String) {
        initialized.await()
        val jsEngine = this.jsEngine ?: return
        freshlyInitialized = false
        try {
            jsEngine.loadScript("__adapty_virtual_currencies__ = $balancesLiteral;")
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error updating virtual currencies: ${e.localizedMessage}" }
        }
    }

    suspend fun sendSDKEvent(eventJson: String) {
        initialized.await()
        val jsEngine = this.jsEngine ?: return
        try {
            val script = """
                if (typeof handleSDKEvent === 'function') { handleSDKEvent($eventJson); true; } else { false; }
            """.trimIndent()
            val result = jsEngine.execute(script)
            if (!reportJsErrorIfPresent(result, "sendSDKEvent") && result != true && result != "true") {
                log(VERBOSE) { "$LOG_PREFIX handleSDKEvent not defined, ignoring event: $eventJson" }
            }
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error sending SDK event: ${e.localizedMessage}" }
        }
    }

    suspend fun invokeTimerCallback(timerId: String) {
        initialized.await()
        val jsEngine = this.jsEngine ?: return
        try {
            val escapedId = timerId.replace("\\", "\\\\").replace("\"", "\\\"")
            val result = jsEngine.execute("__adapty_invoke_timer_callback__(\"$escapedId\")")
            reportJsErrorIfPresent(result, "timer callback '$timerId'")
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error invoking timer callback for '$timerId': ${e.localizedMessage}" }
        }
    }

    suspend fun invokeAlertCallback(callbackId: String, response: Map<String, Any?>) {
        initialized.await()
        val jsEngine = this.jsEngine ?: return
        try {
            val escapedId = callbackId.replace("\\", "\\\\").replace("\"", "\\\"")
            val responseJson = gson.toJson(response)
            val result = jsEngine.execute("__adapty_invoke_alert_callback__(\"$escapedId\", $responseJson)")
            reportJsErrorIfPresent(result, "alert callback '$callbackId'")
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error invoking alert callback for '$callbackId': ${e.localizedMessage}" }
        }
    }

    suspend fun invokePurchaseCallback(callbackId: String, response: Map<String, Any?>) {
        initialized.await()
        val jsEngine = this.jsEngine ?: return
        try {
            val escapedId = callbackId.replace("\\", "\\\\").replace("\"", "\\\"")
            val responseJson = gson.toJson(response)
            val result = jsEngine.execute("__adapty_invoke_purchase_callback__(\"$escapedId\", $responseJson)")
            reportJsErrorIfPresent(result, "purchase callback '$callbackId'")
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error invoking purchase callback for '$callbackId': ${e.localizedMessage}" }
        }
    }

    suspend fun invokeRestoreCallback(callbackId: String, response: Map<String, Any?>) {
        initialized.await()
        val jsEngine = this.jsEngine ?: return
        try {
            val escapedId = callbackId.replace("\\", "\\\\").replace("\"", "\\\"")
            val responseJson = gson.toJson(response)
            val result = jsEngine.execute("__adapty_invoke_restore_callback__(\"$escapedId\", $responseJson)")
            reportJsErrorIfPresent(result, "restore callback '$callbackId'")
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error invoking restore callback for '$callbackId': ${e.localizedMessage}" }
        }
    }

    suspend fun invokePermissionCallback(callbackId: String, response: Map<String, Any?>) {
        initialized.await()
        val jsEngine = this.jsEngine ?: return
        try {
            val escapedId = callbackId.replace("\\", "\\\\").replace("\"", "\\\"")
            val responseJson = gson.toJson(response)
            val result = jsEngine.execute("__adapty_invoke_permission_callback__(\"$escapedId\", $responseJson)")
            reportJsErrorIfPresent(result, "permission callback '$callbackId'")
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error invoking permission callback for '$callbackId': ${e.localizedMessage}" }
        }
    }

    fun close() {
        closed = true
        when (val js = jsEngine) {
            is JSEngineAndroidx -> js.close()
            is JSEngineWebView -> js.close()
        }
        jsEngine = null
    }

    private fun reportWebViewFallback(cause: Throwable) {
        if (!webViewFallbackReported.compareAndSet(false, true)) return
        runCatching {
            Dependencies.injectInternal<AnalyticsTracker>(named = "base").trackSystemEvent(
                AnalyticsEvent.InternalEventData.create(
                    eventName = "webview_js_engine_fallback",
                    error = cause.toString().take(200),
                )
            )
        }
    }

    private companion object {
        private val webViewFallbackReported = AtomicBoolean(false)
    }
}
