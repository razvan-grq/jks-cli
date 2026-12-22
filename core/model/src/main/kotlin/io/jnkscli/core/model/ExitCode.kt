package io.jnkscli.core.model

@Spec("CLI-01")
enum class ExitCode(
    val code: Int,
) {
    SUCCESS(0),
    BUILD_FAILURE(1),
    BUILD_UNSTABLE(2),
    BUILD_ABORTED(3),
    BUILD_NOT_BUILT(4),
    QUEUE_CANCELLED(5),
    NOTHING_TO_WATCH(6),
    WATCH_TIMEOUT(7),
    USAGE_OR_VALIDATION(10),
    AUTH_FAILED(11),
    FORBIDDEN(12),
    SAFETY_REFUSED(13),
    NOT_FOUND(14),
    RUNTIME_ERROR(15),
    ;

    companion object {
        private val BY_CODE: Map<Int, ExitCode> = entries.associateBy(ExitCode::code)

        fun fromCode(code: Int): ExitCode = BY_CODE[code] ?: RUNTIME_ERROR

        /**
         * Severity rank for multi-run `run watch` exit precedence (`CLI-01`):
         * `15` / `11` / `12` / `14` / `13` / `10` > `7` > `1` > `2` > `3` > `4` > `5` > `6` > `0`.
         */
        fun severityRank(code: ExitCode): Int =
            when (code) {
                RUNTIME_ERROR -> 14
                AUTH_FAILED -> 13
                FORBIDDEN -> 12
                NOT_FOUND -> 11
                SAFETY_REFUSED -> 10
                USAGE_OR_VALIDATION -> 9
                WATCH_TIMEOUT -> 8
                BUILD_FAILURE -> 7
                BUILD_UNSTABLE -> 6
                BUILD_ABORTED -> 5
                BUILD_NOT_BUILT -> 4
                QUEUE_CANCELLED -> 3
                NOTHING_TO_WATCH -> 2
                SUCCESS -> 1
            }

        fun highestSeverity(codes: Iterable<ExitCode>): ExitCode =
            codes.maxByOrNull(::severityRank) ?: SUCCESS

        fun fromRunStatus(status: RunStatus): ExitCode =
            when (status) {
                RunStatus.SUCCESS -> SUCCESS
                RunStatus.FAILURE -> BUILD_FAILURE
                RunStatus.UNSTABLE -> BUILD_UNSTABLE
                RunStatus.ABORTED -> BUILD_ABORTED
                RunStatus.NOT_BUILT -> BUILD_NOT_BUILT
                RunStatus.QUEUED, RunStatus.RUNNING -> WATCH_TIMEOUT
            }
    }
}
