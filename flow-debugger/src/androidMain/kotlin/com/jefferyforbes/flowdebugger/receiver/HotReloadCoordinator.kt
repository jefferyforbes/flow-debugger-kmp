package com.jefferyforbes.flowdebugger.receiver

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import java.io.File
import java.io.IOException

/**
 * Shared device manifest resolution, path-boundary validation, and reload helpers
 * used by both [FlowDebuggerBroadcastReceiver] and lifecycle auto-reload.
 */
internal object HotReloadCoordinator {

    internal const val MAX_HOT_RELOAD_BYTES: Long = 1_048_576L

    internal fun resolveCandidateFile(
        allowedDirectory: File,
        explicitFile: String?,
        pkgName: String?,
        defaultHotReloadPath: String
    ): File? {
        val pkgFile = pkgName?.takeIf { it.isNotBlank() }?.let {
            File(allowedDirectory, "flows_$it.json")
        }
        val rawPath = explicitFile
            ?: pkgFile?.takeIf { it.exists() && it.isFile }?.path
            ?: defaultHotReloadPath
        val canonicalFile = try {
            File(rawPath).canonicalFile
        } catch (_: IOException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        if (!isPathWithinAllowedDirectory(canonicalFile, allowedDirectory)) return null
        if (!canonicalFile.exists() || !canonicalFile.isFile) return null
        if (canonicalFile.length() > MAX_HOT_RELOAD_BYTES) return null
        return canonicalFile
    }

    internal fun isPathWithinAllowedDirectory(
        candidateFile: File,
        allowedDirectory: File
    ): Boolean {
        return try {
            val canonicalCandidate = candidateFile.canonicalFile
            val canonicalBase = allowedDirectory.canonicalFile
            val basePrefix = "${canonicalBase.path}${File.separator}"
            canonicalCandidate.parentFile == canonicalBase ||
                canonicalCandidate.path.startsWith(basePrefix)
        } catch (_: Exception) {
            false
        }
    }

    internal fun isSharedDefaultFile(canonicalFile: File, defaultHotReloadPath: String): Boolean {
        return try {
            val defaultCanonical = File(defaultHotReloadPath).canonicalFile
            val sharedDefaultCanonical = File(FlowDebuggerController.DEFAULT_HOT_RELOAD_PATH).canonicalFile
            canonicalFile == defaultCanonical || canonicalFile == sharedDefaultCanonical
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    internal fun loadValidatedManifest(
        rawJson: String,
        isDebuggable: Boolean,
        isSharedDefaultFile: Boolean = false
    ): Boolean {
        return if (!isDebuggable || isSharedDefaultFile) {
            FlowDebuggerController.loadExternalManifestJson(rawJson, requireExplicitAppId = true)
        } else {
            FlowDebuggerController.loadManifestJson(rawJson, validateAppId = true)
        }
    }
}
