package dev.pocketagent.app.core

import dev.pocketagent.app.data.api.ApiException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

fun Throwable.friendlyMessage(): String = when (this) {
    is ApiException -> message ?: "Erro HTTP $status"
    is UnknownHostException -> "Servidor não encontrado. Confira a URL."
    is ConnectException -> "Não foi possível conectar. O servidor está rodando?"
    is SocketTimeoutException -> "O servidor demorou demais para responder."
    is IllegalArgumentException -> message ?: "URL inválida."
    else -> message ?: this::class.simpleName ?: "Erro inesperado"
}
