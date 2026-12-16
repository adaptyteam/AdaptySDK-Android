package com.adapty.ui.internal.text

internal data class VirtualCurrencyTag(
    val currency: String,
    val field: Field?,
) {

    enum class Field(val raw: String) {
        AVAILABLE("AVAILABLE"),
    }

    fun value(balances: Map<String, Long>?): Long? = when (field) {
        Field.AVAILABLE -> balances?.get(currency)
        null -> null
    }

    companion object {
        const val PREFIX = "VC_"

        fun parse(tag: String): VirtualCurrencyTag? {
            if (!tag.startsWith(PREFIX)) return null
            val body = tag.substring(PREFIX.length)
            val separator = body.lastIndexOf(':')
            if (separator < 0) return VirtualCurrencyTag(body, Field.AVAILABLE)
            val rawField = body.substring(separator + 1)
            return VirtualCurrencyTag(body.substring(0, separator), Field.values().firstOrNull { it.raw == rawField })
        }
    }
}
