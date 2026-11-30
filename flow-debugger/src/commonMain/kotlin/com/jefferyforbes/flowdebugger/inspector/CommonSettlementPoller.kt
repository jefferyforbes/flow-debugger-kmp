package com.jefferyforbes.flowdebugger.inspector

import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/**
 * Shared frame-settlement polling helper and Compose semantics signature calculator.
 */
internal object CommonSettlementPoller {

    private const val FRAME_INTERVAL_MS = 16L
    private const val MAX_VISITED_NODES = 1024
    private const val FNV_OFFSET_BASIS = -3750763034362895579L
    private const val FNV_PRIME = 1099511628211L

    suspend fun awaitQuietSignature(
        timeoutMs: Long,
        minQuietFrames: Int,
        intervalMs: Long = FRAME_INTERVAL_MS,
        delayFn: suspend (Long) -> Unit = { delay(it) },
        signatureProvider: () -> Long
    ): Boolean {
        val targetQuiet = minQuietFrames.coerceAtLeast(1)
        val safeInterval = intervalMs.coerceAtLeast(1L)
        val maxIterations = ((timeoutMs.coerceAtLeast(safeInterval)) / safeInterval).toInt().coerceAtLeast(1)
        var lastSignature = signatureProvider()
        var quietFrames = 0
        for (i in 0 until maxIterations) {
            delayFn(safeInterval)
            val current = signatureProvider()
            if (current == lastSignature) {
                quietFrames++
                if (quietFrames >= targetQuiet) return true
            } else {
                quietFrames = 0
                lastSignature = current
            }
        }
        return false
    }

    fun computeComposeOwnersSignature(owners: List<SemanticsOwner>): Long {
        if (owners.isEmpty()) return 0L
        var hash = FNV_OFFSET_BASIS
        var visited = 0
        val queue = ArrayDeque<SemanticsNode>()
        val seenIds = HashSet<Int>()
        for (owner in owners) {
            queue.addLast(owner.unmergedRootSemanticsNode)
        }
        while (queue.isNotEmpty() && visited < MAX_VISITED_NODES) {
            val node = queue.removeFirst()
            if (!shouldHashNode(node, seenIds)) continue
            visited++
            hash = mixNodeSignature(hash, node)
            node.children.forEach(queue::addLast)
        }
        return hash
    }

    private fun shouldHashNode(node: SemanticsNode, seenIds: MutableSet<Int>): Boolean =
        seenIds.add(node.id) && node.layoutInfo.isAttached && node.layoutInfo.isPlaced

    private fun mixNodeSignature(seed: Long, node: SemanticsNode): Long {
        val bounds = node.boundsInRoot
        var hash = mixInt(seed, node.id)
        hash = mixInt(hash, bounds.left.roundToInt())
        hash = mixInt(hash, bounds.top.roundToInt())
        hash = mixInt(hash, bounds.right.roundToInt())
        hash = mixInt(hash, bounds.bottom.roundToInt())
        node.config.getOrNull(SemanticsProperties.TestTag)?.takeIf { it.isNotEmpty() }?.let {
            hash = mixString(hash, it)
        }
        ComposeSemanticsTreeAuditor.extractText(node.config)?.takeIf { it.isNotEmpty() }?.let {
            hash = mixString(hash, it)
        }
        return hash
    }

    private fun mixInt(seed: Long, value: Int): Long =
        ((seed xor value.toLong()) * FNV_PRIME)

    private fun mixString(seed: Long, value: String): Long {
        var h = seed
        for (ch in value) {
            h = (h xor ch.code.toLong()) * FNV_PRIME
        }
        return h
    }
}
