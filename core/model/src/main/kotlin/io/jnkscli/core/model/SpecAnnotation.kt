package io.jnkscli.core.model

/**
 * Compile-time-only specification traceability tag (stripped before bytecode and GraalVM native-image:
 * zero runtime, reflection, or binary size cost).
 *
 * Reference durable domain spec IDs defined in `spec/INDEX.md` (e.g. `@Spec("AUTH-03", "API-01")`).
 * For statement-level comments inside function bodies, lead the comment directly with the spec ID:
 * `// AUTH-03: strip Authorization permanently after leaving bound origin`.
 */
@kotlin.annotation.Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
)
@kotlin.annotation.Retention(AnnotationRetention.SOURCE)
@kotlin.annotation.Repeatable
annotation class Spec(
    vararg val ids: String,
)
