<!-- Copyright (c) Microsoft Corporation. Licensed under the MIT License. -->
# MFA PoC - Live

Use this debug-only Android app to test multifactor authentication (MFA) through
the **local Microsoft Authentication Library (MSAL) project `:msal`**.
It does not sign in to a relying app or issue its token.
Use a separate browser to verify that the *same* sign-in reached the protected page
after approval, or was rejected after denial.

**Testing branch, not a live pass.** The existing POC host uses Graph deletion
from AzureAD/microsoft-authentication-library-for-android#2674 (`ad8ad1b7d`) and
the enrollment and token delta from AzureAD/microsoft-authentication-library-for-android#2678
(`8df94696f` to `5bc1eb562`), with Common `c643c72a6`. Use EEID pairing data,
not legacy activation URLs. There is no runtime standalone `:mfa` dependency,
mock mode, policy override or alternative transport.

## Configure, verify and install

1. Use a disposable work/school account and a dedicated API 24+ device with Google
   Play services, current time and an authorized USB connection. The test owner must
   provision the **dedicated app package, signing certificate, Firebase project and
   service-side push routing/policy** together. Do not copy or replace a production
   authenticator. The default package `com.microsoft.identity.mfa.sample.live` is not
   evidence of authorization. Live Debug normally uses your Android debug signer:
   only install it for live testing if that exact signer is provisioned.
2. From the standalone **MSAL repository root**, initialize the pinned Common
   submodule (`git submodule update --init --recursive`). Use JDK 17, Android SDK 36
   and the configured repository feeds. On Windows ARM use an x64 JDK 17 for
   Robolectric's native Conscrypt library. Do not change feed or certificate validation.
3. Check `git check-ignore testapps/mfa/src/live/google-services.json` **before** placing
   the approved Firebase Android *client* file at `testapps\mfa\src\live\google-services.json`.
   It must match the installed package. Never commit it, a signing key, service-account
   file, activation input or capture of a live request. Without the file the app builds
   but reports **Firebase setup required**; it cannot complete live enrollment.
4. Run `git check-ignore local.properties` from the standalone MSAL root. In that
   ignored file, keep `sdk.dir` if present and add only the owner-approved public
   client settings below. Never enter a client secret, private key or token.

| `local.properties` key | Value |
|---|---|
| `mfaClientId` | Dedicated public MSAL client application GUID with delegated Graph `User.Read` for sign-in |
| `mfaTenantId` | Commercial work/school tenant GUID for enrollment |
| `mfaSignatureHash` | Raw standard Base64 SHA-1 signing certificate hash, including trailing `=`; not URL encoded |
| `mfaCustomerAppId` | Onboarded customer Entra application ID, a nonzero dashed GUID, not inferred from any other setting |
| `mfaSampleApplicationId` | Optional dedicated package override, matching Firebase, MSAL and service provisioning |

Register `msauth://<installed-package>/<URL-encoded-signature-hash>` for the
approved package and signer. The build generates `raw/auth_config.json` and a
matching raw manifest redirect path. This test uses **browser-only** MSAL
authorization (multiple-account mode, broker disabled), separate from the portal
WebView. Missing MSAL configuration disables sign-in and deletion. Missing
customer ID blocks enrollment. Rebuild after any change. The generated public
settings are packaged in the debug APK; share it only with approved testers.

```powershell
.\gradlew.bat :testapps:mfa:assembleLiveDebug :testapps:mfa:testLiveDebugUnitTest
.\gradlew.bat :msal:testLocalDebugUnitTest --tests 'com.microsoft.identity.nativeauth.mfa.*' --tests 'com.microsoft.identity.client.tokenprovider.*'
.\gradlew.bat :testapps:mfa:dependencies --configuration liveDebugRuntimeClasspath
node --test .\testapps\mfa\tools\portal-demo.test.mjs
Get-FileHash .\testapps\mfa\build\outputs\apk\live\debug\*.apk -Algorithm SHA256
adb devices -l
.\gradlew.bat :testapps:mfa:installLiveDebug
```

