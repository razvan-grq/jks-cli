package io.jkscli.core.model

enum class ExitCode(val code: Int) {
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
}
