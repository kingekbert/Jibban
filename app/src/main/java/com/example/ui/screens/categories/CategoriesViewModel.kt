package com.example.ui.screens.categories

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.entity.CategoryEntity
import com.example.data.repository.CategoryRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

class CategoriesViewModel(
    private val categoryRepository: CategoryRepository
) : ViewModel() {

    private val isRestoringGuard = AtomicBoolean(false)

    val categories: StateFlow<List<CategoryEntity>> = categoryRepository.allCategories
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    fun deleteCategory(category: CategoryEntity) {
        viewModelScope.launch {
            try {
                categoryRepository.deleteCategory(category)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                android.util.Log.w("CategoriesViewModel", "Failed to delete category: ${e.javaClass.simpleName}")
            }
        }
    }

    fun restoreCategory(category: CategoryEntity) {
        if (!isRestoringGuard.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                categoryRepository.insertCategory(category.copy(id = 0L))
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                android.util.Log.w("CategoriesViewModel", "Failed to restore category: ${e.javaClass.simpleName}")
            } finally {
                isRestoringGuard.set(false)
            }
        }
    }

    fun toggleFavorite(category: CategoryEntity) {
        viewModelScope.launch {
            try {
                categoryRepository.toggleFavorite(category)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                android.util.Log.w("CategoriesViewModel", "Failed to toggle favorite: ${e.javaClass.simpleName}")
            }
        }
    }

    fun reorderCategories(reordered: List<CategoryEntity>) {
        viewModelScope.launch {
            try {
                val updated = reordered.mapIndexed { index, category ->
                    category.copy(sortOrder = index)
                }
                categoryRepository.updateCategories(updated)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                android.util.Log.w("CategoriesViewModel", "Failed to reorder categories: ${e.javaClass.simpleName}")
            }
        }
    }

    class Factory(
        private val categoryRepository: CategoryRepository
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return CategoriesViewModel(categoryRepository) as T
        }
    }
}
