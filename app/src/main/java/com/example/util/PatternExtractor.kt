package com.example.util

import com.example.data.local.entity.ExtractedField
import com.example.data.local.entity.FieldType

object PatternExtractor {

    private data class TokenWithHint(
        val text: String,
        val hint: FieldType = FieldType.IGNORE
    )

    private val BALANCE_KEYWORDS = setOf("مانده", "موجودی", "موجودي", "باقیمانده", "باقی", "باقي", "باقيمانده")
    private val AMOUNT_KEYWORDS = setOf("مبلغ", "مقدار", "ارزش")
    private val ACCOUNT_KEYWORDS = setOf("حساب", "کارت", "كارت", "سپرده", "شماره", "شبا")
    private val TX_TYPE_KEYWORDS = setOf(
        "برداشت", "واریز", "واريز", "انتقال", "خرید", "خريد", "پرداخت",
        "کسر", "كسر", "بدهکار", "بدهكار", "بستانکار", "بستانكار",
        "افزایش", "افزايش", "کاهش", "كاهش", "دریافت", "دريافت", "حواله", "حقوق", "برگشت"
    )
    private val KNOWN_BANKS = listOf(
        "ملی", "ملي", "ملت", "تجارت", "صادرات", "سپه", "رسالت", "پاسارگاد",
        "سامان", "کشاورزی", "كشاورزي", "مسکن", "مسكن", "رفاه", "شهر", "دی",
        "آینده", "آينده", "سینا", "سينا", "پارسیان", "پارسيان", "اقتصاد",
        "بلو", "مهر", "پست", "گردشگری", "گردشگري", "خاورمیانه", "سرمایه",
        "ایران", "کارآفرین", "صنعت", "توسعه", "حکمت", "انصار", "قوامین", "کوثر", "دیجی"
    )

    /**
     * Extracts parts/tokens from the SMS text line by line.
     * Accurately extracts combined date-times, pure dates, pure times, signed amounts,
     * key:value pairs, account numbers, and words into distinct ExtractedFields.
     * All fieldTypes default to FieldType.IGNORE so PatternMatcher tokenization stays deterministic.
     */
    fun extractParts(smsText: String): List<ExtractedField> {
        return extractInternal(smsText).map { it.copy(fieldType = FieldType.IGNORE) }
    }

