@file:OptIn(InternalAdaptyApi::class)

package com.adapty.ui.internal.text

import com.adapty.internal.utils.InternalAdaptyApi
import com.adapty.ui.internal.utils.LOG_PREFIX
import com.adapty.ui.internal.utils.log
import com.adapty.utils.AdaptyLogLevel.Companion.WARN
import java.math.RoundingMode
import java.text.DateFormat
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
private const val DEFAULT_NUMBER_FORMAT = "%d"
private const val DEFAULT_TIMER_COMPONENT_FORMAT = "%01d"
private const val DEFAULT_TIMER_TOTAL_FORMAT = "%d"
private const val MAX_TIMER_SECONDS = 1e15
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3600L
private const val SECONDS_PER_DAY = 86400L

internal const val CONVERTER_PARAM_FORMAT = "format"
internal const val CONVERTER_PARAM_PATTERN = "pattern"
internal const val CONVERTER_PARAM_ROUNDING = "rounding"
internal const val CONVERTER_PARAM_DATE_STYLE = "date_style"
internal const val CONVERTER_PARAM_TIME_STYLE = "time_style"

internal data class ConverterSpec(
    val name: String,
    val params: Map<String, Any?>? = null,
)

internal sealed class NumberStyle {

    abstract fun format(value: Long): String
    abstract fun format(value: Double): String

    class Printf(private val format: PrintfFormat, locale: Locale) : NumberStyle() {
        private val decimalSeparator = DecimalFormatSymbols.getInstance(locale).decimalSeparator

        override fun format(value: Long): String = format.format(value, decimalSeparator)

        override fun format(value: Double): String = format.format(value, decimalSeparator)
    }

    class Pattern(private val formatter: DecimalFormat) : NumberStyle() {

        override fun format(value: Long): String = formatter.format(value)

        override fun format(value: Double): String = formatter.format(value)
    }

    internal companion object {
        private val ROUNDING_MODES = mapOf(
            "half_even" to RoundingMode.HALF_EVEN,
            "half_up" to RoundingMode.HALF_UP,
            "half_down" to RoundingMode.HALF_DOWN,
            "up" to RoundingMode.UP,
            "down" to RoundingMode.DOWN,
            "ceiling" to RoundingMode.CEILING,
            "floor" to RoundingMode.FLOOR,
        )

        fun fromParams(
            params: Map<String, Any?>?,
            locale: Locale,
            defaultFormat: String,
            integerOnly: Boolean,
            acceptsFormat: Boolean = true,
        ): NumberStyle {
            patternFromParams(params, locale)?.let { return it }
            val format = (params?.get(CONVERTER_PARAM_FORMAT) as? String)?.takeIf { acceptsFormat }
            val parsed = format?.let { PrintfFormat.parse(it, integerOnly) }
            if (format != null && parsed == null) {
                log(WARN) { "$LOG_PREFIX Invalid number format \"$format\", falling back to \"$defaultFormat\"" }
            }
            val printf = parsed ?: requireNotNull(PrintfFormat.parse(defaultFormat, integerOnly))
            return Printf(printf, locale)
        }

        private fun patternFromParams(params: Map<String, Any?>?, locale: Locale): Pattern? {
            val pattern = params?.get(CONVERTER_PARAM_PATTERN) as? String ?: return null
            val roundingName = params[CONVERTER_PARAM_ROUNDING] as? String
            val rounding = if (roundingName == null) RoundingMode.HALF_EVEN else ROUNDING_MODES[roundingName]
            if (rounding == null) {
                log(WARN) { "$LOG_PREFIX Invalid number rounding \"$roundingName\", falling back to the format" }
                return null
            }
            val formatter = if (pattern.isEmpty() || '¤' in pattern || pattern.count { it == ';' } > 1) {
                null
            } else {
                runCatching { DecimalFormat(pattern, DecimalFormatSymbols.getInstance(locale)) }.getOrNull()
            }
            if (formatter == null) {
                log(WARN) { "$LOG_PREFIX Invalid number pattern \"$pattern\", falling back to the format" }
                return null
            }
            formatter.roundingMode = rounding
            return Pattern(formatter)
        }
    }
}

internal sealed class TagConverter {

    abstract fun format(value: Any): String?

    class Number(private val style: NumberStyle) : TagConverter() {
        override fun format(value: Any): String? = when (value) {
            is Int, is Long, is Short, is Byte -> style.format((value as kotlin.Number).toLong())
            else -> value.coerceToDouble()?.let(style::format)
        }
    }

    class Percent(private val style: NumberStyle) : TagConverter() {
        override fun format(value: Any): String? {
            val fraction = value.coerceToDouble()?.coerceIn(0.0, 1.0) ?: return null
            return when (style) {
                is NumberStyle.Printf -> style.format(fraction * 100.0)
                is NumberStyle.Pattern -> style.format(fraction)
            }
        }
    }

