package io.jnkscli.core.model

sealed class JnksException(
    val exitCode: ExitCode,
    override val message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

class UsageException(
    message: String,
    cause: Throwable? = null,
) : JnksException(ExitCode.USAGE_OR_VALIDATION, message, cause)

class AuthException(
    message: String,
    cause: Throwable? = null,
) : JnksException(ExitCode.AUTH_FAILED, message, cause)

class ForbiddenException(
    message: String,
    cause: Throwable? = null,
) : JnksException(ExitCode.FORBIDDEN, message, cause)

class SafetyException(
    message: String,
    cause: Throwable? = null,
) : JnksException(ExitCode.SAFETY_REFUSED, message, cause)

class NotFoundException(
    message: String,
    cause: Throwable? = null,
) : JnksException(ExitCode.NOT_FOUND, message, cause)

open class RuntimeJnksException(
    message: String,
    cause: Throwable? = null,
) : JnksException(ExitCode.RUNTIME_ERROR, message, cause)
