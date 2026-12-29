package com.adapty.internal.data.cache

internal enum class VariationsSlot {
    TARGETED,

    DEFAULT_AUDIENCE;

    companion object {
        fun of(audience: VariationsAudience?) = if (audience != null) TARGETED else DEFAULT_AUDIENCE
    }
}
