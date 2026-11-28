package com.jefferyforbes.flowdebugger.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process
import com.jefferyforbes.flowdebugger.FlowDebugger
import java.security.MessageDigest

/**
 * Enforces debuggable, caller UID, and constant-time broadcast token policies for incoming
 * Flow Debugger intents.
 */
internal object BroadcastAuthGuard {

    internal data class CallerPolicyContext(
        val receiver: BroadcastReceiver,
        val intent: Intent,
        val isDebuggable: Boolean,
        val sdkIntOverride: Int?,
        val sentFromUidProvider: ((BroadcastReceiver) -> Int)?,
        val myUidProvider: () -> Int
    )

    fun resolveIsDebuggable(context: Context): Boolean? {
        val appInfo = context.applicationInfo ?: return null
        return (appInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    fun isAllowedToProcess(caller: CallerPolicyContext): Boolean {
        val policy = FlowDebugger.currentPolicySnapshot()
        if (!caller.isDebuggable && !policy.isEnabledInRelease) return false

        val effectiveSdk = caller.sdkIntOverride ?: Build.VERSION.SDK_INT
        if (effectiveSdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            !isCallerUidAllowed(caller, policy)
        ) {
            return false
        }
        return isAuthTokenValid(caller.intent, caller.isDebuggable, effectiveSdk, policy)
    }

    private fun isCallerUidAllowed(
        caller: CallerPolicyContext,
        policy: FlowDebugger.ReceiverPolicySnapshot
    ): Boolean {
        val senderUid = ReceiverIntentParser.optExtraOrDefault(-1) {
            caller.sentFromUidProvider?.invoke(caller.receiver) ?: caller.receiver.sentFromUid
        }
        if (senderUid < 0) return false
        val myUid = ReceiverIntentParser.optExtraOrDefault(-1) { caller.myUidProvider() }
        if (!caller.isDebuggable && !policy.allowExternalBroadcastsInRelease) {
            return senderUid == myUid
        }
        return senderUid == myUid || senderUid == Process.SHELL_UID || senderUid == Process.ROOT_UID
    }

    private fun isAuthTokenValid(
        intent: Intent,
        isDebuggable: Boolean,
        effectiveSdk: Int,
        policy: FlowDebugger.ReceiverPolicySnapshot
    ): Boolean {
        val expectedToken = policy.broadcastAuthToken
        val requiresTokenOnLegacySdk = effectiveSdk in 1 until Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            (!isDebuggable || !policy.allowExternalBroadcastsInDebug)
        if (requiresTokenOnLegacySdk && expectedToken.isNullOrBlank()) {
            return false
        }
        if (expectedToken == null) return true
        if (expectedToken.isBlank()) return false
        val actualToken = ReceiverIntentParser.optString(intent, "auth_token") ?: return false
        return MessageDigest.isEqual(
            expectedToken.toByteArray(Charsets.UTF_8),
            actualToken.toByteArray(Charsets.UTF_8)
        )
    }
}
