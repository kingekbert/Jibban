package com.example.util

import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.TransactionType
import com.example.data.local.relation.TransactionWithDetails
import com.example.ui.screens.scan_sms.ScannedSmsItem
import java.util.UUID

data class DetectedTransfer(
    val id: String = UUID.randomUUID().toString(),
    val withdrawalItem: ScannedSmsItem,
    val depositItem: ScannedSmsItem,
    val sourceAccount: AccountEntity?,
    val destAccount: AccountEntity?,
    val transferAmount: Long,
    val feeAmount: Long = 0L,
    val isRegistered: Boolean = false,
    val isAmbiguous: Boolean = false,
    val ambiguityReason: String? = null,
    val isPartiallyRegistered: Boolean = false
)

object TransferDetector {

    private const val MIN_TIME_DIFF_MS = -30L * 60L * 1000L // -30 minutes clock skew
    private const val MAX_TIME_DIFF_MS = 72L * 3600L * 1000L // +72 hours Paya/holiday clearing
    private const val MAX_ABSOLUTE_TRANSFER_FEE_RIALS = 500_000L // 50,000 Tomans ceiling
    private const val MAX_SMALL_TRANSFER_FEE_RIALS = 25_000L // 2,500 Tomans for small card-to-card transfers
    private const val MAX_TRANSFER_FEE_RATIO = 0.02 // 2% for larger transfers
    private const val MAX_SMALL_TRANSFER_FEE_RATIO = 0.20 // Never > 20% of principal even on tiny transfers

    private data class CandidateEdge(
        val withdrawal: ScannedSmsItem,
        val deposit: ScannedSmsItem,
        val srcAcc: AccountEntity?,
        val destAcc: AccountEntity?,
        val feeAmount: Long,
        val timeDiff: Long,
        val score: Long
    )

    /**
     * Sanitizes digit strings by converting Persian/Arabic digits to English digits
     * and stripping directional formatting marks (like \u202A, \u202C) and whitespace.
     */
    fun sanitizeDigits(input: String?): String {
        if (input == null) return ""
        val persianDigits = charArrayOf('۰', '۱', '۲', '۳', '۴', '۵', '۶', '۷', '۸', '۹')
        val arabicDigits = charArrayOf('٠', '١', '٢', '٣', '٤', '٥', '٦', '٧', '٨', '٩')
        val sb = StringBuilder()
        for (ch in input) {
            when {
                ch in '0'..'9' -> sb.append(ch)
                ch in persianDigits -> sb.append((ch - '۰' + '0'.code).toChar())
                ch in arabicDigits -> sb.append((ch - '٠' + '0'.code).toChar())
            }
        }
        return sb.toString()
    }

    /**
     * Evaluates whether a positive difference (`withdrawalAmount - depositAmount`) is a realistic
     * Iranian bank transfer fee (Card-to-Card / Paya / Satna) relative to [depositAmount].
     */
    internal fun isRealisticTransferFee(feeDiff: Long, depositAmount: Long): Boolean {
        if (feeDiff <= 0L || depositAmount <= 0L) return false
        if (feeDiff >= depositAmount) return false
        val smallCap = minOf(MAX_SMALL_TRANSFER_FEE_RIALS, (depositAmount * MAX_SMALL_TRANSFER_FEE_RATIO).toLong())
        val percentCap = (depositAmount * MAX_TRANSFER_FEE_RATIO).toLong()
        val maxAllowedFee = minOf(MAX_ABSOLUTE_TRANSFER_FEE_RIALS, maxOf(smallCap, percentCap))
        return feeDiff <= maxAllowedFee
    }

