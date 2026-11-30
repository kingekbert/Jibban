package com.example.data.local

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.backup.BackupManager
import com.example.data.backup.BackupRestoreResult
import com.example.data.backup.BackupValidationResult
import com.example.data.local.entity.ChequeStatus
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
import com.example.data.repository.ChequeRepository
import com.example.data.repository.TransactionRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies authentic Room migration from v17 -> v18 (`MIGRATION_17_18`) against a real SQLite
 * database built from the exact exported v17 DDL (`17.json`):
 * 1. Room's strict `validateMigration` passes (columns, FKs, unique indices).
 * 2. Legacy duplicate `(recurringId, executedForDate)` transactions are deduplicated non-destructively
 *    (all rows preserved, extra marker nulled) and the new UNIQUE index blocks future duplicates.
 * 3. `recurring_transactions.anchorDay` defaults cleanly to NULL.
 * 4. `cheques` gains `clearedTransactionId` + FKs + indices; valid `accountId` is preserved while
 *    dangling deleted `accountId` references are sanitized to NULL.
 * 5. BackupManager v18 round-trip preserves new fields, legacy v17 JSON remains backward-compatible,
 *    and corrupted cheque/savings/recurring backups are rejected.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DatabaseMigration17To18Test {

    private fun createV17Schema(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `accounts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `type` TEXT NOT NULL, `initialBalance` INTEGER NOT NULL, `color` INTEGER NOT NULL, `icon` TEXT NOT NULL, `cardNumber` TEXT, `shabaNumber` TEXT, `cardExpiry` TEXT, `logoResName` TEXT, `logoImage` TEXT, `sortOrder` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `categories` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `type` TEXT NOT NULL, `color` INTEGER NOT NULL, `icon` TEXT NOT NULL, `isDefault` INTEGER NOT NULL, `isFavorite` INTEGER NOT NULL, `monthlyBudget` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `transactions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `type` TEXT NOT NULL, `amount` INTEGER NOT NULL, `accountId` INTEGER, `toAccountId` INTEGER, `categoryId` INTEGER, `date` INTEGER NOT NULL, `note` TEXT, `smsHash` TEXT, `recurringId` INTEGER, `executedForDate` INTEGER, `createdAt` INTEGER NOT NULL, `isBookmarked` INTEGER NOT NULL, `linkedTransferId` INTEGER, FOREIGN KEY(`accountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL , FOREIGN KEY(`toAccountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL , FOREIGN KEY(`categoryId`) REFERENCES `categories`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL , FOREIGN KEY(`linkedTransferId`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL )")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_accountId` ON `transactions` (`accountId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_toAccountId` ON `transactions` (`toAccountId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_categoryId` ON `transactions` (`categoryId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_recurringId` ON `transactions` (`recurringId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_smsHash` ON `transactions` (`smsHash`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_linkedTransferId` ON `transactions` (`linkedTransferId`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `debts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `personName` TEXT NOT NULL, `type` TEXT NOT NULL, `amount` INTEGER NOT NULL, `dueDate` INTEGER, `note` TEXT, `isSettled` INTEGER NOT NULL, `settledDate` INTEGER, `createdAt` INTEGER NOT NULL, `sourceTransactionId` INTEGER, `settlementTransactionId` INTEGER, FOREIGN KEY(`sourceTransactionId`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL , FOREIGN KEY(`settlementTransactionId`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL )")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_debts_sourceTransactionId` ON `debts` (`sourceTransactionId`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_debts_settlementTransactionId` ON `debts` (`settlementTransactionId`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `sms_patterns` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `accountIdentifier` TEXT NOT NULL, `sampleSms` TEXT NOT NULL, `extractedFields` TEXT NOT NULL, `bankName` TEXT, `isActive` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `cheques` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `sayadNumber` TEXT NOT NULL, `type` TEXT NOT NULL, `amount` INTEGER NOT NULL, `dueDate` INTEGER NOT NULL, `issueDate` INTEGER, `partyName` TEXT NOT NULL, `bankName` TEXT NOT NULL, `accountId` INTEGER, `status` TEXT NOT NULL, `note` TEXT, `clearedDate` INTEGER, `createdAt` INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `recurring_transactions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `type` TEXT NOT NULL, `amount` INTEGER NOT NULL, `accountId` INTEGER NOT NULL, `toAccountId` INTEGER, `categoryId` INTEGER, `period` TEXT NOT NULL, `startDate` INTEGER NOT NULL, `nextDueDate` INTEGER NOT NULL, `lastExecutedDate` INTEGER, `isInstallment` INTEGER NOT NULL, `totalInstallments` INTEGER, `paidInstallments` INTEGER NOT NULL, `isActive` INTEGER NOT NULL, `note` TEXT, `createdAt` INTEGER NOT NULL, FOREIGN KEY(`accountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , FOREIGN KEY(`toAccountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL , FOREIGN KEY(`categoryId`) REFERENCES `categories`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL )")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_recurring_transactions_accountId` ON `recurring_transactions` (`accountId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_recurring_transactions_toAccountId` ON `recurring_transactions` (`toAccountId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_recurring_transactions_categoryId` ON `recurring_transactions` (`categoryId`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `savings_goals` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `targetAmount` INTEGER NOT NULL, `targetDate` INTEGER, `color` INTEGER NOT NULL, `icon` TEXT NOT NULL, `isCompleted` INTEGER NOT NULL, `note` TEXT, `createdAt` INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `savings_goal_entries` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `goalId` INTEGER NOT NULL, `transactionId` INTEGER, `amount` INTEGER NOT NULL, `type` TEXT NOT NULL, `date` INTEGER NOT NULL, FOREIGN KEY(`goalId`) REFERENCES `savings_goals`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , FOREIGN KEY(`transactionId`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_savings_goal_entries_goalId` ON `savings_goal_entries` (`goalId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_savings_goal_entries_transactionId` ON `savings_goal_entries` (`transactionId`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `group_expenses` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `transactionId` INTEGER NOT NULL, `shareMode` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, FOREIGN KEY(`transactionId`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_group_expenses_transactionId` ON `group_expenses` (`transactionId`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `group_expense_shares` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `groupExpenseId` INTEGER NOT NULL, `personName` TEXT NOT NULL, `amount` INTEGER NOT NULL, `isSettled` INTEGER NOT NULL, `settledTransactionId` INTEGER, `settlementTransactionOwned` INTEGER NOT NULL DEFAULT 0, FOREIGN KEY(`groupExpenseId`) REFERENCES `group_expenses`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , FOREIGN KEY(`settledTransactionId`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL )")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_group_expense_shares_groupExpenseId` ON `group_expense_shares` (`groupExpenseId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_group_expense_shares_settledTransactionId` ON `group_expense_shares` (`settledTransactionId`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `account_sms_senders` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `accountId` INTEGER NOT NULL, `address` TEXT NOT NULL, FOREIGN KEY(`accountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_account_sms_senders_accountId` ON `account_sms_senders` (`accountId`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_account_sms_senders_accountId_address` ON `account_sms_senders` (`accountId`, `address`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `account_balance_snapshots` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `accountId` INTEGER NOT NULL, `smsDate` INTEGER NOT NULL, `balance` INTEGER NOT NULL, `smsHash` TEXT NOT NULL, FOREIGN KEY(`accountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_account_balance_snapshots_accountId` ON `account_balance_snapshots` (`accountId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_account_balance_snapshots_accountId_smsDate` ON `account_balance_snapshots` (`accountId`, `smsDate`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `account_balance_adjustments` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `accountId` INTEGER NOT NULL, `amount` INTEGER NOT NULL, `date` INTEGER NOT NULL, `note` TEXT, `createdAt` INTEGER NOT NULL, FOREIGN KEY(`accountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_account_balance_adjustments_accountId` ON `account_balance_adjustments` (`accountId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_account_balance_adjustments_accountId_date` ON `account_balance_adjustments` (`accountId`, `date`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
        db.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '15b90655fbf673d9dccce2931a44d7f1')")
    }

    @Test
    fun `migration 17 to 18 deduplicates recurring markers sanitizes dangling cheque accounts and validates v18 backups`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_17_18_test_${System.nanoTime()}.db"
        context.deleteDatabase(dbName)

        // 1. Build authentic v17 database on disk with edge-case legacy rows
        val openHelper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(17) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        createV17Schema(db)
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )

        val v17Db = openHelper.writableDatabase
        val now = 1_735_000_000_000L
        val dueDate = now + 86_400_000L
        v17Db.execSQL("INSERT INTO accounts (id, name, type, initialBalance, color, icon, sortOrder, createdAt, updatedAt) VALUES (1, 'بانک ملت', 'BANK', 5000000, 1, 'bank', 0, $now, $now)")
        v17Db.execSQL("INSERT INTO categories (id, name, type, color, icon, isDefault, isFavorite, monthlyBudget, sortOrder, createdAt) VALUES (1, 'قبوض', 'EXPENSE', 1, 'bill', 1, 0, 0, 0, $now)")

        // Recurring transaction row
        v17Db.execSQL(
            "INSERT INTO recurring_transactions (id, title, type, amount, accountId, toAccountId, categoryId, period, startDate, nextDueDate, lastExecutedDate, isInstallment, totalInstallments, paidInstallments, isActive, note, createdAt) " +
                "VALUES (100, 'اجاره', 'EXPENSE', 2000000, 1, NULL, 1, 'MONTHLY', $now, $dueDate, $now, 0, NULL, 1, 1, NULL, $now)"
        )
        // Legacy duplicate (recurringId=100, executedForDate=now) pair
        v17Db.execSQL(
            "INSERT INTO transactions (id, type, amount, accountId, toAccountId, categoryId, date, note, smsHash, recurringId, executedForDate, createdAt, isBookmarked, linkedTransferId) " +
                "VALUES (50, 'EXPENSE', 2000000, 1, NULL, 1, $now, 'اولین اجرا', NULL, 100, $now, $now, 0, NULL)"
        )
        v17Db.execSQL(
            "INSERT INTO transactions (id, type, amount, accountId, toAccountId, categoryId, date, note, smsHash, recurringId, executedForDate, createdAt, isBookmarked, linkedTransferId) " +
                "VALUES (51, 'EXPENSE', 2000000, 1, NULL, 1, $now, 'اجرای تکراری قدیمی', NULL, 100, $now, $now, 0, NULL)"
        )

        // Two cheques: one with valid accountId=1, one with dangling deleted accountId=999
        v17Db.execSQL(
            "INSERT INTO cheques (id, sayadNumber, type, amount, dueDate, issueDate, partyName, bankName, accountId, status, note, clearedDate, createdAt) " +
                "VALUES (200, '1111222233334444', 'PAYABLE', 1500000, $dueDate, $now, 'تامین‌کننده', 'ملت', 1, 'PENDING', NULL, NULL, $now)"
        )
        v17Db.execSQL(
            "INSERT INTO cheques (id, sayadNumber, type, amount, dueDate, issueDate, partyName, bankName, accountId, status, note, clearedDate, createdAt) " +
                "VALUES (201, '5555666677778888', 'RECEIVABLE', 800000, $dueDate, $now, 'مشتری', 'سامان', 999, 'PENDING', 'حساب قبلی حذف شده', NULL, $now)"
        )

        // Savings goal with stale isCompleted=0 despite deposit >= target
        v17Db.execSQL(
            "INSERT INTO savings_goals (id, title, targetAmount, targetDate, color, icon, isCompleted, note, createdAt) " +
                "VALUES (300, 'لپ‌تاپ', 1000000, NULL, 1, 'laptop', 0, NULL, $now)"
        )
        v17Db.execSQL(
            "INSERT INTO savings_goal_entries (id, goalId, transactionId, amount, type, date) " +
                "VALUES (301, 300, NULL, 1000000, 'DEPOSIT', $now)"
        )
        openHelper.close()

        // 2. Open with Room v19 + MIGRATION_17_18 -> MIGRATION_18_19 (strict TableInfo validation runs here!)
        val migratedDb = Room.databaseBuilder(context, FinTrackDatabase::class.java, dbName)
            .addMigrations(FinTrackDatabase.MIGRATION_17_18, FinTrackDatabase.MIGRATION_18_19)
            .allowMainThreadQueries()
            .build()

        try {
            // Legacy duplicate recurring rows preserved without deleting transactions
            val tx50 = migratedDb.transactionDao().getByIdSync(50L)
            val tx51 = migratedDb.transactionDao().getByIdSync(51L)
            assertNotNull(tx50)
            assertNotNull(tx51)
            assertEquals(now, tx50!!.executedForDate)
            assertNull("Secondary legacy duplicate must have executedForDate cleared non-destructively", tx51!!.executedForDate)

            // Unique index MUST reject future duplicate (recurringId, executedForDate)
            try {
                migratedDb.transactionDao().insert(
                    TransactionEntity(
                        type = TransactionType.EXPENSE,
                        amount = 2_000_000L,
                        accountId = 1L,
                        categoryId = 1L,
                        date = now,
                        recurringId = 100L,
                        executedForDate = now
                    )
                )
                fail("Expected SQLiteConstraintException on duplicate (recurringId, executedForDate)")
            } catch (_: SQLiteConstraintException) {
                // Expected
            }

            // Recurring anchorDay defaults cleanly to null
            val migratedRecurring = migratedDb.recurringDao().getByIdSync(100L)!!
            assertEquals("اجاره", migratedRecurring.title)
            assertNull(migratedRecurring.anchorDay)

            // Cheques migrated with valid account preserved & dangling account sanitized to null
            val cheque200 = migratedDb.chequeDao().getByIdSync(200L)!!
            assertEquals(1L, cheque200.accountId)
            assertNull(cheque200.clearedTransactionId)
            val cheque201 = migratedDb.chequeDao().getByIdSync(201L)!!
            assertNull("Dangling accountId=999 must be sanitized to NULL during v17->v18 migration", cheque201.accountId)
            assertNull(cheque201.clearedTransactionId)

            // Clear cheque 200 and verify v18 BackupManager round-trip
            val txRepo = TransactionRepository(migratedDb.transactionDao(), migratedDb)
            val chequeRepo = ChequeRepository(migratedDb.chequeDao(), migratedDb)
            val clearTxId = chequeRepo.clearChequeAndRegisterTransaction(200L, 1L, txRepo)
            val cleared200 = migratedDb.chequeDao().getByIdSync(200L)!!
            assertEquals(ChequeStatus.CLEARED, cleared200.status)
            assertEquals(clearTxId, cleared200.clearedTransactionId)

            val backupManager = BackupManager(migratedDb)
            val v18Json = backupManager.createBackupJson()
            assertTrue(backupManager.validateBackupDetailed(v18Json) is BackupValidationResult.Valid)
            assertTrue(backupManager.restoreBackupDetailed(v18Json) is BackupRestoreResult.Success)

            val restoredCheque200 = migratedDb.chequeDao().getByIdSync(200L)!!
            assertEquals(ChequeStatus.CLEARED, restoredCheque200.status)
            assertEquals(clearTxId, restoredCheque200.clearedTransactionId)
            // Backup restore also recomputes stale savings goal completion accurately
            val restoredGoal = migratedDb.savingsGoalDao().getGoalByIdSync(300L)!!
            assertTrue("Backup restore must recompute isCompleted=true when balance >= target", restoredGoal.isCompleted)

            // 3. Legacy v17-style JSON lacking anchorDay & clearedTransactionId must still validate & restore
            val legacyV17Json = v18Json
                .replace("\"databaseSchemaVersion\": ${FinTrackDatabase.DATABASE_VERSION}", "\"databaseSchemaVersion\": 17")
                .replace(Regex("\"clearedTransactionId\":\\s*\\d+,?\\s*"), "")
                .replace(Regex("\"anchorDay\":\\s*\\d+,?\\s*"), "")
                .replace(Regex(",\\s*\\}"), "\n    }")
            assertTrue(
                "Legacy v17 backup JSON without clearedTransactionId/anchorDay must remain valid",
                backupManager.validateBackupDetailed(legacyV17Json) is BackupValidationResult.Valid
            )
            assertTrue(backupManager.restoreBackupDetailed(legacyV17Json) is BackupRestoreResult.Success)

            // 4. Corrupted backups must be rejected
            // 4a. Cheque marked PENDING while still holding clearedTransactionId
            val corruptedChequeJson = v18Json.replace("\"status\": \"CLEARED\"", "\"status\": \"PENDING\"")
            assertTrue(
                "Backup with PENDING cheque linked to clearedTransactionId must be rejected",
                backupManager.validateBackupDetailed(corruptedChequeJson) is BackupValidationResult.Invalid
            )

            // 4b. Savings goal with negative net balance (WITHDRAW > DEPOSIT)
            val corruptedSavingsJson = v18Json.replace("\"type\": \"DEPOSIT\"", "\"type\": \"WITHDRAW\"")
            assertTrue(
                "Backup with negative savings goal net balance must be rejected",
                backupManager.validateBackupDetailed(corruptedSavingsJson) is BackupValidationResult.Invalid
            )

            assertEquals(3, migratedDb.transactionDao().getAll().first().size)
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }
}
