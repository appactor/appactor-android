# Changelog

## 4.0.4

- Awaited experiment evaluation in `AppActor.offerings()` when experiment cache is missing or stale even if offerings disk cache exists, preventing holdout paywall leaks while preserving fail-open offline fallback.
- Preserved queued offline experiment exposures and reported deduplication history on same-user `logIn()` (`clearCache(..., clearStickyToken = false)`), wiping them only on user switches, `logOut()`, or `reset()`.
- Suppressed automatic paywall exposure reporting during internal purchase entitlement lookups (`AppActorPaymentProcessor.ensureProductEntitlements()`).

## 4.0.3

- Suppressed offerings (`current = null`, `all = emptyMap()`, preserving `productEntitlements` and `verification`) when a user is enrolled in a no-paywall holdout experiment, without emitting exposure reports.
- Aligned offering override selection to deterministic alphabetical key order (matching iOS) and made `cachedOfferings` passive (zero exposure side effects on cache reads).
- Cleared both outgoing and target user experiment and remote-config caches on `logIn()`, gating legacy token-only handoff on anonymous folds or explicit `replace`.
- Added `X-AppActor-Experiment-Sticky-Action` (`keep | replace | clear`) handling across `/v1/experiments/evaluate`, `/v1/experiments/:key/assignments`, `/v1/experiments/exposures`, and `/v1/payment/login`.
- Added overflow-safe per-assignment signed `exposureToken` decoding, persistence, plugin JSON serialization (`exposure_token`), and propagation on `POST /v1/experiments/exposures` (including offline retries).
- Added manual `AppActor.trackExposure(experimentKey)` and `trackExposure(assignment)` APIs (including flushing offline-queued exposures) and `track_experiment_exposure` in `appactor-plugin`.
- Bounded offline experiment cache fallback to a 7-day maximum stale age.

## 4.0.2

- Routed public anonymous offerings and remote-config requests to CDN-cacheable `/v1/public/catalog/<pkHash>/{offerings,remote-config}` with canonical `app_version`/`country` sanitization, `X-API-Key`-only auth, gzip `Accept-Encoding` preservation, automatic `404` fallback to legacy routes, and `catalog-v1` Ed25519 signature verification (including `304 Not Modified` body-digest binding and clock calibration).
- Added zero-wait cold-launch disk cache serving with background stale-while-revalidate (SWR) for offerings and remote config, persisting `requiresUserContext` mode decisions and feeding `X-AppActor-Has-Active-Experiments` / `X-AppActor-Experiments-Revision` updates on both `200` and `304` responses, with unified `AppActorClock` timestamps.
- Replaced unconditional bootstrap experiment refresh with negative experiment TTL (`negativeTtlSeconds` / `X-AppActor-Experiments-Negative-Ttl`) and a 24-hour assigned-user revision lock that invalidates immediately on revision, context, entitlement, or identity transitions.
- Added dynamic customer polling TTL support (`X-AppActor-Customer-Poll-Ttl` / `recommendedRefreshSeconds` clamped to `[300s, 86400s]`, defaulting to `6h` for anonymous free users and `5m` for identified/active/grace/billing-retry users) while preserving immediate network fetches for explicit `getCustomerInfo()`, purchases, restores, Play `onResume` syncs, revocations, and identity transitions.
- Fixed `POST /v1/experiments/exposures` handling for `accepted: false`, added a bounded 7-day persistent retry queue for transient/503/429 exposure failures drained on startup and foreground, and permanently suppressed retries on signed `404` responses.

## 4.0.1

- Hardened Play Billing replacement callback matching (`GooglePlayBillingClientBridge`) using product, account, and pre-launch tokens instead of a blanket `isReplacement` wildcard, preserving unrelated purchase updates.
- Added cross-user isolation across dead-letter revival, queued receipt ownership (`ownerAfterSighting`), live `PurchasesUpdatedListener` updates, and user-scoped `postedLedgerStore` keys.
- Added monotonic snapshot freshness checks across disk cache, ETag storage, and published customer state, plus cancellation and generation fencing of in-flight `GET /customer` requests on `clearCache()`.
- Added post-suspend identity verification to `activeEntitlementKeysOffline()`, aligned grace-period evaluation with iOS when `gracePeriodExpiresAt == null`, honored explicit server `willRenew` values, and fell back to the signed `X-AppActor-Signature-Timestamp` header for clock-skew recalibration when HTTP `Date` is absent.
- Added `AppActorOwnershipType.Promotional` and `AppActorProductType.NonRenewingSubscription` (additive public API).

## 4.0.0

