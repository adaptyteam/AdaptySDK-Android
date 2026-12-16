package com.adapty.internal.utils

import android.net.Uri
import androidx.annotation.RestrictTo
import com.adapty.errors.AdaptyError
import com.adapty.errors.AdaptyErrorCode
import com.adapty.internal.data.cache.CacheRepository
import com.adapty.models.AdaptyFlowPaywall
import com.adapty.models.AdaptyPaywallProduct
import com.adapty.models.AdaptyProductDiscountPhase
import java.util.Locale

@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
internal class WebPaywallUrlCreator(
    private val cacheRepository: CacheRepository,
) {

    fun create(product: AdaptyPaywallProduct): Uri {
        val webPurchaseUrl = product.webPurchaseUrl
            ?: throw AdaptyError(
                message = "Web purchase URL is missing",
                adaptyErrorCode = AdaptyErrorCode.WRONG_PARAMETER
            )
        return buildUri(webPurchaseUrl, product.variationId, product)
    }

    fun create(paywall: AdaptyFlowPaywall): Uri {
        val webPurchaseUrl = paywall.webPurchaseUrl
            ?: throw AdaptyError(
                message = "Web purchase URL is missing",
                adaptyErrorCode = AdaptyErrorCode.WRONG_PARAMETER
            )
        return buildUri(webPurchaseUrl, paywall.variationId, null)
    }

    private fun buildUri(
        webPurchaseUrl: String,
        variationId: String,
        product: AdaptyPaywallProduct?,
    ): Uri {
        if (!isValidWebPurchaseUrl(webPurchaseUrl)) {
            throw AdaptyError(
                message = "Failed decoding web paywall url: $webPurchaseUrl",
                adaptyErrorCode = AdaptyErrorCode.DECODING_FAILED
            )
        }
        return Uri.parse(webPurchaseUrl)
            .buildUpon()
            .apply {
                appendQueryParameter("adapty_profile_id", cacheRepository.getProfileId())
                appendQueryParameter("adapty_variation_id", variationId)

                product?.let {
                    appendQueryParameter("adapty_product_id", product.payloadData.adaptyProductId)
                    appendQueryParameter("adapty_chosen_product_idx", "${product.payloadData.paywallProductIndex}")

                    product.subscriptionDetails?.introductoryOfferPhases?.firstOrNull()?.let { offer ->
                        appendQueryParameter("adapty_offer_category", "introductory")
                        appendQueryParameter(
                            "adapty_offer_type",
                            when (offer.paymentMode) {
                                AdaptyProductDiscountPhase.PaymentMode.FREE_TRIAL -> "free_trial"
                                AdaptyProductDiscountPhase.PaymentMode.PAY_AS_YOU_GO -> "pay_as_you_go"
                                AdaptyProductDiscountPhase.PaymentMode.PAY_UPFRONT -> "pay_up_front"
                                AdaptyProductDiscountPhase.PaymentMode.UNKNOWN -> "unknown"
                            },
                        )
                        appendQueryParameter(
                            "adapty_offer_period_units",
                            offer.subscriptionPeriod.unit.name.lowercase(Locale.ENGLISH),
                        )
                        appendQueryParameter("adapty_offer_number_of_units", "${offer.subscriptionPeriod.numberOfUnits}")
                    }
                }
            }
            .build()
    }
}

internal fun isValidWebPurchaseUrl(url: String): Boolean {
    val schemeEnd = url.indexOf(':')
    if (schemeEnd <= 0) return false
    val scheme = url.substring(0, schemeEnd)
    if (!URL_SCHEME_REGEX.matches(scheme)) return false

    if (!scheme.equals("http", ignoreCase = true) && !scheme.equals("https", ignoreCase = true)) {
        return true
    }
    val rest = url.substring(schemeEnd + 1)
    if (!rest.startsWith("//")) return false
    val authority = rest.substring(2).takeWhile { it != '/' && it != '?' && it != '#' }
    val hostAndPort = authority.substringAfterLast('@')
    val host = if (hostAndPort.startsWith('[')) {
        hostAndPort.substring(1).substringBefore(']', missingDelimiterValue = "")
    } else {
        hostAndPort.substringBefore(':')
    }
    return host.isNotEmpty() && host.none { it.isWhitespace() }
}

private val URL_SCHEME_REGEX = Regex("[A-Za-z][A-Za-z0-9+.-]*")
