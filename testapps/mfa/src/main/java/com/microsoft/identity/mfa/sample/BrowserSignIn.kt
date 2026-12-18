// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
package com.microsoft.identity.mfa.sample

import android.app.Activity
import com.microsoft.identity.client.AcquireTokenParameters
import com.microsoft.identity.client.AuthenticationCallback
import com.microsoft.identity.client.IAuthenticationResult
import com.microsoft.identity.client.IMultiTenantAccount
import com.microsoft.identity.client.Prompt
import com.microsoft.identity.client.PublicClientApplication
import com.microsoft.identity.client.claims.ClaimsRequest
import com.microsoft.identity.client.exception.MsalException
import com.microsoft.identity.client.tokenprovider.TokenProviderParameters
import com.microsoft.identity.client.tokenprovider.TokenProviderResult
import com.microsoft.identity.nativeauth.mfa.MfaExpectedAccount
import java.lang.ref.WeakReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** A single interactive action. Never hold the Activity while waiting for a browser result. */
internal class BrowserSignIn(activity: Activity) {
    private val host = WeakReference(activity)
    private val context = activity.applicationContext

    suspend fun enrollment(): Enrollment {
        val result = acquire(null, null)
        val identity = TokenProviderResult.from(result)
        if (!identity.tenantId.equals(BuildConfig.TENANT_ID, true)) throw WrongAccount()
        val account = result.account
        val profile = if (account.tenantId.equals(identity.tenantId, true)) account else
            (account as? IMultiTenantAccount)?.tenantProfiles?.values?.singleOrNull {
                it.tenantId.equals(identity.tenantId, true)
            }
        val username = profile?.username?.takeIf { it.isNotBlank() } ?: throw WrongAccount()
        return Enrollment(BuildConfig.CUSTOMER_APP_ID,
            MfaExpectedAccount(identity.tenantId, identity.objectId, username))
    }

    val provider = DeleteProvider { request, claims ->
        try {
            TokenProviderResult.from(acquire(request, claims))
        } catch (error: CancellationException) {
            throw error
        } catch (error: AuthCancelled) {
            throw error
        } catch (_: Exception) {
            throw AuthFailed()
        }
    }

    private suspend fun acquire(request: TokenProviderParameters?, claims: ClaimsRequest?): IAuthenticationResult {
        check(BuildConfig.MSAL_CONFIGURED)
        val client = withContext(Dispatchers.IO) {
            PublicClientApplication.createMultipleAccountPublicClientApplication(context, R.raw.auth_config)
        }
        return withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine { continuation ->
                val activity = host.get()?.takeUnless { it.isDestroyed || it.isFinishing } ?: throw AuthCancelled()
                val builder = AcquireTokenParameters.Builder()
                    .startAuthorizationFromActivity(activity)
                    .withScopes(request?.scopes ?: listOf("https://graph.microsoft.com/User.Read"))
                    .withCallback(object : AuthenticationCallback {
                        override fun onSuccess(result: IAuthenticationResult) = continuation.resume(result)
                        override fun onCancel() = continuation.resumeWithException(AuthCancelled())
                        override fun onError(exception: MsalException) = continuation.resumeWithException(AuthFailed())
                    })
                if (request == null) {
                    builder.withPrompt(Prompt.SELECT_ACCOUNT)
                } else {
                    builder.fromAuthority(request.authorityUrl).withClaims(requireNotNull(claims))
                        .withCorrelationId(request.correlationId).withLoginHint(request.loginHint)
                        .withPrompt(Prompt.LOGIN)
                }
                client.acquireToken(builder.build())
            }
        }
    }
}
