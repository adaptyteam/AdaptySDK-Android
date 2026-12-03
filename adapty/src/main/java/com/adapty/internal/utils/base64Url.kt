package com.adapty.internal.utils

private const val BASE64_URL_ALPHABET =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

internal fun String.base64UrlEncoded(): String {
    val bytes = toByteArray(Charsets.UTF_8)
    val result = StringBuilder((bytes.size + 2) / 3 * 4)
    var i = 0
    while (i < bytes.size) {
        val b0 = bytes[i].toInt() and 0xFF
        val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else 0
        val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else 0
        result.append(BASE64_URL_ALPHABET[b0 shr 2])
        result.append(BASE64_URL_ALPHABET[((b0 and 0x03) shl 4) or (b1 shr 4)])
        if (i + 1 < bytes.size) result.append(BASE64_URL_ALPHABET[((b1 and 0x0F) shl 2) or (b2 shr 6)])
        if (i + 2 < bytes.size) result.append(BASE64_URL_ALPHABET[b2 and 0x3F])
        i += 3
    }
    return result.toString()
}
