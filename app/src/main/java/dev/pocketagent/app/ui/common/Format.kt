package dev.pocketagent.app.ui.common

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val ptBr: Locale = Locale.forLanguageTag("pt-BR")
private val dateFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("dd MMM", ptBr)
private val clockFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", ptBr)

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
        else -> dateFormatter.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))
    }
}

fun formatClock(timestamp: Long): String {
    if (timestamp <= 0L) return ""
    return clockFormatter.format(
        Instant.ofEpochMilli(toMillis(timestamp)).atZone(ZoneId.systemDefault()),
    )
}
