package io.jnkscli.cli.milestone2

import io.jnkscli.core.io.SafePathResolver
import io.jnkscli.core.model.RunStatus
import io.jnkscli.core.model.Spec
import io.jnkscli.jenkins.fixtures.JenkinsServerBuilder
import io.jnkscli.jenkins.fixtures.givenJenkins
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Graduated round-2 verifier probes (`TRIGGER-05`, `TRIGGER-06`, `IO-02`, `IO-04`). */
@Spec("TRIGGER-05", "TRIGGER-06", "IO-02", "IO-04")
class TriggerLocationAndDownloadTest : TriggerIntegrationHarness() {
    @Test
    @Spec("TRIGGER-05")
    fun `probe 303 and 201 Location is strictly anchored and never followed`(
        @TempDir home: Path,
    ) {
        fun attempt(
            status: Int,
            loc: String,
            base: String = "https://jenkins.example.com",
        ): Pair<Int, String> {
            val mock =
                givenJenkins(baseUrl = base) {
                    job(svc) { child("dev") {} }
                    rawEndpoint("/job/Platform/job/CI-Service-A/job/dev/build", "", status = status, extraHeaders = location(loc))
                }
            val (rc, out, _) = capture(deps(home, mock), "run", "start", "service-a:dev", "--queue-timeout", "0s", "-q")
            val followed = mock.recordedRequests.count { "/queue/" in it.url || "evil" in it.url }
            assertEquals(0, followed, "status=$status loc=$loc: the Location was requested")
            assertEquals(1, posts(mock).size, "status=$status loc=$loc")
            return rc to out.trim()
        }

        val accepted =
            listOf(
                "https://jenkins.example.com/queue/item/20/",
                "https://jenkins.example.com/queue/item/20",
                "/queue/item/20/",
                "https://JENKINS.example.com:443/queue/item/20/",
            )
        for (loc in accepted) {
            for (status in listOf(201, 303)) {
                assertEquals(0 to "service-a:dev#q20", attempt(status, loc), "status=$status loc=$loc")
            }
        }
        val refused =
            listOf(
                "https://jenkins.example.com/queue/item/20/?x=1",
                "https://jenkins.example.com/queue/item/20/#frag",
                "https://jenkins.example.com/queue/item/../item/20/",
                "https://jenkins.example.com/queue%2Fitem/20/",
                "https://jenkins.example.com/queue/item/20%2F..%2F21/",
                "https://jenkins.example.com/queue/item/20/api/json",
                "https://jenkins.example.com/x/queue/item/20/",
                "https://jenkins.example.com/queue/item/0/",
                "https://jenkins.example.com/queue/item/-5/",
                "https://jenkins.example.com/queue/item/99999999999999999999/",
                "https://evil.example.com/queue/item/20/",
                "https://jenkins.example.com.evil.example.com/queue/item/20/",
                "https://jenkins.example.com@evil.example.com/queue/item/20/",
                "//evil.example.com/queue/item/20/",
                "http://jenkins.example.com/queue/item/20/",
            )
        for (loc in refused) {
            for (status in listOf(201, 303)) {
                val (rc, out) = attempt(status, loc)
                assertTrue(rc == 15 || rc == 11, "status=$status loc=$loc rc=$rc")
                assertEquals("", out, "status=$status loc=$loc")
            }
        }
        // Any other redirect on the POST is refused even with a perfectly valid queue Location.
        for (status in listOf(301, 302, 307, 308)) {
            val (rc, out) = attempt(status, "https://jenkins.example.com/queue/item/20/")
            assertEquals(15, rc, "status=$status")
            assertEquals("", out)
        }
    }

    @Test
    @Spec("TRIGGER-05")
    fun `Location outside the profile context path is refused`(
        @TempDir home: Path,
    ) {
        val base = "https://jenkins.example.com/ci"
        val seen = mutableListOf<String>()
        for (loc in listOf(
            "https://jenkins.example.com/ci/queue/item/20/",
            "https://jenkins.example.com/queue/item/20/",
            "https://jenkins.example.com/cix/queue/item/20/",
            "https://jenkins.example.com/ci/../queue/item/20/",
        )) {
            val mock =
                givenJenkins(baseUrl = base) {
                    job(svc) { child("dev") {} }
                    rawEndpoint("/job/Platform/job/CI-Service-A/job/dev/build", "", status = 303, extraHeaders = location(loc))
                }
            val (rc, out, _) = capture(deps(home, mock), "run", "start", "service-a:dev", "--queue-timeout", "0s", "-q")
            seen += "$loc -> rc=$rc out=${out.trim()}"
        }
        assertTrue(seen[0].endsWith("rc=0 out=service-a:dev#q20"), seen[0])
        assertTrue("rc=15" in seen[1], "Location outside /ci must be refused: ${seen[1]}")
        assertTrue("rc=15" in seen[2], "Sibling prefix /cix must be refused: ${seen[2]}")
        assertTrue("rc=15" in seen[3], "Path traversal out of /ci must be refused: ${seen[3]}")
    }

