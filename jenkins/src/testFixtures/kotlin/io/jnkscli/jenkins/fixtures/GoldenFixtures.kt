package io.jnkscli.jenkins.fixtures

/**
 * Loads the 11 Phase 0 Jenkins 2.580.3 LTS golden JSON fixtures from `fixtures/`.
 */
object GoldenFixtures {
    const val WHOAMI = "whoami.json"
    const val JOB_UNBUILT = "job-unbuilt.json"
    const val JOB_PARAMETER_DEFINITIONS = "job-parameter-definitions.json"
    const val QUEUE_ITEM_WAITING = "queue-item-waiting.json"
    const val QUEUE_ITEM_ASSIGNED = "queue-item-assigned.json"
    const val QUEUE_ITEM_CANCELLED = "queue-item-cancelled.json"
    const val RUN_PARENT = "run-parent.json"
    const val RUN_DOWNSTREAM = "run-downstream.json"
    const val WFAPI_DESCRIBE = "wfapi-describe.json"
    const val TEST_REPORT = "test-report.json"
    const val FOLDER_BATCH_TREE = "folder-batch-tree.json"

    val ALL: List<String> =
        listOf(
            WHOAMI,
            JOB_UNBUILT,
            JOB_PARAMETER_DEFINITIONS,
            QUEUE_ITEM_WAITING,
            QUEUE_ITEM_ASSIGNED,
            QUEUE_ITEM_CANCELLED,
            RUN_PARENT,
            RUN_DOWNSTREAM,
            WFAPI_DESCRIBE,
            TEST_REPORT,
            FOLDER_BATCH_TREE,
        )

    fun load(name: String): String {
        val resourcePath = "fixtures/$name"
        val stream =
            GoldenFixtures::class.java.classLoader.getResourceAsStream(resourcePath)
                ?: error("Golden fixture not found on classpath: $resourcePath")
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
}