    class DateTime private constructor(
        private val pattern: String?,
        private val dateStyle: Int,
        private val timeStyle: Int,
        private val locale: Locale,
    ) : TagConverter() {

        private val formatter: DateFormat? by lazy(LazyThreadSafetyMode.NONE) { buildFormatter() }

        override fun format(value: Any): String? {
            val date = when (value) {
                is Date -> value
                is Boolean -> return null
                is kotlin.Number -> Date(value.toLong())
                else -> return null
            }
            if (pattern == null && dateStyle == STYLE_NONE && timeStyle == STYLE_NONE) return ""
            val formatter = formatter ?: return null
            return runCatching { formatter.format(date) }.getOrNull()
        }

        private fun buildFormatter(): DateFormat? {
            if (pattern != null) {
                return runCatching { SimpleDateFormat(pattern, locale) }.getOrNull()
            }
            return when {
                dateStyle == STYLE_NONE -> DateFormat.getTimeInstance(timeStyle, locale)
                timeStyle == STYLE_NONE -> DateFormat.getDateInstance(dateStyle, locale)
                else -> DateFormat.getDateTimeInstance(dateStyle, timeStyle, locale)
            }
        }

        internal companion object Factory {
            internal const val STYLE_NONE = -1

            fun fromParams(params: Map<String, Any?>?, locale: Locale): DateTime {
                val pattern = params?.get(CONVERTER_PARAM_FORMAT) as? String
                if (pattern != null) {
                    return DateTime(pattern, STYLE_NONE, STYLE_NONE, locale)
                }
                return DateTime(
                    pattern = null,
                    dateStyle = parseStyle(params?.get(CONVERTER_PARAM_DATE_STYLE) as? String),
                    timeStyle = parseStyle(params?.get(CONVERTER_PARAM_TIME_STYLE) as? String),
                    locale = locale,
                )
            }

            private fun parseStyle(s: String?): Int = when (s) {
                "short" -> DateFormat.SHORT
                "medium" -> DateFormat.MEDIUM
                "long" -> DateFormat.LONG
                "full" -> DateFormat.FULL
                null, "none" -> STYLE_NONE
                else -> {
                    log(WARN) { "$LOG_PREFIX Unknown date/time style: \"$s\", falling back to \"none\"" }
                    STYLE_NONE
                }
            }
        }
    }

    class Timer(private val unit: TimerUnit, private val style: NumberStyle) : TagConverter() {
        override fun format(value: Any): String? {
            if (value is Boolean) return null
            val seconds = (value as? kotlin.Number)?.toDouble() ?: return null
            return style.format(unit.component(seconds.coerceIn(0.0, MAX_TIMER_SECONDS)))
        }
    }

    internal enum class TimerUnit(
        val converterName: String,
        val updatesPerSecond: Int,
        private val defaultFormat: String?,
        private val fixedFormat: String,
        val component: (seconds: Double) -> Long,
    ) {
        DAYS("days", 1, DEFAULT_TIMER_COMPONENT_FORMAT, "", { it.toLong() / SECONDS_PER_DAY }),
        HOURS("hours", 1, DEFAULT_TIMER_COMPONENT_FORMAT, "", { it.toLong() % SECONDS_PER_DAY / SECONDS_PER_HOUR }),
        MINUTES("minutes", 1, DEFAULT_TIMER_COMPONENT_FORMAT, "", { it.toLong() % SECONDS_PER_HOUR / SECONDS_PER_MINUTE }),
        SECONDS("seconds", 1, DEFAULT_TIMER_COMPONENT_FORMAT, "", { it.toLong() % SECONDS_PER_MINUTE }),
        DECISECONDS("deciseconds", 10, null, "%d", { (it * 10).toLong() % 10 }),
        CENTISECONDS("centiseconds", 100, null, "%02d", { (it * 100).toLong() % 100 }),
        MILLISECONDS("milliseconds", 120, null, "%03d", { (it * 1000).toLong() % 1000 }),
        TOTAL_DAYS("total_days", 1, DEFAULT_TIMER_TOTAL_FORMAT, "", { (it / SECONDS_PER_DAY).toLong() }),
        TOTAL_HOURS("total_hours", 1, DEFAULT_TIMER_TOTAL_FORMAT, "", { (it / SECONDS_PER_HOUR).toLong() }),
        TOTAL_MINUTES("total_minutes", 1, DEFAULT_TIMER_TOTAL_FORMAT, "", { (it / SECONDS_PER_MINUTE).toLong() }),
        TOTAL_SECONDS("total_seconds", 1, DEFAULT_TIMER_TOTAL_FORMAT, "", { it.toLong() }),
        TOTAL_MILLISECONDS("total_milliseconds", 120, DEFAULT_TIMER_TOTAL_FORMAT, "", { (it * 1000).toLong() });

        fun style(params: Map<String, Any?>?, locale: Locale): NumberStyle = NumberStyle.fromParams(
            params = params,
            locale = locale,
            defaultFormat = defaultFormat ?: fixedFormat,
            integerOnly = true,
            acceptsFormat = defaultFormat != null,
        )

        internal companion object {
            private val byName = values().associateBy { it.converterName }

            fun byName(name: String): TimerUnit? = byName[name]
        }
    }

    internal companion object {
        fun fromJson(spec: ConverterSpec, locale: Locale): TagConverter? {
            TimerUnit.byName(spec.name)?.let { return Timer(it, it.style(spec.params, locale)) }
            return when (spec.name) {
                "percent" -> Percent(numberStyle(spec.params, locale))
                "number" -> Number(numberStyle(spec.params, locale))
                "date_time" -> DateTime.fromParams(spec.params, locale)
                else -> {
                    log(WARN) { "$LOG_PREFIX Unsupported tag converter: \"${spec.name}\"" }
                    null
                }
            }
        }

        private fun numberStyle(params: Map<String, Any?>?, locale: Locale) =
            NumberStyle.fromParams(params, locale, DEFAULT_NUMBER_FORMAT, integerOnly = false)
    }
}

private fun Any.coerceToDouble(): Double? = when (this) {
    is Number -> toDouble()
    is Boolean -> if (this) 1.0 else 0.0
    is String -> toDoubleOrNull()
    else -> null
}
