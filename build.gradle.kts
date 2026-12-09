import kotlinx.kover.gradle.plugin.dsl.AggregationType
import kotlinx.kover.gradle.plugin.dsl.CoverageUnit
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

plugins {
    alias(libs.plugins.androidLibrary) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.jetbrainsCompose) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinSerialization) apply false
    alias(libs.plugins.kotlinx.kover)
}

dependencies {
    kover(project(":flow-debugger"))
    kover(project(":flow-debugger-okhttp"))
    kover(project(":flow-debugger-ktor"))
    kover(project(":cli"))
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
    dependsOn(":flow-debugger:check", ":flow-debugger-okhttp:check", ":flow-debugger-ktor:check", ":cli:check")
}

tasks.register("test") {
    group = "verification"
    description = "Runs all unit tests across all subprojects."
    dependsOn(":flow-debugger:allTests", ":flow-debugger-okhttp:test", ":flow-debugger-ktor:allTests", ":cli:allTests")
}

tasks.register("pitest") {
    group = "verification"
    description = "Runs Pitest mutation testing across core library and CLI."
    dependsOn(":flow-debugger:pitest", ":cli:pitest")
}

tasks.register("macosArm64Test") {
    group = "verification"
    description = "Runs native CLI tests on macOS Arm64."
    dependsOn(":cli:hostTest")
}

tasks.register("pitestVerify") {
    group = "verification"
    description = "Verifies combined Pitest killed count (>= 4000) and test strength (>= 85.0%)."
    dependsOn(":flow-debugger:pitestAndroid", ":flow-debugger:pitestDesktop", ":cli:pitest")
    doLast {
        val reportFiles = listOf(
            project(":flow-debugger").layout.buildDirectory.file("reports/pitest-android/mutations.xml").get().asFile,
            project(":flow-debugger").layout.buildDirectory.file("reports/pitest-desktop/mutations.xml").get().asFile,
            project(":cli").layout.buildDirectory.file("reports/pitest/mutations.xml").get().asFile
        )
        var killed = 0
        var survived = 0
        var noCoverage = 0
        val docBuilder = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            isXIncludeAware = false
        }.newDocumentBuilder()
        for (xml in reportFiles) {
            if (!xml.exists()) {
                throw GradleException("Missing Pitest XML report: ${xml.absolutePath}")
            }
            val doc = docBuilder.parse(xml)
            val mutations = doc.getElementsByTagName("mutation")
            for (i in 0 until mutations.length) {
                val status = mutations.item(i).attributes?.getNamedItem("status")?.nodeValue?.trim()
                when (status) {
                    "KILLED", "TIMED_OUT" -> killed++
                    "SURVIVED" -> survived++
                    "NO_COVERAGE" -> noCoverage++
                }
            }
        }
        val covered = killed + survived
        val strength = if (covered > 0) (killed * 100.0) / covered else 0.0
        logger.lifecycle(
            "Pitest summary: killed=$killed, survived=$survived, covered=$covered, " +
                "testStrength=${"%.2f".format(strength)}%, noCoverage=$noCoverage"
        )
        if (killed < 4000 || strength < 85.0) {
            throw GradleException(
                "Pitest gate failed: killed=$killed (min 4000), " +
                    "testStrength=${"%.2f".format(strength)}% (min 85.0%)"
            )
        }
    }
}


