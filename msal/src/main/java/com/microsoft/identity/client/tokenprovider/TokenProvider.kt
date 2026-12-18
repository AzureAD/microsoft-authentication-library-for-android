// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.client.tokenprovider

import com.microsoft.identity.nativeauth.mfa.ExperimentalMfaApi

/**
 * Host-supplied delegated token acquisition, independent of the consuming feature.
 *
 * Sharing a provider does not make tokens interchangeable: honor each request's authority,
 * account, scopes and claims in both silent and interactive acquisition. Fail explicitly when
 * requirements cannot be satisfied; never discard claims or substitute an account. Marshal UI work
 * to the main thread and do not present UI when [TokenProviderParameters.allowsInteraction] is false.
 * Browser-based MSAL can satisfy MFA deletion by passing the requested claims with
 * `AcquireTokenSilentParameters` and `AcquireTokenParameters`, then mapping the result with
 * [TokenProviderResult.from]. Native authentication cannot currently target the requested
 * authority or step up to the required claims, so a native provider must fail rather than sign out.
 *
 * The host owns authentication fallback and provider error types. Consuming features propagate
 * provider-thrown errors unchanged without wrapping, classifying or logging them, including explicit
 * sign-in cancellation. Coroutine cancellation also propagates unchanged. Validation of a
 * successfully returned result is instead owned by the consuming SDK feature.
 *
 * Warning: This API is experimental. It may be changed in the future without notice.
 * Do not use in production applications.
 */
@ExperimentalMfaApi
interface TokenProvider {
    /**
     * Acquires a token satisfying [parameters] and returns actual authenticated-account metadata.
     * Never log the request or result. Throw instead of returning a partial or fabricated result.
     */
    suspend fun getAccessToken(parameters: TokenProviderParameters): TokenProviderResult

    /** Factories for host implementations that do not use Kotlin coroutines. */
    companion object {
        /**
         * Adapts a Java callback provider without acquiring a token until requested.
         * Cancellation is forwarded even if it occurs before the provider returns its handle.
         * Provider failures retain identity; late or duplicate completions are ignored.
         */
        @JvmStatic
        fun from(provider: CallbackTokenProvider): TokenProvider = adaptTokenProvider(provider)
    }
}
