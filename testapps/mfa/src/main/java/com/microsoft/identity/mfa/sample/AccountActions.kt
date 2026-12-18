// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
package com.microsoft.identity.mfa.sample

import com.microsoft.identity.client.claims.ClaimsRequest
import com.microsoft.identity.client.tokenprovider.TokenProvider
import com.microsoft.identity.client.tokenprovider.TokenProviderParameters
import com.microsoft.identity.client.tokenprovider.TokenProviderResult
import com.microsoft.identity.nativeauth.mfa.MfaExpectedAccount
import com.microsoft.identity.nativeauth.mfa.MfaRegistrationParameters
import java.util.UUID

/** An immutable, in-memory binding shared by every activation path. */
internal class Enrollment(private val customer: String, val account: MfaExpectedAccount) {
    init {
        require(account.username.isNotBlank())
        for (id in listOf(customer, account.tenantId, account.objectId)) {
            val uuid = UUID.fromString(id)
            require(uuid != UUID(0, 0) && uuid.toString().equals(id, true))
        }
    }

    fun qr(text: String) = MfaRegistrationParameters.QrCode(text, customer, account)
    fun manual(code: String, url: String) = MfaRegistrationParameters.Activation(code, url, customer, account)
}

internal class WrongAccount : Exception()
internal class AuthCancelled : Exception()
internal class AuthFailed : Exception()

/** The SDK supplies the target identity, not the most recent enrollment or the browser login hint. */
internal class DeleteProvider(
    private val authorize: suspend (TokenProviderParameters, ClaimsRequest) -> TokenProviderResult
) : TokenProvider {
    override suspend fun getAccessToken(parameters: TokenProviderParameters): TokenProviderResult {
        if (!parameters.allowsInteraction || parameters.claimsRequestJson.isNullOrBlank() ||
            parameters.tenantId.isNullOrBlank() || parameters.objectId.isNullOrBlank()) throw AuthFailed()
        val claims = try {
            ClaimsRequest.getClaimsRequestFromJsonString(parameters.claimsRequestJson)
        } catch (_: RuntimeException) {
            throw AuthFailed()
        } ?: throw AuthFailed()
        val amr = claims.accessTokenClaimsRequested.singleOrNull { it.name == "amr" }?.additionalInformation
        if (amr?.essential != true || amr.values != listOf("ngcmfa")) throw AuthFailed()
        val result = authorize(parameters, claims)
        if (!result.tenantId.equals(parameters.tenantId, true) ||
            !result.objectId.equals(parameters.objectId, true)) throw WrongAccount()
        return result
    }
}

internal suspend fun deleteConfirmed(
    id: String?,
    currentIds: List<String>,
    delete: suspend (String) -> Unit,
    onDeleted: (String) -> Unit
) {
    if (id == null || id !in currentIds) return
    delete(id)
    onDeleted(id)
}

internal fun deleteFailure(code: String?) = when (code) {
    "SERVICE_REJECTED" -> "Delete failed — check Graph permission and verification with the owner."
    "STORAGE_FAILURE" -> "Delete incomplete — verify hosted settings and local cleanup with the owner."
    "ACCOUNT_MISMATCH" -> "Delete failed — sign in as the account shown on the method."
    "REGISTRATION_NOT_FOUND", "UNKNOWN_ACCOUNT", "OPERATION_IN_PROGRESS", "INVALID_TOKEN" ->
        "Delete failed — refresh methods and check authorization."
    else -> "Delete outcome unknown — check hosted settings with the owner. Do not retry."
}
