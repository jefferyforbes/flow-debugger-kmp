plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinSerialization)
}

group = "com.jefferyforbes.flowdebugger"
version = "1.0.1"

kotlin {
    val isAarch64 = System.getProperty("os.arch") in listOf("aarch64", "arm64")
    val hostTarget = when {
        org.gradle.internal.os.OperatingSystem.current().isMacOsX -> {
            if (isAarch64) macosArm64("host") else macosX64("host")
        }
        org.gradle.internal.os.OperatingSystem.current().isLinux -> {
            if (isAarch64) linuxArm64("host") else linuxX64("host")
        }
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
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

val installAuditLayoutBinary by tasks.registering(Copy::class) {
    val hostTarget = kotlin.targets.getByName("host") as org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
    val binary = hostTarget.binaries.getExecutable("RELEASE")
    dependsOn(binary.linkTaskProvider)
    from(binary.outputDirectory)
    into(rootProject.file("tools"))
    val isWindows = org.gradle.internal.os.OperatingSystem.current().isWindows
    include("audit_layout.kexe", "audit_layout.exe")
    rename { if (isWindows) "audit_layout.exe" else "audit_layout" }
    doLast {
        if (org.gradle.internal.os.OperatingSystem.current().isMacOsX) {
            val binaryFile = rootProject.file("tools/audit_layout")
            if (binaryFile.exists()) {
                ProcessBuilder("codesign", "-f", "-s", "-", binaryFile.absolutePath).inheritIO().start().waitFor()
            }
        }
    }
}

val installFlowDebuggerBinary by tasks.registering(Copy::class) {
    val hostTarget = kotlin.targets.getByName("host") as org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
    val binary = hostTarget.binaries.getExecutable("RELEASE")
    dependsOn(binary.linkTaskProvider)
    from(binary.outputDirectory)
    into(rootProject.file("tools"))
    val isWindows = org.gradle.internal.os.OperatingSystem.current().isWindows
    include("audit_layout.kexe", "audit_layout.exe")
    rename { if (isWindows) "flow_debugger.exe" else "flow_debugger" }
    doLast {
        if (org.gradle.internal.os.OperatingSystem.current().isMacOsX) {
            val binaryFile = rootProject.file("tools/flow_debugger")
            if (binaryFile.exists()) {
                ProcessBuilder("codesign", "-f", "-s", "-", binaryFile.absolutePath).inheritIO().start().waitFor()
            }
        }
    }
}

tasks.named("assemble") {
    dependsOn(installAuditLayoutBinary, installFlowDebuggerBinary)
}
