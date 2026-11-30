package com.example.util

import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.AccountSmsSenderEntity
import com.example.data.local.entity.SmsPatternEntity
import com.example.data.local.entity.TransactionType
import com.example.data.repository.AccountSmsSenderRepository
import kotlin.math.abs

/**
 * Structured outcome of resolving an SMS to a user's bank account.
 *
 * - [resolvedAccount]: non-null ONLY when an unambiguous account was identified (either directly
 *   by card/Shaba/unique sender/unique bank, or via strict exact post-tx balance verification).
 * - [candidateAccounts]: when [isAmbiguous] is true, contains the exact competing candidate
 *   accounts (e.g. multiple accounts at the same bank/sender) so the UI can prompt 1-tap selection.
 * - [resolvedByBalance]: true when an otherwise ambiguous multi-account sender/bank SMS was
 *   deterministically disambiguated via exact post-transaction balance matching.
 */
data class AccountResolutionResult(
    val resolvedAccount: AccountEntity?,
    val candidateAccounts: List<AccountEntity> = emptyList(),
    val isAmbiguous: Boolean = false,
    val resolvedByBalance: Boolean = false
)

object SmsAccountMatcher {

    /**
     * Minimum balance separation required between the exact-matching account and every other
     * competing candidate account when disambiguating multi-account same-bank SMS via balance.
     */
    private const val BALANCE_DISAMBIGUATION_SAFETY_MARGIN = BalanceReconciliationEngine.ABSOLUTE_BANK_FEE_CEILING

    /**
     * Finds ALL AccountEntities linked to a given SMS sender address (supporting users who own
     * multiple accounts/cards at the same bank sharing one SMS sender).
     */
    fun findAllAccountsForSender(
        smsSender: String,
        allAccounts: List<AccountEntity>,
        allSenders: List<AccountSmsSenderEntity>
    ): List<AccountEntity> {
        if (smsSender.isBlank() || allSenders.isEmpty() || allAccounts.isEmpty()) return emptyList()

        val matchedAccountIds = allSenders
            .filter { senderEntity ->
                AccountSmsSenderRepository.matchesSender(smsSender, senderEntity.address)
            }
            .map { it.accountId }
            .toSet()

        if (matchedAccountIds.isEmpty()) return emptyList()
        return allAccounts.filter { it.id in matchedAccountIds }
    }

    /**
     * Finds the single unambiguous AccountEntity linked to a given SMS sender address.
     * Returns null if zero OR multiple accounts share the same sender (use [resolveAccountForSms]
     * or [resolveAccountWithCandidates] to disambiguate).
     */
    fun findAccountForSender(
        smsSender: String,
        allAccounts: List<AccountEntity>,
        allSenders: List<AccountSmsSenderEntity>
    ): AccountEntity? {
        return findAllAccountsForSender(smsSender, allAccounts, allSenders).singleOrNull()
    }

