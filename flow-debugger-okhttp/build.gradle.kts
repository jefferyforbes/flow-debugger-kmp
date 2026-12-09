plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinx.kover)
    `maven-publish`
}

group = providers.gradleProperty("VERSION_GROUP").get()
version = providers.gradleProperty("VERSION_NAME").get()

kotlin {
    jvmToolchain(21)
}

dependencies {
    api(project(":flow-debugger"))
    implementation(libs.okhttp)

    testImplementation(libs.junit)
    testImplementation(kotlin("test"))
}

kover {
    currentProject {
        createVariant("merged") {
            add("jvm")
        }
    }
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            artifactId = "flow-debugger-okhttp"
        }
    }
}