    /**
     * Identifies pairs of withdrawal and deposit SMS messages representing transfers
     * between the user's own accounts (Card-to-Card, Paya, Satna, etc.) using global
     * best-first matching with ambiguity & partial-registration detection.
     */
    fun findTransfers(
        items: List<ScannedSmsItem>,
        accounts: List<AccountEntity>,
        existingTransactions: List<TransactionWithDetails> = emptyList()
    ): List<DetectedTransfer> {
        val withdrawals = items.filter {
            it.parsedSms.transactionType == TransactionType.EXPENSE && (it.parsedSms.amount ?: 0L) > 0L
        }
        val deposits = items.filter {
            it.parsedSms.transactionType == TransactionType.INCOME && (it.parsedSms.amount ?: 0L) > 0L
        }
        if (withdrawals.isEmpty() || deposits.isEmpty()) return emptyList()

        val srcAccById = withdrawals.associate { it.id to matchAccount(it, accounts) }
        val destAccById = deposits.associate { it.id to matchAccount(it, accounts) }

        val candidateEdges = mutableListOf<CandidateEdge>()
        val candidatesPerWithdrawal = mutableMapOf<String, Int>()
        val candidatesPerDeposit = mutableMapOf<String, Int>()

        for (w in withdrawals) {
            val wAmt = w.parsedSms.amount ?: continue
            val wDate = if ((w.parsedSms.date ?: 0L) > 0L) w.parsedSms.date!! else w.date
            val srcAcc = srcAccById[w.id]

            for (d in deposits) {
                if (w.id == d.id) continue
                val dAmt = d.parsedSms.amount ?: continue
                val dDate = if ((d.parsedSms.date ?: 0L) > 0L) d.parsedSms.date!! else d.date
                val destAcc = destAccById[d.id]

                // Source and destination accounts cannot be identical
                if (srcAcc != null && destAcc != null && srcAcc.id == destAcc.id) {
                    continue
                }

                // Amount check: exact match or difference within realistic bank transfer fee
                val isExact = (wAmt == dAmt)
                val diff = wAmt - dAmt
                val isWithFee = (!isExact && isRealisticTransferFee(diff, dAmt))
                if (!isExact && !isWithFee) continue

                // Time window: -30 minutes to +72 hours
                val timeDiff = dDate - wDate
                if (timeDiff < MIN_TIME_DIFF_MS || timeDiff > MAX_TIME_DIFF_MS) continue

                val exactPenalty = if (isExact) 0L else 5_000_000L
                val accountPenalty = if (srcAcc != null && destAcc != null) 0L else 10_000_000L
                val clockSkewPenalty = if (timeDiff >= 0L) 0L else 2_000_000L
                val score = kotlin.math.abs(timeDiff) + exactPenalty + accountPenalty + clockSkewPenalty

                candidateEdges.add(
                    CandidateEdge(
                        withdrawal = w,
                        deposit = d,
                        srcAcc = srcAcc,
                        destAcc = destAcc,
                        feeAmount = if (isExact) 0L else diff,
                        timeDiff = timeDiff,
                        score = score
                    )
                )
                candidatesPerWithdrawal[w.id] = (candidatesPerWithdrawal[w.id] ?: 0) + 1
                candidatesPerDeposit[d.id] = (candidatesPerDeposit[d.id] ?: 0) + 1
            }
        }

        if (candidateEdges.isEmpty()) return emptyList()

        // Global best-first matching (order-independent)
        val sortedEdges = candidateEdges.sortedWith(
            compareBy<CandidateEdge> { it.score }
                .thenBy { kotlin.math.abs(it.timeDiff) }
                .thenBy { it.withdrawal.id }
                .thenBy { it.deposit.id }
        )

        val pairedWithdrawals = mutableSetOf<String>()
        val pairedDeposits = mutableSetOf<String>()
        val results = mutableListOf<DetectedTransfer>()

        val storedTokenSets = existingTransactions
            .map { SmsHashUtil.extractHashTokens(it.transaction.smsHash) }
            .filter { it.isNotEmpty() }

        for (edge in sortedEdges) {
            val w = edge.withdrawal
            val d = edge.deposit
            if (w.id in pairedWithdrawals || d.id in pairedDeposits) continue

            pairedWithdrawals.add(w.id)
            pairedDeposits.add(d.id)

            // Safe 2-account inference: only infer when there are exactly 2 accounts AND
            // the SMS with the missing account does not carry a conflicting explicit identifier.
            var inferredAccount = false
            val finalSrcAcc = edge.srcAcc ?: if (accounts.size == 2 && edge.destAcc != null) {
                val other = accounts.find { it.id != edge.destAcc.id }
                if (other != null && canSafelyInferAccount(w, other)) {
                    inferredAccount = true
                    other
                } else null
            } else null

            val finalDestAcc = edge.destAcc ?: if (accounts.size == 2 && finalSrcAcc != null) {
                val other = accounts.find { it.id != finalSrcAcc.id }
                if (other != null && canSafelyInferAccount(d, other)) {
                    inferredAccount = true
                    other
                } else null
            } else null

            val wTokens = SmsHashUtil.extractHashTokens(w.smsHash)
            val dTokens = SmsHashUtil.extractHashTokens(d.smsHash)
            val wInDb = wTokens.isNotEmpty() && storedTokenSets.any { stored -> wTokens.any { it in stored } }
            val dInDb = dTokens.isNotEmpty() && storedTokenSets.any { stored -> dTokens.any { it in stored } }
            val bothInSameTx = wTokens.isNotEmpty() && dTokens.isNotEmpty() &&
                storedTokenSets.any { stored -> wTokens.any { it in stored } && dTokens.any { it in stored } }

            val wReg = w.isRegistered || wInDb
            val dReg = d.isRegistered || dInDb
            val isRegistered = (wReg && dReg) || bothInSameTx
            val isPartiallyRegistered = !isRegistered && (wReg || dReg)

            val hasCompetingCandidates = (candidatesPerWithdrawal[w.id] ?: 0) > 1 ||
                (candidatesPerDeposit[d.id] ?: 0) > 1
            val missingAccountInfo = finalSrcAcc == null || finalDestAcc == null

            val ambiguityReason = when {
                isPartiallyRegistered ->
                    "یکی از دو پیامک این انتقال قبلاً ثبت شده است؛ برای جلوگیری از ثبت تکراری ابتدا بررسی کنید"
                hasCompetingCandidates ->
                    "چند پیامک مشابه در این بازه زمانی یافت شد؛ لطفاً پیش از ثبت بررسی کنید"
                missingAccountInfo ->
                    "حساب مبدأ یا مقصد به‌طور کامل شناسایی نشد؛ لطفاً پیش از ثبت انتخاب کنید"
                inferredAccount ->
                    "یکی از حساب‌ها به‌صورت تقریبی تشخیص داده شد؛ لطفاً پیش از ثبت تأیید کنید"
                else -> null
            }

            results.add(
                DetectedTransfer(
                    id = "${w.smsHash}_${d.smsHash}",
                    withdrawalItem = w,
                    depositItem = d,
                    sourceAccount = finalSrcAcc,
                    destAccount = finalDestAcc,
                    transferAmount = d.parsedSms.amount ?: (w.parsedSms.amount ?: 0L),
                    feeAmount = edge.feeAmount,
                    isRegistered = isRegistered,
                    isAmbiguous = ambiguityReason != null,
                    ambiguityReason = ambiguityReason,
                    isPartiallyRegistered = isPartiallyRegistered
                )
            )
        }

        return results
    }

