# Pug Android SDK

Open-source product analytics SDK for Android, from [Pug](https://pug.sh): a native Kotlin SDK with
event tracking, identity, sessions, consent, and batched delivery that survives restarts and bad
networks.

- `minSdk 21`, usable from Kotlin and Java.
- Runtime dependencies: kotlin-stdlib (2.0.21 or newer) and kotlinx-coroutines-core (1.9.0 or
  newer). No AndroidX, no OkHttp, no protobuf runtime.
- Declares only the `INTERNET` permission. No R8 or ProGuard rules needed.

## Install

The SDK is on Maven Central:

```kotlin
// build.gradle.kts
dependencies {
    implementation("sh.pug:android:0.3.0")
}
```

### Upgrading from 0.3.0 or earlier

- Every send now waits for the server's `CheckCompatibility` answer to say it may go out (see
  [Server compatibility](#server-compatibility)). The hosted service serves `CheckCompatibility`,
  so nothing changes there.
- A self-hosted server, and its workers, must first be upgraded to a release that serves
  `CheckCompatibility`, with `/public.protocol.v1.ProtocolService/` routed to it. Against an older
  server this release holds every event and identify, and logs why.
- `Logger` has a new method, `info`. Its default forwards to `debug`, so existing loggers keep
  compiling, Java ones included.
- `signin`, `signup` and `share` have properties now, so from Java they are objects, such as
  `Pug.track(new SignupEvent().method("google"))`, in place of `Pug.track.signup()`. A Kotlin call to
  one of them that passed `extras` by position must name it.

### Upgrading from 0.2.1 or earlier

- Durations go out as durations, which the server stores as seconds, instead of text such as
  `"1.5s"`: the typed methods' `...Ms` arguments and any `Duration` property. A `Duration` trait, or
  one inside a map or list property, is a number of seconds. Filters and charts on the old text do
  not match the new events.
- A self-hosted server and events worker must be at v0.0.65 or later first: an older server drops
  the events that carry a duration (before v0.0.55, their whole batch), and an older events worker
  sends every batch holding one to its dead-letter queue, healthy events included, after the server
  has reported them accepted, so the SDK logs nothing.
- An id starting with `crawler-` is refused like one starting with `cookieless-`, and a stored one
  is discarded, so that user is anonymous until the next `identify`.
- Going back to 0.2.1 drops the queued events that carry a duration.

## Quickstart

Call `Pug.init` once, in `Application.onCreate`:

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Pug.init(this, "your-project-id", Options("pub_your_public_key"))
    }
}
```

Then track from anywhere:

```kotlin
Pug.track("checkout_started", mapOf("cartId" to "c1", "total" to 84.50))
Pug.track.addToCart(productId = "sku-1", price = 9.99, currency = "USD")
Pug.identify("user-42", mapOf("plan" to "pro"))
```

From there the SDK tracks `app_open` and `app_close` as the app comes and goes, a `screen_view`
each time an activity resumes on a different screen, and `app_install` or `app_update` on the first launch of each app version.

Every call returns at once, can be made from any thread, and never throws: calls run in order on one
background thread, and failures are logged rather than raised. The one exception is `Pug.init`,
which throws `IllegalArgumentException` for a blank project id, an API key that is not the project's
public key (`pub_...`), or an endpoint that is not an http(s) URL. Calls made before `Pug.init` are ignored with a warning, and so is a second
`Pug.init` until `Pug.destroy`. `Pug.init` does no disk or network work on the calling thread, so it
is safe on the main thread under StrictMode, and the SDK's connections carry a TrafficStats tag, so
`detectUntaggedSockets` does not report them. The consent getters never wait either; see
[Tracking consent](#tracking-consent).

## Options

```kotlin
Pug.init(
    this,
    "your-project-id",
    Options("pub_your_public_key") {
        debug = BuildConfig.DEBUG
        batchMaxSize = 20
        batchMaxWaitMs = 10_000
        defaultTrackingConsent = TrackingConsent.DENIED
    },
)
```

| Option | Default | |
| ------ | ------- | - |
| `endpoint` | `https://api.pugs.dev` | Base URL of the Pug API. |
| `debug` | `false` | Logs debug messages: each event tracked, sent or dropped, and why. Warnings and errors are always logged. |
| `dryRun` | `false` | Builds and logs events without sending anything; `identify` is not sent either. Consent is unaffected. |
| `batchMaxSize` | `10` | Events go out in requests of up to this many (at most 1000): once that many are queued, or `batchMaxWaitMs` after the first of them. |
| `batchMaxWaitMs` | `5000` | How long the first queued event waits for a full batch. |
| `batchMaxQueueSize` | `1000` | Beyond this many undelivered events, the oldest is dropped. |
| `sessionIdleTimeoutMs` | 30 min | A session ends after this long without events. |
| `sessionMaxDurationMs` | 24 h | A session ends this long after it began. |
| `defaultTrackingConsent` | `GRANTED` | See [Tracking consent](#tracking-consent). |
| `persistTrackingConsent` | `true` | See [Tracking consent](#tracking-consent). |
| `autoOpenCloseEvents` | `true` | Tracks `app_open` and `app_close`, nothing else. |
| `autoScreenViews` | `true` | Tracks a `screen_view` each time an activity resumes on a different screen. |
| `autoInstallEvents` | `true` | Tracks `app_install` and `app_update`. |
| `logger` | Logcat | A `Logger` to receive the SDK's messages instead. |
| `storage` | files | A `Storage` to keep the SDK's state in instead; `MemoryStorage` keeps nothing on the device. |

Each option is set on its own; the ones left out keep their defaults. Nothing here throws: a number
out of range is logged and replaced by its default, and a `batchMaxSize` above 1000 is capped.

## Tracking events

### Custom events

```kotlin
Pug.track("video_shared", mapOf("videoId" to "v1", "network" to "mastodon", "duration" to 31.5))
Pug.track("order_completed", mapOf("orderId" to "o-1"), TrackOptions { immediate = true })
```

An event kind may contain letters, digits, `_`, `.` and `-`; any other kind is dropped with a
warning, and so is `crawler_request`, which the server keeps for crawler collectors. Property values
map as follows:

| Value | Sent as |
| ----- | ------- |
| `String`, `CharSequence`, `Char`, enum (its name) | string, cut to 1024 UTF-8 bytes |
| `Boolean` | boolean |
| `Int`, `Long`, `Short`, `Byte`, `BigInteger`, unsigned integers, `AtomicInteger`, `AtomicLong` | integer; one beyond the signed 64-bit range as a string of its digits |
| `Double`, `Float`, other `Number` | decimal; NaN and infinities are dropped |
| `Date`, `Calendar`, `Instant` (API 26+) | timestamp |
| `kotlin.time.Duration`, `java.time.Duration` (API 26+) | duration, to the nanosecond, which the server stores as seconds |
| `Map`, `Iterable`, arrays | JSON text, with a duration inside as a number of seconds |
| `null` | left out |
| anything else, such as `UUID` or `Uri` | its `toString()`, cut to 1024 UTF-8 bytes; a data class's lists every field |

A key starting with `$` is reserved for auto-properties and dropped with a warning. Properties are
read during the call, so the map can be changed or reused as soon as `track` returns. A self-hosted
server and events worker must be at v0.0.65 or later to accept a duration: an older server drops the
event (before v0.0.55, its whole batch), and an older events worker loses the whole batch.

`TrackOptions { immediate = true }` sends the event on its own right away instead of with the next
batch; if that send fails it joins the queue for a retry. `TrackOptions { timestamp = ... }` sets when
the event happened, in epoch milliseconds, for an event recorded after the fact.

### Well-known events

The events Pug knows, but those it tracks itself, have a typed method on `Pug.track`, generated from the event schemas, that
takes the event's properties by name only: required ones non-null, optional ones nullable with a
default. A call that passes them by position, such as `Pug.track.purchase("sku-1", 89.0)`, does not
compile, so two values of one type cannot swap places.

```kotlin
Pug.track.search(query = "trail shoes")
Pug.track.purchase(productId = "sku-1", amount = 89.0, currency = "USD", orderId = "o-1")
Pug.track.videoPlay(videoId = "v1", positionMs = 1_500)
Pug.track.addToCart(
    productId = "sku-1",
    extras = mapOf("coupon" to "SPRING"),
    options = TrackOptions { immediate = true },
)
```

- `extras` carries further properties. An extra named like an argument is dropped with a warning
  when that argument is set.
- Durations are milliseconds in a parameter ending in `Ms`, sent as durations, which the server
  stores as seconds: `positionMs = 1_500` arrives as `position: 1.5`, so it can be summed and
  averaged. They need a server and events worker at v0.0.65 or later, like any duration.
- Values are sent as given: the schemas name and type the properties, but neither the SDK nor the
  server enforces their ranges and patterns, so an event that breaks one is stored as sent.
- The events the SDK tracks itself have no method: `app_open`, `app_close`, `app_install`,
  `app_update` and `screen_view`. For a screen that is not an activity, call `Pug.screen`. With the
  automatic events turned off, `Pug.track(Events.APP_OPEN)` and the like still work.

The kinds are constants in `Events` (`Events.ADD_TO_CART` is `"add_to_cart"`). Tracking a
well-known kind with `Pug.track(kind, properties)` works too, and a whole number given for a decimal
property is sent as a decimal (`"price" to 10` arrives as `10.0`), so both paths fill the same
column. For a duration property, pass a `Duration` there: a number is sent as it is, with a warning.

## Automatic events

| Event | When | Option |
| ----- | ---- | ------ |
| `app_open` | The app comes to the foreground (an activity starts while none was started). | `autoOpenCloseEvents` |
| `app_close` | The app leaves the foreground (its last started activity stops, not for a rotation). | `autoOpenCloseEvents` |
| `screen_view` | An activity resumes: `screenName` is its class's simple name, `screenClass` the full one. | `autoScreenViews` |
| `app_install` | The first launch with the SDK on this device, with `appVersion` and `installSource`. | `autoInstallEvents` |
| `app_update` | The first launch of a new app version, with `appVersion` and `previousVersion`. | `autoInstallEvents` |

`installSource` is the package name of the app that installed yours, such as `com.android.vending`
for Google Play. It is left out when none is recorded, as for an app installed with `adb`.

When the app leaves the foreground the SDK sends what is queued and writes its state to disk,
whatever `autoOpenCloseEvents` says, since the process may be stopped from then on.

For screens that are not activities, such as composables or fragments, call `Pug.screen`:

```kotlin
Pug.screen("Settings")
```

It tracks a `screen_view` unless that screen is already the current one, and every event after it
carries the screen as `$url` and the one before as `$referrer`. Activities feed the same state. With
`autoScreenViews` off, activities are left alone entirely, so in a single-activity app the screens
are only the ones you name.

A device where the SDK has run before never gets `app_install`, so adding the SDK to an app update
does not count its existing users as installs. To see the first screen and `app_open` of a launch,
call `Pug.init` in `Application.onCreate`; called later, the SDK tracks from the next screen on.

## Identify, reset and sessions

```kotlin
Pug.identify("user-42", mapOf("email" to "ada@example.com", "plan" to "pro"))
```

`identify` attaches your own user id, and optional traits, to the profile. The first call links the
events tracked anonymously so far to that user. Traits may nest maps and lists, and a `Duration` is
sent as a number of seconds. A blank id, or one starting with `cookieless-` or `crawler-` (reserved
by the server), is rejected with an error in the log.
A failed `identify` is logged, not retried. While the server can't take it yet, the latest call
waits and goes once it can (see [Server compatibility](#server-compatibility)).

```kotlin
Pug.reset()          // On logout: a new anonymous id and session, and no user id.
Pug.rotateSession()  // End the session; the next event starts a new one.
Pug.flush()          // Send what is queued now, and write the SDK's state to disk.
Pug.destroy()        // Stop the SDK after a final flush of at most ten seconds.
```

Events queued before `reset()` keep the user they were tracked for, and `reset()` sends them without
waiting for the next batch. `destroy()` keeps identity, persisted consent, undelivered events and an
`identify` the server can't take yet for the next `Pug.init`, which waits for the teardown to finish.

## Tracking consent

Consent is granted by default. To wait for the user's choice, start denied:

```kotlin
Options("pub_your_public_key") { defaultTrackingConsent = TrackingConsent.DENIED }
```

```kotlin
Pug.whenConsentReady { if (Pug.isConsentPending()) showConsentBanner() }

Pug.optInTracking()   // the user accepted
Pug.optOutTracking()  // the user declined
```

The choice is saved, so the banner shows only until the user answers, and an opt-out made in your
settings screen still holds after a restart.

- While consent is denied, events and `identify` are dropped, not kept for later.
- Opting out drops queued events unsent and removes the stored identity; opting in again starts a
  new anonymous identity.
- When the user opts in, the SDK tracks what consent held back: an `app_install` or `app_update` it
  could not track at launch and, if the app is on screen, `app_open` and a `screen_view` of the
  current screen. A consent banner on the first launch therefore loses none of them.
- The choice is stored and restored by the next `Pug.init`. If your app keeps the choice itself and
  calls `optInTracking()` or `optOutTracking()` on every launch, set `persistTrackingConsent = false`:
  the choice then lasts until `Pug.destroy()` or the process ends.
- `getTrackingConsent()` is the consent in effect, `isTrackingEnabled()` whether it is granted, and
  `isConsentPending()` whether the user has yet to choose. They answer at once and never wait. Right
  after `Pug.init`, while the SDK is still reading the saved choice on its own thread, they answer
  "not known yet": `null`, `false` and `true`. `Pug.whenConsentReady { ... }` runs its block on the
  main thread as soon as they answer for this user, on the main thread's next turn if they already do.

## Auto-properties

Every event carries these alongside its own properties:

| Property | Value |
| -------- | ----- |
| `$projectId`, `$sdkVersion` | The project id passed to `Pug.init`, and this SDK's version. |
| `$platform` | `android` |
| `$os`, `$osVersion` | `Android`, and the release, such as `15`. |
| `$device`, `$deviceModel` | `Build.MODEL`, such as `Pixel 9`. When Google Play's device list has a single name for the code, the server stores that name as `$device`, such as `Galaxy S23 Ultra` for `SM-S918B`; `$deviceModel` keeps `Build.MODEL`. |
| `$deviceManufacturer` | `Build.MANUFACTURER`, such as `Google`. |
| `$deviceType` | `tv` on Android TV, else `mobile`. |
| `$mobile` | `true` unless a TV or a tablet (smallest width of 600 dp or more). |
| `$screenWidth`, `$screenHeight`, `$screenScale` | The display in dp, in the current orientation, and its density. |
| `$locale`, `$timezone` | Such as `en-US` and `Europe/Berlin`. |
| `$appName`, `$appPackage`, `$appVersion`, `$appBuild` | From your app's manifest: label, package, `versionName`, `versionCode`. |
| `$networkType` | `wifi`, `mobile`, `ethernet`, `vpn`, `bluetooth`, `other`, `none` or `unknown`. Only when your app holds `ACCESS_NETWORK_STATE`, which the SDK does not declare. |
| `$url`, `$referrer` | The current and previous screen. |

The name the user gave the device is never collected. Screen, locale, time zone and network are
read for each event; the rest once per launch.

## Delivery and storage

- Events are queued and sent in batches, one request at a time, once the server's
  `CheckCompatibility` answer allows it (see [Server compatibility](#server-compatibility)).
  A request that fails
  for a reason that may pass (no network, a timeout, a server error, a captive portal) is retried
  with exponential backoff from `batchMaxWaitMs` (at least a second) up to five minutes. A request the
  server rejects for good is dropped and logged as an error, except one answered `unimplemented`:
  the SDK asks `CheckCompatibility` again first, and keeps the batch if the server can't take it
  now, or if the answer doesn't come. A batch the server accepts can still
  lose single events, such as one that breaks a validation rule: a warning gives the server's reasons
  and names the first three invalid events with the rules they broke.
- Undelivered events, an `identify` the server can't take yet, identity and consent are kept in
  files under the app's `noBackupFilesDir`, so they survive restarts but are not restored onto
  another device by Auto Backup. Writes are grouped and land within a second, and at once when the
  app leaves the foreground, on `Pug.flush()` and on `Pug.destroy()`.
- Requests are capped at 4 MiB. A single event over that, which only very large properties make, is
  dropped when tracked.
- Pass `storage = MemoryStorage()` to keep nothing on the device, or your own `Storage`. If
  your storage throws, the SDK falls back to memory until `Pug.destroy()` or the process ends.

In a multi-process app, call `Pug.init` in one process only, usually the main one: processes would
otherwise share the SDK's files.

## Server compatibility

Once it has started, the SDK asks the server which API versions it serves: one small
`CheckCompatibility` request, without the API key, to the same endpoint as events. No call waits
for the answer, but nothing is sent until it says it may be. The answer is kept in memory only, so
each process asks again. Against a server too old for this release, the SDK holds what it would
otherwise lose, rather than send what the server would drop:

- Events stay queued, up to `batchMaxQueueSize` (past that the oldest are dropped), and are sent
  once the server is upgraded. Like any undelivered event, they are kept on the device and survive
  restarts, unless you pass `storage = MemoryStorage()`.
- `identify` keeps only the latest call, and sends it when the hold ends. Like an undelivered event,
  it is kept on the device and survives `Pug.destroy()` and restarts, and the next launch sends it
  before any newer call. `reset()` removes it, and so does denying tracking consent, which drops
  queued events too.
- An error in the log says why, once, with a link to what to do about it:

  ```text
  holding events: this server doesn't answer CheckCompatibility, so it is older than sdk-android 0.4.0 supports. They are kept (up to 1000) and sent once the server is upgraded. https://compat.pugs.dev/#sdk-android
  ```

  Once the server catches up, an info message says so and everything held goes out:
  `the server now serves sdk.events.v1 minor 1; sending held events.` A server that deprecates a
  version this release speaks gets a warning, once, saying to upgrade the SDK.

With no answer yet, a server that can't be reached is asked again after 5 seconds, then less often,
up to every 5 minutes; the first failure is a warning, and the rest are debug messages until it
answers. While holding, the SDK asks again every 5 minutes, and at once when the app comes to the
foreground. Otherwise it refreshes the answer on the first send or `identify` after an hour, and
whenever the server answers one with `unimplemented`. Nothing asks while tracking consent is
denied, or in dry run.

**Self-hosted:** upgrade your pug server, and its workers with it, to a release that serves
`CheckCompatibility` before moving to sdk-android 0.4.0 or later. Route
`/public.protocol.v1.ProtocolService/` to the server like the other API paths: a proxy that answers
404 there makes a current server look older than `CheckCompatibility`, and the SDK holds
everything. To check, this should answer with JSON listing the server's packages:

```sh
curl 'https://pug.example.com/public.protocol.v1.ProtocolService/CheckCompatibility?connect=v1&encoding=json&message=%7B%7D'
```

## Logging

Messages go to Logcat under the tag `Pug`: warnings, errors and info messages always, debug
messages with `debug = true`. A `Logger` receives them instead:

```kotlin
Options("pub_your_public_key") {
    logger = object : Logger {
        override fun debug(message: String) = Timber.d(message)
        override fun info(message: String) = Timber.i(message)
        override fun warn(message: String, throwable: Throwable?) = Timber.w(throwable, message)
        override fun error(message: String, throwable: Throwable?) = Timber.e(throwable, message)
    }
}
```

`info` carries news that needs no action, such as the server catching up with what the SDK held for
it. Unless overridden, it goes to `debug`, whether debug logging is on or not. A logger that throws
is contained.

## Java

```java
Pug.init(this, "your-project-id",
        new Options.Builder("pub_your_public_key")
                .debug(BuildConfig.DEBUG)
                .batchMaxSize(20)
                .batchMaxWaitMs(10_000L)
                .defaultTrackingConsent(TrackingConsent.DENIED)
                .build());

Pug.whenConsentReady(() -> {
    if (Pug.isConsentPending()) showConsentBanner();
});

Map<String, Object> properties = new HashMap<>();
properties.put("cartId", "c1");
Pug.track("checkout_started", properties);
Pug.track("order_completed", properties, new TrackOptions.Builder().immediate(true).build());

Pug.track(new PurchaseEvent().orderId("o-1").amount(89).currency("USD").extra("coupon", "FALL10"));
Pug.track(new AddToCartEvent().productId("sku-1").price(9.99).quantity(2),
        new TrackOptions.Builder().immediate(true).build());
Pug.track(new VideoPlayEvent().videoId("v1").positionMs(1_500));
Pug.track.signout();                           // an event without properties has no class
```

Each well-known event with properties has a class in `sh.pug.android.events` with a setter for every
property, required ones included (numbers as primitives, so `amount(89)` compiles): Java has no named
arguments, and a constructor taking the required ones would let two of one type swap places.
`extra(key, value)` adds a property the event does not define, and one named like a property that is
set is dropped with a warning. An optional property never set is not sent. `Pug.track` reads the
object during the call, so it can be changed and tracked again. An event missing a required property
(never set, set to `null`, or with a value dropped as invalid) is sent without it and logs a warning
instead of throwing; each class's documentation names its required properties. `Events` constants
work in a `switch`.

From Java, `Pug.track` has methods only for the events without properties, such as
`Pug.track.signout()`, with overloads that add `extras` and then `options`. The others are hidden
from Java, so each event has one typed form there. When Pug adds a property to an event schema, an
event object gains a setter. A property that becomes required is no compile error from Java: events
that leave it unset log a warning. An event without properties that gains one moves from its method
to an object, as `signin`, `signup` and `share` did in 0.4.0. The changelog says so.

## R8 and ProGuard

No rules are needed. The SDK uses no reflection, and kotlinx-coroutines brings its own rules. The
`sample` app's release build is minified with R8 using only the default rules.

## Sample app

[`sample/`](sample) uses the SDK from Kotlin and Java: typed and custom events, screens, identify,
reset, consent, and StrictMode in debug builds. Install it with `./gradlew :sample:installDebug`
(or `:sample:installRelease` for the minified build) and watch `adb logcat -s Pug`. It runs in dry
run, logging events without sending them, until you set a project in `~/.gradle/gradle.properties`:

```properties
pug.sample.projectId=your-project-id
pug.sample.apiKey=pub_your_public_key
# Optional; a debug build may use http, e.g. http://10.0.2.2:8080 for a backend on the emulator's host.
pug.sample.endpoint=https://api.pugs.dev
```

## License

[MIT](LICENSE)