    /**
     * Attempts strict, deterministic balance-assisted disambiguation among 2+ competing candidate
     * accounts (e.g., two Bank Mellat accounts sharing one sender when the SMS omits card digits).
     *
     * Rules (zero false-positive guarantee):
     * 1. Requires a valid non-negative [smsBalance], positive [transactionAmount], and EXPENSE/INCOME type.
     * 2. Computes each candidate's expected post-transaction balance (`appBal + signedDelta` if not yet
     *    registered, or `appBal` if already registered).
     * 3. Resolves ONLY when **exactly one** candidate matches [smsBalance] with 0 Rial difference AND
     *    every other competing candidate with a known balance is separated from [smsBalance] by strictly
     *    more than [BALANCE_DISAMBIGUATION_SAFETY_MARGIN] (300,000 Rials), so nearby accounts or fee
     *    discrepancies can never cause misattribution.
     */
    private fun tryDisambiguateCandidatesByBalance(
        candidates: List<AccountEntity>,
        smsBalance: Long?,
        transactionAmount: Long?,
        transactionType: TransactionType?,
        candidateBalancesAtSmsDate: Map<Long, Long>
    ): AccountResolutionResult {
        if (candidates.size < 2) {
            return AccountResolutionResult(
                resolvedAccount = candidates.singleOrNull(),
                candidateAccounts = candidates,
                isAmbiguous = false
            )
        }
        if (smsBalance == null || smsBalance < 0L ||
            transactionAmount == null || transactionAmount <= 0L ||
            (transactionType != TransactionType.EXPENSE && transactionType != TransactionType.INCOME) ||
            candidateBalancesAtSmsDate.isEmpty()
        ) {
            return AccountResolutionResult(
                resolvedAccount = null,
                candidateAccounts = candidates,
                isAmbiguous = true
            )
        }

        val signedDelta = if (transactionType == TransactionType.INCOME) transactionAmount else -transactionAmount
        // Require known balances for ALL competing candidates so an unknown account cannot silently tie
        if (!candidates.all { candidateBalancesAtSmsDate.containsKey(it.id) }) {
            return AccountResolutionResult(
                resolvedAccount = null,
                candidateAccounts = candidates,
                isAmbiguous = true
            )
        }

        val exactMatches = candidates.filter { acc ->
            val appBal = candidateBalancesAtSmsDate.getValue(acc.id)
            (appBal + signedDelta == smsBalance) || (appBal == smsBalance)
        }

        if (exactMatches.size == 1) {
            val winner = exactMatches.single()
            val allOthersFarEnough = candidates
                .filter { it.id != winner.id }
                .all { other ->
                    val otherBal = candidateBalancesAtSmsDate.getValue(other.id)
                    val distIfUnregistered = abs((otherBal + signedDelta) - smsBalance)
                    val distIfRegistered = abs(otherBal - smsBalance)
                    minOf(distIfUnregistered, distIfRegistered) > BALANCE_DISAMBIGUATION_SAFETY_MARGIN
                }
            if (allOthersFarEnough) {
                return AccountResolutionResult(
                    resolvedAccount = winner,
                    candidateAccounts = candidates,
                    isAmbiguous = false,
                    resolvedByBalance = true
                )
            }
        }

        return AccountResolutionResult(
            resolvedAccount = null,
            candidateAccounts = candidates,
            isAmbiguous = true
        )
    }

