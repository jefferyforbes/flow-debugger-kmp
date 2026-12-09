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
