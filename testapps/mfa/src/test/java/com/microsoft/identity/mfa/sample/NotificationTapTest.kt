// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
package com.microsoft.identity.mfa.sample

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class NotificationTapTest {
    @Test
    fun `requests keep distinct pending intents and preserve even unrecognized issued fields`() {
        val context: Context = RuntimeEnvironment.getApplication()
        val map = mutableMapOf("one" to "two", "additional" to "unchanged")
        val first = NotificationTapActivity.intentFor(context, "Aa", map)
        map.clear()
        val second = NotificationTapActivity.intentFor(context, "BB", map)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        assertNotEquals(PendingIntent.getActivity(context, 0, first, flags),
            PendingIntent.getActivity(context, 0, second, flags))
        assertEquals(NotificationTapActivity::class.java.name, first.component?.className)
        assertEquals(mapOf("one" to "two", "additional" to "unchanged"), NotificationTapActivity.issuedData(first))
        assertNull(NotificationTapActivity.issuedData(Intent().putExtra("one", "two")))
    }
}
