package com.cirava.app.core.security

import java.security.MessageDigest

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
 *
 * Equality is constant-time in the value ([MessageDigest.isEqual]): a bearer secret
 * compared byte-by-byte would let timing say how long a matching prefix is. It does
 * not matter on this device today; it is the primitive a backend copying this model
 * must have, so it is the one written here.
 */
class Secret(private val value: String) {

    /** The only way to read the value. Keep call sites few and obvious. */
    fun expose(): String = value

    val isEmpty: Boolean get() = value.isEmpty()

    override fun toString(): String = "Secret(***)"

    override fun equals(other: Any?): Boolean =
        other is Secret && MessageDigest.isEqual(value.toByteArray(Charsets.UTF_8), other.value.toByteArray(Charsets.UTF_8))

    override fun hashCode(): Int = value.hashCode()
}
