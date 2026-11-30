package com.example.widget

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.example.FinTrackApp
import com.example.MainActivity
import com.example.data.local.entity.TransactionType
import com.example.ui.screens.scan_sms.ScannedSmsItem
import com.example.util.SmsDeduplicator
import com.example.util.SmsHashUtil
import com.example.util.toPersianDigits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

object WidgetBackgroundScanner {
    private val isScanning = AtomicBoolean(false)

    fun isCurrentlyScanning(context: Context): Boolean {
        return isScanning.get() || WidgetStatusHelper.isScanInProgress(context)
    }

    private fun isOtpSms(text: String): Boolean {
        return com.example.util.SmsParser.isNonTransactionOrOtpSms(text)
    }

    suspend fun performBackgroundScan(context: Context) = withContext(Dispatchers.IO) {
        if (WidgetQuickRegister.isAppLocked(context)) {
            WidgetStatusHelper.updateAllWidgets(context)
            Handler(Looper.getMainLooper()).post {
                WidgetQuickRegister.openAppForUnlock(context)
            }
            return@withContext
        }
        if (!isScanning.compareAndSet(false, true)) {
            return@withContext
        }
        if (WidgetStatusHelper.isScanInProgress(context)) {
            isScanning.set(false)
            return@withContext
        }

        // 1. Check permission
        val hasPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_SMS
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasPermission) {
            isScanning.set(false)
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(
                    context,
                    "برای اسکن، لطفاً ابتدا مجوز خواندن پیامک را در برنامه فعال کنید.",
                    Toast.LENGTH_LONG
                ).show()
            }
            // Open MainActivity to let user grant permission
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("extra_auto_scan", true)
                putExtra("navigate_to", "widget_scan")
            }
            context.startActivity(intent)
            return@withContext
        }

        WidgetStatusHelper.setScanInProgress(context, true)
        // Show "در حال اسکن..." temporarily on widget and disable scan button
        WidgetStatusHelper.setTemporaryStatus(context, "در حال اسکن هوشمند پیامک‌ها...")

        try {
            val app = context.applicationContext as? FinTrackApp
            val appModule = app?.appModule ?: com.example.di.AppModule(context.applicationContext)

            val existingTransactions = appModule.transactionRepository.getAllTransactionsWithDetailsList()
            val allAccounts = appModule.accountRepository.getAllAccountsList()
            val allSenders = try {
                appModule.accountSmsSenderRepository.getAllSendersList()
            } catch (e: Exception) {
                emptyList()
            }
            val accountMap = allAccounts.associateBy { it.id }

            val patterns = try {
                appModule.smsPatternRepository.getActivePatternsList()
            } catch (e: Exception) {
                emptyList()
            }

            val uri = Uri.parse("content://sms/inbox")
            val projection = arrayOf("_id", "address", "body", "date")
            val days = 7
            val startTime = System.currentTimeMillis() - (days.toLong() * 24 * 60 * 60 * 1000)

            val (selection, selectionArgs) = com.example.util.SmsAccountMatcher.buildSmsQuerySelection(
                startTime, allAccounts, allSenders
            )

            val scannedUnregistered = mutableListOf<ScannedSmsItem>()
            val consumedManualTxIds = mutableSetOf<Long>()
            val seenHashes = mutableSetOf<String>()
            val ignoredHashes = com.example.util.IgnoredSmsStore.getIgnoredHashes(context)

            val cursor = context.contentResolver.query(
                uri, projection, selection, selectionArgs, "date DESC"
            )

            cursor?.use { c ->
                val addressIndex = c.getColumnIndex("address")
                val bodyIndex = c.getColumnIndex("body")
                val dateIndex = c.getColumnIndex("date")

                while (c.moveToNext()) {
                    val sender = if (addressIndex != -1) c.getString(addressIndex) ?: "" else ""
                    val body = if (bodyIndex != -1) c.getString(bodyIndex) else ""
                    val date = if (dateIndex != -1) c.getLong(dateIndex) else System.currentTimeMillis()

                    if (body.isNullOrBlank()) continue
                    if (isOtpSms(body)) continue

                    val (parsed, resolution) = com.example.util.SmsAccountMatcher.parseSmsWithSenderPriorityAndResolution(
                        body = body,
                        smsSender = sender,
                        allAccounts = allAccounts,
                        allSenders = allSenders,
                        patterns = patterns,
                        balanceProvider = { candidateIds ->
                            val candidateTs = com.example.util.PatternMatcher.resolveReliableSmsTimestamp(
                                parsedDate = null,
                                smsText = body,
                                receivedAt = date
                            )
                            candidateIds.mapNotNull { candidateId ->
                                appModule.accountRepository.calculateAppBalanceAtDate(candidateId, candidateTs)
                                    ?.let { candidateId to it }
                            }.toMap()
                        }
                    )
                    val matchedAcc = resolution.resolvedAccount
                    val amt = parsed.amount
                    val smsDate = com.example.util.PatternMatcher.resolveReliableSmsTimestamp(
                        parsedDate = parsed.date,
                        smsText = body,
                        receivedAt = date
                    )
                    val txType = parsed.transactionType

                    if (amt != null && amt > 0L && txType != null) {
                        val accountIdent = parsed.accountIdentifier?.trim() ?: ""
                        val bankName = parsed.bankName?.trim() ?: ""

                        val effectiveAccountIdent = if (accountIdent.isNotBlank()) accountIdent else (matchedAcc?.cardNumber?.takeLast(4) ?: "")
                        val effectiveBankName = if (bankName.isNotBlank()) bankName else (matchedAcc?.name ?: "")
                        val extractedBalance = parsed.balance ?: com.example.util.PatternMatcher.extractBalanceFromText(body)
                        val effectiveParsed = parsed.copy(
                            bankName = if (parsed.bankName.isNullOrBlank()) matchedAcc?.name else parsed.bankName,
                            accountIdentifier = if (parsed.accountIdentifier.isNullOrBlank()) (matchedAcc?.cardNumber?.takeLast(4) ?: "") else parsed.accountIdentifier,
                            date = smsDate,
                            balance = extractedBalance
                        )

                        val hash = SmsHashUtil.calculateHash(
                            sender = sender,
                            amount = amt,
                            date = smsDate,
                            text = body,
                            transactionType = txType,
                            accountIdentifier = effectiveAccountIdent
                        )

                        if (hash in ignoredHashes || !seenHashes.add(hash)) continue

                        val legacyHashes = SmsHashUtil.buildLegacyHashes(
                            sender = sender,
                            amount = amt,
                            date = smsDate,
                            text = body,
                            accountIdentifier = effectiveAccountIdent
                        )

                        val isRegistered = SmsDeduplicator.isSmsRegistered(
                            candidate = SmsDeduplicator.SmsCandidate(
                                transactionType = txType,
                                amount = amt,
                                date = smsDate,
                                primaryHash = hash,
                                legacyHashes = legacyHashes,
                                matchedAccountId = matchedAcc?.id,
                                accountIdent = effectiveAccountIdent,
                                bankName = effectiveBankName
                            ),
                            existingTransactions = existingTransactions,
                            accountsById = accountMap,
                            consumedManualTxIds = consumedManualTxIds
                        )

                        if (!isRegistered) {
                            scannedUnregistered.add(
                                ScannedSmsItem(
                                    id = hash,
                                    parsedSms = effectiveParsed,
                                    rawText = body,
                                    smsHash = hash,
                                    date = smsDate,
                                    isRecognized = true,
                                    isRegistered = false,
                                    sender = sender,
                                    matchedAccountId = matchedAcc?.id,
                                    receivedAt = date,
                                    ambiguousAccountIds = if (resolution.isAmbiguous) resolution.candidateAccounts.map { it.id } else emptyList(),
                                    isAccountAmbiguous = resolution.isAmbiguous
                                )
                            )
                        }
                    }
                }
            }

            // Run TransferDetector to filter out any SMS that are part of an already registered transfer
            val detectedTransfers = try {
                com.example.util.TransferDetector.findTransfers(scannedUnregistered, allAccounts, existingTransactions)
            } catch (e: Exception) {
                emptyList()
            }
            val registeredTransferHashes = detectedTransfers.filter { it.isRegistered }
                .flatMap { listOf(it.withdrawalItem.smsHash, it.depositItem.smsHash) }
                .toSet()
            if (registeredTransferHashes.isNotEmpty()) {
                scannedUnregistered.removeAll { registeredTransferHashes.contains(it.smsHash) }
            }

            // Save to WidgetDataStore
            WidgetDataStore.saveItems(context, scannedUnregistered)
            WidgetStatusHelper.saveScanResult(context, scannedUnregistered.size)

            Handler(Looper.getMainLooper()).post {
                if (scannedUnregistered.isEmpty()) {
                    Toast.makeText(
                        context,
                        "همه پیامک‌های ۷ روز گذشته قبلاً ثبت شده‌اند",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    val count = scannedUnregistered.size.toString().toPersianDigits()
                    Toast.makeText(
                        context,
                        "$count پیامک جدید شناسایی شد و در ویجت قرار گرفت.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("WidgetBackgroundScanner", "Background widget scan failed: ${e.javaClass.simpleName}")
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(
                    context,
                    "خطا در اسکن پیامک‌ها: ${e.message}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        } finally {
            WidgetStatusHelper.setScanInProgress(context, false)
            isScanning.set(false)
            WidgetStatusHelper.updateAllWidgets(context)
        }
    }
}
