// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
package com.microsoft.identity.nativeauth.mfa.internal

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.microsoft.identity.common.crypto.AndroidAuthSdkStorageEncryptionManager
import com.microsoft.identity.nativeauth.mfa.internal.MfaProtocolException as MfaSdkException
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal interface MfaStore {
    suspend fun load(): MfaStoredState
    suspend fun save(state: MfaStoredState)
    suspend fun saveConfirmedDeletion(state: MfaStoredState) = save(state)
}

internal class EncryptedMfaStore(context: Context, name: String) : MfaStore {
    private val appContext = context.applicationContext
    private val durableFile = MfaDurableFile(File(appContext.noBackupFilesDir, name))
    private val crypto by lazy { AndroidAuthSdkStorageEncryptionManager(appContext, true) }
    private val gson = Gson()

    override suspend fun load(): MfaStoredState = io {
        val encrypted = durableFile.read(STORE_LIMIT)
        if (encrypted == null) {
            MfaStoredState()
        } else {
            val plain = crypto.decrypt(encrypted)
            try {
                // Common passes unrecognized (unencrypted) records through for legacy stores.
                requireMfa(!plain.contentEquals(encrypted), MfaErrorCode.STORAGE_FAILURE)
                val json = JsonParser.parseString(String(plain, Charsets.UTF_8))
                validateShape(json)
                gson.fromJson(json, MfaStoredState::class.java).also { it.validate() }
            } finally {
                plain.fill(0)
            }
        }
    }

    override suspend fun save(state: MfaStoredState) = write(state, confirmedDeletion = false)

    override suspend fun saveConfirmedDeletion(state: MfaStoredState) = write(state, confirmedDeletion = true)

    private suspend fun write(state: MfaStoredState, confirmedDeletion: Boolean) = io {
        state.validate()
        val plain = gson.toJson(state).toByteArray(Charsets.UTF_8)
        val encrypted = try { crypto.encrypt(plain) } finally { plain.fill(0) }
        requireMfa(encrypted.size <= STORE_LIMIT, MfaErrorCode.STORAGE_FAILURE)
        durableFile.write(encrypted, if (confirmedDeletion) state else null)
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) {
        try { block() } catch (e: CancellationException) { throw e }
        catch (_: Exception) { throw MfaSdkException(MfaErrorCode.STORAGE_FAILURE) }
    }

    private fun validateShape(json: JsonElement) {
        requireMfa(json.isJsonObject, MfaErrorCode.STORAGE_FAILURE)
        val root = json.asJsonObject
        val version = root.get("version")
        requireMfa(version != null && version.isJsonPrimitive && version.asJsonPrimitive.isNumber &&
            version.asString in setOf("1", "2"), MfaErrorCode.STORAGE_FAILURE)
        if (version.asString == "2" || root.has("deletedUpdateRoutes")) {
            val guards = root.get("deletedUpdateRoutes")
            requireMfa(guards != null && guards.isJsonArray && guards.asJsonArray.all {
                it.isJsonPrimitive && it.asJsonPrimitive.isString
            }, MfaErrorCode.STORAGE_FAILURE)
        }
        val accounts = root.get("accounts")
        val submitted = root.get("submitted")
        requireMfa(accounts != null && accounts.isJsonArray && submitted != null && submitted.isJsonArray,
            MfaErrorCode.STORAGE_FAILURE)
        root.get("token")?.let { requiredString(root, "token") }
        for (account in accounts.asJsonArray) {
            requireMfa(account.isJsonObject, MfaErrorCode.STORAGE_FAILURE)
            if (account.asJsonObject.has("tokenUpdateEndpoint")) {
                requiredString(account.asJsonObject, "tokenUpdateEndpoint")
            }
            if (account.asJsonObject.has("customerAppId")) {
                requiredString(account.asJsonObject, "customerAppId")
            }
            for (field in listOf("id", "name", "username", "secret", "tenantId", "objectId",
                "endpoint", "token", "previousToken", "dosPreventer", "groupKey", "replicationScope", "routingHint", "countryCode")) {
                requiredString(account.asJsonObject, field)
            }
        }
        for (id in submitted.asJsonArray) {
            requireMfa(id.isJsonPrimitive && id.asJsonPrimitive.isString &&
                id.asString.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")),
                MfaErrorCode.STORAGE_FAILURE)
        }
        // Stores written before per-request routing omit this field.
        root.get("routes")?.let { routes ->
            requireMfa(routes.isJsonObject, MfaErrorCode.STORAGE_FAILURE)
            for ((_, route) in routes.asJsonObject.entrySet()) {
                requireMfa(route.isJsonObject, MfaErrorCode.STORAGE_FAILURE)
                for (field in listOf("accountId", "endpoint", "replicationScope", "routingHint", "countryCode")) {
                    requiredString(route.asJsonObject, field)
                }
            }
        }
        for (field in listOf("enrollments", "blockedTokenUpdates")) {
            val values = root.get(field)
            requireMfa(values != null && values.isJsonArray, MfaErrorCode.STORAGE_FAILURE)
            for (value in values.asJsonArray) {
                requireMfa(value.isJsonPrimitive && value.asJsonPrimitive.isString,
                    MfaErrorCode.STORAGE_FAILURE)
            }
        }
    }

    private fun requiredString(json: JsonObject, field: String) {
        val value = json.get(field)
        requireMfa(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString,
            MfaErrorCode.STORAGE_FAILURE)
    }

    companion object { private const val STORE_LIMIT = 8 * 1_048_576 }
}