    /**
     * Single source of truth for ambiguity-safe account resolution with full candidate metadata
     * and optional deterministic balance-assisted disambiguation.
     */
    fun resolveAccountWithCandidates(
        smsSender: String,
        accountIdent: String,
        bankName: String,
        allAccounts: List<AccountEntity>,
        allSenders: List<AccountSmsSenderEntity>,
        smsBalance: Long? = null,
        transactionAmount: Long? = null,
        transactionType: TransactionType? = null,
        candidateBalancesAtSmsDate: Map<Long, Long> = emptyMap()
    ): AccountResolutionResult {
        if (allAccounts.isEmpty()) return AccountResolutionResult(null)

        val senderAccounts = findAllAccountsForSender(smsSender, allAccounts, allSenders)
        val rawIdent = accountIdent.trim()
        val cleanDigits = TransferDetector.sanitizeDigits(rawIdent)
        val hasStrongIdent = cleanDigits.length >= 4 || rawIdent.length >= 4

        fun matchesIdent(acc: AccountEntity): Boolean {
            val cardDigits = TransferDetector.sanitizeDigits(acc.cardNumber)
            val shabaDigits = TransferDetector.sanitizeDigits(acc.shabaNumber)
            val nameDigits = TransferDetector.sanitizeDigits(acc.name)

            val cardMatch = cleanDigits.length >= 4 && cardDigits.isNotEmpty() && (
                cardDigits.contains(cleanDigits) ||
                    (cardDigits.length >= 4 && cleanDigits.contains(cardDigits.takeLast(4)))
                )
            val shabaMatch = cleanDigits.length >= 4 && shabaDigits.isNotEmpty() && (
                shabaDigits.contains(cleanDigits) || cleanDigits.contains(shabaDigits)
                )
            val nameDigitMatch = cleanDigits.length >= 4 && nameDigits.isNotEmpty() && nameDigits.contains(cleanDigits)
            val nameTextMatch = rawIdent.length >= 4 && !rawIdent.all { it.isDigit() || it == '.' || it == '*' } &&
                acc.name.contains(rawIdent, ignoreCase = true)

            return cardMatch || shabaMatch || nameDigitMatch || nameTextMatch
        }

        if (hasStrongIdent) {
            if (senderAccounts.isNotEmpty()) {
                val senderIdentMatches = senderAccounts.filter(::matchesIdent)
                if (senderIdentMatches.size == 1) {
                    return AccountResolutionResult(senderIdentMatches.single(), senderIdentMatches, isAmbiguous = false)
                }
                if (senderIdentMatches.size > 1) {
                    return tryDisambiguateCandidatesByBalance(
                        candidates = senderIdentMatches,
                        smsBalance = smsBalance,
                        transactionAmount = transactionAmount,
                        transactionType = transactionType,
                        candidateBalancesAtSmsDate = candidateBalancesAtSmsDate
                    )
                }
            }

            val globalIdentMatches = allAccounts.filter(::matchesIdent)
            if (globalIdentMatches.size == 1) {
                return AccountResolutionResult(globalIdentMatches.single(), globalIdentMatches, isAmbiguous = false)
            }
            if (globalIdentMatches.size > 1) {
                return tryDisambiguateCandidatesByBalance(
                    candidates = globalIdentMatches,
                    smsBalance = smsBalance,
                    transactionAmount = transactionAmount,
                    transactionType = transactionType,
                    candidateBalancesAtSmsDate = candidateBalancesAtSmsDate
                )
            }

            // Explicit card/account identifier matched zero known accounts.
            // Only fall back to a unique sender account if that account has NO configured card/shaba
            // that would contradict the SMS identifier.
            if (senderAccounts.size == 1) {
                val singleSenderAcc = senderAccounts.single()
                val hasConfiguredNumbers = TransferDetector.sanitizeDigits(singleSenderAcc.cardNumber).length >= 4 ||
                    TransferDetector.sanitizeDigits(singleSenderAcc.shabaNumber).length >= 4
                if (!hasConfiguredNumbers) {
                    return AccountResolutionResult(singleSenderAcc, senderAccounts, isAmbiguous = false)
                }
            }
            return AccountResolutionResult(null)
        }

        // No explicit account identifier in SMS:
        if (senderAccounts.size == 1) {
            return AccountResolutionResult(senderAccounts.single(), senderAccounts, isAmbiguous = false)
        }
        if (senderAccounts.size > 1) {
            // Multiple accounts share this bank sender and SMS has no card/account digits:
            // attempt strict exact-balance disambiguation, else surface exact candidate list.
            return tryDisambiguateCandidatesByBalance(
                candidates = senderAccounts,
                smsBalance = smsBalance,
                transactionAmount = transactionAmount,
                transactionType = transactionType,
                candidateBalancesAtSmsDate = candidateBalancesAtSmsDate
            )
        }

        // Fallback: bank name match
        val cleanBank = bankName.trim()
        if (cleanBank.isNotBlank() && !isGenericBankLabel(cleanBank)) {
            val bankKey = BankUtils.getNormalizedBankKey(cleanBank)
            val detectedBankId = BankLogos.detectBank(null, cleanBank)?.id
            val strippedBank = stripBankPrefix(cleanBank)

            val bankMatches = allAccounts.filter { acc ->
                val accKey = BankUtils.getNormalizedBankKey(acc.name)
                val accBankId = acc.logoResName ?: BankLogos.detectBank(acc.cardNumber, acc.name)?.id
                val strippedAcc = stripBankPrefix(acc.name)
                (bankKey != null && accKey != null && bankKey == accKey) ||
                    (detectedBankId != null && accBankId != null && detectedBankId == accBankId) ||
                    (strippedBank.length >= 2 && strippedAcc.length >= 2 && (
                        strippedAcc.equals(strippedBank, ignoreCase = true) ||
                            strippedAcc.contains(strippedBank, ignoreCase = true) ||
                            strippedBank.contains(strippedAcc, ignoreCase = true)
                        ))
            }
            if (bankMatches.size == 1) {
                return AccountResolutionResult(bankMatches.single(), bankMatches, isAmbiguous = false)
            }
            if (bankMatches.size > 1) {
                return tryDisambiguateCandidatesByBalance(
                    candidates = bankMatches,
                    smsBalance = smsBalance,
                    transactionAmount = transactionAmount,
                    transactionType = transactionType,
                    candidateBalancesAtSmsDate = candidateBalancesAtSmsDate
                )
            }
        }

        return AccountResolutionResult(null)
    }

