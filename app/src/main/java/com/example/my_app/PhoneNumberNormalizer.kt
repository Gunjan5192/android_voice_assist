package com.example.my_app

import java.util.Locale

/**
 * Normalizes phone numbers for WhatsApp deep links and tel: URIs.
 * Defaults 10-digit numbers to +91 (India) when device country is IN or unspecified.
 */
object PhoneNumberNormalizer {

    data class NormalizedPhone(
        val e164: String,
        val whatsappDigits: String
    )

    fun normalize(raw: String, countryIso: String = Locale.getDefault().country): NormalizedPhone? {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return null

        val hasPlus = trimmed.startsWith("+")
        val digitsOnly = trimmed.replace(Regex("[^0-9]"), "")
        if (digitsOnly.length < 7) return null

        val isIndia = countryIso.isBlank() || countryIso.equals("IN", ignoreCase = true)

        val whatsappDigits = when {
            hasPlus -> digitsOnly
            isIndia && digitsOnly.length == 10 -> "91$digitsOnly"
            isIndia && digitsOnly.length == 11 && digitsOnly.startsWith("0") -> "91${digitsOnly.drop(1)}"
            else -> digitsOnly
        }

        if (whatsappDigits.length < 7 || whatsappDigits.length > 15) return null
        return NormalizedPhone(
            e164 = "+$whatsappDigits",
            whatsappDigits = whatsappDigits
        )
    }
}
