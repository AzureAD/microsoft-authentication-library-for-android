// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
package com.microsoft.identity.mfa.sample

import com.microsoft.identity.nativeauth.mfa.MfaAuthSession
import com.microsoft.identity.nativeauth.mfa.MfaSdkManager
import kotlinx.coroutines.flow.StateFlow

internal enum class SampleSetup {
    STARTING, FIREBASE_SETUP_REQUIRED, ACQUIRING_TOKEN, TOKEN_ACQUIRED, CHANGED_TOKEN_ACQUIRED,
    TOKEN_ACQUISITION_FAILED, UPDATE_COMPLETE, CHANGED_TOKEN_UPDATE_COMPLETE, UPDATE_UNCERTAIN, REENROLLMENT_REQUIRED;

    val ready: Boolean get() = this == UPDATE_COMPLETE || this == CHANGED_TOKEN_UPDATE_COMPLETE ||
        this == REENROLLMENT_REQUIRED
}

internal interface SampleMfaEnvironment {
    val manager: MfaSdkManager
    val modeLabel: String
    val setup: StateFlow<SampleSetup>
    val staleMethods: StateFlow<Set<String>>
    suspend fun initialize()
    suspend fun newToken(token: String)
    fun prepareNotifications()
    fun notifyPending(session: MfaAuthSession)
}
