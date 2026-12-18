// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
@file:OptIn(com.microsoft.identity.nativeauth.mfa.ExperimentalMfaApi::class)

package com.microsoft.identity.nativeauth.mfa.internal

import com.google.gson.annotations.SerializedName
import com.microsoft.identity.nativeauth.mfa.MfaRegistrationResult

// Only confirmed accounts and replay guards are durable; pending enrollment is memory-only.
internal data class MfaStoredState(
    @SerializedName("version") val version: Int = 1,
    @SerializedName("token") val token: String? = null,
    @SerializedName("accounts") val accounts: List<Account> = emptyList(),
    @SerializedName("submitted") val submitted: Set<String> = emptySet(),
    @SerializedName("enrollments") val enrollments: Set<String> = emptySet(),
    @SerializedName("blockedTokenUpdates") val blockedTokenUpdates: Set<String> = emptySet(),
    // Trusted per-request routing, so a tap after restart reaches the request's own route.
    @SerializedName("routes") val routes: Map<String, Route> = emptyMap(),
    // Hashes of tenant/start-host pairs, not deleted account identifiers or credentials.
    @SerializedName("deletedUpdateRoutes") val deletedUpdateRoutes: Set<String> = emptySet()
) {
    companion object {
        const val MAX_ACCOUNTS = 100
        const val MAX_ROUTES_PER_ACCOUNT = 32
        private val DIGEST = Regex("[0-9a-f]{64}")

        private fun updateRouteKey(tenant: String, host: String?) =
            MfaProof.digest("${tenant.lowercase()}\u0000${host.orEmpty().lowercase()}")
    }
    override fun toString(): String = "MfaStoredState(<redacted>)"

    // The guard hashes include the tenant, so an unidentified tenant cannot rule out a match.
    fun blocksDeletedUpdate(tenant: String?, host: String): Boolean = deletedUpdateRoutes.isNotEmpty() &&
        (tenant.isNullOrBlank() || updateRouteKey(tenant, host) in deletedUpdateRoutes ||
            updateRouteKey(tenant, null) in deletedUpdateRoutes)

    fun withoutRegistration(id: String): MfaStoredState {
        val guards = if (id in blockedTokenUpdates) {
            val account = accounts.single { it.id == id }
            // Legacy pending updates have no start host: every host in that tenant is ambiguous.
            deletedUpdateRoutes + updateRouteKey(account.tenantId,
                account.tokenUpdateEndpoint?.let { MfaEndpointPolicy.service(it).host })
        } else deletedUpdateRoutes
        // An older reader must fail closed rather than silently ignore a detached replay guard.
        return copy(version = if (guards.isEmpty()) version else 2, deletedUpdateRoutes = guards,
            accounts = accounts.filterNot { it.id == id }, blockedTokenUpdates = blockedTokenUpdates - id,
            routes = routes.filterValues { it.accountId != id })
    }

    data class Route(
        @SerializedName("accountId") val accountId: String,
        @SerializedName("endpoint") val endpoint: String,
        @SerializedName("replicationScope") val replicationScope: String,
        @SerializedName("routingHint") val routingHint: String,
        @SerializedName("countryCode") val countryCode: String
    ) {
        override fun toString(): String = "MfaStoredState.Route(<redacted>)"
        fun applyTo(account: Account) = account.copy(endpoint = endpoint, replicationScope = replicationScope,
            routingHint = routingHint, countryCode = countryCode)

        companion object {
            fun of(account: Account) = Route(account.id, account.endpoint, account.replicationScope,
                account.routingHint, account.countryCode)
        }
    }

    data class Account(
        @SerializedName("id") val id: String,
        @SerializedName("name") val name: String,
        @SerializedName("username") val username: String,
        @SerializedName("secret") val secret: String,
        @SerializedName("tenantId") val tenantId: String,
        @SerializedName("objectId") val objectId: String,
        @SerializedName("endpoint") val endpoint: String,
        @SerializedName("token") val token: String,
        @SerializedName("dosPreventer") val dosPreventer: String,
        @SerializedName("previousToken") val previousToken: String = "",
        @SerializedName("groupKey") val groupKey: String = "",
        @SerializedName("replicationScope") val replicationScope: String = "",
        @SerializedName("routingHint") val routingHint: String = "",
        @SerializedName("countryCode") val countryCode: String = "",
        @SerializedName("tokenUpdateEndpoint") val tokenUpdateEndpoint: String? = null,
        // Absent in registrations saved before V2 rotation required it; such registrations cannot rotate.
        @SerializedName("customerAppId") val customerAppId: String? = null,
        // Sign-in can change the current route before the first V2 Start.
        @SerializedName("firstRotationScope") val firstRotationScope: String? = null,
        @Transient val enrollmentRevision: Long = 0
    ) {
        override fun toString(): String = "MfaStoredState.Account(<redacted>)"
        fun display() = MfaRegistrationResult(id, name, username)
        fun headers(scope: String = replicationScope) = mapOf("x-ms-client-tenant-id" to tenantId,
            "x-ms-client-replication-scope" to scope, "x-ms-routing-hint" to routingHint,
            "x-ms-client-tenant-country-code" to countryCode)
        fun hasValidHeaders() = headers().values.all { MfaServiceClient.isValidHeaderValue(it) }
    }

    fun validate() {
        requireMfa((version == 1 && deletedUpdateRoutes.isEmpty() || version == 2 && deletedUpdateRoutes.isNotEmpty()) &&
            deletedUpdateRoutes.all(DIGEST::matches) &&
            accounts.size <= MAX_ACCOUNTS && submitted.size <= 100_000 &&
            enrollments.size <= 100_000, MfaErrorCode.STORAGE_FAILURE)
        requireMfa(token == null || token.isNotBlank() && token.length <= 4096,
            MfaErrorCode.STORAGE_FAILURE)
        requireMfa(accounts.map { it.id }.distinct().size == accounts.size &&
            blockedTokenUpdates.all { id -> accounts.any { it.id == id } },
            MfaErrorCode.STORAGE_FAILURE)
        requireMfa(enrollments.all(DIGEST::matches),
            MfaErrorCode.STORAGE_FAILURE)
        accounts.forEach {
            requireMfa(listOf(it.id, it.name, it.username, it.secret, it.tenantId, it.objectId,
                it.endpoint, it.token, it.dosPreventer).all { v -> v.isNotBlank() } &&
                it.token.length <= 4096 && it.previousToken.length <= 4096 && it.hasValidHeaders() &&
                it.customerAppId?.let(MfaGuid::isValid) != false &&
                it.firstRotationScope?.let { scope -> MfaServiceClient.isValidHeaderValue(scope) } != false,
                MfaErrorCode.STORAGE_FAILURE)
            MfaEndpointPolicy.service(it.endpoint)
            it.tokenUpdateEndpoint?.let { endpoint ->
                requireMfa(it.id in blockedTokenUpdates, MfaErrorCode.STORAGE_FAILURE)
                MfaEndpointPolicy.service(endpoint)
            }
            MfaProof.validation(it.secret, 0)
        }
        requireMfa(routes.values.groupingBy { it.accountId }.eachCount().all { (id, count) ->
            count <= MAX_ROUTES_PER_ACCOUNT && accounts.any { it.id == id }
        }, MfaErrorCode.STORAGE_FAILURE)
        routes.forEach { (guid, route) ->
            requireMfa(guid.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) &&
                guid !in submitted && route.applyTo(accounts.single { it.id == route.accountId }).hasValidHeaders(),
                MfaErrorCode.STORAGE_FAILURE)
            MfaEndpointPolicy.service(route.endpoint)
        }
    }
}
