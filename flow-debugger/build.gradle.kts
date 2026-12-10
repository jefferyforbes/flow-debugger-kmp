import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.jetbrainsCompose)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.kotlinx.kover)
    `maven-publish`
}

group = providers.gradleProperty("VERSION_GROUP").get()
version = providers.gradleProperty("VERSION_NAME").get()

composeCompiler {
    stabilityConfigurationFiles.add(rootProject.layout.projectDirectory.file("stability_config.conf"))
}

kover {
    currentProject {
        createVariant("merged") {
            add("android")
            add("desktop")
        }
    }
    reports {
        filters {
            excludes {
                classes("*.ComposableSingletons*", "*$\$serializer")
            }
        }
    }
}

kotlin {
    androidLibrary {
        namespace = "com.jefferyforbes.flowdebugger"
        compileSdk = 35
        minSdk = 24
        optimization {
            consumerKeepRules.files("consumer-rules.pro")
            consumerKeepRules.publish = true
        }
        withHostTest {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }

    val enableReleaseFrameworks = project.findProperty("flowdebugger.releaseFrameworks") == "true" || System.getenv("CI") != null
    val frameworkBuildTypes = if (enableReleaseFrameworks) {
        listOf(org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.DEBUG, org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.RELEASE)
    } else {
        listOf(org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.DEBUG)
    }

    listOf(
        iosX64(),
        iosArm64(),
        iosSimulatorArm64()
    ).forEach { iosTarget ->
        iosTarget.binaries.framework(frameworkBuildTypes) {
            baseName = "FlowDebugger"
            isStatic = true
        }
    }

    jvm("desktop")

    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)
    applyDefaultHierarchyTemplate {
        common {
            group("jvmCommon") {
                withCompilations { it.target.name == "android" || it.target.name == "desktop" }
            }
        }
    }

    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    jvmToolchain(21)

    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material)
            implementation(libs.androidx.lifecycle.runtimeCompose)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }

        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }

        androidMain.dependencies {
            // Core Android views and Compose interop provided by commonMain compose.foundation
        }

        getByName("androidHostTest").dependencies {
            implementation(libs.junit)
            implementation(libs.mockk)
            implementation(libs.assertj)
            implementation(libs.org.json)
        }

        iosMain.dependencies {
            // Stubbed for Phase 2
        }

        getByName("desktopMain") {
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation(libs.kotlinx.coroutines.swing)
            }
        }

        getByName("desktopTest") {
            dependencies {
                implementation(libs.compose.uiTest)
            }
        }
    }
}

val pitestConfiguration = configurations.create("pitest")

tasks.withType<Test>().configureEach {
    maxHeapSize = "1024m"
}

dependencies {
    pitestConfiguration(libs.pitest.command.line)
}

private data class PitestShardTuning(
    val threads: String = Runtime.getRuntime().availableProcessors().coerceIn(2, 4).toString(),
    val timeoutConst: String = "10000",
    val mutationUnitSize: String = "15"
)

private fun registerAndroidPitestShard(
    taskName: String,
    reportSubdir: String,
    targetClasses: String,
    shardDescription: String,
    tuning: PitestShardTuning = PitestShardTuning()
): TaskProvider<JavaExec> = tasks.register<JavaExec>(taskName) {
    group = "verification"
    description = shardDescription
    dependsOn("compileAndroidMain", "compileAndroidHostTest")

    val testTask = tasks.named<Test>("testAndroidHostTest")
    val reportDir = layout.buildDirectory.dir("reports/$reportSubdir").get().asFile
    val androidMainClassesDir = layout.buildDirectory.dir("classes/kotlin/android/main").get().asFile

    inputs.property("targetClasses", targetClasses)
    inputs.files(androidMainClassesDir)
    inputs.files(files({ testTask.get().testClassesDirs }))
    outputs.file(reportDir.resolve("mutations.xml"))

    classpath = pitestConfiguration + files(androidMainClassesDir) + files({ testTask.get().classpath })

    mainClass.set("org.pitest.mutationtest.commandline.MutationCoverageReport")

    args(
        "--reportDir", reportDir.absolutePath,
        "--targetClasses", targetClasses,
        "--targetTests", "com.jefferyforbes.flowdebugger.*Test",
        "--mutableCodePaths", androidMainClassesDir.absolutePath,
        "--excludedClasses", "*Test,*Test\$*,*TestKt,*TestKt\$*,com.jefferyforbes.flowdebugger.fixtures.*,*.ComposableSingletons*,*\$\$serializer,*\$\$inlined\$*,com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerKt*,com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerTabsKt*",
        "--sourceDirs", "${projectDir}/src/commonMain/kotlin,${projectDir}/src/androidMain/kotlin",
        "--avoidCallsTo", "java.util.logging,org.apache.log4j,org.apache.logging.log4j,org.slf4j,org.apache.commons.logging,org.jboss.logging,androidx.compose.runtime.ComposerKt,androidx.compose.runtime.Composer",
        "--outputFormats", "HTML,XML,CSV",
        "--threads", tuning.threads,
        "--mutationUnitSize", tuning.mutationUnitSize,
        "--timeoutConst", tuning.timeoutConst,
        "--timestampedReports=false"
    )
}

