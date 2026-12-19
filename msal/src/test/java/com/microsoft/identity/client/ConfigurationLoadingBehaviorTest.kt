// Copyright (c) Microsoft Corporation.
// All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.client

import android.content.Context
import android.content.res.Resources
import com.microsoft.identity.client.configuration.AccountMode
import com.microsoft.identity.common.java.authorities.AzureActiveDirectoryAuthority
import com.microsoft.identity.msal.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/** Exercises configuration deserialization, stream ownership, and nontrivial overlay semantics. */
@RunWith(RobolectricTestRunner::class)
class ConfigurationLoadingBehaviorTest {
    @Test
    fun load_parsesAuthorityAndCaseInsensitiveLoggingConfiguration() {
        val config = ClassicMsalTestData.loadConfiguration("""{
            "client_id":"test-client",
            "redirect_uri":"msauth://example.app/hash%3D",
            "authorization_user_agent":"WEBVIEW",
            "account_mode":"SINGLE",
            "logging":{"log_level":"warning","pii_enabled":false,"logcat_enabled":true},
            "authorities":[{
                "type":"AAD",
                "authority_url":"https://login.microsoftonline.com/organizations"
            }]
        }""")

        config.validateConfiguration()

        assertEquals(AccountMode.SINGLE, config.accountMode)
        assertTrue(config.defaultAuthority is AzureActiveDirectoryAuthority)
        assertEquals("https://login.microsoftonline.com/organizations",
            config.defaultAuthority.authorityURL.toString())
        assertEquals(Logger.LogLevel.WARNING, config.loggerConfiguration.logLevel)
        assertFalse(config.loggerConfiguration.isPiiEnabled)
        assertTrue(config.loggerConfiguration.isLogcatEnabled)
    }

    @Test
    fun load_invalidLoggingLevelIsWrappedAsConfigurationError() {
        try {
            ClassicMsalTestData.loadConfiguration("""{"logging":{"log_level":"not-a-level"}}""")
            fail("Invalid logging levels must not silently use a default")
        } catch (exception: IllegalArgumentException) {
            assertEquals("Error while processing configuration", exception.message)
            assertNotNull(exception.cause)
        }
    }

    @Test
    fun load_malformedJsonStillClosesResourceStream() {
        val stream = Mockito.spy(ByteArrayInputStream("{".toByteArray(Charsets.UTF_8)))

        try {
            loadStream(stream)
            fail("Malformed configuration must not be accepted")
        } catch (exception: IllegalArgumentException) {
            assertEquals("Error while processing configuration", exception.message)
            assertNotNull(exception.cause)
        }

        Mockito.verify(stream).close()
    }

    @Test
    fun load_developerResourceIoFailurePreservesCauseAndClosesStream() {
        val stream = Mockito.mock(InputStream::class.java)
        val cause = IOException("synthetic read failure")
        Mockito.`when`(stream.available()).thenThrow(cause)

        try {
            loadStream(stream)
            fail("Unreadable developer configuration must fail")
        } catch (exception: IllegalArgumentException) {
            assertEquals("Unable to open provided configuration file.", exception.message)
            assertSame(cause, exception.cause)
        }

        Mockito.verify(stream).close()
    }

    @Test
    fun load_defaultResourceIoFailureIsAnIllegalStateError() {
        val stream = Mockito.mock(InputStream::class.java)
        val cause = IOException("synthetic default read failure")
        Mockito.`when`(stream.available()).thenThrow(cause)

        try {
            loadStream(stream, R.raw.msal_default_config)
            fail("Unreadable library defaults must fail")
        } catch (exception: IllegalStateException) {
            assertEquals("Unable to open default configuration file.", exception.message)
            assertSame(cause, exception.cause)
        }

        Mockito.verify(stream).close()
    }

    @Test
    fun load_closeFailureDoesNotDiscardSuccessfullyReadDeveloperConfiguration() {
        val stream = Mockito.spy(ByteArrayInputStream(
            """{"client_id":"successfully-read"}""".toByteArray(Charsets.UTF_8)
        ))
        Mockito.doThrow(IOException("synthetic close failure")).`when`(stream).close()

        val config = loadStream(stream)

        assertEquals("successfully-read", config.clientId)
        Mockito.verify(stream).close()
    }

    @Test
    fun merge_appendsTrustedBrowsersAndDoesNotResetSingleAccountModeToDefaultMultiple() {
        val base = ClassicMsalTestData.loadConfiguration("""{
            "account_mode":"SINGLE",
            "browser_safelist":[{
                "browser_package_name":"base.browser",
                "browser_signature_hashes":["base-signature"]
            }]
        }""")
        val overlay = ClassicMsalTestData.loadConfiguration("""{
            "account_mode":"MULTIPLE",
            "browser_safelist":[{
                "browser_package_name":"additional.browser",
                "browser_signature_hashes":["additional-signature"]
            }]
        }""")

        base.mergeConfiguration(overlay)

        assertEquals(AccountMode.SINGLE, base.accountMode)
        assertEquals(listOf("base.browser", "additional.browser"),
            base.browserSafeList.map { it.packageName })
        assertEquals(setOf("base-signature"), base.browserSafeList[0].signatureHashes)
        assertEquals(setOf("additional-signature"), base.browserSafeList[1].signatureHashes)
        assertEquals(1, overlay.browserSafeList.size)
    }

    @Test
    fun merge_explicitFalseFlagsOverrideTrueRatherThanBeingTreatedAsAbsent() {
        val base = ClassicMsalTestData.loadConfiguration("""{
            "broker_redirect_uri_registered":true,
            "multiple_clouds_supported":true,
            "web_view_zoom_enabled":true,
            "web_view_zoom_controls_enabled":true,
            "power_opt_check_for_network_req_enabled":true,
            "handle_null_taskaffinity":true,
            "authorization_in_current_task":true,
            "webauthn_capable":true
        }""")
        val overlay = ClassicMsalTestData.loadConfiguration("""{
            "broker_redirect_uri_registered":false,
            "multiple_clouds_supported":false,
            "web_view_zoom_enabled":false,
            "web_view_zoom_controls_enabled":false,
            "power_opt_check_for_network_req_enabled":false,
            "handle_null_taskaffinity":false,
            "authorization_in_current_task":false,
            "webauthn_capable":false
        }""")

        base.mergeConfiguration(overlay)

        assertFalse(base.useBroker)
        assertFalse(base.multipleCloudsSupported)
        assertFalse(base.isWebViewZoomEnabled)
        assertFalse(base.isWebViewZoomControlsEnabled)
        assertFalse(base.isPowerOptCheckForEnabled)
        assertFalse(base.isHandleNullTaskAffinityEnabled)
        assertFalse(base.authorizationInCurrentTask())
        assertFalse(base.isWebauthnCapable)
    }

    private fun loadStream(
        stream: InputStream,
        resourceId: Int = ClassicMsalTestData.CONFIG_RESOURCE
    ): PublicClientApplicationConfiguration {
        val context = Mockito.mock(Context::class.java)
        val resources = Mockito.mock(Resources::class.java)
        Mockito.`when`(context.resources).thenReturn(resources)
        Mockito.`when`(resources.openRawResource(resourceId)).thenReturn(stream)
        return PublicClientApplicationConfigurationFactory.loadConfiguration(context, resourceId)
    }
}
