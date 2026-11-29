package com.example.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class ChequeType(val title: String) {
    PAYABLE("پرداختی (صادره توسط من)"),
    RECEIVABLE("دریافتی (واگذار شده به من)")
}

enum class ChequeStatus(val title: String) {
    PENDING("در انتظار سررسید"),
    CLEARED("پاس شده"),
    BOUNCED("برگشت خورده"),
    CANCELLED("باطل شده")
}

@Entity(
    tableName = "cheques",
    foreignKeys = [
        ForeignKey(
            entity = AccountEntity::class,
            parentColumns = ["id"],
            childColumns = ["accountId"],
            onDelete = ForeignKey.SET_NULL
        ),
        ForeignKey(
            entity = TransactionEntity::class,
            parentColumns = ["id"],
            childColumns = ["clearedTransactionId"],
            onDelete = ForeignKey.SET_NULL
        )
    ],
    indices = [
        Index("accountId"),
        Index(value = ["clearedTransactionId"], unique = true)
    ]
)
data class ChequeEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val sayadNumber: String,
    val type: ChequeType,
    val amount: Long,
    val dueDate: Long,
    val issueDate: Long? = null,
    val partyName: String, // Recipient or Issuer name
    val bankName: String,
    val accountId: Long? = null,
    val status: ChequeStatus = ChequeStatus.PENDING,
    val note: String? = null,
    val clearedDate: Long? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val clearedTransactionId: Long? = null
)
