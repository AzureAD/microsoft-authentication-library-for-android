// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.nativeauth.mfa

/** Requires Kotlin callers to opt in to experimental MFA APIs that are not ready for production use. */
@MustBeDocumented
@Retention(AnnotationRetention.BINARY)
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "This MFA API is experimental and may change without notice. " +
        "Use @OptIn(ExperimentalMfaApi::class) to opt in. Do not use in production applications."
)
annotation class ExperimentalMfaApi
