// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
// Wire shapes adapted from public MSAL for Apple, commit 427db06c893b7ea229a3a19dee1cb0011fbf3777.
@file:OptIn(com.microsoft.identity.nativeauth.mfa.ExperimentalMfaApi::class)

package com.microsoft.identity.nativeauth.mfa.internal

import com.microsoft.identity.client.tokenprovider.TokenProvider
import com.microsoft.identity.client.tokenprovider.TokenProviderParameters
import com.microsoft.identity.client.tokenprovider.TokenProviderResult
import com.microsoft.identity.common.java.providers.microsoft.azureactivedirectory.AzureActiveDirectoryCloud.PUBLIC_CLOUD_HOST
import com.microsoft.identity.nativeauth.mfa.MfaAction
import com.microsoft.identity.nativeauth.mfa.MfaAuthSession
import com.microsoft.identity.nativeauth.mfa.MfaDecision
import com.microsoft.identity.nativeauth.mfa.MfaRegistrationParameters
import com.microsoft.identity.nativeauth.mfa.MfaRegistrationResult
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.WeakHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val TAP_TYPE = "msal.mfa.notificationTap"
private const val GRAPH_PERMISSION = "UserAuthenticationMethod.ReadWrite"
private const val GRAPH_SCOPE = "https://graph.microsoft.com/$GRAPH_PERMISSION"
private const val NGC_MFA_CLAIMS = """{"access_token":{"amr":{"essential":true,"values":["ngcmfa"]}}}"""
private val GUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
private val BEARER_CREDENTIAL = Regex("[A-Za-z0-9._~+/-]+=*")