    /**
     * Extracts the exact same tokens & line indices as [extractParts], and automatically suggests
     * FieldType tags (date, time, amount, sign/transaction type, balance, account identifier, bank name)
     * so users rarely have to tag fields manually.
     */
    fun extractPartsWithSuggestions(smsText: String): List<ExtractedField> {
        val fields = extractInternal(smsText).toMutableList()
        if (fields.isEmpty()) return emptyList()

        var hasAmount = false
        var hasBalance = false
        var hasAccount = false
        var hasSignOrType = false
        var hasBank = false

        // Pass 1: Detect Balance via nearby keyword ("مانده", "موجودی", "باقیمانده")
        for (i in fields.indices) {
            val norm = normalizePersian(fields[i].text)
            if (norm in BALANCE_KEYWORDS) {
                val targetIdx = findNextNumericToken(fields, i + 1, maxDistance = 3, sameLinePreferred = true)
                if (targetIdx != null && fields[targetIdx].fieldType == FieldType.IGNORE) {
                    fields[targetIdx] = fields[targetIdx].copy(fieldType = FieldType.BALANCE)
                    hasBalance = true
                    break
                }
            }
        }

        // Pass 2: Detect standalone +/- signs adjacent to numeric amounts
        for (i in fields.indices) {
            val token = fields[i].text.trim()
            if (token == "+" || token == "-") {
                val prev = fields.getOrNull(i - 1)
                val next = fields.getOrNull(i + 1)
                val prevSameLineAmount = prev != null &&
                    prev.lineIndex == fields[i].lineIndex &&
                    prev.fieldType == FieldType.IGNORE &&
                    isLikelyMonetaryNumber(prev.text)
                val nextSameLineAmount = next != null &&
                    next.lineIndex == fields[i].lineIndex &&
                    next.fieldType == FieldType.IGNORE &&
                    isLikelyMonetaryNumber(next.text)

                if (prevSameLineAmount || nextSameLineAmount) {
                    fields[i] = fields[i].copy(fieldType = FieldType.SIGN)
                    hasSignOrType = true
                    if (!hasAmount) {
                        val amountIdx = if (prevSameLineAmount) i - 1 else i + 1
                        fields[amountIdx] = fields[amountIdx].copy(fieldType = FieldType.AMOUNT)
                        hasAmount = true
                    }
                    break
                }
            }
        }

        // Pass 3: Detect Transaction Type keywords ("برداشت", "واریز", "خرید", ...)
        if (!hasSignOrType) {
            for (i in fields.indices) {
                if (fields[i].fieldType != FieldType.IGNORE) continue
                val norm = normalizePersian(fields[i].text)
                if (norm in TX_TYPE_KEYWORDS) {
                    fields[i] = fields[i].copy(fieldType = FieldType.TRANSACTION_TYPE)
                    hasSignOrType = true
                    if (!hasAmount) {
                        val nextNum = findNextNumericToken(fields, i + 1, maxDistance = 3, sameLinePreferred = true)
                        if (nextNum != null && fields[nextNum].fieldType == FieldType.IGNORE && isLikelyMonetaryNumber(fields[nextNum].text)) {
                            fields[nextNum] = fields[nextNum].copy(fieldType = FieldType.AMOUNT)
                            hasAmount = true
                        }
                    }
                    break
                }
            }
        }

        // Pass 4: Detect Amount via "مبلغ" keyword or best monetary number candidate
        if (!hasAmount) {
            for (i in fields.indices) {
                val norm = normalizePersian(fields[i].text)
                if (norm in AMOUNT_KEYWORDS) {
                    val nextNum = findNextNumericToken(fields, i + 1, maxDistance = 3, sameLinePreferred = true)
                    if (nextNum != null && fields[nextNum].fieldType == FieldType.IGNORE) {
                        fields[nextNum] = fields[nextNum].copy(fieldType = FieldType.AMOUNT)
                        hasAmount = true
                        break
                    }
                }
            }
        }

        if (!hasAmount) {
            // Prefer comma-formatted numeric tokens that are not balance/date/account
            val commaCandidate = fields.indices.firstOrNull { idx ->
                val f = fields[idx]
                f.fieldType == FieldType.IGNORE &&
                    (f.text.contains(',') || f.text.contains('،')) &&
                    isLikelyMonetaryNumber(f.text)
            }
            val fallbackCandidate = commaCandidate ?: fields.indices.firstOrNull { idx ->
                val f = fields[idx]
                f.fieldType == FieldType.IGNORE &&
                    isLikelyMonetaryNumber(f.text) &&
                    !isLikelyAccountNumber(f.text)
            }
            if (fallbackCandidate != null) {
                fields[fallbackCandidate] = fields[fallbackCandidate].copy(fieldType = FieldType.AMOUNT)
                hasAmount = true
            }
        }

        // Pass 5: Detect Account Identifier via keyword ("حساب", "کارت", "شبا") or long/dotted account number
        for (i in fields.indices) {
            val norm = normalizePersian(fields[i].text)
            if (norm in ACCOUNT_KEYWORDS) {
                val nextIdx = (i + 1..minOf(fields.lastIndex, i + 3)).firstOrNull { idx ->
                    val candidate = fields[idx]
                    candidate.fieldType == FieldType.IGNORE &&
                        candidate.lineIndex == fields[i].lineIndex &&
                        toEnglishDigits(candidate.text).count { it.isDigit() } >= 4
                }
                if (nextIdx != null) {
                    fields[nextIdx] = fields[nextIdx].copy(fieldType = FieldType.ACCOUNT_IDENTIFIER)
                    hasAccount = true
                    break
                }
            }
        }
        if (!hasAccount) {
            val accIdx = fields.indices.firstOrNull { idx ->
                val f = fields[idx]
                f.fieldType == FieldType.IGNORE && isLikelyAccountNumber(f.text)
            }
            if (accIdx != null) {
                fields[accIdx] = fields[accIdx].copy(fieldType = FieldType.ACCOUNT_IDENTIFIER)
                hasAccount = true
            }
        }

        // Pass 6: Detect Bank Name
        if (!hasBank) {
            val bankIdx = fields.indices.firstOrNull { idx ->
                val f = fields[idx]
                if (f.fieldType != FieldType.IGNORE) return@firstOrNull false
                val norm = normalizePersian(f.text)
                norm.length >= 2 && KNOWN_BANKS.any { bank -> norm == bank || norm.contains(bank) }
            }
            if (bankIdx != null) {
                fields[bankIdx] = fields[bankIdx].copy(fieldType = FieldType.BANK_NAME)
            }
        }

        return fields
    }

