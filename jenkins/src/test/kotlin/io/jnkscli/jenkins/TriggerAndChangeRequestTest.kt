package io.jnkscli.jenkins

import io.jnkscli.core.model.RunId
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.RuntimeJnksException
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.fixtures.givenJenkins
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TriggerAndChangeRequestTest {
    @Test
    @Spec("COMMANDS-02", "TRIGGER-04")
    fun `multibranch PR and MR child jobs use decoded name for canonical runId and carry displayName as title`(): Unit =
        runBlocking {
            val server =
                givenJenkins {
                    job("Platform/Service-A") {
                        child("feature/login") {
                            run(10, result = RunStatus.SUCCESS)
                        }
                        child("PR-403") {
                            changeRequest(
                                id = "403",
                                sourceBranch = "feature/login",
                                targetBranch = "main",
                                title = "feat(auth): fix #42: colon & hash",
                                url = "https://github.com/org/repo/pull/403",
                                provider = "github",
                            )
                            run(7, result = RunStatus.SUCCESS)
                        }
                        child("MR-88") {
                            changeRequest(
                                id = "88",
                                sourceBranch = "feature/gitlab-flow",
                                targetBranch = "develop",
                                title = "MR !88: support gitlab",
                                url = "https://gitlab.example.com/org/repo/-/merge_requests/88",
                                provider = "gitlab",
                            )
                            run(3, result = RunStatus.FAILURE)
                        }
                        child("MR-99") {
                            changeRequest(
                                id = "99",
                                sourceBranch = null,
                                targetBranch = null,
                                title = "Unsupported plugin MR",
                                provider = "unknown",
                            )
                            run(1, result = RunStatus.SUCCESS)
                        }
                    }
                }

            JenkinsClient(
                JenkinsConnectionConfig(baseUrl = server.baseUrl, user = "jdoe", token = "tok"),
                engine = server.engine,
            ).use { client ->
                val tree =
                    client.getJobTree(
                        jenkinsPath = "Platform/Service-A",
                        buildsPerJob = 5,
                        profileName = "work",
                        jobAliasResolver = { if (it == "Platform/Service-A") "service-a" else it },
                    )

                val prChild = tree.children.first { it.decodedName == "PR-403" }
                assertEquals("feat(auth): fix #42: colon & hash", prChild.title)
                assertEquals("feature/login", prChild.changeRequest?.sourceBranch)
                assertEquals("main", prChild.changeRequest?.targetBranch)
                val prRun = prChild.builds.single()
                assertEquals("service-a:PR-403#7", prRun.runId)
                assertEquals("PR-403", prRun.child)
                assertEquals("feat(auth): fix #42: colon & hash", prRun.title)
                // Must round-trip cleanly through RunId.parse!
                val parsed = RunId.parse(prRun.runId)
                assertEquals("service-a", parsed.job)
                assertEquals("PR-403", parsed.child)

                val gitlabChild = tree.children.first { it.decodedName == "MR-88" }
                assertEquals("feature/gitlab-flow", gitlabChild.changeRequest?.sourceBranch)
                assertEquals("develop", gitlabChild.changeRequest?.targetBranch)
                assertEquals("service-a:MR-88#3", gitlabChild.builds.single().runId)

                val unknownChild = tree.children.first { it.decodedName == "MR-99" }
                val unknownCr = assertNotNull(unknownChild.changeRequest)
                assertNull(unknownCr.sourceBranch)

                val branchChild = tree.children.first { it.decodedName == "feature/login" }
                assertNull(branchChild.title)
                assertNull(branchChild.changeRequest)
            }
        }

    @Test
    @Spec("TRIGGER-01", "TRIGGER-03", "TRIGGER-05")
    fun `triggerBuild uses buildWithParameters for parameterized jobs, build for unparameterized, and retries crumb`(): Unit =
        runBlocking {
            val server =
                givenJenkins {
                    requireAuth("jdoe", "tok")
                    requireCrumb("Jenkins-Crumb", "secret-crumb-99")
                    triggerReturnsQueueId("Platform/ParamJob", queueId = 501L)
                    triggerReturnsQueueId("Platform/PlainJob", queueId = 502L)
                    job("Platform/ParamJob") {
                        param("TARGET_ENV", choices = listOf("NONE", "STAGING"), default = "NONE")
                        param("RUN_E2E", default = "false", type = "BooleanParameterDefinition")
                    }
                    job("Platform/PlainJob")
                }

            JenkinsClient(
                JenkinsConnectionConfig(baseUrl = server.baseUrl, user = "jdoe", token = "tok"),
                engine = server.engine,
            ).use { client ->
                val inspection = client.getJobDetails("Platform/ParamJob")
                assertEquals(2, inspection.parameterDefinitions.size)

                val paramResult =
                    client.triggerBuild(
                        jenkinsJobPath = "Platform/ParamJob",
                        params = mapOf("TARGET_ENV" to "STAGING", "RUN_E2E" to "true"),
                        hasParameterDefinitions = true,
                    )
                assertEquals(501L, paramResult.queueId)
                assertTrue(paramResult.queueUrl.endsWith("/queue/item/501/"))

                val plainResult =
                    client.triggerBuild(
                        jenkinsJobPath = "Platform/PlainJob",
                        params = emptyMap(),
                        hasParameterDefinitions = false,
                    )
                assertEquals(502L, plainResult.queueId)

                val postReqs = server.recordedRequests.filter { it.method == "POST" }
                assertTrue(postReqs.any { it.url.endsWith("/buildWithParameters") && it.body?.contains("TARGET_ENV=STAGING") == true })
                assertTrue(postReqs.any { it.url.endsWith("/build") && it.body.isNullOrEmpty() })
                assertTrue(postReqs.any { it.headers["Jenkins-Crumb"] == "secret-crumb-99" })
            }
        }

    @Test
    @Spec("AUTH-03", "TRIGGER-05")
    fun `triggerBuild refuses HTTP redirect on POST without following`(): Unit =
        runBlocking {
            val server =
                givenJenkins {
                    job("Platform/RedirectJob")
                    redirect("/job/Platform/job/RedirectJob/build", "https://evil.example.com/steal", status = 302)
                }

            JenkinsClient(
                JenkinsConnectionConfig(baseUrl = server.baseUrl, user = "jdoe", token = "tok"),
                engine = server.engine,
            ).use { client ->
                assertFailsWith<RuntimeJnksException> {
                    client.triggerBuild(
                        jenkinsJobPath = "Platform/RedirectJob",
                        hasParameterDefinitions = false,
                    )
                }
                assertTrue(server.recordedRequests.none { it.url.contains("evil.example.com") })
            }
        }

    @Test
    @Spec("AUTH-02", "AUTH-03", "TRIGGER-05")
    fun `triggerBuild rejects forged crumb headers, cross-origin Location, non-201 status, and queueId zero`(): Unit =
        runBlocking {
            // H2: crumbIssuer attempting to overwrite Authorization header is rejected
            val badCrumbServer =
                givenJenkins {
                    requireCrumb("Authorization", "Basic evil")
                    job("Platform/CrumbJob")
                }
            JenkinsClient(
                JenkinsConnectionConfig(baseUrl = badCrumbServer.baseUrl, user = "jdoe", token = "tok"),
                engine = badCrumbServer.engine,
            ).use { client ->
                assertFailsWith<RuntimeJnksException> {
                    client.triggerBuild("Platform/CrumbJob", hasParameterDefinitions = false)
                }
            }

            // H3: cross-origin Location header on 201 Created is rejected
            val crossOriginLoc =
                givenJenkins {
                    job("Platform/LocJob")
                    rawEndpoint(
                        "/job/Platform/job/LocJob/build",
                        body = "",
                        status = 201,
                        extraHeaders = mapOf("Location" to "https://evil.example.com/queue/item/42/"),
                    )
                }
            JenkinsClient(
                JenkinsConnectionConfig(baseUrl = crossOriginLoc.baseUrl, user = "jdoe", token = "tok"),
                engine = crossOriginLoc.engine,
            ).use { client ->
                assertFailsWith<RuntimeJnksException> {
                    client.triggerBuild("Platform/LocJob", hasParameterDefinitions = false)
                }
            }

            // H3 + M1: non-positive queueId (0) and HTTP 200 OK instead of 201 are rejected
            val zeroQueueServer =
                givenJenkins {
                    job("Platform/ZeroJob")
                    rawEndpoint(
                        "/job/Platform/job/ZeroJob/build",
                        body = "",
                        status = 201,
                        extraHeaders = mapOf("Location" to "https://jenkins.example.com/queue/item/0/"),
                    )
                    job("Platform/Ok200Job")
                    rawEndpoint(
                        "/job/Platform/job/Ok200Job/build",
                        body = "<html>login</html>",
                        status = 200,
                        extraHeaders = mapOf("Location" to "https://jenkins.example.com/queue/item/7/"),
                    )
                }
            JenkinsClient(
                JenkinsConnectionConfig(baseUrl = zeroQueueServer.baseUrl, user = "jdoe", token = "tok"),
                engine = zeroQueueServer.engine,
            ).use { client ->
                assertFailsWith<RuntimeJnksException> {
                    client.triggerBuild("Platform/ZeroJob", hasParameterDefinitions = false)
                }
                assertFailsWith<RuntimeJnksException> {
                    client.triggerBuild("Platform/Ok200Job", hasParameterDefinitions = false)
                }
            }
        }
}