Verify one approved device, the expected APK hash and a resolved runtime graph
with `project :msal` and Firebase Messaging but **not** `project :mfa`. For an
owner-provisioned *different dedicated sample package*, pass the same
`-PmfaSampleApplicationId=<approved.package>` on build and install. This does
not provision the package or change its signer. Open **MFA PoC - Live**.

## Live checklist

Download [the 15-case checklist](Android-MFA-Live-SAS.html) and open it in a browser.
Run cases 01, 02, 04 and 05 first. Save deletion for last.

Use two disposable accounts, A and B, in the provisioned tenant and keep another
working sign-in method for each before testing deletion.

If provisioning is missing, mark the test blocked. Never substitute another app's identity.

For deletion, the owner must enable delegated Microsoft Graph
`https://graph.microsoft.com/UserAuthenticationMethod.ReadWrite` and browser-based
MSAL authorization with the essential `ngcmfa` claim in the method's tenant.
Use a supported commercial tenant and an approved sign-in that can satisfy
that challenge.

### Enroll and test sign-ins

| Action on phone | What to check |
|---|---|
| **Allow visible notifications** (Android 13+); check **MFA sign-in requests** channel | Permission affects tray visibility, not token acquisition or guaranteed delivery. Wait for `UPDATE_COMPLETE` before enrolling. **Retry push setup** reacquires the real token after a setup problem; a token alone does not prove service routing. |
| Under **Add work or school account**, tap **Sign in with MSAL**. Select A and finish sign-in. | The app shows A. Every enrollment path uses the signed-in tenant ID, tenant-local object ID and username as `MfaExpectedAccount`, plus the configured `customerAppId`. Neither the QR text nor a website session establishes that identity. Sign in again after process death. |
| In A's hosted setup, get fresh pairing data. Paste the decoded text into **Paste activation QR text (not a camera scanner)**. Tap **Register QR text** once. Keep the app open for validation. | Wait for `REGISTERED` and A under **Accounts and pending requests**. Finish any test challenge in the original setup and verify A's method there. |
| Tap **Sign in with MSAL** and select B. Enter B's fresh **Activation code** and **Activation URL**. Tap **Register manual activation**. | Inputs clear. After validation, `REGISTERED` appears, both accounts are listed and B's hosted setup confirms the new method. |
| On a separate clean assignment, cancel MSAL sign-in or use an owner-provided mismatched test assignment. | No enrollment without a signed-in account. A mismatch stops before service confirmation and saves no method. Use fresh pairing data for the next attempt. |
| Start a fresh sign-in in another browser. Under **Pending sign-ins**, enter **Number shown in your browser** and tap **Approve** | `DELIVERY_PROCESSED (1)` identifies delivery, not a pull. Check the foreground account. `APPROVED` acknowledges only the decision. Verify the original browser reached the expected page. |
| On another attempt tap **Refresh accounts / pull requests** → **Deny** | `PULL_COMPLETE` is a successful pull, including an empty one. `DENIED` needs no number. Verify the original browser rejected access. A read/pull error is not an empty success. |
| With multiple requests, rotate or background the app and tap one request’s notification | `TAP_PROCESSED (1)` and **Opened from notification** identify a fresh fetch for that request. The tray contains no account, number or decision button. Test process restart by retaining app data and the notification, **not** force-stop or clear data. No decision or number is restored. |

Try missing input, a service-rejected number, duplicate delivery, offline pull
and two provisioned accounts only on fresh owner-approved attempts. Account
association uses the SDK registration ID; duplicate requests use their GUID.
Only `INVALID_CODE` allows correction on the same row. An expired/replay-blocked
request is discarded. A general failure is **not** denial or permission to
retry, switch decisions or downgrade to ordinary approval. A submitted decision's
durable replay guard and encrypted method state belong to MSAL, not the UI.

### Change the push token

Keep the app running and its data intact for this test:

1. Have the owner rotate the Firebase Cloud Messaging (FCM) token in place.
   **Retry push setup** alone doesn't prove a change. If the process restarts
   or no change is observed, mark rotation unverified.
