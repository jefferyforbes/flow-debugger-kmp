@file:OptIn(ExperimentalForeignApi::class)

package com.jefferyforbes.flowdebugger.cli.compare.evidence

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import platform.posix.F_OK
import platform.posix.access
import platform.posix.fclose
import platform.posix.fgets
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.mkdir

/** Minimal file helpers for the compare pipeline (no shell involved). */
object CompareFiles {
    fun fileExists(path: String): Boolean = access(path, F_OK) == 0

    fun mkdirs(path: String) {
        var acc = if (path.startsWith("/")) "" else "."
        for (part in path.split("/").filter { it.isNotEmpty() && it != "." }) {
            acc = if (acc.isEmpty()) "/$part" else "$acc/$part"
            mkdir(acc, 0b111_101_101u)
        }
    }

    fun write(path: String, content: String): Boolean {
        val fp = fopen(path, "w") ?: return false
        return try {
            fputs(content, fp) >= 0
        } finally {
            fclose(fp)
        }
    }

    fun read(path: String): String? {
        val fp = fopen(path, "r") ?: return null
        val sb = StringBuilder()
        try {
            memScoped {
                val buf = allocArray<ByteVar>(4096)
                while (true) {
                    val line = fgets(buf, 4096, fp) ?: break
                    sb.append(line.toKString())
                }
            }
        } finally {
            fclose(fp)
        }
        return sb.toString()
    }
}
