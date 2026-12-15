// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
package com.microsoft.identity.mfa.sample

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import java.security.MessageDigest

/** Private target of the app-issued immutable PendingIntent; the public launcher never accepts push extras. */
class NotificationTapActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) openRequest(intent)
        finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openRequest(intent)
        finish()
    }

    private fun openRequest(source: Intent) {
        val payload = issuedData(source) ?: return
        (application as MfaSampleApplication).dispatchPush(payload, tapped = true)
        startActivity(Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    internal companion object {
        private const val DATA = "issued_data"

        fun issuedData(source: Intent): Map<String, String>? {
            val issued = source.getBundleExtra(DATA) ?: return null
            return issued.keySet().associateWith { issued.getString(it) ?: return null }
        }

        fun intentFor(context: Context, guid: String, notificationData: Map<String, String>): Intent {
            // Extras don't participate in PendingIntent identity. Also use this opaque URI as the notification tag.
            val key = MessageDigest.getInstance("SHA-256").digest(guid.toByteArray())
                .joinToString("") { "%02x".format(it) }
            return Intent(context, NotificationTapActivity::class.java)
                .setData(Uri.fromParts("mfa-review", key, null))
                .putExtra(DATA, Bundle().apply { notificationData.forEach { (k, v) -> putString(k, v) } })
        }
    }
}
