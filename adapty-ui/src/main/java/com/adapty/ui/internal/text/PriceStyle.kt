package com.adapty.ui.internal.text

import android.app.LocaleManager
import android.content.Context
import android.content.res.Resources
import android.os.Build
import androidx.core.os.ConfigurationCompat
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormatSymbols
import java.util.Locale

internal fun storeLocale(context: Context): Locale =
    systemLocale(context)
        ?: runCatching { ConfigurationCompat.getLocales(Resources.getSystem().configuration)[0] }.getOrNull()
        ?: Locale.getDefault()

private fun systemLocale(context: Context): Locale? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
    return runCatching { context.getSystemService(LocaleManager::class.java)?.systemLocales?.get(0) }.getOrNull()
}

internal class PriceGrouping(val separator: String, val size: Int) {

    fun separatorNextTo(decimalSeparator: String?): String =
        when {
            decimalSeparator == "." -> ","
            separator != decimalSeparator && separator in LANGUAGE_SEPARATORS -> separator
            decimalSeparator == "," -> "."
            else -> ","
        }

    companion object {

        val SIZES = listOf(3, 2)

        private val LANGUAGE_SEPARATORS = setOf(".", "\u00A0", "\u202F")

        fun of(language: String): PriceGrouping =
            PriceGrouping(DecimalFormatSymbols(Locale(language)).groupingSeparator.toString(), sizeIn(language))

        fun sizeIn(language: String): Int = if (language in LANGUAGES_WITH_GROUPS_OF_TWO) 2 else 3

        private val LANGUAGES_WITH_GROUPS_OF_TWO = setOf("as", "bn", "gu", "hi", "ne", "pa", "te")
    }
}

internal class PriceStyle private constructor(
    private val prefix: String,
    private val suffix: String,
    private val decimalSeparator: String?,
    private val grouping: PriceGrouping,
    private val fractionDigits: Int,
    private val zero: Int,
    val amount: BigDecimal,
) {

    class AmountParts(val amount: String, val integer: String, val fraction: String?)

    fun format(value: BigDecimal): String = prefix + amountParts(value).amount + suffix

    fun amountParts(value: BigDecimal): AmountParts {
        val digits = fractionDigits
        val scaled = value.abs().setScale(digits, RoundingMode.CEILING).unscaledValue().toString()
        val padded = "0".repeat(maxOf(0, digits + 1 - scaled.length)) + scaled

        val integer = StringBuilder(padded.dropLast(digits))
        var index = integer.length - 3
        while (index > 0) {
            integer.insert(index, grouping.separator)
            index -= grouping.size
        }
        val integerText = integer.toString().withDigits(zero)
        val fraction = if (digits > 0) padded.takeLast(digits).withDigits(zero) else null
        return AmountParts(integerText + (fraction?.let { decimalSeparator + it }.orEmpty()), integerText, fraction)
    }

    companion object {

        fun parse(
            formattedPrice: String,
            price: BigDecimal,
            languageGrouping: PriceGrouping,
        ): PriceStyle? {
            val first = formattedPrice.indexOfFirst { it.digitZero() != null }
            val last = formattedPrice.indexOfLast { it.digitZero() != null }
            if (first < 0) return null
            val zero = formattedPrice[first].digitZero() ?: return null

            val groups = mutableListOf(StringBuilder())
            val separators = mutableListOf<Char>()
            for (char in formattedPrice.substring(first, last + 1)) {
                val charZero = char.digitZero()
                if (charZero != null) {
                    if (charZero != zero) return null
                    groups.last().append(char)
                } else if (groups.last().isEmpty() || !char.isPriceSeparator()) {
                    return null
                } else {
                    separators.add(char)
                    groups.add(StringBuilder())
                }
            }
            val groupTexts = groups.map { it.toString() }

            val readings: List<Pair<Char?, List<Char>>> =
                if (separators.isNotEmpty())
                    listOf(separators.last() to separators.dropLast(1), null to separators)
                else
                    listOf(null to emptyList())

            for ((decimal, grouping) in readings) {
                val integerGroups = if (decimal == null) groupTexts else groupTexts.dropLast(1)
                val fraction = if (decimal == null) null else groupTexts.last()
                if (grouping.toSet().size > 1) continue
                val value = (integerGroups.joinToString("") + (fraction?.let { ".$it" }.orEmpty()))
                    .asciiDigits(zero)
                    .toBigDecimalOrNull()
                    ?: continue
                val fractionDigits = fraction?.length ?: 0
                val halfLastDigit = BigDecimal.ONE.movePointLeft(fractionDigits).divide(BigDecimal(2))
                if ((value - price).abs() > halfLastDigit) continue

                val decimalSeparator = decimal?.toString()
                val groupingSeparator = grouping.firstOrNull()?.toString()
                    ?: languageGrouping.separatorNextTo(decimalSeparator)
                return (listOf(languageGrouping.size) + PriceGrouping.SIZES)
                    .map { size ->
                        PriceStyle(
                            prefix = formattedPrice.substring(0, first),
                            suffix = formattedPrice.substring(last + 1),
                            decimalSeparator = decimalSeparator,
                            grouping = PriceGrouping(groupingSeparator, size),
                            fractionDigits = fractionDigits,
                            zero = zero,
                            amount = value,
                        )
                    }
                    .firstOrNull { it.format(value) == formattedPrice }
            }
            return null
        }

        private fun Char.digitZero(): Int? {
            if (Character.getType(this) != Character.DECIMAL_DIGIT_NUMBER.toInt()) return null
            val value = Character.digit(this, 10).takeIf { it >= 0 } ?: return null
            return code - value
        }

        private fun Char.isPriceSeparator(): Boolean = this in ".,'\u2019\u066B\u066C" || isWhitespace()

        private fun String.withDigits(zero: Int): String {
            if (zero == '0'.code) return this
            return map { if (it in '0'..'9') (zero + (it - '0')).toChar() else it }.joinToString("")
        }

        private fun String.asciiDigits(zero: Int): String {
            if (zero == '0'.code) return this
            return map { if (it.digitZero() == zero) ('0' + (it.code - zero)) else it }.joinToString("")
        }
    }
}
