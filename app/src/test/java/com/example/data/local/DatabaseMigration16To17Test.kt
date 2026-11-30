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
import com.example.data.local.entity.GroupExpenseShareMode
import com.example.data.repository.GroupExpenseRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies authentic Room migration from v16 -> v17 (`MIGRATION_16_17`) against a real SQLite
 * database built from the exact exported v16 DDL (`16.json`):
 * 1. Room's strict `validateMigration` passes (columns, defaultValue, foreign keys, indices).
 * 2. All existing accounts, transactions, debts, group expenses, and shares are preserved intact.
 * 3. Pre-existing settled shares safely default `settlementTransactionOwned = false`, so editing
 *    or unsettling legacy shares NEVER deletes pre-existing user transactions.
 * 4. Backup/Restore preserves `settlementTransactionOwned`, remains backward-compatible with v16
 *    JSON lacking the field, and rejects invalid ownership flags on unsettled/unlinked shares.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DatabaseMigration16To17Test {

    private fun createV16Schema(db: SupportSQLiteDatabase) {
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
        db.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '29e59163e3b6d913e1ed65de08cbaa1e')")
    }

    @Test
    fun `migration 16 to 17 preserves records defaults legacy shares to non-owned and validates v17 backup`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_16_17_test_${System.nanoTime()}.db"
        context.deleteDatabase(dbName)

        // 1. Build authentic v16 database on disk with existing settled share
        val openHelper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(16) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        createV16Schema(db)
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )

        val v16Db = openHelper.writableDatabase
        val now = 1_732_000_000_000L
        v16Db.execSQL("INSERT INTO accounts (id, name, type, initialBalance, color, icon, sortOrder, createdAt, updatedAt) VALUES (1, 'ملت', 'BANK', 5000000, 1, 'bank', 0, $now, $now)")
        v16Db.execSQL("INSERT INTO categories (id, name, type, color, icon, isDefault, isFavorite, monthlyBudget, sortOrder, createdAt) VALUES (1, 'خوراک', 'EXPENSE', 1, 'food', 1, 0, 0, 0, $now)")
        v16Db.execSQL("INSERT INTO categories (id, name, type, color, icon, isDefault, isFavorite, monthlyBudget, sortOrder, createdAt) VALUES (2, 'درآمد', 'INCOME', 2, 'income', 1, 0, 0, 1, $now)")

        // Parent group expense tx (id=10) + pre-existing settled income tx (id=11)
        v16Db.execSQL("INSERT INTO transactions (id, type, amount, accountId, toAccountId, categoryId, date, note, smsHash, createdAt, isBookmarked, linkedTransferId) VALUES (10, 'EXPENSE', 600000, 1, NULL, 1, $now, 'شام', NULL, $now, 0, NULL)")
        v16Db.execSQL("INSERT INTO transactions (id, type, amount, accountId, toAccountId, categoryId, date, note, smsHash, createdAt, isBookmarked, linkedTransferId) VALUES (11, 'INCOME', 300000, 1, NULL, 2, $now, 'واریز حقوق/انتقال قبلی', NULL, $now, 0, NULL)")
        v16Db.execSQL("INSERT INTO group_expenses (id, transactionId, shareMode, createdAt) VALUES (5, 10, 'EQUAL', $now)")
        v16Db.execSQL("INSERT INTO group_expense_shares (id, groupExpenseId, personName, amount, isSettled, settledTransactionId) VALUES (7, 5, 'علی', 300000, 1, 11)")
        openHelper.close()

        // 2. Open with Room v19 + MIGRATION_16_17 -> MIGRATION_17_18 -> MIGRATION_18_19 (strict TableInfo validation runs here!)
        val migratedDb = Room.databaseBuilder(context, FinTrackDatabase::class.java, dbName)
            .addMigrations(
                FinTrackDatabase.MIGRATION_16_17,
                FinTrackDatabase.MIGRATION_17_18,
                FinTrackDatabase.MIGRATION_18_19
            )
            .allowMainThreadQueries()
            .build()

        try {
            val migratedShare = migratedDb.groupExpenseDao().getShareById(7L)!!
            assertEquals("علی", migratedShare.personName)
            assertEquals(300_000L, migratedShare.amount)
            assertTrue(migratedShare.isSettled)
            assertEquals(11L, migratedShare.settledTransactionId)
            // Legacy v16 rows MUST safely default to non-owned (false)
            assertFalse(migratedShare.settlementTransactionOwned)

            // Editing the legacy group share MUST NOT delete pre-existing transaction id=11
            val groupRepo = GroupExpenseRepository(migratedDb)
            groupRepo.updateGroupExpensePreservingSettlements(
                transactionId = 10L,
                shareMode = GroupExpenseShareMode.CUSTOM,
                shares = listOf("علی" to 350_000L)
            )
            val tx11AfterEdit = migratedDb.transactionDao().getByIdSync(11L)
            assertNotNull("Pre-existing v16 income transaction must never be auto-deleted", tx11AfterEdit)
            val reopenedShare = migratedDb.groupExpenseDao().getByTransactionId(10L)!!.shares.single()
            assertFalse(reopenedShare.isSettled)
            assertNull(reopenedShare.settledTransactionId)
            assertFalse(reopenedShare.settlementTransactionOwned)

            // 3. Create an owned settlement in v17 and verify BackupManager round-trip preserves ownership
            groupRepo.settleShare(
                shareId = reopenedShare.id,
                incomeAccountId = 1L,
                categoryId = 2L
            )
            val ownedShare = migratedDb.groupExpenseDao().getByTransactionId(10L)!!.shares.single()
            assertTrue(ownedShare.settlementTransactionOwned)
            assertNotNull(ownedShare.settledTransactionId)

            val backupManager = BackupManager(migratedDb)
            val v17Json = backupManager.createBackupJson()
            assertTrue(backupManager.validateBackupDetailed(v17Json) is BackupValidationResult.Valid)
            assertTrue(backupManager.restoreBackupDetailed(v17Json) is BackupRestoreResult.Success)

            val restoredShare = migratedDb.groupExpenseDao().getByTransactionId(10L)!!.shares.single()
            assertTrue(restoredShare.settlementTransactionOwned)
            assertEquals(ownedShare.settledTransactionId, restoredShare.settledTransactionId)
            assertEquals(3, migratedDb.transactionDao().getAll().first().size)

            // 4. Legacy v16-style JSON without `settlementTransactionOwned` must validate and default to false
            val legacyStyleJson = v17Json
                .replace("\"settlementTransactionOwned\": true", "")
                .replace("\"databaseSchemaVersion\": ${FinTrackDatabase.DATABASE_VERSION}", "\"databaseSchemaVersion\": 16")
                .replace(",\n      \n", "\n")
                .replace(",\r\n      \r\n", "\r\n")
            // Clean trailing comma before } if present
            val normalizedLegacyJson = legacyStyleJson.replace(Regex(",\\s*\\}"), "\n    }")
            assertTrue(
                "Legacy v16 backup JSON without settlementTransactionOwned must remain valid",
                backupManager.validateBackupDetailed(normalizedLegacyJson) is BackupValidationResult.Valid
            )
            assertTrue(backupManager.restoreBackupDetailed(normalizedLegacyJson) is BackupRestoreResult.Success)
            val legacyRestoredShare = migratedDb.groupExpenseDao().getByTransactionId(10L)!!.shares.single()
            assertFalse(legacyRestoredShare.settlementTransactionOwned)

            // 5. Corrupted backup marking settlementTransactionOwned=true on an unsettled share must be rejected
            val corruptedOwnershipJson = v17Json.replace("\"isSettled\": true", "\"isSettled\": false")
            assertTrue(
                backupManager.validateBackupDetailed(corruptedOwnershipJson) is BackupValidationResult.Invalid
            )
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }
}
