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
    *** name;
}

-keepclassmembers class androidx.compose.ui.semantics.SemanticsPropertyKey {
    *** getName(...);
    *** name;
    public <fields>;
    public <methods>;
}

-keepclassmembers class androidx.compose.ui.platform.** {
    *** getSemanticsOwner(...);
    *** semanticsOwner;
}

-keepclassmembers class androidx.compose.ui.geometry.Rect {
    public <fields>;
    public <methods>;
}
