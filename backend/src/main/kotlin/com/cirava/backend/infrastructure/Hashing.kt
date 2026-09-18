package com.cirava.backend.infrastructure

import java.security.MessageDigest

/** SHA-256 as lowercase hex. Used wherever a value must be looked up but never stored in the clear. */
fun sha256Hex(input: String): String =
    MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