    @Test
    @Spec("TRIGGER-05")
    fun `probe M2-4 every failure after the trigger prints the id in json, human and quiet modes`(
        @TempDir home: Path,
    ) {
        fun scenario(
            label: String,
            expectedRc: Int,
            vararg extra: String,
            build: JenkinsServerBuilder.() -> Unit,
        ) {
            for (mode in listOf(listOf("--json"), emptyList(), listOf("-q"))) {
                val mock =
                    givenJenkins {
                        triggerReturnsQueueId(svc, 801L, child = "dev")
                        job(svc) { child("dev") { run(5, result = RunStatus.FAILURE) { consoleText("no\n") } } }
                        build()
                    }
                val (rc, out, err) = capture(deps(home, mock), "run", "start", "service-a:dev", *extra, *mode.toTypedArray())
                assertEquals(1, posts(mock).size, label)
                assertEquals(expectedRc, rc, "$label $mode err=$err")
                assertTrue("service-a:dev#q801" in out || "service-a:dev#5" in out, "$label $mode: id missing from stdout '$out'")
                assertTrue("already triggered" in err, "$label $mode: stderr '$err'")
            }
        }

        scenario("queue-poll-500", 15) { rawEndpoint("/queue/item/801/api/json", "boom", status = 500) }
        scenario("queue-poll-404", 14) { rawEndpoint("/queue/item/801/api/json", "gone", status = 404) }
        scenario("queue-poll-401", 11) { rawEndpoint("/queue/item/801/api/json", "no", status = 401) }
        scenario("queue-item-of-another-job", 10) {
            rawEndpoint(
                "/queue/item/801/api/json",
                """{"id":801,"cancelled":false,"task":{"name":"x","url":"https://jenkins.example.com/job/Platform/job/Other/"}}""",
            )
        }
        scenario("queue-poll-garbage", 15) { rawEndpoint("/queue/item/801/api/json", "<html>login</html>", status = 200) }
        scenario("watch-run-poll-500", 15, "--watch") {
            queueItem(801L, svc, child = "dev", executableNumber = 5)
            rawEndpoint("/job/Platform/job/CI-Service-A/job/dev/5/api/json", "boom", status = 500)
        }
    }

