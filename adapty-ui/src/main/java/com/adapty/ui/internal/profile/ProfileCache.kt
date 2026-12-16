package com.adapty.ui.internal.profile

import com.adapty.models.AdaptyProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class ProfileCache {

    private val _virtualCurrencies = MutableStateFlow<Map<String, Long>?>(null)

    val virtualCurrencies: StateFlow<Map<String, Long>?> = _virtualCurrencies.asStateFlow()

    fun update(virtualCurrencies: Map<String, Long>): Boolean =
        synchronized(this) {
            if (_virtualCurrencies.value == virtualCurrencies) return false
            _virtualCurrencies.value = virtualCurrencies
            true
        }

    fun update(profile: AdaptyProfile): Boolean = update(profile.availableVirtualCurrencies())
}

internal fun AdaptyProfile.availableVirtualCurrencies(): Map<String, Long> =
    virtualCurrencies.entries.associate { it.key to it.value.available }
