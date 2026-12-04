// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.client

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import com.microsoft.identity.common.adal.internal.AuthenticationConstants.AuthorizationIntentAction.DESTROY_REDIRECT_RECEIVING_ACTIVITY_ACTION
import com.microsoft.identity.common.adal.internal.AuthenticationConstants.AuthorizationIntentAction.REDIRECT_RETURNED_ACTION
import com.microsoft.identity.common.internal.providers.oauth2.CurrentTaskBrowserAuthorizationFragment
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** Covers redirect delivery and the package-scoped handshake that removes the browser back stack. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CurrentTaskBrowserTabActivityBehaviorTest {
    @Test
    fun create_redirectRestoresAuthorizationActivityWithOriginalResponse() {
        val response = "msauth://example.app/callback?code=test-code&state=test-state"
        val controller = Robolectric.buildActivity(
            CurrentTaskBrowserTabActivity::class.java,
            Intent(Intent.ACTION_VIEW, Uri.parse(response))
        ).create()
        try {
            val started = Shadows.shadowOf(controller.get()).nextStartedActivityForResult
            assertNotNull(started)
            assertEquals(2, started.requestCode)
            assertEquals(REDIRECT_RETURNED_ACTION, started.intent.action)
            assertEquals(response, started.intent.getStringExtra("RESPONSE_URI"))
            assertEquals(
                "com.microsoft.identity.common.internal.providers.oauth2.CurrentTaskAuthorizationActivity",
                started.intent.component?.className
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun create_restoredActivityDoesNotRedeliverRedirect() {
        val controller = Robolectric.buildActivity(
            CurrentTaskBrowserTabActivity::class.java,
            Intent(Intent.ACTION_VIEW, Uri.parse("msauth://example.app/callback?code=already-delivered"))
        ).create(Bundle())
        try {
            assertNull(Shadows.shadowOf(controller.get()).nextStartedActivityForResult)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun create_withoutRedirectDoesNotLaunchAuthorizationActivity() {
        val controller = Robolectric.buildActivity(
            CurrentTaskBrowserTabActivity::class.java, Intent()
        ).create()
        try {
            assertNull(Shadows.shadowOf(controller.get()).nextStartedActivityForResult)
            assertFalse(controller.get().isFinishing)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun create_missingAuthorizationResponseIntentShowsActionableToast() {
        val response = "msauth://example.app/callback?code=orphan"
        Mockito.mockStatic(CurrentTaskBrowserAuthorizationFragment::class.java).use { fragment ->
            fragment.`when`<Intent?> {
                CurrentTaskBrowserAuthorizationFragment.createCustomTabResponseIntent(
                    Mockito.any(), Mockito.eq(response)
                )
            }.thenReturn(null)
            val controller = Robolectric.buildActivity(
                CurrentTaskBrowserTabActivity::class.java,
                Intent(Intent.ACTION_VIEW, Uri.parse(response))
            ).create()
            try {
                assertNull(Shadows.shadowOf(controller.get()).nextStartedActivityForResult)
                assertTrue(ShadowToast.getTextOfLatestToast().toString()
                    .contains("no interactive call in progress"))
            } finally {
                controller.destroy()
            }
        }
    }

    @Test
    fun canceledResult_waitsForCloseHandshakeThenFinishes() {
        finishAfterHandshake(taskAffinity = "example.app")
    }

    @Test
    fun canceledResult_nullTaskAffinityAlsoFinishesAfterCloseHandshake() {
        finishAfterHandshake(taskAffinity = null)
    }

    @Test
    fun successfulResultDoesNotStartCancellationHandshake() {
        val controller = Robolectric.buildActivity(
            CurrentTaskBrowserTabActivity::class.java, Intent()
        ).create()
        try {
            val activity = controller.get()
            val application = Shadows.shadowOf(activity.application)
            val before = application.broadcastIntents.count { it.action == REDIRECT_RETURNED_ACTION }

            activity.onActivityResult(2, Activity.RESULT_OK, Intent())

            assertEquals(before, application.broadcastIntents.count { it.action == REDIRECT_RETURNED_ACTION })
            assertFalse(activity.isFinishing)
        } finally {
            controller.destroy()
        }
    }

    private fun finishAfterHandshake(taskAffinity: String?) {
        val controller = Robolectric.buildActivity(
            CurrentTaskBrowserTabActivity::class.java, Intent()
        ).create()
        try {
            val activity = controller.get()
            val info = activity.packageManager.getActivityInfo(activity.componentName, 0)
            info.taskAffinity = taskAffinity
            Shadows.shadowOf(activity.packageManager).addOrUpdateActivity(info)

            activity.onActivityResult(2, Activity.RESULT_CANCELED, Intent())

            val broadcast = Shadows.shadowOf(activity.application).broadcastIntents
                .last { it.action == REDIRECT_RETURNED_ACTION }
            assertEquals(activity.packageName, broadcast.`package`)
            assertFalse(activity.isFinishing)

            activity.sendBroadcast(
                Intent(DESTROY_REDIRECT_RECEIVING_ACTIVITY_ACTION).setPackage(activity.packageName)
            )
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertTrue(activity.isFinishing)
        } finally {
            controller.destroy()
        }
    }
}