    @Test
    @Spec("IO-02")
    fun `probe CR-36 download skips unsafe names anywhere, honours --pattern and --windows-safe, exits 0`(
        @TempDir home: Path,
    ) {
        fun mock() =
            givenJenkins {
                job(svc) {
                    run(14, result = RunStatus.SUCCESS) {
                        artifact(".GIT/hooks/pre-commit", "evil")
                        artifact("first.txt", "alpha")
                        artifact("logs/aux.txt", "reserved-on-windows")
                        artifact("mid.bin", "bin")
                        artifact("foo:bar.txt", "colon")
                        artifact("last.txt", "omega")
                    }
                }
            }
        val posix = !SafePathResolver.isWindowsHost()

        val all = home.resolve("all")
        val m1 = mock()
        val (rc1, out1, err1) = capture(deps(home, m1), "run", "download", "service-a#14", "-o", all.toString(), "--json")
        assertEquals(0, rc1, err1)
        assertTrue("\"skipped_artifacts\"" in out1 && ".GIT/hooks/pre-commit" in out1, out1)
        assertFalse(Files.exists(all.resolve(".GIT")))
        assertEquals("omega", Files.readString(all.resolve("last.txt")))
        assertEquals("bin", Files.readString(all.resolve("mid.bin")))
        if (posix) {
            assertEquals("colon", Files.readString(all.resolve("foo:bar.txt")))
        } else {
            assertTrue("logs/aux.txt" in out1.substringAfter("skipped_artifacts") && "foo:bar.txt" in out1.substringAfter("skipped_artifacts"), out1)
            assertEquals(0, m1.recordedRequests.count { "aux.txt" in it.url || "foo" in it.url || ".GIT" in it.url }, "skipped artifacts were fetched")
        }

        val win = home.resolve("win")
        val m2 = mock()
        val (rc2, out2, err2) =
            capture(deps(home, m2), "run", "download", "service-a#14", "-o", win.toString(), "--pattern", "*.txt", "--windows-safe", "--json")
        assertEquals(0, rc2, err2)
        assertEquals("alpha", Files.readString(win.resolve("first.txt")))
        assertEquals("omega", Files.readString(win.resolve("last.txt")))
        assertFalse(Files.exists(win.resolve("mid.bin")), "--pattern must still filter")
        assertFalse(Files.exists(win.resolve("logs/aux.txt")))
        if (posix) assertFalse(Files.exists(win.resolve("foo:bar.txt")))
        val writtenWinFiles =
            Files.walk(win).use { stream ->
                stream
                    .filter(Files::isRegularFile)
                    .map { win.relativize(it).toString() }
                    .toList()
                    .toSet()
            }
        assertEquals(setOf("first.txt", "last.txt"), writtenWinFiles)
        assertTrue("logs/aux.txt" in out2.substringAfter("skipped_artifacts") && "foo:bar.txt" in out2.substringAfter("skipped_artifacts"), out2)
        assertFalse(".GIT" in out2, "an artifact filtered out by --pattern must not be reported as skipped: $out2")
        assertTrue("logs/aux.txt" in err2 && "foo:bar.txt" in err2, err2)
        assertEquals(0, m2.recordedRequests.count { "aux.txt" in it.url || "foo" in it.url || ".GIT" in it.url }, "skipped artifacts were fetched")

        // Human and quiet modes also exit 0.
        val (rc3, out3, _) = capture(deps(home, mock()), "run", "download", "service-a#14", "-o", home.resolve("h").toString())
        assertEquals(0, rc3)
        assertTrue("last.txt" in out3)
    }

    @Test
    @Spec("IO-04")
    fun `multi-run watch allows symlink ancestor directory while refusing symlink target itself`(
        @TempDir home: Path,
    ) {
        val real = Files.createDirectories(home.resolve("real"))
        val link =
            try {
                Files.createSymbolicLink(home.resolve("link"), real)
            } catch (_: Exception) {
                return
            }
        val mock = givenJenkins { job(svc) { child("dev") {} } }
        val viaSymlinkAncestor = capture(deps(home, mock), "run", "watch", "--save", link.resolve("new").toString(), "--timeout", "10s")
        val targetIsSymlink = capture(deps(home, mock), "run", "watch", "--save", link.toString(), "--timeout", "10s")
        val viaReal = capture(deps(home, mock), "run", "watch", "--save", real.resolve("new").toString(), "--timeout", "10s")
        // IO-04 forbids saving into a symlink target itself (exit 10), while permitting symlink ancestors like macOS /tmp.
        assertEquals(6, viaSymlinkAncestor.first, "symlink ancestor like /tmp/new must be allowed: ${viaSymlinkAncestor.third}")
        assertEquals(10, targetIsSymlink.first, "direct symlink target must still be refused")
        assertEquals(6, viaReal.first)
    }

    @Test
    @Spec("TRIGGER-06")
    fun `probe fifth-pass Low 1 protected non-password parameter without an exported default fails closed`(
        @TempDir home: Path,
    ) {
        val mock =
            givenJenkins {
                job(svc) {
                    child("dev") {
                        param("UPSTREAM_RUN", type = "RunParameterDefinition")
                        param("ENV", choices = listOf("A", "B"), default = "A")
                    }
                }
            }
        val body = "jobs:\n  service-a:\n    path: $svc\n    protected_params:\n      UPSTREAM_RUN: { safe_values: [\"\"] }\n"
        val (rc, _, err) = capture(deps(home, mock, body), "run", "start", "service-a:dev", "--queue-timeout", "0s")
        assertEquals(13, rc, err)
        assertEquals(emptyList(), posts(mock))
        val (rcExplicit, _, _) = capture(deps(home, mock, body), "run", "start", "service-a:dev", "-p", "UPSTREAM_RUN=", "--queue-timeout", "0s")
        assertEquals(0, rcExplicit, "an explicit value inside safe_values is allowed")
    }
}
