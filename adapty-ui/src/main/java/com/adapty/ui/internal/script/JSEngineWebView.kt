@file:OptIn(InternalAdaptyApi::class)

package com.adapty.ui.internal.script

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Looper
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.adapty.internal.utils.InternalAdaptyApi
import com.adapty.ui.internal.utils.LOG_PREFIX
import com.adapty.ui.internal.utils.LOG_PREFIX_ERROR
import com.adapty.ui.internal.utils.log
import com.adapty.utils.AdaptyLogLevel.Companion.ERROR
import com.adapty.utils.AdaptyLogLevel.Companion.INFO
import com.adapty.utils.AdaptyLogLevel.Companion.WARN
import com.google.gson.Gson
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val BOOTSTRAP_ATTEMPT_TIMEOUT_MS = 20_000L
private const val BOOTSTRAP_MAX_ATTEMPTS = 2
private const val BOOTSTRAP_POLL_INTERVAL_MS = 20L

private const val BOOTSTRAP_PROBE_RESEND_MS = 1_000L

private const val EVALUATE_CALLBACK_TIMEOUT_MS = 120_000L

internal class JSEngineWebView(
    private val context: Context,
    private val jsActionBridge: JSActionBridge,
    private val gson: Gson,
    private val bootstrapAttemptTimeoutMs: Long = BOOTSTRAP_ATTEMPT_TIMEOUT_MS,
    private val bootstrapProbeResendMs: Long = BOOTSTRAP_PROBE_RESEND_MS,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    bgDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : JSEngine {

    private var webView: WebView? = null
    private var pollJob: Job? = null
    private val callbackWaits = CallbackWaits()

    private val bgScope = CoroutineScope(bgDispatcher + SupervisorJob())

    var onPageLost: (() -> Unit)? = null

    var onRendererGone: (suspend () -> Unit)? = null

    private val pages = PageGenerations()

    @Volatile private var started = false

    private fun createWebViewClient() = object : WebViewClient() {
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            val didCrash = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && detail.didCrash()
            val recover = started
            log(WARN) {
                "$LOG_PREFIX WebView render process gone (didCrash=$didCrash), " +
                    if (recover) "re-creating…" else "failing the start-up"
            }
            if (view === webView) {
                webView = null
                val deadPoller = pollJob
                callbackWaits.failAll(WebViewEngineException("WebView render process gone"))
                view.destroy()
                onPageLost?.invoke()
                if (recover) bgScope.launch { reinitialize(deadPoller) }
            }
            return true
        }
    }

    private suspend fun reinitialize(deadPoller: Job?) {
        deadPoller?.cancelAndJoin()
        try {
            if (!start(recovery = true)) {
                log(INFO) { "$LOG_PREFIX WebView already re-created after renderer death, recovery skipped" }
                return
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR WebView re-creation failed: ${e.localizedMessage}" }
            return
        }
        onRendererGone?.invoke()
        log(INFO) { "$LOG_PREFIX WebView re-created after renderer death" }
    }

    override suspend fun initialize() {
        start(recovery = false)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun start(recovery: Boolean): Boolean {
        var ownGeneration = 0
        val created = withContext(mainDispatcher) {
            webView?.let { current ->
                if (recovery) return@withContext null
                destroyWebView(current)
            }
            WebView(context).apply {
                settings.apply {
                    javaScriptEnabled = true
                    allowFileAccess = false
                    allowContentAccess = false
                    domStorageEnabled = false
                    databaseEnabled = false
                    setSupportMultipleWindows(false)
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    saveFormData = false
                }

                WebView.setWebContentsDebuggingEnabled(false)

                webViewClient = createWebViewClient()
            }.also {
                webView = it
                ownGeneration = startBootstrapLoad(it, replacing = null)!!
            }
        } ?: return false

        try {
            loadBootstrapPage(firstGeneration = ownGeneration) { ownGeneration = it }
        } catch (e: Throwable) {
            if (e !is BootstrapSupersededException) {
                withContext(NonCancellable + mainDispatcher) {
                    if (webView === created && pages.isLatest(ownGeneration)) destroyWebView(created)
                }
            }
            throw e
        }

        withContext(mainDispatcher) {
            if (webView !== created) throw WebViewEngineException("WebView went away before the start-up finished")
            if (!pages.isLatest(ownGeneration)) throw BootstrapSupersededException(ownGeneration)
            started = true
            startPollLoop()
        }
        return true
    }

    private suspend fun loadBootstrapPage(
        firstGeneration: Int? = null,
        onLoad: (generation: Int) -> Unit = {},
    ) = awaitBootstrapPage(
        load = { replacing ->
            if (replacing == null && firstGeneration != null) {
                firstGeneration
            } else {
                withContext(mainDispatcher) {
                    val wv = webView ?: throw WebViewEngineException("WebView is null")
                    startBootstrapLoad(wv, replacing)?.also(onLoad)
                }
            }
        },
        isReady = { generation ->
            withContext(mainDispatcher) { evaluateJavascriptSuspend(bootstrapReadyProbe(generation)) } == "true"
        },
        isLatest = pages::isLatest,
        attemptTimeoutMs = bootstrapAttemptTimeoutMs,
        probeResendMs = bootstrapProbeResendMs,
    )

    private fun startBootstrapLoad(wv: WebView, replacing: Int?): Int? = pages.startLoad(replacing) {
        wv.loadDataWithBaseURL("about:blank", bootstrapHtml(it), "text/html", "utf-8", null)
    }

    private fun startPollLoop() {
        pollJob?.cancel()
        pollJob = bgScope.launch {
            while (isActive) {
                try {
                    val msg = withContext(mainDispatcher) {
                        evaluateJavascriptSuspend(
                            "typeof __dequeueRpc === 'function' ? __dequeueRpc() : null",
                            timeoutMs = null,
                        )
                    }

                    if (!msg.isNullOrEmpty() && msg != "null") {
                        val cleaned = stripJsResult(msg)
                        withContext(mainDispatcher) {
                            jsActionBridge.handleRpc(cleaned) { promiseId, result, error ->
                                val script = buildString {
                                    append("_resolveJsPromise(")
                                    append(gson.toJson(promiseId))
                                    append(", ")
                                    if (error != null) {
                                        append("null, ${gson.toJson(error)}")
                                    } else {
                                        append("${gson.toJson(result)}, null")
                                    }
                                    append(");")
                                }
                                runBlocking(Dispatchers.Main) {
                                    try {
                                        webView?.evaluateJavascript(script) { _ -> }
                                    } catch (e: Exception) {
                                        log(ERROR) { "$LOG_PREFIX_ERROR Error resolving js promise: ${e.localizedMessage}" }
                                    }
                                }
                            }
                        }
                    }

                    delay(50)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    log(ERROR) { "$LOG_PREFIX_ERROR Polling error: ${t.localizedMessage}" }
                    delay(250)
                }
            }
        }
    }

    override suspend fun loadScript(script: String) {
        val injector = """
            (function(src) {
              window.__adaptyScriptOk = false;
              window.__adaptyLastScriptError = null;
              try {
                var parent = document.head || document.documentElement;
                if (!parent) return "script injection failed: the document has no root element";
                var s = document.createElement('script');
                s.textContent = src + "\n;window.__adaptyScriptOk = true;";
                parent.appendChild(s);
                s.remove();
              } catch (e) {
                return "script injection failed: " + e;
              }
              return window.__adaptyScriptOk ? true : String(window.__adaptyLastScriptError || "unknown top-level script error");
            })(${gson.toJson(script)});
        """.trimIndent()
        val result = withContext(mainDispatcher) {
            evaluateJavascriptSuspend(injector)
        }
        scriptLoadError(result, gson)?.let { throw IllegalStateException(it) }
    }

    override suspend fun execute(jsExpr: String): Any? {
        val wrapped = """
            (function() {
              function safeStringify(v) {
                try { return JSON.stringify(v) || "null"; }
                catch(e) { return JSON.stringify({ "$JS_ERROR_KEY": e.toString() }); }
              }
              try {
                const result = (0, eval)(${gson.toJson(jsExpr)});
                return safeStringify(result);
              } catch (e) {
                return safeStringify({ "$JS_ERROR_KEY": e.toString() });
              }
            })();
        """.trimIndent()

        return try {
            val raw = withContext(mainDispatcher) {
                evaluateJavascriptSuspend(wrapped)
            }
            val cleaned = stripJsResult(raw)
            if (cleaned == "null" || cleaned.isEmpty()) return null
            gson.fromJson(cleaned, Any::class.java)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error executing JS: '$jsExpr': ${e.localizedMessage}" }
            null
        }
    }

    override suspend fun put(name: String, value: Any) {
        val scriptValue = when (value) {
            is Number, is Boolean -> value.toString()
            is String, is Map<*, *>, is List<*> -> gson.toJson(value)
            else -> {
                log(WARN) { "$LOG_PREFIX Unsupported type for put: ${value::class.java.name}" }
                return
            }
        }
        val path = JSPathUtils.parsePath(name)
        val script = JSPathUtils.generateSetValueScript(path, scriptValue)
        withContext(mainDispatcher) {
            try {
                webView?.evaluateJavascript(script) { _ -> }
            } catch (e: Exception) {
                log(ERROR) { "$LOG_PREFIX_ERROR Error in put('$name'): ${e.localizedMessage}" }
            }
        }
    }

    override suspend fun has(name: String): Boolean {
        val path = JSPathUtils.parsePath(name)
        val script = JSPathUtils.generateHasScript(path)
        return try {
            val raw = withContext(mainDispatcher) {
                evaluateJavascriptSuspend(script)
            }
            val cleaned = stripJsResult(raw)
            cleaned == "true"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error checking has('$name'): ${e.localizedMessage}" }
            false
        }
    }

    override suspend fun get(name: String): Any? {
        val path = JSPathUtils.parsePath(name)
        val script = JSPathUtils.generateGetJsonScript(path)
        return try {
            val raw = withContext(mainDispatcher) {
                evaluateJavascriptSuspend(script)
            }
            val cleaned = stripJsResult(raw)
            if (cleaned == "null" || cleaned.isEmpty()) return null
            gson.fromJson(cleaned, Any::class.java)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log(ERROR) { "$LOG_PREFIX_ERROR Error getting '$name': ${e.localizedMessage}" }
            null
        }
    }

    override suspend fun reset() {
        pollJob?.cancelAndJoin()
        if (webView != null) {
            loadBootstrapPage()
            startPollLoop()
        } else {
            initialize()
        }
    }

    fun close() {
        pollJob?.cancel()
        bgScope.cancel()
        val destroy = { webView?.let(::destroyWebView) }
        if (Looper.myLooper() == Looper.getMainLooper()) destroy()
        else runBlocking(Dispatchers.Main) { destroy() }
    }

    private fun destroyWebView(view: WebView) {
        if (view === webView) {
            webView = null
            callbackWaits.failAll(WebViewEngineException("WebView destroyed"))
        }
        try {
            view.stopLoading()
            view.removeAllViews()
            view.destroy()
        } catch (e: Exception) {
            log(WARN) { "$LOG_PREFIX Error destroying webview: ${e.localizedMessage}" }
        }
    }

    private suspend fun evaluateJavascriptSuspend(
        script: String,
        timeoutMs: Long? = EVALUATE_CALLBACK_TIMEOUT_MS,
    ): String =
        callbackWaits.await<String>(timeoutMs) { callback ->
            val wv = webView ?: throw WebViewEngineException("WebView is null")
            wv.evaluateJavascript(script, ValueCallback<String> { result -> callback(result ?: "null") })
        }

    private fun stripJsResult(raw: String?): String {
        if (raw == null) return "null"
        if (raw.length >= 2 && raw.first() == '"' && raw.last() == '"') {
            return try {
                gson.fromJson(raw, String::class.java)
            } catch (e: Exception) {
                log(WARN) { "$LOG_PREFIX Failed to parse JS result as a JSON string: ${e.localizedMessage}" }
                raw
            }
        }
        return raw
    }

    private val setupScript = """
        // Make sure these are global bindings (use var)
        var __adaptyScriptOk = true;
        var __adaptyLastScriptError = null;
        window.addEventListener('error', function (e) {
          window.__adaptyLastScriptError = (e && e.message) ? e.message : 'unknown error';
        });
        var __rpcQueue = [];
        function postToHost(rpc) {
          try {
            var msg = (typeof rpc === 'string') ? rpc : JSON.stringify(rpc);
            __rpcQueue.push(msg);
          } catch (e) {
            __rpcQueue.push(JSON.stringify({ method: "logMessageFromJS", params: ["postToHost error: " + e.toString(), "ERROR"] }));
          }
        }
        function __dequeueRpc() {
          if (__rpcQueue.length > 0) {
            var m = __rpcQueue.shift();
            return m;
          }
          return null;
        }

        var _pendingPromises = {};
        var _promiseIdCounter = 0;

        function _resolveJsPromise(promiseId, result, error) {
          var p = _pendingPromises[promiseId];
          if (!p) return;
          try {
            if (error) p.reject(new Error(error));
            else p.resolve(result);
          } catch(e) {
            postToHost({ method: "logMessageFromJS", params: ["_resolveJsPromise error: " + e.toString(), "ERROR"] });
          }
          delete _pendingPromises[promiseId];
        }

        function logMessageFromJS(message, level) {
          postToHost({ method: 'logMessageFromJS', params: [message, level] });
        }

    """.trimIndent()

    private fun bootstrapHtml(generation: Int) = bootstrapPageHtml(setupScript, generation)
}

private fun bootstrapPageHtml(setupScript: String, generation: Int): String =
    "<html><head><script>\n$setupScript\nvar __adaptyPageGeneration = $generation;\n</script></head><body></body></html>"

private fun bootstrapReadyProbe(generation: Int): String =
    "window.__adaptyPageGeneration === $generation && !!document.documentElement"

internal suspend fun awaitBootstrapPage(
    load: suspend (replacing: Int?) -> Int?,
    isReady: suspend (generation: Int) -> Boolean,
    isLatest: (generation: Int) -> Boolean,
    attempts: Int = BOOTSTRAP_MAX_ATTEMPTS,
    attemptTimeoutMs: Long = BOOTSTRAP_ATTEMPT_TIMEOUT_MS,
    probeResendMs: Long = BOOTSTRAP_PROBE_RESEND_MS,
    pollIntervalMs: Long = BOOTSTRAP_POLL_INTERVAL_MS,
) {
    var generation: Int? = null
    val maxProbes = (attemptTimeoutMs / probeResendMs).coerceAtLeast(1)
    repeat(attempts) { attempt ->
        val current = load(generation) ?: throw BootstrapSupersededException(generation)
        generation = current
        val ready = withTimeoutOrNull(attemptTimeoutMs) {
            awaitReadyProbe(current, isReady, isLatest, maxProbes, probeResendMs, pollIntervalMs)
        }
        if (!isLatest(current)) throw BootstrapSupersededException(current)
        if (ready != null) return
        log(WARN) { "$LOG_PREFIX Bootstrap page $current not ready in $attemptTimeoutMs ms (attempt ${attempt + 1}/$attempts)" }
    }
    throw WebViewEngineException("WebView bootstrap page did not load in $attempts attempts")
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun awaitReadyProbe(
    generation: Int,
    isReady: suspend (generation: Int) -> Boolean,
    isLatest: (generation: Int) -> Boolean,
    maxProbes: Long,
    probeResendMs: Long,
    pollIntervalMs: Long,
): Unit = coroutineScope {
    val answers = Channel<Boolean>(Channel.UNLIMITED)
    var waiting = 0
    fun probe() {
        waiting++
        launch { answers.send(isReady(generation)) }
    }
    probe()
    var nextProbeInMs = probeResendMs
    while (true) {
        val answer = select<Boolean?> {
            answers.onReceive { it }
            onTimeout(nextProbeInMs) { null }
        }
        if (answer == true) break
        if (!isLatest(generation)) throw BootstrapSupersededException(generation)
        if (answer == false) {
            waiting--
            nextProbeInMs = pollIntervalMs
        } else {
            if (waiting < maxProbes) probe()
            nextProbeInMs = probeResendMs
        }
    }
    coroutineContext.cancelChildren()
}

internal class PageGenerations {
    @Volatile var latest = 0
        private set

    fun startLoad(replacing: Int?, load: (generation: Int) -> Unit): Int? {
        if (replacing != null && replacing != latest) return null
        return (++latest).also(load)
    }

    fun isLatest(generation: Int): Boolean = generation == latest
}

internal open class WebViewEngineException(message: String) : IllegalStateException(message)

internal class BootstrapSupersededException(generation: Int?) :
    WebViewEngineException("WebView bootstrap page $generation was superseded by a newer load")

internal class CallbackWaits {
    private val pending = mutableSetOf<CancellableContinuation<*>>()

    suspend fun <T : Any> await(timeoutMs: Long?, start: (callback: (T) -> Unit) -> Unit): T {
        if (timeoutMs == null) return awaitCallback(start)
        return withTimeoutOrNull(timeoutMs) { awaitCallback(start) }
            ?: throw WebViewEngineException("no WebView callback in $timeoutMs ms")
    }

    private suspend fun <T : Any> awaitCallback(start: (callback: (T) -> Unit) -> Unit): T =
        suspendCancellableCoroutine { cont ->
            synchronized(pending) { pending += cont }
            cont.invokeOnCancellation { synchronized(pending) { pending -= cont } }
            try {
                start { value ->
                    synchronized(pending) { pending -= cont }
                    if (cont.isActive) cont.resume(value)
                }
            } catch (e: Exception) {
                synchronized(pending) { pending -= cont }
                if (cont.isActive) cont.resumeWithException(e)
            }
        }

    fun failAll(cause: WebViewEngineException) {
        val waits = synchronized(pending) { pending.toList().also { pending.clear() } }
        waits.forEach { it.cancel(cause) }
    }
}

internal fun scriptLoadError(rawResult: String?, gson: Gson): String? {
    if (rawResult == "true") return null
    if (rawResult != null && rawResult.length >= 2 && rawResult.first() == '"' && rawResult.last() == '"') {
        val message = try {
            gson.fromJson(rawResult, String::class.java)
        } catch (e: Exception) {
            rawResult
        }
        return message.ifEmpty { "unknown script error" }
    }
    return "script injection returned no result ($rawResult)"
}
