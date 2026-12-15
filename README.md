# Hailbell for Android

In-app support chat and push notifications for Android 7 (API 24) and later, in Kotlin and Jetpack Compose. Customers write from a native chat screen inside your app; you answer from the [Hailbell](https://hailbell.com) dashboard, Discord or Telegram, and your reply reaches them live or as a push notification. It mirrors the iOS SDK: the same API names, the same screens and the same server.

When the support AI hands a chat to your team while nobody is around, the chat shows a reply time card saying when to expect a reply, in the customer's own time, with a button to turn on notifications. The card arrived in 1.3.0; earlier versions show the same words as a normal message.

## Install

The library is published through [JitPack](https://jitpack.io/#vidursaini/hailbell-android). Add the JitPack repository in `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}
```

Then the dependency in the app's `build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.github.vidursaini:hailbell-android:1.2.0")
}
```

Requirements:

- minSdk 24, compileSdk 36 or later, Java 17.
- The library brings OkHttp, Coil, Compose and `lifecycle-process`. A review card's button opens your Play Store listing.
- It has no Firebase dependency. The app passes FCM tokens and messages in.
- Its manifest adds `INTERNET`, `POST_NOTIFICATIONS` and the chat activity, and Gradle merges them.

## Quick start

1. Create an app at [app.hailbell.com](https://app.hailbell.com) with platform Android. Copy its **App ID** (`app_...`). The App ID is public and belongs in your code. For push, enter the Firebase project ID from your `google-services.json` in the dashboard's push settings.
2. Configure once in `Application.onCreate()`, then open the chat from a button:

```kotlin
import com.hailbell.Hailbell

Hailbell.configure(this, "app_XXXXXXXX")
Hailbell.setMetadata(mapOf("plan" to "free"))   // shown beside the chat in the dashboard

// A "Chat with us" button
Hailbell.open(activity)
```

3. For replies as push notifications, pass FCM tokens and messages from your `FirebaseMessagingService`:

```kotlin
class SupportPushService : FirebaseMessagingService() {
    override fun onNewToken(token: String) = Hailbell.setPushToken(token)
    override fun onMessageReceived(message: RemoteMessage) {
        val handled = HailbellPush.handleMessage(this, message.data, message.notification?.title, message.notification?.body)
        if (!handled) {
            // your own pushes
        }
    }
}
```

Pass every message to `handleMessage`. Campaign pushes and pushes about a request are data-only and the SDK shows them itself, and some Hailbell data messages are silent checks that must show nothing.

4. On sign-out call `Hailbell.reset()`. When a user deletes their account, call `Hailbell.deleteData()` and stop if it throws.

The full guide, with entry points, signed-in users, offers, the Play data safety answers and a checklist, is at [hailbell.com/docs](https://hailbell.com/docs). AI coding agents can install the Hailbell skill from `https://hailbell.com/skills/hailbell/SKILL.md`.

## Hailbell

| API | Use |
| --- | --- |
| `Hailbell.configure(context, appId, baseUrl)` | Call once in `Application.onCreate()`. Also creates the reply notification channel. |
| `Hailbell.open(activity)` | Opens the chat as a full-height sheet in its own activity. With Requests on, it opens the screen the dashboard puts first. |
| `Hailbell.open(activity, HailbellSurface.REQUESTS)`, `HailbellSurface.CHAT` | 1.7.0. Opens one screen directly: the Requests board or the chat. |
| `HailbellRequests(modifier)` | 1.7.0. The Requests board as a composable, for a tab of your own. |
| `Hailbell.unreadCount: StateFlow<Int>` | Replies not yet read; use it for a badge. |
| `Hailbell.teamPhoto: Bitmap?` | Deprecated: set the photo in the dashboard. A bundled photo shows only until the chat hears from Hailbell, and never once the dashboard signs replies as the team, turns photos off or sets a photo for this app. |
| `Hailbell.identify(userId, name, email, identityToken)` | Who the user is. Only `identityToken`, an HS256 JWT signed with the app's identity secret, links the chat across devices. |
| `Hailbell.identify(name, email) { firebaseIdToken }` | For apps on Firebase Auth: the lambda returns the current ID token. Hailbell verifies it and uses the Firebase uid as the user id. |
| `Hailbell.asksForNotifications` | Default true. After the first message, the chat offers to turn on notifications if they're off. |
| `Hailbell.darkMode` | Set true for an always-dark app (or false for an always-light one) so Hailbell's screens match it. Default null: from 1.9.0 the dashboard's chat design decides when it says Always light or Always dark, and otherwise the screen that opens Hailbell (see [Light or dark, gradient and haptics](#light-or-dark-gradient-and-haptics-190)). Before 1.9.0, null followed the phone. |
| `Hailbell.setMetadata(map)` | Context shown beside the chat, merged with what you sent before. `appVersion`, `os` and `locale` are sent automatically. |
| `Hailbell.track(event, properties)` | A signal shown beside the chat, such as `paywall_decline` or `chat_opened`. |
| `Hailbell.setPaywallPlacements(list)` | The placements an offer can open. |
| `Hailbell.onPaywall` | `(placement, purchased) -> Unit`: open the paywall, and call `purchased()` if they buy. |
| `Hailbell.setPushToken(token)` | The FCM registration token. |
| `Hailbell.setProfile(name, photoUrl)` | 1.10.0. The user's public name and picture, for a Requests board set to *Names and pictures from your app*. See [Usernames and profile pictures](#usernames-and-profile-pictures-1100). |
| `Hailbell.reset()` | On sign-out: clears the identity, the public profile and the cached chat. |
| `Hailbell.shakeToReport` | Default false. When true, shaking the phone opens the bug report screen. |
| `Hailbell.trackScreen(name)` | Remembers the screen the user is on. A bug report carries the last 10. |
| `Hailbell.reportBug(activity)` | Takes a screenshot and opens the bug report screen, for a "Report a problem" button. |
| `Hailbell.log(message)` | Adds a line to the app's log. A bug report carries the last 50, cleaned of secrets. |
| `Hailbell.logRequest(method, url, status)` | Records a failed request (status 0 for no answer, or 400 and up). A bug report carries the last 10. |
| `Hailbell.networkInterceptor` | An OkHttp interceptor that calls `logRequest` for you. |
| `suspend Hailbell.sendMessage(text)` | Sends `text` into the user's chat as their own message without opening the chat, for a "Report this" button. Throws if it can't be sent. |
| `suspend Hailbell.deleteData()` | Deletes the user's chat, images and details from Hailbell. Throws if the server can't be reached. |

`Message`, `Attachment`, `Card` and `BugReport` are public, for apps that read the conversation.

## Requests

**Optional moderation.** When configured, each public post, comment or reply asks whether to share its text (including any personal details) with the named service. The author can request team review or cancel. Older clients go to manual review on moderated boards. Private chat is excluded. No provider key goes in your app. [Set up moderation](https://hailbell.com/docs#request-moderation).

From 1.7.0 your app can have a Requests board: a public list where users post feature requests, upvote them and comment, and your team answers with a Team badge and moves each request through a status (In review, Planned, In progress, Completed). It is the same native Compose as the chat, in the customer's language, with reporting and hiding built in.

You turn it on in the Hailbell dashboard, per app, and pick which screen opens first: the board (with a button to the chat), the chat (with a button to the board), or the board only. `Hailbell.open(activity)` follows that choice, so an app that already calls `open` gets the board without a code change once it ships with 1.7.0. A chat-only app needs no change either: `open` keeps showing the chat as a sheet, exactly as before.

To open one screen whatever the dashboard puts first:

```kotlin
Hailbell.open(activity, HailbellSurface.REQUESTS)   // the board
Hailbell.open(activity, HailbellSurface.CHAT)       // the chat
```

If the dashboard has that screen off, the one that is on opens instead. With Requests on, the screen is full screen in its own activity, `com.hailbell.RequestsActivity`, which the library's manifest declares for you.

**Post anonymously (1.9.0).** When the board shows first names, the new-request form has a *Post anonymously* switch for a user whose name Hailbell knows. It starts off, says "Shown as Emma" or "Your name won't be shown" under it, and the choice is remembered on the phone. Other users see no name on that request or on its author's own comments under it. Your team still sees who posted it, marked *Posted anonymously* in the dashboard. It needs no code.

### Usernames and profile pictures (1.10.0)

If people have a public name and a picture in your app, such as "Night Owl 42" with an avatar, the board can show those instead of a first name. Pick **Names and pictures from your app** under *Names on posts* in the board's settings in the dashboard, and tell Hailbell who the person is:

```kotlin
Hailbell.setProfile("Night Owl 42", "https://cdn.example.com/avatars/42.png")
```

- **What to pass.** The name other users know them by (up to 40 characters) and the address of their picture. The picture must be a public `https` address of at most 500 characters; anything else counts as no picture. The phone loads it straight from that address, and Hailbell never fetches or stores it. Everyone on the board can see both, so pass only what is already public in your app.
- **When to call it.** Whenever you know them: before or after `identify`, at every launch, signed in or not. It is kept on the phone, and the same values again do nothing. `null` clears that field, and `setProfile(null, null)` removes the profile.
- **What shows.** A round picture before the name on their requests and comments, and "Shown as Night Owl 42" with the picture in the new-request form. Someone without a profile shows their first name (Emma), and a picture that fails to load leaves the name alone. A username made up only of your app's name and words like admin, support or team is not shown: that person shows their first name instead.
- **Post anonymously still works.** The switch in the new-request form hides both the name and the picture on that request and on its author's comments under it.
- **Two rules.** Call `Hailbell.reset()` at sign-out, and call `setProfile` after `identify` whenever the signed-in user changes. `reset()`, `deleteData()` and an `identify` for a different person forget the profile on the phone and send nothing, so what Hailbell holds changes only when you call `setProfile` with the next person's name and picture. If your app signs users in with a plain user id (no identity token or Firebase), Hailbell knows one person per install: when the user id changes and you set no profile for the new person, Hailbell takes the last person's name and picture off.

A request or comment keeps the name and picture it was posted with. Users on an older version of your app see first names and no pictures.

### Pushes about a request

From 1.8.0 your users hear about their requests by push: the team commented or changed the status, someone replied to their comment, or a request they voted for was completed. You turn these on and off per app in the dashboard, with the board's other settings. They arrive through the `handleMessage` call you already have and show on the same channel as chat replies; two pushes about one request replace each other. There is nothing to add to your app.

A tap opens the board on that request, with the board's list one step back and your app behind it:

- With the app closed, the tap starts the app, and the request opens over it once Hailbell's session has started, so it opens for the person who is signed in. Call `Hailbell.configure` (and `identify`) in `Application.onCreate` as usual. The wait is four seconds at most: with a slow or failed connection the request screen opens anyway and offers a retry.
- With the app open or in the background, it opens at once. A Requests screen that is already up comes to the front and moves to that request instead of a second one opening, and a chat sheet that is up closes. Screens your app opened above the Requests screen, such as a paywall, are not closed: they stay under the request, and going back from the board returns to them.
- If the request was deleted meanwhile, the board's list opens with a line saying it is no longer available.
- If Requests is off for the app, the tap does what any Hailbell push does: it opens the push's link if it has one, and your app otherwise. The chat does not open.
- A tap that is still waiting opens nothing once another person takes over the app: `Hailbell.reset()` with someone signed in, `deleteData()`, or `identify` for another account. The same rules as on iOS: `identify` for the user who is already signed in (or the first sign-in on the install) keeps the tap, and so does a `reset()` while nobody is signed in, so an app may call either at every start. Two Firebase users are told apart when the session answers.
- A tap that could not open within a minute is dropped, for an app that calls `Hailbell.configure` only after its own sign-in screen.

An app that draws Hailbell's notifications itself passes the tapped push's data to `HailbellPush.handleTap(context, data)` for the same result. One tap reported twice within two seconds opens once, for a request and for a campaign (one open is counted). Call `handleTap` from the activity the tapped notification opened, or while your app is in front: Android does not let an app in the background start a screen (Android 10 and later, stricter from 12), so a call from a service or a broadcast receiver there opens nothing, and Android reports no error.

To give the board a tab of its own, place the `HailbellRequests()` composable in that tab. It keeps its own screens (the board, a request, a new request, the chat) inside the space you give it, so your bottom bar stays in view, and the system back button steps back through them:

```kotlin
when (tab) {
    Tab.Requests -> HailbellRequests(Modifier.fillMaxSize())
    // your other tabs
}
```

## Light or dark, gradient and haptics (1.9.0)

None of this needs code: update the library, and the dashboard's chat design does the rest.

**One look while a screen is open.** The chat, the Requests board and the bug report stay light or dark for as long as they are up. The order: `Hailbell.darkMode` when your code sets it, else the dashboard's **Chat design › Light and dark** when it says *Always light* or *Always dark*, else the look of the activity that opened Hailbell, read at that moment: the phone's setting, or your app's own night mode. So an app that is dark through its own night mode gets dark Hailbell screens without setting anything in code. A screen opened from a notification tap has no activity under it, and takes the look your app last opened Hailbell with. On a fresh install with *Always light* or *Always dark* in the dashboard, the first open can change look once, when the first session answers.

**App background (1.12.0).** Native iOS and Android SDKs 1.12.0 let apps supply their own decorative background for chat and Requests. Set Hailbell.supportBackground before opening support. The callback receives the resolved dark-mode flag. Clear it to use the dashboard background again. Use a full-size view without controls and avoid capturing a screen or activity.

`Hailbell.supportBackground = { dark -> MyBackground(dark) }`

**Gradient background.** In the dashboard's **Chat design › Colors**, *Gradient to* (a second color) and *Gradient direction* under *Chat background* make the background a gradient, for light and for dark. The chat and every Requests screen paint it behind their content, bars included. Text colors follow light or dark mode, not the gradient, so keep both colors light in the light palette and dark in the dark one.

**Haptics.** The controls of the chat and Requests screens give a small tap, a vote that lands a slightly stronger one, and a request that is posted or refused its own pattern. They use the view's haptic feedback, so your app needs no vibrate permission, and the phone's touch feedback setting decides whether anything is felt.

## Bug reports

Bug reports are opt-in. Turn on shake to report, name your screens, and add a "Report a problem" button if you like:

```kotlin
Hailbell.shakeToReport = true          // shaking the phone opens the report screen
Hailbell.trackScreen("Settings")       // call when each screen appears
Hailbell.reportBug(activity)           // for a "Report a problem" button
Hailbell.log("Restore tapped")         // a line for the report's log
```

The report screen shows a screenshot of the current screen, which the user can mark up with their finger or remove, and a box for what went wrong. When they tap Send, the report carries the screenshot, their text, the app version and build, the device model, the Android version, the language and the last 10 screens from `trackScreen`. It lands in the normal chat inbox, tagged as a bug report, and the inbox has a Bugs filter. There is no session replay, and nothing is captured or sent until the user taps Send. The accelerometer is only used while `shakeToReport` is on and the app is on screen.

Reports can also carry the app's own log and its failed network requests, so you can see what went wrong without asking. Both are opt-in and kept in memory only, on the phone, until the user sends a report:

```kotlin
Hailbell.log("Restore tapped")                                   // keeps the last 50 lines
Hailbell.logRequest("POST", "https://api.example.com/v1/receipt", 422)  // keeps the last 10 failures

// Or let OkHttp record failed requests for you:
val client = OkHttpClient.Builder().addInterceptor(Hailbell.networkInterceptor).build()
```

`logRequest` ignores requests that worked. A failed one is status 400 or more, or 0 when there was no answer (offline, timed out); the interceptor records those and passes the error on. Only the method, the address and the status are kept, never bodies or headers. Before anything is kept, addresses lose their query strings and secret-looking parts (emails, tokens, long ids), and log lines lose passwords, tokens, keys and "Bearer" values. The server runs the same cleanup again.

A teammate (from the dashboard, Discord, Telegram or Slack) or the support AI can also ask for a report in the chat: the customer sees a "Send a bug report" button, which opens the report screen without a screenshot, since a screenshot of the chat would show nothing useful. They can add one from their photos with "Add a screenshot".

## HailbellPush

| API | Use |
| --- | --- |
| `handleMessage(context, data, title, body): Boolean` | Call from `FirebaseMessagingService.onMessageReceived`. Shows a reply that arrived with the app open, unless the chat is on screen. Returns false for pushes that aren't Hailbell's. |
| `handleTap(context, data): Boolean` | 1.8.0. Only for an app that shows Hailbell's pushes with its own code, or whose notification library hands it the taps: call it with the tapped push's data, from an activity or while the app is in front. Opens the request for a push about a request (with the app's board off: the push's link, else the app), the link for a campaign, the chat for a reply. Returns false for pushes that aren't Hailbell's, and for data whose `hb` can't be read. Notifications that `handleMessage` showed need no call. |
| `isHailbell(data)` | True when an FCM data map came from Hailbell. |
| `canNotify(context)` | Whether notifications are allowed for the app and the reply channel. |
| `setTags(map)` | Key/value data for segments; `null` removes a tag. |
| `setMarketing(enabled)` / `optOut()` | Promotional opt-in, or stop all pushes to this device. |
| `offersChannel` | The channel for campaign pushes. Set it before `Hailbell.configure` to reuse a channel your app already has. |

## Files

| File | What it holds |
| --- | --- |
| `Hailbell.kt` | Public entry point, session and retry |
| `Client.kt`, `Models.kt` | HTTP client, install id, public models |
| `ChatModel.kt` | Chat state: cache, paging, sending, uploads, ticks, typing, presence, cards, the WebSocket |
| `ChatActivity.kt`, `ChatScreen.kt` | The sheet and the chat screen, with the header |
| `MessageRow.kt`, `Components.kt`, `Topics.kt`, `Composer.kt` | Bubbles, cards, avatars, topics, ticks and the composer |
| `ChatTheme.kt` | Colours from the dashboard's Chat design |
| `ImageEncoder.kt` | Photo resizing to JPEG under 1.4 MB |
| `VideoEncoder.kt`, `VideoViews.kt` | Video compression with Media3 Transformer, the video tile and the full-screen player |
| `NotifyAsk.kt`, `Push.kt` | The notification offer, the reply channel and `HailbellPush` |
| `Campaigns.kt`, `PushTaps.kt` | Campaign and request pushes: showing them, and what a tap opens |
| `BugReports.kt`, `BugReportActivity.kt` | Tracked screens, shake detection, the screenshot and the report screen with markup |
| `L10n.kt` | The chat's own words in 14 languages |

## Building from source

`./gradlew :hailbell:assembleRelease` builds the library with JDK 17 or later and the Android SDK. `./gradlew :hailbell:testReleaseUnitTest` runs the unit tests.

## Videos

When Hailbell allows videos for the app (the session answer carries `videos`), the composer's photo picker also offers videos, one per message. Screen recordings of a bug are the main use. The SDK checks the length first (2 minutes by default), then compresses the video on the phone with AndroidX Media3 Transformer: H.264 at most 1280 pixels on the long side, at most 30 frames a second, AAC audio at 64 kbps, and a bitrate of `min(1.5 Mbps, 18 MB × 8 / seconds − 64 kbps)`, so even the longest video stays under the 20 MB cap. "Preparing video…" shows while it compresses; removing the video from the field cancels it. A failed send retries without compressing or uploading the video again.

Videos show in the chat as a tile with the first frame, a play button and the length, and play full screen in ExoPlayer. Hailbell deletes videos after 30 days, and the tile then reads "Video no longer available". `Attachment.isVideo`, `duration`, `size` and `expired` describe a video in apps that read the conversation. Media3 adds about 1.5 MB to the app before R8 shrinking. No permission is needed: the system photo picker grants access to the one video picked.

## Edited and deleted replies

Your team can edit or delete a reply after sending it (dashboard). The chat shows the new wording, with "Edited" under it when the customer had already read the old one, and "This message was deleted" in place of a deleted reply, in the customer's language. Both arrived in 1.4.0; earlier versions show the new wording without the label, and a deleted reply as that line in English. `Message.edited` and `Message.deleted` carry the two flags. Nothing to set up.

## Support and license

Questions: hello@hailbell.com, or the chat on [hailbell.com](https://hailbell.com).

MIT. See [LICENSE](LICENSE).
