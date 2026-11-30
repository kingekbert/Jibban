package com.example.data.local

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.backup.BackupManager
import com.example.data.backup.BackupRestoreResult
import com.example.data.backup.BackupValidationResult
import com.example.data.local.entity.DebtType
import com.example.data.local.entity.TransactionType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies real Room schema migration from v15 -> v16 against an authentic v15 SQLite database
 * created with the exact exported DDL from `15.json`, ensuring:
 * 1. Room's strict `validateMigration` passes (columns, types, foreign keys, unique indices).
 * 2. All existing user records are preserved without data loss.
 * 3. Legacy SMS transfer fee rows automatically backfill `linkedTransferId`.
 * 4. Backup/Restore round-trip preserves v16 fields and rejects invalid v16 foreign keys.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DatabaseMigration15To16Test {

    private fun createV15Schema(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `accounts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `type` TEXT NOT NULL, `initialBalance` INTEGER NOT NULL, `color` INTEGER NOT NULL, `icon` TEXT NOT NULL, `cardNumber` TEXT, `shabaNumber` TEXT, `cardExpiry` TEXT, `logoResName` TEXT, `logoImage` TEXT, `sortOrder` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `categories` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `type` TEXT NOT NULL, `color` INTEGER NOT NULL, `icon` TEXT NOT NULL, `isDefault` INTEGER NOT NULL, `isFavorite` INTEGER NOT NULL, `monthlyBudget` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `transactions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `type` TEXT NOT NULL, `amount` INTEGER NOT NULL, `accountId` INTEGER, `toAccountId` INTEGER, `categoryId` INTEGER, `date` INTEGER NOT NULL, `note` TEXT, `smsHash` TEXT, `recurringId` INTEGER, `executedForDate` INTEGER, `createdAt` INTEGER NOT NULL, `isBookmarked` INTEGER NOT NULL, FOREIGN KEY(`accountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL , FOREIGN KEY(`toAccountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL , FOREIGN KEY(`categoryId`) REFERENCES `categories`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL )")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_accountId` ON `transactions` (`accountId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_toAccountId` ON `transactions` (`toAccountId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_categoryId` ON `transactions` (`categoryId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_recurringId` ON `transactions` (`recurringId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_smsHash` ON `transactions` (`smsHash`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `debts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `personName` TEXT NOT NULL, `type` TEXT NOT NULL, `amount` INTEGER NOT NULL, `dueDate` INTEGER, `note` TEXT, `isSettled` INTEGER NOT NULL, `settledDate` INTEGER, `createdAt` INTEGER NOT NULL)")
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
        db.execSQL("CREATE TABLE IF NOT EXISTS `group_expense_shares` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `groupExpenseId` INTEGER NOT NULL, `personName` TEXT NOT NULL, `amount` INTEGER NOT NULL, `isSettled` INTEGER NOT NULL, `settledTransactionId` INTEGER, FOREIGN KEY(`groupExpenseId`) REFERENCES `group_expenses`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , FOREIGN KEY(`settledTransactionId`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL )")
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
        db.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'eb8973e97c8439e5064d2ace3c3ab1ee')")
    }

    @Test
    fun `migration 15 to 16 preserves all existing data backfills legacy transfer fees and passes Room validation`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_15_16_test_${System.nanoTime()}.db"
        context.deleteDatabase(dbName)

        // 1. Create and populate an authentic v15 database on disk
        val openHelper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(15) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        createV15Schema(db)
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )

        val v15Db = openHelper.writableDatabase
        val now = 1_730_000_000_000L
        v15Db.execSQL("INSERT INTO accounts (id, name, type, initialBalance, color, icon, sortOrder, createdAt, updatedAt) VALUES (1, 'ملت', 'BANK', 5000000, 1, 'bank', 0, $now, $now)")
        v15Db.execSQL("INSERT INTO accounts (id, name, type, initialBalance, color, icon, sortOrder, createdAt, updatedAt) VALUES (2, 'سامان', 'BANK', 3000000, 2, 'bank', 1, $now, $now)")
        v15Db.execSQL("INSERT INTO categories (id, name, type, color, icon, isDefault, isFavorite, monthlyBudget, sortOrder, createdAt) VALUES (1, 'کارمزد', 'EXPENSE', 1, 'fee', 1, 0, 0, 0, $now)")
        v15Db.execSQL("INSERT INTO categories (id, name, type, color, icon, isDefault, isFavorite, monthlyBudget, sortOrder, createdAt) VALUES (2, 'خوراک', 'EXPENSE', 2, 'food', 1, 0, 0, 1, $now)")

        // Legacy SMS transfer (id=10) + its legacy SMS fee (id=11) + normal expense (id=12)
        v15Db.execSQL("INSERT INTO transactions (id, type, amount, accountId, toAccountId, categoryId, date, note, smsHash, createdAt, isBookmarked) VALUES (10, 'TRANSFER', 1000000, 1, 2, NULL, $now, 'کارت به کارت', 'legacy_tr_hash', $now, 0)")
        v15Db.execSQL("INSERT INTO transactions (id, type, amount, accountId, toAccountId, categoryId, date, note, smsHash, createdAt, isBookmarked) VALUES (11, 'EXPENSE', 7200, 1, NULL, 1, $now, 'کارمزد انتقال', 'legacy_tr_hash_fee', $now, 0)")
        v15Db.execSQL("INSERT INTO transactions (id, type, amount, accountId, toAccountId, categoryId, date, note, smsHash, createdAt, isBookmarked) VALUES (12, 'EXPENSE', 400000, 1, NULL, 2, $now, 'شام', NULL, $now, 1)")

        // Existing legacy debt (id=5)
        v15Db.execSQL("INSERT INTO debts (id, personName, type, amount, dueDate, note, isSettled, settledDate, createdAt) VALUES (5, 'فرهاد', 'OWED_TO_ME', 750000, NULL, 'قرض قدیمی', 0, NULL, $now)")

        // Existing group expense + share
        v15Db.execSQL("INSERT INTO group_expenses (id, transactionId, shareMode, createdAt) VALUES (3, 12, 'EQUAL', $now)")
        v15Db.execSQL("INSERT INTO group_expense_shares (id, groupExpenseId, personName, amount, isSettled, settledTransactionId) VALUES (4, 3, 'علی', 200000, 0, NULL)")
        openHelper.close()

        // 2. Open with Room v19 + MIGRATION_15_16 -> MIGRATION_16_17 -> MIGRATION_17_18 -> MIGRATION_18_19 (strictly validates migrated schema!)
        val migratedDb = Room.databaseBuilder(context, FinTrackDatabase::class.java, dbName)
            .addMigrations(
                FinTrackDatabase.MIGRATION_15_16,
                FinTrackDatabase.MIGRATION_16_17,
                FinTrackDatabase.MIGRATION_17_18,
                FinTrackDatabase.MIGRATION_18_19
            )
            .allowMainThreadQueries()
            .build()

        try {
            // Verify all existing records preserved
            val accounts = migratedDb.accountDao().getAll().first()
            assertEquals(2, accounts.size)

            val transfer = migratedDb.transactionDao().getByIdSync(10L)!!
            val fee = migratedDb.transactionDao().getByIdSync(11L)!!
            val expense = migratedDb.transactionDao().getByIdSync(12L)!!
            assertEquals(TransactionType.TRANSFER, transfer.type)
            assertNull(transfer.linkedTransferId)
            // Legacy fee MUST have linkedTransferId automatically backfilled to 10L!
            assertEquals(10L, fee.linkedTransferId)
            assertNull(expense.linkedTransferId)
            assertTrue(expense.isBookmarked)

            // Verify legacy debt preserved with null new link columns
            val legacyDebt = migratedDb.debtDao().getByIdSync(5L)!!
            assertEquals("فرهاد", legacyDebt.personName)
            assertEquals(DebtType.OWED_TO_ME, legacyDebt.type)
            assertEquals(750_000L, legacyDebt.amount)
            assertNull(legacyDebt.sourceTransactionId)
            assertNull(legacyDebt.settlementTransactionId)

            // Verify group expense & share preserved
            val group = migratedDb.groupExpenseDao().getByTransactionId(12L)!!
            assertEquals(1, group.shares.size)
            assertEquals("علی", group.shares.single().personName)

            // 3. Verify BackupManager round-trip preserves v16 linkedTransferId & debt links
            val backupManager = BackupManager(migratedDb)
            val json = backupManager.createBackupJson()
            assertTrue(backupManager.validateBackupDetailed(json) is BackupValidationResult.Valid)

            val restoreResult = backupManager.restoreBackupDetailed(json)
            assertTrue(restoreResult is BackupRestoreResult.Success)

            val restoredFee = migratedDb.transactionDao().getByIdSync(11L)!!
            assertEquals(10L, restoredFee.linkedTransferId)
            assertNotNull(migratedDb.debtDao().getByIdSync(5L))

            // 4. Verify BackupManager rejects dangling linkedTransferId
            val corruptedJson = json.replace("\"linkedTransferId\": 10", "\"linkedTransferId\": 99999")
            assertTrue(backupManager.validateBackupDetailed(corruptedJson) is BackupValidationResult.Invalid)
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }
}
