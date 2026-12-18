# Can FossSlack use Slack’s Android push notifications?

**There is no documented way to register a FossSlack installation for Slack’s mobile pushes using a Slack web session.** FossSlack connects directly to Slack and works without a separate server. Installing Google Play services or enabling cloud messaging in microG does not change the delivery mode.

## What the official app does

1. Slack [lists Firebase Messaging in its Android libraries](https://slack.com/libs/android) and [requires Google Play services for Android notifications](https://slack.com/help/articles/360001559367-Troubleshoot-Slack-notifications). In the [FCM architecture](https://firebase.google.com/docs/cloud-messaging/fcm-architecture), an installation registers with Firebase Cloud Messaging and receives a token. The app’s backend needs to associate that destination with the right recipient.
2. Slack describes [its server-side notification pipeline](https://slack.engineering/tracing-notifications/). Slack processes events, queues notifications and routes them through its push service. The phone can receive a push without each app maintaining its own Slack connection.
3. [FCM ties a registration to authorized senders](https://firebase.google.com/docs/cloud-messaging/error-codes#rest). A token for FossSlack’s own Firebase project would not make Slack’s backend send to that installation. A successful Slack web login identifies the user but does not establish that association.

The [public Slack methods](https://docs.slack.dev/reference/methods/) reviewed for this release did not expose a third-party registration flow. Slack’s [browser notification instructions](https://slack.com/help/articles/360001559367-Troubleshoot-Slack-notifications) also require the workspace to be open. The official client’s exact private registration request, payload and device checks have not been verified.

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
