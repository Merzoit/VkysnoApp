package ru.vkysno.app.feature.operator.login

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.vkysno.app.domain.repository.AuthRepository
import ru.vkysno.app.domain.repository.Result
import javax.inject.Inject

data class OperatorLoginUiState(
    val username: String = "",
    val password: String = "",
    val isSubmitting: Boolean = false,
    val errorMessage: String? = null,
    val loggedIn: Boolean = false,
)

@HiltViewModel
class OperatorLoginViewModel @Inject constructor(
    private val authRepository: AuthRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(OperatorLoginUiState())
    val state: StateFlow<OperatorLoginUiState> = _state.asStateFlow()

    fun onUsernameChange(value: String) {
        _state.update { it.copy(username = value, errorMessage = null) }
    }

    fun onPasswordChange(value: String) {
        _state.update { it.copy(password = value, errorMessage = null) }
    }

    fun submit() {
        val current = _state.value
        if (current.username.isBlank() || current.password.isBlank()) {
            _state.update { it.copy(errorMessage = "Введите логин и пароль оператора") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(isSubmitting = true, errorMessage = null) }
            when (val result = authRepository.login(current.username, current.password)) {
                is Result.Success -> {
                    _state.update {
                        it.copy(isSubmitting = false, loggedIn = true, password = "")
                    }
                }
                is Result.Failure -> {
                    _state.update {
                        it.copy(
                            isSubmitting = false,
                            loggedIn = false,
                            errorMessage = result.error.toUserMessage(),
                        )
                    }
                }
            }
        }
    }
}
