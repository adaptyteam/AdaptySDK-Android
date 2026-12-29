@file:OptIn(InternalAdaptyApi::class)

package com.adapty.internal.utils

import androidx.annotation.RestrictTo
import com.adapty.errors.AdaptyError
import com.adapty.errors.AdaptyErrorCode
import com.adapty.utils.AdaptyLogLevel.Companion.ERROR
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
internal class AttributionHelper(
    private val gson: Gson,
) {

    fun toAttributionJson(attribution: Map<String, Any>): String {
        validate(attribution)
        return gson.toJson(attribution)
    }

    fun validateAttributionJson(attributionJson: String): String {
        val isJsonObject = runCatching {
            val reader = JsonReader(StringReader(attributionJson))
            gson.getAdapter(JsonElement::class.java).read(reader).isJsonObject && reader.peek() == JsonToken.END_DOCUMENT
        }.getOrDefault(false)
        if (!isJsonObject) throwWrongParamError("Attribution must be a valid JSON object")
        return attributionJson
    }

    private fun validate(value: Any?) {
        when (value) {
            null, is String, is Boolean -> Unit
            is Double -> if (!value.isFinite()) throwWrongParamError("Attribution values must not contain NaN or infinite numbers")
            is Float -> if (!value.isFinite()) throwWrongParamError("Attribution values must not contain NaN or infinite numbers")
            is Number -> Unit
            is Map<*, *> -> value.forEach { (key, nested) ->
                if (key !is String) throwWrongParamError("Attribution keys must be strings")
                validate(nested)
            }
            is Iterable<*> -> value.forEach(::validate)
            is Array<*> -> value.forEach(::validate)
            else -> throwWrongParamError("Attribution values must be JSON-compatible: strings, numbers, booleans, nulls, maps or lists; got ${value.javaClass.name}")
        }
    }

    private fun throwWrongParamError(message: String): Nothing {
        Logger.log(ERROR) { message }
        throw AdaptyError(
            message = message,
            adaptyErrorCode = AdaptyErrorCode.WRONG_PARAMETER
        )
    }
}
