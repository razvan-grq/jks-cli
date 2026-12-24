package io.jnkscli.core.model

import io.jnkscli.core.text.PathNormalizer
import io.jnkscli.core.text.PercentCodec
import java.net.URI

/** The build a [JenkinsLink] points at. */
@Spec("NAMING-04")
sealed interface LinkedBuild {
    data class Number(
        val ref: RunRef.BuildNumber,
    ) : LinkedBuild

    /** A name like `lastBuild`, which means a different build once the next one runs. */
    data class Moving(
        val name: String,
    ) : LinkedBuild
}

/**
 * A job or build page copied from the browser (`NAMING-04`).
 *
 * Only the parsed [jobPath] and [build] are kept. Requests are built from the profile's own URL, so nothing else in
 * a pasted link can decide where a request goes.
 */
@Spec("NAMING-04")
data class JenkinsLink(
    val jobPath: JenkinsJobPath,
    val build: LinkedBuild?,
) {
    companion object {
        private const val SCHEME_SEPARATOR = "://"
        private const val JOB = "job"
        private const val VIEW = "view"
        private val MY_VIEWS = Regex("^/(user/[^/]+|me)/my-views(?=/view/)")
        private val FIRST_NAME = Regex("/(job|view|user|me)/")
        private val BUILD_NUMBER = Regex("[0-9]+")
        private val MOVING_BUILD = Regex("last[A-Za-z]*Build")

        /** Job names cannot contain `:`, so no run ID or target starts like a link. */
        fun isLink(raw: String): Boolean {
            val scheme = raw.trim().substringBefore(SCHEME_SEPARATOR, missingDelimiterValue = "")
            return scheme.equals("https", ignoreCase = true) || scheme.equals("http", ignoreCase = true)
        }

        /** The scheme, host and port of a link, for messages. Rejects a link that contains credentials. */
        fun originOf(raw: String): Origin = pageOf(raw).origin

        /**
         * Reads [raw] as a page of the Jenkins at [baseUrl]. Returns `null` when it belongs to another Jenkins or
         * is not a job or build page, and rejects a job name that no Jenkins link can contain.
         */
        fun parseOrNull(
            raw: String,
            baseUrl: String,
        ): JenkinsLink? {
            val page = pageOf(raw)
            if (page.origin != Origin.parse(baseUrl)) return null
            val contextPath = URI(baseUrl.trimEnd('/')).rawPath.orEmpty()
            val path = PathNormalizer.stripContextPathPrefix(page.path, contextPath) ?: return null
            return parsePath(MY_VIEWS.replace(path, ""))
        }

        /** Splits a link by hand, because file names after the build number may hold characters that `URI` refuses. */
        private fun pageOf(raw: String): Page {
            val link = raw.trim()
            val address = link.substringAfter(SCHEME_SEPARATOR)
            // A job, view or user may contain an '@'. Before those it belongs to credentials, even after a '/'.
            requireUsage('@' !in address.split(FIRST_NAME, limit = 2).first()) {
                "The link contains credentials. Remove them and try again."
            }
            val page = address.substringBefore('#').substringBefore('?')
            val host = page.substringBefore('/')
            val origin =
                try {
                    Origin.parse(link.substringBefore(SCHEME_SEPARATOR) + SCHEME_SEPARATOR + host)
                } catch (e: UsageException) {
                    throw UsageException("The link does not start with a valid Jenkins address.", e)
                }
            return Page(origin, page.removePrefix(host))
        }

        private class Page(
            val origin: Origin,
            val path: String,
        )

        private fun parsePath(path: String): JenkinsLink? {
            val segments = path.split('/').filter(String::isNotEmpty)
            val names = mutableListOf<String>()
            var next = 0
            while (next + 1 < segments.size && (segments[next] == JOB || segments[next] == VIEW)) {
                if (segments[next] == JOB) names += decodeJobName(segments[next + 1])
                next += 2
            }
            if (names.isEmpty()) return null
            return JenkinsLink(JenkinsJobPath.of(names.joinToString("/")), segments.getOrNull(next)?.let(::buildOrNull))
        }

        private fun buildOrNull(segment: String): LinkedBuild? =
            when {
                BUILD_NUMBER.matches(segment) -> {
                    val number = requireNotNullUsage(segment.toIntOrNull()) { "Invalid build number '$segment' in the link" }
                    LinkedBuild.Number(RunRef.BuildNumber(number))
                }
                MOVING_BUILD.matches(segment) -> LinkedBuild.Moving(segment)
                else -> null
            }

        /** Decodes one `/job/<name>` segment. Jenkins never puts a slash or a control character in a job name. */
        internal fun decodeJobName(segment: String): String {
            val name = PercentCodec.decodePreservingPlusOrNull(segment)
            val valid =
                !name.isNullOrBlank() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it.isISOControl() }
            if (name == null || !valid) throw UsageException("Invalid job name '$segment' in the Jenkins link")
            return name
        }
    }
}
