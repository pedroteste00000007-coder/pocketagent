package dev.pocketagent.app.ui.common

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val ptBr = Locale("pt", "BR")

private fun toMillis(value: Long): Long =
    if (value in 1..9_999_999_999L) value * 1000L else value

fun formatRelativeTime(timestamp: Long): String {
    if (timestamp <= 0L) return ""
    val millis = toMillis(timestamp)
    val diff = System.currentTimeMillis() - millis
    return when {
        diff < 60_000L -> "agora"
        diff < 3_600_000L -> "há ${diff / 60_000L} min"
        diff < 86_400_000L -> "há ${diff / 3_600_000L} h"
        diff < 7 * 86_400_000L -> "há ${diff / 86_400_000L} d"
        else -> SimpleDateFormat("dd MMM", ptBr).format(Date(millis))
    }
}

fun formatClock(timestamp: Long): String {
    if (timestamp <= 0L) return ""
    return SimpleDateFormat("HH:mm", ptBr).format(Date(toMillis(timestamp)))
}
