// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.client

import com.microsoft.identity.client.exception.MsalClientException
import com.microsoft.identity.client.internal.controllers.MSALControllerFactory
import com.microsoft.identity.common.adal.internal.tokensharing.ITokenShareResultInternal
import com.microsoft.identity.common.adal.internal.tokensharing.TokenShareUtility
import com.microsoft.identity.common.java.exception.ClientException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner

/** Covers token-sharing success, broker admission, and actionable persistence/retrieval errors. */
@RunWith(RobolectricTestRunner::class)
class PublicClientApplicationTokenSharingBehaviorTest {
    @Test
    fun exportOrganizationToken_preservesPayloadFormatAndCacheMetadata() {
        val application = ClassicMsalTestData.application()
        val utility = Mockito.mock(TokenShareUtility::class.java)
        application.mTokenShareUtility = utility
        val result = shareResult("serialized-test-state", "SSO_STATE_SERIALIZER_BLOB")
        Mockito.`when`(utility.getOrgIdFamilyRefreshTokenWithMetadata("user")).thenReturn(result)

        Mockito.mockConstruction(MSALControllerFactory::class.java).use {
            val exported = application.getOrgIdFamilyRefreshTokenWithMetadata("user")
            assertEquals("serialized-test-state", exported.refreshToken)
            assertEquals("SSO_STATE_SERIALIZER_BLOB", exported.format)
            assertSame(result.cacheRecord, exported.cacheRecord)
            assertEquals("serialized-test-state", application.getOrgIdFamilyRefreshToken("user"))
        }
    }

    @Test
    fun exportMsaToken_preservesRawFormatAndCacheMetadata() {
        val application = ClassicMsalTestData.application()
        val utility = Mockito.mock(TokenShareUtility::class.java)
        application.mTokenShareUtility = utility
        val result = shareResult("test-msa-token", "RAW")
        Mockito.`when`(utility.getMsaFamilyRefreshTokenWithMetadata("user")).thenReturn(result)

        Mockito.mockConstruction(MSALControllerFactory::class.java).use {
            val exported = application.getMsaFamilyRefreshTokenWithMetadata("user")
            assertEquals("test-msa-token", exported.refreshToken)
            assertEquals("RAW", exported.format)
            assertSame(result.cacheRecord, exported.cacheRecord)
            assertEquals("test-msa-token", application.getMsaFamilyRefreshToken("user"))
        }
    }

    @Test
    fun retrievalFailures_preserveCauseAndUseCacheItemNotFoundTaxonomy() {
        val application = ClassicMsalTestData.application()
        val utility = Mockito.mock(TokenShareUtility::class.java)
        application.mTokenShareUtility = utility
        val cause = IllegalStateException("synthetic cache failure")
        Mockito.`when`(utility.getOrgIdFamilyRefreshTokenWithMetadata("user")).thenThrow(cause)
        Mockito.`when`(utility.getMsaFamilyRefreshTokenWithMetadata("user")).thenThrow(cause)

        Mockito.mockConstruction(MSALControllerFactory::class.java).use {
            val organization = expectClientError { application.getOrgIdFamilyRefreshTokenWithMetadata("user") }
            val msa = expectClientError { application.getMsaFamilyRefreshTokenWithMetadata("user") }
            listOf(organization, msa).forEach { error ->
                assertEquals(ClientException.TOKEN_CACHE_ITEM_NOT_FOUND, error.errorCode)
                assertSame(cause, error.cause)
            }
        }
    }

    @Test
    fun saveFailures_distinguishOrganizationDeserializationFromMsaPersistence() {
        val application = ClassicMsalTestData.application()
        val utility = Mockito.mock(TokenShareUtility::class.java)
        application.mTokenShareUtility = utility
        val cause = IllegalStateException("synthetic persistence failure")
        Mockito.doThrow(cause).`when`(utility).saveOrgIdFamilyRefreshToken("test-state")
        Mockito.doThrow(cause).`when`(utility).saveMsaFamilyRefreshToken("test-token")

        Mockito.mockConstruction(MSALControllerFactory::class.java).use {
            val organization = expectClientError { application.saveOrgIdFamilyRefreshToken("test-state") }
            assertEquals(ClientException.TOKEN_SHARING_DESERIALIZATION_ERROR, organization.errorCode)
            assertSame(cause, organization.cause)
            val msa = expectClientError { application.saveMsaFamilyRefreshToken("test-token") }
            assertEquals(ClientException.TOKEN_SHARING_MSA_PERSISTENCE_ERROR, msa.errorCode)
            assertSame(cause, msa.cause)
        }
    }

    @Test
    fun saveTokens_delegatesPayloadsWithoutModification() {
        val application = ClassicMsalTestData.application()
        val utility = Mockito.mock(TokenShareUtility::class.java)
        application.mTokenShareUtility = utility

        Mockito.mockConstruction(MSALControllerFactory::class.java).use {
            application.saveOrgIdFamilyRefreshToken("test-state")
            application.saveMsaFamilyRefreshToken("test-token")
        }

        Mockito.verify(utility).saveOrgIdFamilyRefreshToken("test-state")
        Mockito.verify(utility).saveMsaFamilyRefreshToken("test-token")
    }

    @Test
    fun brokerEnabled_rejectsOrganizationSharingBeforeAccessingLocalCache() {
        val application = ClassicMsalTestData.application()
        val utility = Mockito.mock(TokenShareUtility::class.java)
        application.mTokenShareUtility = utility
        Mockito.mockConstruction(MSALControllerFactory::class.java) { factory, _ ->
            Mockito.`when`(factory.brokerEligibleAndInstalled()).thenReturn(true)
        }.use {
            assertTrue(expectClientError {
                application.getOrgIdFamilyRefreshTokenWithMetadata("user")
            }.errorCode.contains("broker is enabled"))
            expectClientError { application.saveOrgIdFamilyRefreshToken("test-state") }
            expectClientError { application.getMsaFamilyRefreshTokenWithMetadata("user") }
        }

        Mockito.verifyNoInteractions(utility)
    }

    private fun shareResult(payload: String, format: String): ITokenShareResultInternal {
        val result = Mockito.mock(ITokenShareResultInternal::class.java)
        Mockito.`when`(result.cacheRecord).thenReturn(ClassicMsalTestData.record())
        Mockito.`when`(result.refreshToken).thenReturn(payload)
        Mockito.`when`(result.format).thenReturn(format)
        return result
    }

    private fun expectClientError(block: () -> Unit): MsalClientException {
        try {
            block()
        } catch (exception: MsalClientException) {
            return exception
        }
        throw AssertionError("Expected token-sharing client exception")
    }
}
