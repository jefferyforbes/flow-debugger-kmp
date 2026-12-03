import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.kotlinx.kover)
}

group = providers.gradleProperty("VERSION_GROUP").get()
version = providers.gradleProperty("VERSION_NAME").get()

val generateCliVersion by tasks.registering {
    val versionValue = project.version.toString()
    val outputDir = layout.buildDirectory.dir("generated/cliVersion/kotlin")
    inputs.property("version", versionValue)
    outputs.dir(outputDir)
    doLast {
        val pkgDir = outputDir.get().asFile.resolve("com/jefferyforbes/flowdebugger/cli")
        pkgDir.mkdirs()
        pkgDir.resolve("CliVersion.kt").writeText(
            """
            |package com.jefferyforbes.flowdebugger.cli
            |
            |internal const val CLI_VERSION: String = "$versionValue"
            |""".trimMargin()
        )
    }
}

kotlin {
    val isAarch64 = System.getProperty("os.arch") in listOf("aarch64", "arm64")
    val osName = System.getProperty("os.name").lowercase()
    val hostTarget = when {
        osName.contains("mac") || osName.contains("darwin") -> {
            if (isAarch64) macosArm64("host") else macosX64("host")
        }
        osName.contains("linux") -> {
            if (isAarch64) linuxArm64("host") else linuxX64("host")
        }
        else -> throw GradleException("Unsupported host OS '$osName' for POSIX native CLI build.")
    }

    hostTarget.apply {
        compilations.getByName("main") {
            cinterops {
                create("proc_spawn") {
                    defFile(project.file("src/nativeInterop/cinterop/proc_spawn.def"))
                }
            }
        }
        binaries {
            executable {
                entryPoint = "com.jefferyforbes.flowdebugger.cli.main"
                baseName = "flow_debugger"
            }
        }
    }

    jvm("jvm") {
        testRuns["test"].executionTask.configure {
            useJUnit()
        }
    }

    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    jvmToolchain(21)

    sourceSets {
        commonMain {
            kotlin.srcDir(generateCliVersion)
            dependencies {
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.orion.native.io)
            }
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.orion.native.io.test.fixtures)
        }
        jvmTest.dependencies {
            implementation(libs.junit)
        }
    }
}

kover {
    currentProject {
        createVariant("merged") {
            add("jvm")
        }
    }
}

val installFlowDebuggerBinary = tasks.register<Copy>("installFlowDebuggerBinary") {
    val hostTarget = kotlin.targets.getByName("host") as org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
    val binary = hostTarget.binaries.getExecutable("RELEASE")
    dependsOn(binary.linkTaskProvider)
    from(binary.outputDirectory)
    into(rootProject.file("tools"))
    val isWindows = org.gradle.internal.os.OperatingSystem.current().isWindows
    include("flow_debugger.kexe", "flow_debugger.exe")
    rename { if (isWindows) "flow_debugger.exe" else "flow_debugger" }
    doLast {
        val toolsDir = rootProject.file("tools")
        if (org.gradle.internal.os.OperatingSystem.current().isMacOsX) {
            val binaryFile = toolsDir.resolve("flow_debugger")
            if (binaryFile.exists()) {
                ProcessBuilder("codesign", "-f", "-s", "-", binaryFile.absolutePath).inheritIO().start().waitFor()
            }
        }
        if (isWindows) {
            val src = toolsDir.resolve("flow_debugger.exe")
            val dst = toolsDir.resolve("audit_layout.exe")
            if (src.exists()) {
                src.copyTo(dst, overwrite = true)
            }
        } else {
            ProcessBuilder("ln", "-sf", "flow_debugger", "audit_layout")
                .directory(toolsDir)
                .inheritIO()
                .start()
                .waitFor()
        }
    }
}

val installAuditLayoutBinary = tasks.register("installAuditLayoutBinary") {
    dependsOn(installFlowDebuggerBinary)
}

tasks.named("assemble") {
    dependsOn(installFlowDebuggerBinary, installAuditLayoutBinary)
}

tasks.register("macosArm64Test") {
    dependsOn("hostTest")
}

val pitestConfiguration = configurations.create("pitest")

dependencies {
    pitestConfiguration(libs.pitest.command.line)
}

