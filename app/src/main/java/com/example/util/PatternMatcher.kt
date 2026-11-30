package com.example.util

import com.example.data.local.entity.ExtractedField
import com.example.data.local.entity.FieldType
import com.example.data.local.entity.SmsPatternEntity
import com.example.data.local.entity.TransactionType
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.time.LocalDateTime
import java.time.ZoneId

object PatternMatcher {

    private val gson = Gson()
    private val fieldListType = object : TypeToken<List<ExtractedField>>() {}.type

    const val MAX_FUTURE_DRIFT_MS: Long = 24L * 60L * 60L * 1000L
    const val MIN_VALID_SMS_TIMESTAMP_MS: Long = 1546300800000L // 2019-01-01T00:00:00Z
    private const val MIN_VALID_JALALI_YEAR = 1390
    private const val ONE_DAY_MS: Long = 24L * 60L * 60L * 1000L
    private const val THIRTY_DAYS_MS: Long = 30L * ONE_DAY_MS

    private const val MAX_REASONABLE_AMOUNT_RIALS = 100_000_000_000_000L

    private val INCOME_KEYWORDS = listOf(
        "واریز", "حقوق", "بستانکار", "افزایش", "دریافت", "سود", "واریزی"
    )
    private val REFUND_INCOME_KEYWORDS = listOf(
        "برگشت", "بازگشت", "استرداد", "عودت"
    )
    private val EXPENSE_KEYWORDS = listOf(
        "برداشت", "خرید", "قبض", "انتقال", "کسر", "بدهکار", "کاهش",
        "پرداخت", "حواله", "کارمزد", "پایا", "ساتنا", "شتاب", "قسط"
    )

