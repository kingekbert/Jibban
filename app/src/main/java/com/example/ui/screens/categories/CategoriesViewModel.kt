package com.example.ui.screens.categories

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.entity.CategoryEntity
import com.example.data.repository.CategoryRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class CategoriesViewModel(
    private val categoryRepository: CategoryRepository
) : ViewModel() {

    val categories: StateFlow<List<CategoryEntity>> = categoryRepository.allCategories
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    fun deleteCategory(category: CategoryEntity) {
        viewModelScope.launch {
            categoryRepository.deleteCategory(category)
        }
    }

    fun restoreCategory(category: CategoryEntity) {
        viewModelScope.launch {
            categoryRepository.insertCategory(category.copy(id = 0L))
        }
    }

    fun toggleFavorite(category: CategoryEntity) {
        viewModelScope.launch {
            categoryRepository.toggleFavorite(category)
        }
    }

    fun reorderCategories(reordered: List<CategoryEntity>) {
        viewModelScope.launch {
            val updated = reordered.mapIndexed { index, category ->
                category.copy(sortOrder = index)
            }
            categoryRepository.updateCategories(updated)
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
