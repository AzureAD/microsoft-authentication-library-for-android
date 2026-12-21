// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.nativeauth.mfa

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import com.microsoft.identity.client.tokenprovider.TokenProvider
import com.microsoft.identity.nativeauth.mfa.internal.EncryptedMfaStore
import com.microsoft.identity.nativeauth.mfa.internal.MfaEngine
import com.microsoft.identity.nativeauth.mfa.internal.MfaErrorCode
import com.microsoft.identity.nativeauth.mfa.internal.MfaServiceClient
import com.microsoft.identity.nativeauth.mfa.internal.UrlConnectionMfaTransport
import com.microsoft.identity.nativeauth.mfa.internal.mfaOperation
import com.microsoft.identity.nativeauth.mfa.internal.requireMfa

/**
 * Registers MFA accounts and responds to sign-in requests using the hosting app's push delivery.
 *
 * Uses encrypted, application-private storage and trusted commercial-cloud service endpoints.
 * The host owns FCM registration, notification delivery, user interaction and, for deletion,
 * token acquisition. A validation-only service response is not a successful workflow.
 * A failed storage commit disables further stateful work: the on-disk state may have advanced.
 * The only exception is retrying the exact local cleanup for a confirmed [deleteAuthMethod].
 *
 * SDK-originated errors use the same six classifiers across operations. Cancellation remains
 * separate; neither failure nor cancellation implies rollback or permission to replay a mutation.
 * Token-provider errors are host-owned and propagate unchanged.
 * Run all MFA operations in the application's manifest-declared default process. If a push
 * service runs in another process, forward the notification or token to the default process
 * instead of calling this SDK there. A non-owner or unidentified process gets a general
 * [MfaSdkException] before MFA storage or the network is accessed.
 * Use [getInstance] from both UI and push-service components in the default process.
 *
 * Warning: This API is experimental. It may be changed in the future without notice.
 * Do not use in production applications.
 */
@ExperimentalMfaApi
class MfaSdkManager private constructor(engineProvider: () -> MfaEngine) {
    private val engine by lazy(engineProvider)
    /**
     * Supplies the current raw FCM token without requesting notification permission or enrolling.
     *
     * Persists the token, then updates existing registrations sequentially using
     * push validation without reenrollment. Accounts already using the token are skipped; with no
     * updates needed, no service call is made. Forward validation notifications to
     * [handlePushNotification] while this operation is pending.
     *
     * Success requires validation and local persistence for every affected account. Failure stops
     * remaining work without rolling back completed accounts; the latest token may already be stored.
     * Uncertain submitted updates require service-defined recovery, not automatic replay or a promise
     * of resumability after process restart. Later calls can still update untouched accounts whose
     * validation pushes are distinguishable, but cannot report success while any update is unresolved.
     * Supplying the old token does not resolve an uncertain update.
     * A validation handler already in flight can persist a confirmed update after its
     * initiating caller has stopped waiting.
     *
     * Warning: This API is experimental. It may be changed in the future without notice.
     * Do not use in production applications.
     * @param deviceToken Opaque raw FCM token. Never log it.
     * @throws MfaSdkException If validation, rotation or persistence fails.
     */
    suspend fun updatePushRegistration(deviceToken: String): Unit =
        mfaOperation { engine.updatePushRegistration(deviceToken) }

    /**
     * Registers an account from decoded QR text or manual activation details without requiring
     * prior user sign-in.
     *
     * First await [updatePushRegistration]. Validates and normalizes the activation
     * input; begins activation and processes validation pushes concurrently through
     * [handlePushNotification]. Keep pending enrollment in memory, validate the notification
     * tenant ID (if supplied) against the identity returned by activation, then confirm with the
     * service and persist locally before returning display metadata. The validation push may omit
     * its username; a non-blank conflicting username still fails. Validation-push metadata is used
     * only if that push was answered while activation was in progress.
     * If SAS reuses the ID for the same account, replace its
     * credentials and invalidate that registration's outstanding local sessions.
     *
     * Failure or cancellation returns no registration but does not prove remote rollback. Lost
     * confirmation responses and local-save failures may leave an activated remote method.
     * No automatic retry, reconciliation, compensating deletion or durable enrollment resumption
     * is promised. A new enrollment attempt is not recovery of a previous uncertain attempt.
     *
     * Warning: This API is experimental. It may be changed in the future without notice.
     * Do not use in production applications.
     * @param registrationParameters Activation material. Never log it.
     * @throws MfaSdkException If input, enrollment, confirmation or persistence fails.
     */
    suspend fun registerAuthMethod(
        registrationParameters: MfaRegistrationParameters
    ): MfaRegistrationResult = mfaOperation { engine.register(registrationParameters) }