    private fun findNextNumericToken(
        fields: List<ExtractedField>,
        startIndex: Int,
        maxDistance: Int,
        sameLinePreferred: Boolean
    ): Int? {
        if (startIndex !in fields.indices) return null
        val anchorLine = fields[startIndex - 1].lineIndex
        val endIndex = minOf(fields.lastIndex, startIndex + maxDistance)
        if (sameLinePreferred) {
            for (idx in startIndex..endIndex) {
                val f = fields[idx]
                if (f.lineIndex == anchorLine && f.fieldType == FieldType.IGNORE && isLikelyMonetaryNumber(f.text)) {
                    return idx
                }
            }
        }
        for (idx in startIndex..endIndex) {
            val f = fields[idx]
            if (f.fieldType == FieldType.IGNORE && isLikelyMonetaryNumber(f.text)) {
                return idx
            }
        }
        return null
    }

    private fun isLikelyMonetaryNumber(raw: String): Boolean {
        val eng = toEnglishDigits(raw).trim()
        if (eng.isEmpty()) return false
        if (eng.count { it == '.' } >= 2) return false // dotted account number like 10.123456.1
        val cleaned = eng.replace(",", "").replace("،", "").replace(".", "")
        if (cleaned.isEmpty() || !cleaned.all { it.isDigit() }) return false
        // Exclude very long digit strings without separators (likely account/card numbers)
        if (!eng.contains(',') && !eng.contains('،') && cleaned.length >= 12) return false
        val value = cleaned.toLongOrNull() ?: return false
        return value >= 100L
    }

    private fun isLikelyAccountNumber(raw: String): Boolean {
        val eng = toEnglishDigits(raw).trim()
        if (eng.contains(',') || eng.contains('،')) return false
        // Dotted account format like 1.23456.7 or 10.123456.1
        if (eng.matches(Regex("""\d+(?:\.\d+){1,4}"""))) return true
        // Masked or long continuous digits (e.g. 420970020082269001 or 6037****1234)
        val digitsCount = eng.count { it.isDigit() }
        if (eng.contains('*') && digitsCount >= 4) return true
        if (eng.all { it.isDigit() } && digitsCount >= 8) return true
        return false
    }

    private fun normalizePersian(input: String): String {
        return input.trim()
            .replace('ي', 'ی')
            .replace('ى', 'ی')
            .replace('ك', 'ک')
            .replace("\u200C", "")
    }

    private fun extractInternal(smsText: String): List<ExtractedField> {
        val cleanedText = cleanSharedText(smsText)
        if (cleanedText.isBlank()) return emptyList()

        val parts = mutableListOf<ExtractedField>()
        val lines = cleanedText.lines()

        for ((lineIndex, line) in lines.withIndex()) {
            val trimmedLine = line.trim()
            if (trimmedLine.isEmpty()) continue

            val tokensInLine = extractTokensFromLine(trimmedLine)
            for (tokenWithHint in tokensInLine) {
                if (tokenWithHint.text.isNotBlank()) {
                    parts.add(
                        ExtractedField(
                            text = tokenWithHint.text,
                            lineIndex = lineIndex,
                            fieldType = tokenWithHint.hint
                        )
                    )
                }
            }
        }

        return parts
    }

