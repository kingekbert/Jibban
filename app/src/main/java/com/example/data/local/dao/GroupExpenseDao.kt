package com.example.data.local.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.example.data.local.entity.GroupExpenseEntity
import com.example.data.local.entity.GroupExpenseShareEntity
import com.example.data.local.relation.GroupExpenseWithShares
import kotlinx.coroutines.flow.Flow

@Dao
interface GroupExpenseDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertGroupExpense(groupExpense: GroupExpenseEntity): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertShares(shares: List<GroupExpenseShareEntity>): List<Long>

    @Update
    suspend fun updateShare(share: GroupExpenseShareEntity)

    @Delete
    suspend fun deleteGroupExpense(groupExpense: GroupExpenseEntity)

    @Query("DELETE FROM group_expenses WHERE transactionId = :transactionId")
    suspend fun deleteByTransactionId(transactionId: Long)

    @Query("UPDATE group_expense_shares SET isSettled = 0, settledTransactionId = NULL, settlementTransactionOwned = 0 WHERE settledTransactionId = :transactionId")
    suspend fun unsettleSharesByTransactionId(transactionId: Long): Int

    @Transaction
    @Query("SELECT * FROM group_expenses ORDER BY createdAt DESC")
    fun getAllWithShares(): Flow<List<GroupExpenseWithShares>>

    @Transaction
    @Query("SELECT * FROM group_expenses ORDER BY createdAt ASC")
    suspend fun getAllWithSharesList(): List<GroupExpenseWithShares>

    @Transaction
    @Query("SELECT * FROM group_expenses WHERE transactionId = :transactionId LIMIT 1")
    suspend fun getByTransactionId(transactionId: Long): GroupExpenseWithShares?

    @Transaction
    @Query("SELECT * FROM group_expenses WHERE transactionId = :transactionId LIMIT 1")
    fun observeByTransactionId(transactionId: Long): Flow<GroupExpenseWithShares?>

    @Transaction
    @Query("SELECT * FROM group_expenses WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): GroupExpenseWithShares?

    @Query("SELECT * FROM group_expense_shares WHERE id = :shareId LIMIT 1")
    suspend fun getShareById(shareId: Long): GroupExpenseShareEntity?

    @Query("SELECT * FROM group_expense_shares WHERE settledTransactionId = :transactionId")
    suspend fun getSharesBySettledTransactionId(transactionId: Long): List<GroupExpenseShareEntity>

    @Query("SELECT * FROM group_expense_shares WHERE groupExpenseId = :groupExpenseId")
    suspend fun getSharesByGroupExpenseId(groupExpenseId: Long): List<GroupExpenseShareEntity>

    @Query("DELETE FROM group_expense_shares WHERE id = :shareId")
    suspend fun deleteShareById(shareId: Long)

    @Query("SELECT * FROM group_expense_shares WHERE isSettled = 0 AND amount = :amount")
    suspend fun getOpenSharesByAmount(amount: Long): List<GroupExpenseShareEntity>

    @Query("SELECT * FROM group_expense_shares WHERE isSettled = 0")
    suspend fun getAllOpenShares(): List<GroupExpenseShareEntity>

    @Query("SELECT DISTINCT personName FROM group_expense_shares WHERE personName IS NOT NULL AND personName != '' ORDER BY id DESC LIMIT 25")
    fun getRecentPersonNames(): Flow<List<String>>

    @Query("SELECT * FROM group_expenses")
    suspend fun getAllEntities(): List<GroupExpenseEntity>

    @Query("SELECT * FROM group_expense_shares")
    suspend fun getAllShares(): List<GroupExpenseShareEntity>

    @Query("DELETE FROM group_expense_shares")
    suspend fun deleteAllShares()

    @Query("DELETE FROM group_expenses")
    suspend fun deleteAllGroupExpenses()
}
