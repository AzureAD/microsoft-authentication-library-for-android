//  Copyright (c) Microsoft Corporation.
//  All rights reserved.
//
//  This code is licensed under the MIT License.
//
//  Permission is hereby granted, free of charge, to any person obtaining a copy
//  of this software and associated documentation files(the "Software"), to deal
//  in the Software without restriction, including without limitation the rights
//  to use, copy, modify, merge, publish, distribute, sublicense, and / or sell
//  copies of the Software, and to permit persons to whom the Software is
//  furnished to do so, subject to the following conditions :
//
//  The above copyright notice and this permission notice shall be included in
//  all copies or substantial portions of the Software.
//
//  THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
//  IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
//  FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
//  AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
//  LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
//  OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
//  THE SOFTWARE.
package com.microsoft.identity.client;

import com.microsoft.identity.client.tokenprovider.TokenProviderResult;
import com.microsoft.identity.common.java.cache.CacheRecord;
import com.microsoft.identity.common.java.cache.ICacheRecord;
import com.microsoft.identity.common.java.dto.AccessTokenRecord;
import com.microsoft.identity.common.java.dto.AccountRecord;
import com.microsoft.identity.common.java.dto.IdTokenRecord;
import com.microsoft.identity.internal.testutils.mocks.MockTokenCreator;

import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@RunWith(RobolectricTestRunner.class)
public class AuthenticationResultTest {

    private List<ICacheRecord> mCacheRecords;

    // setup mock data
    @Before
    public void setup() {
        final List<ICacheRecord> cacheRecords = new ArrayList<>();

        final AccountRecord accountRecord = new AccountRecord();
        accountRecord.setHomeAccountId("");
        accountRecord.setLocalAccountId("");

        final IdTokenRecord idTokenRecord = new IdTokenRecord();
        idTokenRecord.setSecret(MockTokenCreator.createMockIdToken());

        final CacheRecord.CacheRecordBuilder cacheRecord = CacheRecord.builder();
        cacheRecord.account(accountRecord);
        cacheRecord.idToken(idTokenRecord);

        cacheRecords.add(cacheRecord.build());

        mCacheRecords = cacheRecords;
    }

    @Test
    public void tokenProviderUsesTheAcquiredTokenEnvironmentNotTheAccountEnvironment() throws Exception {
        final ICacheRecord original = mCacheRecords.get(0);
        original.getAccount().setRealm(MockTokenCreator.MOCK_TENANT_ID_VALUE);
        original.getAccount().setEnvironment("login.microsoftonline.com");
        final AccessTokenRecord token = new AccessTokenRecord();
        token.setEnvironment("login.microsoftonline.us");
        token.setSecret("test-token");
        token.setAccessTokenType("Bearer");
        token.setExpiresOn("3600");
        token.setTarget("UserAuthenticationMethod.ReadWrite");
        mCacheRecords.set(0, CacheRecord.builder().account(original.getAccount())
                .idToken(original.getIdToken()).accessToken(token).build());

        final TokenProviderResult result = TokenProviderResult.from(new AuthenticationResult(mCacheRecords, null));
        Assert.assertEquals(MockTokenCreator.MOCK_OBJECT_ID_VALUE, result.getObjectId());
        Assert.assertEquals("login.microsoftonline.us", result.getAuthorityHost());
    }

    @Test
    public void tokenProviderMapsHomeAccountRestoredWithoutAnIdToken() throws Exception {
        final AccountRecord account = new AccountRecord();
        account.setLocalAccountId(MockTokenCreator.MOCK_OBJECT_ID_VALUE);
        account.setRealm(MockTokenCreator.MOCK_TENANT_ID_VALUE);
        account.setHomeAccountId(account.getLocalAccountId() + "." + account.getRealm());
        final AccessTokenRecord token = new AccessTokenRecord();
        token.setEnvironment("login.windows.net");
        token.setAccessTokenType("Bearer");
        token.setTarget("UserAuthenticationMethod.ReadWrite");
        token.setSecret("test-token");
        token.setExpiresOn("3600");
        mCacheRecords.set(0, CacheRecord.builder().account(account).accessToken(token).build());

        final AuthenticationResult restored = new AuthenticationResult(mCacheRecords, null);
        Assert.assertNull(restored.getAccount().getClaims());
        final TokenProviderResult mapped = TokenProviderResult.from(restored);
        Assert.assertEquals(account.getLocalAccountId(), mapped.getObjectId());
        Assert.assertEquals(account.getRealm(), mapped.getTenantId());
    }

    @Test
    public void testAuthenticationResultHasCorrelationIdIfValidCorrelationIdWasProvided() {
        final UUID correlationId = UUID.randomUUID();

        AuthenticationResult authenticationResult = new AuthenticationResult(
                mCacheRecords,
                correlationId.toString()
        );

        Assert.assertNotNull(authenticationResult);
        Assert.assertNotNull(authenticationResult.getCorrelationId());
        Assert.assertEquals(correlationId, authenticationResult.getCorrelationId());
    }

    @Test
    public void testAuthenticationResultHasNullCorrelationIdIfNullProvided() {
        AuthenticationResult authenticationResult = new AuthenticationResult(
                mCacheRecords,
                null
        );

        Assert.assertNotNull(authenticationResult);
        Assert.assertNull(authenticationResult.getCorrelationId());
    }

    @Test
    public void testAuthenticationResultHasNullCorrelationIdIfEmptyStringProvided() {
        AuthenticationResult authenticationResult = new AuthenticationResult(
                mCacheRecords,
                ""
        );

        Assert.assertNotNull(authenticationResult);
        Assert.assertNull(authenticationResult.getCorrelationId());
    }

    @Test
    public void testAuthenticationResultHasNullCorrelationIdIfNotValidUUID() {
        final String invalidCorrelationId = "garbage";
        AuthenticationResult authenticationResult = new AuthenticationResult(
                mCacheRecords,
                invalidCorrelationId
        );

        Assert.assertNotNull(authenticationResult);
        Assert.assertNull(authenticationResult.getCorrelationId());
    }

}
