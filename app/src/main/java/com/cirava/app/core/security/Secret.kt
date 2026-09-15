package com.cirava.app.core.security

/**
 * A value that must never be printed.
 *
 * Wrapping credential material in this type makes accidental disclosure a type error
 * rather than a code-review catch: string templates, `toString()`, logging and data
 * class `toString()` all render as `Secret(***)`. Reading the real value requires the
 * explicit, greppable [expose] call.
 *
 * JVM strings cannot be zeroed after use, so this does not attempt to; it prevents
 * disclosure through the channels that actually leak in practice — logs and crash
 * reports.
 */
class Secret(private val value: String) {

    /** The only way to read the value. Keep call sites few and obvious. */
    fun expose(): String = value

    val isEmpty: Boolean get() = value.isEmpty()

    override fun toString(): String = "Secret(***)"

    override fun equals(other: Any?): Boolean =
        other is Secret && other.value == value

    override fun hashCode(): Int = value.hashCode()
}
