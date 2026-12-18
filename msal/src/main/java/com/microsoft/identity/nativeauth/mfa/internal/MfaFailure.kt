// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
@file:OptIn(com.microsoft.identity.nativeauth.mfa.ExperimentalMfaApi::class)

package com.microsoft.identity.nativeauth.mfa.internal

import com.microsoft.identity.common.java.logging.Logger
import com.microsoft.identity.nativeauth.mfa.MfaErrorType
import com.microsoft.identity.nativeauth.mfa.MfaSdkException
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class MfaErrorCode {
    INVALID_ACTIVATION, MISSING_PUSH_REGISTRATION, OPERATION_IN_PROGRESS, UNTRUSTED_ENDPOINT,
    INVALID_NOTIFICATION, INVALID_RESPONSE, UNKNOWN_ACCOUNT, REGISTRATION_NOT_FOUND, INVALID_SESSION, INVALID_NUMBER,
    UNSUPPORTED_POLICY, SERVICE_REJECTED, VALIDATION_TIMEOUT, TRANSPORT_FAILURE,
    STORAGE_FAILURE, OUTCOME_UNKNOWN, INVALID_CONFIGURATION, DEFAULT_APP_PROCESS_REQUIRED,
    ACCOUNT_MISMATCH, INVALID_TOKEN, REENROLLMENT_REQUIRED
}

private const val TAG = "MfaOperation"

internal class MfaProtocolException(
    val code: MfaErrorCode,
    val serviceCode: String? = null,
    val registrationIdsRequiringReenrollment: List<String> = emptyList()
) : Exception(code.name, null)

/** Carries a host token-provider failure to the operation boundary, which rethrows it unchanged. */
internal class MfaProviderException(val error: Exception) : Exception()

internal class MfaCorrelation(val id: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<MfaCorrelation>
}

internal suspend fun <T> mfaOperation(block: suspend () -> T): T {
    currentCoroutineContext().ensureActive()
    val correlation = MfaCorrelation(UUID.randomUUID().toString())
    var completed: Result<T>? = null
    try {
        withContext(Dispatchers.IO + correlation) {
            completed = try {
                Result.success(block())
            } catch (error: CancellationException) {
                throw error
            } catch (error: MfaProviderException) {
                // Provider errors are host-owned: no SDK classification or logging.
                Result.failure(error.error)
            } catch (error: Exception) {
                val protocol = error as? MfaProtocolException
                val type = when (protocol?.code) {
                    MfaErrorCode.MISSING_PUSH_REGISTRATION -> MfaErrorType.PUSH_TOKEN_MISSING
                    MfaErrorCode.REGISTRATION_NOT_FOUND -> MfaErrorType.REGISTRATION_NOT_FOUND
                    MfaErrorCode.REENROLLMENT_REQUIRED -> MfaErrorType.REENROLLMENT_REQUIRED
                    MfaErrorCode.INVALID_SESSION -> MfaErrorType.INVALID_CHALLENGE
                    MfaErrorCode.INVALID_NUMBER -> MfaErrorType.INVALID_CODE
                    MfaErrorCode.ACCOUNT_MISMATCH -> MfaErrorType.USER_SIGNED_IN_WITH_MISMATCHED_ACCOUNT
                    else -> MfaErrorType.GENERAL_ERROR
                }
                // Only SDK-defined codes and numeric service codes; never payloads, tokens or identities.
                Logger.warn(TAG, correlation.id, "MFA operation failed: " +
                    (protocol?.code?.name ?: error.javaClass.simpleName) +
                    (protocol?.serviceCode?.let { ", serviceCode=$it" } ?: ""))
                Result.failure(MfaSdkException.create(type,
                    protocol?.code?.name ?: "MFA operation failed.",
                    correlation.id, protocol?.registrationIdsRequiringReenrollment.orEmpty()))
            }
        }
    } catch (error: CancellationException) {
        // A committed outcome must not be replaced while returning from the work dispatcher.
        if (completed == null) throw error
    }
    return checkNotNull(completed).getOrThrow()
}
