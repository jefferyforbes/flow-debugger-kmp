# Retain FlowDebugger lifecycle callbacks
-keep class com.jefferyforbes.flowdebugger.ui.lifecycle.FlowDebuggerLifecycleCallbacks {
    <init>();
}

# Retain reflection-loaded default lifecycle bridge under R8 release shrinking
-keep class com.jefferyforbes.flowdebugger.ui.lifecycle.DefaultFlowDebuggerLifecycleBridge {
    <init>();
}

# Retain kotlinx.serialization models and serializers for FlowDebugger
-keepattributes *Annotation*, InnerClasses, EnclosingMethod

-keep,allowobfuscation,allowshrinking @kotlinx.serialization.Serializable class com.jefferyforbes.flowdebugger.** { *; }

-keepclassmembers class com.jefferyforbes.flowdebugger.** {
    *** Companion;
}

-keepclasseswithmembers class com.jefferyforbes.flowdebugger.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep class com.jefferyforbes.flowdebugger.**$$serializer {
    *;
}

-keep class com.jefferyforbes.flowdebugger.**$serializer {
    *;
}

# Retain enum constant names and values() for FlowDebugger models under R8 shrinking
-keep,allowshrinking enum com.jefferyforbes.flowdebugger.model.** { *; }

# Retain Compose semantics reflection targets for FlowDebugger LayoutAuditor under R8 full mode
-keepclassmembers class androidx.compose.ui.semantics.** {
    *** getUnmergedRootSemanticsNode(...);
    *** getRootSemanticsNode(...);
    *** getId(...);
    *** getReplacedChildren(...);
    *** getChildren(...);
    *** getTouchBoundsInRoot(...);
    *** getBoundsInRoot(...);
    *** getBoundsInWindow(...);
    *** getConfig(...);
    *** getUnmergedConfig(...);
    *** getName(...);
    *** getKey(...);
    *** getValue(...);
    *** name;
}

-keepclassmembers class androidx.compose.ui.semantics.SemanticsPropertyKey {
    *** getName(...);
    *** name;
    public <fields>;
    public <methods>;
}

-keepnames class androidx.compose.ui.platform.AndroidComposeView
-keepnames class androidx.compose.ui.platform.ComposeView
-keepnames class androidx.compose.ui.platform.AbstractComposeView

-keepclassmembers class androidx.compose.ui.platform.** {
    *** getSemanticsOwner(...);
    *** semanticsOwner;
}

-keepclassmembers class androidx.compose.ui.geometry.Rect {
    public <fields>;
    public <methods>;
}
