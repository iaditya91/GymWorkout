package com.example.gymworkout.viewmodel

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.gymworkout.ai.AiChatEngine
import com.example.gymworkout.ai.AiChatEngine.ActionStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class AiChatViewModel(application: Application) : AndroidViewModel(application) {

    data class UiState(
        val messages: List<AiChatEngine.ChatMessage> = emptyList(),
        val isLoading: Boolean = false,
        val isModelAvailable: Boolean? = null // null = still checking
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState

    init {
        viewModelScope.launch {
            val available = AiChatEngine.isAvailable()
            _uiState.update { it.copy(isModelAvailable = available) }
        }
    }

    fun sendMessage(text: String) {
        val trimmed = text.trim()
        if (trimmed.isBlank() || _uiState.value.isLoading) return
        val history = _uiState.value.messages
        val userMsg = AiChatEngine.ChatMessage(trimmed, isUser = true)
        _uiState.update { it.copy(messages = it.messages + userMsg, isLoading = true) }
        viewModelScope.launch {
            val reply = AiChatEngine.generateReply(getApplication(), history, trimmed)
            _uiState.update { it.copy(messages = it.messages + reply, isLoading = false) }
        }
    }

    /** Applies one pending action proposed by the assistant. */
    fun confirmAction(messageId: Long, actionId: String) {
        val item = findAction(messageId, actionId) ?: return
        if (item.status != ActionStatus.PENDING) return
        val execute = item.action.execute ?: return
        // Mark as applied immediately so a double tap can't run it twice.
        setStatus(messageId, actionId, ActionStatus.APPLIED, null)
        viewModelScope.launch {
            try {
                val result = execute()
                setStatus(messageId, actionId, ActionStatus.APPLIED, result)
            } catch (e: Exception) {
                Log.e("AiChatViewModel", "Action failed", e)
                setStatus(messageId, actionId, ActionStatus.FAILED, e.message ?: "Failed")
            }
        }
    }

    fun cancelAction(messageId: Long, actionId: String) {
        val item = findAction(messageId, actionId) ?: return
        if (item.status == ActionStatus.PENDING) {
            setStatus(messageId, actionId, ActionStatus.CANCELLED, null)
        }
    }

    fun confirmAll(messageId: Long) {
        val msg = _uiState.value.messages.find { it.id == messageId } ?: return
        msg.actions.filter { it.status == ActionStatus.PENDING }
            .forEach { confirmAction(messageId, it.action.id) }
    }

    fun clearChat() {
        _uiState.update { it.copy(messages = emptyList()) }
    }

    private fun findAction(messageId: Long, actionId: String): AiChatEngine.ActionItem? =
        _uiState.value.messages.find { it.id == messageId }
            ?.actions?.find { it.action.id == actionId }

    private fun setStatus(messageId: Long, actionId: String, status: ActionStatus, result: String?) {
        _uiState.update { state ->
            state.copy(messages = state.messages.map { msg ->
                if (msg.id != messageId) msg
                else msg.copy(actions = msg.actions.map { a ->
                    if (a.action.id == actionId) a.copy(status = status, result = result ?: a.result) else a
                })
            })
        }
    }
}