internal class MfaEngine(
    private val store: MfaStore,
    private val client: MfaServiceClient,
    private val validationTimeoutMillis: Long = 120_000
) {
    private val mutex = Mutex()
    private val updates = Mutex()
    private var snapshot: MfaStoredState? = null
    private var storageFailed = false
    // Only this exact post-DELETE snapshot may be written after an uncertain deletion save.
    private var cleanupToRetry: Pair<String, MfaStoredState>? = null
    private var pending: Pending? = null
    private var updating = false
    private val sessions = HashMap<String, Session>()
    private val invalidatedSessions = WeakHashMap<MfaAuthSession, Unit>()
    // Newest authoritative validation failure per request.
    private val rejections = HashMap<String, Rejection>()
    private var refreshSequence = 0L
    private val accountRevisions = HashMap<String, Long>()
    // A registration reserved for deletion; once its Graph DELETE is submitted, conflicting work fails.
    private var deleting: String? = null
    private var submittedDeletion: String? = null
    // Registrations with a decision in flight, one entry per decision.
    private val deciding = mutableListOf<String>()

    suspend fun updatePushRegistration(token: String) = updates.withLock {
        requireMfa(token.isNotBlank() && token.toByteArray().size <= 4096 &&
            token.none { it.isISOControl() || it.isWhitespace() }, MfaErrorCode.INVALID_CONFIGURATION)
        val accountIds = mutex.withLock {
            requireMfa(pending == null && submittedDeletion == null, MfaErrorCode.OPERATION_IN_PROGRESS)
            val state = load()
            commit(state.copy(token = token))
            updating = true
            state.accounts.map { it.id }
        }
        val validationGuids = mutableSetOf<String>()
        try {
            for (id in accountIds) {
                currentCoroutineContext().ensureActive()
                val operation = mutex.withLock reserve@{
                    val state = load()
                    val account = state.accounts.single { it.id == id }
                    if (account.token == token || id in state.blockedTokenUpdates) return@reserve null
                    // Registrations saved before customerAppId was persisted cannot prove their enrollment app.
                    if (account.customerAppId == null) return@reserve null
                    val endpoint = MfaEndpointPolicy.storedCallback(account.endpoint)
                    if (state.blocksDeletedUpdate(account.tenantId, endpoint.host)) return@reserve null
                    // A late validation identifies only its host and tenant, not its registration.
                    // Older guards did not record the start endpoint, which may since have changed.
                    if (state.accounts.any { other ->
                        other.id in state.blockedTokenUpdates && other.tenantId.equals(account.tenantId, true) &&
                            (other.tokenUpdateEndpoint == null ||
                                URI(other.tokenUpdateEndpoint).host.equals(endpoint.host, true))
                    }) return@reserve null
                    // This guard survives a lost response, cancellation or process death.
                    commit(state.copy(blockedTokenUpdates = state.blockedTokenUpdates + id,
                        accounts = state.accounts.map {
                            if (it.id == id) it.copy(tokenUpdateEndpoint = account.endpoint) else it
                        }))
                    Pending(token, endpoint, account.tenantId, account, validationGuids).also { pending = it }
                } ?: continue
                val account = checkNotNull(operation.account)
                try {
                    val response = client.phoneApp("phoneAppStartDeviceTokenChangeV2Request",
                        operation.endpoint, listOf(
                            MfaXml("customerAppId", checkNotNull(account.customerAppId)),
                            MfaXml("newDeviceToken", token), MfaXml("version", client.appVersion),
                            MfaXml("osVersion", client.osVersion), MfaXml("appPackageName", client.appName),
                            MfaXml("notificationType", "FCM")
                        ), account.headers(account.firstRotationScope ?: account.replicationScope))
                    numericSuccess(response.value("deviceTokenChangeResult"), "1")
                    withContext(NonCancellable) {
                        mutex.withLock {
                            operation.startConfirmed = true
                            if (operation.completionConfirmed) persistRotation(operation, account)
                        }
                    }
                    awaitValidation(operation)
                } finally {
                    clearPending(operation)
                }
            }
            mutex.withLock {
                val state = load()
                val stale = state.accounts.filter { it.token != token }
                requireMfa(state.blockedTokenUpdates.isEmpty() && stale.all { it.customerAppId == null },
                    MfaErrorCode.OUTCOME_UNKNOWN)
                if (stale.isNotEmpty()) {
                    throw MfaProtocolException(MfaErrorCode.REENROLLMENT_REQUIRED,
                        registrationIdsRequiringReenrollment = stale.map { it.id })
                }
            }
        } finally {
            withContext(NonCancellable) { mutex.withLock { updating = false } }
        }
    }

    suspend fun register(input: MfaRegistrationParameters): MfaRegistrationResult {
        val activation = MfaActivationParser.parse(input)
        val operation = mutex.withLock {
            requireMfa(pending == null && !updating && submittedDeletion == null, MfaErrorCode.OPERATION_IN_PROGRESS)
            val state = load()
            val token = state.token ?: fail(MfaErrorCode.MISSING_PUSH_REGISTRATION)
            requireMfa(state.accounts.size < MfaStoredState.MAX_ACCOUNTS, MfaErrorCode.STORAGE_FAILURE)
            requireMfa(activation.digest !in state.enrollments && activation.legacyDigest !in state.enrollments,
                MfaErrorCode.OUTCOME_UNKNOWN)
            commit(state.copy(enrollments = state.enrollments + activation.digest))
            Pending(token, activation.endpoint, activation.expectedAccount.tenantId).also { pending = it }
        }
        try {
            val response = client.activation("ActivateNew", activation.endpoint, listOf(
                MfaXml("activationParams", children = listOf(
                    MfaXml("ActivationCode", activation.code), MfaXml("DeviceToken", operation.token),
                    MfaXml("DeviceName", client.deviceName), MfaXml("OathCounter", MfaProof.counter().toString()),
                    MfaXml("Version", client.appVersion), MfaXml("PackageName", client.appName)
                ))
            ))
            val info = response.child("activationInfo")
            val username = info.required("Username")
            val secret = info.required("OathTokenSecretKey")
            MfaProof.validation(secret, 0)
            val confirmation = info.required("ConfirmationCode")
            val tenant = info.required("TenantId")
            val objectId = info.required("AzureObjectId")
            val replicationScope = info.optional("ReplicationScope").orEmpty()
            requireMfa(MfaServiceClient.isValidHeaderValue(tenant) &&
                MfaServiceClient.isValidHeaderValue(replicationScope))
            val expected = activation.expectedAccount
            requireMfa(tenant.equals(expected.tenantId, true) && objectId.equals(expected.objectId, true) &&
                username.equals(expected.username, true), MfaErrorCode.ACCOUNT_MISMATCH)
            // EEID ActivateNew succeeds only after its own validation GUID is answered, and this activation
            // answers at most one. Callback metadata submitted after the response is not bound to it.
            mutex.withLock { requireMfa(pending === operation && operation.attempted, MfaErrorCode.INVALID_NOTIFICATION) }
            val validation = awaitValidation(operation)
            // SAS returns no callback username for EEID; ActivateNew is the identity source, so only a
            // non-blank conflicting username or tenant is rejected.
            val validationUsername = validation.response.optional("username").orEmpty()
            requireMfa((validationUsername.isBlank() || validationUsername.equals(username, true)) &&
                (validation.tenantId == null || validation.tenantId.equals(tenant, true)), MfaErrorCode.INVALID_NOTIFICATION)
            val name = validation.response.required("accountName")
            val dos = validation.response.required("dosPreventer")
            val confirmed = client.activation("ConfirmActivation", activation.endpoint,
                listOf(MfaXml("confirmationCode", confirmation)))
            val account = MfaStoredState.Account(confirmed.required("phoneAppDetailId"),
                name, username, secret, tenant, objectId, validation.endpoint.toString(), operation.token, dos,
                groupKey = validation.response.optional("groupKey").orEmpty(), replicationScope = replicationScope,
                customerAppId = activation.customerAppId, firstRotationScope = replicationScope.takeIf { it.isNotBlank() })
            withContext(NonCancellable) {
                mutex.withLock {
                    requireMfa(pending === operation)
                    val state = load()
                    val previous = state.accounts.singleOrNull { it.id == account.id }
                    if (previous == null) {
                        commit(state.copy(accounts = state.accounts + account.copy(enrollmentRevision = ++refreshSequence)))
                    } else {
                        requireMfa(previous.tenantId.equals(account.tenantId, true) &&
                            previous.objectId.equals(account.objectId, true), MfaErrorCode.UNKNOWN_ACCOUNT)
                        // Re-enrollment does not establish that an earlier V2 update cannot deliver a late push.
                        val replacement = account.copy(enrollmentRevision = ++refreshSequence,
                            tokenUpdateEndpoint = previous.tokenUpdateEndpoint)
                        commit(state.copy(
                            accounts = state.accounts.map { if (it.id == account.id) replacement else it },
                            routes = state.routes.filterValues { it.accountId != account.id }
                        ))
                        invalidateSessions(account.id)
                    }
                }
            }
            return account.display()
        } finally {
            clearPending(operation)
        }
    }

    suspend fun registrations(): List<MfaRegistrationResult> =
        mutex.withLock { load().accounts.map { it.display() } }

    suspend fun handlePush(payload: Map<String, String>): List<MfaAuthSession> {
        val type = payload["type"]
        if (type !in setOf("auth", "validate", TAP_TYPE)) return emptyList()
        requireMfa(payload.size <= 64 && payload.all { it.key.length <= 128 && it.value.length <= 8192 },
            MfaErrorCode.INVALID_NOTIFICATION)
        val guid = canonicalGuid(payload["guid"], MfaErrorCode.INVALID_NOTIFICATION)
        if (type == TAP_TYPE) {
            requireMfa(payload.keys == setOf("type", "guid", "registrationId"), MfaErrorCode.INVALID_NOTIFICATION)
            val account = mutex.withLock {
                load().accounts.singleOrNull { it.id == payload["registrationId"] }
                    ?: fail(MfaErrorCode.REGISTRATION_NOT_FOUND)
            }
            return listOf(fetch(guid, account) ?: fail(MfaErrorCode.INVALID_SESSION))
        }
        val endpoint = MfaEndpointPolicy.notification(payload["url"] ?: fail(MfaErrorCode.INVALID_NOTIFICATION))
        if (payload["type"] == "validate") {
            validatePush(guid, endpoint, payload)
            return emptyList()
        }
        val candidates = mutex.withLock {
            val state = load()
            // A known request keeps its registration even after another request moves or reroutes it.
            val route = sessions[guid]?.account?.let { MfaStoredState.Route.of(it) } ?: state.routes[guid]
            route?.takeIf { URI(it.endpoint).host.equals(endpoint.host, ignoreCase = true) }
                ?.let { r -> state.accounts.singleOrNull { it.id == r.accountId } }?.let { listOf(it) }
                ?: state.accounts.filter { URI(it.endpoint).host.equals(endpoint.host, ignoreCase = true) }
        }
        requireMfa(candidates.isNotEmpty(), MfaErrorCode.UNKNOWN_ACCOUNT)
        if (candidates.size == 1) {
            return listOf(fetch(guid, candidates.single(), endpoint) ?: fail(MfaErrorCode.INVALID_SESSION))
        }
        var firstFailure: MfaProtocolException? = null
        for (account in candidates) {
            try {
                discover(account.id, guid, endpoint)?.let { return listOf(it) }
            } catch (error: MfaProtocolException) {
                if (error.code == MfaErrorCode.STORAGE_FAILURE) throw error
                if (firstFailure == null) firstFailure = error
            }
        }
        throw firstFailure ?: MfaProtocolException(MfaErrorCode.INVALID_NOTIFICATION)
    }

    private suspend fun validatePush(guid: String, endpoint: URI, payload: Map<String, String>) {
        val tenantId = payload["tenantId"]
        val operation = mutex.withLock {
            val state = load()
            val p = pending ?: fail(MfaErrorCode.INVALID_NOTIFICATION)
            requireMfa(!p.attempted, MfaErrorCode.OUTCOME_UNKNOWN)
            requireMfa(endpoint.host.equals(p.endpoint.host, ignoreCase = true), MfaErrorCode.UNTRUSTED_ENDPOINT)
            val scenario = if (p.account == null) "QrRegistration" else "DeviceTokenChangeV2"
            val suppliedScenario = payload["validationScenario"]
            requireMfa(if (suppliedScenario != null) suppliedScenario == scenario
                else p.account != null || !state.blocksDeletedUpdate(tenantId, endpoint.host),
                MfaErrorCode.INVALID_NOTIFICATION)
            if (tenantId != null || p.account != null) {
                requireMfa(p.tenantId.equals(tenantId, ignoreCase = true), MfaErrorCode.INVALID_NOTIFICATION)
            }
            if (p.account != null) {
                requireMfa(payload["oathCounter"]?.toLongOrNull()?.let { it >= 0 } == true,
                    MfaErrorCode.INVALID_NOTIFICATION)
                requireMfa(p.validationGuids.add(guid), MfaErrorCode.INVALID_NOTIFICATION)
            }
            p.attempted = true
            p
        }
        try {
            val account = operation.account
            val response = if (account == null) {
                client.phoneApp("PhoneAppValidateDeviceToken", endpoint, listOf(
                    client.context(guid, operation.token, needsDos = true),
                    MfaXml("validationResult", "yes"), MfaXml("accounts")
                )).also {
                    it.optional("username")
                    it.required("accountName")
                    it.required("dosPreventer")
                }
            } else {
                val counter = payload.getValue("oathCounter").toLong()
                client.phoneApp("phoneAppCompleteDeviceTokenChangeV2Request", endpoint, listOf(
                    MfaXml("customerAppId", checkNotNull(account.customerAppId)),
                    MfaXml("newDeviceToken", operation.token), MfaXml("version", client.appVersion),
                    MfaXml("osVersion", client.osVersion), MfaXml("accounts", children = listOf(
                        MfaXml("account", children = listOf(
                            MfaXml("azureObjectId", account.objectId), MfaXml("azureTenantId", account.tenantId),
                            MfaXml("oathCode", MfaProof.validation(account.secret, counter)),
                            MfaXml("phoneAppDetailId", account.id)
                        ))
                    ))
                ), account.headers()).also {
                    numericSuccess(it.value("deviceTokenChangeResult"), "1")
                    val list = it.child("accountValidationResults")
                    // Exactly one requested protocol account: no duplicate, missing, unrelated or foreign outcomes.
                    val result = list.children.singleOrNull() ?: fail(MfaErrorCode.INVALID_RESPONSE)
                    requireMfa(result.name == "account" && result.namespace == list.namespace &&
                        result.required("phoneAppDetailId") == account.id)
                    requireMfa(result.value("validationResult") == "Success", MfaErrorCode.SERVICE_REJECTED)
                }
            }
            withContext(NonCancellable) {
                mutex.withLock {
                    load()
                    if (account != null && operation.startConfirmed) {
                        // The handler may outlive its waiter. The durable guard still owns this account.
                        persistRotation(operation, account)
                    } else {
                        requireMfa(pending === operation, MfaErrorCode.INVALID_NOTIFICATION)
                    }
                    operation.completionConfirmed = true
                    operation.result.complete(Validation(response, endpoint, tenantId))
                }
            }
        } catch (error: CancellationException) {
            operation.result.completeExceptionally(MfaProtocolException(MfaErrorCode.OUTCOME_UNKNOWN))
            throw error
        } catch (error: Exception) {
            operation.result.completeExceptionally(error)
            throw error
        }
    }

    // Called under mutex once both acknowledgments have arrived, in either order.
    private suspend fun persistRotation(operation: Pending, account: MfaStoredState.Account) {
        val state = load()
        val current = state.accounts.singleOrNull { it.id == account.id }
        requireMfa(current != null && account.id in state.blockedTokenUpdates &&
            current.token == account.token && current.objectId == account.objectId &&
            current.tenantId == account.tenantId &&
            current.enrollmentRevision == account.enrollmentRevision, MfaErrorCode.OUTCOME_UNKNOWN)
        commit(state.copy(accounts = state.accounts.map {
            if (it.id == account.id) it.copy(previousToken = it.token, token = operation.token,
                tokenUpdateEndpoint = null, firstRotationScope = null) else it
        }, blockedTokenUpdates = state.blockedTokenUpdates - account.id))
    }

    suspend fun pull(): List<MfaAuthSession> {
        val accounts = mutex.withLock { load().accounts }
        val found = accounts.mapNotNull { account ->
            try {
                discover(account.id, expectedEnrollmentRevision = account.enrollmentRevision)
            } catch (error: MfaProtocolException) {
                // A registration deleted or re-enrolled while polling has no sessions; others are still returned.
                val current = mutex.withLock { load().accounts.any { it.id == account.id &&
                    it.enrollmentRevision == account.enrollmentRevision } }
                if (current) throw error else null
            }
        }
        // A session may have been answered, deleted or replaced while polling another registration.
        return mutex.withLock { found.filter { sessions[it.guid]?.publicValue === it } }.distinctBy { it.guid }
    }

    private suspend fun discover(
        accountId: String, guid: String = "", pushEndpoint: URI? = null, expectedEnrollmentRevision: Long? = null
    ): MfaAuthSession? {
        // Start each refresh with the latest registration, before discovery reveals the GUID.
        val (account, revision) = mutex.withLock {
            val account = load().accounts.singleOrNull { it.id == accountId } ?: return null
            if (expectedEnrollmentRevision != null && account.enrollmentRevision != expectedEnrollmentRevision) return null
            account to ++refreshSequence
        }
        val response = client.phoneApp("PhoneAppCheckForAuthentication",
            MfaEndpointPolicy.storedCallback(account.endpoint), listOf(
                MfaXml("dosPreventer", account.dosPreventer),
                MfaXml("deviceToken", account.token, mapOf("notificationType" to "gcm")),
                MfaXml("previousDeviceToken", account.previousToken),
                MfaXml("version", client.appVersion), MfaXml("osVersion", client.osVersion)
            ), account.headers())
        val result = response.value("checkForAuthenticationResult")
        // SAS returns InvalidDevice when there is no pending work. A push still needs a proof.
        if (pushEndpoint == null && result == "101") return null
        numericSuccess(result, "1")
        requireMfa(response.required("username").equals(account.username, true), MfaErrorCode.UNKNOWN_ACCOUNT)
        val counter = response.required("oathCounter").toLongOrNull() ?: fail(MfaErrorCode.INVALID_RESPONSE)
        return fetch(guid, account, pushEndpoint ?: MfaEndpointPolicy.notification(response.required("padUrl")),
            MfaProof.validation(account.secret, counter), revision)
    }

    private suspend fun fetch(
        guid: String, expected: MfaStoredState.Account,
        endpoint: URI? = null, proof: String = "", discoveryRevision: Long? = null
    ): MfaAuthSession? {
        val (revision, pinned, token) = mutex.withLock {
            val state = load()
            requireMfa(guid !in state.submitted, MfaErrorCode.INVALID_SESSION)
            val session = sessions[guid]
            val stored = state.routes[guid]
            requireMfa((session == null || session.account.id == expected.id) &&
                (stored == null || stored.accountId == expected.id), MfaErrorCode.UNKNOWN_ACCOUNT)
            // Taps, decisions and redelivered pushes reuse the trusted request route, which survives
            // restarts, at any supplied endpoint; tokens can rotate during discovery.
            val current = state.accounts.singleOrNull { it.id == expected.id } ?: fail(MfaErrorCode.UNKNOWN_ACCOUNT)
            requireMfa(current.enrollmentRevision == expected.enrollmentRevision, MfaErrorCode.INVALID_SESSION)
            val trusted = session?.account ?: stored?.applyTo(current)
            Triple(discoveryRevision ?: ++refreshSequence, trusted, current.token)
        }
        val route = pinned ?: expected
        val target = endpoint ?: MfaEndpointPolicy.storedCallback(route.endpoint)
        var id = guid
        try {
            val response = client.phoneApp("PhoneAppAuthentication", target,
                listOf(client.context(guid, token, proof, true)), route.headers())
            id = canonicalGuid(response.required("guid"), MfaErrorCode.INVALID_RESPONSE)
            requireMfa(guid.isEmpty() || id == guid)
            return accept(response, guid, id, expected, revision, pinned, target)
        } catch (error: MfaProtocolException) {
            // Any received response that fails validation, including its GUID, rejects the requested
            // request; an untrusted response GUID is used only for discovery. Transport failures
            // and local write conflicts carry no verdict.
            val rejected = guid.ifEmpty { id }
            if (rejected.isNotEmpty() && error.code != MfaErrorCode.TRANSPORT_FAILURE &&
                error.code != MfaErrorCode.OPERATION_IN_PROGRESS) {
                withContext(NonCancellable) {
                    mutex.withLock {
                        val current = snapshot?.accounts?.singleOrNull { it.id == expected.id }
                        if (current?.enrollmentRevision == expected.enrollmentRevision) {
                            reject(rejected, expected.id, revision, error.code)
                        }
                    }
                }
            }
            throw error
        }
    }

    private suspend fun accept(
        response: MfaXml, guid: String, id: String, expected: MfaStoredState.Account,
        revision: Long, pinned: MfaStoredState.Account?, target: URI
    ): MfaAuthSession? {
        val route = pinned ?: expected
        val info = response.child("phoneAppInfo")
        fun field(name: String): MfaXml? {
            val matches = (response.children + info.children).filter { it.name == name }
            requireMfa(matches.size <= 1)
            return matches.singleOrNull()?.also { requireMfa(it.namespace == response.namespace) }
        }
        fun optional(name: String): String? = field(name)?.let {
            requireMfa(it.children.isEmpty())
            it.text
        }
        fun required(name: String): String = optional(name)?.takeIf { it.isNotBlank() }
            ?: fail(MfaErrorCode.INVALID_RESPONSE)
        requireMfa(required("tenantId").equals(expected.tenantId, true) &&
            required("azureObjectId").equals(expected.objectId, true) &&
            required("phoneAppDetailId") == expected.id, MfaErrorCode.UNKNOWN_ACCOUNT)
        requireMfa(info.attributes["mode"] == "standard", MfaErrorCode.UNSUPPORTED_POLICY)
        // EEID defaults the three optional requirements to false, not the request's silent mode.
        for (flag in listOf("returnLocationData", "isSilent", "isAppLockRequired", "pinChangeRequired")) {
            val value = optional(flag)
            if (value == null && flag != "isSilent") continue
            requireMfa(value?.lowercase(Locale.ROOT) in setOf("no", "false", "0"),
                MfaErrorCode.UNSUPPORTED_POLICY)
        }
        requireMfa(field("adminPolicies")?.let { it.text.isEmpty() && it.children.isEmpty() } != false,
            MfaErrorCode.UNSUPPORTED_POLICY)
        // A partial number-matching challenge is an incomplete response, not ordinary approval.
        val number = listOf("firstEntropyChallenge", "secondEntropyChallenge", "thirdEntropyChallenge")
            .all { !optional(it).isNullOrBlank() }
        requireMfa(number, MfaErrorCode.INVALID_RESPONSE)
        requireMfa(MfaCredentialPolicy.blockedReasons(optional("userCredentialPolicy"), number).isEmpty(),
            MfaErrorCode.UNSUPPORTED_POLICY)
        return mutex.withLock {
            val state = load()
            val latestAccount = state.accounts.singleOrNull { it.id == expected.id }
                ?: fail(MfaErrorCode.UNKNOWN_ACCOUNT)
            requireMfa(latestAccount.enrollmentRevision == expected.enrollmentRevision, MfaErrorCode.INVALID_SESSION)
            if (id in state.submitted) {
                // A locally submitted request stays replay-blocked; polling moves on to other accounts.
                if (guid.isEmpty()) return@withLock null
                fail(MfaErrorCode.INVALID_SESSION)
            }
            // An older refresh still in flight cannot override a newer authoritative rejection.
            requireNotRejected(id, revision)
            val existing = sessions[id]
            requireMfa(existing == null || existing.account.id == expected.id)
            requireMfa(existing == null || existing.publicValue.requiresNumberMatching == number,
                MfaErrorCode.UNSUPPORTED_POLICY)
            // Overlapping taps can advance the same GUID, but must not replace another GUID's route.
            val accountRevision = accountRevisions[expected.id] ?: 0L
            val updateAccount = revision > accountRevision && (pinned == null || existing?.revision == accountRevision)
            val base = if (updateAccount) latestAccount else route
            val merged = base.copy(endpoint = target.toString(),
                replicationScope = optional("replicationScope")?.takeIf { it.isNotBlank() } ?: base.replicationScope,
                routingHint = optional("routingHint") ?: base.routingHint,
                countryCode = optional("countryCode") ?: base.countryCode,
                dosPreventer = optional("dosPreventer")?.takeIf { it.isNotBlank() } ?: base.dosPreventer)
            requireMfa(merged.hasValidHeaders())
            if (existing != null && existing.revision > revision) return@withLock existing.publicValue
            val accounts = if (updateAccount) {
                state.accounts.map { if (it.id == expected.id) merged else it }
            } else state.accounts
            commit(state.copy(accounts = accounts,
                routes = capRoutes(state.routes - id + (id to MfaStoredState.Route.of(merged)), expected.id)))
            if (updateAccount) accountRevisions[expected.id] = revision
            val issued = existing?.publicValue ?: MfaAuthSession.create(
                id, expected.id, expected.name, expected.username, number,
                mapOf("type" to TAP_TYPE, "guid" to id, "registrationId" to expected.id)
            )
            sessions[id] = Session(issued, merged, revision)
            rejections.remove(id)
            issued
        }
    }

    // Called under mutex. Only a rejection newer than the published session can block it.
    private fun reject(guid: String, accountId: String, revision: Long, code: MfaErrorCode) {
        if (revision > maxOf(sessions[guid]?.revision ?: 0L, rejections[guid]?.revision ?: 0L)) {
            rejections[guid] = Rejection(accountId, revision, code)
        }
    }

    // Called under mutex. Fails with the newer rejection's code without consuming the session.
    private fun requireNotRejected(guid: String, revision: Long) {
        rejections[guid]?.let { requireMfa(it.revision < revision, it.code) }
    }

    suspend fun respond(value: MfaAuthSession, action: MfaAction): MfaDecision {
        val account = mutex.withLock {
            requireMfa(value !in invalidatedSessions, MfaErrorCode.INVALID_SESSION)
            val state = load()
            requireMfa(value.guid !in state.submitted, MfaErrorCode.INVALID_SESSION)
            val session = sessions[value.guid] ?: fail(MfaErrorCode.INVALID_NOTIFICATION)
            requireMfa(session.publicValue === value, MfaErrorCode.INVALID_NOTIFICATION)
            if (action is MfaAction.Approve) {
                requireMfa(action.number?.matches(Regex("[0-9]{1,10}")) == true, MfaErrorCode.INVALID_NUMBER)
            }
            requireMfa(submittedDeletion != session.account.id, MfaErrorCode.OPERATION_IN_PROGRESS)
            deciding += session.account.id
            session.account
        }
        try {
            return submit(value, action, account)
        } finally {
            withContext(NonCancellable) { mutex.withLock { deciding -= account.id } }
        }
    }

    private suspend fun submit(value: MfaAuthSession, action: MfaAction, account: MfaStoredState.Account): MfaDecision {
        // Recheck authoritative requirements before persisting the one-way submission guard.
        fetch(value.guid, account) ?: fail(MfaErrorCode.INVALID_SESSION)
        val (route, token) = mutex.withLock {
            val state = load()
            requireMfa(value.guid !in state.submitted, MfaErrorCode.INVALID_SESSION)
            val current = sessions[value.guid] ?: fail(MfaErrorCode.INVALID_SESSION)
            requireMfa(current.publicValue === value, MfaErrorCode.INVALID_SESSION)
            // A newer same-GUID rejection may complete after this decision's own refresh.
            requireNotRejected(value.guid, current.revision)
            val currentToken = state.accounts.single { it.id == account.id }.token
            commit(state.copy(submitted = state.submitted + value.guid, routes = state.routes - value.guid))
            sessions.remove(value.guid)
            current.account to currentToken
        }
        val approve = action is MfaAction.Approve
        val fields = listOf(
            client.context(value.guid, token, needsDos = false),
            MfaXml("oathCounter", MfaProof.counter().toString()), MfaXml("completedInteractively", "yes")
        ) + if (action is MfaAction.Approve) listOf(
            MfaXml("pin", attributes = mapOf("stored" to "no")), MfaXml("authenticate", "no"),
            MfaXml("selectedEntropyNumber", action.number.orEmpty())
        ) else listOf(
            MfaXml("authenticationResult", "2"),
            MfaXml("newDeviceToken", attributes = mapOf("notificationType" to "gcm"))
        )
        val response = client.phoneApp(
            if (approve) "PhoneAppPinValidation" else "PhoneAppAuthenticationResult",
            MfaEndpointPolicy.storedCallback(route.endpoint), fields, route.headers())
        if (approve) {
            val result = response.value("validationResult")
            // AuthNotInProgress is specific to number matching, not denial.
            requireMfa(result != "5", MfaErrorCode.INVALID_SESSION)
            numericSuccess(result, "6")
            return MfaDecision.APPROVED
        }
        numericSuccess(response.value("authenticationResultResult"), "1")
        return MfaDecision.DENIED
    }

    suspend fun deleteAuthMethod(registrationId: String, provider: TokenProvider) {
        val account = mutex.withLock {
            requireMfa(deleting == null, MfaErrorCode.OPERATION_IN_PROGRESS)
            cleanupToRetry?.let { (id, next) ->
                requireMfa(id == registrationId, MfaErrorCode.STORAGE_FAILURE)
                withContext(NonCancellable) { persistDeletion(id, next) }
                return
            }
            val account = load().accounts.singleOrNull { it.id == registrationId }
                ?: fail(MfaErrorCode.REGISTRATION_NOT_FOUND)
            deleting = account.id
            account
        }
        try {
            requireMfa(account.tenantId.matches(GUID))
            val endpoint = MfaEndpointPolicy.authenticatorMethod(account.objectId, account.id)
            val parameters = TokenProviderParameters("https://$PUBLIC_CLOUD_HOST/${account.tenantId}",
                listOf(GRAPH_SCOPE), NGC_MFA_CLAIMS, account.tenantId, account.objectId, account.username,
                correlationId = currentCoroutineContext()[MfaCorrelation]?.let { UUID.fromString(it.id) }
                    ?: UUID.randomUUID())
            // Retrieval and decisions remain available while the host signs in.
            val token = try {
                provider.getAccessToken(parameters)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                throw MfaProviderException(error)
            }
            mutex.withLock {
                val current = load().accounts.singleOrNull { it.id == account.id }
                requireMfa(current != null && current.tenantId == account.tenantId &&
                    current.objectId == account.objectId &&
                    current.enrollmentRevision == account.enrollmentRevision, MfaErrorCode.UNKNOWN_ACCOUNT)
                requireMfa(pending == null && !updating && account.id !in deciding, MfaErrorCode.OPERATION_IN_PROGRESS)
                currentCoroutineContext().ensureActive()
                validateDeletionToken(account, token)
                submittedDeletion = account.id
            }
            // Once sent, await the bounded outcome and finish cleanup even if the caller cancels.
            withContext(NonCancellable) {
                client.deleteAuthenticatorMethod(endpoint, token.accessToken)
                mutex.withLock {
                    invalidateSessions(account.id)
                    persistDeletion(account.id, load().withoutRegistration(account.id))
                }
            }
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    deleting = null
                    submittedDeletion = null
                }
            }
        }
    }

    private fun invalidateSessions(id: String) {
        sessions.values.filter { it.account.id == id }.forEach {
            invalidatedSessions[it.publicValue] = Unit
        }
        sessions.values.removeAll { it.account.id == id }
        rejections.values.removeAll { it.accountId == id }
        accountRevisions.remove(id)
    }

    // Caller holds mutex in NonCancellable. A failed rename/fsync may already have installed next;
    // writing the identical logical snapshot again is safe, reading an older one is not.
    private suspend fun persistDeletion(id: String, next: MfaStoredState) {
        cleanupToRetry = id to next
        snapshot = null
        store.saveConfirmedDeletion(next)
        snapshot = next
        cleanupToRetry = null
    }

    private fun validateDeletionToken(account: MfaStoredState.Account, token: TokenProviderResult) {
        requireMfa(token.tenantId.equals(account.tenantId, true) && token.objectId.equals(account.objectId, true),
            MfaErrorCode.ACCOUNT_MISMATCH)
        val expiresOn = token.expiresOn
        // MSAL records the commercial preferred-cache host on tokens even when the network host differs.
        requireMfa(token.authorityHost.equals(PUBLIC_CLOUD_HOST, true) ||
            token.authorityHost.equals("login.windows.net", true), MfaErrorCode.INVALID_TOKEN)
        requireMfa(BEARER_CREDENTIAL.matches(token.accessToken) &&
            expiresOn != null && expiresOn.time > System.currentTimeMillis() &&
            token.authenticationScheme.equals("Bearer", true) &&
            token.scopes.any { it.equals(GRAPH_PERMISSION, true) || it.equals(GRAPH_SCOPE, true) },
            MfaErrorCode.INVALID_TOKEN)
    }

    private suspend fun awaitValidation(operation: Pending): Validation =
        withTimeoutOrNull(validationTimeoutMillis) { operation.result.await() }
            ?: fail(MfaErrorCode.VALIDATION_TIMEOUT)

    private suspend fun clearPending(operation: Pending) = withContext(NonCancellable) {
        mutex.withLock { if (pending === operation) pending = null }
    }

    private suspend fun load(): MfaStoredState {
        requireMfa(!storageFailed && cleanupToRetry == null, MfaErrorCode.STORAGE_FAILURE)
        return snapshot ?: store.load().also { it.validate(); snapshot = it }
    }

    private suspend fun commit(next: MfaStoredState) = withContext(NonCancellable) {
        requireMfa(!storageFailed && cleanupToRetry == null, MfaErrorCode.STORAGE_FAILURE)
        if (next == snapshot) return@withContext
        // All registrations share one file. An uncertain write would prevent even confirmed
        // deletion cleanup from being saved or retried.
        requireMfa(submittedDeletion == null, MfaErrorCode.OPERATION_IN_PROGRESS)
        next.validate()
        try {
            store.save(next)
        } catch (error: Exception) {
            // The rename may have completed even though a later durability step failed.
            // Neither the old cache nor an automatic reload establishes a safe continuation.
            storageFailed = true
            snapshot = null
            sessions.clear()
            pending?.result?.completeExceptionally(MfaProtocolException(MfaErrorCode.STORAGE_FAILURE))
            throw error
        }
        snapshot = next
    }

    // Keep the most recently refreshed routes; an evicted request falls back to the account route.
    private fun capRoutes(routes: Map<String, MfaStoredState.Route>, accountId: String):
        Map<String, MfaStoredState.Route> {
        val owned = routes.filterValues { it.accountId == accountId }.keys
        return routes - owned.take(maxOf(0, owned.size - MfaStoredState.MAX_ROUTES_PER_ACCOUNT)).toSet()
    }

    private fun numericSuccess(code: String, success: String) {
        requireMfa(code.matches(Regex("[0-9]{1,10}")))
        requireMfa(code == success, MfaErrorCode.SERVICE_REJECTED)
    }

    private fun canonicalGuid(value: String?, error: MfaErrorCode): String {
        requireMfa(value != null && value.matches(GUID), error)
        return UUID.fromString(value).toString()
    }

    private class Pending(
        val token: String,
        val endpoint: URI,
        val tenantId: String,
        val account: MfaStoredState.Account? = null,
        val validationGuids: MutableSet<String> = mutableSetOf(),
        var startConfirmed: Boolean = false,
        var completionConfirmed: Boolean = false,
        var attempted: Boolean = false,
        val result: CompletableDeferred<Validation> = CompletableDeferred()
    )

    private class Validation(val response: MfaXml, val endpoint: URI, val tenantId: String?)

    private class Rejection(val accountId: String, val revision: Long, val code: MfaErrorCode)

    private class Session(
        val publicValue: MfaAuthSession,
        val account: MfaStoredState.Account,
        val revision: Long
    )
}
