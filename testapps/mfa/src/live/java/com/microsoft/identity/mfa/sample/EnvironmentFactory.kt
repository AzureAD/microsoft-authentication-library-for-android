// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
package com.microsoft.identity.mfa.sample

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.google.firebase.FirebaseApp
import com.microsoft.identity.nativeauth.mfa.MfaAuthSession
import com.microsoft.identity.nativeauth.mfa.MfaSdkManager
import com.microsoft.identity.nativeauth.mfa.MfaSdkException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal object EnvironmentFactory {
    fun create(context: Context): SampleMfaEnvironment = LiveEnvironment(context.applicationContext)
}

private class LiveEnvironment(private val context: Context) : SampleMfaEnvironment {
    override val manager = MfaSdkManager.getInstance(context)
    override val modeLabel = "LIVE — experimental MSAL MFA; authorized test setup only"
    override val setup = MutableStateFlow(SampleSetup.STARTING)
    override val staleMethods = MutableStateFlow(emptySet<String>())
    private val initialization = Mutex()
    private val progress = context.getSharedPreferences("push_setup", Context.MODE_PRIVATE)
    private var lastToken: String? = null

    override suspend fun initialize() = initialization.withLock {
        if (unresolved()) return@withLock
        if (FirebaseApp.initializeApp(context) == null) {
            setup.value = SampleSetup.FIREBASE_SETUP_REQUIRED
            return@withLock
        }
        setup.value = SampleSetup.ACQUIRING_TOKEN
        val token = try {
            FcmTokenProvider.currentToken()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            setup.value = SampleSetup.TOKEN_ACQUISITION_FAILED
            throw TokenAcquisitionFailure()
        }
        update(token)
    }

    override suspend fun newToken(token: String) = initialization.withLock {
        if (!unresolved()) update(token)
    }

    private fun unresolved(): Boolean {
        if (!progress.getBoolean("updating", false) && setup.value != SampleSetup.UPDATE_UNCERTAIN) return false
        setup.value = SampleSetup.UPDATE_UNCERTAIN
        return true
    }

    private suspend fun update(token: String): Unit = withContext(Dispatchers.IO) {
        val changed = lastToken != null && lastToken != token
        setup.value = if (changed) SampleSetup.CHANGED_TOKEN_ACQUIRED else SampleSetup.TOKEN_ACQUIRED
        // A process death between submission and acknowledgment must not trigger an automatic retry.
        try {
            check(progress.edit().putBoolean("updating", true).commit())
            manager.updatePushRegistration(token)
            check(progress.edit().remove("updating").commit())
            lastToken = token
            staleMethods.value = emptySet()
            setup.value = if (changed) SampleSetup.CHANGED_TOKEN_UPDATE_COMPLETE else SampleSetup.UPDATE_COMPLETE
        } catch (error: Exception) {
            if (error is MfaSdkException && error.isReenrollmentRequired() &&
                progress.edit().remove("updating").commit()) {
                lastToken = token
                staleMethods.value = error.registrationIdsRequiringReenrollment.toSet()
                setup.value = SampleSetup.REENROLLMENT_REQUIRED
                throw error
            }
            setup.value = SampleSetup.UPDATE_UNCERTAIN
            throw error
        }
    }

    override fun prepareNotifications() {
        if (Build.VERSION.SDK_INT >= 26) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(
                    CHANNEL, context.getString(R.string.notification_channel),
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                    description = "Open the sample to review a sign-in request."
                }
            )
        }
    }

    override fun notifyPending(session: MfaAuthSession) {
        val notifications = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        if (!notifications.areNotificationsEnabled()) return
        val launch = NotificationTapActivity.intentFor(context, session.guid, session.notificationData)
        val tap = PendingIntent.getActivity(
            context, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, CHANNEL)
        else Notification.Builder(context)
        notifications.notify(
            launch.dataString, 1, builder.setSmallIcon(R.drawable.ic_mfa_notification)
                .setContentTitle(context.getString(R.string.notification_title))
                .setContentText(context.getString(R.string.notification_text))
                .setContentIntent(tap)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .build()
        )
    }

    private companion object {
        const val CHANNEL = "mfa_requests"
    }
}