    private fun extractTokensFromLine(line: String): List<TokenWithHint> {
        val tokens = mutableListOf<TokenWithHint>()

        // Check if line is Key:Value (e.g. برداشت:680,000- or حساب:04007 or مانده:702,045,020)
        // Ensure colon is not part of a time (like 18:20, 21:05, 0706-21:05)
        val colonIndex = line.indexOf(':')
        if (colonIndex > 0 && colonIndex < line.length - 1) {
            val prefix = line.substring(0, colonIndex).trim()
            val suffix = line.substring(colonIndex + 1).trim()
            val isTimeColon = prefix.matches(Regex(""".*[\d۰-۹٠-٩]{1,2}$""")) && suffix.matches(Regex("""^[\d۰-۹٠-٩]{2}.*"""))
            val hasLettersInPrefix = prefix.any { it.isLetter() }

            if (!isTimeColon && hasLettersInPrefix) {
                tokens.addAll(tokenizeSegment(prefix))
                tokens.addAll(tokenizeSegment(suffix))
                return tokens
            }
        }

        tokens.addAll(tokenizeSegment(line))
        return tokens
    }

    private fun toEnglishDigits(input: String): String {
        val persianDigits = charArrayOf('۰', '۱', '۲', '۳', '۴', '۵', '۶', '۷', '۸', '۹')
        val arabicDigits = charArrayOf('٠', '١', '٢', '٣', '٤', '٥', '٦', '٧', '٨', '٩')
        var result = input
        for (i in 0..9) {
            result = result.replace(persianDigits[i], ('0' + i)).replace(arabicDigits[i], ('0' + i))
        }
        return result
    }