    fun match(smsText: String, patterns: List<SmsPatternEntity>): ParsedSms? {
        if (smsText.isBlank() || patterns.isEmpty()) return null
        if (SmsParser.isNonTransactionOrOtpSms(smsText)) return null

        val currentTokens = PatternExtractor.extractParts(smsText)
        if (currentTokens.isEmpty()) return null

        val normalizedFullText = normalizePersian(smsText)
        val smsIsTomanOnly = (normalizedFullText.contains("تومان") || normalizedFullText.contains("تومن")) &&
            !normalizedFullText.contains("ریال") &&
            !normalizedFullText.contains("rial") &&
            !normalizedFullText.contains("irr")

        for (pattern in patterns) {
            if (!pattern.isActive) continue

            val rawSavedFields: List<ExtractedField> = try {
                gson.fromJson(pattern.extractedFields, fieldListType)
            } catch (e: Exception) {
                emptyList()
            }
            if (rawSavedFields.isEmpty()) continue

            val savedFields = normalizeSavedFields(rawSavedFields)

            // 1. Structure check: token count must match closely (at most difference of 1)
            val sizeDiff = currentTokens.size - savedFields.size
            if (kotlin.math.abs(sizeDiff) > 1) continue

            var bankName: String? = pattern.bankName
            var amount: Long? = null
            var txTypeFromTypeField: TransactionType? = null
            var txTypeFromSignField: TransactionType? = null
            var accountIdent: String? = null
            var hadAccountIdentField = false
            var dateStr: String? = null
            var yearStr: String? = null
            var monthStr: String? = null
            var dayStr: String? = null
            var timeStr: String? = null
            var hourStr: String? = null
            var minStr: String? = null
            var description: String? = null
            var balance: Long? = null
            var hasMatchingFailure = false

            // 2. Read each fieldType and map corresponding token with line-aware alignment when sizeDiff != 0
            for (i in savedFields.indices) {
                val savedField = savedFields[i]
                val fieldType = savedField.fieldType ?: FieldType.IGNORE
                if (fieldType == FieldType.IGNORE) continue

                val resolvedIndex = resolveTokenIndex(
                    savedIndex = i,
                    savedField = savedField,
                    fieldType = fieldType,
                    sizeDiff = sizeDiff,
                    currentTokens = currentTokens
                )
                if (resolvedIndex == null) {
                    hasMatchingFailure = true
                    break
                }
                val currentToken = currentTokens.getOrNull(resolvedIndex)
                if (currentToken == null) {
                    hasMatchingFailure = true
                    break
                }

                when (fieldType) {
                    FieldType.BANK_NAME -> {
                        bankName = currentToken.text
                    }
                    FieldType.ACCOUNT_IDENTIFIER -> {
                        hadAccountIdentField = true
                        val extractedIdent = convertToEnglish(currentToken.text).replace(Regex("""[^\d\.]"""), "")
                        if (extractedIdent.count { it.isDigit() } < 3) {
                            hasMatchingFailure = true
                            break
                        }
                        accountIdent = extractedIdent
                    }
                    FieldType.AMOUNT -> {
                        val multiplier = detectCurrencyMultiplierForToken(
                            tokens = currentTokens,
                            tokenIndex = resolvedIndex,
                            smsIsTomanOnly = smsIsTomanOnly
                        )
                        val parsedAmt = parseMonetaryAmount(
                            rawToken = currentToken.text,
                            multiplier = multiplier,
                            allowZero = false
                        )
                        if (parsedAmt != null && parsedAmt > 0L) {
                            amount = parsedAmt
                        } else {
                            // Expected valid monetary amount here; reject unrelated/non-numeric/card numbers
                            hasMatchingFailure = true
                            break
                        }
                    }
                    FieldType.TRANSACTION_TYPE -> {
                        val parsedType = parseTransactionDirection(currentToken.text, isSignField = false)
                        if (parsedType == null) {
                            hasMatchingFailure = true
                            break
                        }
                        if (txTypeFromTypeField != null && txTypeFromTypeField != parsedType) {
                            hasMatchingFailure = true
                            break
                        }
                        txTypeFromTypeField = parsedType
                    }
                    FieldType.SIGN -> {
                        val parsedSignType = parseTransactionDirection(currentToken.text, isSignField = true)
                        if (parsedSignType == null) {
                            hasMatchingFailure = true
                            break
                        }
                        if (txTypeFromSignField != null && txTypeFromSignField != parsedSignType) {
                            hasMatchingFailure = true
                            break
                        }
                        txTypeFromSignField = parsedSignType
                    }
                    FieldType.DATE_YEAR -> {
                        val digits = convertToEnglish(currentToken.text).filter { it.isDigit() }
                        val rawYear = digits.toIntOrNull()
                        val currentJalaliYear = JalaliDate.today().year
                        val normalizedYear = when {
                            rawYear == null -> null
                            digits.length == 2 -> if (rawYear >= 90) 1300 + rawYear else 1400 + rawYear
                            digits.length == 4 -> rawYear
                            else -> null
                        }
                        if (normalizedYear != null && normalizedYear in MIN_VALID_JALALI_YEAR..(currentJalaliYear + 1)) {
                            yearStr = normalizedYear.toString()
                        } else {
                            hasMatchingFailure = true
                            break
                        }
                    }
                    FieldType.DATE_MONTH -> {
                        val digits = convertToEnglish(currentToken.text).filter { it.isDigit() }
                        val parsedMonth = digits.toIntOrNull()
                        if (parsedMonth != null && parsedMonth in 1..12) {
                            monthStr = parsedMonth.toString()
                        } else {
                            hasMatchingFailure = true
                            break
                        }
                    }
                    FieldType.DATE_DAY -> {
                        val digits = convertToEnglish(currentToken.text).filter { it.isDigit() }
                        val parsedDay = digits.toIntOrNull()
                        if (parsedDay != null && parsedDay in 1..31) {
                            dayStr = parsedDay.toString()
                        } else {
                            hasMatchingFailure = true
                            break
                        }
                    }
                    FieldType.TIME_HOUR -> {
                        val digits = convertToEnglish(currentToken.text).filter { it.isDigit() }
                        val parsedHour = digits.toIntOrNull()
                        if (parsedHour != null && parsedHour in 0..23) {
                            hourStr = parsedHour.toString()
                        } else {
                            hasMatchingFailure = true
                            break
                        }
                    }
                    FieldType.TIME_MINUTE -> {
                        val digits = convertToEnglish(currentToken.text).filter { it.isDigit() }
                        val parsedMin = digits.toIntOrNull()
                        if (parsedMin != null && parsedMin in 0..59) {
                            minStr = parsedMin.toString()
                        } else {
                            hasMatchingFailure = true
                            break
                        }
                    }
                    FieldType.DESCRIPTION -> {
                        description = if (description == null) currentToken.text else "$description ${currentToken.text}"
                    }
                    FieldType.BALANCE -> {
                        val multiplier = detectCurrencyMultiplierForToken(
                            tokens = currentTokens,
                            tokenIndex = resolvedIndex,
                            smsIsTomanOnly = smsIsTomanOnly
                        )
                        val parsedBal = parseMonetaryAmount(
                            rawToken = currentToken.text,
                            multiplier = multiplier,
                            allowZero = true
                        )
                        if (parsedBal != null) {
                            balance = parsedBal
                        }
                    }
                    FieldType.IGNORE -> {}
                }
            }

            if (hasMatchingFailure) continue

            // Reject contradictory direction cues between TRANSACTION_TYPE and SIGN fields
            if (txTypeFromTypeField != null && txTypeFromSignField != null &&
                txTypeFromTypeField != txTypeFromSignField
            ) {
                continue
            }
            val txType = txTypeFromSignField ?: txTypeFromTypeField

            val nowMs = System.currentTimeMillis()
            val maxValidTs = nowMs + MAX_FUTURE_DRIFT_MS
            val textTimestamp = extractDateTimeFromText(smsText, nowMs)
            val patternHasFullDate = !dateStr.isNullOrBlank() ||
                (!monthStr.isNullOrBlank() && !dayStr.isNullOrBlank())
            val patternHasAnyDateField = patternHasFullDate ||
                !yearStr.isNullOrBlank() || !monthStr.isNullOrBlank() || !dayStr.isNullOrBlank()

            // Strict requirements: amount > 0, unambiguous transaction type, and if date fields are
            // present they must resolve to a real Jalali date (never silently synthesize 1 Farvardin).
            if (amount != null && amount > 0L && txType != null) {
                val patternTimestamp = if (patternHasFullDate) {
                    parseDateTimeToTimestamp(
                        dateStr = dateStr,
                        timeStr = timeStr,
                        hourStr = hourStr,
                        minStr = minStr,
                        yearStr = yearStr,
                        monthStr = monthStr,
                        dayStr = dayStr
                    )
                } else {
                    null
                }
                val patternTsValid = patternTimestamp != null &&
                    patternTimestamp in MIN_VALID_SMS_TIMESTAMP_MS..maxValidTs

                val finalTimestamp = when {
                    !patternTsValid -> textTimestamp
                    textTimestamp != null && !patternHasFullDate -> textTimestamp
                    textTimestamp != null && kotlin.math.abs(patternTimestamp!! - textTimestamp) > ONE_DAY_MS -> textTimestamp
                    textTimestamp != null && hourStr == null && minStr == null && timeStr.isNullOrBlank() -> textTimestamp
                    else -> patternTimestamp
                }

                // If the pattern declared date fields, require a valid resolved date.
                // If the pattern is time-only or dateless, return date = finalTimestamp (may be null so
                // callers fall back to carrier receivedAt via resolveReliableSmsTimestamp).
                val dateAcceptable = if (patternHasAnyDateField) {
                    finalTimestamp != null && finalTimestamp in MIN_VALID_SMS_TIMESTAMP_MS..maxValidTs
                } else {
                    finalTimestamp == null || finalTimestamp in MIN_VALID_SMS_TIMESTAMP_MS..maxValidTs
                }

                if (dateAcceptable) {
                    val textBalance = extractBalanceFromText(smsText)
                    val finalBalance = when {
                        balance == null -> textBalance
                        // Guard against token-shift bug where balance accidentally grabbed the transaction amount
                        textBalance != null && balance == amount && textBalance != amount -> textBalance
                        else -> balance
                    }
                    val cleanDescription = description?.trim()
                        ?.takeIf { it.isNotBlank() && it != "برداشت" && it != "واریز" }
                    val resolvedIdent = if (hadAccountIdentField) {
                        accountIdent
                    } else {
                        accountIdent ?: pattern.accountIdentifier.ifBlank { null }
                    }
                    return ParsedSms(
                        bankName = bankName ?: pattern.bankName ?: "بانک",
                        transactionType = txType,
                        amount = amount,
                        date = finalTimestamp,
                        accountIdentifier = resolvedIdent,
                        rawDescription = cleanDescription,
                        balance = finalBalance
                    )
                }
            }
        }

        return null
    }

