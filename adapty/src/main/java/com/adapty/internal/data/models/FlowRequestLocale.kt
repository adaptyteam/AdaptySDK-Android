package com.adapty.internal.data.models

import androidx.annotation.RestrictTo

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
internal sealed class FlowRequestLocale {

    object Unresolved : FlowRequestLocale()

    class Resolved(val locale: String?) : FlowRequestLocale()

    val value: String?
        get() = (this as? Resolved)?.locale

    fun acceptsCached(cachedLocale: String?): Boolean {
        if (cachedLocale == null) return true
        val locale = value ?: return false
        return locale == cachedLocale
    }

    override fun toString(): String = when (this) {
        Unresolved -> "Unresolved"
        is Resolved -> "Resolved($locale)"
    }
}
