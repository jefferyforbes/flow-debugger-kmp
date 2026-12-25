package com.jefferyforbes.flowdebugger.cli

import com.jefferyforbes.flowdebugger.cli.transport.CliDevServerBridge
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient

/**
 * Evaluates app-registered debug diagnostics and built-in HTTP/exception checks
 * from DevServer `GET /v1/diagnostics`.
 */
internal object DoctorCommand {

    fun run(device: String?, targetPackage: String?, args: List<String>): Int {
        val endpoint = CliDevServerBridge.requireEndpoint(device, targetPackage) ?: return 1
        val reply = DevServerClient.fetchDiagnosticsJson(endpoint)
        val rc = CliDevServerBridge.checkReply("doctor", reply)
        if (rc != 0) return rc

        CliRuntime.writeStdoutLine(reply.body)
        val strict = args.contains("--strict")
        val shouldAssert = args.contains("--assert") || strict
        if (!shouldAssert) return 0

        val obj = SafeJson.parseObjectOrNull(reply.body)
        if (obj == null) {
            FlowDebuggerCli.printError("[-] Error: Invalid diagnostics JSON from DevServer.")
            return 1
        }
        val healthy = SafeJson.boolOrNull(obj["healthy"]) ?: false
        val failedWarnings = SafeJson.intOrNull(obj["failed_warnings"]) ?: -1
        return if (healthy && (!strict || failedWarnings == 0)) 0 else 1
    }
}