- **Breaking:** Remove all third-party integrations, advertising identifiers, ad consent / IAB TCF collection, general attribution, Google Play Install Referrer (`com.android.installreferrer`), and provider push-token forwarding (`$fcmToken`).
- **Breaking:** Remove `AppActorIntegrationIdentifier`, `AppActorAttribution`, and the corresponding 12 public `AppActor` methods (`setIntegrationIdentifier`, `setIntegrationIdentifiers`, `unsetIntegrationIdentifier`, `collectDeviceIdentifiers`, `setFcmToken`, `updateAttribution`, `collectAttributionFromUrl`, `setAdConsent`, `collectIabTcfConsent`, `enableInstallReferrer`, `disableInstallReferrer`, `fetchInstallReferrer`), plus their 8 `appactor-plugin` bridge methods.
- Retain core Google Play Billing/payments, identity, core `installId`, normal custom attributes, automatic non-ad profile context, offerings, remote config, experiments, and offline entitlements.
- Add idempotent first-launch and headless-recovery scrubbing of persisted legacy attribution, integration-identifier, ad-consent, Play Install Referrer, and SDK-owned `.json.corrupt` queue/identity files across active and sibling project storage before any network flush, while preserving normal custom attributes, receipts, and core identity.

## 3.0.11

- Add `collect_attribution_from_url` bridge method to `appactor-plugin` so hybrid SDKs delegate URL attribution parsing and writes atomically to native `AppActor.collectAttributionFromUrl`.
- Add cross-SDK bridge contract tests and fixtures (`contract/bridge.json`) covering all 53 canonical integration identifier keys, profile clearing, IAB TCF consent, and 22 attribution URL vectors.

## 3.0.10

- Skip stale advertising IDs after rotation or a provider change and compare IDs case-insensitively. Only an explicit Limit Ad Tracking signal triggers revocation across accounts.
- Keep consent, attributes, identifiers and attribution queued after unsigned payload rejections or concurrent identity merge conflicts. Require a verified 404 to acknowledge attribute deletion.

## 3.0.9

- Move SDK preference, identity, receipt, ledger, Play snapshot, pending-purchase, and attribute stores into device-local, API-key-scoped atomic storage (`AppActorProjectStorage` / `AppActorDevicePreferences`) outside Android Auto Backup, with verified legacy migration and cross-project unfinished Play purchase isolation.
- Persist Limit Ad Tracking revocations durably before delivery, preserve consent writes (`$limitAdTracking`, `$adUserData`, `$adPersonalization`, `$tcString`) and advertising ID deletions under full-queue eviction and privacy-only retention, and reject reserved `appactor-deleted-` `appUserId` prefixes.
- Harden R8 Full Mode `consumer-rules.pro`: anchor optional Google Play Services reflection rules on public `com.appactor.android.api.AppActor`, add `-dontwarn javax.annotation.**` and `-dontwarn sun.misc.Unsafe` for Tink 1.23.0, and remove unnecessary global `-keepattributes` from `appactor-android` and `appactor-plugin`.
- Guard non-critical `AppActorPlaySnapshotStore` and `AppActorExperimentManager` preference writes against `IOException` so disk pressure never fails completed Play purchases or exposure reporting, run `reset()` wipes on `Dispatchers.IO`, clear headless retry config on reset, and preserve transient I/O errors when loading retry configuration.

## 3.0.8

- Defer per-item `retryable_error` results returned inside HTTP 200 `/v1/payment/sync/google` and `/v1/payment/restore/google` responses into the retry queue with exponential backoff (`AppActorRetryPolicy`) instead of firing immediate individual receipt requests per failed purchase (`O3`).
- Preserve the 60-second foreground lifecycle sync cooldown when a batch sync defers retryable items, while still retaining `AppActorPlaySnapshotStore` until a clean snapshot confirms vanished subscriptions.

## 3.0.7

- Centrally normalize and block all advertising ID aliases (`gaid`, `aaid`, `aifa`, `google_aid`, `advertising_id`, `amid`, `idfa`, etc.) from ever being persisted to `SharedPreferences` across `setIntegrationIdentifier`, `unsetIntegrationIdentifier`, and `updateAttribution(identifiers)`, with startup scrubbing of legacy queues (`P1-05`, `P2-13`).
- Track bounded prior local accounts (up to 7 `appUserId`s, without storing raw ad IDs) so enabling Limit Ad Tracking revokes advertising IDs for both current and prior accounts, and send advertising ID POSTs as single-attempt requests with fresh LAT re-checks instead of replaying stale retry bodies (`P1-06`).
- Scope attribute, attribution, and advertising-user `SharedPreferences` stores by API key hash so cold starts with a different project key never leak prior project queues (`P1-08`).

## 3.0.6

- Declare `android.permission.INTERNET` in `appactor-android`'s `AndroidManifest.xml` so host apps do not fail with `SecurityException` if they omit it.
- Add `-dontwarn com.google.errorprone.annotations.**` to `consumer-rules.pro` to prevent R8 Full Mode build failures on transitive Tink annotations.

## 3.0.5