    /**
     * Lists confirmed, locally stored registrations without querying the service.
     *
     * Returns an empty list when none exist and excludes pending enrollment.
     * Listing does not detect server-side removal or prove current validity.
     *
     * Warning: This API is experimental. It may be changed in the future without notice.
     * Do not use in production applications.
     * @throws MfaSdkException If local storage cannot be read.
     */
    suspend fun registeredAuthMethods(): List<MfaRegistrationResult> =
        mfaOperation { engine.registrations() }

    /**
     * Handles an FCM data message without presenting UI or submitting a user decision.
     *
     * Validates recognized MFA fields and their account/pending-operation context.
     * Authentication notifications retrieve sessions from the service on every delivery.
     * Forward validation pushes while registration or token update is pending. They complete
     * the corresponding operation and return no sessions. Unrelated notifications return an empty
     * list without a service call; malformed or mismatched MFA input throws instead.
     *
     * Returned sessions support both approval and denial; unsupported policy fails retrieval.
     * On delivery, pass the FCM data map. For each returned session, copy its entire
     * [MfaAuthSession.notificationData] into a request-specific, explicit, immutable `PendingIntent`.
     * On tap, pass that map unchanged to this method on the current manager to retrieve that
     * request if still pending, even after process death. Handle validation pushes only on
     * delivery. Neither delivery nor a tap submits a decision.
     *
     * Warning: This API is experimental. It may be changed in the future without notice.
     * Do not use in production applications.
     * @param payload FCM data on delivery or SDK-issued notification data on tap. Never log it.
     * @throws MfaSdkException If recognized input, association, policy or service validation fails.
     */
    suspend fun handlePushNotification(payload: Map<String, String>): List<MfaAuthSession> =
        mfaOperation { engine.handlePush(payload) }

    /**
     * Retrieves pending sessions, deduplicated by GUID, for locally registered accounts.
     *
     * No accounts means no service calls. A no-pending result skips only that account.
     * An account check/fetch failure or unsupported policy throws instead of returning misleading
     * empty or partial results.
     * Polling refreshes known requests without replacing the session objects issued by this manager.
     * Every returned session supports approval and denial, subject to current service validation.
     * Retain the original session for [respond]; the host owns presentation.
     *
     * Warning: This API is experimental. It may be changed in the future without notice.
     * Do not use in production applications.
     * @throws MfaSdkException If any account check, session fetch or policy validation fails.
     */
    suspend fun pullPendingNotifications(): List<MfaAuthSession> = mfaOperation { engine.pull() }

    /**
     * Submits an explicit approval or denial and returns only its service-acknowledged decision.
     *
     * Requires the original session issued by this manager and rejects submitted or
     * completed sessions. Validate a required matching number before submission; missing input never
     * downgrades approval. Ordinary approval requires authoritative policy and backend support.
     * Ordinary approval is currently unsupported and fails session retrieval. Denial requires no
     * number. Unsupported policies fail retrieval rather than yielding deny-only
     * sessions, and revalidation must fail before submission if support is no longer established.
     *
     * Persist replay protection before submission. After an uncertain failure or cancellation, keep
     * the conservative replay block: do not automatically retry, switch actions or change modes.
     * Wrong-number continuation requires a confirmed service contract, not an assumed retry allowance.
     * Failed approval throws rather than returning [MfaDecision.DENIED]. An acknowledgment does not
     * mean sign-in completed or a token was issued.
     *
     * Warning: This API is experimental. It may be changed in the future without notice.
     * Do not use in production applications.
     * @param session Exact object returned by this manager, including one retrieved on tap.
     * Do not persist or reconstruct it.
     * @param action Explicit user choice; never log a supplied matching number.
     * @throws MfaSdkException If the session, number, policy or service acknowledgment is invalid.
     */
    suspend fun respond(session: MfaAuthSession, action: MfaAction): MfaDecision =
        mfaOperation { engine.respond(session, action) }

