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

package com.microsoft.identity.nativeauth.mfa

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.microsoft.identity.common.crypto.AndroidAuthSdkStorageEncryptionManager
import com.microsoft.identity.nativeauth.mfa.internal.EncryptedMfaStore
import com.microsoft.identity.nativeauth.mfa.internal.MfaErrorCode
import com.microsoft.identity.nativeauth.mfa.internal.MfaProtocolException
import com.microsoft.identity.nativeauth.mfa.internal.MfaStoredState
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EncryptedMfaStoreTest {
    @Test
    fun readsLegacyStateAndRequiresReplayGuardsInTheNewFormat() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.noBackupFilesDir, "mfa-test-${UUID.randomUUID()}")
        val store = EncryptedMfaStore(context, file.name)
        val crypto = AndroidAuthSdkStorageEncryptionManager(context, true)
        val state = MfaStoredState(token = "test-token")
        val json = Gson().toJsonTree(state).asJsonObject.apply { remove("deletedUpdateRoutes") }
        try {
            file.writeBytes(crypto.encrypt(json.toString().toByteArray()))
            assertEquals(state, store.load())
            val guarded = state.copy(version = 2, deletedUpdateRoutes = setOf("12".repeat(32)))
            store.saveConfirmedDeletion(guarded)
            assertEquals(guarded, EncryptedMfaStore(context, file.name).load())
            json.addProperty("version", 2)
            suspend fun assertRejected(reason: String) {
                file.writeBytes(crypto.encrypt(json.toString().toByteArray()))
                val failure = runCatching { store.load() }.exceptionOrNull()
                assertEquals(reason, MfaErrorCode.STORAGE_FAILURE, (failure as? MfaProtocolException)?.code)
            }
            assertRejected("missing guards")
            // Gson could coerce this number to a valid 64-character digest after shape validation.
            json.add("deletedUpdateRoutes", JsonArray().apply { add("12".repeat(32).toBigInteger()) })
            assertRejected("numeric guard")
        } finally {
            file.delete()
        }
    }

    @Test
    fun acceptsEncryptedStateButRejectsTheSameStateInPlaintext() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.noBackupFilesDir, "mfa-test-${UUID.randomUUID()}")
        val store = EncryptedMfaStore(context, file.name)
        val state = MfaStoredState(token = "test-token")
        try {
            store.save(state)
            assertEquals(state, store.load())
            file.writeText(Gson().toJson(state))
            val failure = runCatching { store.load() }.exceptionOrNull()
            assertEquals(MfaErrorCode.STORAGE_FAILURE, (failure as? MfaProtocolException)?.code)
        } finally {
            file.delete()
        }
    }
}
