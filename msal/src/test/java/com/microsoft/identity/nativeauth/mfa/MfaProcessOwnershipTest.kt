// Copyright (c) Microsoft Corporation. All rights reserved.
//
// Permission is hereby granted, free of charge, to any person obtaining a copy
// of this software and associated documentation files (the "Software"), to deal
// in the Software without restriction, including without limitation the rights
// to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
// copies of the Software, and to permit persons to whom the Software is
// furnished to do so, subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in all
// copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
// IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
// FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
// AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
// LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
// OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
// SOFTWARE.

@file:OptIn(ExperimentalMfaApi::class)

package com.microsoft.identity.nativeauth.mfa

import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.os.Build
import android.os.Process
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowApplication

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 28], manifest = Config.NONE)
class MfaProcessOwnershipTest {
    @Test
    fun `only the manifest default process can start MFA even when push arrives first`() {
        val app = RuntimeEnvironment.getApplication()
        val owner = "${app.packageName}:primary"
        app.applicationInfo.processName = owner
        val manager = MfaSdkManager.getInstance(app)

        fun assertPushRejected() {
            val error = assertThrows(MfaSdkException::class.java) {
                runBlocking { manager.handlePushNotification(emptyMap()) }
            }
            assertTrue(error.isGeneralError())
            assertEquals("DEFAULT_APP_PROCESS_REQUIRED", error.errorMessage)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            ShadowApplication.setProcessName("${app.packageName}:push")
            assertPushRejected()
            ShadowApplication.setProcessName(owner)
        } else {
            val activity = shadowOf(app.getSystemService(ActivityManager::class.java))
            val otherPid = RunningAppProcessInfo(owner, Process.myPid() + 1, arrayOf(app.packageName))
            activity.setProcesses(listOf(otherPid))
            assertPushRejected()
            val current = RunningAppProcessInfo("${app.packageName}:push", Process.myPid(), arrayOf(app.packageName))
            activity.setProcesses(listOf(otherPid, current))
            assertPushRejected()
            current.processName = owner
            activity.setProcesses(listOf(current))
        }
        assertTrue(runBlocking { manager.handlePushNotification(emptyMap()) }.isEmpty())
    }
}
