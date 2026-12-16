package com.adapty.ui.internal.text

import java.math.BigDecimal
import java.math.RoundingMode

internal class PrintfFormat private constructor(
    private val leftAlign: Boolean,
    private val plusSign: Boolean,
    private val spaceSign: Boolean,
    private val zeroPad: Boolean,
    private val width: Int,
    private val precision: Int?,
    val isInteger: Boolean,
) {

    fun format(value: Long, decimalSeparator: Char): String =
        if (isInteger) formatInteger(value) else formatFloat(value.toDouble(), decimalSeparator)

    fun format(value: Double, decimalSeparator: Char): String = when {
        !isInteger -> formatFloat(value, decimalSeparator)
        value.isNaN() -> "nan"
        else -> formatInteger(value.toLong())
    }

    private fun formatInteger(value: Long): String {
        var digits = value.toString().removePrefix("-")
        if (precision != null) {
            digits = if (precision == 0 && value == 0L) "" else digits.padStart(precision, '0')
        }
        return pad(signOf(value < 0), digits, zeroAllowed = precision == null)
    }

    private fun formatFloat(value: Double, decimalSeparator: Char): String {
        val negative = value < 0 || (value == 0.0 && 1.0 / value < 0)
        if (value.isNaN()) return pad(signOf(false), "nan", zeroAllowed = false)
        if (value.isInfinite()) return pad(signOf(negative), "inf", zeroAllowed = false)
        val rounded = BigDecimal(value).abs().setScale(precision ?: DEFAULT_PRECISION, RoundingMode.HALF_EVEN)
        val digits = rounded.toPlainString().let {
            if (decimalSeparator == '.') it else it.replace('.', decimalSeparator)
        }
        return pad(signOf(negative), digits, zeroAllowed = true)
    }

    private fun signOf(negative: Boolean): String = when {
        negative -> "-"
        plusSign -> "+"
        spaceSign -> " "
        else -> ""
    }

    private fun pad(sign: String, digits: String, zeroAllowed: Boolean): String {
        val fill = width - sign.length - digits.length
        if (fill <= 0) return sign + digits
        return when {
            leftAlign -> sign + digits + " ".repeat(fill)
            zeroPad && zeroAllowed -> sign + "0".repeat(fill) + digits
            else -> " ".repeat(fill) + sign + digits
        }
    }

    internal companion object {
        private const val DEFAULT_PRECISION = 6
        private const val MAX_FIELD = 100
        private val NUMBER_REGEX = Regex("^%([+\\-0 ]*)(\\d+)?(?:\\.(\\d+))?([df])$")

        fun parse(format: String, integerOnly: Boolean = false): PrintfFormat? {
            val match = NUMBER_REGEX.matchEntire(format) ?: return null
            val (flags, width, precision, conversion) = match.destructured
            if (integerOnly && conversion != "d") return null
            val widthValue = if (width.isEmpty()) 0 else width.toIntOrNull()?.takeIf { it <= MAX_FIELD } ?: return null
            val precisionValue = if (precision.isEmpty()) null else precision.toIntOrNull()?.takeIf { it <= MAX_FIELD } ?: return null
            return PrintfFormat(
                leftAlign = '-' in flags,
                plusSign = '+' in flags,
                spaceSign = ' ' in flags,
                zeroPad = '0' in flags,
                width = widthValue,
                precision = precisionValue,
                isInteger = conversion == "d",
            )
        }
    }
}