- Enforce Android Limit Ad Tracking (LAT) opt-out: emit `$limitAdTracking`, delete `gps_adid` / `fire_adid` when opted out, and never persist GAID or Amazon Fire advertising IDs to SharedPreferences.
- Add Amazon Fire `Settings.Secure` advertising ID fallback with fail-closed `limit_ad_tracking` handling, and send Android `Dalvik/...` `User-Agent` and `X-Platform-Version` headers.
- Parse plaintext `gclid`, `gbraid`, `wbraid`, and `ttclid` from Google Play Install Referrer into `/integration-identifiers`, and format `fbclid -> fbc` in milliseconds.
- Automatically collect `$appBuild`, `$manufacturer`, `$osBuild`, and JSON-string `$osApiLevel`, and wire bounded 2.5s pre-purchase/lifecycle attribute flushes (`prepareForReceipt`).
- Add 11 new `AppActorIntegrationIdentifier` keys (53 total wire keys), `setAdConsent(adUserData, adPersonalization, tcString)`, `collectIabTcfConsent()`, and matching `appactor-plugin` bridge methods (`set_ad_consent`, `collect_iab_tcf_consent`).

## 3.0.4

- Persist Google Play `NeedsFinish` ack/consume flags ahead of customer cache writes and drain `NeedsFinish` regardless of backend rate-limit cooldown, eliminating 3-day auto-refund risk on disk write failures.
- Filter `PurchaseState.PENDING` purchases out of active queries, sync, restore, and receipt posting until Play transitions them to `PURCHASED`.
- Chunk `queryProductDetailsAsync` requests into batches of 20 SKUs to prevent `DEVELOPER_ERROR` on large catalogs.
- Support bounded headless receipt draining in `AppActorReceiptRetryJobService` after process death with safe handoff to `AppActor.configure()`/`reset()` and explicit `BILLING_UNAVAILABLE` failure propagation.
- Prevent 21× amplification on failed `/sync`, add jitter and a `3600s` cap to `AppActorRetryPolicy`, and parse numeric ISO-8601 offsets (`+00:00`) in `toInstantOrNull()`.
- Guard unsigned HTTP `404` responses and unify `408`/`429`/`!signatureVerified` cache fallback across Customer, Offerings, Remote Config, and Experiment managers.
- Catch `CancellationException` and unexpected throwables in `AppActorPlugin.execute(method, json, callback)` so Flutter and React Native bridges never hang.

## 3.0.3

- Keep device identifier collection running when customer info, offerings or remote config refresh within the same session.
- Align campaign source fields and reject invisible URL values. Serialize automatic GAID delivery with identifier changes, ignore stale lookups and bound Play Services calls. Empty links are safe before configure.
- Added 33 integration identifier keys while preserving the original nine wire values.
- Added `collectAttributionFromUrl` for campaign parameters and TikTok, Google and Meta click IDs.
- Added optional Play Services lookups for `gps_adid` and `app_set_id` during explicit device collection. Limited tracking and zero advertising IDs are skipped.

## 3.0.2

- Breaking Kotlin API changes. Use `offering(key)`, `experiment(key)`, package-based purchases and `logOut()` returning Unit. Removed unused callbacks, direct purchase parameters, unsupported date arrays and the placeholder error.
- Customer, entitlement, subscription and purchase timestamps now use `Instant?` directly. Existing ISO-8601 payloads and plugin JSON remain supported.
- Added verbose logging, a field-based attribution overload and fallback offerings from files and streams.

## 3.0.1

- Added: stateless HMAC-signed `X-AppActor-Experiment-Sticky` sticky A/B assignment token persistence, propagation, and lifecycle management across `POST /v1/experiments/evaluate`, `POST /v1/experiments/:key/assignments`, `POST /v1/experiments/exposures`, and anonymous-to-identified `POST /v1/payment/login` handoffs (with JSON `stickyToken` fallback, strict printable-ASCII + 4096-char fail-open validation, `(apiKey, appUserId)` HMAC-authenticated disk scoping, `cacheGeneration` race protection, clean `logOut()`/`reset()` clearing, zero carryover on identified-to-identified switches, and zero header attachment on CDN-cacheable `offerings` / `remote-config` routes).
- Fixed: `AppActorHttpBackendClient` now parses `Retry-After` on `5xx` responses (`500..599`), populating `retryAfterSeconds` on `AppActorBackendException.Http` / `AppActorError.Server` and respecting server-requested retry delays (matching `429` handling and iOS parity).

## 3.0.0

- Removed (Breaking): removed the 6 integration ID shortcut helpers (`setAppsflyerID`, `setAppsFlyerID`, `setAdjustID`, `setBranchID`, `setFirebaseAppInstanceID`, `setOneSignalID`) and 6 single-field attribution shortcut helpers (`setMediaSource`, `setCampaign`, `setAdGroup`, `setAd`, `setKeyword`, `setCreative`) from `AppActor` and `appactor-plugin` (`api.txt` updated); use `setIntegrationIdentifier(...)` and `updateAttribution(...)` instead.
- Removed: removed internal `updateCustomAttribution`, `mergeCustomAttribution`, `AppActorCustomAttributionField`, and `SNAPSHOT_PREFIX` custom attribution snapshot state.
- Fixed: reconciled queued and already-delivered anonymous attribution (`moveQueuedMutations` + `delivered_attribution_users`) across anonymous-to-identified `logIn(...)` folds so older queued attribution on the destination account cannot overwrite newer attribution from the folded anonymous user.

## 2.4.5

