@file:OptIn(InternalAdaptyApi::class)

package com.adapty.ui.internal.text

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.adapty.internal.utils.InternalAdaptyApi
import com.adapty.internal.utils.PriceFormatter
import com.adapty.models.AdaptyPaywallProduct
import com.adapty.models.AdaptyPeriodUnit
import com.adapty.models.AdaptyPeriodUnit.DAY
import com.adapty.models.AdaptyPeriodUnit.MONTH
import com.adapty.models.AdaptyPeriodUnit.WEEK
import com.adapty.models.AdaptyPeriodUnit.YEAR
import com.adapty.models.AdaptyProductDiscountPhase
import com.adapty.models.AdaptyProductDiscountPhase.PaymentMode
import com.adapty.ui.AdaptyUI
import com.adapty.ui.AdaptyUI.FlowConfiguration.RichText
import com.adapty.ui.internal.mapping.element.Assets
import com.adapty.ui.internal.mapping.element.Products
import com.adapty.ui.internal.script.toJsStringValue
import com.adapty.ui.internal.ui.element.BaseTextElement.Attributes
import com.adapty.ui.internal.utils.LOG_PREFIX
import com.adapty.ui.internal.utils.firstDiscountOfferOrNull
import com.adapty.ui.internal.utils.log
import com.adapty.ui.listeners.AdaptyUiTagResolver
import com.adapty.utils.AdaptyLogLevel.Companion.VERBOSE
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.util.Currency
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal enum class MissingTagKind { UNKNOWN_TAG, EMPTY_VARIABLE }

