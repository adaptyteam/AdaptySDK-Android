package com.adapty.ui.internal.text

import com.adapty.models.AdaptyPeriodUnit
import com.adapty.models.AdaptyPeriodUnit.DAY
import com.adapty.models.AdaptyPeriodUnit.MONTH
import com.adapty.models.AdaptyPeriodUnit.WEEK
import com.adapty.models.AdaptyPeriodUnit.YEAR
import java.math.BigDecimal
import java.math.MathContext

internal class PriceConverter {

    fun pricePer(
        amount: BigDecimal,
        unit: AdaptyPeriodUnit,
        numberOfUnits: Int,
        target: AdaptyPeriodUnit,
        repeatCount: Int = 1,
    ): BigDecimal? {
        val (numerator, denominator) = length(unit, target) ?: return null
        if (numberOfUnits <= 0 || repeatCount <= 0) return null
        val divisor = numerator.toBigDecimal() * numberOfUnits.toBigDecimal() * repeatCount.toBigDecimal()
        return amount.multiply(denominator.toBigDecimal()).divide(divisor, MathContext.DECIMAL128)
    }

    private fun length(unit: AdaptyPeriodUnit, target: AdaptyPeriodUnit): Pair<Int, Int>? =
        when (unit) {
            DAY -> when (target) {
                DAY -> 1 to 1
                WEEK -> 1 to 7
                MONTH -> 1 to 30
                YEAR -> 1 to 365
                else -> null
            }
            WEEK -> when (target) {
                DAY -> 7 to 1
                WEEK -> 1 to 1
                MONTH -> 7 to 30
                YEAR -> 1 to 52
                else -> null
            }
            MONTH -> when (target) {
                DAY -> 30 to 1
                WEEK -> 30 to 7
                MONTH -> 1 to 1
                YEAR -> 1 to 12
                else -> null
            }
            YEAR -> when (target) {
                DAY -> 365 to 1
                WEEK -> 52 to 1
                MONTH -> 12 to 1
                YEAR -> 1 to 1
                else -> null
            }
            else -> null
        }
}
