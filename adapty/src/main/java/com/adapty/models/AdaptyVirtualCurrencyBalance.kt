package com.adapty.models

/**
 * The balance of a virtual currency in a profile.
 *
 * @property[available] The amount of the currency the user can spend. Never negative.
 */
public class AdaptyVirtualCurrencyBalance internal constructor(
    public val available: Long,
) {

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as AdaptyVirtualCurrencyBalance

        return available == other.available
    }

    override fun hashCode(): Int = available.hashCode()

    override fun toString(): String = "AdaptyVirtualCurrencyBalance(available=$available)"
}