internal class TagResolver(
    private val priceFormatter: PriceFormatter,
    private val priceConverter: PriceConverter,
    var customTagResolver: AdaptyUiTagResolver,
    private val storeLocale: Locale,
    private val missingTagHandler: ((tag: String, kind: MissingTagKind) -> String?)? = null,
) {

    var virtualCurrencies: StateFlow<Map<String, Long>?> by mutableStateOf(NO_VIRTUAL_CURRENCIES)

    @Composable
    fun tryResolveInlineTag(
        item: RichText.Item.Tag,
        tagValues: Map<String, TagValueSource>?,
        textElementAttrs: Attributes?,
        assets: Assets,
        locale: Locale,
        literalOnly: Boolean,
    ): StringWrapper.Str? {
        val source = tagValues?.get(item.tag) ?: return null
        if ((source is TagValueSource.Literal) != literalOnly) return null
        val text = source.resolve()?.let { rawValue ->
            val skipConverter = source is TagValueSource.Binding && rawValue is String
            val converter = if (skipConverter) null else resolveConverter(item, source.defaultConverter, locale)
            if (converter != null) converter.format(rawValue) else rawValue.toJsStringValue()
        } ?: run {
            val kind = if (source is TagValueSource.Binding) MissingTagKind.EMPTY_VARIABLE else MissingTagKind.UNKNOWN_TAG
            missingTagHandler?.invoke(item.tag, kind)
        } ?: ""
        return StringWrapper.Str(text, item.attrs?.let { ComposeTextAttrs.from(it, textElementAttrs, assets) }, item.actions)
    }

    private val converters = HashMap<Pair<ConverterSpec, Locale>, TagConverter?>()

    private fun resolveConverter(
        item: RichText.Item.Tag,
        defaultConverter: ConverterSpec?,
        locale: Locale,
    ): TagConverter? {
        val name = item.converterName ?: defaultConverter?.name ?: return null
        val params = if (item.converterName != null) {
            item.converterParams
        } else {
            mergeParams(defaultConverter?.params, item.converterParams)
        }
        val key = ConverterSpec(name, params) to locale
        return converters.getOrPut(key) { TagConverter.fromJson(key.first, locale) }
    }

    private fun mergeParams(
        base: Map<String, Any?>?,
        override: Map<String, Any?>?,
    ): Map<String, Any?>? = when {
        base.isNullOrEmpty() -> override
        override.isNullOrEmpty() -> base
        else -> base + override
    }

    @Composable
    fun tryResolveProductTag(
        item: RichText.Item.Tag,
        productId: String?,
        textElementAttrs: Attributes?,
        assets: Assets,
        products: Products,
    ): StringWrapper.Str? {
        if (item.tag !in ProductTags.all)
            return null
        val product = products[productId.orEmpty()] ?: return StringWrapper.PRODUCT_NOT_FOUND
        val firstDiscountOfferIfExists = product.firstDiscountOfferOrNull()
        val text = when (item.tag) {
            ProductTags.title -> product.localizedTitle
            ProductTags.description -> product.localizedDescription
            ProductTags.price -> product.price.localizedString
            ProductTags.priceAmount -> priceAmountParts(product.price).amount
            ProductTags.priceAmountInteger -> priceAmountParts(product.price).integer
            ProductTags.priceAmountFraction -> priceAmountParts(product.price).fraction
            ProductTags.billingPrice -> product.price.localizedString
            ProductTags.billingPriceAmount -> priceAmountParts(product.price).amount
            ProductTags.billingPriceAmountInteger -> priceAmountParts(product.price).integer
            ProductTags.billingPriceAmountFraction -> priceAmountParts(product.price).fraction
            ProductTags.currencyCode -> product.price.currencyCode
            ProductTags.currencySymbol -> product.price.currencySymbol
            ProductTags.subscriptionPeriod -> product.subscriptionDetails?.localizedSubscriptionPeriod
            ProductTags.billingPeriod -> product.subscriptionDetails?.localizedSubscriptionPeriod
            ProductTags.pricePerDay -> createPricePerPeriodText(product, DAY)
            ProductTags.pricePerWeek -> createPricePerPeriodText(product, WEEK)
            ProductTags.pricePerMonth -> createPricePerPeriodText(product, MONTH)
            ProductTags.pricePerYear -> createPricePerPeriodText(product, YEAR)
            ProductTags.offerPrice -> firstDiscountOfferIfExists?.price?.localizedString
            ProductTags.offerPeriod -> firstDiscountOfferIfExists?.localizedSubscriptionPeriod
            ProductTags.offerNumberOfPeriods -> firstDiscountOfferIfExists?.localizedNumberOfPeriods
            ProductTags.offerPricePerDay -> createOfferPricePerPeriodText(product, firstDiscountOfferIfExists, DAY)
            ProductTags.offerPricePerWeek -> createOfferPricePerPeriodText(product, firstDiscountOfferIfExists, WEEK)
            ProductTags.offerPricePerMonth -> createOfferPricePerPeriodText(product, firstDiscountOfferIfExists, MONTH)
            ProductTags.offerPricePerYear -> createOfferPricePerPeriodText(product, firstDiscountOfferIfExists, YEAR)
            else -> ""
        }.orEmpty()
        return StringWrapper.Str(text, item.attrs?.let { ComposeTextAttrs.from(it, textElementAttrs, assets) }, item.actions)
    }

    private fun createPricePerPeriodText(product: AdaptyPaywallProduct, targetUnit: AdaptyPeriodUnit): String? {
        val subscriptionPeriod = product.subscriptionDetails?.subscriptionPeriod ?: return null
        if (subscriptionPeriod.unit == targetUnit && subscriptionPeriod.numberOfUnits == 1)
            return product.price.localizedString
        val pricePerPeriod = priceConverter.pricePer(
            shownAmount(product.price),
            subscriptionPeriod.unit,
            subscriptionPeriod.numberOfUnits,
            targetUnit,
        ) ?: return null
        return formatPricePerPeriod(product, pricePerPeriod)
    }

    private fun createOfferPricePerPeriodText(
        product: AdaptyPaywallProduct,
        offer: AdaptyProductDiscountPhase?,
        targetUnit: AdaptyPeriodUnit,
    ): String? {
        offer ?: return null
        val period = offer.subscriptionPeriod

        val effectiveAmount: BigDecimal
        val repeatCount: Int
        when (offer.paymentMode) {
            PaymentMode.FREE_TRIAL -> {
                effectiveAmount = BigDecimal.ZERO
                repeatCount = 1
            }
            PaymentMode.PAY_UPFRONT -> {
                effectiveAmount = shownAmount(offer.price)
                repeatCount = offer.numberOfPeriods
            }
            else -> {
                effectiveAmount = shownAmount(offer.price)
                repeatCount = 1
            }
        }
        val isOwnPeriod = period.unit == targetUnit && period.numberOfUnits == 1 && repeatCount == 1
        if (isOwnPeriod && offer.paymentMode != PaymentMode.FREE_TRIAL)
            return offer.price.localizedString

        val pricePerPeriod = priceConverter.pricePer(
            effectiveAmount,
            period.unit,
            period.numberOfUnits,
            targetUnit,
            repeatCount,
        ) ?: return null
        return formatPricePerPeriod(product, pricePerPeriod)
    }

    private fun formatPricePerPeriod(product: AdaptyPaywallProduct, value: BigDecimal): String =
        priceStyle(product.price)?.format(value)
            ?: priceFormatter.format(
                value.setScale(fallbackFractionDigits(product.price.currencyCode), RoundingMode.CEILING),
                product.price.localizedString,
            )

    private fun priceAmountParts(price: AdaptyPaywallProduct.Price): PriceStyle.AmountParts =
        priceStyle(price)?.let { style -> style.amountParts(style.amount) } ?: fallbackAmountParts(price)

    private fun fallbackAmountParts(price: AdaptyPaywallProduct.Price): PriceStyle.AmountParts {
        val fractionDigits = fallbackFractionDigits(price.currencyCode)
        val amount = price.amount.setScale(fractionDigits, RoundingMode.HALF_EVEN)
        val formatter = NumberFormat.getInstance(storeLocale)
        formatter.isGroupingUsed = true
        formatter.minimumFractionDigits = fractionDigits
        formatter.maximumFractionDigits = fractionDigits
        val text = formatter.format(amount)
        formatter.maximumFractionDigits = 0
        val integer = formatter.format(amount.setScale(0, RoundingMode.DOWN))
        val fraction = amount.abs().toPlainString().substringAfter('.', "").ifEmpty { null }
        return PriceStyle.AmountParts(text, integer, fraction)
    }

    private val priceStyles = HashMap<Pair<String, BigDecimal>, PriceStyle?>()

    private val languageGrouping: PriceGrouping by lazy { PriceGrouping.of(storeLocale.language) }

    private fun priceStyle(price: AdaptyPaywallProduct.Price): PriceStyle? {
        val key = price.localizedString to price.amount
        return priceStyles.getOrPut(key) {
            PriceStyle.parse(price.localizedString, price.amount, languageGrouping)
        }
    }

    private fun shownAmount(price: AdaptyPaywallProduct.Price): BigDecimal =
        priceStyle(price)?.amount ?: price.amount

    @Composable
    fun tryResolveVirtualCurrencyTag(
        item: RichText.Item.Tag,
        textElementAttrs: Attributes?,
        assets: Assets,
        locale: Locale,
        ignoreMissingCustomTag: Boolean,
    ): StringWrapper.Str? {
        val tag = VirtualCurrencyTag.parse(item.tag) ?: return null
        val balances by virtualCurrencies.collectAsState()
        val text = tag.text(item, balances) { resolveConverter(item, null, locale) }
            ?: return tryResolveMissingTag(item, textElementAttrs, assets, ignoreMissingCustomTag)
        return StringWrapper.Str(text, item.attrs?.let { ComposeTextAttrs.from(it, textElementAttrs, assets) }, item.actions)
    }

    @Composable
    fun tryResolveCustomTagOrNull(
        item: RichText.Item.Tag,
        textElementAttrs: Attributes?,
        assets: Assets,
    ): StringWrapper.Str? {
        val text = customTagResolver.replacement(item.tag) ?: return null
        return StringWrapper.Str(text, item.attrs?.let { ComposeTextAttrs.from(it, textElementAttrs, assets) }, item.actions)
    }

    @Composable
    fun tryResolveMissingTag(
        item: RichText.Item.Tag,
        textElementAttrs: Attributes?,
        assets: Assets,
        ignoreMissingCustomTag: Boolean,
    ): StringWrapper.Str {
        if (!ignoreMissingCustomTag)
            return StringWrapper.CUSTOM_TAG_NOT_FOUND
        missingTagHandler?.invoke(item.tag, MissingTagKind.UNKNOWN_TAG)?.let { placeholder ->
            return StringWrapper.Str(placeholder, item.attrs?.let { ComposeTextAttrs.from(it, textElementAttrs, assets) }, item.actions)
        }
        return StringWrapper.EMPTY
    }
}

