// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.client

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Bundle
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsServiceConnection
import com.microsoft.identity.client.exception.MsalClientException
import com.microsoft.identity.common.java.exception.ErrorStrings
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner

/** Covers browser fallback, successful service binding, disconnect, and interrupted binding. */
@RunWith(RobolectricTestRunner::class)
class MsalChromeCustomTabManagerBehaviorTest {
    private val context = Mockito.mock(Context::class.java)
    private val packageManager = Mockito.mock(PackageManager::class.java)
    private val activity = Mockito.mock(Activity::class.java)

    private fun manager(customTabs: Boolean = true, chromeInstalled: Boolean = true):
        MsalChromeCustomTabManager {
        Mockito.`when`(activity.applicationContext).thenReturn(context)
        Mockito.`when`(context.packageManager).thenReturn(packageManager)
        val service = ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply { packageName = "com.android.chrome" }
        }
        Mockito.`when`(packageManager.queryIntentServices(Mockito.any(Intent::class.java), Mockito.eq(0)))
            .thenReturn(if (customTabs) listOf(service) else emptyList())
        if (chromeInstalled) {
            Mockito.`when`(packageManager.getPackageInfo("com.android.chrome", PackageManager.GET_ACTIVITIES))
                .thenReturn(PackageInfo().apply {
                    applicationInfo = ApplicationInfo().apply { enabled = true }
                })
        } else {
            Mockito.`when`(packageManager.getPackageInfo("com.android.chrome", PackageManager.GET_ACTIVITIES))
                .thenThrow(PackageManager.NameNotFoundException("not installed"))
        }
        return MsalChromeCustomTabManager(activity)
    }

    @Test
    fun launch_withoutCustomTabSupportUsesBrowsableChromeIntent() {
        val manager = manager(customTabs = false)
        manager.verifyChromeTabOrBrowser()
        manager.bindCustomTabsService()

        manager.launchChromeTabOrBrowserForUrl("https://example.com/authorize?state=123")
        manager.unbindCustomTabsService()

        val intent = ArgumentCaptor.forClass(Intent::class.java)
        Mockito.verify(activity).startActivity(intent.capture())
        assertEquals(Intent.ACTION_VIEW, intent.value.action)
        assertEquals("com.android.chrome", intent.value.`package`)
        assertEquals("https://example.com/authorize?state=123", intent.value.dataString)
        assertTrue(intent.value.hasCategory(Intent.CATEGORY_BROWSABLE))
        Mockito.verify(activity, Mockito.never()).unbindService(Mockito.any())
    }

    @Test
    fun verify_serviceAdvertisedButChromeMissingReturnsSpecificClientError() {
        val manager = manager(chromeInstalled = false)

        try {
            manager.verifyChromeTabOrBrowser()
            fail("An advertised service is insufficient when Chrome is not installed")
        } catch (exception: MsalClientException) {
            assertEquals(ErrorStrings.CHROME_NOT_INSTALLED, exception.errorCode)
        }
    }

    @Test
    fun bind_connectedServiceWarmsBrowserLaunchesCustomTabAndUnbindsOnce() {
        val manager = manager()
        manager.verifyChromeTabOrBrowser()
        val client = Mockito.mock(CustomTabsClient::class.java)
        Mockito.mockStatic(CustomTabsClient::class.java).use { tabs ->
            tabs.`when`<Boolean> {
                CustomTabsClient.bindCustomTabsService(
                    Mockito.eq(activity), Mockito.eq("com.android.chrome"), Mockito.any()
                )
            }.thenAnswer {
                it.getArgument<CustomTabsServiceConnection>(2).onCustomTabsServiceConnected(
                    ComponentName("com.android.chrome", "TabsService"), client
                )
                true
            }

            manager.bindCustomTabsService()
            manager.launchChromeTabOrBrowserForUrl("https://example.com/authorize")
            manager.unbindCustomTabsService()
            manager.unbindCustomTabsService()
        }

        Mockito.verify(client).warmup(0L)
        Mockito.verify(client).newSession(null)
        val intent = ArgumentCaptor.forClass(Intent::class.java)
        Mockito.verify(activity).startActivity(intent.capture(), Mockito.any<Bundle>())
        assertEquals("com.android.chrome", intent.value.`package`)
        assertEquals("https://example.com/authorize", intent.value.dataString)
        assertEquals(1, intent.value.getIntExtra("android.support.customtabs.extra.TITLE_VISIBILITY", -1))
        Mockito.verify(activity, Mockito.times(1)).unbindService(Mockito.any())
    }

    @Test
    fun disconnect_clearsBoundStateAndPreventsDuplicateUnbind() {
        val manager = manager()
        val client = Mockito.mock(CustomTabsClient::class.java)
        lateinit var connection: CustomTabsServiceConnection
        Mockito.mockStatic(CustomTabsClient::class.java).use { tabs ->
            tabs.`when`<Boolean> {
                CustomTabsClient.bindCustomTabsService(
                    Mockito.eq(activity), Mockito.eq("com.android.chrome"), Mockito.any()
                )
            }.thenAnswer {
                connection = it.getArgument(2)
                connection.onCustomTabsServiceConnected(
                    ComponentName("com.android.chrome", "TabsService"), client
                )
                true
            }
            manager.bindCustomTabsService()
            connection.onServiceDisconnected(ComponentName("com.android.chrome", "TabsService"))
            manager.unbindCustomTabsService()
        }

        Mockito.verify(client).warmup(0L)
        Mockito.verify(activity, Mockito.never()).unbindService(Mockito.any())
    }

    @Test
    fun bind_interruptedConnectionStillCreatesLaunchableCustomTabWithoutWarmup() {
        val manager = manager()
        Mockito.mockStatic(CustomTabsClient::class.java).use {
            try {
                Thread.currentThread().interrupt()
                manager.bindCustomTabsService()
            } finally {
                Thread.interrupted()
            }
            manager.launchChromeTabOrBrowserForUrl("https://example.com/interrupted")
            manager.unbindCustomTabsService()
        }

        val intent = ArgumentCaptor.forClass(Intent::class.java)
        Mockito.verify(activity).startActivity(intent.capture(), Mockito.any<Bundle>())
        assertEquals("https://example.com/interrupted", intent.value.dataString)
        Mockito.verify(activity, Mockito.never()).unbindService(Mockito.any())
    }
}
