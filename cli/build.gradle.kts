plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinSerialization)
}

group = "com.jefferyforbes.flowdebugger"
version = "1.0.0"

kotlin {
    val hostTarget = when {
        org.gradle.internal.os.OperatingSystem.current().isMacOsX -> macosArm64("host")
        org.gradle.internal.os.OperatingSystem.current().isLinux -> linuxX64("host")
        else -> mingwX64("host")
    }

    hostTarget.apply {
        binaries {
            executable {
                entryPoint = "com.jefferyforbes.flowdebugger.cli.main"
                baseName = "audit_layout"
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.serialization.json)
        }
    }
}

val installAuditLayoutBinary by tasks.registering(Copy::class) {
    val hostTarget = kotlin.targets.getByName("host") as org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
    val binary = hostTarget.binaries.getExecutable("RELEASE")
    dependsOn(binary.linkTaskProvider)
    from(binary.outputDirectory)
    into(rootProject.file("tools"))
    include("audit_layout.kexe")
    rename { "audit_layout" }
}

tasks.named("assemble") {
    dependsOn(installAuditLayoutBinary)
}
