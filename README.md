<h1 align="center" style="border-bottom: none">
<b>
    <a href="https://appactor.com">
        AppActor
    </a>
</b>
<br>In-App Purchase Infrastructure
<br>for Android
</h1>

<p align="center">
<a href="https://github.com/appactor/appactor-android/blob/main/LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg"></a>
<img src="https://img.shields.io/badge/Android-26%2B-green.svg">
<img src="https://img.shields.io/badge/Kotlin-2.0%2B-purple.svg">
</p>

AppActor handles in-app purchases, subscriptions, and entitlements so you can focus on building your app.

## Installation

```kotlin
dependencies {
    implementation("com.appactor:appactor-android:3.0.10")
}
```

## Migrating to 3.0.2

Use `offering(key)` for a single offering and `experiment(key)` for a typed experiment. Pass an `AppActorPackage` to `purchase`. A successful `logOut()` returns Unit. Read customer and purchase timestamps directly as nullable `java.time.Instant` values.

## Quick Start

```kotlin
// Configure once (non-blocking: loads local identity & verified disk cache synchronously,
// then runs startup sync & refresh asynchronously in the background).
AppActor.shared.configure(
    context = applicationContext,
    apiKey = "pk_YOUR_API_KEY",
)

// Fetch offerings (keys in offerings.all are offering.offeringKey)
val offerings = AppActor.shared.offerings()

// Make a purchase (pass upgrade/downgrade options directly to purchase)
when (val result = AppActor.shared.purchase(activity, offerings.current?.monthly!!)) {
    is AppActorPurchaseResult.Success -> {
        val isPremium = result.customerInfo.hasActiveEntitlement("premium")
    }
    is AppActorPurchaseResult.Queued -> {
        // Offline or transient backend failure: purchase receipt is durably queued for retry.
    }
    AppActorPurchaseResult.Pending -> Unit
    AppActorPurchaseResult.Cancelled -> Unit
}

// Check entitlements
val info = AppActor.shared.getCustomerInfo()
val isPremium = info.hasActiveEntitlement("premium")
```

## Offerings & Experiments

```kotlin
// All offerings, or one by its offering key (the dashboard "lookup key")
val offerings = AppActor.shared.offerings()
offerings.current                          // the current offering (or experiment target override)
offerings.allOfferings                     // List<AppActorOffering>, current first
offerings["onboarding"]                    // by offeringKey
val onboarding = AppActor.shared.offering("onboarding")   // fetch + lookup in one call

// Evaluate an experiment (uses 5-minute batch cache or fetches, auto-reporting explicit exposures)
val paywall = AppActor.shared.experiment("paywall_test")
if (paywall.isVariant("annual_first")) {
    showAnnualFirst()
}
paywall.variantKey                         // "control", "annual_first", … or null when not enrolled

val showOnboarding = AppActor.shared.experiment("has_onboard").boolValue(defaultValue = true)
val title = AppActor.shared.experiment("onboarding_flow")["title"]?.stringValue ?: "Welcome"
```

## Payment Restore & Retry Policy

`configure()` returns immediately once the local user identity and verified local caches are loaded,
then runs billing warmup, webhook-less Play purchase reconciliation, and customer refresh in the
background. Foreground returns perform throttled Play purchase snapshot syncing for renewals,
auto-renew changes, and lapsed subscriptions. It does not perform a user-visible Google Play restore flow.

Initialize AppActor only from your app's main process. The SDK maintains local
receipt queue and posted-ledger state on disk and assumes a single AppActor
runtime is writing that state. Apps that declare services or other Android
processes should guard `configure()` with their own main-process check.

For anonymous users, an app reinstall creates a new local AppActor user unless
your app passes a stable `appUserId`. To recover previous Play Store purchases
after reinstall, call `syncPurchases()` from your own account recovery flow or
show a user-triggered restore button that calls `restorePurchases()`.

Apps with their own account system should configure AppActor with the same stable
`appUserId` for that account on every install. That keeps entitlements attached to
the account and avoids relying on restore as the primary identity mechanism.

Consumable, token, and credit products should be granted only after your backend
accepts the receipt and AppActor returns `AppActorPurchaseResult.Success`.
Offline or retryable receipt failures return `AppActorPurchaseResult.Queued` and
remain durably scheduled (including via OS `JobScheduler` + connectivity callbacks)
without being consumed or marked as final backend credit grants.

## Customer Attributes & Profile Context

`setAttributes()` is for developer-defined custom attributes. Custom keys cannot
start with `$` or `appactor.`; pass a `null` map value, or call
`unsetAttribute()`, to remove a custom attribute.

System profile context is collected automatically during `configure()`. The SDK
sends canonical `$...` profile keys such as app version, SDK version, locale,
timezone, platform, and device model into profile-current storage instead of the
custom attributes list.

Call `AppActor.shared.collectDeviceIdentifiers()` after consent to send the
install ID and any available optional IDs. Include `com.google.android.gms:play-services-ads-identifier`
for GAID (`gps_adid`) or `com.google.android.gms:play-services-appset` for
`app_set_id` in the host app. Both lookups run on IO and tolerate absent
Play Services. The SDK skips GAID when tracking is limited or the UUID is
zero. It never queues the automatically read GAID for offline replay. Call
again after connectivity returns to retry. The SDK adds no ad ID permission.
Each lookup has a 2.5 second coroutine timeout. Clearing GAID or switching
users while a lookup runs invalidates that result.

Integration identifiers and acquisition attribution have dedicated routes. Use
`AppActor.shared.setIntegrationIdentifier()` for integration IDs, and
`AppActor.shared.updateAttribution()` for acquisition attribution.
`enableInstallReferrer()` also uses the attribution route and stores only a
hashed referrer marker locally.

### Campaign links and integration IDs

Pass a trusted incoming link to `AppActor.shared.collectAttributionFromUrl(url)` after consent.
The helper reads only the query. It saves `ttclid`, `gclid`, `gbraid` and
`wbraid` as integration IDs. The first available ID in that order, then
`fbclid`, becomes `click_id`. The raw `fbclid` is kept in attribution
metadata separately from `fbc`.

`utm_source`, `utm_medium`, `utm_campaign`, `utm_term`, `utm_content` and
`utm_id` map to source, medium, campaign, keyword, creative and campaign ID.
The provider is `deep_link`. The first valid `utm_source` sets `source`,
`network` and `provider_name`, with `deep_link` as the fallback. The first
valid value wins per key. Empty values, control characters, zero-width spaces,
byte order marks and oversized values are skipped. Limits in UTF-16 units
are 8192 per link, 64 for source, 120 for campaign ID and 255 for other
values. No full URL or IP is sent.

`AppActorIntegrationIdentifier` supports 42 keys, including separate
`onesignal_id` and `onesignal_external_id` values. The string API remains available.

## Documentation

Visit [appactor.com/docs](https://appactor.com/docs) for full documentation.

## Contributing

- Open an issue for bug reports or feature requests
- Email us at [sdk@appactor.com](mailto:sdk@appactor.com)

## License

MIT License. See [LICENSE](LICENSE) for details.