internal fun AdaptyUI.FlowConfiguration.TextItem.toPlainText(
    customTagResolver: AdaptyUiTagResolver,
    locale: Locale,
    virtualCurrencies: Map<String, Long>?,
): String? =
    value.toPlainText(customTagResolver, locale, virtualCurrencies, ignoreMissingCustomTag = fallback == null)
        ?: fallback?.toPlainText(customTagResolver, locale, virtualCurrencies, ignoreMissingCustomTag = true)

private fun RichText.toPlainText(
    customTagResolver: AdaptyUiTagResolver,
    locale: Locale,
    virtualCurrencies: Map<String, Long>?,
    ignoreMissingCustomTag: Boolean,
): String? {
    val result = StringBuilder()
    for (item in items) {
        when (item) {
            is RichText.Item.Text -> result.append(item.text)
            is RichText.Item.Image -> Unit
            is RichText.Item.Tag -> {
                val virtualCurrencyTag = VirtualCurrencyTag.parse(item.tag)
                val replacement = if (virtualCurrencyTag != null) {
                    virtualCurrencyTag.text(item, virtualCurrencies) {
                        item.converterName?.let { TagConverter.fromJson(ConverterSpec(it, item.converterParams), locale) }
                    }
                } else {
                    customTagResolver.replacement(item.tag)
                }
                when {
                    replacement != null -> result.append(replacement)
                    item.tag in ProductTags.all -> return null
                    !ignoreMissingCustomTag -> return null
                }
            }
        }
    }
    return result.toString().takeIf { it.isNotEmpty() }
}

