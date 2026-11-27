package com.jefferyforbes.flowdebugger.receiver

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import java.io.File
import kotlin.concurrent.Volatile

/**
 * Shared leaf state holder for Android hot-reload directory policy and commit serialization
 * accessed by both [FlowDebuggerBroadcastReceiver] and lifecycle auto-reload.
 */
internal object HotReloadPolicyHolder {
    internal const val DEFAULT_ALLOWED_TMP_DIR = "/data/local/tmp"

    internal val hotReloadCommitLock = Any()

    @Volatile
    internal var allowedHotReloadDirectory: File = File(DEFAULT_ALLOWED_TMP_DIR)

    @Volatile
    internal var defaultHotReloadPath: String = FlowDebuggerController.DEFAULT_HOT_RELOAD_PATH

    internal fun resetForTesting() {
        allowedHotReloadDirectory = File(DEFAULT_ALLOWED_TMP_DIR)
        defaultHotReloadPath = FlowDebuggerController.DEFAULT_HOT_RELOAD_PATH
    }
}