val pitestAndroidCore = registerAndroidPitestShard(
    taskName = "pitestAndroidCore",
    reportSubdir = "pitest-android-core",
    targetClasses = "com.jefferyforbes.flowdebugger.FlowDebugger*,com.jefferyforbes.flowdebugger.controller.ManifestEpoch*,com.jefferyforbes.flowdebugger.controller.PlatformLock*,com.jefferyforbes.flowdebugger.dispatch.*,com.jefferyforbes.flowdebugger.model.*",
    shardDescription = "Executes Pitest mutation testing on Android Core, Lock, Dispatch, and Model packages."
)

val pitestAndroidController = registerAndroidPitestShard(
    taskName = "pitestAndroidController",
    reportSubdir = "pitest-android-controller",
    targetClasses = "com.jefferyforbes.flowdebugger.controller.FlowDebuggerController*",
    shardDescription = "Executes Pitest mutation testing on Android FlowDebuggerController.",
    tuning = PitestShardTuning(threads = "3", timeoutConst = "10000", mutationUnitSize = "12")
)

val pitestAndroidReceiver = registerAndroidPitestShard(
    taskName = "pitestAndroidReceiver",
    reportSubdir = "pitest-android-receiver",
    targetClasses = "com.jefferyforbes.flowdebugger.receiver.FlowDebuggerBroadcastReceiver*",
    shardDescription = "Executes Pitest mutation testing on Android FlowDebuggerBroadcastReceiver.",
    tuning = PitestShardTuning(threads = "4", timeoutConst = "8000", mutationUnitSize = "12")
)

val pitestAndroidReceiverAuth = registerAndroidPitestShard(
    taskName = "pitestAndroidReceiverAuth",
    reportSubdir = "pitest-android-receiver-auth",
    targetClasses = "com.jefferyforbes.flowdebugger.receiver.BroadcastAuthGuard*,com.jefferyforbes.flowdebugger.receiver.HotReload*",
    shardDescription = "Executes Pitest mutation testing on BroadcastAuthGuard and HotReload.",
    tuning = PitestShardTuning(threads = "4", timeoutConst = "5000", mutationUnitSize = "12")
)

val pitestAndroidReceiverParser = registerAndroidPitestShard(
    taskName = "pitestAndroidReceiverParser",
    reportSubdir = "pitest-android-receiver-parser",
    targetClasses = "com.jefferyforbes.flowdebugger.receiver.ReceiverIntentParser*",
    shardDescription = "Executes Pitest mutation testing on ReceiverIntentParser.",
    tuning = PitestShardTuning(threads = "3", timeoutConst = "12000", mutationUnitSize = "20")
)

val pitestAndroidUi = registerAndroidPitestShard(
    taskName = "pitestAndroidUi",
    reportSubdir = "pitest-android-ui",
    targetClasses = "com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerState*,com.jefferyforbes.flowdebugger.ui.PullTabSuppressionModifierKt*,com.jefferyforbes.flowdebugger.ui.window.*",
    shardDescription = "Executes Pitest mutation testing on Android UI state, pull-tab modifier, and window helpers.",
    tuning = PitestShardTuning(threads = "3", timeoutConst = "12000", mutationUnitSize = "20")
)

