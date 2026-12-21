package dev.pocketagent.app.data.llm

import okio.BufferedSource

/**
 * Reads an SSE stream and delivers one payload per event: consecutive `data:`
 * lines are joined with `\n` until a blank line, and the last event is flushed
 * at EOF even when the server omits the trailing blank line.
 *
 * Returning `false` from [onEvent] stops the read.
 */
internal inline fun BufferedSource.forEachSseEvent(onEvent: (String) -> Boolean) {
    val data = StringBuilder()
    val dataPrefix = "data:"
    var hasData = false

    while (true) {
        val line = readUtf8Line() ?: break
        if (line.isEmpty()) {
            if (!hasData) continue
            val payload = data.toString()
            data.setLength(0)
            hasData = false
            if (!onEvent(payload)) return
            continue
        }
        // `:` comments (keep-alives) and `event:`/`id:`/`retry:` fields are ignored.
        if (!line.startsWith(dataPrefix)) continue
        var value = line.substring(dataPrefix.length)
        if (value.startsWith(" ")) value = value.substring(1)
        if (hasData) data.append('\n')
        data.append(value)
        hasData = true
    }
    if (hasData) {
        val payload = data.toString()
        onEvent(payload)
    }
}