- Changed: `AppActorEntitlementInfo.isActive` and `AppActorSubscriptionInfo.isActive` compute dynamically against calibrated clock; offline disk cache moves to `noBackupFilesDir` with HMAC-SHA256 authentication, preserves 3-day grace across `resetFreshness`, enforces `obfuscatedAccountId` isolation, and resolves active Play `basePlanId`.
- Fixed: strict `acknowledgePurchase` / `consumePurchase` gating (`permanent_error` / unsigned 4xx no longer destroys consumables or auto-acknowledges), `AppActorPurchaseResult.Queued`, HTTP `Date` clock calibration, `X-AppActor-Signature-Status: include`, 304 empty-body guard, `GooglePlayBillingClientBridge` shutdown/channel races, and OS `JobScheduler` receipt retry wakeups.
- Added: webhook-less launch and foreground Play `queryActivePurchases()` snapshot diffing (`orderId`, `isAutoRenewing`, `authoritativeSnapshot`), `Paused`/`OnHold` statuses, non-blocking `AppActor.shared.configure(...)`, and `appactor-plugin` `PackageSurrogate` offer/trial/pricing-phase metadata parity.
- Changed: `AppActorOfferings.all` is keyed by `offeringKey` (with fallback lookup by `offeringKey` or `id`); removed `AppActorBridge`, `AppActorJava`, and `AppActorOfferingsFetchPolicy`, and moved upgrade params (`oldPurchaseToken`, `replacementMode`) onto `AppActor.purchase(...)`.
- Added: batch `POST /v1/experiments/evaluate`, automatic `offerings()` experiment overrides preserving holdouts, and simplified cache-first `AppActor.shared.experiment(...)` / `getExperiment(...)` / `getExperimentAssignment(...)` with deduplicated `explicit` exposures.

## 2.4.4

- Added: `AppActorPackage.lookupKey` (`String? = null`) carries the backend's package lookup key end-to-end from `AppActorPackageDTO` through mappers and Play-enriched offerings (`AppActorOfferingsManager`). Values are trimmed and blank/absent keys normalize to `null` (never falling back to `id`, `identifier`, `packageType`, or `productId`). Public API signature (`appactor-android/api.txt`) updated accordingly. (Plan 8-13)
- Added: `AppActorOffering.packageForLookupKey(lookupKey: String): AppActorPackage?` performs a strict, case-sensitive exact match on `AppActorPackage.lookupKey`; empty/blank or unmatched keys return `null` with no fallback to `id`, `identifier`, `packageType`, `productId`, or another package.
- Changed: `AppActorOfferingsCacheStore` now versions persisted offering payloads with `schemaVersion = 2` (`CURRENT_SCHEMA_VERSION = 2`) and discards legacy unversioned (keyless) or incompatible cache entries on read, ETag lookup, and 304 handling so upgraded apps refresh cleanly with `lookupKey`.
- Added: `appactor-plugin` (`PackageSurrogate`) serializes `"lookup_key"` (trimmed non-empty value) in offering payloads for Flutter, React Native, and Capacitor wrappers.

## 2.4.3

- Changed: response signatures (Ed25519) are verified with Google's Tink (`com.google.crypto.tink:tink-android` 1.23.0) instead of BouncyCastle, and the SDK no longer brings in `bcprov-jdk18on`. bcprov and `org.jspecify:jspecify`, which `androidx.core` 1.17 brings in, both ship `META-INF/versions/9/OSGI-INF/MANIFEST.MF`, so an app on AGP 8.11 or older failed to build ("2 files found with path …") unless it excluded that file. bcprov's Java 25 classes could also fail builds with Jetifier on. Apps that added the exclude for the SDK can drop it. Tink uses Android's own Ed25519 where the device has it and its own implementation elsewhere, and brings in `gson`, `error_prone_annotations`, `jsr305` and `androidx.annotation`. (Flutter audit FL-1, FL-3, 2026-09-28)
- Fixed: an entitlement's `originalPurchaseDate` was always null, and `latestPurchaseDate` ignored `renewedAt`. They now map as on iOS: `originalPurchaseDate` is the backend's `purchaseDate` for the entitlement, and `latestPurchaseDate` is its `renewedAt` (the latest transaction), else `purchaseDate`. The backend moves `purchaseDate` to the renewal after most renewals, so `originalPurchaseDate` is not always the first purchase. Entitlements the SDK builds for a queued purchase set both to that purchase's date. The Flutter, React Native and Capacitor plugins pass them on as `original_purchase_date` and `latest_purchase_date`. (Flutter audit FL-7)

## 2.4.2

- Fixed: the signature on customer info, login, purchase, restore and sync responses didn't cover the API key. Every AppActor project is signed with the same key, so a proxy on the device could swap in its own project's API key and pass that project's signed answer (premium it granted itself) off as the app's. Nonce requests now send `X-AppActor-Signature-Api-Key: include`, and the SDK checks the signature against the API key it sent, as iOS 0.2.1 does. (iOS re-audit Y-1, 2026-09-27)

## 2.4.1

Fixes from the 2026-09-27 re-audit of 2.4.0. Re-audit ids in parentheses.

