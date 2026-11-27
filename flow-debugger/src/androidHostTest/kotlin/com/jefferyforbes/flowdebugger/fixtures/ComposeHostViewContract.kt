package com.jefferyforbes.flowdebugger.fixtures

import android.content.Context
import android.view.View

/**
 * Shared Compose host view reflection contract for host unit tests.
 */
abstract class ComposeHostViewContract(context: Context) : View(context) {
    abstract fun getSemanticsOwner(): SemanticsOwnerContract
}
