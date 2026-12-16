@file:OptIn(InternalAdaptyApi::class)

package com.adapty.internal.domain

import androidx.annotation.RestrictTo
import com.adapty.errors.AdaptyError
import com.adapty.errors.AdaptyErrorCode
import com.adapty.internal.data.cache.CacheRepository
import com.adapty.internal.data.cloud.CloudRepository
import com.adapty.internal.data.models.DeviceInfo
import com.adapty.internal.data.models.FlowRequestLocale
import com.adapty.internal.data.models.LoadedFlowViewConfig
import com.adapty.internal.utils.DeviceInfoResolver
import com.adapty.internal.utils.FlowMapper
import com.adapty.internal.utils.INF_PLACEMENT_TIMEOUT_MILLIS
import com.adapty.internal.utils.InternalAdaptyApi
import com.adapty.internal.utils.PLACEMENT_TIMEOUT_MILLIS_SHIFT
import com.adapty.internal.utils.TimeoutException
import com.adapty.internal.utils.timeout
import com.adapty.models.AdaptyFlow
import com.adapty.models.AdaptyPlacementFetchPolicy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flattenConcat
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
internal class FlowInteractor(
    private val flowFetcher: BasePlacementFetcher,
    private val flowMapper: FlowMapper,
    private val authInteractor: AuthInteractor,
    private val cloudRepository: CloudRepository,
    private val cacheRepository: CacheRepository,
    private val deviceInfoResolver: DeviceInfoResolver,
) {

    fun getFlow(placementId: String, fetchPolicy: AdaptyPlacementFetchPolicy, loadTimeout: Int): Flow<AdaptyFlow> =
        flowFetcher.fetchFlow(placementId, fetchPolicy, loadTimeout)
            .map { flow -> flowMapper.map(flow) }

    fun getFlowUntargeted(placementId: String, fetchPolicy: AdaptyPlacementFetchPolicy): Flow<AdaptyFlow> =
        flowFetcher.fetchFlowUntargeted(placementId, fetchPolicy)
            .map { flow -> flowMapper.map(flow) }

    fun preloadFlow(placementId: String, loadTimeout: Int): Flow<Unit> =
        flowFetcher.preloadFlow(placementId, loadTimeout)

    fun preloadFlowUntargeted(placementId: String): Flow<Unit> =
        flowFetcher.preloadFlowUntargeted(placementId)

    fun getViewConfiguration(
        flow: AdaptyFlow,
        loadTimeout: Int,
        customLayoutId: String? = null,
        deviceInfoOverride: DeviceInfo? = null,
        resolveRequestLocale: suspend (locales: List<String>, defaultLocale: String?) -> String?,
    ): Flow<LoadedFlowViewConfig> {
        val layoutsConfiguration = flow.layoutsConfiguration ?: return noViewConfigurationError()
        val flowLayout = try {
            layoutsConfiguration.getLayout(deviceInfoOverride ?: deviceInfoResolver.current(), customLayoutId)
        } catch (e: AdaptyError) {
            return flow { throw e }
        } ?: return noViewConfigurationError()
        val versionId = flowLayout.versionId
        val layoutId = flowLayout.id

        flow.viewConfig?.let { embeddedConfig ->
            return flowOf(LoadedFlowViewConfig(wrapViewConfigIfNeeded(embeddedConfig, versionId), FlowRequestLocale.Unresolved, layoutId))
        }

        return flow {
            val locales = layoutsConfiguration.locales
            val requestLocale = if (locales != null) {
                FlowRequestLocale.Resolved(resolveRequestLocale(locales, layoutsConfiguration.defaultLocale))
            } else {
                FlowRequestLocale.Unresolved
            }
            emitAll(
                loadViewConfiguration(flow.id, versionId, layoutId, requestLocale, loadTimeout)
                    .map { rawConfig -> LoadedFlowViewConfig(rawConfig, requestLocale, layoutId) }
            )
        }
    }

    private fun loadViewConfiguration(
        flowId: String,
        versionId: String,
        layoutId: String,
        requestLocale: FlowRequestLocale,
        loadTimeout: Int,
    ): Flow<Map<String, Any>> {
        val locale = requestLocale.value
        val isTestUser = cacheRepository.getProfile()?.isTestUser == true

        if (!isTestUser) {
            getLocalViewConfig(flowId, versionId, layoutId, requestLocale)?.let { localConfig ->
                return flowOf(wrapViewConfigIfNeeded(localConfig, versionId))
            }
        }

        val baseFlow = authInteractor.runWhenAuthDataSynced(
            call = {
                flow { emit(cloudRepository.getFlowViewConfigurationFallback(flowId, versionId, layoutId, locale).data) }
            },
        ).flattenConcat()

        return (if (loadTimeout == INF_PLACEMENT_TIMEOUT_MILLIS) {
            baseFlow
        } else {
            timeout(baseFlow, loadTimeout - PLACEMENT_TIMEOUT_MILLIS_SHIFT)
        })
            .catch { e ->
                if (e is AdaptyError && e.adaptyErrorCode == AdaptyErrorCode.DECODING_FAILED)
                    throw e
                if (e !is TimeoutException && e !is AdaptyError)
                    throw e
                emit(cloudRepository.getFlowViewConfiguration(flowId, versionId, layoutId, locale).data)
            }
            .catch { e ->
                if (!isTestUser || (e !is TimeoutException && e !is AdaptyError))
                    throw e
                emit(getLocalViewConfig(flowId, versionId, layoutId, requestLocale) ?: throw e)
            }
            .map { rawConfig ->
                cacheRepository.saveFlowViewConfig(flowId, versionId, layoutId, locale, rawConfig)
                wrapViewConfigIfNeeded(rawConfig, versionId)
            }
    }

    private fun <T> noViewConfigurationError(): Flow<T> = flow {
        throw AdaptyError(
            message = "View configuration has not been found for the requested flow",
            adaptyErrorCode = AdaptyErrorCode.WRONG_PARAMETER,
        )
    }

    private fun getLocalViewConfig(
        flowId: String,
        versionId: String,
        layoutId: String,
        requestLocale: FlowRequestLocale,
    ): Map<String, Any>? =
        cacheRepository.getFlowViewConfig(flowId, versionId, layoutId, requestLocale)
            ?: cacheRepository.getFlowViewConfigFallback(layoutId)

    private fun wrapViewConfigIfNeeded(
        rawConfig: Map<String, Any>,
        versionId: String,
    ): Map<String, Any> {
        val alreadyWrapped = rawConfig.containsKey(PAYWALL_BUILDER_CONFIG_KEY) ||
            (rawConfig[DATA_KEY] as? Map<*, *>)?.containsKey(PAYWALL_BUILDER_CONFIG_KEY) == true
        if (alreadyWrapped) return rawConfig

        return buildMap {
            put(PAYWALL_BUILDER_ID_KEY, versionId)
            put(PAYWALL_BUILDER_CONFIG_KEY, rawConfig)
        }
    }

    private companion object {
        const val DATA_KEY = "data"
        const val PAYWALL_BUILDER_ID_KEY = "paywall_builder_id"
        const val PAYWALL_BUILDER_CONFIG_KEY = "paywall_builder_config"
    }
}
