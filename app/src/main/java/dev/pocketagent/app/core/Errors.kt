package dev.pocketagent.app.core

import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

fun Throwable.friendlyMessage(): String = when (this) {
    is UnknownHostException -> "Host não encontrado. Confira a URL configurada."
    is ConnectException -> "Não foi possível conectar. Verifique a rede e a URL do provedor."
    is SocketTimeoutException -> "O servidor demorou demais para responder."
    else -> message?.takeIf { it.isNotBlank() } ?: this::class.java.simpleName ?: "Erro inesperado"
}