    /**
     * Deletes a registered authentication method through Microsoft Graph, then removes it locally.
     *
     * Supports commercial-cloud registrations. Asks [tokenProvider] for a delegated token for the
     * registration's tenant authority with the Graph UserAuthenticationMethod.ReadWrite scope and
     * essential ngcmfa claims; Graph enforces recent strong authentication. If acquisition throws,
     * that exact error propagates without wrapping, classification or logging, and no request is sent.
     * The returned tenant and object must match the registration; a mismatch reports
     * [MfaSdkException.isUserSignedInWithMismatchedAccount]. A missing or non-commercial authority
     * host or an unusable, expired, non-Bearer or insufficiently scoped token is a general error.
     * The access token is not decoded or stored.
     *
     * Only HTTP 204 or 404 removes the local registration and invalidates its sessions. Other
     * responses throw and retain local data, without automatic retry or local-only removal. A
     * transport failure or timeout leaves the remote outcome unknown; a later call can reconcile an
     * already-deleted method through 404. Once the request is sent, cancellation waits for the
     * bounded response and local cleanup. If saving fails, retry the same ID on this manager to
     * finish only that save, without acquiring another token or contacting Graph. Other stateful
     * work cannot proceed until that snapshot is durable. After restart, a still-listed method
     * can be reconciled through Graph.
     * Other registrations, the push token, replay protection and the host's sign-in state are unchanged.
     * If a deleted registration had an uncertain push-token update, updates that could receive
     * its late validation push remain blocked, even after restart.
     *
     * Retrieval and decisions remain available while the provider acquires a token. A decision in
     * flight for the registration prevents deletion; once deletion is sent, decisions for it,
     * enrollment, push-token updates and another deletion fail until it finishes. Operations on
     * any registration that need to write the shared store also fail with OPERATION_IN_PROGRESS
     * during this interval and can be retried afterward.
     *
     * Warning: This API is experimental. It may be changed in the future without notice.
     * Do not use in production applications.
     * @param registrationId Identifier returned by enrollment or [registeredAuthMethods].
     * @param tokenProvider Host provider, such as browser-based MSAL mapped with
     * [com.microsoft.identity.client.tokenprovider.TokenProviderResult.from].
     * @throws MfaSdkException If the registration, token, Graph response or persistence is invalid.
     */
    suspend fun deleteAuthMethod(registrationId: String, tokenProvider: TokenProvider): Unit =
        mfaOperation { engine.deleteAuthMethod(registrationId, tokenProvider) }

    /**
     * Java variant of [updatePushRegistration]; completion follows [MfaCallback]'s background contract.
     *
     * Warning: This API is experimental. It may be changed in the future without notice.
     * Do not use in production applications.
     */
    fun updatePushRegistration(deviceToken: String, callback: MfaCallback<Void?>): MfaOperation =
        launchMfaOperation(callback) { updatePushRegistration(deviceToken); null }

    /**
     * Java variant of [registerAuthMethod]; delegates to the same suspend operation.
     *
     * Warning: This API is experimental. It may be changed in the future without notice.
     * Do not use in production applications.
     */
    fun registerAuthMethod(
        registrationParameters: MfaRegistrationParameters,
        callback: MfaCallback<MfaRegistrationResult>
    ): MfaOperation = launchMfaOperation(callback) { registerAuthMethod(registrationParameters) }

    /**
     * Java variant of [registeredAuthMethods]; delegates to the same suspend operation.
     *
     * Warning: This API is experimental. It may be changed in the future without notice.
     * Do not use in production applications.
     */
    fun registeredAuthMethods(callback: MfaCallback<List<MfaRegistrationResult>>): MfaOperation =
        launchMfaOperation(callback) { registeredAuthMethods() }

    /**
     * Java variant of [handlePushNotification]; delegates to the same suspend operation.
     *
     * Warning: This API is experimental. It may be changed in the future without notice.
     * Do not use in production applications.
     */
    fun handlePushNotification(
        payload: Map<String, String>,
        callback: MfaCallback<List<MfaAuthSession>>
    ): MfaOperation = launchMfaOperation(callback) { handlePushNotification(payload) }

    /**
     * Java variant of [pullPendingNotifications]; delegates to the same suspend operation.
     *
     * Warning: This API is experimental. It may be changed in the future without notice.
     * Do not use in production applications.
     */
    fun pullPendingNotifications(callback: MfaCallback<List<MfaAuthSession>>): MfaOperation =
        launchMfaOperation(callback) { pullPendingNotifications() }

