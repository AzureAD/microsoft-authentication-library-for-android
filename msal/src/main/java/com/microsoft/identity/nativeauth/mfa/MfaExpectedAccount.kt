// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.nativeauth.mfa

/**
 * Identity of the signed-in user that an enrollment must belong to, typically taken from that
 * user's MSAL result. The service-reported activation identity must match it before the SDK
 * confirms or saves the registration; otherwise enrollment fails with
 * [MfaSdkException.isUserSignedInWithMismatchedAccount]. Never log these values.
 *
 * Warning: This API is experimental. It may be changed in the future without notice.
 * Do not use in production applications.
 * @property tenantId Microsoft Entra tenant ID (GUID) of the signed-in user.
 * @property objectId Microsoft Entra object ID (GUID) of the signed-in user.
 * @property username Optional username the service reports for the user; when supplied it must
 * match case-insensitively. Omit it when the host only knows a different sign-in identifier.
 */
@ExperimentalMfaApi
class MfaExpectedAccount @JvmOverloads constructor(
    val tenantId: String,
    val objectId: String,
    val username: String? = null
) {
    override fun equals(other: Any?): Boolean =
        other is MfaExpectedAccount && tenantId == other.tenantId &&
            objectId == other.objectId && username == other.username

    override fun hashCode(): Int {
        var result = tenantId.hashCode()
        result = 31 * result + objectId.hashCode()
        result = 31 * result + (username?.hashCode() ?: 0)
        return result
    }

    /** Omits account identifiers. */
    override fun toString(): String = "MfaExpectedAccount(<redacted>)"
}
