// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.client.tokenprovider

import com.microsoft.identity.client.AuthenticationResult
import com.microsoft.identity.client.IAuthenticationResult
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
         * Maps an MSAL result to the account record its token was issued for: the tenant profile of
         * a home or guest account, with or without an ID token.
         * @throws MsalClientException If the result is not an MSAL [AuthenticationResult] or its
         * record lacks a tenant or object ID.
         */
        @JvmStatic
        @Throws(MsalClientException::class)
        fun from(result: IAuthenticationResult): TokenProviderResult {
            val authorized = result as? AuthenticationResult
            val tenantId = authorized?.tenantId?.takeIf(::isKnown)
            val objectId = authorized?.localAccountId?.takeIf(::isKnown)
            if (authorized == null || tenantId == null || objectId == null) {
                throw MsalClientException(MsalClientException.UNKNOWN_ERROR,
                    "The authentication result does not identify its authenticated account.")
            }
            return TokenProviderResult(authorized.accessToken, authorized.expiresOn, authorized.scope.toList(),
                tenantId, objectId, authorized.authenticationScheme, authorized.accessTokenEnvironment)
        }

        private fun isKnown(value: String) = value.isNotBlank() && value != MISSING_FROM_THE_TOKEN_RESPONSE
    }
}