    /**
     * Backward-compatible ambiguity-safe account resolution returning only the unambiguous
     * [AccountEntity] or null.
     */
    fun resolveAccountForSms(
        smsSender: String,
        accountIdent: String,
        bankName: String,
        allAccounts: List<AccountEntity>,
        allSenders: List<AccountSmsSenderEntity>
    ): AccountEntity? {
        return resolveAccountWithCandidates(
            smsSender = smsSender,
            accountIdent = accountIdent,
            bankName = bankName,
            allAccounts = allAccounts,
            allSenders = allSenders
        ).resolvedAccount
    }

    private fun isGenericBankLabel(label: String): Boolean {
        val norm = SmsParser.normalizeForMatching(label)
        return norm.isEmpty() || norm == "بانک" || norm == "bank" || norm == "حساب"
    }

    private fun stripBankPrefix(name: String): String {
        return SmsParser.normalizeForMatching(name)
            .removePrefix("بانک ")
            .removePrefix("حساب ")
            .removePrefix("کارت ")
            .trim()
    }

    /**
     * Determines whether an SmsPatternEntity belongs to a specific AccountEntity.
     */
    fun isPatternForAccount(pattern: SmsPatternEntity, account: AccountEntity): Boolean {
        val ident = pattern.accountIdentifier.trim()
        val identDigits = TransferDetector.sanitizeDigits(ident)
        val bank = pattern.bankName?.trim() ?: ""

        val card = TransferDetector.sanitizeDigits(account.cardNumber)
        val shaba = TransferDetector.sanitizeDigits(account.shabaNumber)
        val accName = account.name.trim()

        if (card.isNotBlank() && identDigits.length >= 4) {
            if (card.contains(identDigits) || (card.length >= 4 && identDigits.contains(card.takeLast(4)))) return true
        }
        if (shaba.isNotBlank() && identDigits.length >= 4) {
            if (shaba.contains(identDigits)) return true
        }
        if (accName.isNotBlank()) {
            if (ident.isNotBlank() && (accName.contains(ident, ignoreCase = true) || ident.contains(accName, ignoreCase = true))) return true
            if (bank.isNotBlank() && !isGenericBankLabel(bank) && (accName.contains(bank, ignoreCase = true) || bank.contains(accName, ignoreCase = true))) return true
        }

        return false
    }

