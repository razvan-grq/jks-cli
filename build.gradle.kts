plugins {
    base
    `test-report-aggregation`
    `jacoco-report-aggregation`
}

group = "io.jnkscli"
version = providers.gradleProperty("jnksVersion").get()

dependencies {
    testReportAggregation(projects.core.model)
    testReportAggregation(projects.core.io)
    testReportAggregation(projects.core.config)
    testReportAggregation(projects.jenkins)
    testReportAggregation(projects.os)
    testReportAggregation(projects.cli)

    jacocoAggregation(projects.core.model)
    jacocoAggregation(projects.core.io)
    jacocoAggregation(projects.core.config)
    jacocoAggregation(projects.jenkins)
    jacocoAggregation(projects.os)
    jacocoAggregation(projects.cli)
}

@Suppress("UnstableApiUsage")
reporting {
    reports {
        create<AggregateTestReport>("testAggregateTestReport") {
            testSuiteName = "test"
        }
        create<JacocoCoverageReport>("testCodeCoverageReport") {
            testSuiteName = "test"
        }
        create<JacocoCoverageReport>("integrationTestCodeCoverageReport") {
            testSuiteName = "integrationTest"
        }
    }
}

tasks.register<JacocoReport>("combinedCodeCoverageReport") {
    group = "verification"
    description = "Generates an aggregated JaCoCo coverage report combining unit and integration tests."
    val unitReport = tasks.named<JacocoReport>("testCodeCoverageReport")
    val integrationReport = tasks.named<JacocoReport>("integrationTestCodeCoverageReport")
    dependsOn(unitReport, integrationReport)
    executionData.from(unitReport.map { it.executionData })
    executionData.from(integrationReport.map { it.executionData })
    classDirectories.from(unitReport.map { it.classDirectories })
    sourceDirectories.from(unitReport.map { it.sourceDirectories })
    reports {
        xml.required = true
        html.required = true
    }
}
