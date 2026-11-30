package com.example.ui.screens.accounts

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.entity.AccountEntity
import com.example.data.local.entity.AccountType
import com.example.data.repository.AccountRepository
import com.example.data.repository.AccountSmsSenderRepository
import com.example.util.BankLogos
import com.example.util.SmsConversationInfo
import com.example.util.SmsConversationReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

data class AddAccountUiState(
    val accountId: Long? = null,
    val name: String = "",
    val type: AccountType = AccountType.BANK,
    val initialBalance: Long = 0L,
    val color: Int = 0xFF1B5E20.toInt(),
    val icon: String = "account_balance",
    val cardNumber: String = "",
    val shabaNumber: String = "",
    val cardExpiry: String = "",
    val logoResName: String? = null,
    val logoImage: String? = null,
    val isNoLogo: Boolean = false,
    val isEditing: Boolean = false,
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val isSuccess: Boolean = false,
    val smsSenders: List<String> = emptyList(),
    val showConversationDialog: Boolean = false,
    val showManualSenderDialog: Boolean = false,
    val conversationList: List<SmsConversationInfo> = emptyList(),
    val isLoadingConversations: Boolean = false
)

class AddAccountViewModel(
    private val editAccountId: Long?,
    private val accountRepository: AccountRepository,
    private val accountSmsSenderRepository: AccountSmsSenderRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(AddAccountUiState(accountId = editAccountId))
    val uiState: StateFlow<AddAccountUiState> = _uiState.asStateFlow()

    private var conversationsJob: Job? = null
    private var loadedAccount: AccountEntity? = null
    private val isSavingGuard = AtomicBoolean(false)

    init {
        if (editAccountId != null && editAccountId > 0) {
            loadAccount(editAccountId)
        }
    }

    private fun loadAccount(id: Long) {
        viewModelScope.launch {
            val account = accountRepository.getAccountById(id).firstOrNull()
            val existingSenders = accountSmsSenderRepository.getSendersForAccountList(id)
            account?.let { acc ->
                loadedAccount = acc
                val hasAnyLogo = acc.logoResName != null || acc.logoImage != null
                _uiState.value = _uiState.value.copy(
                    accountId = acc.id,
                    name = acc.name,
                    type = acc.type,
                    initialBalance = acc.initialBalance,
                    color = acc.color,
                    icon = acc.icon,
                    cardNumber = (acc.cardNumber ?: "").toEnglishDigitsOnly().take(16),
                    shabaNumber = (acc.shabaNumber ?: "").toNormalizedShaba(),
                    cardExpiry = (acc.cardExpiry ?: "").toEnglishDigitsOnly().take(4),
                    logoResName = acc.logoResName,
                    logoImage = acc.logoImage,
                    isNoLogo = !hasAnyLogo && acc.logoResName == null,
                    isEditing = true,
                    smsSenders = existingSenders.map { it.address }
                )
            }
        }
    }

    fun setName(name: String) {
        val detected = if (_uiState.value.logoResName == null && _uiState.value.logoImage == null && !_uiState.value.isNoLogo) {
            BankLogos.detectBank(_uiState.value.cardNumber, name)
        } else null
        _uiState.value = _uiState.value.copy(
            name = name,
            errorMessage = null,
            logoResName = detected?.id ?: _uiState.value.logoResName,
            color = detected?.color?.toInt() ?: _uiState.value.color
        )
    }

    fun setType(type: AccountType) {
        val defaultIcon = when (type) {
            AccountType.CASH -> "payments"
            AccountType.BANK -> "account_balance"
            AccountType.CREDIT_CARD -> "credit_card"
        }
        _uiState.value = _uiState.value.copy(type = type, icon = defaultIcon)
    }

    fun setInitialBalance(balance: Long) {
        _uiState.value = _uiState.value.copy(initialBalance = balance)
    }

    fun setColor(color: Int) {
        _uiState.value = _uiState.value.copy(color = color)
    }

    fun setIcon(icon: String) {
        _uiState.value = _uiState.value.copy(icon = icon)
    }

    fun setLogoResName(logoResName: String?) {
        val bankColor = BankLogos.getBankById(logoResName)?.color?.toInt() ?: DEFAULT_ACCOUNT_COLOR
        _uiState.value = _uiState.value.copy(
            logoResName = logoResName,
            logoImage = null,
            isNoLogo = false,
            color = bankColor
        )
    }

    fun setLogoImage(base64: String?) {
        _uiState.value = _uiState.value.copy(
            logoImage = base64,
            logoResName = null,
            isNoLogo = false
        )
    }

    fun setNoLogo(noLogo: Boolean) {
        _uiState.value = _uiState.value.copy(
            isNoLogo = noLogo,
            logoResName = if (noLogo) null else _uiState.value.logoResName,
            logoImage = if (noLogo) null else _uiState.value.logoImage,
            color = if (noLogo) DEFAULT_ACCOUNT_COLOR else _uiState.value.color
        )
    }

    fun setCardNumber(cardNumber: String) {
        val detected = if (_uiState.value.logoResName == null && _uiState.value.logoImage == null && !_uiState.value.isNoLogo) {
            BankLogos.detectBank(cardNumber, _uiState.value.name)
        } else null
        _uiState.value = _uiState.value.copy(
            cardNumber = cardNumber,
            logoResName = detected?.id ?: _uiState.value.logoResName,
            color = detected?.color?.toInt() ?: _uiState.value.color
        )
    }

    fun setShabaNumber(shabaNumber: String) {
        _uiState.value = _uiState.value.copy(shabaNumber = shabaNumber)
    }

    fun setCardExpiry(cardExpiry: String) {
        _uiState.value = _uiState.value.copy(cardExpiry = cardExpiry)
    }

    fun addSender(address: String) {
        val normalized = AccountSmsSenderRepository.normalizeSenderAddress(address)
        if (normalized.isBlank()) return
        val current = _uiState.value.smsSenders
        if (!current.any { it.equals(normalized, ignoreCase = true) }) {
            _uiState.value = _uiState.value.copy(smsSenders = current + normalized)
        }
    }

    fun removeSender(address: String) {
        val current = _uiState.value.smsSenders
        _uiState.value = _uiState.value.copy(smsSenders = current.filterNot { it.equals(address, ignoreCase = true) })
    }

    fun setShowConversationDialog(show: Boolean, context: Context? = null) {
        if (!show) {
            conversationsJob?.cancel()
            _uiState.value = _uiState.value.copy(
                showConversationDialog = false,
                isLoadingConversations = false
            )
            return
        }
        _uiState.value = _uiState.value.copy(showConversationDialog = true)
        if (context != null) {
            loadConversations(context)
        }
    }

    fun setShowManualSenderDialog(show: Boolean) {
        _uiState.value = _uiState.value.copy(showManualSenderDialog = show)
    }

    fun loadConversations(context: Context) {
        val appContext = context.applicationContext ?: context
        conversationsJob?.cancel()
        conversationsJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoadingConversations = true, errorMessage = null)
            try {
                val list = withContext(Dispatchers.IO) {
                    SmsConversationReader.getConversations(appContext)
                }
                _uiState.value = _uiState.value.copy(
                    conversationList = list,
                    isLoadingConversations = false
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                _uiState.value = _uiState.value.copy(
                    conversationList = emptyList(),
                    isLoadingConversations = false,
                    errorMessage = "خطا در خواندن فهرست پیامک‌ها. لطفاً مجوز پیامک را بررسی کنید."
                )
            }
        }
    }

    fun saveAccount() {
        val state = _uiState.value
        if (state.isLoading || state.isSuccess) return
        if (state.name.isBlank()) {
            _uiState.value = state.copy(errorMessage = "نام حساب نمی‌تواند خالی باشد")
            return
        }
        if (!isSavingGuard.compareAndSet(false, true)) return

        viewModelScope.launch {
            _uiState.value = state.copy(isLoading = true, errorMessage = null)
            try {
                val now = System.currentTimeMillis()
                val finalLogo = if (state.isNoLogo) {
                    null
                } else if (state.logoImage != null) {
                    null
                } else {
                    state.logoResName ?: BankLogos.detectBank(state.cardNumber, state.name)?.id
                }

                val finalImage = if (state.isNoLogo) null else state.logoImage
                val finalColor = BankLogos.getBankById(finalLogo)?.color?.toInt()
                    ?: BankLogos.detectBank(state.cardNumber, state.name)?.color?.toInt()
                    ?: DEFAULT_ACCOUNT_COLOR

                val existing = loadedAccount
                val account = AccountEntity(
                    id = state.accountId ?: 0L,
                    name = state.name.trim(),
                    type = state.type,
                    initialBalance = state.initialBalance,
                    color = finalColor,
                    icon = state.icon,
                    cardNumber = state.cardNumber.ifBlank { null },
                    shabaNumber = state.shabaNumber.ifBlank { null },
                    cardExpiry = state.cardExpiry.ifBlank { null },
                    logoResName = finalLogo,
                    logoImage = finalImage,
                    sortOrder = existing?.sortOrder ?: 0,
                    createdAt = existing?.createdAt ?: now,
                    updatedAt = now
                )

                val savedAccountId = if (state.isEditing && state.accountId != null) {
                    accountRepository.updateAccount(account)
                    state.accountId
                } else {
                    accountRepository.insertAccount(account)
                }

                // Persist SMS Senders binding for this account
                if (savedAccountId > 0) {
                    accountSmsSenderRepository.setSendersForAccount(savedAccountId, state.smsSenders)
                }

                _uiState.value = _uiState.value.copy(isLoading = false, isSuccess = true)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    errorMessage = e.message ?: "خطا در ذخیره اطلاعات حساب"
                )
            } finally {
                isSavingGuard.set(false)
            }
        }
    }

    class Factory(
        private val editAccountId: Long?,
        private val accountRepository: AccountRepository,
        private val accountSmsSenderRepository: AccountSmsSenderRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return AddAccountViewModel(editAccountId, accountRepository, accountSmsSenderRepository) as T
        }
    }

    companion object {
        private const val DEFAULT_ACCOUNT_COLOR = 0xFF1B5E20.toInt()
    }
}

private fun String.toEnglishDigitsOnly(): String = buildString {
    for (ch in this@toEnglishDigitsOnly) {
        when (ch) {
            in '0'..'9' -> append(ch)
            in '۰'..'۹' -> append(('0'.code + (ch.code - '۰'.code)).toChar())
            in '٠'..'٩' -> append(('0'.code + (ch.code - '٠'.code)).toChar())
        }
    }
}

private fun String.toNormalizedShaba(): String = buildString {
    for (ch in this@toNormalizedShaba.uppercase()) {
        when (ch) {
            in '0'..'9', in 'A'..'Z' -> append(ch)
            in '۰'..'۹' -> append(('0'.code + (ch.code - '۰'.code)).toChar())
            in '٠'..'٩' -> append(('0'.code + (ch.code - '٠'.code)).toChar())
        }
    }
}.take(26)
