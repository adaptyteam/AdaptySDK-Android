package com.adapty.ui.internal.script

internal class StartPayload private constructor(val js: String, val json: String) {

    companion object {
        fun of(value: Map<String, Any?>): StartPayload =
            StartPayload(JsLiteralWriter.write(value), JsLiteralWriter.writeJson(value))
    }
}
