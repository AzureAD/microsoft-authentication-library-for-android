// Copyright (c) Microsoft Corporation.
// All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.client

import android.Manifest
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.util.Base64
import com.google.gson.JsonParser
import com.microsoft.identity.client.exception.MsalClientException
import com.microsoft.identity.common.internal.broker.PackageHelper
import com.microsoft.identity.common.java.authorities.AzureActiveDirectoryAuthority
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import java.security.MessageDigest

/** Covers developer configuration failures without initializing a token cache or network flow. */
@RunWith(RobolectricTestRunner::class)
class ConfigurationValidationBehaviorTest {
    @Test
    fun validate_webViewDoesNotRequireBrowserSafeList() {
        val config = configuration()

        config.validateConfiguration()

        assertTrue(config.defaultAuthority is AzureActiveDirectoryAuthority)
        assertEquals("msauth://example.app/hash%3D", config.redirectUri)
    }

    @Test
    fun validate_rejectsRedirectWithoutScheme() {
        assertInvalid(configuration("""{"redirect_uri":"example.app/callback"}"""), "redirect_uri")
    }

    @Test
    fun validate_rejectsRedirectWithoutAuthority() {
        assertInvalid(configuration("""{"redirect_uri":"msauth:/callback"}"""), "redirect_uri")
    }

    @Test
    fun validate_rejectsLiteralNullRedirect() {
        assertInvalid(configuration("""{"redirect_uri":"null"}"""), "redirect_uri")
    }

    @Test
    fun validate_rejectsMissingClientIdAfterAcceptingValidRedirect() {
        assertInvalid(configuration("""{"client_id":null}"""), "client_id cannot be null")
    }

    @Test
    fun validate_multipleAuthoritiesRequireOneDefault() {
        val config = configuration("""{"authorities":[
            {"type":"AAD","audience":{"type":"AzureADMultipleOrgs"}},
            {"type":"AAD","audience":{"type":"PersonalMicrosoftAccount"}}
        ]}""")

        assertInvalid(config, "must be marked as default")
    }

    @Test
    fun validate_multipleDefaultAuthoritiesAreRejected() {
        val config = configuration("""{"authorities":[
            {"type":"AAD","default":true,"audience":{"type":"AzureADMultipleOrgs"}},
            {"type":"AAD","default":true,"audience":{"type":"PersonalMicrosoftAccount"}}
        ]}""")

        assertInvalid(config, "More than one authority")
    }

    @Test
    fun validate_singleDefaultAmongSeveralAuthoritiesIsAccepted() {
        val config = configuration("""{"authorities":[
            {"type":"AAD","audience":{"type":"AzureADMultipleOrgs"}},
            {"type":"AAD","default":true,"audience":{"type":"PersonalMicrosoftAccount"}}
        ]}""")

        config.validateConfiguration()

        assertSame(config.authorities[1], config.defaultAuthority)
    }

    @Test
    fun validate_browserRequiresNonEmptySafeList() {
        assertInvalid(configuration(
            """{"authorization_user_agent":"BROWSER","browser_safelist":[]}"""
        ), "Null browser safe list")
    }

    @Test
    fun validate_defaultAuthorizationAgentAlsoRequiresSafeList() {
        assertInvalid(configuration(
            """{"authorization_user_agent":"DEFAULT"}"""
        ), "Null browser safe list")
    }

    @Test
    fun validate_browserWithTrustedBrowserIsAccepted() {
        val config = configuration("""{
            "authorization_user_agent":"BROWSER",
            "browser_safelist":[{
                "browser_package_name":"com.android.chrome",
                "browser_signature_hashes":["test-signature"]
            }]
        }""")

        config.validateConfiguration()

        assertEquals("com.android.chrome", config.browserSafeList.single().packageName)
    }

    @Test
    fun validate_unknownAuthorityAndUnknownAadAudienceHaveActionableErrors() {
        assertInvalid(configuration("""{"authorities":[{"type":"UNSUPPORTED"}]}"""),
            "Unrecognized authority type")
        assertInvalid(configuration("""{"authorities":[
            {"type":"AAD","audience":{"type":"UNSUPPORTED"}}
        ]}"""), "Unrecognized audience type")
    }

    @Test
    fun validate_nullTaskAffinityHandlingRequiresReorderTasksPermission() {
        val config = configuration("""{"handle_null_taskaffinity":true}""")
        val context = Mockito.mock(Context::class.java)
        val packageManager = Mockito.mock(PackageManager::class.java)
        Mockito.`when`(context.packageName).thenReturn("example.app")
        Mockito.`when`(context.packageManager).thenReturn(packageManager)
        Mockito.`when`(packageManager.checkPermission(
            Manifest.permission.REORDER_TASKS, "example.app"
        )).thenReturn(PackageManager.PERMISSION_DENIED)
        config.appContext = context

        try {
            config.validateConfiguration()
            fail("Task-affinity handling must require the manifest permission")
        } catch (exception: IllegalStateException) {
            assertTrue(exception.message.orEmpty().contains("REORDER_TASKS"))
        }

        Mockito.`when`(packageManager.checkPermission(
            Manifest.permission.REORDER_TASKS, "example.app"
        )).thenReturn(PackageManager.PERMISSION_GRANTED)
        config.validateConfiguration()
        assertTrue(config.isHandleNullTaskAffinityEnabled)
    }

