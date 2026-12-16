@file:OptIn(InternalAdaptyApi::class)

package com.adapty.ui.internal.profile

import com.adapty.internal.utils.InternalAdaptyApi
import com.adapty.models.AdaptyProfile
import com.adapty.ui.AdaptyUI
import com.adapty.ui.internal.utils.LOG_PREFIX
import com.adapty.ui.internal.utils.LOG_PREFIX_ERROR
import com.adapty.ui.internal.utils.log
import com.adapty.utils.AdaptyLogLevel.Companion.ERROR
import com.adapty.utils.AdaptyLogLevel.Companion.VERBOSE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import java.util.WeakHashMap

internal class FlowProfileFeed(
    private val latestProfile: () -> AdaptyProfile?,
    private val balancesChanged: (AdaptyUI.FlowConfiguration) -> Unit,
) {

    private val lock = Any()
    private val configurations = WeakHashMap<AdaptyUI.FlowConfiguration, Unit>()

    fun register(config: AdaptyUI.FlowConfiguration) {
        synchronized(lock) {
            configurations[config] = Unit
            latestProfile()?.let { config.runtimeState.profileCache.update(it) }
        }
    }

    fun didLoadProfile(profile: AdaptyProfile) {
        val balances = profile.availableVirtualCurrencies()
        val changed = synchronized(lock) {
            configurations.keys.filter { it.runtimeState.profileCache.update(balances) }
        }
        log(VERBOSE) { "$LOG_PREFIX profile ${profile.profileId}: virtual currencies $balances, changed in ${changed.size} flow(s)" }
        changed.forEach(balancesChanged)
    }

    fun observe(profiles: Flow<AdaptyProfile>, scope: CoroutineScope): Job =
        scope.launch {
            profiles
                .catch { e -> log(ERROR) { "$LOG_PREFIX_ERROR profile updates stopped: ${e.localizedMessage}" } }
                .collect(::didLoadProfile)
        }
}
