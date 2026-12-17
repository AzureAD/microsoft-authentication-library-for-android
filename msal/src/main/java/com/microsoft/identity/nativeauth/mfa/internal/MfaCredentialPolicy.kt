// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
package com.microsoft.identity.nativeauth.mfa.internal

import com.microsoft.identity.nativeauth.mfa.internal.MfaApprovalBlockReason.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/** Bounded, conservative reader: unknown requirements never authorize approval. */
internal object MfaCredentialPolicy {
    private const val MAX_BYTES = 16 * 1024
    private class InvalidPolicy(val reason: MfaApprovalBlockReason) : Exception()

    fun blockedReasons(
        encoded: String?, numberMatching: Boolean
    ): Set<MfaApprovalBlockReason> {
        // SAS may return an empty policy alongside number matching; Microsoft Authenticator treats it as
        // carrying no extra requirement. Absent challenges still leave the request unauthorized.
        if (encoded.isNullOrBlank()) return if (numberMatching) emptySet() else setOf(UNKNOWN_POLICY)
        return try {
            valid(encoded.length <= ((MAX_BYTES + 2) / 3) * 4 &&
                encoded.matches(Regex("[A-Za-z0-9_+/\\-]+={0,2}")))
            val bytes = decodeBase64(encoded) ?: throw InvalidPolicy(MALFORMED_POLICY)
            valid(bytes.isNotEmpty() && bytes.size <= MAX_BYTES)
            val blocked = linkedSetOf<MfaApprovalBlockReason>()
            var hasSignInPolicy = false
            readMessage(ByteBuffer.wrap(bytes)) { field, wire, input ->
                val nested = message(wire, input)
                when (field) {
                    1 -> metadata(nested)
                    2 -> {
                        hasSignInPolicy = true
                        signInPolicy(nested, numberMatching, blocked, phonePolicy = true)
                    }
                    3 -> reporting(nested)
                    // Validate the companion data even when its requirements belong to another profile.
                    4 -> signInPolicy(nested, numberMatching, blocked, phonePolicy = false)
                    5 -> readMessage(nested) { key, type, source ->
                        valid(key == 1, UNKNOWN_POLICY)
                        if (scalar(type, source, 1) == 1) blocked.add(APPROVAL_PIN_REQUIRED)
                    }
                    else -> throw InvalidPolicy(UNKNOWN_POLICY)
                }
            }
            if (!hasSignInPolicy) {
                blocked.add(UNKNOWN_POLICY)
            }
            blocked
        } catch (error: InvalidPolicy) {
            setOf(error.reason)
        } catch (_: CharacterCodingException) {
            setOf(MALFORMED_POLICY)
        }
    }

    private fun signInPolicy(
        bytes: ByteBuffer, numberMatching: Boolean, blocked: MutableSet<MfaApprovalBlockReason>,
        phonePolicy: Boolean
    ) {
        var mode: Int? = null
        var requiresNumberMatching = false
        readMessage(bytes) { field, wire, input ->
            when (field) {
                1 -> scalar(wire, input, 1) // Software TOTP setting does not govern this push decision.
                2 -> mode = scalar(wire, input, 3)
                3, 4, 5, 6 -> {
                    when (scalar(wire, input, 2)) {
                        1 -> {
                            blocked.add(UNKNOWN_POLICY)
                        }
                        2 -> when (field) {
                            3 -> blocked.add(APP_CONTEXT_REQUIRED)
                            4 -> blocked.add(LOCATION_CONTEXT_REQUIRED)
                            5 -> {
                                requiresNumberMatching = true
                                if (!numberMatching) blocked.add(NUMBER_MATCHING_DATA_MISSING)
                            }
                            6 -> blocked.add(APP_LOCK_REQUIRED)
                        }
                    }
                }
                7 -> scalar(wire, input, 2) // Companion eligibility does not grant this client approval.
                8 -> if (scalar(wire, input, 2) != 0) blocked.add(MFA_DISABLED)
                else -> throw InvalidPolicy(UNKNOWN_POLICY)
            }
        }
        // SAS's number-matching phone policy (EgIoAg==) omits its protobuf mode.
        val implicitNumberMatching = phonePolicy && mode == null && requiresNumberMatching
        if (!implicitNumberMatching && mode != 1 && mode != 2) blocked.add(UNSUPPORTED_MODE)
    }

