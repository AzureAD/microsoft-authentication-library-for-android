// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
package com.microsoft.identity.mfa.sample

import com.microsoft.identity.nativeauth.mfa.MfaSdkException

internal enum class HandoffError {
    INVALID_CONFIGURATION, INVALID_ACTIVATION, OUTCOME_UNKNOWN,
    PUSH_TOKEN_MISSING, REGISTRATION_NOT_FOUND, INVALID_CHALLENGE, INVALID_CODE, MISMATCHED_ACCOUNT, GENERAL_ERROR
}

internal fun MfaSdkException.category() = when {
    isPushTokenMissing() -> HandoffError.PUSH_TOKEN_MISSING
    isRegistrationNotFound() -> HandoffError.REGISTRATION_NOT_FOUND
    isInvalidChallenge() -> HandoffError.INVALID_CHALLENGE
    isInvalidCode() -> HandoffError.INVALID_CODE
    isUserSignedInWithMismatchedAccount() -> HandoffError.MISMATCHED_ACCOUNT
    else -> HandoffError.GENERAL_ERROR
}

/** Request-local lifecycle. SUCCEEDED requires this request's registerAuthMethod return. */
internal enum class MfaHandoffPhase {
    IDLE, AWAITING_CONFIRMATION, SUBMITTING, SUCCEEDED, FAILED,
    CANCELLED, EXPIRED, OUTCOME_UNKNOWN, DISPOSED
}

/** Entry point, not proof of user identity or browser authentication. */
internal enum class MfaHandoffSource { DIRECT, BROWSER, WEBVIEW }

/**
 * Credential-free observation state. [requestId] is host-generated correlation, not a credential.
 * Errors expose only an SDK category; account details remain available from the manager separately.
 */
internal data class MfaHandoffState(
    val phase: MfaHandoffPhase = MfaHandoffPhase.IDLE,
    val requestId: String? = null,
    val source: MfaHandoffSource? = null,
    val errorCode: HandoffError? = null
)

/** Receipt for an input attempt; an unsuccessful attempt never overwrites an active request. */
internal enum class MfaHandoffDisposition { STAGED, DUPLICATE, BUSY, IGNORED, REJECTED, CLOSED, LIMIT_REACHED }

/** Credential-free input receipt. STAGED means confirmation is required, never service success. */
internal data class MfaHandoffReceipt(
    val disposition: MfaHandoffDisposition,
    val requestId: String? = null,
    val errorCode: HandoffError? = null
)