    private fun resolveTokenIndex(
        savedIndex: Int,
        savedField: ExtractedField,
        fieldType: FieldType,
        sizeDiff: Int,
        currentTokens: List<ExtractedField>
    ): Int? {
        if (sizeDiff == 0) {
            return if (savedIndex in currentTokens.indices) savedIndex else null
        }
        val candidates = buildList {
            if (savedIndex in currentTokens.indices) add(savedIndex)
            val shifted = savedIndex + sizeDiff
            if (shifted in currentTokens.indices && shifted != savedIndex) add(shifted)
            val alt = savedIndex - sizeDiff
            if (alt in currentTokens.indices && alt !in this) add(alt)
        }
        if (candidates.isEmpty()) return null

        // Prefer a candidate that matches both the expected lineIndex and expected token kind
        val sameLineAndKind = candidates.firstOrNull { idx ->
            currentTokens[idx].lineIndex == savedField.lineIndex &&
                isTokenCompatibleWithFieldType(currentTokens[idx].text, fieldType)
        }
        if (sameLineAndKind != null) return sameLineAndKind

        // Next prefer any candidate compatible with the field type
        val compatibleKind = candidates.firstOrNull { idx ->
            isTokenCompatibleWithFieldType(currentTokens[idx].text, fieldType)
        }
        if (compatibleKind != null) return compatibleKind

        return candidates.first()
    }

    private fun isTokenCompatibleWithFieldType(text: String, fieldType: FieldType): Boolean {
        return when (fieldType) {
            FieldType.AMOUNT -> parseMonetaryAmount(text, multiplier = 1L, allowZero = false) != null
            FieldType.BALANCE -> parseMonetaryAmount(text, multiplier = 1L, allowZero = true) != null
            FieldType.TRANSACTION_TYPE -> parseTransactionDirection(text, isSignField = false) != null
            FieldType.SIGN -> parseTransactionDirection(text, isSignField = true) != null
            FieldType.DATE_YEAR,
            FieldType.DATE_MONTH,
            FieldType.DATE_DAY,
            FieldType.TIME_HOUR,
            FieldType.TIME_MINUTE -> convertToEnglish(text).filter { it.isDigit() }.toIntOrNull() != null
            FieldType.ACCOUNT_IDENTIFIER -> convertToEnglish(text).count { it.isDigit() } >= 3
            FieldType.BANK_NAME,
            FieldType.DESCRIPTION,
            FieldType.IGNORE -> true
        }
    }

    private fun normalizePersian(input: String): String {
        return input
            .replace('ي', 'ی')
            .replace('ى', 'ی')
            .replace('ك', 'ک')
            .replace('\u200C', ' ')
            .replace(Regex("[\u200E\u200F\u202A-\u202E\u2066-\u2069]"), "")
            .trim()
            .lowercase()
    }

    private fun isTomanUnit(tokenText: String): Boolean {
        val norm = normalizePersian(tokenText)
        return norm.contains("تومان") || norm.contains("تومن")
    }

    private fun isRialUnit(tokenText: String): Boolean {
        val norm = normalizePersian(tokenText)
        return norm.contains("ریال") || norm.contains("rial") || norm.contains("irr")
    }

    private fun detectCurrencyMultiplierForToken(
        tokens: List<ExtractedField>,
        tokenIndex: Int,
        smsIsTomanOnly: Boolean
    ): Long {
        val token = tokens.getOrNull(tokenIndex) ?: return if (smsIsTomanOnly) 10L else 1L
        if (isTomanUnit(token.text)) return 10L
        if (isRialUnit(token.text)) return 1L

        val lineIdx = token.lineIndex
        // Inspect immediate next 1-2 tokens on the same line (e.g. "500,000 تومان" or "500,000 - تومان")
        for (offset in 1..2) {
            val next = tokens.getOrNull(tokenIndex + offset) ?: break
            if (next.lineIndex != lineIdx) break
            if (isTomanUnit(next.text)) return 10L
            if (isRialUnit(next.text)) return 1L
        }
        // Inspect immediate previous 1-2 tokens on the same line (e.g. "مبلغ تومان 500,000")
        for (offset in 1..2) {
            val prev = tokens.getOrNull(tokenIndex - offset) ?: break
            if (prev.lineIndex != lineIdx) break
            if (isTomanUnit(prev.text)) return 10L
            if (isRialUnit(prev.text)) return 1L
        }
        return if (smsIsTomanOnly) 10L else 1L
    }

    internal fun parseMonetaryAmount(
        rawToken: String,
        multiplier: Long = 1L,
        allowZero: Boolean = false
    ): Long? {
        val eng = convertToEnglish(rawToken).trim()
        if (eng.isEmpty()) return null
        // Reject dates, times, and masked card numbers
        if (eng.contains('/') || eng.contains(':') || eng.contains('*')) return null
        // Reject dotted account numbers like 10.123456.1 (allow only strict 3-digit grouping if multiple dots)
        val dotCount = eng.count { it == '.' }
        if (dotCount >= 2 && !eng.matches(Regex("""^[+\-−–—]?\d{1,3}(?:\.\d{3})+$"""))) {
            return null
        }
        // Strip known currency labels and sign/thousand separators, then verify pure digits remain
        val withoutUnit = normalizePersian(eng)
            .replace("تومان", "")
            .replace("تومن", "")
            .replace("ریال", "")
            .replace("rial", "")
            .replace("irr", "")
            .replace("+", "")
            .replace("-", "")
            .replace("−", "")
            .replace("–", "")
            .replace("—", "")
            .replace(" ", "")
        val hasGroupSeparator = withoutUnit.contains(',') || withoutUnit.contains('،') || dotCount >= 1
        val digitsOnly = withoutUnit
            .replace(",", "")
            .replace("،", "")
            .replace(".", "")
        if (digitsOnly.isEmpty() || !digitsOnly.all { it.isDigit() }) return null
        // Reject 12+ continuous unformatted digits (card numbers / Shaba / reference numbers)
        if (!hasGroupSeparator && digitsOnly.length >= 12) return null

        val value = digitsOnly.toLongOrNull() ?: return null
        if (value < 0L || (!allowZero && value == 0L)) return null
        val safeMultiplier = if (multiplier > 0L) multiplier else 1L
        if (value > MAX_REASONABLE_AMOUNT_RIALS / safeMultiplier) return null
        return value * safeMultiplier
    }

