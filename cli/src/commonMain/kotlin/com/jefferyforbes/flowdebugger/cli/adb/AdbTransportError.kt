package com.jefferyforbes.flowdebugger.cli.adb

/**
 * Typed failure diagnostics returned by CLI ADB transport and capture guards.
 */
internal sealed interface AdbTransportError {
    val message: String

    data class DeviceOffline(override val message: String) : AdbTransportError
    data class PermissionDenied(override val message: String) : AdbTransportError
    data class RunAsDenied(override val message: String) : AdbTransportError
    data class FlagSecureBlocked(override val message: String) : AdbTransportError
    data class DumpTimeout(override val message: String) : AdbTransportError
    data class MalformedPayload(override val message: String) : AdbTransportError
}
