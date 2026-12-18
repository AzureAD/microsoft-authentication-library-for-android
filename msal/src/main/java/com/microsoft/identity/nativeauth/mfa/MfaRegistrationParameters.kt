// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.nativeauth.mfa

/**
 * Activation input for enrollment. Never log the input or its individual properties.
 *
 * Warning: This API is experimental. It may be changed in the future without notice.
 * Do not use in production applications.
 */
@ExperimentalMfaApi
sealed class MfaRegistrationParameters {
    /**
     * Customer Microsoft Entra application (client) ID used for this enrollment, as provided during
     * onboarding. It is not the application object ID or SAS ApplicationId. The SDK persists it and
     * sends it when rotating the push token, so it must be a non-empty GUID.
     */
    abstract val customerAppId: String

    /** Signed-in user whose identity the service-reported activation must match. */
    abstract val expectedAccount: MfaExpectedAccount

    /**
     * Activation details obtained by scanning a QR code.
     *
     * Warning: This API is experimental. It may be changed in the future without notice.
     * Do not use in production applications.
     * @property text Decoded QR text, not an image or a registered account identifier.
     * @property customerAppId Customer Microsoft Entra application (client) ID used for enrollment.
     * @property expectedAccount Signed-in user the enrollment must belong to.
     */
    @ExperimentalMfaApi
    class QrCode(
        val text: String,
        override val customerAppId: String,
        override val expectedAccount: MfaExpectedAccount
    ) : MfaRegistrationParameters() {
        override fun equals(other: Any?): Boolean = other is QrCode && text == other.text &&
            customerAppId == other.customerAppId && expectedAccount == other.expectedAccount

        override fun hashCode(): Int =
            31 * (31 * text.hashCode() + customerAppId.hashCode()) + expectedAccount.hashCode()

        /** Omits activation material. */
        override fun toString(): String = "QrCode(<redacted>)"
    }

    /**
     * Manually entered activation details.
     *
     * Warning: This API is experimental. It may be changed in the future without notice.
     * Do not use in production applications.
     * @property code Activation code.
     * @property url Activation URL, subject to SDK validation before use.
     * @property customerAppId Customer Microsoft Entra application (client) ID used for enrollment.
     * @property expectedAccount Signed-in user the enrollment must belong to.
     */
    @ExperimentalMfaApi
    class Activation(
        val code: String,
        val url: String,
        override val customerAppId: String,
        override val expectedAccount: MfaExpectedAccount
    ) : MfaRegistrationParameters() {
        override fun equals(other: Any?): Boolean = other is Activation && code == other.code &&
            url == other.url && customerAppId == other.customerAppId && expectedAccount == other.expectedAccount

        override fun hashCode(): Int {
            var result = code.hashCode()
            result = 31 * result + url.hashCode()
            result = 31 * result + customerAppId.hashCode()
            return 31 * result + expectedAccount.hashCode()
        }

        /** Omits activation material. */
        override fun toString(): String = "Activation(<redacted>)"
    }
}