    internal fun parseTransactionDirection(
        tokenText: String,
        isSignField: Boolean
    ): TransactionType? {
        val norm = normalizePersian(tokenText)
        if (norm.isEmpty()) return null

        // Refund / reversal cues (e.g. "برگشت خرید", "استرداد وجه") are INCOME even when paired with "خرید"
        if (REFUND_INCOME_KEYWORDS.any { norm.contains(it) }) {
            return TransactionType.INCOME
        }

        val hasPlus = norm.contains("+")
        val hasMinus = norm.contains("-") || norm.contains("−") || norm.contains("–") || norm.contains("—")
        if (hasPlus && hasMinus) return null

        val matchesIncomeWord = INCOME_KEYWORDS.any { norm.contains(it) }
        val matchesExpenseWord = EXPENSE_KEYWORDS.any { norm.contains(it) }

        if (isSignField) {
            if ((hasPlus || matchesIncomeWord) && !(hasMinus || matchesExpenseWord)) {
                return TransactionType.INCOME
            }
            if ((hasMinus || matchesExpenseWord) && !(hasPlus || matchesIncomeWord)) {
                return TransactionType.EXPENSE
            }
            return null
        }

        val isIncome = hasPlus || matchesIncomeWord
        val isExpense = hasMinus || matchesExpenseWord
        return when {
            isIncome && !isExpense -> TransactionType.INCOME
            isExpense && !isIncome -> TransactionType.EXPENSE
            else -> null
        }
    }

