// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
package com.microsoft.identity.mfa.sample

import com.microsoft.identity.nativeauth.mfa.MfaRegistrationParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PortalEnrollmentTest {
    @Test
    fun `handoff submits the original QR only on matching confirmation and cannot replay it`() {
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        val submitted = mutableListOf<MfaRegistrationParameters>()
        try {
            var signedIn: Enrollment? = null
            val coordinator = MfaEnrollmentHandoff(scope, 120_000L, { 0L }, { signedIn }) { submitted.add(it) }
            val link = "https://login.microsoftonline.com/authenticatorApp/activateAccount" +
                "?accountType=mfa&code=test&url=https%3A%2F%2Fphonefactor.net"
            assertEquals(MfaHandoffDisposition.REJECTED, coordinator.stage(link + ".invalid").disposition)
            assertEquals(MfaHandoffDisposition.REJECTED, coordinator.stage(link).disposition)
            signedIn = enrollment
            val staged = coordinator.stage(link)
            assertEquals(MfaHandoffDisposition.STAGED, staged.disposition)
            assertFalse(coordinator.confirm("other"))
            assertTrue(submitted.isEmpty())
            assertTrue(coordinator.confirm(requireNotNull(staged.requestId)))
            assertEquals(listOf(enrollment.qr(link)), submitted)
            assertEquals(MfaHandoffPhase.SUCCEEDED, coordinator.state.value.phase)
            assertEquals(MfaHandoffDisposition.DUPLICATE, coordinator.stage(link).disposition)
        } finally {
            scope.cancel()
        }
    }
}
