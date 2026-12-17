plugins {
    base
    `test-report-aggregation`
    `jacoco-report-aggregation`
}

group = "io.jkscli"
version = "0.1.0-SNAPSHOT"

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
    }
}
