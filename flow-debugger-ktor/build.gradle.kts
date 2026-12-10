plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.kotlinx.kover)
    `maven-publish`
}

group = providers.gradleProperty("VERSION_GROUP").get()
version = providers.gradleProperty("VERSION_NAME").get()

kotlin {
    androidLibrary {
        namespace = "com.jefferyforbes.flowdebugger.ktor"
        compileSdk = 35
        minSdk = 24
        withHostTest {}
    }

    iosX64()
    iosArm64()
    iosSimulatorArm64()
    jvm("desktop")

    jvmToolchain(21)

    sourceSets {
        commonMain.dependencies {
            api(project(":flow-debugger"))
            implementation(libs.ktor.client.core)
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.ktor.client.mock)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

kover {
    currentProject {
        createVariant("merged") {
            add("android")
            add("desktop")
        }
    }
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
            name.set("Flow Debugger Ktor")
            description.set("Kotlin Multiplatform Ktor HttpClientEngine adapter for Flow Debugger fault injection and HTTP telemetry.")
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
