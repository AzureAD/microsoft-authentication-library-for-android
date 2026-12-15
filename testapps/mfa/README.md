<!-- Copyright (c) Microsoft Corporation. Licensed under the MIT License. -->
# MFA PoC - Live

This debug-only Android app handles enrollment and explicit sign-in decisions through
the **local `:msal` project**. It does not sign in to a relying app or issue its token.
Use a separate browser to verify that the *same* sign-in reached the protected page
after approval, or was rejected after denial.

The host descends from phase 1 (`c8574352d`), live same-device (`2a71d22f3`),
retained portal (`f029171f1`) and deep-link-only (`3fb5081d8a8acca1b6b4232942a804e1f9983ece`).
The deep-link POC recorded a tester-confirmed live pass. That was the **old client**;
it is not a pass for this port. The deletion/compatibility work is not used.
The experimental MFA sources, consumer rules and SDK dependencies here match
[the SDK revision](https://github.com/AzureAD/microsoft-authentication-library-for-android/commit/6bc7d60aa3c88d15695aa90c60ea4fdb52c169bd)
from AzureAD/microsoft-authentication-library-for-android#2653. There is no runtime
standalone `:mfa` dependency, mock mode, policy override or alternative transport.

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
   and the configured repository feeds. Do not change feed or certificate validation.
3. Check `git check-ignore testapps/mfa/src/live/google-services.json` **before** placing
   the approved Firebase Android *client* file at `testapps\mfa\src\live\google-services.json`.
   It must match the installed package. Never commit it, a signing key, service-account
   file, activation input or capture of a live request. Without the file the app builds
   but reports **Firebase setup required**; it cannot complete live enrollment.

```powershell
.\gradlew.bat :testapps:mfa:assembleLiveDebug :testapps:mfa:testLiveDebugUnitTest
.\gradlew.bat :msal:testLocalDebugUnitTest --tests 'com.microsoft.identity.nativeauth.mfa.*'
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

| Action on phone | What to check |
|---|---|
| **Allow visible notifications** (Android 13+); check **MFA sign-in requests** channel | Permission affects tray visibility, not token acquisition or guaranteed delivery. Wait for `UPDATE_COMPLETE` before enrolling. **Retry push setup** reacquires the real token after a setup problem; a token alone does not prove service routing. |
| **Add work or school account** → **Paste activation QR text (not a camera scanner)** → **Register QR text** | Paste fresh decoded QR text; tap once and keep the app foregrounded for the validation data push. `REGISTERED` and a listed account require SDK completion. Verify the registration in the hosted setup. |
| **Activation code** + **Activation URL** → **Register manual activation** | Use a separate clean assignment with a fresh pair. Inputs clear; validation must arrive independently while enrollment waits. No camera scan, injected validation or automatic replay. |
| Start a fresh sign-in in another browser. Under **Pending sign-ins**, enter **Number shown in your browser** and tap **Approve** | `DELIVERY_PROCESSED (1)` identifies delivery, not a pull. Check the foreground account. `APPROVED` acknowledges only the decision. Verify the original browser reached the expected page. |
| On another attempt tap **Refresh accounts / pull requests** → **Deny** | `PULL_COMPLETE` is a successful pull, including an empty one. `DENIED` needs no number. Verify the original browser rejected access. A read/pull error is not an empty success. |
| With multiple requests, rotate or background the app and tap one request’s notification | `TAP_PROCESSED (1)` and **Opened from notification** identify a fresh fetch for that request. The tray contains no account, number or decision button. Test process restart by retaining app data and the notification, **not** force-stop or clear data. No decision or number is restored. |
| Rotate the real FCM token using the owner-approved in-place procedure | `CHANGED_TOKEN_UPDATE_COMPLETE` requires a changed token observed within this process **and** successful SDK update. Across restart, token comparison is unavailable. Verify the same method gets a new real sign-in without pulling or reenrollment. |

Try missing input, a service-rejected number, duplicate delivery, offline pull
and two provisioned accounts only on fresh owner-approved attempts. Account
association uses the SDK registration ID; duplicate requests use their GUID.
Only `INVALID_CODE` allows correction on the same row. An expired/replay-blocked
request is discarded. A general failure is **not** denial or permission to
retry, switch decisions or downgrade to ordinary approval. A submitted decision's
durable replay guard and encrypted method state belong to MSAL, not the UI.

## Same-device options retained from the host

* **Open Entra in WebView** uses a separate sign-in session. On the supported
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
Use supported commercial-cloud endpoints. This port has no Graph cleanup; have
the owner reconcile remote methods before clearing local data. Record only build
and APK hashes, anonymized counts, fixed status labels and independent hosted
outcomes. **Build/unit-test success is not live device, rotation or browser evidence.**
