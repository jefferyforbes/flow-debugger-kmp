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
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            artifactId = "flow-debugger-okhttp"
            pom {
                name.set("Flow Debugger OkHttp")
                description.set("OkHttp interceptor adapter for Flow Debugger fault injection and HTTP telemetry.")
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
}
