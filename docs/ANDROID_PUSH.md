# Can FossSlack use Slack’s Android push notifications?

**Yes, with direct password sign-in on a compatible workspace.** Slack accepted FossSlack’s own Android registration and returned a real test message through Google Play services on Android 14. This is an opt-in feature. It needs no relay server, bundled Firebase SDK or separate Slack app installation. Slack’s mobile interfaces are undocumented and can change.

## Try it on your phone

1. Enter your workspace, email and password in FossSlack. Tap **Sign in with password**. If Slack asks for a verification code, enter it in FossSlack and tap **Verify**. If you have an older web session, use **Profile → Switch account** to sign in again. Slack rejected the web session with `not_allowed_token_type` during live testing. For passwordless login, SSO or a challenge that requires Slack’s website, use the web flow and the existing alert modes.
2. Use **Auto** availability for the lowest background activity. If you use microG, enable device registration and cloud messaging.
3. In **⋮ → Settings**, enable **Message notifications**, grant Android notification permission and switch on **Cloud messaging (FCM)**. Wait for **FCM connected**. Your current checks continue until verification succeeds. Choose Periodic checks or Live connection at any time.
4. Tap **Test FCM in 10 seconds** and lock your phone. A short foreground service waits ten seconds and requests a fresh targeted test without replacing the registration. The **FCM test received** notification uses the same Android channel as messages. The progress notification alone does not establish delivery. Check Settings for errors or a timeout. No channel, DM, slash command or reminder is needed.
5. For a separate check of workspace message delivery, put the phone to sleep and ask a consenting tester to send you a DM. Slack’s mobile notification schedule and activity on other devices can suppress ordinary messages even when the test works.

## What happens when the app is closed?

