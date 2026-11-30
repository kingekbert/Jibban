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
import com.example.data.local.entity.AccountBalanceSnapshotEntity
import com.example.data.local.entity.TransactionEntity
import com.example.data.local.entity.TransactionType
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
 * Verifies authentic Room migration from v18 -> v19 (`MIGRATION_18_19`) against a real SQLite
 * database built from the exact exported v18 DDL (`18.json`):
 * 1. Room's strict `validateMigration` passes (columns, FKs, unique indices on `transactions.smsHash`
 *    and `account_balance_snapshots(accountId, smsHash)`).
 * 2. Legacy duplicate `transactions.smsHash` rows are deduplicated non-destructively (both rows
 *    preserved; secondary row's `smsHash` cleared to NULL) and blank/whitespace `smsHash` values
 *    are normalized to NULL.
 * 3. Legacy duplicate `account_balance_snapshots(accountId, smsHash)` rows are deduplicated keeping
 *    the newest row (`MAX(id)`), and blank snapshot hashes are removed.
 * 4. DB-level UNIQUE indices reject future duplicate `transactions.smsHash` and duplicate
 *    `account_balance_snapshots(accountId, smsHash)`, while allowing multiple NULL `smsHash` rows.
 * 5. BackupManager v19 round-trip succeeds and rejects corrupted backups with duplicate `smsHash`
 *    or duplicate/negative snapshots.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DatabaseMigration18To19Test {

    private fun createV18Schema(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `accounts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `type` TEXT NOT NULL, `initialBalance` INTEGER NOT NULL, `color` INTEGER NOT NULL, `icon` TEXT NOT NULL, `cardNumber` TEXT, `shabaNumber` TEXT, `cardExpiry` TEXT, `logoResName` TEXT, `logoImage` TEXT, `sortOrder` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `categories` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `type` TEXT NOT NULL, `color` INTEGER NOT NULL, `icon` TEXT NOT NULL, `isDefault` INTEGER NOT NULL, `isFavorite` INTEGER NOT NULL, `monthlyBudget` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `transactions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `type` TEXT NOT NULL, `amount` INTEGER NOT NULL, `accountId` INTEGER, `toAccountId` INTEGER, `categoryId` INTEGER, `date` INTEGER NOT NULL, `note` TEXT, `smsHash` TEXT, `recurringId` INTEGER, `executedForDate` INTEGER, `createdAt` INTEGER NOT NULL, `isBookmarked` INTEGER NOT NULL, `linkedTransferId` INTEGER, FOREIGN KEY(`accountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL , FOREIGN KEY(`toAccountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL , FOREIGN KEY(`categoryId`) REFERENCES `categories`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL , FOREIGN KEY(`linkedTransferId`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL )")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_accountId` ON `transactions` (`accountId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_toAccountId` ON `transactions` (`toAccountId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_categoryId` ON `transactions` (`categoryId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_recurringId` ON `transactions` (`recurringId`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_transactions_recurringId_executedForDate` ON `transactions` (`recurringId`, `executedForDate`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_smsHash` ON `transactions` (`smsHash`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_linkedTransferId` ON `transactions` (`linkedTransferId`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `debts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `personName` TEXT NOT NULL, `type` TEXT NOT NULL, `amount` INTEGER NOT NULL, `dueDate` INTEGER, `note` TEXT, `isSettled` INTEGER NOT NULL, `settledDate` INTEGER, `createdAt` INTEGER NOT NULL, `sourceTransactionId` INTEGER, `settlementTransactionId` INTEGER, FOREIGN KEY(`sourceTransactionId`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL , FOREIGN KEY(`settlementTransactionId`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL )")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_debts_sourceTransactionId` ON `debts` (`sourceTransactionId`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_debts_settlementTransactionId` ON `debts` (`settlementTransactionId`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `sms_patterns` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `accountIdentifier` TEXT NOT NULL, `sampleSms` TEXT NOT NULL, `extractedFields` TEXT NOT NULL, `bankName` TEXT, `isActive` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `cheques` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `sayadNumber` TEXT NOT NULL, `type` TEXT NOT NULL, `amount` INTEGER NOT NULL, `dueDate` INTEGER NOT NULL, `issueDate` INTEGER, `partyName` TEXT NOT NULL, `bankName` TEXT NOT NULL, `accountId` INTEGER, `status` TEXT NOT NULL, `note` TEXT, `clearedDate` INTEGER, `createdAt` INTEGER NOT NULL, `clearedTransactionId` INTEGER, FOREIGN KEY(`accountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL , FOREIGN KEY(`clearedTransactionId`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL )")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_cheques_accountId` ON `cheques` (`accountId`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_cheques_clearedTransactionId` ON `cheques` (`clearedTransactionId`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS `recurring_transactions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `type` TEXT NOT NULL, `amount` INTEGER NOT NULL, `accountId` INTEGER NOT NULL, `toAccountId` INTEGER, `categoryId` INTEGER, `period` TEXT NOT NULL, `startDate` INTEGER NOT NULL, `nextDueDate` INTEGER NOT NULL, `lastExecutedDate` INTEGER, `isInstallment` INTEGER NOT NULL, `totalInstallments` INTEGER, `paidInstallments` INTEGER NOT NULL, `isActive` INTEGER NOT NULL, `note` TEXT, `createdAt` INTEGER NOT NULL, `anchorDay` INTEGER, FOREIGN KEY(`accountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , FOREIGN KEY(`toAccountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL , FOREIGN KEY(`categoryId`) REFERENCES `categories`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL )")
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
        db.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'fcb8f9216279650a690fcb30a4efdf8a')")
    }

    @Test
    fun `migration 18 to 19 deduplicates smsHash and snapshots non-destructively enforces unique indices and validates backups`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_18_19_test_${System.nanoTime()}.db"
        context.deleteDatabase(dbName)

        val openHelper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(18) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        createV18Schema(db)
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )

        val v18Db = openHelper.writableDatabase
        val now = 1_740_000_000_000L
        v18Db.execSQL("INSERT INTO accounts (id, name, type, initialBalance, color, icon, sortOrder, createdAt, updatedAt) VALUES (1, 'بانک ملت', 'BANK', 5000000, 1, 'bank', 0, $now, $now)")
        v18Db.execSQL("INSERT INTO categories (id, name, type, color, icon, isDefault, isFavorite, monthlyBudget, sortOrder, createdAt) VALUES (1, 'خوراک', 'EXPENSE', 1, 'food', 1, 0, 0, 0, $now)")

        // Duplicate smsHash rows + blank/whitespace smsHash rows
        v18Db.execSQL("INSERT INTO transactions (id, type, amount, accountId, toAccountId, categoryId, date, note, smsHash, recurringId, executedForDate, createdAt, isBookmarked, linkedTransferId) VALUES (10, 'EXPENSE', 250000, 1, NULL, 1, $now, 'اولین ثبت', 'dup_sms_hash_v18', NULL, NULL, $now, 0, NULL)")
        v18Db.execSQL("INSERT INTO transactions (id, type, amount, accountId, toAccountId, categoryId, date, note, smsHash, recurringId, executedForDate, createdAt, isBookmarked, linkedTransferId) VALUES (11, 'EXPENSE', 250000, 1, NULL, 1, $now, 'ثبت تکراری قدیمی', 'dup_sms_hash_v18', NULL, NULL, $now, 0, NULL)")
        v18Db.execSQL("INSERT INTO transactions (id, type, amount, accountId, toAccountId, categoryId, date, note, smsHash, recurringId, executedForDate, createdAt, isBookmarked, linkedTransferId) VALUES (12, 'EXPENSE', 100000, 1, NULL, 1, $now, 'هش خالی', '', NULL, NULL, $now, 0, NULL)")
        v18Db.execSQL("INSERT INTO transactions (id, type, amount, accountId, toAccountId, categoryId, date, note, smsHash, recurringId, executedForDate, createdAt, isBookmarked, linkedTransferId) VALUES (13, 'EXPENSE', 150000, 1, NULL, 1, $now, 'هش فاصله', '   ', NULL, NULL, $now, 0, NULL)")

        // Duplicate snapshots for same (accountId, smsHash) + blank hash snapshot
        v18Db.execSQL("INSERT INTO account_balance_snapshots (id, accountId, smsDate, balance, smsHash) VALUES (1, 1, $now, 4500000, 'snap_dup')")
        v18Db.execSQL("INSERT INTO account_balance_snapshots (id, accountId, smsDate, balance, smsHash) VALUES (2, 1, ${now + 1000}, 4250000, 'snap_dup')")
        v18Db.execSQL("INSERT INTO account_balance_snapshots (id, accountId, smsDate, balance, smsHash) VALUES (3, 1, $now, 4000000, '  ')")
        openHelper.close()

        // Open with Room v19 + MIGRATION_18_19 (strict schema & index validation runs here)
        val migratedDb = Room.databaseBuilder(context, FinTrackDatabase::class.java, dbName)
            .addMigrations(FinTrackDatabase.MIGRATION_18_19)
            .allowMainThreadQueries()
            .build()

        try {
            // 1. Both duplicate transactions preserved; secondary row's smsHash nulled non-destructively
            val tx10 = migratedDb.transactionDao().getByIdSync(10L)
            val tx11 = migratedDb.transactionDao().getByIdSync(11L)
            val tx12 = migratedDb.transactionDao().getByIdSync(12L)
            val tx13 = migratedDb.transactionDao().getByIdSync(13L)
            assertNotNull(tx10)
            assertNotNull(tx11)
            assertNotNull(tx12)
            assertNotNull(tx13)
            assertEquals("dup_sms_hash_v18", tx10!!.smsHash)
            assertNull("Secondary duplicate smsHash must be cleared non-destructively", tx11!!.smsHash)
            assertNull("Blank smsHash must be normalized to NULL", tx12!!.smsHash)
            assertNull("Whitespace smsHash must be normalized to NULL", tx13!!.smsHash)

            // 2. Duplicate snapshots deduplicated keeping MAX(id); blank snapshot removed
            val snapshots = migratedDb.accountBalanceSnapshotDao().getListByAccountId(1L)
            assertEquals(1, snapshots.size)
            assertEquals(2L, snapshots.single().id)
            assertEquals(4_250_000L, snapshots.single().balance)
            assertEquals("snap_dup", snapshots.single().smsHash)

            // 3. DB-level UNIQUE index rejects duplicate non-null smsHash on transactions
            try {
                migratedDb.transactionDao().insert(
                    TransactionEntity(
                        type = TransactionType.EXPENSE,
                        amount = 300_000L,
                        accountId = 1L,
                        categoryId = 1L,
                        date = now,
                        smsHash = "dup_sms_hash_v18"
                    )
                )
                fail("Expected SQLiteConstraintException on duplicate transactions.smsHash")
            } catch (_: SQLiteConstraintException) {
                // Expected
            }

            // Multiple NULL smsHash manual transactions remain allowed
            val manualId = migratedDb.transactionDao().insert(
                TransactionEntity(
                    type = TransactionType.EXPENSE,
                    amount = 50_000L,
                    accountId = 1L,
                    categoryId = 1L,
                    date = now,
                    smsHash = null
                )
            )
            assertTrue(manualId > 0L)

            // 4. DB-level UNIQUE index rejects duplicate (accountId, smsHash) snapshot
            try {
                migratedDb.accountBalanceSnapshotDao().insert(
                    AccountBalanceSnapshotEntity(
                        accountId = 1L,
                        smsDate = now + 2000L,
                        balance = 4_100_000L,
                        smsHash = "snap_dup"
                    )
                )
                fail("Expected SQLiteConstraintException on duplicate account_balance_snapshots(accountId, smsHash)")
            } catch (_: SQLiteConstraintException) {
                // Expected
            }

            // 5. BackupManager v19 round-trip succeeds & rejects duplicate smsHash/snapshot backups
            val backupManager = BackupManager(migratedDb)
            val validJson = backupManager.createBackupJson()
            assertTrue(backupManager.validateBackupDetailed(validJson) is BackupValidationResult.Valid)
            assertTrue(backupManager.restoreBackupDetailed(validJson) is BackupRestoreResult.Success)
            assertEquals(5, migratedDb.transactionDao().getAll().first().size)

            // Corrupt backup by assigning duplicate smsHash to tx 11
            val dupTxHashJson = validJson.replace("\"note\": \"ثبت تکراری قدیمی\"", "\"note\": \"ثبت تکراری قدیمی\", \"smsHash\": \"dup_sms_hash_v18\"")
            assertTrue(
                "Backup with duplicate transactions.smsHash must be rejected",
                backupManager.validateBackupDetailed(dupTxHashJson) is BackupValidationResult.Invalid
            )

            // Corrupt backup with negative snapshot balance
            val negativeSnapJson = validJson.replace("\"balance\": 4250000", "\"balance\": -100")
            assertTrue(
                "Backup with negative snapshot balance must be rejected",
                backupManager.validateBackupDetailed(negativeSnapJson) is BackupValidationResult.Invalid
            )
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }
}
