package com.jefferyforbes.flowdebugger.cli.compare.render

/** Greedy word wrap matching the Python renderer's 58-column description lines. */
object TextWrap {
    fun wrap(text: String, width: Int = 58, maxLines: Int = 3): List<String> {
        val lines = mutableListOf<String>()
        var cur = ""
        for (w in text.split(" ").filter { it.isNotEmpty() }) {
            val next = if (cur.isEmpty()) w else "$cur $w"
            if (next.length > width && cur.isNotEmpty()) {
                lines += cur
                cur = w
            } else {
                cur = next
            }
        }
        if (cur.isNotEmpty()) lines += cur
        return lines.take(maxLines)
    }
}