    /**
     * Parses an SMS text with sender priority and returns both the [ParsedSms] and the rich
     * [AccountResolutionResult] (supporting optional balance-assisted disambiguation via
     * [balanceProvider], invoked ONLY when 2+ competing accounts exist and SMS has a balance).
     */
    suspend fun parseSmsWithSenderPriorityAndResolution(
        body: String,
        smsSender: String,
        allAccounts: List<AccountEntity>,
        allSenders: List<AccountSmsSenderEntity>,
        patterns: List<SmsPatternEntity>,
        balanceProvider: (suspend (candidateIds: List<Long>) -> Map<Long, Long>)? = null
    ): Pair<ParsedSms, AccountResolutionResult> {
        if (SmsParser.isNonTransactionOrOtpSms(body)) {
            return Pair(ParsedSms(), AccountResolutionResult(null))
        }

        val senderAccounts = findAllAccountsForSender(smsSender, allAccounts, allSenders)

        var parsedResult: ParsedSms? = null
        if (senderAccounts.isNotEmpty()) {
            val accountPatterns = patterns.filter { pat ->
                senderAccounts.any { acc -> isPatternForAccount(pat, acc) }
            }
            val otherPatterns = patterns.filterNot { it in accountPatterns }

            if (accountPatterns.isNotEmpty()) {
                val parsed = SmsParser.parse(body, accountPatterns)
                if (parsed.amount != null && parsed.amount > 0L && parsed.transactionType != null) {
                    parsedResult = parsed
                }
            }
            if (parsedResult == null && otherPatterns.isNotEmpty()) {
                val parsedFallback = SmsParser.parse(body, otherPatterns)
                if (parsedFallback.amount != null && parsedFallback.amount > 0L && parsedFallback.transactionType != null) {
                    parsedResult = parsedFallback
                }
            }
        }

        val finalParsed = parsedResult ?: SmsParser.parse(body, patterns)
        val extractedBalance = finalParsed.balance ?: PatternMatcher.extractBalanceFromText(body)

        var resolution = resolveAccountWithCandidates(
            smsSender = smsSender,
            accountIdent = finalParsed.accountIdentifier.orEmpty(),
            bankName = finalParsed.bankName.orEmpty(),
            allAccounts = allAccounts,
            allSenders = allSenders
        )

        // If ambiguous among 2+ candidates and the SMS includes a balance, query candidate balances
        // and attempt strict exact-balance disambiguation.
        if (resolution.isAmbiguous &&
            resolution.candidateAccounts.size >= 2 &&
            extractedBalance != null &&
            finalParsed.amount != null &&
            finalParsed.amount > 0L &&
            balanceProvider != null
        ) {
            val candidateBalances = runCatching {
                balanceProvider(resolution.candidateAccounts.map { it.id })
            }.getOrDefault(emptyMap())
            if (candidateBalances.isNotEmpty()) {
                resolution = resolveAccountWithCandidates(
                    smsSender = smsSender,
                    accountIdent = finalParsed.accountIdentifier.orEmpty(),
                    bankName = finalParsed.bankName.orEmpty(),
                    allAccounts = allAccounts,
                    allSenders = allSenders,
                    smsBalance = extractedBalance,
                    transactionAmount = finalParsed.amount,
                    transactionType = finalParsed.transactionType,
                    candidateBalancesAtSmsDate = candidateBalances
                )
            }
        }

        return Pair(finalParsed, resolution)
    }