    private fun metadata(bytes: ByteBuffer) = readMessage(bytes) { field, wire, input ->
        when (field) {
            1 -> Charsets.UTF_8.newDecoder().decode(message(wire, input))
            2 -> readMessage(message(wire, input)) { key, type, source ->
                valid(type == 0)
                when (key) {
                    1 -> source.varint()
                    2 -> valid(source.varint() in 0..999_999_999L)
                    else -> throw InvalidPolicy(UNKNOWN_POLICY)
                }
            }
            else -> throw InvalidPolicy(UNKNOWN_POLICY)
        }
    }

    private fun reporting(bytes: ByteBuffer) = readMessage(bytes) { field, wire, input ->
        when (field) {
            1 -> scalar(wire, input, 2)
            2 -> scalar(wire, input, Int.MAX_VALUE)
            else -> throw InvalidPolicy(UNKNOWN_POLICY)
        }
    }

    private fun readMessage(
        input: ByteBuffer, consume: (Int, Int, ByteBuffer) -> Unit
    ) {
        val seen = HashSet<Int>()
        while (input.hasRemaining()) {
            val tag = input.varint()
            valid(tag in 8..0xffff_ffffL)
            val field = tag.toInt() ushr 3
            valid(seen.size < 64 && seen.add(field))
            consume(field, tag.toInt() and 7, input)
        }
    }

    private fun message(wire: Int, input: ByteBuffer): ByteBuffer {
        valid(wire == 2)
        val length = input.varint()
        valid(length in 0..input.remaining().toLong())
        val child = input.slice()
        child.limit(length.toInt())
        input.position(input.position() + length.toInt())
        return child
    }

    private fun scalar(wire: Int, input: ByteBuffer, max: Int): Int {
        valid(wire == 0)
        val value = input.varint()
        valid(value in 0..max.toLong(), UNKNOWN_POLICY)
        return value.toInt()
    }

    private fun ByteBuffer.varint(): Long {
        var value = 0L
        var shift = 0
        while (hasRemaining()) {
            val byte = get().toInt() and 0xff
            // A 64-bit varint's tenth byte can hold only the last bit, never a continuation.
            valid(shift != 63 || byte <= 1)
            value = value or ((byte and 0x7f).toLong() shl shift)
            if (byte < 0x80) return value
            shift += 7
        }
        throw InvalidPolicy(MALFORMED_POLICY)
    }

    private fun valid(value: Boolean, reason: MfaApprovalBlockReason = MALFORMED_POLICY) {
        if (!value) throw InvalidPolicy(reason)
    }

    // Accepts the standard and URL-safe alphabets, with or without padding, on every API level.
    private fun decodeBase64(text: String): ByteArray? {
        val data = text.trimEnd('=')
        if (data.length % 4 == 1) return null
        val output = ByteArrayOutputStream(data.length * 3 / 4)
        var buffer = 0
        var bits = 0
        for (character in data) {
            val value = when (character) {
                in 'A'..'Z' -> character - 'A'
                in 'a'..'z' -> character - 'a' + 26
                in '0'..'9' -> character - '0' + 52
                '+', '-' -> 62
                '/', '_' -> 63
                else -> return null
            }
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                output.write((buffer shr bits) and 0xff)
            }
            buffer = buffer and ((1 shl bits) - 1)
        }
        return output.toByteArray()
    }
}

internal enum class MfaApprovalBlockReason {
    UNSUPPORTED_MODE, MFA_DISABLED, APP_LOCK_REQUIRED, APPROVAL_PIN_REQUIRED,
    APP_CONTEXT_REQUIRED, LOCATION_CONTEXT_REQUIRED, NUMBER_MATCHING_DATA_MISSING,
    UNKNOWN_POLICY, MALFORMED_POLICY
}