    @Test
    fun brokerValidation_legacyRedirectDisablesBrokerWithoutSignatureLookup() {
        val config = configuration("""{
            "redirect_uri":"msalclient://auth",
            "broker_redirect_uri_registered":true
        }""")
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.packageName).thenReturn("example.app")
        config.appContext = context

        config.checkIntentFilterAddedToAppManifestForBrokerFlow()

        assertFalse(config.useBroker)
        Mockito.verify(context, Mockito.never()).packageManager
    }

    @Test
    fun brokerValidation_matchingPackageSignatureKeepsBrokerEnabled() {
        val signature = Signature(byteArrayOf(1, 2, 3, 4))
        val expected = signatureRedirect(signature)
        val config = brokerConfiguration(expected)
        val info = PackageInfo()
        Mockito.mockStatic(PackageHelper::class.java).use { packages ->
            packages.`when`<PackageInfo> {
                PackageHelper.getPackageInfo(Mockito.any(), Mockito.eq("example.app"))
            }.thenReturn(info)
            packages.`when`<Array<Signature>> { PackageHelper.getSignatures(info) }
                .thenReturn(arrayOf(signature))

            config.checkIntentFilterAddedToAppManifestForBrokerFlow()

            assertTrue(config.useBroker)
            assertEquals(expected, config.redirectUri)
        }
    }

    @Test
    fun brokerValidation_wrongSignatureExplainsExpectedAndConfiguredRedirect() {
        val signature = Signature(byteArrayOf(1, 2, 3, 4))
        val expected = signatureRedirect(signature)
        val configured = "msauth://example.app/wrong-signature"
        val config = brokerConfiguration(configured)
        val info = PackageInfo()
        Mockito.mockStatic(PackageHelper::class.java).use { packages ->
            packages.`when`<PackageInfo> {
                PackageHelper.getPackageInfo(Mockito.any(), Mockito.eq("example.app"))
            }.thenReturn(info)
            packages.`when`<Array<Signature>> { PackageHelper.getSignatures(info) }
                .thenReturn(arrayOf(signature))
            try {
                config.checkIntentFilterAddedToAppManifestForBrokerFlow()
                fail("A broker redirect signed for another app must be rejected")
            } catch (exception: MsalClientException) {
                assertEquals(MsalClientException.REDIRECT_URI_VALIDATION_ERROR, exception.errorCode)
                assertTrue(exception.message.orEmpty().contains(expected))
                assertTrue(exception.message.orEmpty().contains(configured))
            }
        }
    }

    @Test
    fun brokerValidation_packageLookupFailureRetainsOriginalCause() {
        val config = brokerConfiguration("msauth://example.app/signature")
        val cause = PackageManager.NameNotFoundException("synthetic package failure")
        Mockito.mockStatic(PackageHelper::class.java).use { packages ->
            packages.`when`<PackageInfo> {
                PackageHelper.getPackageInfo(Mockito.any(), Mockito.eq("example.app"))
            }.thenThrow(cause)
            try {
                config.checkIntentFilterAddedToAppManifestForBrokerFlow()
                fail("Unavailable signing metadata must reject broker initialization")
            } catch (exception: MsalClientException) {
                assertEquals(MsalClientException.UNKNOWN_ERROR, exception.errorCode)
                assertSame(cause, exception.cause)
            }
        }
    }

    private fun brokerConfiguration(redirect: String): PublicClientApplicationConfiguration {
        val config = configuration("""{"broker_redirect_uri_registered":true}""")
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.packageName).thenReturn("example.app")
        Mockito.`when`(context.packageManager).thenReturn(Mockito.mock(PackageManager::class.java))
        config.appContext = context
        config.redirectUri = redirect
        return config
    }

    private fun signatureRedirect(signature: Signature): String {
        val digest = MessageDigest.getInstance("SHA").digest(signature.toByteArray())
        return Uri.Builder().scheme("msauth").authority("example.app")
            .appendPath(Base64.encodeToString(digest, Base64.NO_WRAP)).build().toString()
    }

    private fun configuration(overrides: String = "{}"): PublicClientApplicationConfiguration {
        val json = JsonParser.parseString("""{
            "client_id":"test-client",
            "redirect_uri":"msauth://example.app/hash%3D",
            "authorization_user_agent":"WEBVIEW",
            "authorities":[
                {"type":"AAD","audience":{"type":"AzureADandPersonalMicrosoftAccount"}}
            ]
        }""").asJsonObject
        JsonParser.parseString(overrides).asJsonObject.entrySet().forEach { (name, value) ->
            json.add(name, value)
        }
        return ClassicMsalTestData.loadConfiguration(json.toString())
    }

    private fun assertInvalid(config: PublicClientApplicationConfiguration, message: String) {
        try {
            config.validateConfiguration()
            fail("Expected invalid configuration: $message")
        } catch (exception: IllegalArgumentException) {
            assertTrue(exception.message.orEmpty(), exception.message.orEmpty().contains(message))
        }
    }
}