val pitestAndroidLifecycle = registerAndroidPitestShard(
    taskName = "pitestAndroidLifecycle",
    reportSubdir = "pitest-android-lifecycle",
    targetClasses = "com.jefferyforbes.flowdebugger.ui.lifecycle.FlowDebuggerLifecycleCallbacks*",
    shardDescription = "Executes Pitest mutation testing on Android FlowDebuggerLifecycleCallbacks.",
    tuning = PitestShardTuning(threads = "3", timeoutConst = "12000", mutationUnitSize = "20")
)

val pitestAndroidLifecycleHelpers = registerAndroidPitestShard(
    taskName = "pitestAndroidLifecycleHelpers",
    reportSubdir = "pitest-android-lifecycle-helpers",
    targetClasses = "com.jefferyforbes.flowdebugger.ui.lifecycle.WindowCallbackWrapper*,com.jefferyforbes.flowdebugger.ui.lifecycle.Api33BackCallbackHelper*,com.jefferyforbes.flowdebugger.ui.lifecycle.DefaultFlowDebuggerLifecycleBridge*,com.jefferyforbes.flowdebugger.ui.lifecycle.FallbackActivityLifecycleOwner*",
    shardDescription = "Executes Pitest mutation testing on Android WindowCallbackWrapper and lifecycle helpers.",
    tuning = PitestShardTuning(threads = "3", timeoutConst = "12000", mutationUnitSize = "20")
)

val pitestAndroidInspectorCore = registerAndroidPitestShard(
    taskName = "pitestAndroidInspectorCore",
    reportSubdir = "pitest-android-inspector-core",
    targetClasses = "com.jefferyforbes.flowdebugger.inspector.LayoutAuditor",
    shardDescription = "Executes Pitest mutation testing on Android LayoutAuditor.",
    tuning = PitestShardTuning(threads = "3", timeoutConst = "12000", mutationUnitSize = "20")
)

val pitestAndroidInspectorStructs = registerAndroidPitestShard(
    taskName = "pitestAndroidInspectorStructs",
    reportSubdir = "pitest-android-inspector-structs",
    targetClasses = "com.jefferyforbes.flowdebugger.inspector.LayoutAuditor\$*",
    shardDescription = "Executes Pitest mutation testing on LayoutAuditor nested structs.",
    tuning = PitestShardTuning(threads = "3", timeoutConst = "12000", mutationUnitSize = "20")
)

val pitestAndroidWindowWriter = registerAndroidPitestShard(
    taskName = "pitestAndroidWindowWriter",
    reportSubdir = "pitest-android-window-writer",
    targetClasses = "com.jefferyforbes.flowdebugger.inspector.WindowRootResolver*,com.jefferyforbes.flowdebugger.inspector.AuditReportWriter*",
    shardDescription = "Executes Pitest mutation testing on WindowRootResolver and AuditReportWriter.",
    tuning = PitestShardTuning(threads = "3", timeoutConst = "12000", mutationUnitSize = "20")
)

val pitestAndroidCompose = registerAndroidPitestShard(
    taskName = "pitestAndroidCompose",
    reportSubdir = "pitest-android-compose",
    targetClasses = "com.jefferyforbes.flowdebugger.inspector.ComposeSemanticsExtractor*,com.jefferyforbes.flowdebugger.inspector.ReflectionMemberCache*",
    shardDescription = "Executes Pitest mutation testing on ComposeSemanticsExtractor and ReflectionMemberCache.",
    tuning = PitestShardTuning(threads = "3", timeoutConst = "12000", mutationUnitSize = "20")
)

val pitestAndroidSpatial = registerAndroidPitestShard(
    taskName = "pitestAndroidSpatial",
    reportSubdir = "pitest-android-spatial",
    targetClasses = "com.jefferyforbes.flowdebugger.inspector.SweepLineLayoutAnalyzer*,com.jefferyforbes.flowdebugger.inspector.PrimitiveBoundsTable*,com.jefferyforbes.flowdebugger.inspector.LayoutDefectDetector*",
    shardDescription = "Executes Pitest mutation testing on SweepLine, PrimitiveBoundsTable, and LayoutDefectDetector.",
    tuning = PitestShardTuning(threads = "2", timeoutConst = "8000", mutationUnitSize = "30")
)

