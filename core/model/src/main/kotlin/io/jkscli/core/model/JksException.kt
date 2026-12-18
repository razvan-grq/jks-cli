package io.jkscli.core.model

sealed class JksException(
    val exitCode: ExitCode,
    override val message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

class UsageException(
    message: String,
    cause: Throwable? = null,
) : JksException(ExitCode.USAGE_OR_VALIDATION, message, cause)

class AuthException(
    message: String,
    cause: Throwable? = null,
) : JksException(ExitCode.AUTH_FAILED, message, cause)

class ForbiddenException(
    message: String,
    cause: Throwable? = null,
) : JksException(ExitCode.FORBIDDEN, message, cause)

class SafetyException(
    message: String,
    cause: Throwable? = null,
) : JksException(ExitCode.SAFETY_REFUSED, message, cause)

class NotFoundException(
    message: String,
    cause: Throwable? = null,
) : JksException(ExitCode.NOT_FOUND, message, cause)

open class RuntimeJksException(
    message: String,
    cause: Throwable? = null,
) : JksException(ExitCode.RUNTIME_ERROR, message, cause)