fun registerCliPitestShard(
    taskName: String,
    reportSubdir: String,
    targetClasses: String,
    shardDescription: String,
    extraExcluded: String = ""
): TaskProvider<JavaExec> = tasks.register<JavaExec>(taskName) {
    group = "verification"
    description = shardDescription
    dependsOn("compileKotlinJvm", "compileTestKotlinJvm")

    val jvmTestTask = tasks.named<Test>("jvmTest")
    val reportDir = layout.buildDirectory.dir("reports/$reportSubdir").get().asFile
    val jvmMainClassesDir = layout.buildDirectory.dir("classes/kotlin/jvm/main").get().asFile

    inputs.property("targetClasses", targetClasses)
    inputs.property("extraExcluded", extraExcluded)
    inputs.files(jvmMainClassesDir)
    inputs.files(files({ jvmTestTask.get().testClassesDirs }))
    outputs.file(reportDir.resolve("mutations.xml"))

    classpath = pitestConfiguration + files(jvmMainClassesDir) + files({ jvmTestTask.get().classpath })

    mainClass.set("org.pitest.mutationtest.commandline.MutationCoverageReport")

    val excludedClasses = "*Test,*Test\$*,*TestKt,*TestKt\$*,*\$\$serializer,*\$\$inlined\$*,com.jefferyforbes.flowdebugger.cli.fixtures.*$extraExcluded"
    args(
        "--reportDir", reportDir.absolutePath,
        "--targetClasses", targetClasses,
        "--targetTests", "com.jefferyforbes.flowdebugger.cli.*Test",
        "--mutableCodePaths", jvmMainClassesDir.absolutePath,
        "--excludedClasses", excludedClasses,
        "--sourceDirs", "${projectDir}/src/commonMain/kotlin,${projectDir}/src/jvmMain/kotlin",
        "--avoidCallsTo", "java.util.logging,org.apache.log4j,org.apache.logging.log4j,org.slf4j,org.apache.commons.logging,org.jboss.logging",
        "--outputFormats", "HTML,XML,CSV",
        "--threads", Runtime.getRuntime().availableProcessors().coerceIn(2, 8).toString(),
        "--timestampedReports=false"
    )
}

val pitestCliCrawl = registerCliPitestShard(
    taskName = "pitestCliCrawl",
    reportSubdir = "pitest-cli-crawl",
    targetClasses = "com.jefferyforbes.flowdebugger.cli.crawl.*",
    shardDescription = "Executes Pitest mutation testing on CLI crawl package."
)

val pitestCliMedia = registerCliPitestShard(
    taskName = "pitestCliMedia",
    reportSubdir = "pitest-cli-media",
    targetClasses = "com.jefferyforbes.flowdebugger.cli.capture.*,com.jefferyforbes.flowdebugger.cli.diff.*,com.jefferyforbes.flowdebugger.cli.ffmpeg.*",
    shardDescription = "Executes Pitest mutation testing on CLI capture, diff, and ffmpeg packages."
)

val pitestCliTransport = registerCliPitestShard(
    taskName = "pitestCliTransport",
    reportSubdir = "pitest-cli-transport",
    targetClasses = "com.jefferyforbes.flowdebugger.cli.adb.*,com.jefferyforbes.flowdebugger.cli.ios.*,com.jefferyforbes.flowdebugger.cli.mcp.*,com.jefferyforbes.flowdebugger.cli.transport.*",
    shardDescription = "Executes Pitest mutation testing on CLI adb, ios, mcp, and transport packages."
)

val pitestCliAudit = registerCliPitestShard(
    taskName = "pitestCliAudit",
    reportSubdir = "pitest-cli-audit",
    targetClasses = "com.jefferyforbes.flowdebugger.cli.audit.*,com.jefferyforbes.flowdebugger.cli.codegen.*,com.jefferyforbes.flowdebugger.cli.parity.*,com.jefferyforbes.flowdebugger.cli.platform.*",
    shardDescription = "Executes Pitest mutation testing on CLI audit, codegen, parity, and platform packages."
)

val pitestCliEntry = registerCliPitestShard(
    taskName = "pitestCliEntry",
    reportSubdir = "pitest-cli-entry",
    targetClasses = "com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli*",
    shardDescription = "Executes Pitest mutation testing on FlowDebuggerCli."
)

val pitestCliCore = registerCliPitestShard(
    taskName = "pitestCliCore",
    reportSubdir = "pitest-cli-core",
    targetClasses = "com.jefferyforbes.flowdebugger.cli.*",
    shardDescription = "Executes Pitest mutation testing on remaining CLI root classes.",
    extraExcluded = ",com.jefferyforbes.flowdebugger.cli.FlowDebuggerCli*,com.jefferyforbes.flowdebugger.cli.crawl.*,com.jefferyforbes.flowdebugger.cli.capture.*,com.jefferyforbes.flowdebugger.cli.diff.*,com.jefferyforbes.flowdebugger.cli.ffmpeg.*,com.jefferyforbes.flowdebugger.cli.adb.*,com.jefferyforbes.flowdebugger.cli.ios.*,com.jefferyforbes.flowdebugger.cli.mcp.*,com.jefferyforbes.flowdebugger.cli.transport.*,com.jefferyforbes.flowdebugger.cli.audit.*,com.jefferyforbes.flowdebugger.cli.codegen.*,com.jefferyforbes.flowdebugger.cli.parity.*,com.jefferyforbes.flowdebugger.cli.platform.*"
)

