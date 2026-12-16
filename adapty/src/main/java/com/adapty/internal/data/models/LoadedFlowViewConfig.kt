package com.adapty.internal.data.models

import androidx.annotation.RestrictTo

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
internal data class LoadedFlowViewConfig(
    val rawConfig: Map<String, Any>,
    val requestLocale: FlowRequestLocale,
    val layoutId: String,
)
