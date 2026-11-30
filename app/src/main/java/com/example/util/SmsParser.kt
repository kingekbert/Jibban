package com.example.util

import com.example.data.local.entity.SmsPatternEntity
import com.example.data.local.entity.TransactionType

data class ParsedSms(
    val bankName: String? = null,
    val transactionType: TransactionType? = null,   // EXPENSE or INCOME
    val amount: Long? = null,                       // amount in Rials (integer)
    val date: Long? = null,                         // timestamp
    val accountIdentifier: String? = null,          // account number or last 4 digits of card
    val rawDescription: String? = null,             // transaction type (قبض، حقوق، برداشت و...)
    val balance: Long? = null                       // remaining balance in Rials
)

object SmsParser {

    private val OTP_AND_NON_FINANCIAL_KEYWORDS = listOf(
        // OTP / dynamic password / verification / security alerts
        "رمز پویا",
        "رمز یکبار",
        "یکبار مصرف",
        "کد تایید",
        "کد تائید",
        "کد تاییدیه",
        "کد تائیدیه",
        "کد فعالسازی",
        "کد فعال سازی",
        "رمز اینترنتی",
        "رمز دوم",
        "کد ورود",
        "کد احراز",
        "کد صحت",
        "کد ثبت نام",
        "کد امنیتی",
        "رمز عبور",
        "کد بازیابی",
        "در اختیار دیگران قرار ندهید",
        "به کسی ندهید",
        "محرمانه",
        "verification code",
        "passcode",
        "cvv2",
        // Failed / declined / cancelled / insufficient balance notices (must not be imported as valid transactions)
        "تراکنش ناموفق",
        "عملیات ناموفق",
        "پرداخت ناموفق",
        "موفقیت امیز نبود",
        "موفقیت آمیز نبود",
        "انجام نشد",
        "عدم موجودی",
        "موجودی کافی نیست",
        "موجودی ناکافی",
        "خطا در انجام تراکنش",
        "لغو شد"
    )

    private val OTP_WORD_REGEX = Regex("""(?<![a-z0-9])otp(?![a-z0-9])""", RegexOption.IGNORE_CASE)

    /**
     * Normalizes Persian/Arabic characters, directional marks, and whitespace for reliable
     * keyword matching across all Iranian bank SMS formats.
     */
    fun normalizeForMatching(text: String): String {
        if (text.isBlank()) return ""
        return text
            .replace('ي', 'ی')
            .replace('ى', 'ی')
            .replace('ك', 'ک')
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ة', 'ه')
            .replace('\u200C', ' ')
            .replace(Regex("[\u0640\u064B-\u065F\u0670\u200E\u200F\u202A-\u202E\u2066-\u2069]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .lowercase()
    }

    /**
     * Returns true when an SMS is an OTP/dynamic password, verification/security alert,
     * or a failed/cancelled/insufficient-balance notice that must never be registered
     * as a completed financial transaction.
     */
    fun isNonTransactionOrOtpSms(text: String): Boolean {
        val normalized = normalizeForMatching(text)
        if (normalized.isEmpty()) return false
        if (OTP_AND_NON_FINANCIAL_KEYWORDS.any { normalized.contains(it) }) {
            return true
        }
        return OTP_WORD_REGEX.containsMatchIn(normalized)
    }

    /**
     * Parses an SMS message solely using learned patterns stored in the database.
     * Rejects OTP and non-financial/failed notices before pattern matching.
     * If no patterns exist or no pattern matches, returns ParsedSms with null values.
     */
    fun parse(
        smsText: String,
        patterns: List<SmsPatternEntity> = emptyList()
    ): ParsedSms {
        val cleanedText = cleanSharedText(smsText)
        if (cleanedText.isBlank() || patterns.isEmpty() || isNonTransactionOrOtpSms(cleanedText)) {
            return ParsedSms(null, null, null, null, null, null)
        }

        val matched = PatternMatcher.match(cleanedText, patterns)
        return matched ?: ParsedSms(null, null, null, null, null, null)
    }

    fun cleanSharedText(text: String): String {
        return PatternExtractor.cleanSharedText(text)
    }
}
