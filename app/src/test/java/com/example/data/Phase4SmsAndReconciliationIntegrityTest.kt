package com.example.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.FinTrackDatabase
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.AccountSmsSenderEntity
import com.example.data.local.entity.AccountType
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.CategoryType
import com.example.data.local.entity.ExtractedField
import com.example.data.local.entity.FieldType
import com.example.data.local.entity.GroupExpenseShareMode
import com.example.data.local.entity.SmsPatternEntity
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.local.relation.TransactionWithDetails
import com.example.data.repository.AccountRepository
import com.example.data.repository.AccountSmsSenderRepository
import com.example.data.repository.CategoryRepository
import com.example.data.repository.DuplicateSmsTransactionException
import com.example.data.repository.GroupExpenseRepository
import com.example.data.repository.ReconciliationRepository
import com.example.data.repository.TransactionRepository
import com.example.domain.usecase.AddTransactionUseCase
import com.example.domain.validation.FinancialValidationException
import com.example.ui.screens.scan_sms.PreConfirmViewModel
import com.example.ui.screens.scan_sms.ScannedSmsItem
import com.example.util.BalanceReconciliationEngine
import com.example.util.JalaliDate
import com.example.util.ParsedSms
import com.example.util.PatternMatcher
import com.example.util.SmsAccountMatcher
import com.example.util.SmsDeduplicator
import com.example.util.SmsHashUtil
import com.example.util.SmsParser
import com.example.util.TransferDetector
import com.example.widget.WidgetQuickRegisterEngine
import com.example.widget.WidgetRegisterResult
import com.example.widget.WidgetRegistrationGateway
import com.google.gson.Gson
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Comprehensive Phase 4 regression suite verifying:
 * A. SMS parsing correctness (OTPs/non-financial/failed notices, Toman->Rial conversion,
 *    Persian/Arabic/English digits, dotted/card numbers rejected as amount, direction & refund
 *    handling, conflicting sign/type rejection, strict Jalali date validation, multi-account
 *    sender disambiguation).
 * B. Duplicate prevention (primary + legacy hash conflicts across TransactionRepository,
 *    AddTransactionUseCase, GroupExpenseRepository, WidgetQuickRegisterEngine; concurrent
 *    registration race; 1-to-1 manual matching & same-bank multi-card non-suppression).
 * C. Transfer detection (realistic fee cap, order-independent global best-first matching,
 *    ambiguous & partially registered flags, safe 2-account inference).
 * D. Balance reconciliation (point-in-time comparison for latest snapshot, historical target
 *    reconciliation, idempotency across repeated actions, bank fee ceiling, ambiguity-safe
 *    subset sum, atomic batch rollback on invalid candidates).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase4SmsAndReconciliationIntegrityTest {

    private lateinit var db: FinTrackDatabase
    private lateinit var txRepo: TransactionRepository
    private lateinit var groupRepo: GroupExpenseRepository
    private lateinit var addTxUseCase: AddTransactionUseCase
    private lateinit var reconRepo: ReconciliationRepository

    private var mellatAccId = 0L
    private var samanAccId = 0L
    private var expenseCatId = 0L
    private var incomeCatId = 0L

    private val gson = Gson()
    private val baseTime = 1_740_000_000_000L

    @Before
    fun setup() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, FinTrackDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        txRepo = TransactionRepository(db.transactionDao(), db)
        groupRepo = GroupExpenseRepository(db)
        addTxUseCase = AddTransactionUseCase(txRepo)
        reconRepo = ReconciliationRepository(db)

        mellatAccId = db.accountDao().insert(
            AccountEntity(
                name = "بانک ملت",
                type = AccountType.BANK,
                initialBalance = 10_000_000L,
                color = 1,
                icon = "bank",
                cardNumber = "6104337711112222"
            )
        )
        samanAccId = db.accountDao().insert(
            AccountEntity(
                name = "بانک سامان",
                type = AccountType.BANK,
                initialBalance = 5_000_000L,
                color = 2,
                icon = "bank",
                cardNumber = "6219861099998888"
            )
        )
        expenseCatId = db.categoryDao().insert(
            CategoryEntity(name = "خوراک", type = CategoryType.EXPENSE, color = 1, icon = "food")
        )
        incomeCatId = db.categoryDao().insert(
            CategoryEntity(name = "درآمد", type = CategoryType.INCOME, color = 2, icon = "income")
        )
    }

    @After
    fun teardown() {
        db.close()
    }

    private fun buildPattern(
        sampleSms: String,
        fields: List<ExtractedField>,
        accountIdent: String = "",
        bankName: String? = "بانک ملت"
    ): SmsPatternEntity {
        return SmsPatternEntity(
            id = 1L,
            accountIdentifier = accountIdent,
            sampleSms = sampleSms,
            extractedFields = gson.toJson(fields),
            bankName = bankName,
            isActive = true
        )
    }

    // ==================== SECTION A: SMS PARSING CORRECTNESS ====================

    @Test
    fun `A1 OTP verification and failed transaction notices are rejected`() {
        val sampleSms = "بانک ملت\nبرداشت\n500,000 ریال\nمانده 9,500,000\n1404/05/10 12:30"
        val pattern = buildPattern(
            sampleSms = sampleSms,
            fields = listOf(
                ExtractedField("بانک", 0, FieldType.BANK_NAME),
                ExtractedField("ملت", 0, FieldType.IGNORE),
                ExtractedField("برداشت", 1, FieldType.TRANSACTION_TYPE),
                ExtractedField("500,000", 2, FieldType.AMOUNT),
                ExtractedField("ریال", 2, FieldType.IGNORE),
                ExtractedField("مانده", 3, FieldType.IGNORE),
                ExtractedField("9,500,000", 3, FieldType.BALANCE),
                ExtractedField("1404", 4, FieldType.DATE_YEAR),
                ExtractedField("05", 4, FieldType.DATE_MONTH),
                ExtractedField("10", 4, FieldType.DATE_DAY),
                ExtractedField("12", 4, FieldType.TIME_HOUR),
                ExtractedField("30", 4, FieldType.TIME_MINUTE)
            )
        )

        val rejectedSamples = listOf(
            "بانک ملت\nرمز پویا: 654321\nمبلغ 500,000 ریال\n1404/05/10 12:30",
            "بانك ملت\nكـد تـأييـد ورود: 123456\nبرداشت 500,000 ریال",
            "بانک ملت\nتراکنش ناموفق به مبلغ 500,000 ریال\nموجودی ناکافی\n1404/05/10 12:30",
            "Your OTP code is 492011 for purchase of 500,000 IRR"
        )

        for (sms in rejectedSamples) {
            assertTrue("Expected non-transaction rejection for: $sms", SmsParser.isNonTransactionOrOtpSms(sms))
            val parsed = SmsParser.parse(sms, listOf(pattern))
            assertNull("Rejected SMS must yield null amount: $sms", parsed.amount)
            assertNull("Rejected SMS must yield null type: $sms", parsed.transactionType)
            assertNull("PatternMatcher must reject OTP/failed SMS: $sms", PatternMatcher.match(sms, listOf(pattern)))
        }
    }

    @Test
    fun `A2 Toman amounts and balances convert accurately to Rials while Rial remains unchanged`() {
        val tomanSample = "بانک ملت\nبرداشت\n50,000 تومان\nمانده 1,200,000 تومان\n1404/05/10 10:15"
        val fields = listOf(
            ExtractedField("بانک", 0, FieldType.BANK_NAME),
            ExtractedField("ملت", 0, FieldType.IGNORE),
            ExtractedField("برداشت", 1, FieldType.TRANSACTION_TYPE),
            ExtractedField("50,000", 2, FieldType.AMOUNT),
            ExtractedField("تومان", 2, FieldType.IGNORE),
            ExtractedField("مانده", 3, FieldType.IGNORE),
            ExtractedField("1,200,000", 3, FieldType.BALANCE),
            ExtractedField("تومان", 3, FieldType.IGNORE),
            ExtractedField("1404", 4, FieldType.DATE_YEAR),
            ExtractedField("05", 4, FieldType.DATE_MONTH),
            ExtractedField("10", 4, FieldType.DATE_DAY),
            ExtractedField("10", 4, FieldType.TIME_HOUR),
            ExtractedField("15", 4, FieldType.TIME_MINUTE)
        )
        val pattern = buildPattern(tomanSample, fields)

        val parsedToman = PatternMatcher.match(tomanSample, listOf(pattern))
        assertNotNull(parsedToman)
        assertEquals(500_000L, parsedToman!!.amount)
        assertEquals(12_000_000L, parsedToman.balance)
        assertEquals(TransactionType.EXPENSE, parsedToman.transactionType)

        // Same structure in Rials must stay 50,000 and 1,200,000
        val rialSms = "بانک ملت\nبرداشت\n50,000 ریال\nمانده 1,200,000 ریال\n1404/05/10 10:15"
        val parsedRial = PatternMatcher.match(rialSms, listOf(pattern))
        assertNotNull(parsedRial)
        assertEquals(50_000L, parsedRial!!.amount)
        assertEquals(1_200_000L, parsedRial.balance)
    }

    @Test
    fun `A3 Persian Arabic digits refund direction and conflicting cues are handled strictly`() {
        val sample = "بانک ملت\nواریز\n+\n250,000 ریال\n1404/05/10 09:00"
        val fields = listOf(
            ExtractedField("بانک", 0, FieldType.BANK_NAME),
            ExtractedField("ملت", 0, FieldType.IGNORE),
            ExtractedField("واریز", 1, FieldType.TRANSACTION_TYPE),
            ExtractedField("+", 2, FieldType.SIGN),
            ExtractedField("250,000", 3, FieldType.AMOUNT),
            ExtractedField("ریال", 3, FieldType.IGNORE),
            ExtractedField("1404", 4, FieldType.DATE_YEAR),
            ExtractedField("05", 4, FieldType.DATE_MONTH),
            ExtractedField("10", 4, FieldType.DATE_DAY),
            ExtractedField("09", 4, FieldType.TIME_HOUR),
            ExtractedField("00", 4, FieldType.TIME_MINUTE)
        )
        val pattern = buildPattern(sample, fields)

        // Arabic/Persian mixed digits + refund keyword ("برگشت") + "+" sign -> INCOME
        val refundSms = "بانك ملت\nبرگشت\n+\n٢٥٠,۰۰۰ ریال\n۱۴۰۴/٠٥/۱۰ ۰۹:۰۰"
        val parsedRefund = PatternMatcher.match(refundSms, listOf(pattern))
        assertNotNull(parsedRefund)
        assertEquals(TransactionType.INCOME, parsedRefund!!.transactionType)
        assertEquals(250_000L, parsedRefund.amount)

        // Conflicting direction cues ("واریز" vs Unicode minus "−") must be rejected
        val conflictingSms = "بانک ملت\nواریز\n−\n250,000 ریال\n1404/05/10 09:00"
        val parsedConflict = PatternMatcher.match(conflictingSms, listOf(pattern))
        assertNull("Conflicting TRANSACTION_TYPE and SIGN must reject SMS", parsedConflict)
    }

    @Test
    fun `A4 dotted account numbers and 16-digit card numbers are never accepted as monetary amounts`() {
        assertNull(PatternMatcher.parseMonetaryAmount("100.800.1234.1"))
        assertNull(PatternMatcher.parseMonetaryAmount("6104337711112222"))
        assertNull(PatternMatcher.parseMonetaryAmount("6104-33**-****-2222"))
        assertNull(PatternMatcher.parseMonetaryAmount("1404/05/10"))
        assertNull(PatternMatcher.parseMonetaryAmount("12:35"))
        assertEquals(1_250_000L, PatternMatcher.parseMonetaryAmount("۱,۲۵۰,۰۰۰"))
        assertEquals(1_250_000L, PatternMatcher.parseMonetaryAmount("125,000", multiplier = 10L))
    }

    @Test
    fun `A5 strict Jalali calendar validation rejects invalid dates and resolves 2-digit years accurately`() {
        // Invalid month (13) or invalid day (31 in Mehr = month 7 which has 30 days) -> null
        assertNull(
            PatternMatcher.parseDateTimeToTimestamp(
                dateStr = null, timeStr = null,
                yearStr = "1404", monthStr = "13", dayStr = "10", hourStr = "12", minStr = "00"
            )
        )
        assertNull(
            PatternMatcher.parseDateTimeToTimestamp(
                dateStr = null, timeStr = null,
                yearStr = "1404", monthStr = "07", dayStr = "31", hourStr = "12", minStr = "00"
            )
        )
        assertNull(
            PatternMatcher.parseDateTimeToTimestamp(
                dateStr = null, timeStr = null,
                yearStr = "1404", monthStr = "12", dayStr = "30", hourStr = "12", minStr = "00"
            )
        ) // 1404 is not a leap year

        // 2-digit year: 99 -> 1399, 04 -> 1404
        val ts99 = PatternMatcher.parseDateTimeToTimestamp(
            dateStr = null, timeStr = null,
            yearStr = "99", monthStr = "12", dayStr = "29", hourStr = "10", minStr = "30"
        )
        assertNotNull(ts99)
        val j99 = JalaliDate.fromTimestamp(ts99!!)
        assertEquals(1399, j99.year)
        assertEquals(12, j99.month)
        assertEquals(29, j99.day)

        val ts99Combined = PatternMatcher.parseDateTimeToTimestamp(dateStr = "99/12/29", timeStr = "10:30")
        assertNotNull(ts99Combined)
        assertEquals(1399, JalaliDate.fromTimestamp(ts99Combined!!).year)

        val ts04 = PatternMatcher.parseDateTimeToTimestamp(
            dateStr = null, timeStr = null,
            yearStr = "04", monthStr = "05", dayStr = "10", hourStr = "14", minStr = "20"
        )
        assertNotNull(ts04)
        val j04 = JalaliDate.fromTimestamp(ts04!!)
        assertEquals(1404, j04.year)
        assertEquals(5, j04.month)
        assertEquals(10, j04.day)

        // Time-only pattern (no date fields) must return null date instead of defaulting to 1 Farvardin
        val timeOnlySample = "بانک ملت\nبرداشت\n100,000 ریال\n14:30"
        val timeOnlyPattern = buildPattern(
            sampleSms = timeOnlySample,
            fields = listOf(
                ExtractedField("بانک", 0, FieldType.BANK_NAME),
                ExtractedField("ملت", 0, FieldType.IGNORE),
                ExtractedField("برداشت", 1, FieldType.TRANSACTION_TYPE),
                ExtractedField("100,000", 2, FieldType.AMOUNT),
                ExtractedField("ریال", 2, FieldType.IGNORE),
                ExtractedField("14", 3, FieldType.TIME_HOUR),
                ExtractedField("30", 3, FieldType.TIME_MINUTE)
            )
        )
        val matchedTimeOnly = PatternMatcher.match(timeOnlySample, listOf(timeOnlyPattern))
        assertNotNull(matchedTimeOnly)
        assertNull("Time-only SMS must not synthesize a fake 1 Farvardin date", matchedTimeOnly!!.date)
    }

    @Test
    fun `A6 multi-account per sender disambiguates by card digits and returns null when ambiguous or conflicting`() {
        val accA = AccountEntity(id = 1L, name = "ملت شخصی", type = AccountType.BANK, initialBalance = 0, color = 1, icon = "b", cardNumber = "6104337700001111")
        val accB = AccountEntity(id = 2L, name = "ملت کاری", type = AccountType.BANK, initialBalance = 0, color = 2, icon = "b", cardNumber = "6104337700002222")
        val allAccounts = listOf(accA, accB)
        val allSenders = listOf(
            AccountSmsSenderEntity(id = 1L, accountId = 1L, address = "+98200033"),
            AccountSmsSenderEntity(id = 2L, accountId = 2L, address = "+98200033")
        )

        // Ambiguous without card identifier -> must return null
        assertNull(
            SmsAccountMatcher.resolveAccountForSms(
                smsSender = "+98200033",
                accountIdent = "",
                bankName = "بانک ملت",
                allAccounts = allAccounts,
                allSenders = allSenders
            )
        )

        // Disambiguated by card last-4 -> returns exact matching account
        val resolvedA = SmsAccountMatcher.resolveAccountForSms(
            smsSender = "+98200033",
            accountIdent = "1111",
            bankName = "بانک ملت",
            allAccounts = allAccounts,
            allSenders = allSenders
        )
        assertEquals(1L, resolvedA?.id)

        val resolvedB = SmsAccountMatcher.resolveAccountForSms(
            smsSender = "+98200033",
            accountIdent = "2222",
            bankName = "بانک ملت",
            allAccounts = allAccounts,
            allSenders = allSenders
        )
        assertEquals(2L, resolvedB?.id)

        // Conflicting unknown card on single-account sender must NOT misattribute to wrong card
        val singleSenderList = listOf(AccountSmsSenderEntity(id = 1L, accountId = 1L, address = "+98200033"))
        assertNull(
            SmsAccountMatcher.resolveAccountForSms(
                smsSender = "+98200033",
                accountIdent = "9999",
                bankName = "بانک ملت",
                allAccounts = listOf(accA),
                allSenders = singleSenderList
            )
        )
    }

    // ==================== SECTION B: DUPLICATE PREVENTION ====================

    @Test
    fun `B1 primary and legacy hash duplicates are blocked across TransactionRepository AddTransactionUseCase and GroupExpenseRepository`() = runBlocking {
        val smsBody = "بانک ملت\nبرداشت 400,000 ریال"
        val sender = "+98200033"
        val legacyV1 = SmsHashUtil.calculateLegacyV1Hash(sender, 400_000L, baseTime, smsBody)
        val canonicalV2 = SmsHashUtil.calculateHash(sender, 400_000L, baseTime, smsBody, TransactionType.EXPENSE, "2222")
        val legacySet = SmsHashUtil.buildLegacyHashes(sender, 400_000L, baseTime, smsBody, "2222")

        // Insert original transaction using legacy v1 hash
        val insertedId = txRepo.insertTransaction(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 400_000L,
                accountId = mellatAccId,
                categoryId = expenseCatId,
                date = baseTime,
                smsHash = legacyV1
            )
        )
        assertTrue(insertedId > 0L)

        // Attempt duplicate via AddTransactionUseCase with canonical v2 hash + legacySet -> MUST fail with DuplicateSmsTransactionException
        val dupResult = addTxUseCase(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 400_000L,
                accountId = mellatAccId,
                categoryId = expenseCatId,
                date = baseTime,
                smsHash = canonicalV2
            ),
            alternateSmsHashes = legacySet
        )
        assertTrue(dupResult.isFailure)
        assertTrue(dupResult.exceptionOrNull() is DuplicateSmsTransactionException)

        // Attempt duplicate via GroupExpenseRepository.saveExpenseWithSharesAtomic -> MUST throw DuplicateSmsTransactionException
        val groupDupResult = addTxUseCase.addGroupExpenseWithShares(
            expenseTransaction = TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 400_000L,
                accountId = mellatAccId,
                categoryId = expenseCatId,
                date = baseTime,
                smsHash = canonicalV2
            ),
            shareMode = GroupExpenseShareMode.EQUAL,
            shares = listOf("علی" to 200_000L),
            repositoryOverride = groupRepo,
            alternateSmsHashes = legacySet
        )
        assertTrue(groupDupResult.isFailure)
        assertTrue(groupDupResult.exceptionOrNull() is DuplicateSmsTransactionException)

        // Ensure only 1 transaction exists in DB
        assertEquals(1, db.transactionDao().getAll().first().size)
    }

    @Test
    fun `B2 WidgetQuickRegisterEngine blocks legacy hash duplicates and records zero balance snapshots`() = runBlocking {
        val smsBody = "بانک ملت\nبرداشت 200,000 ریال\nمانده 0"
        val sender = "+98200033"
        val legacyV1 = SmsHashUtil.calculateLegacyV1Hash(sender, 200_000L, baseTime, smsBody)
        val canonicalV2 = SmsHashUtil.calculateHash(sender, 200_000L, baseTime, smsBody, TransactionType.EXPENSE, "2222")

        val pendingItem = ScannedSmsItem(
            id = canonicalV2,
            parsedSms = ParsedSms(
                amount = 200_000L,
                transactionType = TransactionType.EXPENSE,
                date = baseTime,
                bankName = "بانک ملت",
                accountIdentifier = "2222",
                balance = 0L
            ),
            rawText = smsBody,
            smsHash = canonicalV2,
            date = baseTime,
            matchedAccountId = mellatAccId,
            sender = sender
        )

        val pendingMap = mutableMapOf(canonicalV2 to pendingItem)
        val recordedSnapshots = mutableListOf<Long>()

        val gateway = object : WidgetRegistrationGateway {
            override fun isAppLocked(): Boolean = false
            override fun findPendingItem(smsHash: String): ScannedSmsItem? = pendingMap[smsHash]
            override fun removePendingItem(smsHash: String) { pendingMap.remove(smsHash) }
            override suspend fun isSmsHashRegistered(smsHash: String): Boolean =
                txRepo.isSmsHashRegistered(smsHash)
            override suspend fun isSmsHashRegistered(smsHash: String, alternateHashes: Set<String>): Boolean =
                txRepo.isSmsHashRegistered(smsHash, alternateHashes)
            override suspend fun getAllAccounts(): List<AccountEntity> = db.accountDao().getAll().first()
            override suspend fun getAllCategories(): List<CategoryEntity> = db.categoryDao().getAll().first()
            override fun resolveFallbackCategory(
                hintText: String,
                compatibleCategories: List<CategoryEntity>,
                txType: TransactionType
            ): CategoryEntity? = compatibleCategories.firstOrNull()
            override fun rememberLastUsedCategory(txType: TransactionType, categoryId: Long) = Unit
            override suspend fun trySettleMatchingDongShare(transaction: TransactionEntity): Boolean = false
            override suspend fun insertTransaction(transaction: TransactionEntity): Result<Long> =
                addTxUseCase(transaction)
            override suspend fun insertTransaction(
                transaction: TransactionEntity,
                alternateHashes: Set<String>
            ): Result<Long> = addTxUseCase(transaction, alternateSmsHashes = alternateHashes)
            override suspend fun recordBalanceSnapshot(accountId: Long, smsDate: Long, balance: Long, smsHash: String) {
                recordedSnapshots.add(balance)
                reconRepo.recordSnapshot(accountId, smsDate, balance, smsHash)
            }
        }

        val engine = WidgetQuickRegisterEngine(gateway = gateway, clock = { baseTime + 10_000L })

        // First: verify zero balance snapshot is recorded when registering cleanly
        val firstRes = engine.register(canonicalV2, expenseCatId)
        assertTrue("Expected Success, got $firstRes", firstRes is WidgetRegisterResult.Success)
        assertEquals(listOf(0L), recordedSnapshots)

        // Second: seed another SMS under legacyV1 hash and verify widget detects duplicate via legacy hash
        val smsBody2 = "بانک ملت\nبرداشت 300,000 ریال"
        val legacy2 = SmsHashUtil.calculateLegacyV1Hash(sender, 300_000L, baseTime, smsBody2)
        val canonical2 = SmsHashUtil.calculateHash(sender, 300_000L, baseTime, smsBody2, TransactionType.EXPENSE, "2222")
        txRepo.insertTransaction(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 300_000L,
                accountId = mellatAccId,
                categoryId = expenseCatId,
                date = baseTime,
                smsHash = legacy2
            )
        )
        pendingMap[canonical2] = pendingItem.copy(
            id = canonical2,
            smsHash = canonical2,
            rawText = smsBody2,
            parsedSms = pendingItem.parsedSms.copy(amount = 300_000L)
        )
        val dupWidgetRes = engine.register(canonical2, expenseCatId)
        assertEquals(WidgetRegisterResult.Duplicate, dupWidgetRes)
        assertFalse(pendingMap.containsKey(canonical2))
    }

    @Test
    fun `B3 concurrent SMS registrations succeed once and reject duplicate atomically`() = runBlocking {
        val hash = "concurrent_sms_hash_test"
        val tx = TransactionEntity(
            type = TransactionType.EXPENSE,
            amount = 150_000L,
            accountId = mellatAccId,
            categoryId = expenseCatId,
            date = baseTime,
            smsHash = hash
        )

        val results = listOf(
            async { addTxUseCase(tx) },
            async { addTxUseCase(tx) },
            async { addTxUseCase(tx) }
        ).awaitAll()

        assertEquals(1, results.count { it.isSuccess })
        assertEquals(2, results.count { it.exceptionOrNull() is DuplicateSmsTransactionException })
        assertEquals(1, db.transactionDao().getAll().first().size)
    }

    @Test
    fun `B4 SmsDeduplicator matches manual transaction 1-to-1 and does not cross-suppress distinct cards at same bank`() {
        val acc1 = AccountEntity(id = 1L, name = "بانک ملت", type = AccountType.BANK, initialBalance = 0, color = 1, icon = "b", cardNumber = "6104337700001111")
        val acc2 = AccountEntity(id = 2L, name = "بانک ملت دوم", type = AccountType.BANK, initialBalance = 0, color = 2, icon = "b", cardNumber = "6104337700002222")
        val accountsById = mapOf(1L to acc1, 2L to acc2)

        val manualTx = TransactionWithDetails(
            transaction = TransactionEntity(
                id = 100L,
                type = TransactionType.EXPENSE,
                amount = 120_000L,
                accountId = 1L,
                categoryId = 1L,
                date = baseTime,
                smsHash = null
            ),
            accountName = acc1.name,
            toAccountName = null,
            categoryName = "خوراک",
            categoryColor = 1,
            categoryIcon = "food",
            accountLogo = null,
            accountCardNumber = acc1.cardNumber
        )

        val consumed = mutableSetOf<Long>()
        val sms1 = SmsDeduplicator.SmsCandidate(
            transactionType = TransactionType.EXPENSE,
            amount = 120_000L,
            date = baseTime + 60_000L,
            primaryHash = "hash_sms_1",
            accountIdent = "1111",
            bankName = "بانک ملت"
        )
        val sms2SameCard = sms1.copy(primaryHash = "hash_sms_2", date = baseTime + 120_000L)
        val smsOtherCard = SmsDeduplicator.SmsCandidate(
            transactionType = TransactionType.EXPENSE,
            amount = 120_000L,
            date = baseTime + 30_000L,
            primaryHash = "hash_sms_other_card",
            accountIdent = "2222",
            bankName = "بانک ملت"
        )

        // Different card ("2222") at the same bank must NOT match manual tx on card "1111"
        assertFalse(SmsDeduplicator.isSmsRegistered(smsOtherCard, listOf(manualTx), accountsById, consumed))
        assertTrue(consumed.isEmpty())

        // First SMS on card "1111" consumes the manual transaction (1-to-1)
        assertTrue(SmsDeduplicator.isSmsRegistered(sms1, listOf(manualTx), accountsById, consumed))
        assertEquals(setOf(100L), consumed)

        // Second genuinely distinct SMS of the same amount on same day must NOT be suppressed
        assertFalse(SmsDeduplicator.isSmsRegistered(sms2SameCard, listOf(manualTx), accountsById, consumed))
    }

    // ==================== SECTION C: TRANSFER DETECTION ====================

    @Test
    fun `C1 TransferDetector enforces realistic fee cap and global best-first order-independent matching`() {
        val acc1 = AccountEntity(id = 1L, name = "بانک ملت", type = AccountType.BANK, initialBalance = 0, color = 1, icon = "b", cardNumber = "6104337711112222")
        val acc2 = AccountEntity(id = 2L, name = "بانک سامان", type = AccountType.BANK, initialBalance = 0, color = 2, icon = "b", cardNumber = "6219861099998888")
        val accounts = listOf(acc1, acc2)

        // Unrealistic fee (1,000,000 diff on 10,000,000 withdrawal vs 9,000,000 deposit) -> MUST NOT pair as transfer
        val wHugeDiff = ScannedSmsItem(
            id = "w_big",
            parsedSms = ParsedSms(amount = 10_000_000L, transactionType = TransactionType.EXPENSE, date = baseTime, bankName = "ملت", accountIdentifier = "2222"),
            rawText = "برداشت 10,000,000",
            smsHash = "w_big",
            date = baseTime,
            matchedAccountId = 1L
        )
        val dHugeDiff = ScannedSmsItem(
            id = "d_big",
            parsedSms = ParsedSms(amount = 9_000_000L, transactionType = TransactionType.INCOME, date = baseTime + 5_000L, bankName = "سامان", accountIdentifier = "8888"),
            rawText = "واریز 9,000,000",
            smsHash = "d_big",
            date = baseTime + 5_000L,
            matchedAccountId = 2L
        )
        assertTrue(
            "1,000,000 Rial diff must NOT be misclassified as a transfer fee",
            TransferDetector.findTransfers(listOf(wHugeDiff, dHugeDiff), accounts, emptyList()).isEmpty()
        )

        // Realistic fee (7,200 Rials on 1,000,000 transfer) + order-independent closest timestamp matching
        val w1 = ScannedSmsItem(
            id = "w1",
            parsedSms = ParsedSms(amount = 1_007_200L, transactionType = TransactionType.EXPENSE, date = baseTime, bankName = "ملت", accountIdentifier = "2222"),
            rawText = "برداشت",
            smsHash = "w1",
            date = baseTime,
            matchedAccountId = 1L
        )
        val w2 = ScannedSmsItem(
            id = "w2",
            parsedSms = ParsedSms(amount = 1_007_200L, transactionType = TransactionType.EXPENSE, date = baseTime + 60_000L, bankName = "ملت", accountIdentifier = "2222"),
            rawText = "برداشت",
            smsHash = "w2",
            date = baseTime + 60_000L,
            matchedAccountId = 1L
        )
        val dCloserToW2 = ScannedSmsItem(
            id = "d1",
            parsedSms = ParsedSms(amount = 1_000_000L, transactionType = TransactionType.INCOME, date = baseTime + 63_000L, bankName = "سامان", accountIdentifier = "8888"),
            rawText = "واریز",
            smsHash = "d1",
            date = baseTime + 63_000L,
            matchedAccountId = 2L
        )

        // Even when w1 appears before w2, global best-first matching MUST pair w2 <-> d1 (3s apart vs 63s)
        // AND flag ambiguity because w1 was also a competing candidate inside the window!
        val forward = TransferDetector.findTransfers(listOf(w1, w2, dCloserToW2), accounts, emptyList())
        val reversed = TransferDetector.findTransfers(listOf(dCloserToW2, w2, w1), accounts, emptyList())
        assertEquals(1, forward.size)
        assertEquals(1, reversed.size)
        assertEquals("w2", forward.single().withdrawalItem.smsHash)
        assertEquals("w2", reversed.single().withdrawalItem.smsHash)
        assertEquals(7_200L, forward.single().feeAmount)
        assertTrue("Competing withdrawal inside window must flag isAmbiguous", forward.single().isAmbiguous)
    }

    @Test
    fun `C2 TransferDetector flags partially registered pairs and blocks unsafe 2-account inference`() {
        val acc1 = AccountEntity(id = 1L, name = "بانک ملت", type = AccountType.BANK, initialBalance = 0, color = 1, icon = "b", cardNumber = "6104337711112222")
        val acc2 = AccountEntity(id = 2L, name = "بانک سامان", type = AccountType.BANK, initialBalance = 0, color = 2, icon = "b", cardNumber = "6219861099998888")
        val accounts = listOf(acc1, acc2)

        // Withdrawal already registered individually, deposit NOT registered -> isPartiallyRegistered = true, isRegistered = false
        val wReg = ScannedSmsItem(
            id = "w_reg",
            parsedSms = ParsedSms(amount = 500_000L, transactionType = TransactionType.EXPENSE, date = baseTime, bankName = "ملت", accountIdentifier = "2222"),
            rawText = "برداشت",
            smsHash = "w_reg",
            date = baseTime,
            isRegistered = true,
            matchedAccountId = 1L
        )
        val dUnreg = ScannedSmsItem(
            id = "d_unreg",
            parsedSms = ParsedSms(amount = 500_000L, transactionType = TransactionType.INCOME, date = baseTime + 5_000L, bankName = "سامان", accountIdentifier = "8888"),
            rawText = "واریز",
            smsHash = "d_unreg",
            date = baseTime + 5_000L,
            isRegistered = false,
            matchedAccountId = 2L
        )
        val partialResult = TransferDetector.findTransfers(listOf(wReg, dUnreg), accounts, emptyList())
        assertEquals(1, partialResult.size)
        assertFalse("Partially registered transfer must NOT be marked fully registered", partialResult.single().isRegistered)
        assertTrue("Partially registered transfer must flag isPartiallyRegistered", partialResult.single().isPartiallyRegistered)

        // Unsafe 2-account inference: deposit carries an unknown card "7777" -> must NOT infer acc2!
        val wKnown = wReg.copy(id = "w_k", smsHash = "w_k", isRegistered = false)
        val dUnknownCard = ScannedSmsItem(
            id = "d_unk",
            parsedSms = ParsedSms(amount = 500_000L, transactionType = TransactionType.INCOME, date = baseTime + 5_000L, bankName = "", accountIdentifier = "7777"),
            rawText = "واریز به کارت 7777",
            smsHash = "d_unk",
            date = baseTime + 5_000L,
            matchedAccountId = null
        )
        val inferred = TransferDetector.findTransfers(listOf(wKnown, dUnknownCard), accounts, emptyList())
        assertEquals(1, inferred.size)
        assertNull("Unmatched explicit card 7777 must NOT be inferred as acc2", inferred.single().destAccount)
    }

    // ==================== SECTION D: BALANCE RECONCILIATION ====================

    @Test
    fun `D1 latest snapshot compares against app balance AT snapshot timestamp avoiding false drift from later transactions`() = runBlocking {
        // Initial balance = 10,000,000
        // Tx1 at T0: Expense 1,000,000 -> balance at T0 = 9,000,000
        txRepo.insertTransaction(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 1_000_000L,
                accountId = mellatAccId,
                categoryId = expenseCatId,
                date = baseTime
            )
        )
        // Snapshot at T0 reports 9,000,000 (exact match at T0!)
        reconRepo.recordSnapshot(mellatAccId, baseTime, 9_000_000L, "snap_t0")

        // Tx2 at T0 + 1 hour (manual cash/later tx WITHOUT a newer bank SMS yet): Expense 500,000 -> current balance = 8,500,000
        txRepo.insertTransaction(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 500_000L,
                accountId = mellatAccId,
                categoryId = expenseCatId,
                date = baseTime + 3_600_000L
            )
        )

        val diagnosis = reconRepo.getReconciliationDiagnosis(mellatAccId, emptyList())
        assertNotNull(diagnosis)
        assertEquals(9_000_000L, diagnosis!!.appBalance)
        assertEquals(9_000_000L, diagnosis.bankBalance)
        assertEquals(0L, diagnosis.diff)
        assertTrue("Later transaction after snapshot timestamp must NOT trigger false discrepancy", diagnosis.isSynced)
    }

    @Test
    fun `D2 reconcileToTargetBankBalance computes delta AT effectiveDate not Long MAX_VALUE`() = runBlocking {
        // Initial balance = 10,000,000
        // Tx at T0: Expense 1,000,000 -> app balance at T0 = 9,000,000
        txRepo.insertTransaction(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 1_000_000L,
                accountId = mellatAccId,
                categoryId = expenseCatId,
                date = baseTime
            )
        )
        // Later Tx at T0 + 2 hours: Expense 2,000,000 -> app balance at T0 + 2h = 7,000,000
        txRepo.insertTransaction(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 2_000_000L,
                accountId = mellatAccId,
                categoryId = expenseCatId,
                date = baseTime + 7_200_000L
            )
        )

        // Bank balance at T0 was actually 8,800,000 -> true delta at T0 is -200,000 (NOT +1,800,000!)
        val ok = reconRepo.reconcileToTargetBankBalance(
            accountId = mellatAccId,
            targetBankBalance = 8_800_000L,
            date = baseTime
        )
        assertTrue(ok)

        val adjustments = db.accountBalanceAdjustmentDao().getListByAccountId(mellatAccId)
        assertEquals(1, adjustments.size)
        assertEquals(-200_000L, adjustments.single().amount)

        // App balance at T0 is now 8,800,000, and current balance (after later 2M expense) is 6,800,000
        assertEquals(8_800_000L, reconRepo.calculateAppBalanceAtDate(mellatAccId, baseTime))
        assertEquals(6_800_000L, reconRepo.calculateCurrentAppBalance(mellatAccId))
    }

    @Test
    fun `D3 repeated reconciliation actions are strictly idempotent and produce no duplicates`() = runBlocking {
        // 1. Bank fee idempotency
        assertTrue(reconRepo.fixBankFee(mellatAccId, 15_000L, baseTime))
        assertFalse("Second identical fixBankFee must be a no-op", reconRepo.fixBankFee(mellatAccId, 15_000L, baseTime))

        // 2. Manual adjustment idempotency
        assertTrue(reconRepo.fixManualAdjustment(mellatAccId, 50_000L, TransactionType.EXPENSE, expenseCatId, "اصلاح", baseTime))
        assertFalse(
            "Second identical fixManualAdjustment must be a no-op",
            reconRepo.fixManualAdjustment(mellatAccId, 50_000L, TransactionType.EXPENSE, expenseCatId, "اصلاح", baseTime)
        )

        // 3. Isolated adjustment idempotency
        assertTrue(reconRepo.reconcileBalanceIsolated(mellatAccId, -75_000L, baseTime))
        assertFalse(
            "Second identical reconcileBalanceIsolated must be a no-op",
            reconRepo.reconcileBalanceIsolated(mellatAccId, -75_000L, baseTime)
        )

        // 4. Snapshot idempotency
        val snapId1 = reconRepo.recordSnapshot(mellatAccId, baseTime, 9_500_000L, "snap_idem")
        val snapId2 = reconRepo.recordSnapshot(mellatAccId, baseTime, 9_500_000L, "snap_idem")
        assertEquals(snapId1, snapId2)
        assertEquals(1, db.accountBalanceSnapshotDao().getListByAccountId(mellatAccId).size)
        assertEquals(1, db.accountBalanceAdjustmentDao().getListByAccountId(mellatAccId).size)
        assertEquals(2, db.transactionDao().getAll().first().size) // 1 fee + 1 manual adj
    }

    @Test
    fun `D4 BalanceReconciliationEngine enforces bank fee ceiling and rejects ambiguous or invalid candidate subsets`() {
        // 1,000,000 Rial diff on 500,000,000 balance is 0.2% (<2%), but exceeds ABSOLUTE_BANK_FEE_CEILING (300,000) -> NOT a bank fee!
        assertFalse(
            "Large 1,000,000 Rial discrepancy must NEVER be misclassified as a bank fee",
            BalanceReconciliationEngine.isBankFee(diff = -1_000_000L, bankBalance = 500_000_000L)
        )
        // Normal 150,000 Rial diff on 10,000,000 balance (1.5%, <= 300,000 ceiling) -> true
        assertTrue(
            BalanceReconciliationEngine.isBankFee(diff = -150_000L, bankBalance = 10_000_000L)
        )

        // Ambiguous subset: two distinct unregistered expenses of 500,000 for targetDiff = -500,000 -> must return null
        val candA = ScannedSmsItem(
            id = "c1",
            parsedSms = ParsedSms(amount = 500_000L, transactionType = TransactionType.EXPENSE, date = baseTime),
            rawText = "برداشت 1",
            smsHash = "c1",
            date = baseTime
        )
        val candB = candA.copy(id = "c2", smsHash = "c2", rawText = "برداشت 2")
        assertNull(
            "Ambiguous multiple single-item matches must return null",
            BalanceReconciliationEngine.findSubsetSumCandidates(listOf(candA, candB), -500_000L)
        )

        // Invalid / already-registered candidates must be ignored
        val registeredCand = candA.copy(id = "c_reg", smsHash = "c_reg", isRegistered = true)
        val invalidTypeCand = candA.copy(
            id = "c_null_type",
            smsHash = "c_null_type",
            parsedSms = ParsedSms(amount = 500_000L, transactionType = null, date = baseTime)
        )
        assertNull(
            BalanceReconciliationEngine.findSubsetSumCandidates(listOf(registeredCand, invalidTypeCand), -500_000L)
        )
    }

    @Test
    fun `D5 fixUnregisteredTransactions validates all items upfront and rolls back atomically on invalid candidate`() = runBlocking {
        val validItem = ScannedSmsItem(
            id = "valid_cand",
            parsedSms = ParsedSms(amount = 250_000L, transactionType = TransactionType.EXPENSE, date = baseTime),
            rawText = "خرید",
            smsHash = "valid_cand",
            date = baseTime,
            matchedAccountId = mellatAccId
        )
        val invalidWrongAccountItem = ScannedSmsItem(
            id = "wrong_acc_cand",
            parsedSms = ParsedSms(amount = 100_000L, transactionType = TransactionType.EXPENSE, date = baseTime),
            rawText = "خرید حساب دیگر",
            smsHash = "wrong_acc_cand",
            date = baseTime,
            matchedAccountId = samanAccId // Belongs to a DIFFERENT account!
        )

        try {
            reconRepo.fixUnregisteredTransactions(mellatAccId, listOf(validItem, invalidWrongAccountItem))
            fail("Expected FinancialValidationException when batch contains candidate from another account")
        } catch (_: FinancialValidationException) {
            // Expected
        }

        // Atomic rollback: zero transactions inserted
        assertEquals(0, db.transactionDao().getAll().first().size)
    }

    // =========================================================================
    // E. FOLLOW-UP HARDENING: CARRIER-DELAY TIMESTAMP ANCHORING, SKEW ALIGNMENT
    //    AND MULTI-ACCOUNT SAME-BANK BALANCE DISAMBIGUATION / CANDIDATE UX
    // =========================================================================

    @Test
    fun `E1 time-only SMS anchors explicit time to receivedAt eliminating carrier delay and midnight rollover`() {
        val zone = java.time.ZoneId.of("Asia/Tehran")
        // Same-day 3h40m carrier delay: tx at 14:30, SMS delivered at 18:10
        val receivedSameDay = java.time.ZonedDateTime.of(2025, 5, 10, 18, 10, 0, 0, zone).toInstant().toEpochMilli()
        val expectedSameDay = java.time.ZonedDateTime.of(2025, 5, 10, 14, 30, 0, 0, zone).toInstant().toEpochMilli()
        val resolvedSameDay = PatternMatcher.resolveReliableSmsTimestamp(
            parsedDate = null,
            smsText = "بانک ملت\nبرداشت ۱۰۰,۰۰۰ ریال\nساعت ۱۴:۳۰",
            receivedAt = receivedSameDay,
            nowMs = receivedSameDay + 60_000L,
            zoneId = zone
        )
        assertEquals(expectedSameDay, resolvedSameDay)

        // Midnight rollover: tx at 23:55 on May 10, SMS delivered at 00:08 on May 11
        val receivedAfterMidnight = java.time.ZonedDateTime.of(2025, 5, 11, 0, 8, 0, 0, zone).toInstant().toEpochMilli()
        val expectedPrevNight = java.time.ZonedDateTime.of(2025, 5, 10, 23, 55, 0, 0, zone).toInstant().toEpochMilli()
        val resolvedMidnight = PatternMatcher.resolveReliableSmsTimestamp(
            parsedDate = null,
            smsText = "بانک ملت\nبرداشت 250,000 ریال\n23:55",
            receivedAt = receivedAfterMidnight,
            nowMs = receivedAfterMidnight + 60_000L,
            zoneId = zone
        )
        assertEquals(expectedPrevNight, resolvedMidnight)

        // Small +2 min forward clock skew between bank server (14:32) and phone (14:30)
        val receivedSkew = java.time.ZonedDateTime.of(2025, 5, 10, 14, 30, 0, 0, zone).toInstant().toEpochMilli()
        val expectedSkew = java.time.ZonedDateTime.of(2025, 5, 10, 14, 32, 0, 0, zone).toInstant().toEpochMilli()
        val resolvedSkew = PatternMatcher.resolveReliableSmsTimestamp(
            parsedDate = null,
            smsText = "برداشت 50,000 ریال 14:32",
            receivedAt = receivedSkew,
            nowMs = receivedSkew + 10 * 60_000L,
            zoneId = zone
        )
        assertEquals(expectedSkew, resolvedSkew)
    }

    @Test
    fun `E2 ReconciliationRepository aligns exact smsHash-linked skew and 5-min clock skew without masking real discrepancies`() = runBlocking {
        // 1. Hash-linked tx saved 25 min after snapshot timestamp -> exact 0-diff alignment
        val snapTime1 = baseTime - 4 * 3_600_000L
        reconRepo.recordSnapshot(mellatAccId, snapTime1, 9_700_000L, "hash_skew_linked")
        addTxUseCase(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 300_000L,
                accountId = mellatAccId,
                categoryId = expenseCatId,
                date = snapTime1 + 25 * 60_000L,
                smsHash = "hash_skew_linked"
            )
        ).getOrThrow()

        val diag1 = reconRepo.getReconciliationDiagnosis(mellatAccId, emptyList())!!
        assertTrue("Exact smsHash-linked tx skew must reconcile cleanly", diag1.isSynced)
        assertEquals(0L, diag1.diff)

        // 2. Bounded 3-minute clock skew on a non-hash-matched tx -> exact 0-diff alignment
        val snapTime2 = baseTime - 2 * 3_600_000L
        reconRepo.recordSnapshot(samanAccId, snapTime2, 4_800_000L, "snap_clock_skew")
        addTxUseCase(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 200_000L,
                accountId = samanAccId,
                categoryId = expenseCatId,
                date = snapTime2 + 3 * 60_000L // 3 min later (< 5 min window)
            )
        ).getOrThrow()

        val diag2 = reconRepo.getReconciliationDiagnosis(samanAccId, emptyList())!!
        assertTrue("Bounded 3-min clock skew yielding exact 0 diff must reconcile cleanly", diag2.isSynced)
        assertEquals(0L, diag2.diff)

        // 3. Real missing tx + unrelated 2-hour-later tx of same amount MUST NOT be masked!
        val snapTime3 = baseTime - 3 * 3_600_000L
        val acc3Id = db.accountDao().insert(
            AccountEntity(name = "بانک ملی", type = AccountType.BANK, initialBalance = 10_000_000L, color = 3, icon = "b")
        )
        reconRepo.recordSnapshot(acc3Id, snapTime3, 9_500_000L, "snap_real_missing")
        // User never registered the -500k tx at snapTime3, then 2 hours later made a different -500k tx
        addTxUseCase(
            TransactionEntity(
                type = TransactionType.EXPENSE,
                amount = 500_000L,
                accountId = acc3Id,
                categoryId = expenseCatId,
                date = snapTime3 + 2 * 3_600_000L // 2 hours later (outside 5 min window)
            )
        ).getOrThrow()

        val diag3 = reconRepo.getReconciliationDiagnosis(acc3Id, emptyList())!!
        assertFalse("Real discrepancy must NEVER be masked by an unrelated tx 2 hours later", diag3.isSynced)
        assertEquals(-500_000L, diag3.diff)
    }

    @Test
    fun `E3 multi-account same-bank SMS without card digits disambiguates by exact balance and flags ambiguity otherwise`() {
        val accA = AccountEntity(id = 10L, name = "ملت شخصی", type = AccountType.BANK, initialBalance = 10_000_000L, color = 1, icon = "b", cardNumber = "6104337700001111")
        val accB = AccountEntity(id = 20L, name = "ملت کاری", type = AccountType.BANK, initialBalance = 500_000L, color = 2, icon = "b", cardNumber = "6104337700002222")
        val allAccs = listOf(accA, accB)
        val senders = listOf(
            AccountSmsSenderEntity(id = 1L, accountId = 10L, address = "+98200033"),
            AccountSmsSenderEntity(id = 2L, accountId = 20L, address = "+98200033")
        )

        // 1. Exact post-tx balance uniquely identifies accA (10,000,000 - 200,000 == 9,800,000; accB is far away)
        val resolved = SmsAccountMatcher.resolveAccountWithCandidates(
            smsSender = "+98200033",
            accountIdent = "",
            bankName = "بانک ملت",
            allAccounts = allAccs,
            allSenders = senders,
            smsBalance = 9_800_000L,
            transactionAmount = 200_000L,
            transactionType = TransactionType.EXPENSE,
            candidateBalancesAtSmsDate = mapOf(10L to 10_000_000L, 20L to 500_000L)
        )
        assertEquals(accA, resolved.resolvedAccount)
        assertFalse(resolved.isAmbiguous)
        assertTrue(resolved.resolvedByBalance)

        // 2. Competing account within 300k safety margin (10,050,000) -> MUST refuse to guess and stay ambiguous
        val tooClose = SmsAccountMatcher.resolveAccountWithCandidates(
            smsSender = "+98200033",
            accountIdent = "",
            bankName = "بانک ملت",
            allAccounts = allAccs,
            allSenders = senders,
            smsBalance = 9_800_000L,
            transactionAmount = 200_000L,
            transactionType = TransactionType.EXPENSE,
            candidateBalancesAtSmsDate = mapOf(10L to 10_000_000L, 20L to 10_050_000L)
        )
        assertNull(tooClose.resolvedAccount)
        assertTrue(tooClose.isAmbiguous)
        assertEquals(listOf(accA, accB), tooClose.candidateAccounts)

        // 3. No balance in SMS -> ambiguous with exact candidate list
        val noBalance = SmsAccountMatcher.resolveAccountWithCandidates(
            smsSender = "+98200033",
            accountIdent = "",
            bankName = "بانک ملت",
            allAccounts = allAccs,
            allSenders = senders
        )
        assertNull(noBalance.resolvedAccount)
        assertTrue(noBalance.isAmbiguous)
        assertEquals(listOf(accA, accB), noBalance.candidateAccounts)
    }

    @Test
    fun `E4 PreConfirmViewModel surfaces ambiguous candidates for 1-tap selection and auto-resolves via exact balance`() = runBlocking {
        // Add a second Mellat account sharing the same SMS sender +98200033
        val mellatWorkId = db.accountDao().insert(
            AccountEntity(
                name = "بانک ملت کاری",
                type = AccountType.BANK,
                initialBalance = 500_000L,
                color = 4,
                icon = "b",
                cardNumber = "6104337700009999"
            )
        )
        val senderRepo = AccountSmsSenderRepository(db.accountSmsSenderDao())
        senderRepo.addSender(mellatAccId, "+98200033")
        senderRepo.addSender(mellatWorkId, "+98200033")

        val vm = PreConfirmViewModel(
            accountRepository = AccountRepository(db.accountDao()),
            categoryRepository = CategoryRepository(db.categoryDao()),
            addTransactionUseCase = addTxUseCase,
            groupExpenseRepository = groupRepo,
            accountSmsSenderRepository = senderRepo,
            reconciliationRepository = reconRepo
        )

        // Case 1: Ambiguous SMS without card digits and without balance -> surfaces ONLY the 2 Mellat candidates
        val ambiguousItem = ScannedSmsItem(
            id = "amb_no_bal",
            parsedSms = ParsedSms(
                bankName = "بانک ملت",
                transactionType = TransactionType.EXPENSE,
                amount = 200_000L,
                date = baseTime,
                accountIdentifier = "",
                balance = null
            ),
            rawText = "بانک ملت\nبرداشت 200,000 ریال",
            smsHash = "amb_no_bal",
            date = baseTime,
            sender = "+98200033",
            matchedAccountId = null,
            ambiguousAccountIds = listOf(mellatAccId, mellatWorkId),
            isAccountAmbiguous = true
        )
        vm.initFromItem(ambiguousItem)
        val deadline1 = System.currentTimeMillis() + 3_000L
        while (vm.uiState.value.accounts.isEmpty() && System.currentTimeMillis() < deadline1) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertNull("Ambiguous SMS without balance must require explicit user selection", vm.uiState.value.selectedAccountId)
        assertEquals(
            setOf(mellatAccId, mellatWorkId),
            vm.uiState.value.ambiguousCandidateAccounts.map { it.id }.toSet()
        )

        // Case 2: Same ambiguous SMS WITH exact post-tx balance (9,800,000) -> deterministically auto-resolves to mellatAccId
        val disambiguatedItem = ambiguousItem.copy(
            id = "amb_with_bal",
            smsHash = "amb_with_bal",
            parsedSms = ambiguousItem.parsedSms.copy(balance = 9_800_000L),
            rawText = "بانک ملت\nبرداشت 200,000 ریال\nمانده 9,800,000 ریال"
        )
        val vm2 = PreConfirmViewModel(
            accountRepository = AccountRepository(db.accountDao()),
            categoryRepository = CategoryRepository(db.categoryDao()),
            addTransactionUseCase = addTxUseCase,
            groupExpenseRepository = groupRepo,
            accountSmsSenderRepository = senderRepo,
            reconciliationRepository = reconRepo
        )
        vm2.initFromItem(disambiguatedItem)
        val deadline2 = System.currentTimeMillis() + 3_000L
        while (vm2.uiState.value.accounts.isEmpty() && System.currentTimeMillis() < deadline2) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(mellatAccId, vm2.uiState.value.selectedAccountId)
        assertTrue(vm2.uiState.value.ambiguousCandidateAccounts.isEmpty())
    }
}
