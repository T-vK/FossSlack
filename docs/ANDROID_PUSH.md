# Can FossSlack use Slack’s Android push notifications?

**Slack’s Android app registers for push with `push.add`. Whether this works with FossSlack’s web session and independently signed app is untested.** FossSlack currently uses a direct Slack connection and polling. Installing Google Play services or enabling cloud messaging in microG does not change the delivery mode.

## What the Android APK shows

This is a static inspection of `com.Slack` 26.12.30.0 (version code 90016512), obtained from [APKPure](https://apkpure.net/slack/com.Slack/download). Android’s `apksigner` verified the base APK’s v3 signature. The signing certificate matches [Slack’s published fingerprints](https://slack.com/.well-known/assetlinks.json) for `com.Slack`. The base APK’s SHA-256 was `2a570d3c057760b210d8c5d76e266d35146c20ae8ad4030dfaf83bfbc09e2662`.

1. **Get a delivery address.** The manifest assigns Firebase messaging events to `SlackFirebaseMessagingService`. Its `onNewToken` callback passes the Firebase Cloud Messaging (FCM) token to `PushTokenUpdaterImpl`, which stores it and schedules registration per workspace.
2. **Associate the phone with a workspace.** `AuthedPushApiImpl.pushAdd` fetches the workspace’s Slack token. The `PushApi.add` interface declares a form-encoded POST to `push.add` with separate Slack and Firebase tokens (`token` and `push_token`). The client also supplies an app identifier, device ID, user-agent description, notification settings, payload version and work profile information.
3. **Check delivery.** The app’s diagnostics distinguish a failed `push.add`, a failed `push.test` and a successful `push.test` with no message received within ten seconds. The receiving service reads the workspace and test ID and initiates an acknowledgement through `push.ack`. The API also declares `push.remove` for deregistration.

## Can Slack tell which app is registering?

**At Slack**, the registration form contains a client identifier and description. Neither proves which APK made the request. The inspected form has no explicit signing certificate or Play Integrity field. Slack issued the user session and could distinguish web sessions from native sessions on its servers. Static inspection cannot tell us whether Slack applies that check, accepts a web session for this method or performs additional checks outside the form. The [public method directory](https://docs.slack.dev/reference/methods/) does not specify a third-party registration contract.

**At Google**, the [Firebase Installations SDK](https://github.com/firebase/firebase-android-sdk/blob/main/firebase-installations/src/main/java/com/google/firebase/installations/remote/FirebaseInstallationServiceClient.java#L443-L456) sends the Android package name and signing certificate fingerprint to Firebase. The same headers appear in the APK’s `FirebaseInstallationServiceClient`. Google supports [optional Android app restrictions](https://docs.cloud.google.com/docs/authentication/api-keys#android). The APK does not reveal Slack’s server-side configuration. [FCM also checks the sender](https://firebase.google.com/docs/cloud-messaging/error-codes#rest). A registration tied only to FossSlack’s own Firebase project would give Slack’s sender a `SENDER_ID_MISMATCH` error.

**What would settle it?** A server-free implementation needs an FCM registration that Slack’s [push service](https://slack.engineering/tracing-notifications/) is authorized to address. On an independently signed FossSlack build, verify workspace registration and receipt of a matching test push with the Slack socket and polling stopped. Repeat with Play services and microG, then check token renewal and removal on sign-out. Until those checks pass, keep the direct connection and polling available. No live registration or delivery test was performed during this APK inspection.

## What microG changes

microG [implements FCM](https://github.com/microg/GmsCore/wiki/Implementation-Status). Its [network documentation](https://github.com/microg/GmsCore/wiki/Google-Network-Connections) explains why push requires device registration and communication with Google. Enabling these services can provide the delivery mechanism. Slack still needs a way to address the recipient.

## Options on this phone

| Goal | Settings | Trade-off |
| --- | --- | --- |
| Lower background usage with alerts | Auto and Background alerts, with Real-time alerts off | Checks roughly every 15 seconds. Android may defer checks during sleep. |
| Faster alerts | Enable Real-time alerts | Keeps a Slack connection and a partial wake lock in the background. Periodic checks catch up after missed events. |
| No background listener | Auto or Away with both alert options off | New messages load when the app is open. |

**Active** keeps the connection and wake lock even if message alerts are off. It sends a presence signal every 20–25 seconds. Push alone could not remove this cost while preserving that behavior.

## What an optional relay would require

This design is outside the current app. A workspace would need to authorize a separate Slack app for the [Events API](https://docs.slack.dev/apis/events-api/). A user would need to grant the relevant [message history scopes](https://docs.slack.dev/reference/events/message/) for the conversations they want covered. Bot events alone cannot mirror a user’s inbox. An always-on service could use [Socket Mode](https://docs.slack.dev/apis/events-api/using-socket-mode/) to receive those events over an outbound connection.

The service would see the subscribed Slack events, including message content. It could filter them and send an encrypted wake-up with conversation and message identifiers through [UnifiedPush’s embedded FCM distributor](https://unifiedpush.org/kdoc/embedded_fcm_distributor/) using signed Web Push. The Slack web session would stay on the phone, which would fetch the message from Slack and apply the existing duplicate and read checks.

Such a mode would need explicit opt-in, authenticated device pairing, token renewal, revocation on sign-out and a successful test notification before suspending background polling. Keep polling selectable and restore it if registration or service health fails. Delivery through both Play services and microG would need device tests. FossSlack ships without this relay, registration code or Firebase SDK.