The Android receiver can start a new process when a push arrives. After a reboot, [unlock the phone once](https://developer.android.com/privacy-and-security/direct-boot) to make the encrypted account available. You can leave the FossSlack window closed. Android’s [Force stop](https://developer.android.com/about/versions/15/behavior-changes-all#enhanced-stop-states) explicitly stops the package until you interact with it again. Reopen FossSlack after using that control.

Delivery time depends on Slack, the network and Android. [High-priority messages can wake a sleeping phone](https://firebase.google.com/docs/cloud-messaging/android-message-priority). Android can defer lower-priority work during Doze. FossSlack fetches the message from Slack before displaying an alert.

**Privacy.** Slack receives a token for the installation, a random device identifier, the FossSlack client description and work profile information. Google can process Slack’s notification payload, which may contain message details. Android enforces the sender permission. FossSlack checks the sender number and workspace. Validated channel and thread identifiers can prioritize a joined conversation before the unread count updates. Alerts are built from Slack’s authenticated inbox and history. The app keeps the registration encrypted under Android Keystore and separate from saved sign-in entries. Disabling alerts, switching accounts or signing out discards it locally and attempts to deregister the old destination. Network or session errors may prevent remote cleanup.

## How FossSlack handles delivery

FossSlack requests a registration token for its own package using Slack’s public sender number. This interface is [deprecated in favor of Firebase installation IDs](https://firebase.google.com/docs/cloud-messaging/migrate/tokens-to-fids) and may stop working. The app uses its own Android identity and no copied API keys. The Slack session stays between FossSlack and Slack.

The client uses `push.add` to register the installation, then sends a random challenge in the message field of a targeted `push.test`. It waits up to 20 seconds after the response. On the tested workspace, Slack delivered a `type=test` push with the challenge echoed in `message`. FossSlack requires an exact match when the response has no test ID. If Slack supplies a test ID in the response, the push must carry the same ID. Pushes with a test ID require a successful `push.ack` before activation. A push may arrive before the HTTP response. Both the HTTP request and the delivery check have to succeed.

After verification, the protected receiver uses [goAsync](https://developer.android.com/reference/android/content/BroadcastReceiver#goAsync()) to start the authenticated read during the short network access window Android gives a high-priority FCM delivery. The receiver releases the broadcast within six seconds. A slow or retryable request falls back to a network job, expedited where available. Android may defer this job. A separate recovery job checks for missed top-level DMs and mentions about every 15 minutes and checks the provider token daily. A new token triggers a new verification. The existing per-room cursors suppress duplicates and respect mutes. Cold starts defer network requests until there is work. Thread-only replies can be missed. **Active** still needs a continuous Slack connection and a wake lock.

## What the Android APK shows

This is a static inspection of `com.Slack` 26.12.30.0 (version code 90016512), obtained from [APKPure](https://apkpure.net/slack/com.Slack/download). Android’s `apksigner` verified the base APK’s v3 signature. The signing certificate matches [Slack’s published fingerprints](https://slack.com/.well-known/assetlinks.json) for `com.Slack`. The base APK’s SHA-256 was `2a570d3c057760b210d8c5d76e266d35146c20ae8ad4030dfaf83bfbc09e2662`.

1. **Get a delivery address.** The manifest assigns Firebase messaging events to `SlackFirebaseMessagingService`. Its `onNewToken` callback passes the Firebase Cloud Messaging (FCM) token to `PushTokenUpdaterImpl`, which stores it and schedules registration per workspace.
2. **Associate the phone with a workspace.** `AuthedPushApiImpl.pushAdd` fetches the workspace’s Slack token. The `PushApi.add` interface declares a form-encoded POST to `push.add` with separate Slack and Firebase tokens (`token` and `push_token`). The client also supplies an app identifier, device ID, user-agent description, notification settings, payload version and work profile information.
3. **Check delivery.** The app’s diagnostics distinguish a failed `push.add`, a failed `push.test` and a successful `push.test` with no message received within ten seconds. The receiving service reads the workspace and test ID and initiates an acknowledgement through `push.ack`. The API also declares `push.remove` for deregistration.

## Where the Slack authorization comes from

The inspected app uses the Slack account credential it received during sign-in. There is no separate Slack login in the Firebase callback.

- **Sign-in.** `SignInRepositoryImpl.handleSignInResponse` reads the Slack account token from the sign-in response, updates the account and queues push registration. The APK’s manifest declares no `android.accounts.AccountAuthenticator` through which another app could request a Slack session.
- **Registration.** `AuthedPushApiImpl.pushAdd` calls `AuthTokenFetcherImpl.fetchByTeamId` to resolve the account credential for the workspace. It passes the FCM address separately. Getting a fresh FCM token leaves the Slack credential unchanged.
- **FossSlack.** [Direct login](../app/src/main/java/io/github/tvk/fossslack/SlackPasswordLogin.kt) checks the selected workspace using `auth.findTeam` and submits the credentials to `auth.signin` on Slack over HTTPS. If Slack requests a second factor, pressing **Verify** sends the original credentials with the user-entered code to the same endpoint. The app uses its own user agent. The app validates the user and team with `auth.test` before activating the session. A native session uses bearer authorization and no browser cookie. Web sign-ins keep the existing token and cookie format. Both are stored encrypted, separately from any saved password. Slack accepted the native session for `push.add` and `push.test` in the same workspace where it declined the web session.

## Can Slack tell which app is registering?

**At Slack**, the registration form contains a client identifier and description. Neither proves which APK made the request. The inspected form has no explicit signing certificate or Play Integrity field. Slack can check the type of session it issued. The live test established a token-type restriction. It did not establish whether Slack also checks the APK’s identity. The [public method directory](https://docs.slack.dev/reference/methods/) does not specify a third-party registration contract.

**At Google**, the [Firebase Installations SDK](https://github.com/firebase/firebase-android-sdk/blob/main/firebase-installations/src/main/java/com/google/firebase/installations/remote/FirebaseInstallationServiceClient.java#L443-L456) sends the Android package name and signing certificate fingerprint to Firebase. The same headers appear in the APK’s `FirebaseInstallationServiceClient`. Google supports [optional Android app restrictions](https://docs.cloud.google.com/docs/authentication/api-keys#android). The APK does not reveal Slack’s server-side configuration. [FCM also checks the sender](https://firebase.google.com/docs/cloud-messaging/error-codes#rest). A registration tied only to FossSlack’s own Firebase project would give Slack’s sender a `SENDER_ID_MISMATCH` error.

## What was verified

**Direct password sign-in on Android 14.** Google Play services 23.18.18 returned an address for FossSlack’s debug package. The live test verified the signed-in workspace and member, inbox sync, the Slack WebSocket handshake, push registration and receipt of the matching challenge. The settings screen confirmed verification and the foreground polling listener stopped.

**Closed app after reboot, Android 14.** With cloud messaging verified, we rebooted the emulator, unlocked Android once, left the app closed and confirmed there was no FossSlack process. We put the screen to sleep and forced deep Doze. A Slackbot reminder mentioned the sole member of a private test channel. In an initial run, Android held the network job until Doze ended. With the immediate read, the repeat run measured **0.73 seconds** from the Slack message timestamp to Android queuing the protected FCM broadcast and **4.12 seconds** from that message to the matching notification. Deep Doze remained active. No foreground polling listener or one-shot retry job ran. We verified the marker in Slack and archived the channel. This is one measurement on a debug emulator. Other workspaces and devices may differ.

**Web sign-in on Android 17.** Google Play services 26.11.36 returned an address, but Slack declined registration for the web session in the 0.1.5 build. The background listener stayed active. We have not tested a microG device.

**Live fallback test.** With the Android 17 emulator screen asleep, Slack posted a scheduled mention in a private channel containing only the test user. The signed 0.1.5 build displayed a matching Android notification through its existing polling listener. We verified the message in Slack and archived the channel. This was a real polling delivery.

An Android journey using a simulated provider and Slack API verified the receiver, test acknowledgement, foreground-service shutdown, job scheduling, authenticated message selection and duplicate suppression. That exercise used synthetic events.

## What microG changes

microG [implements FCM](https://github.com/microg/GmsCore/wiki/Implementation-Status). Its [network documentation](https://github.com/microg/GmsCore/wiki/Google-Network-Connections) explains why push requires device registration and communication with Google. Enabling these services can provide the delivery mechanism. Slack still needs a way to address the recipient.

For a Google-free setup, leave cloud messaging off and choose regular background checks or Real-time alerts. The latter trades battery life for a continuously connected Slack socket, a partial wake lock and a warning after a sustained disconnect.
