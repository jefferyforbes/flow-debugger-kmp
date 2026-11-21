import kotlinx.kover.gradle.plugin.dsl.AggregationType
import kotlinx.kover.gradle.plugin.dsl.CoverageUnit

plugins {
    alias(libs.plugins.androidLibrary) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.jetbrainsCompose) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinSerialization) apply false
    alias(libs.plugins.kotlinx.kover)
}

dependencies {
    kover(project(":flow-debugger"))
}

kover {
    currentProject {
        createVariant("merged") {}
    }
    reports {
        variant("merged") {
            verify {
                rule {
                    minBound(80, CoverageUnit.LINE, AggregationType.COVERED_PERCENTAGE)
                }
            }
        }
    }
}

tasks.named("koverVerify") {
    dependsOn("koverVerifyMerged")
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

tasks.register("pitestVerify") {
    group = "verification"
    description = "Verifies combined Pitest killed count (>= 4000) and test strength (>= 85.0%)."
    dependsOn(":flow-debugger:pitestAndroid", ":flow-debugger:pitestDesktop")
    doLast {
        val reportFiles = listOf(
            project(":flow-debugger").layout.buildDirectory.file("reports/pitest-android/mutations.csv").get().asFile,
            project(":flow-debugger").layout.buildDirectory.file("reports/pitest-desktop/mutations.csv").get().asFile
        )
        var killed = 0
        var survived = 0
        for (csv in reportFiles) {
            if (!csv.exists()) {
                throw GradleException("Missing Pitest CSV report: ${csv.absolutePath}")
            }
            csv.forEachLine { line ->
                if (line.isBlank()) return@forEachLine
                val cols = line.split(",")
                if (cols.size < 6) return@forEachLine
                when (cols[5].trim()) {
                    "KILLED", "TIMED_OUT" -> killed++
                    "SURVIVED" -> survived++
                }
            }
        }
        val covered = killed + survived
        val strength = if (covered > 0) (killed * 100.0) / covered else 0.0
        logger.lifecycle("Pitest summary: killed=$killed, survived=$survived, covered=$covered, testStrength=${"%.2f".format(strength)}%")
        if (killed < 4000 || strength < 85.0) {
            throw GradleException("Pitest gate failed: killed=$killed (min 4000), testStrength=${"%.2f".format(strength)}% (min 85.0%)")
        }
    }
}