    /**
     * Parses an SMS text with sender priority and ambiguity-safe account resolution.
     * Backward-compatible synchronous overload.
     */
    fun parseSmsWithSenderPriority(
        body: String,
        smsSender: String,
        allAccounts: List<AccountEntity>,
        allSenders: List<AccountSmsSenderEntity>,
        patterns: List<SmsPatternEntity>
    ): Pair<ParsedSms, AccountEntity?> {
        if (SmsParser.isNonTransactionOrOtpSms(body)) {
            return Pair(ParsedSms(), null)
        }

        val senderAccounts = findAllAccountsForSender(smsSender, allAccounts, allSenders)

        var parsedResult: ParsedSms? = null
        if (senderAccounts.isNotEmpty()) {
            val accountPatterns = patterns.filter { pat ->
                senderAccounts.any { acc -> isPatternForAccount(pat, acc) }
            }
            val otherPatterns = patterns.filterNot { it in accountPatterns }

            if (accountPatterns.isNotEmpty()) {
                val parsed = SmsParser.parse(body, accountPatterns)
                if (parsed.amount != null && parsed.amount > 0L && parsed.transactionType != null) {
                    parsedResult = parsed
                }
            }
            if (parsedResult == null && otherPatterns.isNotEmpty()) {
                val parsedFallback = SmsParser.parse(body, otherPatterns)
                if (parsedFallback.amount != null && parsedFallback.amount > 0L && parsedFallback.transactionType != null) {
                    parsedResult = parsedFallback
                }
            }
        }

        val finalParsed = parsedResult ?: SmsParser.parse(body, patterns)
        val resolvedAccount = resolveAccountForSms(
            smsSender = smsSender,
            accountIdent = finalParsed.accountIdentifier.orEmpty(),
            bankName = finalParsed.bankName.orEmpty(),
            allAccounts = allAccounts,
            allSenders = allSenders
        )
        return Pair(finalParsed, resolvedAccount)
    }

    /**
     * Expands a configured bank SMS sender address into safe exact-match query variants
     * for Android's SMS ContentProvider (`address IN (?, ...)`), covering Iranian numeric
     * prefixes (`+98`, `0098`, `98`, `0`, bare) and alphanumeric casing variants without
     * relying on SQL functions that strict OEM providers may reject.
     */
    fun expandSenderQueryVariants(address: String): List<String> {
        val trimmed = address.trim()
        if (trimmed.isBlank()) return emptyList()

        val variants = LinkedHashSet<String>()
        variants.add(trimmed)

        val isNumericLike = trimmed.all { it.isDigit() || it == '+' || it == '-' || it == ' ' }
        if (isNumericLike) {
            val cleaned = trimmed.filter { it.isDigit() || it == '+' }
            val digitsOnly = trimmed.filter { it.isDigit() }
            if (cleaned.isNotBlank()) variants.add(cleaned)
            if (digitsOnly.isNotBlank()) variants.add(digitsOnly)

            val core = digitsOnly
                .removePrefix("0098")
                .removePrefix("98")
                .trimStart('0')

            if (core.isNotBlank()) {
                variants.add(core)
                variants.add("0$core")
                variants.add("98$core")
                variants.add("+98$core")
                variants.add("0098$core")
            }
        } else {
            variants.add(trimmed.uppercase(java.util.Locale.ROOT))
            variants.add(trimmed.lowercase(java.util.Locale.ROOT))
        }

        return variants.toList()
    }

    /**
     * Builds SQLite query selection and arguments for querying the SMS inbox.
     * Whenever any account has configured bank SMS senders, restricts the query strictly
     * to those configured senders (with prefix/case variants) so scanning is dramatically faster.
     * Falls back to scanning the full inbox for the timeframe only when no bank SMS senders
     * are configured at all.
     */
    fun buildSmsQuerySelection(
        startTime: Long,
        allAccounts: List<AccountEntity>,
        allSenders: List<AccountSmsSenderEntity>
    ): Pair<String, Array<String>> {
        val validAccountIds = allAccounts.map { it.id }.toSet()
        val activeSenders = if (validAccountIds.isNotEmpty()) {
            allSenders.filter { it.accountId in validAccountIds }
        } else {
            allSenders
        }

        val queryAddresses = activeSenders
            .map { it.address.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .flatMap { expandSenderQueryVariants(it) }
            .distinct()

        if (queryAddresses.isNotEmpty()) {
            val placeholders = queryAddresses.joinToString(",") { "?" }
            val selection = "date >= ? AND address IN ($placeholders)"
            val args = arrayOf(startTime.toString()) + queryAddresses.toTypedArray()
            return Pair(selection, args)
        }

        return Pair("date >= ?", arrayOf(startTime.toString()))
    }
}
