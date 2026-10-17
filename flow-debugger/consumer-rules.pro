# Retain FlowDebugger lifecycle callbacks
-keep class com.jefferyforbes.flowdebugger.ui.lifecycle.FlowDebuggerLifecycleCallbacks {
    <init>();
}

# Retain kotlinx.serialization models and serializers for FlowDebugger
-keepattributes *Annotation*, InnerClasses, EnclosingMethod

-keep,allowobfuscation,allowshrinking @kotlinx.serialization.Serializable class com.jefferyforbes.flowdebugger.model.** { *; }

-keepclassmembers class com.jefferyforbes.flowdebugger.model.** {
    *** Companion;
}

-keepclasseswithmembers class com.jefferyforbes.flowdebugger.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep class com.jefferyforbes.flowdebugger.model.**$$serializer {
    *;
}

-keep class com.jefferyforbes.flowdebugger.model.**$serializer {
    *;
}