val pitestAndroidActions = registerAndroidPitestShard(
    taskName = "pitestAndroidActions",
    reportSubdir = "pitest-android-actions",
    targetClasses = "com.jefferyforbes.flowdebugger.inspector.UiActionExecutor*,com.jefferyforbes.flowdebugger.inspector.FrameSettlementMonitor*",
    shardDescription = "Executes Pitest mutation testing on UiActionExecutor and FrameSettlementMonitor.",
    tuning = PitestShardTuning(threads = "2", timeoutConst = "8000", mutationUnitSize = "30")
)

val pitestAndroidOverlays = registerAndroidPitestShard(
    taskName = "pitestAndroidOverlays",
    reportSubdir = "pitest-android-overlays",
    targetClasses = "com.jefferyforbes.flowdebugger.inspector.LayoutBoundsOverlayView*,com.jefferyforbes.flowdebugger.inspector.TouchTargetOverlayView*,com.jefferyforbes.flowdebugger.inspector.BaseDebuggerOverlayView*",
    shardDescription = "Executes Pitest mutation testing on Android LayoutBounds, TouchTarget, and BaseDebugger overlays.",
    tuning = PitestShardTuning(threads = "3", timeoutConst = "12000", mutationUnitSize = "20")
)

tasks.register("pitestAndroid") {
    group = "verification"
    description = "Executes Android Pitest mutation shards and merges reports/pitest-android/mutations.xml."
    dependsOn(
        pitestAndroidCore,
        pitestAndroidController,
        pitestAndroidReceiver,
        pitestAndroidReceiverAuth,
        pitestAndroidReceiverParser,
        pitestAndroidUi,
        pitestAndroidLifecycle,
        pitestAndroidLifecycleHelpers,
        pitestAndroidInspectorCore,
        pitestAndroidInspectorStructs,
        pitestAndroidWindowWriter,
        pitestAndroidCompose,
        pitestAndroidSpatial,
        pitestAndroidActions,
        pitestAndroidOverlays
    )
    doLast {
        val shardReports = listOf(
            layout.buildDirectory.file("reports/pitest-android-core/mutations.xml").get().asFile,
            layout.buildDirectory.file("reports/pitest-android-controller/mutations.xml").get().asFile,
            layout.buildDirectory.file("reports/pitest-android-receiver/mutations.xml").get().asFile,
            layout.buildDirectory.file("reports/pitest-android-receiver-auth/mutations.xml").get().asFile,
            layout.buildDirectory.file("reports/pitest-android-receiver-parser/mutations.xml").get().asFile,
            layout.buildDirectory.file("reports/pitest-android-ui/mutations.xml").get().asFile,
            layout.buildDirectory.file("reports/pitest-android-lifecycle/mutations.xml").get().asFile,
            layout.buildDirectory.file("reports/pitest-android-lifecycle-helpers/mutations.xml").get().asFile,
            layout.buildDirectory.file("reports/pitest-android-inspector-core/mutations.xml").get().asFile,
            layout.buildDirectory.file("reports/pitest-android-inspector-structs/mutations.xml").get().asFile,
            layout.buildDirectory.file("reports/pitest-android-window-writer/mutations.xml").get().asFile,
            layout.buildDirectory.file("reports/pitest-android-compose/mutations.xml").get().asFile,
            layout.buildDirectory.file("reports/pitest-android-spatial/mutations.xml").get().asFile,
            layout.buildDirectory.file("reports/pitest-android-actions/mutations.xml").get().asFile,
            layout.buildDirectory.file("reports/pitest-android-overlays/mutations.xml").get().asFile
        )
        val mergedReport = layout.buildDirectory.file("reports/pitest-android/mutations.xml").get().asFile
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
        for (shard in shardReports) {
            if (!shard.exists()) {
                throw GradleException("Missing Pitest shard XML report: ${shard.absolutePath}")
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

tasks.register<JavaExec>("pitestDesktop") {
    group = "verification"
    description = "Executes Pitest mutation testing on Desktop Compose UI and dispatcher tests."
    dependsOn("compileKotlinDesktop", "compileTestKotlinDesktop")

    val desktopTestTask = tasks.named<Test>("desktopTest")
    val reportDir = layout.buildDirectory.dir("reports/pitest-desktop").get().asFile
    val desktopMainClassesDir = layout.buildDirectory.dir("classes/kotlin/desktop/main").get().asFile

    inputs.files(desktopMainClassesDir)
    inputs.files(files({ desktopTestTask.get().testClassesDirs }))
    outputs.file(reportDir.resolve("mutations.xml"))

    classpath = pitestConfiguration + files(desktopMainClassesDir) + files({ desktopTestTask.get().classpath })

    mainClass.set("org.pitest.mutationtest.commandline.MutationCoverageReport")

    args(
        "--reportDir", reportDir.absolutePath,
        "--targetClasses", "com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher*",
        "--targetTests", "com.jefferyforbes.flowdebugger.*Test",
        "--mutableCodePaths", desktopMainClassesDir.absolutePath,
        "--excludedClasses", "*Test,*Test\$*,*TestKt,*TestKt\$*,com.jefferyforbes.flowdebugger.fixtures.*,*.ComposableSingletons*,*\$\$serializer,*\$\$inlined\$*",
        "--sourceDirs", "${projectDir}/src/commonMain/kotlin,${projectDir}/src/desktopMain/kotlin",
        "--jvmArgs", "-Djava.awt.headless=true",
        "--avoidCallsTo", "java.util.logging,org.apache.log4j,org.apache.logging.log4j,org.slf4j,org.apache.commons.logging,org.jboss.logging,androidx.compose.runtime.ComposerKt,androidx.compose.runtime.Composer",
        "--outputFormats", "HTML,XML,CSV",
        "--threads", Runtime.getRuntime().availableProcessors().coerceIn(2, 8).toString(),
        "--timestampedReports=false"
    )
}

tasks.register("pitest") {
    group = "verification"
    description = "Runs both Android and Desktop Pitest mutation testing suites."
    dependsOn("pitestAndroid", "pitestDesktop")
}

tasks.register<JavaExec>("runDesktopSmokeHarness") {
    group = "verification"
    description = "Runs the headless Desktop Compose + DevServer smoke harness for autonomous crawl CI."
    dependsOn("compileKotlinDesktop", "compileTestKotlinDesktop")

    val desktopTestTask = tasks.named<Test>("desktopTest")
    val desktopMainClassesDir = layout.buildDirectory.dir("classes/kotlin/desktop/main").get().asFile
    val desktopTestClassesDir = layout.buildDirectory.dir("classes/kotlin/desktop/test").get().asFile

    classpath = files(desktopMainClassesDir, desktopTestClassesDir) + files({ desktopTestTask.get().classpath })
    workingDir = rootProject.projectDir
    mainClass.set("com.jefferyforbes.flowdebugger.smoke.HeadlessDesktopSmokeHarness")
    jvmArgs("-Djava.awt.headless=true")
}

publishing {
    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/jefferyforbes/flow-debugger-kmp")
            credentials {
                username = providers.gradleProperty("gpr.user")
                    .orElse(providers.environmentVariable("GITHUB_ACTOR"))
                    .orNull
                password = providers.gradleProperty("gpr.key")
                    .orElse(providers.environmentVariable("GITHUB_TOKEN"))
                    .orNull
            }
        }
        maven {
            name = "PagesRepo"
            url = uri(
                providers.gradleProperty("pagesRepoDir")
                    .map { rootProject.file(it) }
                    .getOrElse(rootProject.layout.buildDirectory.dir("pages-maven").get().asFile)
            )
        }
    }
    publications.withType<MavenPublication> {
        pom {
            name.set("Flow Debugger")
            description.set("Kotlin Multiplatform and Jetpack Compose runtime flow debugger, layout auditor, and accessibility inspector.")
            url.set("https://github.com/jefferyforbes/flow-debugger-kmp")
            licenses {
                license {
                    name.set("The Apache License, Version 2.0")
                    url.set("http://www.apache.org/licenses/LICENSE-2.0.txt")
                }
            }
            developers {
                developer {
                    id.set("jefferyforbes")
                    name.set("Jeffery Forbes")
                    email.set("jefferyforbes.1@outlook.com")
                }
            }
            scm {
                connection.set("scm:git:git://github.com/jefferyforbes/flow-debugger-kmp.git")
                developerConnection.set("scm:git:ssh://github.com:jefferyforbes/flow-debugger-kmp.git")
                url.set("https://github.com/jefferyforbes/flow-debugger-kmp")
            }
        }
    }
}

