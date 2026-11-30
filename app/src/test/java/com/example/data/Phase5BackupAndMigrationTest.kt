package com.example.data

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.backup.BackupCrypto
import com.example.data.backup.BackupData
import com.example.data.backup.BackupManager
import com.example.data.backup.BackupRestoreResult
import com.example.data.backup.BackupValidationResult
import com.example.data.backup.DecryptResult
import com.example.data.local.FinTrackDatabase
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.AccountSmsSenderEntity
import com.example.data.local.entity.AccountType
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.CategoryType
import com.example.data.local.entity.ChequeEntity
import com.example.data.local.entity.ChequeStatus
import com.example.data.local.entity.ChequeType
import com.example.data.local.entity.DebtEntity
import com.example.data.local.entity.DebtType
import com.example.data.local.entity.GroupExpenseEntity
import com.example.data.local.entity.GroupExpenseShareEntity
import com.example.data.local.entity.GroupExpenseShareMode
import com.example.data.local.entity.RecurrencePeriod
import com.example.data.local.entity.RecurringTransactionEntity
import com.example.data.local.entity.SavingsEntryType
import com.example.data.local.entity.SavingsGoalEntity
import com.example.data.local.entity.SavingsGoalEntryEntity
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase5BackupAndMigrationTest {

    private val gson = Gson()

    private fun allMigrations() = arrayOf(
        FinTrackDatabase.MIGRATION_4_5,
        FinTrackDatabase.MIGRATION_5_6,
        FinTrackDatabase.MIGRATION_6_7,
        FinTrackDatabase.MIGRATION_7_8,
        FinTrackDatabase.MIGRATION_8_9,
        FinTrackDatabase.MIGRATION_9_10,
        FinTrackDatabase.MIGRATION_10_11,
        FinTrackDatabase.MIGRATION_11_12,
        FinTrackDatabase.MIGRATION_12_13,
        FinTrackDatabase.MIGRATION_13_14,
        FinTrackDatabase.MIGRATION_14_15,
        FinTrackDatabase.MIGRATION_15_16,
        FinTrackDatabase.MIGRATION_16_17,
        FinTrackDatabase.MIGRATION_17_18,
        FinTrackDatabase.MIGRATION_18_19
    )

    private fun resolveSchemaJson(version: Int): File {
        val relative = "schemas/com.example.data.local.FinTrackDatabase/$version.json"
        return listOf(File(relative), File("app/$relative")).first { it.exists() }
    }

    private fun executeRoomSchemaJson(db: SupportSQLiteDatabase, version: Int) {
        val root = JsonParser.parseString(resolveSchemaJson(version).readText(Charsets.UTF_8)).asJsonObject
        val dbObj = root.getAsJsonObject("database")
        val entities = dbObj.getAsJsonArray("entities")
        for (entityEl in entities) {
            val entityObj = entityEl.asJsonObject
            val tableName = entityObj.get("tableName").asString
            val createSql = entityObj.get("createSql").asString.replace("\${TABLE_NAME}", tableName)
            db.execSQL(createSql)
            val indices = entityObj.getAsJsonArray("indices")
            if (indices != null) {
                for (indexEl in indices) {
                    val idxSql = indexEl.asJsonObject.get("createSql").asString
                        .replace("\${TABLE_NAME}", tableName)
                    db.execSQL(idxSql)
                }
            }
        }
        val setupQueries = dbObj.getAsJsonArray("setupQueries")
        if (setupQueries != null) {
            for (queryEl in setupQueries) {
                db.execSQL(queryEl.asString)
            }
        }
    }

    private fun createV7Schema(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `accounts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `type` TEXT NOT NULL, `initialBalance` INTEGER NOT NULL, `color` INTEGER NOT NULL, `icon` TEXT NOT NULL, `cardNumber` TEXT, `shabaNumber` TEXT, `cardExpiry` TEXT, `logoResName` TEXT, `logoImage` TEXT, `sortOrder` INTEGER NOT NULL DEFAULT 0, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `categories` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `type` TEXT NOT NULL, `color` INTEGER NOT NULL, `icon` TEXT NOT NULL, `isDefault` INTEGER NOT NULL, `isFavorite` INTEGER NOT NULL DEFAULT 0, `monthlyBudget` INTEGER NOT NULL DEFAULT 0, `createdAt` INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `transactions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `type` TEXT NOT NULL, `amount` INTEGER NOT NULL, `accountId` INTEGER, `toAccountId` INTEGER, `categoryId` INTEGER, `date` INTEGER NOT NULL, `note` TEXT, `smsHash` TEXT, `createdAt` INTEGER NOT NULL, FOREIGN KEY(`accountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL, FOREIGN KEY(`toAccountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL, FOREIGN KEY(`categoryId`) REFERENCES `categories`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_accountId` ON `transactions` (`accountId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_toAccountId` ON `transactions` (`toAccountId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_categoryId` ON `transactions` (`categoryId`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `debts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `personName` TEXT NOT NULL, `type` TEXT NOT NULL, `amount` INTEGER NOT NULL, `dueDate` INTEGER, `note` TEXT, `isSettled` INTEGER NOT NULL, `settledDate` INTEGER, `createdAt` INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `sms_patterns` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `accountIdentifier` TEXT NOT NULL, `sampleSms` TEXT NOT NULL, `extractedFields` TEXT NOT NULL, `bankName` TEXT, `isActive` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `cheques` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `sayadNumber` TEXT NOT NULL, `type` TEXT NOT NULL, `amount` INTEGER NOT NULL, `dueDate` INTEGER NOT NULL, `issueDate` INTEGER, `partyName` TEXT NOT NULL, `bankName` TEXT NOT NULL, `accountId` INTEGER, `status` TEXT NOT NULL, `note` TEXT, `clearedDate` INTEGER, `createdAt` INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `recurring_transactions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `type` TEXT NOT NULL, `amount` INTEGER NOT NULL, `accountId` INTEGER NOT NULL, `toAccountId` INTEGER, `categoryId` INTEGER, `period` TEXT NOT NULL, `startDate` INTEGER NOT NULL, `nextDueDate` INTEGER NOT NULL, `lastExecutedDate` INTEGER, `isInstallment` INTEGER NOT NULL, `totalInstallments` INTEGER, `paidInstallments` INTEGER NOT NULL, `isActive` INTEGER NOT NULL, `note` TEXT, `createdAt` INTEGER NOT NULL, FOREIGN KEY(`accountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE, FOREIGN KEY(`toAccountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL, FOREIGN KEY(`categoryId`) REFERENCES `categories`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_recurring_transactions_accountId` ON `recurring_transactions` (`accountId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_recurring_transactions_toAccountId` ON `recurring_transactions` (`toAccountId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_recurring_transactions_categoryId` ON `recurring_transactions` (`categoryId`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `savings_goals` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `targetAmount` INTEGER NOT NULL, `currentAmount` INTEGER NOT NULL, `targetDate` INTEGER, `color` INTEGER NOT NULL, `icon` TEXT NOT NULL, `isCompleted` INTEGER NOT NULL, `note` TEXT, `createdAt` INTEGER NOT NULL)")
    }

    @Test
    fun `migration chain v7 to v19 preserves savings_goals currentAmount under PRAGMA foreign_keys ON`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_v7_to_v19_${System.nanoTime()}.db"
        context.deleteDatabase(dbName)

        val openHelper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(7) {
                    override fun onConfigure(db: SupportSQLiteDatabase) {
                        db.setForeignKeyConstraintsEnabled(true)
                    }
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        createV7Schema(db)
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )

        val now = 1_720_000_000_000L
        val v7Db = openHelper.writableDatabase
        v7Db.execSQL("INSERT INTO accounts (id, name, type, initialBalance, color, icon, sortOrder, createdAt, updatedAt) VALUES (1, 'بانک ملت', 'BANK', 8000000, 1, 'bank', 0, $now, $now)")
        v7Db.execSQL("INSERT INTO categories (id, name, type, color, icon, isDefault, isFavorite, monthlyBudget, createdAt) VALUES (1, 'خوراک', 'EXPENSE', 1, 'food', 1, 0, 2000000, $now)")
        v7Db.execSQL("INSERT INTO transactions (id, type, amount, accountId, toAccountId, categoryId, date, note, smsHash, createdAt) VALUES (1, 'EXPENSE', 250000, 1, NULL, 1, $now, 'خرید', 'legacy_hash_v7', $now)")
        v7Db.execSQL("INSERT INTO savings_goals (id, title, targetAmount, currentAmount, targetDate, color, icon, isCompleted, note, createdAt) VALUES (1, 'خرید لپ‌تاپ', 50000000, 12500000, NULL, 1, 'savings', 0, 'هدف اصلی', $now)")
        v7Db.execSQL("INSERT INTO cheques (id, sayadNumber, type, amount, dueDate, issueDate, partyName, bankName, accountId, status, note, clearedDate, createdAt) VALUES (1, '1234567890123456', 'PAYABLE', 3000000, ${now + 86400000}, NULL, 'فروشگاه', 'ملت', 999, 'PENDING', NULL, NULL, $now)")
        openHelper.close()

        val migratedDb = Room.databaseBuilder(context, FinTrackDatabase::class.java, dbName)
            .addMigrations(*allMigrations())
            .allowMainThreadQueries()
            .build()

        try {
            val goals = migratedDb.savingsGoalDao().getAllGoalsRaw().first()
            assertEquals(1, goals.size)
            assertEquals("خرید لپ‌تاپ", goals.single().title)

            val entries = migratedDb.savingsGoalDao().getAllEntries().first()
            assertEquals("MIGRATION_7_8 must preserve positive currentAmount as DEPOSIT entry", 1, entries.size)
            assertEquals(12_500_000L, entries.single().amount)
            assertEquals(SavingsEntryType.DEPOSIT, entries.single().type)
            assertEquals(12_500_000L, migratedDb.savingsGoalDao().getNetAmountForGoal(1L))

            // Dangling cheque accountId=999 must be safely nulled by MIGRATION_17_18 without losing the cheque
            val cheques = migratedDb.chequeDao().getAll().first()
            assertEquals(1, cheques.size)
            assertEquals(null, cheques.single().accountId)
            assertEquals(3_000_000L, cheques.single().amount)
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun `migration chain v14 to v19 using authentic 14 json schema preserves all financial records`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_v14_to_v19_${System.nanoTime()}.db"
        context.deleteDatabase(dbName)

        val openHelper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(14) {
                    override fun onConfigure(db: SupportSQLiteDatabase) {
                        db.setForeignKeyConstraintsEnabled(true)
                    }
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        executeRoomSchemaJson(db, 14)
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )

        val now = 1_730_000_000_000L
        val v14Db = openHelper.writableDatabase
        v14Db.execSQL("INSERT INTO accounts (id, name, type, initialBalance, color, icon, sortOrder, createdAt, updatedAt) VALUES (1, 'ملت', 'BANK', 10000000, 1, 'bank', 0, $now, $now)")
        v14Db.execSQL("INSERT INTO accounts (id, name, type, initialBalance, color, icon, sortOrder, createdAt, updatedAt) VALUES (2, 'سامان', 'BANK', 5000000, 2, 'bank', 1, $now, $now)")
        v14Db.execSQL("INSERT INTO categories (id, name, type, color, icon, isDefault, isFavorite, monthlyBudget, createdAt) VALUES (1, 'کارمزد', 'EXPENSE', 1, 'fee', 1, 0, 500000, $now)")
        v14Db.execSQL("INSERT INTO transactions (id, type, amount, accountId, toAccountId, categoryId, date, note, smsHash, recurringId, executedForDate, createdAt, isBookmarked) VALUES (10, 'TRANSFER', 1000000, 1, 2, NULL, $now, 'انتقال', 'tr_hash_1', NULL, NULL, $now, 0)")
        v14Db.execSQL("INSERT INTO transactions (id, type, amount, accountId, toAccountId, categoryId, date, note, smsHash, recurringId, executedForDate, createdAt, isBookmarked) VALUES (11, 'EXPENSE', 7200, 1, NULL, 1, $now, 'کارمزد انتقال', 'tr_hash_1_fee', NULL, NULL, $now, 0)")
        v14Db.execSQL("INSERT INTO account_sms_senders (id, accountId, address) VALUES (1, 1, 'BankMellat')")
        v14Db.execSQL("INSERT INTO account_balance_adjustments (id, accountId, amount, date, note, createdAt) VALUES (1, 1, 50000, $now, 'تطبیق', $now)")
        openHelper.close()

        val migratedDb = Room.databaseBuilder(context, FinTrackDatabase::class.java, dbName)
            .addMigrations(*allMigrations())
            .allowMainThreadQueries()
            .build()

        try {
            val feeTx = migratedDb.transactionDao().getByIdSync(11L)
            assertEquals("MIGRATION_15_16 must backfill linkedTransferId for legacy _fee tx", 10L, feeTx?.linkedTransferId)
            assertEquals(1, migratedDb.accountSmsSenderDao().getAllSendersList().size)
            assertEquals(1, migratedDb.accountBalanceAdjustmentDao().getAllList().size)
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun `backup validation rejects malformed financial invariants duplicate IDs and inconsistent relations`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, FinTrackDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val manager = BackupManager(db)
            val base = validBackupData()
            assertTrue(manager.validateBackupDetailed(gson.toJson(base)) is BackupValidationResult.Valid)

            // 1. Zero transaction amount
            val zeroTx = base.copy(transactions = listOf(base.transactions.first().copy(amount = 0L)))
            assertTrue(manager.validateBackupDetailed(gson.toJson(zeroTx)) is BackupValidationResult.Invalid)

            // 2. Negative category budget
            val negBudget = base.copy(categories = listOf(base.categories.first().copy(monthlyBudget = -100L), base.categories[1]))
            assertTrue(manager.validateBackupDetailed(gson.toJson(negBudget)) is BackupValidationResult.Invalid)

            // 3. Duplicate (recurringId, executedForDate)
            val dupRecExec = base.copy(
                transactions = base.transactions + listOf(
                    TransactionEntity(id = 200L, type = TransactionType.EXPENSE, amount = 100_000L, accountId = 1L, categoryId = 10L, date = 1_710_000_000_000L, recurringId = 1L, executedForDate = 1_712_000_000_000L),
                    TransactionEntity(id = 201L, type = TransactionType.EXPENSE, amount = 100_000L, accountId = 1L, categoryId = 10L, date = 1_710_000_001_000L, recurringId = 1L, executedForDate = 1_712_000_000_000L)
                )
            )
            assertTrue(manager.validateBackupDetailed(gson.toJson(dupRecExec)) is BackupValidationResult.Invalid)

            // 4. Transfer to same account
            val selfTransfer = base.copy(
                transactions = base.transactions + TransactionEntity(
                    id = 202L, type = TransactionType.TRANSFER, amount = 50_000L, accountId = 1L, toAccountId = 1L, date = 1_710_000_000_000L
                )
            )
            assertTrue(manager.validateBackupDetailed(gson.toJson(selfTransfer)) is BackupValidationResult.Invalid)

            // 5. Non-transfer with toAccountId set
            val expenseWithTo = base.copy(
                transactions = base.transactions + TransactionEntity(
                    id = 203L, type = TransactionType.EXPENSE, amount = 50_000L, accountId = 1L, toAccountId = 2L, categoryId = 10L, date = 1_710_000_000_000L
                )
            )
            assertTrue(manager.validateBackupDetailed(gson.toJson(expenseWithTo)) is BackupValidationResult.Invalid)

            // 6. Fee linkedTransferId pointing to non-TRANSFER tx
            val badLinkedFee = base.copy(
                transactions = base.transactions + TransactionEntity(
                    id = 204L, type = TransactionType.EXPENSE, amount = 7_200L, accountId = 1L, categoryId = 10L, date = 1_710_000_000_000L, linkedTransferId = 100L
                )
            )
            assertTrue(manager.validateBackupDetailed(gson.toJson(badLinkedFee)) is BackupValidationResult.Invalid)

            // 7. Debt unsettled yet pointing to settlementTransactionId
            val inconsistentDebt = base.copy(
                debts = listOf(
                    DebtEntity(id = 1L, personName = "سارا", type = DebtType.OWED_TO_ME, amount = 500_000L, isSettled = false, settlementTransactionId = 101L)
                )
            )
            assertTrue(manager.validateBackupDetailed(gson.toJson(inconsistentDebt)) is BackupValidationResult.Invalid)

            // 8. Duplicate debt IDs
            val dupDebtIds = base.copy(
                debts = listOf(
                    DebtEntity(id = 1L, personName = "سارا", type = DebtType.OWED_TO_ME, amount = 500_000L),
                    DebtEntity(id = 1L, personName = "رضا", type = DebtType.I_OWE, amount = 200_000L)
                )
            )
            assertTrue(manager.validateBackupDetailed(gson.toJson(dupDebtIds)) is BackupValidationResult.Invalid)

            // 9. PAYABLE cheque cleared with INCOME transaction
            val badChequeType = base.copy(
                cheques = listOf(
                    ChequeEntity(
                        id = 1L, sayadNumber = "1234567890123456", type = ChequeType.PAYABLE,
                        amount = 300_000L, dueDate = 1_720_000_000_000L, partyName = "فروشگاه",
                        bankName = "ملت", accountId = 1L, status = ChequeStatus.CLEARED, clearedTransactionId = 101L
                    )
                )
            )
            assertTrue(manager.validateBackupDetailed(gson.toJson(badChequeType)) is BackupValidationResult.Invalid)

            // 10. Group expense linked to INCOME transaction
            val badGroupExpense = base.copy(
                group_expenses = listOf(GroupExpenseEntity(id = 1L, transactionId = 101L, shareMode = GroupExpenseShareMode.EQUAL)),
                group_expense_shares = emptyList()
            )
            assertTrue(manager.validateBackupDetailed(gson.toJson(badGroupExpense)) is BackupValidationResult.Invalid)

            // 11. Savings entry with invalid date <= 0
            val badSavingsEntry = base.copy(
                savings_goal_entries = listOf(
                    SavingsGoalEntryEntity(id = 1L, goalId = 1L, transactionId = 100L, amount = 100_000L, type = SavingsEntryType.DEPOSIT, date = 0L)
                )
            )
            assertTrue(manager.validateBackupDetailed(gson.toJson(badSavingsEntry)) is BackupValidationResult.Invalid)
        } finally {
            db.close()
        }
    }

    @Test
    fun `real Room restore is atomic and legacy backup preserves local account_sms_senders`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, FinTrackDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val manager = BackupManager(db)
            val initial = validBackupData()
            assertEquals(BackupRestoreResult.Success, manager.restoreBackupDetailed(gson.toJson(initial)))
            assertEquals(1, db.accountSmsSenderDao().getAllSendersList().size)

            // Corrupt restore must leave existing DB 100% untouched
            val corrupt = initial.copy(transactions = listOf(initial.transactions.first().copy(amount = 0L)))
            assertTrue(manager.restoreBackupDetailed(gson.toJson(corrupt)) is BackupRestoreResult.Failure)
            assertEquals(2, db.accountDao().getAll().first().size)
            assertEquals(2, db.transactionDao().getAll().first().size)

            // Legacy backup with account_sms_senders = null must preserve local sender binding for account 1
            val legacyWithoutSenders = initial.copy(account_sms_senders = null)
            assertEquals(BackupRestoreResult.Success, manager.restoreBackupDetailed(gson.toJson(legacyWithoutSenders)))
            val preservedSenders = db.accountSmsSenderDao().getAllSendersList()
            assertEquals(1, preservedSenders.size)
            assertEquals("BankMellat", preservedSenders.single().address)
        } finally {
            db.close()
        }
    }

    @Test
    fun `BackupCrypto strips UTF-8 BOM from legacy JSON and rejects truncated AES-GCM payloads`() {
        val bomJson = "\uFEFF{\"backupFormatVersion\":1,\"databaseSchemaVersion\":19}"
        val fromBytes = BackupCrypto.decryptBackup(bomJson.toByteArray(Charsets.UTF_8))
        assertTrue(fromBytes is DecryptResult.LegacyPlainJson)
        assertTrue((fromBytes as DecryptResult.LegacyPlainJson).jsonString.startsWith("{"))

        val fromString = BackupCrypto.decryptFromString(bomJson)
        assertTrue(fromString is DecryptResult.LegacyPlainJson)
        assertTrue((fromString as DecryptResult.LegacyPlainJson).jsonString.startsWith("{"))

        // 20 bytes is > 12-byte IV yet < 28 bytes (IV + 16-byte GCM tag) -> must fail cleanly
        val truncatedCiphertext = ByteArray(20) { it.toByte() }
        val truncatedResult = BackupCrypto.decryptBackup(truncatedCiphertext)
        assertTrue(truncatedResult is DecryptResult.Error)
    }

    private fun validBackupData(): BackupData {
        val acc1 = AccountEntity(id = 1L, name = "بانک ملت", type = AccountType.BANK, initialBalance = 5_000_000L, color = 1, icon = "bank")
        val acc2 = AccountEntity(id = 2L, name = "بانک سامان", type = AccountType.BANK, initialBalance = 2_000_000L, color = 2, icon = "bank")
        val catExp = CategoryEntity(id = 10L, name = "خوراک", type = CategoryType.EXPENSE, color = 1, icon = "food", monthlyBudget = 1_000_000L)
        val catInc = CategoryEntity(id = 11L, name = "حقوق", type = CategoryType.INCOME, color = 2, icon = "income")
        val tx1 = TransactionEntity(id = 100L, type = TransactionType.EXPENSE, amount = 500_000L, accountId = 1L, categoryId = 10L, date = 1_710_000_000_000L)
        val tx2 = TransactionEntity(id = 101L, type = TransactionType.INCOME, amount = 300_000L, accountId = 2L, categoryId = 11L, date = 1_710_010_000_000L)
        val goal = SavingsGoalEntity(id = 1L, title = "سفر", targetAmount = 10_000_000L)
        val entry = SavingsGoalEntryEntity(id = 1L, goalId = 1L, transactionId = 100L, amount = 500_000L, type = SavingsEntryType.DEPOSIT, date = 1_710_000_000_000L)
        val rec = RecurringTransactionEntity(
            id = 1L, title = "اجاره", type = TransactionType.EXPENSE, amount = 1_000_000L,
            accountId = 1L, categoryId = 10L, period = RecurrencePeriod.MONTHLY,
            startDate = 1_700_000_000_000L, nextDueDate = 1_712_000_000_000L
        )
        return BackupData(
            backupFormatVersion = BackupManager.CURRENT_BACKUP_FORMAT_VERSION,
            databaseSchemaVersion = FinTrackDatabase.DATABASE_VERSION,
            accounts = listOf(acc1, acc2),
            categories = listOf(catExp, catInc),
            transactions = listOf(tx1, tx2),
            savings_goals = listOf(goal),
            savings_goal_entries = listOf(entry),
            recurring_transactions = listOf(rec),
            account_sms_senders = listOf(AccountSmsSenderEntity(id = 1L, accountId = 1L, address = "BankMellat"))
        )
    }
}
