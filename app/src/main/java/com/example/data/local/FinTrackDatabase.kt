package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.data.local.dao.AccountDao
import com.example.data.local.dao.CategoryDao
import com.example.data.local.dao.TransactionDao
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.CategoryEntity
import com.example.data.local.entity.TransactionEntity
import com.example.util.Constants

@Database(
    entities = [
        AccountEntity::class,
        CategoryEntity::class,
        TransactionEntity::class,
        com.example.data.local.entity.DebtEntity::class,
        com.example.data.local.entity.SmsPatternEntity::class,
        com.example.data.local.entity.ChequeEntity::class,
        com.example.data.local.entity.RecurringTransactionEntity::class,
        com.example.data.local.entity.SavingsGoalEntity::class,
        com.example.data.local.entity.SavingsGoalEntryEntity::class,
        com.example.data.local.entity.GroupExpenseEntity::class,
        com.example.data.local.entity.GroupExpenseShareEntity::class,
        com.example.data.local.entity.AccountSmsSenderEntity::class,
        com.example.data.local.entity.AccountBalanceSnapshotEntity::class,
        com.example.data.local.entity.AccountBalanceAdjustmentEntity::class
    ],
    version = FinTrackDatabase.DATABASE_VERSION,
    exportSchema = true
)
abstract class FinTrackDatabase : RoomDatabase() {

    abstract fun accountDao(): AccountDao
    abstract fun categoryDao(): CategoryDao
    abstract fun transactionDao(): TransactionDao
    abstract fun debtDao(): com.example.data.local.dao.DebtDao
    abstract fun smsPatternDao(): com.example.data.local.dao.SmsPatternDao
    abstract fun chequeDao(): com.example.data.local.dao.ChequeDao
    abstract fun recurringDao(): com.example.data.local.dao.RecurringDao
    abstract fun savingsGoalDao(): com.example.data.local.dao.SavingsGoalDao
    abstract fun groupExpenseDao(): com.example.data.local.dao.GroupExpenseDao
    abstract fun accountSmsSenderDao(): com.example.data.local.dao.AccountSmsSenderDao
    abstract fun accountBalanceSnapshotDao(): com.example.data.local.dao.AccountBalanceSnapshotDao
    abstract fun accountBalanceAdjustmentDao(): com.example.data.local.dao.AccountBalanceAdjustmentDao