    /**
     * Java variant of [respond]; delegates to the same suspend operation.
     *
     * Warning: This API is experimental. It may be changed in the future without notice.
     * Do not use in production applications.
     */
    fun respond(
        session: MfaAuthSession,
        action: MfaAction,
        callback: MfaCallback<MfaDecision>
    ): MfaOperation = launchMfaOperation(callback) { respond(session, action) }

    /**
     * Java variant of [deleteAuthMethod]; delegates to the same suspend operation. Adapt a Java
     * provider with [TokenProvider.from].
     *
     * Warning: This API is experimental. It may be changed in the future without notice.
     * Do not use in production applications.
     */
    fun deleteAuthMethod(
        registrationId: String,
        tokenProvider: TokenProvider,
        callback: MfaCallback<Void?>
    ): MfaOperation = launchMfaOperation(callback) { deleteAuthMethod(registrationId, tokenProvider); null }

    /** Factory for the hosting application's manager. */
    companion object {
        private const val META_CLIENT_ID = "com.microsoft.identity.nativeauth.mfa.CLIENT_ID"
        private val instances = HashMap<String, MfaSdkManager>()
        private val clientIds = HashMap<String, MutableSet<String>>()

        /**
         * Returns the process-wide manager for the hosting application. Only the application context
         * is retained; the first operation checks process ownership before initializing storage
         * or service clients.
         *
         * Warning: This API is experimental. It may be changed in the future without notice.
         * Do not use in production applications.
         * @param context Any host app context, including an Activity or Service.
         */
        @JvmStatic
        fun getInstance(context: Context): MfaSdkManager = createInstance(context, clientId = null)

        /**
         * Returns the process-wide manager configured with the onboarded customer Microsoft Entra
         * application (client) ID used for EEID V2 push-token rotation. Calling [getInstance] with
         * and without [clientId] across UI and push-service components returns the same manager.
         *
         * Warning: This API is experimental. It may be changed in the future without notice.
         * Do not use in production applications.
         * @param context Any host app context, including an Activity or Service.
         * @param clientId Onboarded customer Entra application (client) ID GUID.
         */
        @JvmStatic
        fun getInstance(context: Context, clientId: String): MfaSdkManager =
            createInstance(context, clientId = clientId)

        private fun createInstance(context: Context, clientId: String?): MfaSdkManager {
            val app = context.applicationContext
            val packageName = app.packageName
            return synchronized(instances) {
                if (clientId != null) {
                    clientIds.getOrPut(packageName) { LinkedHashSet() }.add(clientId.trim())
                }
                instances.getOrPut(packageName) {
                    MfaSdkManager {
                        requireDefaultAppProcess(app)
                        @Suppress("DEPRECATION")
                        val info = app.packageManager.getPackageInfo(
                            packageName, android.content.pm.PackageManager.GET_META_DATA
                        )
                        @Suppress("DEPRECATION")
                        val version = MfaServiceClient.resolveAppVersion(info.versionName, info.versionCode)
                        val metaClientId = info.applicationInfo?.metaData?.getString(META_CLIENT_ID)
                        MfaEngine(
                            EncryptedMfaStore(app, "msal-mfa-v1.bin"),
                            MfaServiceClient(UrlConnectionMfaTransport(), packageName, version,
                                Build.VERSION.RELEASE, Build.MODEL),
                            customerAppIdProvider = {
                                val supplied = synchronized(instances) {
                                    clientIds[packageName]?.toList().orEmpty()
                                }
                                val candidates = if (supplied.isNotEmpty()) supplied
                                else listOfNotNull(metaClientId)
                                val canonical = candidates
                                    .map(com.microsoft.identity.nativeauth.mfa.internal.MfaGuid::canonical)
                                    .distinct()
                                requireMfa(canonical.size <= 1, MfaErrorCode.INVALID_CONFIGURATION)
                                canonical.singleOrNull()
                            }
                        )
                    }
                }
            }
        }

        private fun requireDefaultAppProcess(app: Context) {
            val current = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Application.getProcessName()
            } else {
                val pid = Process.myPid()
                app.getSystemService(ActivityManager::class.java)?.runningAppProcesses
                    ?.firstOrNull { it.pid == pid }?.processName
            }
            requireMfa(!current.isNullOrBlank() && current == app.applicationInfo.processName,
                MfaErrorCode.DEFAULT_APP_PROCESS_REQUIRED)
        }

        @JvmSynthetic
        internal fun create(engine: MfaEngine): MfaSdkManager = MfaSdkManager { engine }
    }
}