- Fixed: a `logOut()`, or a `reset()` and `configure()`, while `restorePurchases()` or `syncPurchases()` ran made the SDK run them again for the next user. The backend then merged that user into the purchases' owner, and the SDK signed the owner back in. They now run once, for the user current when they start, as on iOS. (R-1)
- Fixed: a one-time purchase the SDK couldn't type was never posted, so Play refunded it after 3 days. This happens when its product is in no package the device has seen, for example a package deactivated while its purchase was pending. It is now posted as a one-time purchase: the backend types it from its catalog and says whether to consume or acknowledge it. (R-2)
- Fixed: a receipt an anonymous user left queued, posted after they logged in, credited the logged-in user, but their customer info stayed stale until the next refresh. Their info is now fetched and published, as on iOS. (R-3)

## 2.4.0

Fixes from the 2026-09-26 SDK audit (#14, #16 to #21 and #23). Audit ids in parentheses.

Behaviour changes apps can see:

- Changed, breaking: minSdk is 26 (Android 8.0), up from 24. An app with a lower minSdk fails to build with this version until it raises its own. The `*Instant` helpers no longer need core library desugaring. (K2)
- Changed: placeholder appUserIds (`"null"`, `"guest"`, `"0"`, ...) given to `configure()` mean signed out: it keeps an anonymous id or starts a new one and never inherits the last signed-in user. Ids with `/` or control characters throw from `configure()`, and `logIn()` rejects both. A stored id that breaks the backend's rules is replaced with a new anonymous id. (D1)
- Changed: a launch no longer restores acknowledged Play purchases on its own. After a reinstall, or a logout and relaunch, a subscriber shows no premium until they tap Restore or the app calls `syncPurchases()`, as the README documents and as on iOS. `syncPurchases()` and `restorePurchases()` still sync everything. (D4)
- Changed: `reset()` can't be cancelled, so a `withTimeout` or `viewModelScope` around it no longer cuts the wipe short. It also waits for fetches the app started, and cancels their HTTP calls; a caller still waiting on offerings then gets `NotConfigured` instead of a `CancellationException`. (C3, D5b, C31, C9)
- Changed: attribute writes (`setAttribute` and the helpers) return normally when the server rejects a value for good (400, 409, 413, 422) and log a warning; before, they threw and the queue stayed jammed. 401/403 still throw and keep the queue. `logIn()` and `logOut()` flush attributes best effort and don't wait behind a flush already running, and the configure-time flush of every user's queue runs after startup. A key the backend defined as `string_array` now rejects empty typed arrays too. (C2, C29)
- Changed: fallback offerings stay set across `reset()`, as on iOS, whether they were set before or after `configure()`. Before, a reset dropped them, so the next `configure()` had no fallback until the app set it again. (D23)
- Changed: `setFallbackOfferings` also takes the `data` object of a saved offerings body, as iOS does, so one file serves both platforms. JSON whose offerings object has no `offerings` array, such as `{"data":{}}`, is now a `Decoding` error, as on iOS. (E10a)
- Changed: public error types. Kotlin callers of `logIn`, `configure`, `setFallbackOfferings`, `syncPurchases`, `drainReceiptQueueAndRefreshCustomer` and `restorePurchases` get `InvalidConfiguration`, `Decoding`, `Network` or `Server` instead of `IllegalArgumentException`, `SerializationException` or internal backend exceptions. A restore 5xx/429 is a transient `Server` error with its status and retry-after; a restore signature failure is its typed error. Wrapper codes: a queued receipt 2012 (was 2005), a second purchase 2013 (was 2003), a blank key or invalid id 2003 and bad fallback JSON 2006 (were 2099), a restore 5xx/429 2007 (was 2099), a restore signature failure 2015 and a restore whose customer the backend doesn't find 2009 (were 2099). (C5, D12, D21)
- Changed: a second concurrent `purchase()` throws `PurchaseAlreadyInProgress`; a paid purchase whose receipt is queued with no offline info throws `ReceiptQueuedForRetry`; `purchase()` during `reset()` throws `NotConfigured` instead of hanging. Bridge and Java purchase callbacks still don't fire across a reset. (D12, C26)
- Changed: an unsigned offerings or remote config response fails with `SignatureMissing`, even when a cache exists. Unverified cache entries written by older versions are deleted at the first `configure()`, together with the offline product catalog derived from the offerings, so a user who upgrades while offline has no offline entitlements until the next offerings fetch (as on iOS). (E5a)
- Changed: a 304 counts only when it answers the ETag the SDK sent and its signature verifies; otherwise the SDK asks once more without the ETag. A 304 to a request without an ETag is refused (`CACHE_INCONSISTENCY`), and offerings then serve their cache. (D31)
- Changed: `onCustomerInfoChanged` and the plugin's `customer_info_updated` no longer fire for unchanged info. The first delivery after an identity change or a listener swap still fires. (D19)
- Changed: `canMakePurchases()` and `getStoreCapabilities()` are false/empty on devices without working Play billing, and the first store call of a session can wait up to 4 s for the billing setup. `launchBillingFlow` runs on the main thread, as Google requires. (C23, C24)
- Changed: `logIn()` retries the backend's "concurrent identity merge in progress" 409 (up to 3 attempts, about 1-6 s) before failing as before. (D30)
- Changed: offline, a subscription seen outside the purchase flow gets entitlements only from the cached customer, since Play doesn't report its base plan. A live Play purchase that carries a pending prepaid plan update is ignored until the update is paid; a waiting purchase flow reports it as pending. (C21, D8b)
- Changed: restore and sync send at most 20 purchases per request, so they may send several. (D9)
- Changed: logged timestamps, `millisToIso8601` and restore `observedAt` always print milliseconds (`...:00.000Z`). (K2)
- Changed: the published POM declares `kotlinx-coroutines-android` (it used to come through `androidx.core`).

Fixes:

- Fixed: the app crashed when the attribute flush after `configure()` failed for good, e.g. a wrong API key's 401. Exceptions from the SDK's background work are now logged instead of reaching the app. (K1)
- Fixed: receipts. A 429 or 408 on a receipt POST stays queued with the server's Retry-After instead of being dead-lettered; dead letters are re-posted at launch for up to 30 days and never consumed or acknowledged twice; a consume that gets ITEM_NOT_OWNED counts as done when Play no longer lists the purchase; the retry wake no longer cancels its own drain. (C1, D2, C8, D17)
- Fixed: purchases. A DEFERRED plan change is no longer posted as the new product; a subscription seen outside the purchase flow is posted without a guessed plan, offer or price; a package purchase launches the offer the package shows; a synchronous launch failure no longer ends in "Already resumed". (D8a, C21, C10, C24)
- Fixed: one user's state leaking into the next user's session. Customer info never moves the identity, and drains, syncs and purchase updates report only the current user's; attribute writes and queued receipts stay with the user they were made for; `customerInfoFlow` is one process-wide flow that keeps working across `reset()`; `reset()` is no longer undone by in-flight work; a listener set while `configure()` runs is no longer lost. (C16, C7, C27, D3, D6, D5a, C17)
- Fixed: a failed `logIn()` no longer clears the current user's caches. (D15)
- Fixed: an API key with whitespace around it (a space, a BOM, or the newline a key read from a file ends with) is trimmed as the backend trims it. Before, a BOM or a newline failed every request in OkHttp, and a space let login work but failed the signature check on every offerings and remote config response. (S2-5)
- Fixed: `onDeferredPurchaseResolved` now fires for a purchase an anonymous user left pending and that was approved after they logged in, even after a relaunch. As on iOS, the receipt still goes to the backend under the anonymous id, and the callback gets the logged-in user's customer info, fetched fresh and published. `logOut()` and `reset()` end this. (E6c)
- Fixed: a cancelled caller no longer fails or cancels the others waiting on the same customer info, experiment or remote config fetch, and a cancelled fetch is never answered from the cache. (D7)
- Fixed: offerings. Calls no longer hang after a failed enrichment, a cancelled caller or a reset; a 304 after a new payload failed to enrich serves that payload instead of the older one in memory, and a 304 that confirms the offerings in memory restarts their freshness; when neither the backend nor the disk entry gives offerings (offline, or a 304), the offerings in memory come before the bundled fallback; bundled fallback offerings used at startup are stale at once, so the next call asks the backend. (C9, C31, C13, C14)
- Fixed: experiments. A later session no longer erases assignments stored by an earlier one, and a user adopted by restore or sync no longer gets the previous user's assignments: not from memory, not offline, and not by joining the previous user's fetch still running. (D16, C15)
- Fixed: remote config on an offline cold start; a 429 on customer info keeps the cached entitlements; offline entitlements use purchased (not pending) purchases only; a queued purchase no longer hides the user's other entitlements; the backend's `grace` status reads as `GracePeriod`; a `null` productId no longer breaks customer decoding. (C11, D14, C12, C22, D28, C19)
- Fixed: background drains publish the customer info the backend returned, and no false "deferred purchase resolved" is reported after a sync. (D20, C6)
- Fixed: an activity already started when `configure()` runs (for example after a `reset()` while it shows) no longer makes an in-app activity switch or the Play purchase sheet look like the app going to the background, which kept the offerings cache for 24 hours and stopped the 5-minute customer refresh. Its first lifecycle callback now starts the foreground work, that refresh included. A configuration change (rotation, dark mode, locale) no longer counts as leaving and returning to the app either. (C18)
- Fixed: a signed response can't be relayed to another user's request, and a request the backend refuses with a 409 because OkHttp's silent retry replayed its nonce is sent once more with a fresh nonce, on every endpoint. (D25, D11)
- Fixed: attribution fields are cut to the backend's limits instead of the whole attribution being rejected; the device country goes out only as an ISO alpha-2 code; pending entries and remote config keep the appUserId verbatim instead of trimmed. (C30, C20, D22)
- Fixed: receipt-queue and ledger warnings no longer log Play purchase tokens. (D24)

## 2.3.15

- Added: `AppActorOffering.offeringKey` (the dashboard lookup key, falling back to `id`), `AppActorOfferings.getOffering(offeringKey)` / `offerings["key"]` / `allOfferings` (current first), and `AppActor.getOffering(offeringKey, fetchPolicy)` to fetch and look up in one call. Also on `AppActorBridge` and `AppActorJava.getOfferingAsync`.
- Removed: `AppActorOfferings.offeringByLookupKey(lookupKey)` — call `getOffering(offeringKey)` instead (a one-line rename; the compiler points at every call site).
- Added: `AppActor.getExperiment(experimentKey)` returns an `AppActorExperiment` that is never null — `isEnrolled`, `variantKey`, `isVariant(key)`, `boolValue / stringValue / intValue / doubleValue(defaultValue)` and `experiment["key"]` for JSON payloads — so a feature check no longer needs a null-check plus a typed accessor plus a default. `getExperimentAssignment` is unchanged. Also on `AppActorBridge` and `AppActorJava.getExperimentAsync`.

## 2.3.14

- Added: `AppActorPackage` now exposes the resolved subscription offer's pricing phases publicly via `pricingPhases: List<AppActorPricingPhase>` plus `freePhase` / `introPhase` / `fullPricePhase` / `hasFreeTrial` helpers, so a paywall can render "3 days free, then ₺39.99/week" dynamically from the offer the SDK auto-selected (RevenueCat / Adapty parity). Each `AppActorPricingPhase` carries the ISO-8601 `billingPeriod` (with a parsed `period` of `AppActorSubscriptionPeriod`), `formattedPrice`, `priceAmountMicros`, `currencyCode`, `billingCycleCount`, `recurrenceMode` (`AppActorRecurrenceMode`), plus computed `isFreeTrial` and `paymentMode` (`AppActorOfferPaymentMode`). Existing `price` / `localizedPriceString` fields are unchanged (still the full recurring price); Apple and one-time products expose an empty list.
- Changed: Google Play subscription purchases that do not name an explicit offer (`offerId == null`) now auto-apply the best eligible offer Play returns for the base plan — the longest free trial, else the cheapest introductory price, else the base plan itself (RevenueCat parity). Previously such purchases always resolved to the base-plan token at full price, even when the user was eligible for a free trial. Ties resolve deterministically to the first offer in Play's order. Opt an offer out of auto-selection by adding the `aa-ignore-offer` tag to it in Play Console; explicitly pinned offer ids keep today's exact-match behavior (including the base-plan fallback and ambiguity fail-fast).
- Added: subscription offer payloads now capture Google Play offer tags and the full pricing-phase list internally (previously only the final recurring phase was kept), enabling trial/intro-aware ranking and future trial-period exposure.
- Fixed: offerings enrichment no longer drops a package when the store adapter resolves it to a different offer than the backend named (offer auto-selection, or the 2.3.13 base-plan fallback for a pinned-but-unavailable offer) — the resolved product is now also indexed under the request's key.

## 2.3.13

- Fixed: a Google Play subscription purchase that names a specific offer (e.g. a free trial) now falls back to the base plan when Play does not return that offer for the user — most commonly a returning / trial-ineligible user for whom Play omits the offer. Previously the product was dropped or an `InvalidConfiguration` was thrown, so a returning user could not subscribe at all; now they are charged the standard base-plan price (matching RevenueCat and Adapty). The fallback only ever resolves to the base plan (never a different offer), and logs a warning so a misconfigured/typo'd offer id stays observable.

## 2.3.12

- Added: entitlement state now seeds from the persisted cache (and, on a cache miss, from local Play Billing purchases) at cold start, before the network refresh.
- Improved: the automatic device-attribute sync is skipped when nothing changed since the last confirmed delivery, removing a redundant per-launch network write.

## 2.3.11

- Fixed: a corrupt or forward-incompatible `receipt_queue.json` is now quarantined to a `.corrupt` sidecar instead of being deleted, so a single bad record no longer wipes every queued (paid) receipt. The sidecar is purged on `clear()`/`reset()` so it never retains receipt data past a logout. (audit android-7)
- Fixed: `AppActorBridge.setFallbackOfferings` now decodes off the caller thread and delivers callbacks on the main thread via `launchAsync`, matching every other bridge method; malformed JSON still surfaces as `CODE_DECODING`. (audit android-12)
- Cleanup: `purchaseDateString()` delegates to the shared `AppActorIso8601` formatter instead of re-implementing a per-call `SimpleDateFormat` (byte-identical output). (audit android-25)

## 2.3.10

- Refactor: decomposed the 2357-line `AppActorPaymentProcessor` god-class into a ~1082-line orchestrator + 6 focused collaborators (`AppActorReceiptQueueDrainer`, `AppActorRestoreSyncCoordinator`, `AppActorRetryWakeScheduler`, `AppActorIdentityTransitionBuffer`, `AppActorPendingPurchaseRegistry`, `AppActorOfflineCustomerInfoBuilder`). Strictly behavior-preserving (no logic, ordering, error-handling, or lock-semantics change; shared `pipelineMutex` stays in the orchestrator, exclusive locks moved with their state). Internal-only — public API unchanged. (audit android-1)

## 2.3.9

- Fixed: offline entitlement fallback now unions store-derived keys with the cached server-authoritative set instead of returning only store-derived keys, so promo/grant/cross-platform entitlements are no longer dropped offline. (audit android-3)
- Fixed: entitlement `willRenew` is now `false` when `unsubscribeDetectedAt` is set (was derived from active/grace status, so cancelled-but-active subscriptions wrongly reported `willRenew = true`). (audit android-4)
- Fixed: the retry-wake scheduler guards all shared state under a dedicated lock with an identity-checked completion cleanup, closing a data race. (audit android-6)
- Fixed: blank-argument validation errors now surface as `CODE_VALIDATION` (`InvalidConfiguration`) instead of `CODE_UNKNOWN`. (audit android-10)
- Fixed: the receipt-queue and posted-ledger stores retry the atomic rename instead of falling back to an in-place `writeText`, so a failed rename can no longer truncate the durable file. (audit android-19)
- Changed: `reset()` / `AppActorBridge.reset()` no longer clear registered listeners, so customer-info / receipt-pipeline / deferred-purchase callbacks keep working after a reconfigure (previously they could go silent because event listening is idempotent). Callback delivery is now session+identity-epoch guarded, so stale callbacks from a superseded session/identity are dropped rather than fired.

## 2.3.8

- Published the current Android SDK line with MIT-aligned Maven metadata so Central matches the repository license.

## 2.3.7

- Harden automatic profile context refreshes during identity transitions and keep the post-transition refresh off the `logIn`/`logOut` return path.

## 2.3.6

- Automatically sync privacy-safe profile context during `configure()` while keeping identifier collection behind `collectDeviceIdentifiers()`.
- Dropped invalid non-alpha-2 locale country values from automatic profile context so best-effort context cannot poison the attribute queue.

## 2.3.5

- Aligned bridge, Java facade, and plugin `syncPurchases` semantics with quiet purchase sync.
- Kept `drainReceiptQueueAndRefreshCustomer` as the explicit queue-drain API for advanced/internal use.

## 2.3.4

- Added optional purchase placement forwarding for explicit purchase receipts.
- Omitted blank and overlong placements before receipt submission to match backend limits.
- Preserved null placement for restore, sync, background update, and webhook-originated transactions.

## 2.3.3

- Added attribution helper null-clear support for campaign, creative, keyword, ad, ad group, and media source fields.
- Rejected unsupported Android purchase quantities at the plugin bridge instead of silently ignoring them.
- Kept install referrer retries available when no referrer is recorded and capped stale attribution snapshots with queued users.

## 2.3.2

- Added customer attribute polish for RevenueCat-style migration helpers, nullable custom-attribute unsets, profile validation, and typed date payload parity.
- Expanded Android system profile-current context with platform, wrapper platform, and timezone metadata while keeping explicit helpers for sensitive identifiers.
- Updated the Android plugin bridge to keep `set_attributes` developer-custom only, reject null bridge values in favor of `unset_attribute`, and decode typed date envelopes from Flutter.

## 0.1.3

- Classified background purchase updates as queued source intent while preserving explicit foreground purchases for backend billing classification.
- Kept boot, sync, restore, and retry receipt paths from being treated as new subscriber purchase intent.

## 0.1.2

- Added source intent tagging for purchase, restore, and sync receipt flows while preserving queued purchase intent across retries.
- Kept restore and sync replays distinguishable from live purchase submissions for backend billing classification.

## 0.1.1

- Clarified restore, reinstall identity, main-process, and retryable receipt queue policies in the Android SDK documentation.
- Removed stale retry-attempt exhaustion helpers so retryable receipt failures remain queued instead of implying a dead-letter threshold.
- Preserved cached Play Store storefront country code on receipt submissions.

## 0.1.0

- Added Google Play purchase price and currency propagation from resolved Play Billing products into receipt submissions.
- Persisted receipt queue price metadata so retries and delayed drains keep transaction economics intact.
- Updated the Android plugin bridge offering payloads with `price_amount_micros` for Flutter visibility.

## 0.0.9

- Resolved Play Billing lookups through `storeProductId` while preserving logical public product identifiers.
- Buffered live purchase updates during identity transitions against the captured previous identity and suppressed stale-user deferred callbacks.
- Restored same-user login deferred purchase callbacks and customer info publishing when the buffered purchase still belongs to the current user.
- Surfaced offline entitlement bridge errors and routed debug events through the SDK log handler/plugin `sdk_log` event stream.
- Persisted one-time offline catalog keys using store product identifiers for consumable and non-consumable recovery.

## 0.0.8

- Established the local `appUserId` during `configure()` and aligned startup flows around the resolved local identity.
- Switched `logOut()` to the local-only anonymous reset flow and removed the backend logout dependency from the Android SDK surface.
- Tightened bootstrap sequencing so offerings warmup runs in the background while purchase sync, dead-letter retry, and customer refresh complete deterministically.
- Extended bridge/plugin configure flows with optional `appUserId` support and refreshed Android release metadata for Maven Central publishing.
