// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
package com.microsoft.identity.mfa.sample

import android.app.Application
import com.microsoft.identity.nativeauth.mfa.MfaAuthSession
import com.microsoft.identity.nativeauth.mfa.MfaRegistrationResult
import com.microsoft.identity.nativeauth.mfa.MfaSdkException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Owns the default-process SDK instance and separates validation delivery from foreground operations. */
class MfaSampleApplication : Application() {
    internal lateinit var environment: SampleMfaEnvironment
        private set
    private val applicationJob = SupervisorJob()
    private val callbackScope = CoroutineScope(applicationJob + Dispatchers.Main.immediate)
    internal val operationScope = CoroutineScope(applicationJob + Dispatchers.Main.immediate)
    internal val operations = SampleOperations(operationScope, ::reportFailure)
    internal val selection = MutableStateFlow<Enrollment?>(null)
    internal lateinit var handoff: LiveSetupHandoff
        private set
    internal lateinit var portalHandoff: MfaEnrollmentHandoff
        private set
    internal lateinit var portalIntentAdapter: MfaHandoffIntentAdapter
        private set
    private val mutableSessions = MutableStateFlow<List<MfaAuthSession>>(emptyList())
    private val mutableAccounts = MutableStateFlow<List<MfaRegistrationResult>?>(null)
    internal val accounts: StateFlow<List<MfaRegistrationResult>?> = mutableAccounts
    internal var tappedGuid: String? = null
        private set
    private val mutableNotice = MutableStateFlow("STARTING")
    internal val delivery = MutableStateFlow("No delivery observed")
    internal val tap = MutableStateFlow("No notification opened")
    internal val sessions: StateFlow<List<MfaAuthSession>> = mutableSessions
    internal val notice: StateFlow<String> = mutableNotice

    override fun onCreate() {
        super.onCreate()
        handoff = LiveSetupHandoff(operationScope, packageName)
        environment = EnvironmentFactory.create(this)
        portalHandoff = MfaEnrollmentHandoff(environment.manager, operationScope) { selection.value }
        portalIntentAdapter = MfaHandoffIntentAdapter(portalHandoff, "mfa-poc-live://activate")
        environment.prepareNotifications()
        retrySetup()
    }

    internal fun retrySetup() = callback {
        environment.initialize()
    }

    internal fun forwardToken(token: String) = callback {
        environment.newToken(token)
    }

    internal fun dispatchPush(payload: Map<String, String>, tapped: Boolean = false) {
        val snapshot = payload.toMap()
        callback {
            if (tapped) {
                mutableSessions.value = mutableSessions.value.filterNot { it.notificationData == snapshot }
            }
            val status = if (tapped) tap else delivery
            status.value = if (tapped) "CHECKING_TAPPED_REQUEST" else "PROCESSING_DELIVERY"
            val received = try {
                environment.manager.handlePushNotification(snapshot)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                status.value = (error as? MfaSdkException)?.category()?.name ?: "CHECK_FAILED"
                throw error
            }
            if (tapped) tappedGuid = received.singleOrNull()?.guid
            mergeSessions(received)
            status.value = if (tapped) "TAP_PROCESSED (${received.size})" else "DELIVERY_PROCESSED (${received.size})"
            if (!tapped) received.forEach(environment::notifyPending)
        }
    }

    private fun mergeSessions(incoming: List<MfaAuthSession>) {
        mutableSessions.value = (incoming + mutableSessions.value).distinctBy { it.guid }
            .sortedByDescending { it.guid == tappedGuid }.take(32)
    }

    internal suspend fun readAccounts() {
        try {
            mutableAccounts.value = environment.manager.registeredAuthMethods()
        } catch (error: Exception) {
            mutableAccounts.value = null
            throw error
        }
    }

    internal suspend fun pullSessions() {
        val before = sessions.value
        val result = try {
            environment.manager.pullPendingNotifications()
        } finally {
            // An unverified cached row must not remain actionable after a failed pull.
            mutableSessions.value = mutableSessions.value.filterNot { it in before }
        }
        mergeSessions(result)
    }

    internal fun removeSession(session: MfaAuthSession) {
        if (tappedGuid == session.guid) tappedGuid = null
        mutableSessions.value = mutableSessions.value.filterNot { it.guid == session.guid }
    }

    internal fun removeMethod(id: String) {
        mutableAccounts.value = mutableAccounts.value?.filterNot { it.registrationId == id }
        sessions.value.filter { it.registrationId == id }.forEach(::removeSession)
        report("MFA method deleted")
    }

    internal fun report(value: String) {
        mutableNotice.value = value
    }

    internal fun reportFailure(error: Exception) {
        if (error is CancellationException) throw error
        // Never expose exception messages, payloads, service text, tokens or activation material.
        report(when {
            error !is MfaSdkException -> "SAMPLE_OPERATION_FAILED"
            error.isUserSignedInWithMismatchedAccount() ->
                "Account mismatch — sign in as the setup account and use fresh pairing data."
            error.isReenrollmentRequired() -> "Re-enrollment required — use fresh pairing data for marked methods."
            else -> error.category().name
        })
    }

    private fun callback(block: suspend () -> Unit) {
        callbackScope.launch {
            try {
                block()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                reportFailure(error)
            }
        }
    }

    override fun onTerminate() {
        handoff.clear()
        portalHandoff.close()
        applicationJob.cancel()
        super.onTerminate()
    }
}
