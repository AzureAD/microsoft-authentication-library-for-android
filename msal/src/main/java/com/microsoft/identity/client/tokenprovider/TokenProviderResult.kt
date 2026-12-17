// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.client.tokenprovider

import com.microsoft.identity.client.AuthenticationResult
import com.microsoft.identity.client.IAccount
import com.microsoft.identity.client.IAuthenticationResult
import com.microsoft.identity.client.IMultiTenantAccount
import com.microsoft.identity.client.exception.MsalClientException
import com.microsoft.identity.common.java.util.SchemaUtil.MISSING_FROM_THE_TOKEN_RESPONSE
import com.microsoft.identity.nativeauth.mfa.ExperimentalMfaApi
import java.util.Collections
import java.util.Date

/**
 * Immutable token and account metadata mapped from the authentication library's result.
 *
 * Identity must describe the authenticated account for this acquisition, not copied request values
 * or identity inferred by decoding the access token. Use [from] for MSAL results; other providers
 * map their own authenticated account. Consumers validate required metadata; the resource validates
 * authorization. Do not log this result or persist it. No refresh token crosses this API.
 *
 * Warning: This API is experimental. It may be changed in the future without notice.
 * Do not use in production applications.
 * @property accessToken Original access token. Do not modify or log it.
 * @property tenantId Actual authenticated tenant identifier.
 * @property objectId Actual authenticated object's identifier in that tenant.
 * @property authenticationScheme Returned token scheme, such as Bearer. Do not relabel an unknown
 * or different scheme as Bearer.
 * @property authorityHost Host of the authenticated token environment. Do not copy the requested
 * authority or use the home account's issuer. Leave absent if the provider cannot establish it;
 * commercial Graph deletion requires this metadata and rejects an unknown environment.
 */
@ExperimentalMfaApi
class TokenProviderResult @JvmOverloads constructor(
    val accessToken: String,
    expiresOn: Date?,
    scopes: List<String>,
    val tenantId: String,
    val objectId: String,
    val authenticationScheme: String,
    val authorityHost: String? = null
) {
    private val expiresOnMillis = expiresOn?.time

    /** Token expiry, or null when unavailable. Each read returns an independent snapshot. */
    val expiresOn: Date?
        get() = expiresOnMillis?.let { Date(it) }

    /** Immutable snapshot of granted scopes, not a copy of the requested permissions. */
    val scopes: List<String> = Collections.unmodifiableList(ArrayList(scopes))

    /** Omits the token, scopes and account information. */
    override fun toString(): String = "TokenProviderResult(<redacted>)"

    /** Factory for MSAL authentication results. */
    companion object {
        /**
         * Maps an MSAL result to the account in the token's tenant, including a guest tenant
         * profile of a multi-tenant account. A home account restored without an ID token can
         * supply its cached object ID only for a result in its own tenant.
         * @throws MsalClientException If the result does not identify exactly one authenticated
         * account in its tenant.
         */
        @JvmStatic
        @Throws(MsalClientException::class)
        fun from(result: IAuthenticationResult): TokenProviderResult {
            val tenantId = result.tenantId?.takeIf { it.isNotBlank() && it != MISSING_FROM_THE_TOKEN_RESPONSE }
            val account = result.account
            val profiles = listOf<IAccount>(account) +
                (account as? IMultiTenantAccount)?.tenantProfiles?.values.orEmpty()
            val objectId = profiles.mapNotNull { profile ->
                val claims = profile.claims
                val id = when {
                    claims == null && profile === account && tenantId?.equals(account.tenantId, true) == true -> account.id
                    claims != null && tenantId?.equals(claims["tid"] as? String, true) == true -> claims["oid"] as? String
                    else -> null
                }
                id?.takeIf { it.isNotBlank() && it != MISSING_FROM_THE_TOKEN_RESPONSE }
            }.distinct().singleOrNull()
            if (tenantId == null || objectId == null) {
                throw MsalClientException(MsalClientException.UNKNOWN_ERROR,
                    "The authentication result does not identify its authenticated account.")
            }
            return TokenProviderResult(result.accessToken, result.expiresOn, result.scope.toList(),
                tenantId, objectId, result.authenticationScheme, (result as? AuthenticationResult)?.accessTokenEnvironment)
        }
    }
}
