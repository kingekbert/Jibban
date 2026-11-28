package com.example.widget

import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.AccountType
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.CategoryType
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.repository.AppLockRepository
import com.example.data.repository.AppLockStore
import com.example.data.repository.DuplicateSmsTransactionException
import com.example.ui.screens.scan_sms.ScannedSmsItem
import com.example.util.ParsedSms
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class WidgetQuickRegisterSecurityTest {

    private val fixedNow = 1_730_000_000_000L

    private class FakeAppLockStore(
        override var lockEnabled: Boolean = false,
        override var secureScreenEnabled: Boolean = false,
        override var lockGraceMs: Long = 30_000L,
        override var lastBackgroundAt: Long = 0L
    ) : AppLockStore

    private class FakeRegistrationGateway(
        var locked: Boolean = false,
        val pendingItems: MutableList<ScannedSmsItem> = mutableListOf(),
        val registeredHashes: MutableSet<String> = mutableSetOf(),
        val accounts: MutableList<AccountEntity> = mutableListOf(
            AccountEntity(
                id = 1L,
                name = "بانک ملت",
                type = AccountType.BANK,
                initialBalance = 0L,
                color = 0,
                icon = "bank",
                cardNumber = "6104337812345678"
            )
        ),
        val categories: MutableList<CategoryEntity> = mutableListOf(
            CategoryEntity(id = 10L, name = "خوراک", type = CategoryType.EXPENSE, color = 0, icon = "food"),
            CategoryEntity(id = 20L, name = "حقوق", type = CategoryType.INCOME, color = 0, icon = "salary"),
            CategoryEntity(id = 30L, name = "عمومی", type = CategoryType.BOTH, color = 0, icon = "both")
        ),
        var insertGate: CompletableDeferred<Unit>? = null,
        var dongSettlementEnabled: Boolean = false
    ) : WidgetRegistrationGateway {
        val insertedTransactions = mutableListOf<TransactionEntity>()
        val settledDongTransactions = mutableListOf<TransactionEntity>()
        val recordedSnapshots = mutableListOf<Triple<Long, Long, String>>()
        val removedPendingHashes = mutableListOf<String>()

        override fun isAppLocked(): Boolean = locked

        override fun findPendingItem(smsHash: String): ScannedSmsItem? =
            pendingItems.find { it.smsHash == smsHash && !it.isRegistered }

        override fun removePendingItem(smsHash: String) {
            removedPendingHashes.add(smsHash)
            pendingItems.removeAll { it.smsHash == smsHash }
        }

        override suspend fun isSmsHashRegistered(smsHash: String): Boolean =
            registeredHashes.contains(smsHash)

        override suspend fun getAllAccounts(): List<AccountEntity> = accounts.toList()

        override suspend fun getAllCategories(): List<CategoryEntity> = categories.toList()

        override fun resolveFallbackCategory(
            hintText: String,
            compatibleCategories: List<CategoryEntity>,
            txType: TransactionType
        ): CategoryEntity? = compatibleCategories.firstOrNull()

        override fun rememberLastUsedCategory(txType: TransactionType, categoryId: Long) {}

        override suspend fun trySettleMatchingDongShare(transaction: TransactionEntity): Boolean {
            if (!dongSettlementEnabled) return false
            val hash = transaction.smsHash
            if (hash != null && !registeredHashes.add(hash)) {
                throw DuplicateSmsTransactionException()
            }
            settledDongTransactions.add(transaction)
            return true
        }

        override suspend fun insertTransaction(transaction: TransactionEntity): Result<Long> {
            insertGate?.await()
            val hash = transaction.smsHash
            if (hash != null && !registeredHashes.add(hash)) {
                return Result.failure(DuplicateSmsTransactionException())
            }
            insertedTransactions.add(transaction)
            return Result.success(insertedTransactions.size.toLong())
        }

        override suspend fun recordBalanceSnapshot(
            accountId: Long,
            smsDate: Long,
            balance: Long,
            smsHash: String
        ) {
            recordedSnapshots.add(Triple(accountId, balance, smsHash))
        }
    }

    private fun pendingSms(
        hash: String = "valid_hash_001",
        amount: Long? = 250_000L,
        type: TransactionType? = TransactionType.EXPENSE,
        date: Long? = fixedNow - 60_000L,
        bankName: String? = "بانک ملت",
        accountIdent: String? = "5678",
        description: String? = "خرید سوپرمارکت",
        balance: Long? = 1_500_000L,
        isRegistered: Boolean = false,
        matchedAccountId: Long? = null
    ): ScannedSmsItem = ScannedSmsItem(
        id = hash,
        parsedSms = ParsedSms(
            bankName = bankName,
            transactionType = type,
            amount = amount,
            date = date,
            accountIdentifier = accountIdent,
            rawDescription = description,
            balance = balance
        ),
        rawText = "برداشت ۲۵۰,۰۰۰ ریال",
        smsHash = hash,
        date = date ?: fixedNow - 60_000L,
        isRecognized = true,
        isRegistered = isRegistered,
        matchedAccountId = matchedAccountId
    )

    @Test
    fun `invalid or blank smsHash is rejected without creating any transaction`() = runBlocking {
        val gateway = FakeRegistrationGateway(pendingItems = mutableListOf(pendingSms()))
        val engine = WidgetQuickRegisterEngine(gateway, clock = { fixedNow })

        assertEquals(WidgetRegisterResult.InvalidInput, engine.register(null, 10L))
        assertEquals(WidgetRegisterResult.InvalidInput, engine.register("", 10L))
        assertEquals(WidgetRegisterResult.InvalidInput, engine.register("   ", 10L))
        assertTrue(gateway.insertedTransactions.isEmpty())
    }

    @Test
    fun `hash not present in pending list is rejected as NotPending`() = runBlocking {
        val gateway = FakeRegistrationGateway(pendingItems = mutableListOf(pendingSms(hash = "real_hash")))
        val engine = WidgetQuickRegisterEngine(gateway, clock = { fixedNow })

        val result = engine.register("forged_arbitrary_hash_999", requestedCategoryId = 10L)

        assertEquals(WidgetRegisterResult.NotPending, result)
        assertTrue(gateway.insertedTransactions.isEmpty())
        assertEquals(1, gateway.pendingItems.size)
    }

    @Test
    fun `authoritative pending item values are persisted and invalid amount or type is rejected`() = runBlocking {
        val invalidAmountItem = pendingSms(hash = "bad_amt", amount = 0L)
        val negativeAmountItem = pendingSms(hash = "neg_amt", amount = -500L)
        val transferTypeItem = pendingSms(hash = "bad_type", type = TransactionType.TRANSFER)
        val futureDateItem = pendingSms(hash = "bad_date", date = fixedNow + 7 * 24 * 60 * 60 * 1000L)

        val gateway = FakeRegistrationGateway(
            pendingItems = mutableListOf(invalidAmountItem, negativeAmountItem, transferTypeItem, futureDateItem)
        )
        val engine = WidgetQuickRegisterEngine(gateway, clock = { fixedNow })

        assertEquals(WidgetRegisterResult.InvalidInput, engine.register("bad_amt", 10L))
        assertEquals(WidgetRegisterResult.InvalidInput, engine.register("neg_amt", 10L))
        assertEquals(WidgetRegisterResult.InvalidInput, engine.register("bad_type", 10L))
        assertEquals(WidgetRegisterResult.InvalidInput, engine.register("bad_date", 10L))
        assertTrue(gateway.insertedTransactions.isEmpty())
    }

    @Test
    fun `already registered smsHash returns Duplicate and never inserts a second transaction`() = runBlocking {
        val item = pendingSms(hash = "dup_hash_1")
        val gateway = FakeRegistrationGateway(
            pendingItems = mutableListOf(item),
            registeredHashes = mutableSetOf("dup_hash_1")
        )
        val engine = WidgetQuickRegisterEngine(gateway, clock = { fixedNow })

        val result = engine.register("dup_hash_1", requestedCategoryId = 10L)

        assertEquals(WidgetRegisterResult.Duplicate, result)
        assertTrue(gateway.insertedTransactions.isEmpty())
        assertTrue(gateway.pendingItems.isEmpty())
    }

    @Test
    fun `invalid or incompatible categoryId is rejected without creating a transaction`() = runBlocking {
        val expenseSms = pendingSms(hash = "exp_hash", type = TransactionType.EXPENSE)
        val incomeSms = pendingSms(hash = "inc_hash", type = TransactionType.INCOME)
        val gateway = FakeRegistrationGateway(
            pendingItems = mutableListOf(expenseSms, incomeSms)
        )
        val engine = WidgetQuickRegisterEngine(gateway, clock = { fixedNow })

        // Negative or zero category ID
        assertEquals(WidgetRegisterResult.InvalidCategory, engine.register("exp_hash", -1L))
        assertEquals(WidgetRegisterResult.InvalidCategory, engine.register("exp_hash", 0L))
        // Non-existent category ID
        assertEquals(WidgetRegisterResult.InvalidCategory, engine.register("exp_hash", 999L))
        // INCOME category (20L) used on EXPENSE transaction
        assertEquals(WidgetRegisterResult.InvalidCategory, engine.register("exp_hash", 20L))
        // EXPENSE category (10L) used on INCOME transaction
        assertEquals(WidgetRegisterResult.InvalidCategory, engine.register("inc_hash", 10L))

        assertTrue(gateway.insertedTransactions.isEmpty())
        assertEquals(2, gateway.pendingItems.size)
    }

    @Test
    fun `missing database account rejects registration safely`() = runBlocking {
        val gateway = FakeRegistrationGateway(
            pendingItems = mutableListOf(pendingSms(hash = "no_acc_hash")),
            accounts = mutableListOf()
        )
        val engine = WidgetQuickRegisterEngine(gateway, clock = { fixedNow })

        val result = engine.register("no_acc_hash", requestedCategoryId = 10L)

        assertEquals(WidgetRegisterResult.NoAccountAvailable, result)
        assertTrue(gateway.insertedTransactions.isEmpty())
    }

    @Test
    fun `locked app state blocks widget quick registration completely`() = runBlocking {
        var now = fixedNow
        val lockRepo = AppLockRepository(FakeAppLockStore(lockEnabled = true, lockGraceMs = 30_000L), clock = { now })
        val gateway = FakeRegistrationGateway(
            locked = lockRepo.isEffectivelyLocked(now),
            pendingItems = mutableListOf(pendingSms(hash = "locked_hash"))
        )
        val engine = WidgetQuickRegisterEngine(gateway, clock = { now })

        // Cold start with App Lock enabled -> locked
        val lockedResult = engine.register("locked_hash", requestedCategoryId = 10L)
        assertEquals(WidgetRegisterResult.Locked, lockedResult)
        assertTrue(gateway.insertedTransactions.isEmpty())
        assertEquals(1, gateway.pendingItems.size)

        // Unlock app -> allowed
        lockRepo.unlock()
        gateway.locked = lockRepo.isEffectivelyLocked(now)
        val unlockedResult = engine.register("locked_hash", requestedCategoryId = 10L)
        assertTrue(unlockedResult is WidgetRegisterResult.Success)
        assertEquals(1, gateway.insertedTransactions.size)
    }

    @Test
    fun `normal unlocked registration persists authoritative data and cleans pending list`() = runBlocking {
        val item = pendingSms(
            hash = "ok_hash_1",
            amount = 420_000L,
            type = TransactionType.EXPENSE,
            date = fixedNow - 120_000L,
            description = "خرید نان",
            balance = 2_000_000L
        )
        val gateway = FakeRegistrationGateway(
            locked = false,
            pendingItems = mutableListOf(item)
        )
        val engine = WidgetQuickRegisterEngine(gateway, clock = { fixedNow })

        val result = engine.register("ok_hash_1", requestedCategoryId = 10L)

        assertTrue(result is WidgetRegisterResult.Success)
        val success = result as WidgetRegisterResult.Success
        assertEquals("خوراک", success.categoryName)
        assertEquals("ok_hash_1", success.smsHash)
        assertEquals(1, gateway.insertedTransactions.size)

        val saved = gateway.insertedTransactions.first()
        assertEquals(420_000L, saved.amount)
        assertEquals(TransactionType.EXPENSE, saved.type)
        assertEquals(1L, saved.accountId)
        assertEquals(10L, saved.categoryId)
        assertEquals("خرید نان", saved.note)
        assertEquals("ok_hash_1", saved.smsHash)
        assertEquals(1, gateway.recordedSnapshots.size)
        assertEquals(Triple(1L, 2_000_000L, "ok_hash_1"), gateway.recordedSnapshots.first())
        assertTrue(gateway.pendingItems.isEmpty())

        // Repeating the same hash must return Duplicate
        val repeatResult = engine.register("ok_hash_1", requestedCategoryId = 10L)
        assertEquals(WidgetRegisterResult.Duplicate, repeatResult)
        assertEquals(1, gateway.insertedTransactions.size)
    }

    @Test
    fun `concurrent widget clicks for the same smsHash create at most one transaction`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val gateway = FakeRegistrationGateway(
            pendingItems = mutableListOf(pendingSms(hash = "race_hash")),
            insertGate = gate
        )
        val engine = WidgetQuickRegisterEngine(gateway, clock = { fixedNow })

        val firstJob = async { engine.register("race_hash", requestedCategoryId = 10L) }
        // Give first coroutine a chance to enter critical section before second click arrives
        while (gateway.insertedTransactions.isEmpty() && !firstJob.isCompleted) {
            kotlinx.coroutines.yield()
            val secondResult = engine.register("race_hash", requestedCategoryId = 10L)
            assertEquals(WidgetRegisterResult.InProgress, secondResult)
            gate.complete(Unit)
            break
        }

        val firstResult = firstJob.await()
        assertTrue(firstResult is WidgetRegisterResult.Success)
        assertEquals(1, gateway.insertedTransactions.size)
    }

    @Test
    fun `category with BOTH type is accepted for both expense and income and Dong settlement stays atomic`() = runBlocking {
        val expenseSms = pendingSms(hash = "both_exp", type = TransactionType.EXPENSE, amount = 100_000L)
        val incomeSms = pendingSms(hash = "dong_inc", type = TransactionType.INCOME, amount = 300_000L)
        val gateway = FakeRegistrationGateway(
            pendingItems = mutableListOf(expenseSms, incomeSms),
            dongSettlementEnabled = true
        )
        val engine = WidgetQuickRegisterEngine(gateway, clock = { fixedNow })

        val expResult = engine.register("both_exp", requestedCategoryId = 30L)
        assertTrue(expResult is WidgetRegisterResult.Success)
        assertEquals(1, gateway.insertedTransactions.size)
        assertEquals(30L, gateway.insertedTransactions.first().categoryId)

        val incResult = engine.register("dong_inc", requestedCategoryId = 30L)
        assertTrue(incResult is WidgetRegisterResult.Success)
        assertEquals(1, gateway.settledDongTransactions.size)
        assertEquals(300_000L, gateway.settledDongTransactions.first().amount)
        assertEquals(TransactionType.INCOME, gateway.settledDongTransactions.first().type)
        assertTrue(gateway.pendingItems.isEmpty())
    }

    @Test
    fun `known account matched by preferredAccountId, card identifier, or unique bank name registers in exact account`() = runBlocking {
        val account1 = AccountEntity(
            id = 1L, name = "بانک ملت", type = AccountType.BANK, initialBalance = 0L,
            color = 0, icon = "bank", cardNumber = "6104337812345678"
        )
        val account2 = AccountEntity(
            id = 2L, name = "بانک سامان", type = AccountType.BANK, initialBalance = 0L,
            color = 0, icon = "bank", cardNumber = "6219861098764321"
        )
        val byPreferred = pendingSms(hash = "acc_pref", bankName = "", accountIdent = "", matchedAccountId = 2L)
        val byCard = pendingSms(hash = "acc_card", bankName = "", accountIdent = "4321", matchedAccountId = null)
        val byBank = pendingSms(hash = "acc_bank", bankName = "بانک سامان", accountIdent = "", matchedAccountId = null)

        val gateway = FakeRegistrationGateway(
            accounts = mutableListOf(account1, account2),
            pendingItems = mutableListOf(byPreferred, byCard, byBank)
        )
        val engine = WidgetQuickRegisterEngine(gateway, clock = { fixedNow })

        assertTrue(engine.register("acc_pref", 10L) is WidgetRegisterResult.Success)
        assertTrue(engine.register("acc_card", 10L) is WidgetRegisterResult.Success)
        assertTrue(engine.register("acc_bank", 10L) is WidgetRegisterResult.Success)

        assertEquals(3, gateway.insertedTransactions.size)
        assertTrue(gateway.insertedTransactions.all { it.accountId == 2L })
    }

    @Test
    fun `unmatched account identifier returns AccountNotMatched and never falls back to first account`() = runBlocking {
        val item = pendingSms(hash = "unknown_ident", bankName = "بانک ملت", accountIdent = "9999")
        val gateway = FakeRegistrationGateway(pendingItems = mutableListOf(item))
        val engine = WidgetQuickRegisterEngine(gateway, clock = { fixedNow })

        val result = engine.register("unknown_ident", requestedCategoryId = 10L)

        assertEquals(WidgetRegisterResult.AccountNotMatched, result)
        assertTrue(gateway.insertedTransactions.isEmpty())
        assertEquals(1, gateway.pendingItems.size)
    }

    @Test
    fun `unmatched bank name returns AccountNotMatched and never falls back to first account`() = runBlocking {
        val item = pendingSms(hash = "unknown_bank", bankName = "بانک پاسارگاد", accountIdent = "")
        val gateway = FakeRegistrationGateway(pendingItems = mutableListOf(item))
        val engine = WidgetQuickRegisterEngine(gateway, clock = { fixedNow })

        val result = engine.register("unknown_bank", requestedCategoryId = 10L)

        assertEquals(WidgetRegisterResult.AccountNotMatched, result)
        assertTrue(gateway.insertedTransactions.isEmpty())
        assertEquals(1, gateway.pendingItems.size)
    }

    @Test
    fun `sms missing both account identifier and bank name returns AccountNotMatched`() = runBlocking {
        val noInfo = pendingSms(hash = "no_info", bankName = "", accountIdent = "")
        val genericBank = pendingSms(hash = "generic_bank", bankName = "بانک", accountIdent = "")
        val gateway = FakeRegistrationGateway(pendingItems = mutableListOf(noInfo, genericBank))
        val engine = WidgetQuickRegisterEngine(gateway, clock = { fixedNow })

        assertEquals(WidgetRegisterResult.AccountNotMatched, engine.register("no_info", 10L))
        assertEquals(WidgetRegisterResult.AccountNotMatched, engine.register("generic_bank", 10L))
        assertTrue(gateway.insertedTransactions.isEmpty())
        assertEquals(2, gateway.pendingItems.size)
    }

    @Test
    fun `deleted or invalid preferredAccountId returns AccountNotMatched without switching to another account`() = runBlocking {
        val deletedAccountSms = pendingSms(
            hash = "deleted_pref",
            bankName = "بانک ملت",
            accountIdent = "5678",
            matchedAccountId = 999L // Account 999 was deleted
        )
        val invalidIdSms = pendingSms(
            hash = "invalid_pref",
            bankName = "بانک ملت",
            accountIdent = "5678",
            matchedAccountId = -5L
        )
        val gateway = FakeRegistrationGateway(pendingItems = mutableListOf(deletedAccountSms, invalidIdSms))
        val engine = WidgetQuickRegisterEngine(gateway, clock = { fixedNow })

        assertEquals(WidgetRegisterResult.AccountNotMatched, engine.register("deleted_pref", 10L))
        assertEquals(WidgetRegisterResult.AccountNotMatched, engine.register("invalid_pref", 10L))
        assertTrue(gateway.insertedTransactions.isEmpty())
        assertEquals(2, gateway.pendingItems.size)
    }

    @Test
    fun `ambiguous bank name matching multiple accounts returns AccountNotMatched`() = runBlocking {
        val mellat1 = AccountEntity(
            id = 1L, name = "بانک ملت حقوق", type = AccountType.BANK, initialBalance = 0L,
            color = 0, icon = "bank", cardNumber = "6104337811112222"
        )
        val mellat2 = AccountEntity(
            id = 2L, name = "بانک ملت پس‌انداز", type = AccountType.BANK, initialBalance = 0L,
            color = 0, icon = "bank", cardNumber = "6104337833334444"
        )
        val ambiguousSms = pendingSms(hash = "ambiguous_bank", bankName = "بانک ملت", accountIdent = "")
        val gateway = FakeRegistrationGateway(
            accounts = mutableListOf(mellat1, mellat2),
            pendingItems = mutableListOf(ambiguousSms)
        )
        val engine = WidgetQuickRegisterEngine(gateway, clock = { fixedNow })

        val result = engine.register("ambiguous_bank", 10L)

        assertEquals(WidgetRegisterResult.AccountNotMatched, result)
        assertTrue(gateway.insertedTransactions.isEmpty())
    }

    @Test
    fun `android manifest isolates exported widget provider from non-exported action receiver`() {
        val manifestFile = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml")
        ).first { it.exists() }

        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifestFile)
        val receivers = doc.getElementsByTagName("receiver")

        var foundWidgetProvider = false
        var foundActionReceiver = false

        for (i in 0 until receivers.length) {
            val node = receivers.item(i)
            val attrs = node.attributes
            val name = attrs.getNamedItem("android:name")?.nodeValue
            val exported = attrs.getNamedItem("android:exported")?.nodeValue

            if (name == ".widget.SmsScanWidgetProvider") {
                foundWidgetProvider = true
                assertEquals("true", exported)
                val actions = mutableListOf<String>()
                val children = node.childNodes
                for (j in 0 until children.length) {
                    val child = children.item(j)
                    if (child.nodeName == "intent-filter") {
                        val filterChildren = child.childNodes
                        for (k in 0 until filterChildren.length) {
                            val fc = filterChildren.item(k)
                            if (fc.nodeName == "action") {
                                fc.attributes.getNamedItem("android:name")?.nodeValue?.let { actions.add(it) }
                            }
                        }
                    }
                }
                assertEquals(
                    listOf("android.appwidget.action.APPWIDGET_UPDATE"),
                    actions
                )
            }

            if (name == ".widget.WidgetActionReceiver") {
                foundActionReceiver = true
                assertEquals("false", exported)
            }
        }

        assertTrue("SmsScanWidgetProvider must be declared in AndroidManifest.xml", foundWidgetProvider)
        assertTrue("Non-exported WidgetActionReceiver must be declared in AndroidManifest.xml", foundActionReceiver)

        val activities = doc.getElementsByTagName("activity")
        var foundPickerActivity = false
        for (i in 0 until activities.length) {
            val attrs = activities.item(i).attributes
            if (attrs.getNamedItem("android:name")?.nodeValue == ".widget.WidgetCategoryPickerActivity") {
                foundPickerActivity = true
                assertEquals("false", attrs.getNamedItem("android:exported")?.nodeValue)
            }
        }
        assertTrue("WidgetCategoryPickerActivity must be declared with exported=false", foundPickerActivity)
    }
}