2. Wait for `CHANGED_TOKEN_UPDATE_COMPLETE`. Start a new browser sign-in for A.
   Without pulling or enrolling again, approve the new push and verify browser
   access. Repeat for B. Both phases of the V2 update use each
   registration's saved `customerAppId`.
3. If the app shows **Re-enrollment required**, get fresh pairing
   data for each affected account and repeat enrollment. Verify the replacement
   by push. If the registration ID changed, delete only the old method before
   retrying rotation. Stop if you can't distinguish the two.

### Delete one MFA method

Start with A and B enrolled. This deletes a real method, not the MSAL account.
Use separate owner-controlled attempts for error cases.

| Action | Pass result |
|---|---|
| Under **Accounts and pending requests**, tap **Delete MFA method** on A's row. Check the account and method, then tap **Cancel**. | No authorization or deletion starts. Both methods remain in the app and hosted security settings. |
| On A's row, tap **Delete MFA method** → **Delete**. Cancel the browser prompt, or select B if prompted. | Cancellation or an account mismatch stops the operation before Graph deletion. Both rows remain. |
| Repeat **Delete MFA method** → **Delete** for A. In the browser, authorize as A and complete any consent and extra verification. Return to the app. | **MFA method deleted** appears only after Graph confirms removal (204) or absence (404) and local cleanup succeeds. A's targeted method and pending requests disappear. Refresh hosted security settings to verify absence. B still receives a fresh push. |
| On a separate attempt, have the owner arrange a rejected request or an interrupted response after submission. | **Delete failed** for rejection or **Delete outcome unknown** for an uncertain result. No false success, automatic retry or premature local removal. Check hosted settings with the owner before any further action. If Graph succeeded but local cleanup failed, don't claim completion. |
| After confirmed removal, tap **Sign in with MSAL** → A. Use fresh setup data and tap **Register QR text**. | A is listed again. Confirm the new method in hosted settings, then approve a fresh push and check the original browser. B is unchanged. |

## Same-device options retained from the host

* First **Sign in with MSAL** and finish push setup. **Open Entra in WebView** uses a separate sign-in session. On the supported
  **Pair your account** step choose **Set up using this device**, then **Continue**
  or **Cancel** in the native overlay. Wait for **Enrollment succeeded** before
  manually continuing the original website. **Back to website**, **Review sign-in**
  and **View enrollment status** let you alternate without replacing its WebView.
* For the external-browser demo on a dedicated USB-connected device, see
  `node .\testapps\mfa\tools\inject-portal-demo.mjs --help`. The page control is a
  developer demo, not production portal support. Both paths use the package-targeted
  deep link, keep activation in memory, require explicit confirmation, and call
  the same MSAL API. Return to the original browser tab manually.
* **Open setup in this app** / **Open setup in browser** instead use a controlled
  loopback page after staging fresh native input. Its one-time link carries a
  page ticket, not activation parameters. Confirm natively. **Return to setup page**
  and **Clear setup page** only affect observation; clearing does not undo enrollment.
  Cleartext is allowed only for `127.0.0.1`; remote service and portal traffic use TLS.

## Boundaries

Use FCM **data messages**, including for validation. A Firebase-rendered
notification-plus-data message is not a host-issued request tap. UI and FCM
use the same default-process manager; validation is never queued behind enrollment
or token update. The service callback launches process-lifetime work, not a
guaranteed background job. Keep the app reachable, especially during enrollment
and rotation. Process death can lose enrollment observation and Android can delay
delivery. Do not infer completion from an old account row, reinstall or replay
an uncertain submission.

`UPDATE_UNCERTAIN` blocks automatic and manual token-update replay, including after
a process restart. Consult the service owner before recovery. Unsupported policies
do not produce a deny-only session; do not bypass policy to demonstrate a pass.
Use supported commercial-cloud endpoints. Have the owner reconcile remote methods
before clearing local data. Record only build
and APK hashes, anonymized counts, fixed status labels and independent hosted
outcomes. **Build/unit-test success is not live device, rotation or browser evidence.**