tasks.register("pitest") {
    group = "verification"
    description = "Executes sharded Pitest mutation testing on CLI JVM tests and merges reports/pitest/mutations.xml."
    dependsOn(pitestCliCrawl, pitestCliMedia, pitestCliTransport, pitestCliAudit, pitestCliEntry, pitestCliCore)
    val shardFiles = listOf(
        layout.buildDirectory.file("reports/pitest-cli-crawl/mutations.xml"),
        layout.buildDirectory.file("reports/pitest-cli-media/mutations.xml"),
        layout.buildDirectory.file("reports/pitest-cli-transport/mutations.xml"),
        layout.buildDirectory.file("reports/pitest-cli-audit/mutations.xml"),
        layout.buildDirectory.file("reports/pitest-cli-entry/mutations.xml"),
        layout.buildDirectory.file("reports/pitest-cli-core/mutations.xml")
    )
    val mergedReportProvider = layout.buildDirectory.file("reports/pitest/mutations.xml")
    inputs.files(shardFiles)
    outputs.file(mergedReportProvider)
    doLast {
        val mergedReport = mergedReportProvider.get().asFile
        check(mergedReport.parentFile.exists() || mergedReport.parentFile.mkdirs()) {
            "Failed to create merged Pitest directory: ${mergedReport.parentFile.absolutePath}"
        }
        val docBuilder = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            isXIncludeAware = false
        }.newDocumentBuilder()
        val mergedDoc = docBuilder.newDocument()
        val root = mergedDoc.createElement("mutations").apply {
            setAttribute("partial", "true")
            mergedDoc.appendChild(this)
        }
        for (provider in shardFiles) {
            val shard = provider.get().asFile
            if (!shard.exists()) {
                throw GradleException("Missing CLI Pitest shard XML report: ${shard.absolutePath}")
            }
            val shardDoc = docBuilder.parse(shard)
            val mutations = shardDoc.getElementsByTagName("mutation")
            for (i in 0 until mutations.length) {
                root.appendChild(mergedDoc.importNode(mutations.item(i), true))
            }
        }
        val transformer = TransformerFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        }.newTransformer()
        transformer.transform(DOMSource(mergedDoc), StreamResult(mergedReport))
    }
}

tasks.register<JavaExec>("pitestAutonomous") {
    group = "verification"
    description = "Executes targeted Pitest mutation testing on autonomous KMP testing components."
    dependsOn("compileKotlinJvm", "compileTestKotlinJvm")

    val jvmTestTask = tasks.named<Test>("jvmTest")
    val reportDir = layout.buildDirectory.dir("reports/pitest-autonomous").get().asFile
    val jvmMainClassesDir = layout.buildDirectory.dir("classes/kotlin/jvm/main").get().asFile

    classpath = pitestConfiguration + files(jvmMainClassesDir) + files({ jvmTestTask.get().classpath })
    mainClass.set("org.pitest.mutationtest.commandline.MutationCoverageReport")

    args(
        "--reportDir", reportDir.absolutePath,
        "--targetClasses", "com.jefferyforbes.flowdebugger.cli.codegen.*,com.jefferyforbes.flowdebugger.cli.parity.*,com.jefferyforbes.flowdebugger.cli.crawl.LazyScrollDriver*",
        "--targetTests", "com.jefferyforbes.flowdebugger.cli.codegen.*Test,com.jefferyforbes.flowdebugger.cli.AutonomousIntegrationTest",
        "--mutableCodePaths", jvmMainClassesDir.absolutePath,
        "--excludedClasses", "*Test,*Test\$*,*TestKt,*TestKt\$*,*\$\$serializer,*\$\$inlined\$*",
        "--sourceDirs", "${projectDir}/src/commonMain/kotlin,${projectDir}/src/jvmMain/kotlin",
        "--outputFormats", "HTML,XML,CSV",
        "--threads", Runtime.getRuntime().availableProcessors().coerceIn(2, 8).toString(),
        "--timestampedReports=false"
    )
}
