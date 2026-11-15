plugins {
    alias(libs.plugins.androidLibrary) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.jetbrainsCompose) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinSerialization) apply false
}

tasks.register("check") {
    group = "verification"
    description = "Runs all verification tasks across all subprojects."
    dependsOn(":flow-debugger:check", ":cli:check")
}

tasks.register("test") {
    group = "verification"
    description = "Runs all unit tests across all subprojects."
    dependsOn(":flow-debugger:allTests", ":cli:allTests")
}

tasks.register("pitest") {
    group = "verification"
    description = "Runs Pitest mutation testing on the core library."
    dependsOn(":flow-debugger:pitest")
}

tasks.register("macosArm64Test") {
    group = "verification"
    description = "Runs native CLI tests on macOS Arm64."
    dependsOn(":cli:hostTest")
}