    companion object {
        const val DATABASE_VERSION = 19

        @Volatile
        private var INSTANCE: FinTrackDatabase? = null

        val MIGRATION_4_5 = object : androidx.room.migration.Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE categories ADD COLUMN isFavorite INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE accounts ADD COLUMN logoResName TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE accounts ADD COLUMN logoImage TEXT DEFAULT NULL")
            }
        }

        val MIGRATION_5_6 = object : androidx.room.migration.Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE accounts ADD COLUMN sortOrder INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_6_7 = object : androidx.room.migration.Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE categories ADD COLUMN monthlyBudget INTEGER NOT NULL DEFAULT 0")

                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `cheques` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `sayadNumber` TEXT NOT NULL,
                        `type` TEXT NOT NULL,
                        `amount` INTEGER NOT NULL,
                        `dueDate` INTEGER NOT NULL,
                        `issueDate` INTEGER,
                        `partyName` TEXT NOT NULL,
                        `bankName` TEXT NOT NULL,
                        `accountId` INTEGER,
                        `status` TEXT NOT NULL,
                        `note` TEXT,
                        `clearedDate` INTEGER,
                        `createdAt` INTEGER NOT NULL
                    )
                """.trimIndent())

                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `recurring_transactions` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `title` TEXT NOT NULL,
                        `type` TEXT NOT NULL,
                        `amount` INTEGER NOT NULL,
                        `accountId` INTEGER NOT NULL,
                        `toAccountId` INTEGER,
                        `categoryId` INTEGER,
                        `period` TEXT NOT NULL,
                        `startDate` INTEGER NOT NULL,
                        `nextDueDate` INTEGER NOT NULL,
                        `lastExecutedDate` INTEGER,
                        `isInstallment` INTEGER NOT NULL,
                        `totalInstallments` INTEGER,
                        `paidInstallments` INTEGER NOT NULL,
                        `isActive` INTEGER NOT NULL,
                        `note` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        FOREIGN KEY(`accountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                        FOREIGN KEY(`toAccountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL,
                        FOREIGN KEY(`categoryId`) REFERENCES `categories`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL
                    )
                """.trimIndent())

                db.execSQL("CREATE INDEX IF NOT EXISTS `index_recurring_transactions_accountId` ON `recurring_transactions` (`accountId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_recurring_transactions_toAccountId` ON `recurring_transactions` (`toAccountId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_recurring_transactions_categoryId` ON `recurring_transactions` (`categoryId`)")

                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `savings_goals` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `title` TEXT NOT NULL,
                        `targetAmount` INTEGER NOT NULL,
                        `currentAmount` INTEGER NOT NULL,
                        `targetDate` INTEGER,
                        `color` INTEGER NOT NULL,
                        `icon` TEXT NOT NULL,
                        `isCompleted` INTEGER NOT NULL,
                        `note` TEXT,
                        `createdAt` INTEGER NOT NULL
                    )
                """.trimIndent())
            }
        }

        val MIGRATION_7_8 = object : androidx.room.migration.Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. Rename legacy savings_goals first so savings_goal_entries FK references
                //    the new savings_goals table directly and DROP TABLE never violates PRAGMA foreign_keys = ON.
                db.execSQL("ALTER TABLE `savings_goals` RENAME TO `savings_goals_old`")

                // 2. Recreate savings_goals table without currentAmount column
                db.execSQL("""
                    CREATE TABLE `savings_goals` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `title` TEXT NOT NULL,
                        `targetAmount` INTEGER NOT NULL,
                        `targetDate` INTEGER,
                        `color` INTEGER NOT NULL,
                        `icon` TEXT NOT NULL,
                        `isCompleted` INTEGER NOT NULL,
                        `note` TEXT,
                        `createdAt` INTEGER NOT NULL
                    )
                """.trimIndent())
                db.execSQL("""
                    INSERT INTO `savings_goals` (`id`, `title`, `targetAmount`, `targetDate`, `color`, `icon`, `isCompleted`, `note`, `createdAt`)
                    SELECT `id`, `title`, `targetAmount`, `targetDate`, `color`, `icon`, `isCompleted`, `note`, `createdAt`
                    FROM `savings_goals_old`
                """.trimIndent())

                // 3. Create savings_goal_entries table referencing the new savings_goals table
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `savings_goal_entries` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `goalId` INTEGER NOT NULL,
                        `transactionId` INTEGER,
                        `amount` INTEGER NOT NULL,
                        `type` TEXT NOT NULL,
                        `date` INTEGER NOT NULL,
                        FOREIGN KEY(`goalId`) REFERENCES `savings_goals`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                        FOREIGN KEY(`transactionId`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_savings_goal_entries_goalId` ON `savings_goal_entries` (`goalId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_savings_goal_entries_transactionId` ON `savings_goal_entries` (`transactionId`)")

                // 4. Migrate existing positive currentAmount into initial deposit entries
                db.execSQL("""
                    INSERT INTO `savings_goal_entries` (`goalId`, `transactionId`, `amount`, `type`, `date`)
                    SELECT `id`, NULL, `currentAmount`, 'DEPOSIT', `createdAt`
                    FROM `savings_goals_old` WHERE `currentAmount` > 0
                """.trimIndent())

                // 5. Drop unreferenced legacy table
                db.execSQL("DROP TABLE `savings_goals_old`")

                // 6. Add recurringId and executedForDate to transactions table
                db.execSQL("ALTER TABLE `transactions` ADD COLUMN `recurringId` INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE `transactions` ADD COLUMN `executedForDate` INTEGER DEFAULT NULL")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_recurringId` ON `transactions` (`recurringId`)")
            }
        }

        val MIGRATION_8_9 = object : androidx.room.migration.Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `group_expenses` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `transactionId` INTEGER NOT NULL,
                        `shareMode` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        FOREIGN KEY(`transactionId`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_group_expenses_transactionId` ON `group_expenses` (`transactionId`)")

                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `group_expense_shares` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `groupExpenseId` INTEGER NOT NULL,
                        `personName` TEXT NOT NULL,
                        `amount` INTEGER NOT NULL,
                        `isSettled` INTEGER NOT NULL,
                        `settledTransactionId` INTEGER,
                        FOREIGN KEY(`groupExpenseId`) REFERENCES `group_expenses`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                        FOREIGN KEY(`settledTransactionId`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_group_expense_shares_groupExpenseId` ON `group_expense_shares` (`groupExpenseId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_group_expense_shares_settledTransactionId` ON `group_expense_shares` (`settledTransactionId`)")
            }
        }

        val MIGRATION_9_10 = object : androidx.room.migration.Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `account_sms_senders` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `accountId` INTEGER NOT NULL,
                        `address` TEXT NOT NULL,
                        FOREIGN KEY(`accountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_account_sms_senders_accountId` ON `account_sms_senders` (`accountId`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_account_sms_senders_accountId_address` ON `account_sms_senders` (`accountId`, `address`)")
            }
        }

        val MIGRATION_10_11 = object : androidx.room.migration.Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `account_balance_snapshots` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `accountId` INTEGER NOT NULL,
                        `smsDate` INTEGER NOT NULL,
                        `balance` INTEGER NOT NULL,
                        `smsHash` TEXT NOT NULL,
                        FOREIGN KEY(`accountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_account_balance_snapshots_accountId` ON `account_balance_snapshots` (`accountId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_account_balance_snapshots_accountId_smsDate` ON `account_balance_snapshots` (`accountId`, `smsDate`)")
            }
        }

        val MIGRATION_11_12 = object : androidx.room.migration.Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `transactions` ADD COLUMN `isBookmarked` INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_12_13 = object : androidx.room.migration.Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_smsHash` ON `transactions` (`smsHash`)")
            }
        }

        val MIGRATION_13_14 = object : androidx.room.migration.Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `account_balance_adjustments` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `accountId` INTEGER NOT NULL,
                        `amount` INTEGER NOT NULL,
                        `date` INTEGER NOT NULL,
                        `note` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        FOREIGN KEY(`accountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_account_balance_adjustments_accountId` ON `account_balance_adjustments` (`accountId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_account_balance_adjustments_accountId_date` ON `account_balance_adjustments` (`accountId`, `date`)")
            }
        }

        val MIGRATION_14_15 = object : androidx.room.migration.Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `categories` ADD COLUMN `sortOrder` INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_15_16 = object : androidx.room.migration.Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. Add explicit linkedTransferId column + FK + index to transactions
                db.execSQL(
                    "ALTER TABLE `transactions` ADD COLUMN `linkedTransferId` INTEGER DEFAULT NULL " +
                        "REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_transactions_linkedTransferId` " +
                        "ON `transactions` (`linkedTransferId`)"
                )

                // Backfill linkedTransferId for legacy SMS transfer fee transactions where unambiguous
                db.execSQL(
                    """
                    UPDATE `transactions`
                    SET `linkedTransferId` = (
                        SELECT parent.`id`
                        FROM `transactions` AS parent
                        WHERE parent.`type` = 'TRANSFER'
                          AND parent.`smsHash` IS NOT NULL
                          AND parent.`smsHash` != ''
                          AND `transactions`.`smsHash` = parent.`smsHash` || '_fee'
                          AND `transactions`.`accountId` = parent.`accountId`
                        LIMIT 1
                    )
                    WHERE `type` = 'EXPENSE'
                      AND `linkedTransferId` IS NULL
                      AND `smsHash` IS NOT NULL
                      AND `smsHash` LIKE '%\_fee' ESCAPE '\'
                    """.trimIndent()
                )

                // 2. Recreate debts table with sourceTransactionId & settlementTransactionId FKs + unique indices
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `debts_new` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `personName` TEXT NOT NULL,
                        `type` TEXT NOT NULL,
                        `amount` INTEGER NOT NULL,
                        `dueDate` INTEGER,
                        `note` TEXT,
                        `isSettled` INTEGER NOT NULL,
                        `settledDate` INTEGER,
                        `createdAt` INTEGER NOT NULL,
                        `sourceTransactionId` INTEGER,
                        `settlementTransactionId` INTEGER,
                        FOREIGN KEY(`sourceTransactionId`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL,
                        FOREIGN KEY(`settlementTransactionId`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `debts_new` (
                        `id`, `personName`, `type`, `amount`, `dueDate`, `note`,
                        `isSettled`, `settledDate`, `createdAt`, `sourceTransactionId`, `settlementTransactionId`
                    )
                    SELECT
                        `id`, `personName`, `type`, `amount`, `dueDate`, `note`,
                        `isSettled`, `settledDate`, `createdAt`, NULL, NULL
                    FROM `debts`
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `debts`")
                db.execSQL("ALTER TABLE `debts_new` RENAME TO `debts`")
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_debts_sourceTransactionId` " +
                        "ON `debts` (`sourceTransactionId`)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_debts_settlementTransactionId` " +
                        "ON `debts` (`settlementTransactionId`)"
                )
            }
        }

        val MIGRATION_16_17 = object : androidx.room.migration.Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Default to 0 (false) for all pre-existing shares so legacy external
                // settlement references are never misclassified as owned or auto-deleted.
                db.execSQL(
                    "ALTER TABLE `group_expense_shares` " +
                        "ADD COLUMN `settlementTransactionOwned` INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        val MIGRATION_17_18 = object : androidx.room.migration.Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. Safely clear duplicate executedForDate markers on legacy transactions (without deleting any user data)
                //    before creating the DB-level composite unique index on (recurringId, executedForDate).
                db.execSQL(
                    """
                    UPDATE `transactions`
                    SET `executedForDate` = NULL
                    WHERE `recurringId` IS NOT NULL
                      AND `executedForDate` IS NOT NULL
                      AND `id` NOT IN (
                          SELECT MIN(`id`)
                          FROM `transactions`
                          WHERE `recurringId` IS NOT NULL AND `executedForDate` IS NOT NULL
                          GROUP BY `recurringId`, `executedForDate`
                      )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_transactions_recurringId_executedForDate` " +
                        "ON `transactions` (`recurringId`, `executedForDate`)"
                )

                // 2. Add anchorDay column to recurring_transactions for drift-free Jalali month-end/leap-year recurrence
                db.execSQL(
                    "ALTER TABLE `recurring_transactions` ADD COLUMN `anchorDay` INTEGER DEFAULT NULL"
                )

                // 3. Recreate cheques table with explicit clearedTransactionId and foreign keys to accounts & transactions,
                //    preserving all existing cheques and nullifying any dangling legacy accountId references.
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `cheques_new` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `sayadNumber` TEXT NOT NULL,
                        `type` TEXT NOT NULL,
                        `amount` INTEGER NOT NULL,
                        `dueDate` INTEGER NOT NULL,
                        `issueDate` INTEGER,
                        `partyName` TEXT NOT NULL,
                        `bankName` TEXT NOT NULL,
                        `accountId` INTEGER,
                        `status` TEXT NOT NULL,
                        `note` TEXT,
                        `clearedDate` INTEGER,
                        `createdAt` INTEGER NOT NULL,
                        `clearedTransactionId` INTEGER,
                        FOREIGN KEY(`accountId`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL,
                        FOREIGN KEY(`clearedTransactionId`) REFERENCES `transactions`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `cheques_new` (
                        `id`, `sayadNumber`, `type`, `amount`, `dueDate`, `issueDate`,
                        `partyName`, `bankName`, `accountId`, `status`, `note`,
                        `clearedDate`, `createdAt`, `clearedTransactionId`
                    )
                    SELECT
                        `id`, `sayadNumber`, `type`, `amount`, `dueDate`, `issueDate`,
                        `partyName`, `bankName`,
                        CASE
                            WHEN `accountId` IS NOT NULL AND EXISTS (SELECT 1 FROM `accounts` WHERE `accounts`.`id` = `cheques`.`accountId`)
                            THEN `accountId`
                            ELSE NULL
                        END,
                        `status`, `note`, `clearedDate`, `createdAt`, NULL
                    FROM `cheques`
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `cheques`")
                db.execSQL("ALTER TABLE `cheques_new` RENAME TO `cheques`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_cheques_accountId` ON `cheques` (`accountId`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_cheques_clearedTransactionId` ON `cheques` (`clearedTransactionId`)")
            }
        }

        val MIGRATION_18_19 = object : androidx.room.migration.Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. Normalize blank/whitespace smsHash values to NULL (SQLite allows multiple NULLs in UNIQUE index)
                db.execSQL(
                    "UPDATE `transactions` SET `smsHash` = NULL " +
                        "WHERE `smsHash` IS NOT NULL AND TRIM(`smsHash`) = ''"
                )
                // Trim surrounding whitespace on non-empty smsHash values
                db.execSQL(
                    "UPDATE `transactions` SET `smsHash` = TRIM(`smsHash`) " +
                        "WHERE `smsHash` IS NOT NULL AND `smsHash` != TRIM(`smsHash`)"
                )
                // 2. Non-destructively clear smsHash on any secondary legacy duplicate rows (keeping earliest MIN(id))
                //    so zero existing financial transactions are ever deleted during migration.
                db.execSQL(
                    """
                    UPDATE `transactions`
                    SET `smsHash` = NULL
                    WHERE `smsHash` IS NOT NULL
                      AND `id` NOT IN (
                          SELECT MIN(`id`)
                          FROM `transactions`
                          WHERE `smsHash` IS NOT NULL
                          GROUP BY `smsHash`
                      )
                    """.trimIndent()
                )
                db.execSQL("DROP INDEX IF EXISTS `index_transactions_smsHash`")
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_transactions_smsHash` " +
                        "ON `transactions` (`smsHash`)"
                )

                // 3. Remove invalid blank/whitespace smsHash snapshots, trim valid hashes, and deduplicate
                //    account_balance_snapshots per (accountId, smsHash) keeping latest row MAX(id)
                //    before creating the DB-level composite UNIQUE index.
                db.execSQL(
                    "DELETE FROM `account_balance_snapshots` " +
                        "WHERE `smsHash` IS NULL OR TRIM(`smsHash`) = ''"
                )
                db.execSQL(
                    "UPDATE `account_balance_snapshots` SET `smsHash` = TRIM(`smsHash`) " +
                        "WHERE `smsHash` != TRIM(`smsHash`)"
                )
                db.execSQL(
                    """
                    DELETE FROM `account_balance_snapshots`
                    WHERE `id` NOT IN (
                        SELECT MAX(`id`)
                        FROM `account_balance_snapshots`
                        GROUP BY `accountId`, `smsHash`
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_account_balance_snapshots_accountId_smsHash` " +
                        "ON `account_balance_snapshots` (`accountId`, `smsHash`)"
                )
            }
        }

        fun getInstance(context: Context): FinTrackDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    FinTrackDatabase::class.java,
                    Constants.DATABASE_NAME
                )
                .addMigrations(
                    MIGRATION_4_5,
                    MIGRATION_5_6,
                    MIGRATION_6_7,
                    MIGRATION_7_8,
                    MIGRATION_8_9,
                    MIGRATION_9_10,
                    MIGRATION_10_11,
                    MIGRATION_11_12,
                    MIGRATION_12_13,
                    MIGRATION_13_14,
                    MIGRATION_14_15,
                    MIGRATION_15_16,
                    MIGRATION_16_17,
                    MIGRATION_17_18,
                    MIGRATION_18_19
                )
                .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
