# Retain FlowDebugger lifecycle callbacks instantiated via reflection in FlowDebugger.init()
-keep class com.jefferyforbes.flowdebugger.ui.lifecycle.FlowDebuggerLifecycleCallbacks {
    <init>();
}
