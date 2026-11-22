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

dependencies {
    pitestConfiguration(libs.pitest.command.line)
}

tasks.register<JavaExec>("pitestAndroid") {
    group = "verification"
    description = "Executes Pitest mutation testing on Android host unit and integration tests."
    dependsOn("compileAndroidMain", "compileAndroidHostTest")

    val testTask = tasks.named<Test>("testAndroidHostTest")
    val reportDir = layout.buildDirectory.dir("reports/pitest-android").get().asFile
    val androidMainClassesDir = layout.buildDirectory.dir("classes/kotlin/android/main").get().asFile

    classpath = pitestConfiguration + files(androidMainClassesDir) + files({ testTask.get().classpath })

    mainClass.set("org.pitest.mutationtest.commandline.MutationCoverageReport")

    args(
        "--reportDir", reportDir.absolutePath,
        "--targetClasses", "com.jefferyforbes.flowdebugger.*",
        "--targetTests", "com.jefferyforbes.flowdebugger.*Test",
        "--mutableCodePaths", androidMainClassesDir.absolutePath,
        "--excludedClasses", "*Test,*Test\$*,*TestKt,*TestKt\$*,com.jefferyforbes.flowdebugger.fixtures.*,*.ComposableSingletons*,*\$\$serializer,*\$\$inlined\$*,com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerKt*",
        "--sourceDirs", "${projectDir}/src/commonMain/kotlin,${projectDir}/src/androidMain/kotlin",
        "--avoidCallsTo", "java.util.logging,org.apache.log4j,org.apache.logging.log4j,org.slf4j,org.apache.commons.logging,org.jboss.logging,androidx.compose.runtime.ComposerKt,androidx.compose.runtime.Composer",
        "--outputFormats", "HTML,XML,CSV",
        "--timestampedReports=false"
    )
}

tasks.register<JavaExec>("pitestDesktop") {
    group = "verification"
    description = "Executes Pitest mutation testing on Desktop Compose UI and dispatcher tests."
    dependsOn("compileKotlinDesktop", "compileTestKotlinDesktop")

    val desktopTestTask = tasks.named<Test>("desktopTest")
    val reportDir = layout.buildDirectory.dir("reports/pitest-desktop").get().asFile
    val desktopMainClassesDir = layout.buildDirectory.dir("classes/kotlin/desktop/main").get().asFile

    classpath = pitestConfiguration + files(desktopMainClassesDir) + files({ desktopTestTask.get().classpath })

    mainClass.set("org.pitest.mutationtest.commandline.MutationCoverageReport")

    args(
        "--reportDir", reportDir.absolutePath,
        "--targetClasses", "com.jefferyforbes.flowdebugger.ui.FlowDebuggerDrawerKt*,com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher*",
        "--targetTests", "com.jefferyforbes.flowdebugger.*Test",
        "--mutableCodePaths", desktopMainClassesDir.absolutePath,
        "--excludedClasses", "*Test,*Test\$*,*TestKt,*TestKt\$*,com.jefferyforbes.flowdebugger.fixtures.*,*.ComposableSingletons*,*\$\$serializer,*\$\$inlined\$*",
        "--sourceDirs", "${projectDir}/src/commonMain/kotlin,${projectDir}/src/desktopMain/kotlin",
        "--jvmArgs", "-Djava.awt.headless=true",
        "--avoidCallsTo", "java.util.logging,org.apache.log4j,org.apache.logging.log4j,org.slf4j,org.apache.commons.logging,org.jboss.logging,androidx.compose.runtime.ComposerKt,androidx.compose.runtime.Composer,androidx.compose.runtime.Updater",
        "--mutators", "CONDITIONALS_BOUNDARY,INCREMENTS,INVERT_NEGS,NEGATE_CONDITIONALS,VOID_METHOD_CALLS,EMPTY_RETURNS,FALSE_RETURNS,TRUE_RETURNS,PRIMITIVE_RETURNS",
        "--outputFormats", "HTML,XML,CSV",
        "--timestampedReports=false"
    )
}

tasks.register("pitest") {
    group = "verification"
    description = "Runs both Android and Desktop Pitest mutation testing suites."
    dependsOn("pitestAndroid", "pitestDesktop")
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

