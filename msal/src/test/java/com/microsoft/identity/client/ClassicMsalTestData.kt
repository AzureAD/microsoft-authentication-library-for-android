// Copyright (c) Microsoft Corporation.
// All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.client

import android.content.Context
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import com.microsoft.identity.common.java.cache.CacheRecord
import com.microsoft.identity.common.java.cache.MsalOAuth2TokenCache
import com.microsoft.identity.common.java.dto.AccessTokenRecord
import com.microsoft.identity.common.java.dto.AccountRecord
import com.microsoft.identity.common.java.dto.IdTokenRecord
import com.microsoft.identity.common.java.providers.oauth2.IDToken
import org.mockito.Mockito
import java.util.Base64

internal object ClassicMsalTestData {
    const val HOME_ID = "home-user.home-tenant"
    const val ENVIRONMENT = "login.microsoftonline.com"

    fun encode(value: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))

    fun rawToken(vararg claims: Pair<String, String>): String =
        "${encode("""{"alg":"none"}""")}.${encode(Gson().toJson(mapOf(*claims)))}."

    fun token(vararg claims: Pair<String, String>): IDToken = IDToken(rawToken(*claims))

    fun clientInfo(uid: String = "home-user", utid: String = "home-tenant"): String =
        encode(Gson().toJson(mapOf("uid" to uid, "utid" to utid)))

    fun record(
        homeId: String = HOME_ID,
        localId: String? = "home-user",
        realm: String = "home-tenant",
        rawIdToken: String? = rawToken(
            "oid" to (localId ?: "unknown"),
            "tid" to realm,
            "preferred_username" to "test@example.com",
            "iss" to "https://$ENVIRONMENT/$realm/v2.0"
        ),
        rawV1IdToken: String? = null,
        clientInfo: String? = null,
        accessToken: AccessTokenRecord? = null
    ): CacheRecord {
        val account = AccountRecord().apply {
            homeAccountId = homeId
            localAccountId = localId
            this.realm = realm
            environment = ENVIRONMENT
            this.clientInfo = clientInfo
        }
        return CacheRecord.builder()
            .account(account)
            .idToken(rawIdToken?.let { value -> IdTokenRecord().apply { secret = value } })
            .v1IdToken(rawV1IdToken?.let { value -> IdTokenRecord().apply { secret = value } })
            .accessToken(accessToken)
            .build()
    }

    fun loadConfiguration(json: String): PublicClientApplicationConfiguration {
        val context = Mockito.mock(Context::class.java)
        val resources = Mockito.mock(Resources::class.java)
        Mockito.`when`(context.resources).thenReturn(resources)
        Mockito.`when`(resources.openRawResource(CONFIG_RESOURCE)).thenReturn(
            json.byteInputStream(Charsets.UTF_8)
        )
        return PublicClientApplicationConfigurationFactory.loadConfiguration(context, CONFIG_RESOURCE)
    }

    fun application(): PublicClientApplication {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val configuration = PublicClientApplicationConfigurationFactory.loadConfiguration(
            context, com.microsoft.identity.msal.R.raw.msal_default_config
        ).apply {
            appContext = context
            clientId = "test-client"
            redirectUri = "msauth://example.app/callback"
            setOAuth2TokenCache(Mockito.mock(MsalOAuth2TokenCache::class.java))
        }
        return Mockito.mock(PublicClientApplication::class.java, Mockito.CALLS_REAL_METHODS).apply {
            mPublicClientConfiguration = configuration
        }
    }

    const val CONFIG_RESOURCE = 12345
}
