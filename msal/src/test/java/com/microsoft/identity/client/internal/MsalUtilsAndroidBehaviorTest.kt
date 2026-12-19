// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.client.internal

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import com.microsoft.identity.client.BrowserTabActivity
import com.microsoft.identity.client.CurrentTaskBrowserTabActivity
import com.microsoft.identity.common.java.configuration.LibraryConfiguration
import com.microsoft.identity.common.java.exception.ClientException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner

/** Covers Android package visibility, redirect-handler ownership, and main-thread admission. */
@RunWith(RobolectricTestRunner::class)
class MsalUtilsAndroidBehaviorTest {
    private val context = Mockito.mock(Context::class.java)
    private val packageManager = Mockito.mock(PackageManager::class.java)

    private fun configurePackageManager() {
        Mockito.`when`(context.packageManager).thenReturn(packageManager)
    }

    @Test
    fun customTabsDiscovery_skipsNullAndNonChromeServices() {
        configurePackageManager()
        val unrelated = ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply { packageName = "other.browser" }
        }
        val chrome = ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply { packageName = "com.android.chrome" }
        }
        Mockito.`when`(packageManager.queryIntentServices(Mockito.any(Intent::class.java), Mockito.eq(0)))
            .thenReturn(listOf(ResolveInfo(), unrelated, chrome))

        assertEquals("com.android.chrome", MsalUtils.getChromePackageWithCustomTabSupport(context))

        Mockito.`when`(packageManager.queryIntentServices(Mockito.any(Intent::class.java), Mockito.eq(0)))
            .thenReturn(listOf(unrelated))
        assertNull(MsalUtils.getChromePackageWithCustomTabSupport(context))
    }

    @Test
    fun customTabsDiscovery_absentPackageManagerOrServicesReturnsNull() {
        assertNull(MsalUtils.getChromePackageWithCustomTabSupport(context))
        configurePackageManager()
        assertNull(MsalUtils.getChromePackageWithCustomTabSupport(context))
        Mockito.`when`(packageManager.queryIntentServices(Mockito.any(Intent::class.java), Mockito.eq(0)))
            .thenReturn(emptyList())
        assertNull(MsalUtils.getChromePackageWithCustomTabSupport(context))
    }

    @Test
    fun chromeDiscovery_requiresEnabledApplicationNotJustInstalledPackage() {
        configurePackageManager()
        val info = PackageInfo()
        Mockito.`when`(packageManager.getPackageInfo("com.android.chrome", PackageManager.GET_ACTIVITIES))
            .thenReturn(info)
        assertNull(MsalUtils.getChromePackage(context))

        val applicationInfo = ApplicationInfo().apply { enabled = false }
        info.applicationInfo = applicationInfo
        assertNull(MsalUtils.getChromePackage(context))

        applicationInfo.enabled = true
        assertEquals("com.android.chrome", MsalUtils.getChromePackage(context))

        Mockito.`when`(packageManager.getPackageInfo("com.android.chrome", PackageManager.GET_ACTIVITIES))
            .thenThrow(PackageManager.NameNotFoundException("not installed"))
        assertNull(MsalUtils.getChromePackage(context))
    }

    @Test
    fun redirectHandler_requiresExclusiveOwnershipOfBrowsableRedirect() {
        configurePackageManager()
        val own = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { name = BrowserTabActivity::class.java.name }
        }
        val other = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply { name = "other.app.RedirectActivity" }
        }
        val configuration = LibraryConfiguration.builder().authorizationInCurrentTask(false).build()
        Mockito.mockStatic(LibraryConfiguration::class.java).use { library ->
            library.`when`<LibraryConfiguration> { LibraryConfiguration.getInstance() }
                .thenReturn(configuration)
            Mockito.`when`(packageManager.queryIntentActivities(
                Mockito.any(Intent::class.java), Mockito.eq(PackageManager.GET_RESOLVED_FILTER)
            )).thenReturn(listOf(own))

            assertTrue(MsalUtils.hasCustomTabRedirectActivity(context, "msauth://example.app/callback"))
            val intent = ArgumentCaptor.forClass(Intent::class.java)
            Mockito.verify(packageManager).queryIntentActivities(
                intent.capture(), Mockito.eq(PackageManager.GET_RESOLVED_FILTER)
            )
            assertEquals(Intent.ACTION_VIEW, intent.value.action)
            assertTrue(intent.value.hasCategory(Intent.CATEGORY_DEFAULT))
            assertTrue(intent.value.hasCategory(Intent.CATEGORY_BROWSABLE))
            assertEquals("msauth://example.app/callback", intent.value.dataString)

            Mockito.`when`(packageManager.queryIntentActivities(
                Mockito.any(Intent::class.java), Mockito.eq(PackageManager.GET_RESOLVED_FILTER)
            )).thenReturn(listOf(own, other))
            assertFalse(MsalUtils.hasCustomTabRedirectActivity(context, "msauth://example.app/callback"))
        }
    }

    @Test
    fun redirectHandler_currentTaskModeRequiresCurrentTaskActivity() {
        configurePackageManager()
        val configuration = LibraryConfiguration.builder().authorizationInCurrentTask(true).build()
        Mockito.mockStatic(LibraryConfiguration::class.java).use { library ->
            library.`when`<LibraryConfiguration> { LibraryConfiguration.getInstance() }
                .thenReturn(configuration)
            val own = ResolveInfo().apply {
                activityInfo = ActivityInfo().apply { name = CurrentTaskBrowserTabActivity::class.java.name }
            }
            Mockito.`when`(packageManager.queryIntentActivities(
                Mockito.any(Intent::class.java), Mockito.eq(PackageManager.GET_RESOLVED_FILTER)
            )).thenReturn(listOf(own))
            assertTrue(MsalUtils.hasCustomTabRedirectActivity(context, "msauth://example.app/callback"))
            Mockito.`when`(packageManager.queryIntentActivities(
                Mockito.any(Intent::class.java), Mockito.eq(PackageManager.GET_RESOLVED_FILTER)
            )).thenReturn(emptyList())
            assertFalse(MsalUtils.hasCustomTabRedirectActivity(context, "msauth://example.app/callback"))
        }
    }

    @Test
    fun redirectHandler_withoutPackageManagerFailsClosed() {
        assertFalse(MsalUtils.hasCustomTabRedirectActivity(context, "msauth://example.app/callback"))
    }

    @Test
    fun applicationInfo_returnsMetadataOrActionableMissingPackageError() {
        configurePackageManager()
        Mockito.`when`(context.packageName).thenReturn("example.app")
        val info = ApplicationInfo()
        Mockito.`when`(packageManager.getApplicationInfo("example.app", PackageManager.GET_META_DATA))
            .thenReturn(info)
        assertSame(info, MsalUtils.getApplicationInfo(context))
        Mockito.`when`(packageManager.getApplicationInfo("example.app", PackageManager.GET_META_DATA))
            .thenThrow(PackageManager.NameNotFoundException("not installed"))

        try {
            MsalUtils.getApplicationInfo(context)
            fail("Missing caller metadata must fail")
        } catch (exception: IllegalStateException) {
            assertTrue(exception.message.orEmpty().contains("Unable to find the package info"))
        }
    }

    @Test
    fun mainThreadAdmission_preservesMethodNameOrOriginalException() {
        try {
            MsalUtils.throwOnMainThread("getAccounts")
            fail("Synchronous account loading must reject the main thread")
        } catch (exception: IllegalStateException) {
            assertTrue(exception.message.orEmpty().contains("getAccounts"))
        }
        val cause = ClientException("test_error", "test failure")
        try {
            MsalUtils.throwOnMainThread(cause)
            fail("The original error must be preserved")
        } catch (exception: IllegalStateException) {
            assertSame(cause, exception.cause)
        }
    }
}