    /**
     * Prevents unsafe 2-account inference when an SMS carries an explicit card/account identifier
     * that contradicts the candidate account's configured card/shaba numbers.
     */
    private fun canSafelyInferAccount(item: ScannedSmsItem, candidate: AccountEntity): Boolean {
        val cleanIdent = sanitizeDigits(item.parsedSms.accountIdentifier)
        if (cleanIdent.length < 4) return true

        val cardClean = sanitizeDigits(candidate.cardNumber)
        val shabaClean = sanitizeDigits(candidate.shabaNumber)
        if (cardClean.length < 4 && shabaClean.length < 4) return true

        val matchesCard = cardClean.length >= 4 &&
            (cardClean.contains(cleanIdent) || cleanIdent.contains(cardClean.takeLast(4)))
        val matchesShaba = shabaClean.length >= 4 &&
            (shabaClean.contains(cleanIdent) || cleanIdent.contains(shabaClean))
        return matchesCard || matchesShaba
    }

    /**
     * Ambiguity-safe account matching for transfer detection.
     * Never silently picks the first of multiple accounts sharing the same bank,
     * and never scans body text like "انتقال به بانک سامان" to misidentify the account.
     */
    fun matchAccount(item: ScannedSmsItem, accounts: List<AccountEntity>): AccountEntity? {
        if (accounts.isEmpty()) return null

        // 1. Honor already-resolved matchedAccountId if valid
        val prefId = item.matchedAccountId
        if (prefId != null && prefId > 0L) {
            accounts.find { it.id == prefId }?.let { return it }
        }

        val rawIdent = item.parsedSms.accountIdentifier?.trim() ?: ""
        val cleanIdent = sanitizeDigits(rawIdent)
        val bankName = item.parsedSms.bankName?.trim() ?: ""

        // 2. Explicit account/card identifier: require an unambiguous single match
        if (cleanIdent.length >= 4 || rawIdent.length >= 4) {
            val identMatches = accounts.filter { acc ->
                val cardClean = sanitizeDigits(acc.cardNumber)
                val shabaClean = sanitizeDigits(acc.shabaNumber)
                val nameClean = sanitizeDigits(acc.name)

                (cleanIdent.length >= 4 && cardClean.isNotBlank() &&
                    (cardClean.contains(cleanIdent) || (cardClean.length >= 4 && cleanIdent.contains(cardClean.takeLast(4))))) ||
                    (cleanIdent.length >= 4 && shabaClean.isNotBlank() &&
                        (shabaClean.contains(cleanIdent) || cleanIdent.contains(shabaClean))) ||
                    (cleanIdent.length >= 4 && nameClean.contains(cleanIdent)) ||
                    (rawIdent.length >= 4 && !rawIdent.all { it.isDigit() || it == '.' || it == '*' } &&
                        acc.name.contains(rawIdent, ignoreCase = true))
            }
            if (identMatches.size == 1) return identMatches.single()
            if (identMatches.size > 1) return null
            // Explicit identifier matched zero accounts -> do NOT blindly fall back to a conflicting account
            if (cleanIdent.length >= 4) {
                val accountsWithNoNumbers = accounts.filter {
                    sanitizeDigits(it.cardNumber).length < 4 && sanitizeDigits(it.shabaNumber).length < 4
                }
                if (accountsWithNoNumbers.isEmpty()) return null
            }
        }

        // 3. Unambiguous bankName match (single match only)
        if (bankName.isNotBlank() && !isGenericBankName(bankName)) {
            val normalizedKey = BankUtils.getNormalizedBankKey(bankName)
            val bankMatches = accounts.filter { acc ->
                acc.name.contains(bankName, ignoreCase = true) ||
                    (normalizedKey != null && BankUtils.getNormalizedBankKey(acc.name) == normalizedKey)
            }
            if (bankMatches.size == 1) return bankMatches.single()
            if (bankMatches.size > 1) return null
        }

        // 4. Header-line-only fallback (avoids matching destination bank names in body like "انتقال به بانک سامان")
        val headerLine = item.rawText.lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() }.orEmpty()
        if (headerLine.isNotBlank()) {
            val headerKey = BankUtils.getNormalizedBankKey(headerLine)
            val headerMatches = accounts.filter { acc ->
                val accKey = BankUtils.getNormalizedBankKey(acc.name)
                (headerKey != null && accKey != null && headerKey == accKey) ||
                    (acc.name.trim().length >= 3 && headerLine.contains(acc.name.trim(), ignoreCase = true))
            }
            if (headerMatches.size == 1) return headerMatches.single()
        }

        return null
    }

    private fun isGenericBankName(name: String): Boolean {
        val norm = SmsParser.normalizeForMatching(name)
        return norm.isEmpty() || norm == "بانک" || norm == "bank" || norm == "حساب"
    }
}