    private val BALANCE_LABEL_REGEX = Regex(
        """(?:(?:مانده|موجودی)(?!\s*قبلی)(?:\s*(?:حساب|فعلی|کل|قابل\s*برداشت|جدید|نهایی|پس\s*از\s*تراکنش))?|باقی\s*مانده|باقیمانده)\s*[:=\-ـ]?\s*(?:\r?\n\s*)?([0-9][0-9,،.]*)(?![/:])\s*(تومان|تومن|ریال|ريال|Rial|IRR)?""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Extracts the bank account remaining balance (in Rials) directly from Persian bank SMS text.
     * Supports labels such as "مانده:", "موجودی فعلی:", "مانده قابل برداشت:", multiline balances,
     * Persian/Arabic/English digits, thousand separators, and automatic Toman-to-Rial conversion.
     */
    fun extractBalanceFromText(smsText: String): Long? {
        if (smsText.isBlank()) return null
        val normalized = convertToEnglish(smsText)
            .replace('ي', 'ی')
            .replace('ى', 'ی')
            .replace('ك', 'ک')
            .replace('\u200C', ' ')

        val smsIsTomanOnly = (normalized.contains("تومان") || normalized.contains("تومن")) &&
            !normalized.contains("ریال") &&
            !normalized.contains("rial", ignoreCase = true) &&
            !normalized.contains("irr", ignoreCase = true)

        val matches = BALANCE_LABEL_REGEX.findAll(normalized).toList()
        for (match in matches.asReversed()) {
            val rawCandidate = match.groupValues[1]
            val unit = match.groupValues.getOrNull(2).orEmpty().trim()
            val multiplier = when {
                unit.contains("تومان") || unit.contains("تومن") -> 10L
                unit.contains("ریال") || unit.equals("rial", ignoreCase = true) || unit.equals("irr", ignoreCase = true) -> 1L
                smsIsTomanOnly -> 10L
                else -> 1L
            }
            val parsed = parseMonetaryAmount(rawCandidate, multiplier = multiplier, allowZero = true) ?: continue
            return parsed
        }
        return null
    }

    private val FULL_JALALI_DATE_TIME_REGEX = Regex(
        """(?<![\d/])(1[34]\d{2})[/\-](\d{1,2})[/\-](\d{1,2})(?:\s*[-_,،]?\s*(?:ساعت\s*)?(\d{1,2}):(\d{2})(?::\d{2})?)?(?!\d)"""
    )
    private val SHORT_JALALI_DATE_TIME_REGEX = Regex(
        """(?<![\d/])(\d{2})/(\d{1,2})/(\d{1,2})(?:\s*[-_,،]?\s*(?:ساعت\s*)?(\d{1,2}):(\d{2})(?::\d{2})?)?(?!\d)"""
    )
    private val MONTH_DAY_TIME_REGEX = Regex(
        """(?<![\d/\-])(\d{1,2})/(\d{1,2})\s*[-_,،\s]\s*(?:ساعت\s*)?(\d{1,2}):(\d{2})(?::\d{2})?(?!\d)"""
    )
    private val COMPACT_MMDD_TIME_REGEX = Regex(
        """(?<![\d/\-])(0[1-9]|1[0-2])([0-2]\d|3[01])[_\-](\d{1,2}):(\d{2})(?::\d{2})?(?!\d)"""
    )
    private val STANDALONE_TIME_REGEX = Regex(
        """(?<![\d:])(\d{1,2}):(\d{2})(?::(\d{2}))?(?![\d:])"""
    )
    private const val MAX_CARRIER_TIME_ANCHOR_DELAY_MS: Long = 24L * 60L * 60L * 1000L
    private const val MAX_CLOCK_SKEW_FORWARD_MS: Long = 5L * 60L * 1000L

    /**
     * Directly extracts a validated Jalali date/time timestamp from raw Persian bank SMS text.
     * Rejects impossible calendar dates and future timestamps beyond [MAX_FUTURE_DRIFT_MS].
     */
    fun extractDateTimeFromText(
        smsText: String,
        nowMs: Long = System.currentTimeMillis()
    ): Long? {
        if (smsText.isBlank()) return null
        val normalized = convertToEnglish(smsText)
            .replace('ي', 'ی')
            .replace('ك', 'ک')
            .replace('\u200C', ' ')

        val currentJalali = JalaliDate.fromTimestamp(nowMs)
        val maxValidTs = nowMs + MAX_FUTURE_DRIFT_MS

        fun findFallbackTime(): Pair<Int, Int> {
            val tm = STANDALONE_TIME_REGEX.find(normalized) ?: return 0 to 0
            val h = tm.groupValues[1].toIntOrNull() ?: return 0 to 0
            val m = tm.groupValues[2].toIntOrNull() ?: return 0 to 0
            return if (h in 0..23 && m in 0..59) h to m else 0 to 0
        }

        fun buildValidatedTimestamp(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long? {
            if (year !in MIN_VALID_JALALI_YEAR..(currentJalali.year + 1)) return null
            if (month !in 1..12) return null
            val maxDay = JalaliDate.getJalaliMonthLength(year, month)
            if (day !in 1..maxDay) return null
            if (hour !in 0..23 || minute !in 0..59) return null
            return try {
                val (gY, gM, gD) = JalaliDate.jalaliToGregorian(year, month, day)
                val ts = LocalDateTime.of(gY, gM, gD, hour, minute)
                    .atZone(ZoneId.systemDefault())
                    .toInstant()
                    .toEpochMilli()
                if (ts in MIN_VALID_SMS_TIMESTAMP_MS..maxValidTs) ts else null
            } catch (e: Exception) {
                null
            }
        }

        // 1. Explicit 4-digit Jalali date: YYYY/M/D[-H:MM]
        for (match in FULL_JALALI_DATE_TIME_REGEX.findAll(normalized)) {
            val y = match.groupValues[1].toIntOrNull() ?: continue
            val m = match.groupValues[2].toIntOrNull() ?: continue
            val d = match.groupValues[3].toIntOrNull() ?: continue
            val (h, min) = if (match.groupValues[4].isNotBlank() && match.groupValues[5].isNotBlank()) {
                (match.groupValues[4].toIntOrNull() ?: 0) to (match.groupValues[5].toIntOrNull() ?: 0)
            } else {
                findFallbackTime()
            }
            val ts = buildValidatedTimestamp(y, m, d, h, min)
            if (ts != null) return ts
        }

        // 2. Explicit 2-digit Jalali date: YY/M/D[-H:MM]
        for (match in SHORT_JALALI_DATE_TIME_REGEX.findAll(normalized)) {
            val yy = match.groupValues[1].toIntOrNull() ?: continue
            val y = if (yy >= 90) 1300 + yy else 1400 + yy
            val m = match.groupValues[2].toIntOrNull() ?: continue
            val d = match.groupValues[3].toIntOrNull() ?: continue
            val (h, min) = if (match.groupValues[4].isNotBlank() && match.groupValues[5].isNotBlank()) {
                (match.groupValues[4].toIntOrNull() ?: 0) to (match.groupValues[5].toIntOrNull() ?: 0)
            } else {
                findFallbackTime()
            }
            val ts = buildValidatedTimestamp(y, m, d, h, min)
            if (ts != null) return ts
        }

        // 3. Month/Day + Time: M/D-H:MM (year inferred, rolled back 1 year across Nowruz)
        for (match in MONTH_DAY_TIME_REGEX.findAll(normalized)) {
            val m = match.groupValues[1].toIntOrNull() ?: continue
            val d = match.groupValues[2].toIntOrNull() ?: continue
            val h = match.groupValues[3].toIntOrNull() ?: continue
            val min = match.groupValues[4].toIntOrNull() ?: continue
            val tsCurrent = buildValidatedTimestamp(currentJalali.year, m, d, h, min)
            if (tsCurrent != null) return tsCurrent
            val tsPrev = buildValidatedTimestamp(currentJalali.year - 1, m, d, h, min)
            if (tsPrev != null) return tsPrev
        }

        // 4. Compact MMDD-HH:MM or MMDD_HH:MM (e.g. 0706-21:05)
        for (match in COMPACT_MMDD_TIME_REGEX.findAll(normalized)) {
            val m = match.groupValues[1].toIntOrNull() ?: continue
            val d = match.groupValues[2].toIntOrNull() ?: continue
            val h = match.groupValues[3].toIntOrNull() ?: continue
            val min = match.groupValues[4].toIntOrNull() ?: continue
            val tsCurrent = buildValidatedTimestamp(currentJalali.year, m, d, h, min)
            if (tsCurrent != null) return tsCurrent
            val tsPrev = buildValidatedTimestamp(currentJalali.year - 1, m, d, h, min)
            if (tsPrev != null) return tsPrev
        }

        return null
    }

    /**
     * Extracts an explicit standalone time (HH:MM or HH:MM:SS) from raw SMS text when present.
     * Supports Persian, Arabic, and English digits and strictly validates 0..23 / 0..59 / 0..59.
     */
    fun extractTimeOnlyFromText(smsText: String): Triple<Int, Int, Int>? {
        if (smsText.isBlank()) return null
        val normalized = convertToEnglish(smsText)
        for (match in STANDALONE_TIME_REGEX.findAll(normalized)) {
            val h = match.groupValues[1].toIntOrNull() ?: continue
            val m = match.groupValues[2].toIntOrNull() ?: continue
            val s = match.groupValues.getOrNull(3)?.takeIf { it.isNotBlank() }?.toIntOrNull() ?: 0
            if (h in 0..23 && m in 0..59 && s in 0..59) {
                return Triple(h, m, s)
            }
        }
        return null
    }

    /**
     * Anchors an explicit SMS time-of-day (HH:MM[:SS]) onto the carrier [receivedAt] calendar date
     * (or the previous calendar day across midnight wrap-around, e.g. 23:55 tx received at 00:08),
     * preventing multi-hour carrier delivery delays from shifting time-only bank SMS timestamps.
     */
    fun anchorTimeToReceivedAt(
        receivedAt: Long,
        hour: Int,
        minute: Int,
        second: Int = 0,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Long? {
        if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) return null
        return try {
            val receivedZdt = java.time.Instant.ofEpochMilli(receivedAt).atZone(zoneId)
            val receivedDate = receivedZdt.toLocalDate()
            val sameDayTs = receivedDate.atTime(hour, minute, second).atZone(zoneId).toInstant().toEpochMilli()
            val prevDayTs = receivedDate.minusDays(1).atTime(hour, minute, second).atZone(zoneId).toInstant().toEpochMilli()

            val minAllowed = receivedAt - MAX_CARRIER_TIME_ANCHOR_DELAY_MS
            val maxAllowed = receivedAt + MAX_CLOCK_SKEW_FORWARD_MS

            val candidates = listOf(sameDayTs, prevDayTs).filter { it in minAllowed..maxAllowed }
            candidates.maxOrNull()
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Resolves a trustworthy SMS timestamp by cross-checking [parsedDate], the explicit date in
     * [smsText], explicit time-only anchoring against [receivedAt] (handling carrier delays and
     * midnight rollover), and the carrier [receivedAt] timestamp, while rejecting future dates.
     */
    fun resolveReliableSmsTimestamp(
        parsedDate: Long?,
        smsText: String,
        receivedAt: Long,
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Long {
        val maxValidTs = nowMs + MAX_FUTURE_DRIFT_MS
        val hasValidReceivedAt = receivedAt in MIN_VALID_SMS_TIMESTAMP_MS..maxValidTs
        val safeReceivedAt = if (hasValidReceivedAt) receivedAt else nowMs
        val textDate = extractDateTimeFromText(smsText, nowMs)
        val validParsed = parsedDate?.takeIf { it in MIN_VALID_SMS_TIMESTAMP_MS..maxValidTs }

        val candidate = when {
            textDate != null && validParsed != null -> {
                if (kotlin.math.abs(validParsed - textDate) > ONE_DAY_MS) textDate else validParsed
            }
            validParsed != null -> validParsed
            textDate != null -> textDate
            else -> null
        }

        if (candidate != null) {
            if (textDate == null && hasValidReceivedAt &&
                kotlin.math.abs(candidate - safeReceivedAt) > THIRTY_DAYS_MS
            ) {
                return safeReceivedAt
            }
            return candidate
        }

        // Time-only SMS (explicit HH:MM in body, no date): anchor onto safeReceivedAt's date
        // (or previous day on midnight wrap-around) to eliminate carrier delivery drift.
        val timeOnly = extractTimeOnlyFromText(smsText)
        if (timeOnly != null) {
            val anchored = anchorTimeToReceivedAt(
                receivedAt = safeReceivedAt,
                hour = timeOnly.first,
                minute = timeOnly.second,
                second = timeOnly.third,
                zoneId = zoneId
            )
            if (anchored != null && anchored in MIN_VALID_SMS_TIMESTAMP_MS..maxValidTs) {
                return anchored
            }
        }

        return safeReceivedAt
    }

    private fun isIgnoredOrUnset(field: ExtractedField): Boolean =
        field.fieldType == null || field.fieldType == FieldType.IGNORE

    private fun isTimeHourCandidate(field: ExtractedField): Boolean {
        if (field.fieldType == FieldType.TIME_HOUR) return true
        if (!isIgnoredOrUnset(field)) return false
        val num = convertToEnglish(field.text.trim()).toIntOrNull() ?: return false
        return num in 0..23
    }

    private fun isTimeMinuteCandidate(field: ExtractedField): Boolean {
        if (field.fieldType == FieldType.TIME_MINUTE) return true
        if (!isIgnoredOrUnset(field)) return false
        val digits = convertToEnglish(field.text.trim())
        if (digits.length != 2) return false
        val num = digits.toIntOrNull() ?: return false
        return num in 0..59
    }

    fun normalizeSavedFields(savedFields: List<ExtractedField>): List<ExtractedField> {
        val result = mutableListOf<ExtractedField>()
        var i = 0
        while (i < savedFields.size) {
            val field = savedFields[i]
            val text = field.text.trim()

            // 1. Full combined MMDD-HH:MM or MMDD_HH:MM (e.g. 0706-21:05)
            val fullMatch = Regex("""^([\d۰-۹٠-٩]{2})([\d۰-۹٠-٩]{2})[_\-]([\d۰-۹٠-٩]{2}):([\d۰-۹٠-٩]{2})$""").find(text)
            if (fullMatch != null) {
                val m = fullMatch.groupValues[1]
                val d = fullMatch.groupValues[2]
                val h = fullMatch.groupValues[3]
                val min = fullMatch.groupValues[4]
                val mInt = convertToEnglish(m).toIntOrNull() ?: -1
                val dInt = convertToEnglish(d).toIntOrNull() ?: -1
                val hInt = convertToEnglish(h).toIntOrNull() ?: -1
                val minInt = convertToEnglish(min).toIntOrNull() ?: -1
                if (mInt in 1..12 && dInt in 1..31 && hInt in 0..23 && minInt in 0..59) {
                    result.add(ExtractedField(m, field.lineIndex, FieldType.DATE_MONTH))
                    result.add(ExtractedField(d, field.lineIndex, FieldType.DATE_DAY))
                    result.add(ExtractedField(h, field.lineIndex, FieldType.TIME_HOUR))
                    result.add(ExtractedField(min, field.lineIndex, FieldType.TIME_MINUTE))
                    i++
                    continue
                }
            }

            // 2. Partial bug where previous PatternExtractor split around colon:
            // Field i was "0706-21" and field i+1 was "05"
            val partialBugMatch = Regex("""^([\d۰-۹٠-٩]{2})([\d۰-۹٠-٩]{2})[_\-]([\d۰-۹٠-٩]{2})$""").find(text)
            if (partialBugMatch != null && i + 1 < savedFields.size) {
                val nextField = savedFields[i + 1]
                val nextText = nextField.text.trim()
                if (nextText.matches(Regex("""^[\d۰-۹٠-٩]{2}$"""))) {
                    val m = partialBugMatch.groupValues[1]
                    val d = partialBugMatch.groupValues[2]
                    val h = partialBugMatch.groupValues[3]
                    val min = nextText
                    val mInt = convertToEnglish(m).toIntOrNull() ?: -1
                    val dInt = convertToEnglish(d).toIntOrNull() ?: -1
                    val hInt = convertToEnglish(h).toIntOrNull() ?: -1
                    val minInt = convertToEnglish(min).toIntOrNull() ?: -1
                    if (mInt in 1..12 && dInt in 1..31 && hInt in 0..23 && minInt in 0..59) {
                        result.add(ExtractedField(m, field.lineIndex, FieldType.DATE_MONTH))
                        result.add(ExtractedField(d, field.lineIndex, FieldType.DATE_DAY))
                        result.add(ExtractedField(h, field.lineIndex, FieldType.TIME_HOUR))
                        result.add(ExtractedField(min, nextField.lineIndex, FieldType.TIME_MINUTE))
                        i += 2
                        continue
                    }
                }
            }

            // 3. Standalone MMDD (e.g. "0706")
            val mmDdMatch = Regex("""^([\d۰-۹٠-٩]{2})([\d۰-۹٠-٩]{2})$""").find(text)
            if (mmDdMatch != null && (field.fieldType == FieldType.DATE_MONTH || field.fieldType == FieldType.DATE_DAY || field.fieldType == FieldType.IGNORE)) {
                val m = mmDdMatch.groupValues[1]
                val d = mmDdMatch.groupValues[2]
                val mInt = convertToEnglish(m).toIntOrNull() ?: -1
                val dInt = convertToEnglish(d).toIntOrNull() ?: -1
                if (mInt in 1..12 && dInt in 1..31 && (text.startsWith("0") || text.startsWith("۰") || text.startsWith("٠"))) {
                    result.add(ExtractedField(m, field.lineIndex, FieldType.DATE_MONTH))
                    result.add(ExtractedField(d, field.lineIndex, FieldType.DATE_DAY))
                    i++
                    continue
                }
            }

            // 4. Legacy single-digit date/time bug:
            // Previously `1405/9/3-12:37` was split into [TIME_HOUR, TIME_MINUTE, DATE_YEAR, DATE_MONTH, DATE_DAY, IGNORE("-")]
            // and `1405/9/2-3:51` was split into [DATE_YEAR, DATE_MONTH, DATE_DAY, IGNORE("-"), TIME_HOUR, TIME_MINUTE].
            // Normalize both to the canonical [DATE_YEAR, DATE_MONTH, DATE_DAY, TIME_HOUR, TIME_MINUTE] order.
            if (i + 5 < savedFields.size) {
                val f0 = savedFields[i]
                val f1 = savedFields[i + 1]
                val f2 = savedFields[i + 2]
                val f3 = savedFields[i + 3]
                val f4 = savedFields[i + 4]
                val f5 = savedFields[i + 5]
                val sameLine = f0.lineIndex == f1.lineIndex &&
                    f1.lineIndex == f2.lineIndex &&
                    f2.lineIndex == f3.lineIndex &&
                    f3.lineIndex == f4.lineIndex &&
                    f4.lineIndex == f5.lineIndex

                if (sameLine &&
                    isTimeHourCandidate(f0) &&
                    isTimeMinuteCandidate(f1) &&
                    f2.fieldType == FieldType.DATE_YEAR &&
                    f3.fieldType == FieldType.DATE_MONTH &&
                    f4.fieldType == FieldType.DATE_DAY &&
                    isIgnoredOrUnset(f5) &&
                    (f5.text.trim() == "-" || f5.text.trim() == "_")
                ) {
                    result.add(f2)
                    result.add(f3)
                    result.add(f4)
                    result.add(f0)
                    result.add(f1)
                    i += 6
                    continue
                }

                if (sameLine &&
                    f0.fieldType == FieldType.DATE_YEAR &&
                    f1.fieldType == FieldType.DATE_MONTH &&
                    f2.fieldType == FieldType.DATE_DAY &&
                    isIgnoredOrUnset(f3) &&
                    (f3.text.trim() == "-" || f3.text.trim() == "_") &&
                    isTimeHourCandidate(f4) &&
                    isTimeMinuteCandidate(f5)
                ) {
                    result.add(f0)
                    result.add(f1)
                    result.add(f2)
                    result.add(f4)
                    result.add(f5)
                    i += 6
                    continue
                }
            }

            // 5. Legacy single-digit month/day without year:
            // [TIME_HOUR, TIME_MINUTE, DATE_MONTH, DATE_DAY, IGNORE("-")] or
            // [DATE_MONTH, DATE_DAY, IGNORE("-"), TIME_HOUR, TIME_MINUTE]
            if (i + 4 < savedFields.size) {
                val f0 = savedFields[i]
                val f1 = savedFields[i + 1]
                val f2 = savedFields[i + 2]
                val f3 = savedFields[i + 3]
                val f4 = savedFields[i + 4]
                val sameLine = f0.lineIndex == f1.lineIndex &&
                    f1.lineIndex == f2.lineIndex &&
                    f2.lineIndex == f3.lineIndex &&
                    f3.lineIndex == f4.lineIndex

                if (sameLine &&
                    isTimeHourCandidate(f0) &&
                    isTimeMinuteCandidate(f1) &&
                    f2.fieldType == FieldType.DATE_MONTH &&
                    f3.fieldType == FieldType.DATE_DAY &&
                    isIgnoredOrUnset(f4) &&
                    (f4.text.trim() == "-" || f4.text.trim() == "_")
                ) {
                    result.add(f2)
                    result.add(f3)
                    result.add(f0)
                    result.add(f1)
                    i += 5
                    continue
                }

                if (sameLine &&
                    f0.fieldType == FieldType.DATE_MONTH &&
                    f1.fieldType == FieldType.DATE_DAY &&
                    isIgnoredOrUnset(f2) &&
                    (f2.text.trim() == "-" || f2.text.trim() == "_") &&
                    isTimeHourCandidate(f3) &&
                    isTimeMinuteCandidate(f4)
                ) {
                    result.add(f0)
                    result.add(f1)
                    result.add(f3)
                    result.add(f4)
                    i += 5
                    continue
                }
            }

            result.add(field)
            i++
        }
        return result
    }

    private fun convertToEnglish(input: String): String {
        val persianDigits = charArrayOf('۰', '۱', '۲', '۳', '۴', '۵', '۶', '۷', '۸', '۹')
        val arabicDigits = charArrayOf('٠', '١', '٢', '٣', '٤', '٥', '٦', '٧', '٨', '٩')
        var result = input
        for (i in 0..9) {
            result = result.replace(persianDigits[i], ('0' + i)).replace(arabicDigits[i], ('0' + i))
        }
        return result
    }

    fun parseDateTimeToTimestamp(
        dateStr: String?,
        timeStr: String?,
        hourStr: String? = null,
        minStr: String? = null,
        yearStr: String? = null,
        monthStr: String? = null,
        dayStr: String? = null
    ): Long? {
        if (dateStr.isNullOrBlank() && timeStr.isNullOrBlank() && hourStr.isNullOrBlank() && minStr.isNullOrBlank()
            && yearStr.isNullOrBlank() && monthStr.isNullOrBlank() && dayStr.isNullOrBlank()) {
            return null
        }

        try {
            var hour = if (!hourStr.isNullOrBlank()) {
                convertToEnglish(hourStr).trim().toIntOrNull() ?: return null
            } else {
                0
            }
            var min = if (!minStr.isNullOrBlank()) {
                convertToEnglish(minStr).trim().toIntOrNull() ?: return null
            } else {
                0
            }
            val currentYear = JalaliDate.today().year
            var jYear = currentYear
            var jMonth: Int? = null
            var jDay: Int? = null

            // If explicit year, month, or day provided
            if (!yearStr.isNullOrBlank()) {
                val parsedY = convertToEnglish(yearStr).trim().toIntOrNull() ?: return null
                jYear = if (parsedY < 100) {
                    if (parsedY >= 90) 1300 + parsedY else 1400 + parsedY
                } else {
                    parsedY
                }
            }
            if (!monthStr.isNullOrBlank()) {
                jMonth = convertToEnglish(monthStr).trim().toIntOrNull() ?: return null
            }
            if (!dayStr.isNullOrBlank()) {
                jDay = convertToEnglish(dayStr).trim().toIntOrNull() ?: return null
            }

            val combinedStr = "${dateStr.orEmpty()} ${timeStr.orEmpty()}".trim()
            val eng = convertToEnglish(combinedStr)

            // Extract time (HH:MM or HH:MM:SS) if not already explicitly provided
            if (hourStr == null || minStr == null) {
                val timeMatch = Regex("""(\d{1,2}):(\d{2})(?::(\d{2}))?""").find(eng)
                if (timeMatch != null) {
                    if (hourStr == null) hour = timeMatch.groupValues[1].toIntOrNull() ?: return null
                    if (minStr == null) min = timeMatch.groupValues[2].toIntOrNull() ?: return null
                }
            }

            // If separate year/month/day were not provided, parse from dateStr/combinedStr
            if (yearStr.isNullOrBlank() && monthStr.isNullOrBlank() && dayStr.isNullOrBlank()) {
                // 1. Full 4-digit year: YYYY/MM/DD or YYYY-MM-DD
                val fullDateMatch = Regex("""(\d{4})[/\-](\d{1,2})[/\-](\d{1,2})""").find(eng)
                if (fullDateMatch != null) {
                    jYear = fullDateMatch.groupValues[1].toInt()
                    jMonth = fullDateMatch.groupValues[2].toInt()
                    jDay = fullDateMatch.groupValues[3].toInt()
                } else {
                    // 2. 2-digit year: YY/MM/DD or YY-MM-DD
                    val shortYearMatch = Regex("""(\d{2})[/\-](\d{1,2})[/\-](\d{1,2})""").find(eng)
                    if (shortYearMatch != null) {
                        val yy = shortYearMatch.groupValues[1].toInt()
                        jYear = if (yy >= 90) 1300 + yy else 1400 + yy
                        jMonth = shortYearMatch.groupValues[2].toInt()
                        jDay = shortYearMatch.groupValues[3].toInt()
                    } else {
                        // 3. Month and Day: MM/DD or MM-DD
                        val monthDayMatch = Regex("""(\d{1,2})[/\-](\d{1,2})""").find(eng)
                        if (monthDayMatch != null) {
                            jMonth = monthDayMatch.groupValues[1].toInt()
                            jDay = monthDayMatch.groupValues[2].toInt()
                        } else {
                            // 4. Raw MMDD (e.g. 0525-17:28 or 0706-21:05)
                            val rawMmDdMatch = Regex("""(\d{2})(\d{2})(?:[_\-]\d{1,2}:\d{2})?""").find(eng)
                            if (rawMmDdMatch != null) {
                                val mCandidate = rawMmDdMatch.groupValues[1].toInt()
                                val dCandidate = rawMmDdMatch.groupValues[2].toInt()
                                if (mCandidate in 1..12 && dCandidate in 1..31) {
                                    jMonth = mCandidate
                                    jDay = dCandidate
                                }
                            }
                        }
                    }
                }
            }

            // Strictly reject missing month/day or impossible Jalali calendar dates instead of silent clamping
            val resolvedMonth = jMonth ?: return null
            val resolvedDay = jDay ?: return null
            if (jYear !in MIN_VALID_JALALI_YEAR..(currentYear + 1)) return null
            if (resolvedMonth !in 1..12) return null
            val maxDay = JalaliDate.getJalaliMonthLength(jYear, resolvedMonth)
            if (resolvedDay !in 1..maxDay) return null
            if (hour !in 0..23 || min !in 0..59) return null

            val (gY, gM, gD) = JalaliDate.jalaliToGregorian(jYear, resolvedMonth, resolvedDay)
            return LocalDateTime.of(gY, gM, gD, hour, min)
                .atZone(ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
        } catch (e: Exception) {
            return null
        }
    }
}