private fun VirtualCurrencyTag.text(
    item: RichText.Item.Tag,
    balances: Map<String, Long>?,
    converter: () -> TagConverter?,
): String? {
    val value = value(balances) ?: run {
        val reason = when {
            field == null -> "unknown field"
            balances == null -> "virtual currencies unknown"
            else -> "no such virtual currency"
        }
        log(VERBOSE) { "$LOG_PREFIX tag ${item.tag} unresolved: $reason" }
        return null
    }
    val tagConverter = converter()
    return if (tagConverter != null) tagConverter.format(value) else value.toString()
}

private object ProductTags {
    const val title = "TITLE"
    const val description = "DESCRIPTION"
    const val price = "PRICE"
    const val priceAmount = "PRICE_AMOUNT"
    const val priceAmountInteger = "PRICE_AMOUNT_INTEGER"
    const val priceAmountFraction = "PRICE_AMOUNT_FRACTION"
    const val billingPrice = "BIL_PRICE"
    const val billingPriceAmount = "BIL_PRICE_AMT"
    const val billingPriceAmountInteger = "BIL_PRICE_AMT_INT"
    const val billingPriceAmountFraction = "BIL_PRICE_AMT_FRC"
    const val currencyCode = "CURRENCY_CODE"
    const val currencySymbol = "CURRENCY_SYMBOL"
    const val subscriptionPeriod = "SUBSCRIPTION_PERIOD"
    const val billingPeriod = "BIL_PERIOD"
    const val pricePerDay = "PRICE_PER_DAY"
    const val pricePerWeek = "PRICE_PER_WEEK"
    const val pricePerMonth = "PRICE_PER_MONTH"
    const val pricePerYear = "PRICE_PER_YEAR"
    const val offerPrice = "OFFER_PRICE"
    const val offerPeriod = "OFFER_PERIOD"
    const val offerNumberOfPeriods = "OFFER_NUMBER_OF_PERIOD"
    const val offerPricePerDay = "OFFER_PRICE_PER_DAY"
    const val offerPricePerWeek = "OFFER_PRICE_PER_WEEK"
    const val offerPricePerMonth = "OFFER_PRICE_PER_MONTH"
    const val offerPricePerYear = "OFFER_PRICE_PER_YEAR"

    val all = setOf(
        title,
        description,
        price,
        priceAmount,
        priceAmountInteger,
        priceAmountFraction,
        billingPrice,
        billingPriceAmount,
        billingPriceAmountInteger,
        billingPriceAmountFraction,
        currencyCode,
        currencySymbol,
        subscriptionPeriod,
        billingPeriod,
        pricePerDay,
        pricePerWeek,
        pricePerMonth,
        pricePerYear,
        offerPrice,
        offerPeriod,
        offerNumberOfPeriods,
        offerPricePerDay,
        offerPricePerWeek,
        offerPricePerMonth,
        offerPricePerYear,
    )
}

private val FALLBACK_FRACTION_DIGITS = mapOf("COP" to 0, "HUF" to 0, "IDR" to 0, "RSD" to 2)

private fun fallbackFractionDigits(currencyCode: String): Int =
    FALLBACK_FRACTION_DIGITS[currencyCode]
        ?: runCatching { Currency.getInstance(currencyCode).defaultFractionDigits }.getOrNull()?.takeIf { it >= 0 }
        ?: 2

private val NO_VIRTUAL_CURRENCIES: StateFlow<Map<String, Long>?> = MutableStateFlow(null)
