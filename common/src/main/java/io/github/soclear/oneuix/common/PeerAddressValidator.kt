package io.github.soclear.oneuix.common

object PeerAddressValidator {
    fun validIpv4(value: String?): String? {
        val parts = value?.trim()?.split('.') ?: return null
        if (parts.size != 4 || parts.any { it.isEmpty() || it.any { char -> char !in '0'..'9' } }) return null
        val numbers = parts.map { it.toIntOrNull() ?: return null }
        if (numbers.any { it !in 0..255 } || numbers[0] == 0 || numbers[0] == 127 || numbers[0] >= 224) return null
        return numbers.joinToString(".")
    }
}