    private fun tokenizeSegment(segment: String): List<TokenWithHint> {
        val tokens = mutableListOf<TokenWithHint>()

        val chunks = segment.split(Regex("""\s+""")).filter { it.isNotBlank() }
        for (chunk in chunks) {
            var workingChunk = chunk

            // Pattern 4: YY/M/D-H:MM or YYYY/M/D-H:MM
            val p4 = Regex("""([\d۰-۹٠-٩]{2,4})/([\d۰-۹٠-٩]{1,2})/([\d۰-۹٠-٩]{1,2})[_\-]([\d۰-۹٠-٩]{1,2}):([\d۰-۹٠-٩]{2})""")
            val m4 = p4.find(workingChunk)
            if (m4 != null) {
                val rawY = m4.groupValues[1]
                val rawM = m4.groupValues[2]
                val rawD = m4.groupValues[3]
                val rawH = m4.groupValues[4]
                val rawMin = m4.groupValues[5]
                val yLen = rawY.length
                val mInt = toEnglishDigits(rawM).toIntOrNull() ?: -1
                val dInt = toEnglishDigits(rawD).toIntOrNull() ?: -1
                val hInt = toEnglishDigits(rawH).toIntOrNull() ?: -1
                val minInt = toEnglishDigits(rawMin).toIntOrNull() ?: -1
                if ((yLen == 2 || yLen == 4) && mInt in 1..12 && dInt in 1..31 && hInt in 0..23 && minInt in 0..59) {
                    tokens.add(TokenWithHint(rawY, FieldType.DATE_YEAR))
                    tokens.add(TokenWithHint(rawM, FieldType.DATE_MONTH))
                    tokens.add(TokenWithHint(rawD, FieldType.DATE_DAY))
                    tokens.add(TokenWithHint(rawH, FieldType.TIME_HOUR))
                    tokens.add(TokenWithHint(rawMin, FieldType.TIME_MINUTE))
                    workingChunk = workingChunk.removeRange(m4.range).trim()
                    if (workingChunk.isEmpty()) continue
                }
            }

            // Pattern 2 & 3: M/D_H:MM or M/D-H:MM
            val p23 = Regex("""([\d۰-۹٠-٩]{1,2})/([\d۰-۹٠-٩]{1,2})[_\-]([\d۰-۹٠-٩]{1,2}):([\d۰-۹٠-٩]{2})""")
            val m23 = p23.find(workingChunk)
            if (m23 != null) {
                val rawM = m23.groupValues[1]
                val rawD = m23.groupValues[2]
                val rawH = m23.groupValues[3]
                val rawMin = m23.groupValues[4]
                val mInt = toEnglishDigits(rawM).toIntOrNull() ?: -1
                val dInt = toEnglishDigits(rawD).toIntOrNull() ?: -1
                val hInt = toEnglishDigits(rawH).toIntOrNull() ?: -1
                val minInt = toEnglishDigits(rawMin).toIntOrNull() ?: -1
                if (mInt in 1..12 && dInt in 1..31 && hInt in 0..23 && minInt in 0..59) {
                    tokens.add(TokenWithHint(rawM, FieldType.DATE_MONTH))
                    tokens.add(TokenWithHint(rawD, FieldType.DATE_DAY))
                    tokens.add(TokenWithHint(rawH, FieldType.TIME_HOUR))
                    tokens.add(TokenWithHint(rawMin, FieldType.TIME_MINUTE))
                    workingChunk = workingChunk.removeRange(m23.range).trim()
                    if (workingChunk.isEmpty()) continue
                }
            }

            // Priority Pattern: MMDD-H:MM or MMDD_H:MM
            val pMmDdTime = Regex("""([\d۰-۹٠-٩]{2})([\d۰-۹٠-٩]{2})[_\-]([\d۰-۹٠-٩]{1,2}):([\d۰-۹٠-٩]{2})""")
            val mMmDdTime = pMmDdTime.find(workingChunk)
            if (mMmDdTime != null) {
                val rawM = mMmDdTime.groupValues[1]
                val rawD = mMmDdTime.groupValues[2]
                val rawH = mMmDdTime.groupValues[3]
                val rawMin = mMmDdTime.groupValues[4]
                val mInt = toEnglishDigits(rawM).toIntOrNull() ?: -1
                val dInt = toEnglishDigits(rawD).toIntOrNull() ?: -1
                val hInt = toEnglishDigits(rawH).toIntOrNull() ?: -1
                val minInt = toEnglishDigits(rawMin).toIntOrNull() ?: -1
                if (mInt in 1..12 && dInt in 1..31 && hInt in 0..23 && minInt in 0..59) {
                    tokens.add(TokenWithHint(rawM, FieldType.DATE_MONTH))
                    tokens.add(TokenWithHint(rawD, FieldType.DATE_DAY))
                    tokens.add(TokenWithHint(rawH, FieldType.TIME_HOUR))
                    tokens.add(TokenWithHint(rawMin, FieldType.TIME_MINUTE))
                    workingChunk = workingChunk.removeRange(mMmDdTime.range).trim()
                    if (workingChunk.isEmpty()) continue
                }
            }

            // Pattern 5: YYYY/M/D or YY/M/D
            val p5 = Regex("""([\d۰-۹٠-٩]{2,4})/([\d۰-۹٠-٩]{1,2})/([\d۰-۹٠-٩]{1,2})""")
            val m5 = p5.find(workingChunk)
            if (m5 != null) {
                val rawY = m5.groupValues[1]
                val rawM = m5.groupValues[2]
                val rawD = m5.groupValues[3]
                val yLen = rawY.length
                val mInt = toEnglishDigits(rawM).toIntOrNull() ?: -1
                val dInt = toEnglishDigits(rawD).toIntOrNull() ?: -1
                if ((yLen == 2 || yLen == 4) && mInt in 1..12 && dInt in 1..31) {
                    tokens.add(TokenWithHint(rawY, FieldType.DATE_YEAR))
                    tokens.add(TokenWithHint(rawM, FieldType.DATE_MONTH))
                    tokens.add(TokenWithHint(rawD, FieldType.DATE_DAY))
                    workingChunk = workingChunk.removeRange(m5.range).trim()
                    if (workingChunk.isEmpty()) continue
                }
            }

            // Pattern 6: H:MM:SS
            val p6 = Regex("""([\d۰-۹٠-٩]{1,2}):([\d۰-۹٠-٩]{2}):([\d۰-۹٠-٩]{2})""")
            val m6 = p6.find(workingChunk)
            if (m6 != null) {
                val rawH = m6.groupValues[1]
                val rawMin = m6.groupValues[2]
                val rawSec = m6.groupValues[3]
                val hInt = toEnglishDigits(rawH).toIntOrNull() ?: -1
                val minInt = toEnglishDigits(rawMin).toIntOrNull() ?: -1
                val secInt = toEnglishDigits(rawSec).toIntOrNull() ?: -1
                if (hInt in 0..23 && minInt in 0..59 && secInt in 0..59) {
                    tokens.add(TokenWithHint(rawH, FieldType.TIME_HOUR))
                    tokens.add(TokenWithHint(rawMin, FieldType.TIME_MINUTE))
                    tokens.add(TokenWithHint(rawSec, FieldType.IGNORE))
                    workingChunk = workingChunk.removeRange(m6.range).trim()
                    if (workingChunk.isEmpty()) continue
                }
            }

            // Pattern 7: H:MM
            val p7 = Regex("""([\d۰-۹٠-٩]{1,2}):([\d۰-۹٠-٩]{2})""")
            val m7 = p7.find(workingChunk)
            if (m7 != null) {
                val rawH = m7.groupValues[1]
                val rawMin = m7.groupValues[2]
                val hInt = toEnglishDigits(rawH).toIntOrNull() ?: -1
                val minInt = toEnglishDigits(rawMin).toIntOrNull() ?: -1
                if (hInt in 0..23 && minInt in 0..59) {
                    tokens.add(TokenWithHint(rawH, FieldType.TIME_HOUR))
                    tokens.add(TokenWithHint(rawMin, FieldType.TIME_MINUTE))
                    workingChunk = workingChunk.removeRange(m7.range).trim()
                    if (workingChunk.isEmpty()) continue
                }
            }

            // Pattern 8: Standalone MMDD
            val pMmDdOnly = Regex("""^([\d۰-۹٠-٩]{2})([\d۰-۹٠-٩]{2})$""")
            val mMmDdOnly = pMmDdOnly.find(workingChunk)
            if (mMmDdOnly != null) {
                val rawM = mMmDdOnly.groupValues[1]
                val rawD = mMmDdOnly.groupValues[2]
                val mInt = toEnglishDigits(rawM).toIntOrNull() ?: -1
                val dInt = toEnglishDigits(rawD).toIntOrNull() ?: -1
                if (mInt in 1..12 && dInt in 1..31 && (chunks.size == 1 || segment.contains("تاریخ") || rawM.startsWith("0") || rawM.startsWith("۰") || rawM.startsWith("٠"))) {
                    tokens.add(TokenWithHint(rawM, FieldType.DATE_MONTH))
                    tokens.add(TokenWithHint(rawD, FieldType.DATE_DAY))
                    continue
                }
            }

            // Signed amount with leading sign: "-6,500,000" or "+250,000,000"
            val leadingSignMatch = Regex("""^([+\-])([\d۰-۹٠-٩,،\.]+)$""").find(workingChunk)
            if (leadingSignMatch != null) {
                tokens.add(TokenWithHint(leadingSignMatch.groupValues[1], FieldType.IGNORE))
                tokens.add(TokenWithHint(leadingSignMatch.groupValues[2], FieldType.IGNORE))
                continue
            }

            // Signed amount with trailing sign: "680,000-" or "680,000+"
            val trailingSignMatch = Regex("""^([\d۰-۹٠-٩,،\.]+)([+\-])$""").find(workingChunk)
            if (trailingSignMatch != null) {
                tokens.add(TokenWithHint(trailingSignMatch.groupValues[1], FieldType.IGNORE))
                tokens.add(TokenWithHint(trailingSignMatch.groupValues[2], FieldType.IGNORE))
                continue
            }

            // Tokenize remaining sub-tokens: dotted account numbers, amounts with commas, signs, and words
            val subTokenRegex = Regex("""([+\-])|([\d۰-۹٠-٩]+(?:\.[\d۰-۹٠-٩]+)+)|([\d۰-۹٠-٩]+(?:[,\.،][\d۰-۹٠-٩]+)+)|([\d۰-۹٠-٩]+)|([^\s\d۰-۹٠-٩+\-:,/،\._()]+)""")
            val matches = subTokenRegex.findAll(workingChunk).toList()
            if (matches.isNotEmpty()) {
                for (m in matches) {
                    val v = m.value.trim()
                    if (v.isNotBlank()) tokens.add(TokenWithHint(v, FieldType.IGNORE))
                }
            } else {
                tokens.add(TokenWithHint(workingChunk, FieldType.IGNORE))
            }
        }

        return tokens
    }

    fun cleanSharedText(text: String): String {
        return text
            .replace("%20", " ")
            .trim()
    }
}
