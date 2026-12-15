# Changelog

All notable changes to the Scout mobile RUM SDKs published from this repository:

- **scout-core** — shared Kotlin Multiplatform core (OpenTelemetry span/metric/log pipeline, batching, offline buffer, crash persistence)
- **scout-android** — Android SDK (auto-instrumentation: taps, screens, HTTP, ANR, crashes, vitals)
- **scout-ios** — iOS SDK (Kotlin/Native engine + `ScoutKit` Swift wrapper, distributed as an xcframework)
- **scout-kmp** — unified Kotlin Multiplatform facade that apps depend on

Each SDK is published to Maven Central independently via its own tag (`core-`, `android-`, `ios-`, `kmp-`). Releases are cut in coordinated waves; every entry below lists the per-SDK versions that shipped together. Versions are not aligned across SDKs — a wave bumps only the SDKs that changed, so version numbers can skip.

The format is based on [Keep a Changelog](https://keepachangelog.com/).

## 2026-12-15 — scout-core 0.1.13 · scout-android 0.1.14 · scout-ios 0.1.14 · scout-kmp 0.1.16

### Added
- **`beforeSend` on iOS.** A Swift app can pass `beforeSend:` to `Scout.start(…)` (or `Scout.startBridge(…)`) to edit or drop data before it is sent. Before this, the filter existed only for apps that build a `ScoutConfig` (Android and scout-kmp). Attached layers on iOS can call `ScoutEngine.setBeforeSend` before `configure`.
- **`ScoutBeforeSend`** constants for what the filter sees for a log: `LOG`, `LOG_MESSAGE`, `LOG_SEVERITY`.
- **Key constants for Swift apps:** `Scout.Attributes`, `Scout.Spans` and `Scout.BeforeSend` (e.g. `Scout.Attributes.urlFull`, `Scout.BeforeSend.logMessage`). The Kotlin `ScoutAttributes`, `ScoutSpans` and `ScoutBeforeSend` can't be seen from an app that imports only ScoutKit, so filters had to type the keys as strings.

### Changed
- **`beforeSend` now runs on every signal.** Before this, it ran only on spans, when they started. Now:
  - **Logs** (`logInfo`, `logError`, … and logs forwarded from Flutter or React Native) are filtered with `name = "log"`. The message is in `attributes["log.message"]` and the severity in `attributes["log.severity"]`, and both can be edited.
  - **Metrics** (gauges and forwarded metrics) are filtered with the metric name. Attributes can be edited; the value can't.
  - **Spans started and ended separately** (HTTP calls, screens) are filtered once, when they end, with every attribute, so attributes added at the end (status code, final URL) are included. Previously they were filtered at start and end attributes went out unfiltered. A dropped screen now still keeps the spans recorded on it in one trace; before, those spans lost their parent.
  - **A screen** is also filtered when it starts, for the copy kept on the device in case the app dies on it, so nothing the filter removes is stored at rest. If the app dies on that screen, that copy is sent on the next launch; otherwise the live span is sent, filtered when it ends.
  - **Anything sent to Scout from inside the filter** (e.g. a log through a helper) is dropped, instead of recursing until the stack overflows.
- **A `beforeSend` that throws an `Exception` now drops the item.** Previously the exception reached the caller.
- **For Android and scout-kmp apps that already use `beforeSend`:**
  - `beginSpan` / `beginScreen` no longer return `null` for an item your filter drops, because the filter now runs when the span ends.
  - A first-party HTTP call your filter drops has already sent its `traceparent` header, so your backend's spans for it point to a parent that never arrives.
  - The filter now sees HTTP spans with their end attributes, such as `http.response.status_code` (an `Int` on Android; a string on iOS).
  - Dropping `screen_view` doesn't hide a screen's name: every span and crash report on that screen also has `screen.name`. Filter `screen.name` on every item to hide it.

## 2026-11-13 — scout-core 0.1.12 · scout-android 0.1.13 · scout-ios 0.1.13 · scout-kmp 0.1.15

### Added
- **Runtime kill switch: `enabled` / `setEnabled` / `isEnabled`.** Your app can now turn RUM fully off and on in the same process, for example outside working hours, including when WorkManager wakes a background service at night. Pass the initial state with `ScoutConfig(enabled = …)` (Swift: `Scout.start(…, enabled:)`; scout-kmp: the same `ScoutConfig`) and flip it with `Scout.setEnabled(…)`. `setUserSampling(false)` was not enough: it waits for the next session and still sends logs and metrics.
  - **While disabled nothing leaves the device and nothing is buffered.** No spans, logs, metrics, errors, crashes or ANRs, regardless of `alwaysCaptureErrors`. No OTLP request is made and nothing is written to the offline buffer.
  - **No session is counted.** A launch with `enabled = false` does not create, resume or extend a session and emits no startup or lifecycle telemetry. Android `Scout.sessionId` returns `null`; the core `sessionId` returns the last ended id, which is never exported.
  - **Turning off** flushes what was already recorded, ends the session (it is not resumed by a later launch), then drops everything, including spans still open.
  - **Turning on** starts a fresh session linked by `session.previous_id`, with sampling resolved like any new session.
  - **Crashes while disabled are never reported later.** JVM crashes are not persisted while disabled. Native crash files, `ApplicationExitInfo` records and KSCrash reports written while disabled are dropped on the next launch (the SDK stores `scout.disabled_since` to tell them apart). A crash from an earlier enabled run waits for the next enabled point.
  - **Not persisted.** Pass `enabled` on every launch. A `setEnabled` call before init is held and wins over the config value. Repeating the current value is a no-op.
  - **Hybrid apps.** `bridgeContext()` carries `scout.enabled`. Attached layers forward with `ScoutBridge.setEnabled` on Android or `ScoutEngine.setEnabled` on iOS.
  - **Follow-ups.** Each Android process takes its own `enabled`; cross-process propagation is not done yet. The WebView bridge does not follow the switch yet.

## 2026-11-05 — scout-core 0.1.11 · scout-android 0.1.12 · scout-ios 0.1.12 · scout-kmp 0.1.14

### Added
- **User-based sampling: `userSampling` / `setUserSampling`.** Previously every session was sampled independently, so one user ended up with some sessions kept and others dropped. Your app can now decide per user, typically from its own remote config: `true` keeps all of that user's sessions, `false` drops their spans, and `null` (the default) keeps today's per-session roll at `sessionSampleRate`. Pass the last-known value at init with `ScoutConfig(userSampling = …)` (Swift: `Scout.start(…, userSampling:)`), and later updates with `Scout.setUserSampling(…)`.
  - **Decided once per session.** A value takes effect at the next session start (idle timeout, max duration, next launch, or user switch) and never changes the session in flight. A resumed session keeps its decision.
  - **A "no" user still sends logs and metrics.** Only spans are dropped. Error-class spans (`error`, `app_crash`, `native_crash`, `anr`, `ui_hang`) still pass while `alwaysCaptureErrors` is on.
  - **Persisted.** The latest value is stored (`scout.user_sampling`), so a launch that passes nothing at init still honours it. A non-null init value wins over the stored one. `clearUser()` resets it.
  - **User switches start a new session.** `clearUser()`, and `setUser()` with an id different from the previous one, rotate the session, but only while user sampling is in play. Apps that never use the feature see no extra sessions.
  - **`session.sampling_source` = `user` | `fallback`** is stamped on spans and logs, so you can verify in Scout that your values are honoured.
  - **Hybrid apps.** The owner's `bridgeContext()` carries `session.sampling_source`. Attached layers forward their value with `ScoutBridge.setUserSampling` on Android or `ScoutEngine.setUserSampling` on iOS. On Android it is a no-op in a non-main process, which follows the main process's decision.

### Changed
- **Gauges from sessions sampled out by a user "no" are now exported.** Gauges from sessions sampled out by the `sessionSampleRate` roll are still dropped, as before.

### Fixed
- **Forwarded logs carry the owner's session.** Logs forwarded by an attached layer (Flutter in delegated mode) kept that layer's own `session.id` and sampling attributes, so they could not be joined to the session the owner exported. The owner's `session.id`, `session.type`, `session.sampled`, `session.sampling_source` and `user.anonymous_id` now win, as they already did for bridged spans.

## 2026-10-23 — scout-core 0.1.10 · scout-android 0.1.11 · scout-kmp 0.1.13

### Security
- **OkHttp 4.12.1 on Android (bad-roots mitigation).** `ktor-client-okhttp` 3.2.3 pulls in `okhttp` and `okhttp-sse` 4.12.0, which predate OkHttp's mitigation for bad certificate roots. `scout-core` and `scout-android` now import `okhttp-bom` 4.12.1 as a platform, so consumers resolve the patched version for both artifacts without any change on their side. Apps that already depend on a newer OkHttp (for example 5.x) keep their version.
  - scout-ios is unaffected and not re-released: the iOS engine uses Ktor's Darwin client, and OkHttp is never part of the xcframework or the iOS klibs. scout-kmp 0.1.13 keeps pinning scout-ios 0.1.11.

## 2026-10-01 — scout-core 0.1.9 · scout-android 0.1.10 · scout-ios 0.1.11 · scout-kmp 0.1.12

### Added
- **Cellular generation on every span: `network.connection.subtype`.** `network.connection.type` only ever distinguished transports (`wifi` / `cellular` / `ethernet`), so a 5G session and an EDGE session were both just `cellular`. The dynamic-attribute provider now also reports the radio access technology — `nr`, `nrnsa`, `lte_ca`, `lte`, `hspap`, `umts`, `edge`, … — using the OpenTelemetry `network.connection.subtype` value space, and only while the active transport is cellular.
  - **Android** reads `TelephonyCallback.DisplayInfoListener` on API 31+, which needs no permission and distinguishes 5G NSA (`nrnsa`) and 5G Advanced (`nr`) from the LTE anchor the base network type reports. Below API 31 it falls back to `TelephonyManager.getDataNetworkType()`, and only when the host app already holds `READ_PHONE_STATE` — the SDK never declares nor requests that permission, and reports no subtype instead.
  - **iOS** reads `CTTelephonyNetworkInfo.serviceCurrentRadioAccessTechnology`, which is unaffected by the iOS 16 `CTCarrier` deprecation.
  - Forwarded spans from bridged SDKs (scout-flutter, and web pages relayed through it) inherit the value, since the dynamic provider runs for every ingested span.
  - The API 31+ path is callback-driven, so the first spans of a launch — typically `app_startup` and the earliest vitals — can ship before the first `onDisplayInfoChanged` arrives and carry no subtype. Reading it synchronously at install time would require `READ_PHONE_STATE`, which is not worth a permission prompt.

## 2026-08-04 — scout-core 0.1.8 · scout-android 0.1.8 · scout-ios 0.1.10 · scout-kmp 0.1.10

### Added
- **MetricKit diagnostics in the Kotlin/Native iOS engine.** `MXCrashDiagnostic` and `MXHangDiagnostic` payloads are now subscribed and reported by the engine itself, so KMP and bridge consumers receive iOS crash/hang telemetry (previously only the Swift `ScoutKit` wrapper subscribed).

### Changed
- **`maxOfflineStorageMb` is now enforced.** The offline buffer prunes `cache/scout_offline` with FIFO (oldest-first) eviction once the directory exceeds the configured cap, on a periodic schedule and on `forceFlush()`.

### Removed
- **Unenforceable offline item-cap config knobs** `offlineMaxTraceItems`, `offlineMaxMetricItems`, and `offlineMaxLogItems` were dropped from `ScoutConfig` — the underlying persisting processor never honored per-signal item counts. Size-based capping via `maxOfflineStorageMb` replaces them.

## 2026-07-27 — scout-core 0.1.7 · scout-android 0.1.7 · scout-ios 0.1.9 · scout-kmp 0.1.9

### Fixed
- **Durable, cross-process crash de-duplication.** Replaced the per-launch counter with a durable filesystem ledger (`cache/scout_reported_crashes`) so a crash reported richly (with full stack trace) is never re-emitted as a thin `ApplicationExitInfo` duplicate on a later launch or from a second process.
- **Durable crash persistence.** `persistCrash` now `fsync`s the pending crash file before the atomic move and skips blank pending files on replay, so a crash's stack trace survives rapid successive crashes instead of being lost to a 0-byte file.

### Added
- **`forceFlush()` on app background** so buffered telemetry is exported before the process is suspended.

## 2026-07-24 — scout-core 0.1.6 · scout-android 0.1.6 · scout-ios 0.1.8 · scout-kmp 0.1.8

### Fixed
- **Honor the full `ScoutConfig`.** All configured batch and retry limits are now enforced end-to-end, and iOS emits a valid `traceparent` and `phys_footprint` memory metric.

## 2026-07-22 — scout-ios 0.1.5/0.1.6/0.1.7 · scout-kmp 0.1.7

### Added
- **Full config forwarding on iOS** through `configure`, `start`, and `startBridge`.

### Changed
- **Fully automated iOS publishing.** The `publish-ios` workflow is dispatch-triggered and builds the xcframework, pins the `Package.swift` checksum, publishes the klib, and creates the tag + GitHub Release in one step (no manual tagging).

## 2026-07-21 — scout-core 0.1.5 · scout-android 0.1.5

### Added
- **`reportError` on the common API** (plus a string-based `reportError` overload on Android) for manual error reporting.

### Changed
- **Unified batch/export configuration** with metric batching, an offline-buffer gate, and debug export logging in the core.
- **Vitals metrics are gated by config flags** and HTTP connections are reused on Android.
- **All iOS instrumentation moved into the Kotlin/Native engine** (crash, ANR, tap, HTTP, screen, jank, metrics), consolidating platform logic in shared code.

## 2026-07-13 — scout-core 0.1.3 · scout-android 0.1.3 · scout-ios 0.1.4 · scout-kmp 0.1.3

### Added
- **Per-component SDK version resource attributes** (`scout.core.version`, `scout.android.version`, `scout.ios.version`, `scout.kmp.version`) on all emitted telemetry.
- **`ScoutNative` product exposed for SPM consumers.**

### Fixed
- **`expect`/`actual` filesystem accessor** for metadata so the core compiles cleanly across all targets.

## 2026-07-12 — scout-ios 0.1.3

### Added
- **Bridge ingest API.** `startBridge` plus breadcrumb and metric bridge ingest, forwarded-metrics ingest, and breadcrumb replace ingest, enabling hybrid/delegating consumers (e.g. Flutter) to feed telemetry through the native SDK.

### Fixed
- **Session-rotation recursion** and a move to a **file-based pending crash store**; non-empty crash messages; `screen_load`/`view_session` durations emitted in seconds.

## 2026-07-07 — scout-core 0.1.2 · scout-android 0.1.2 · scout-ios 0.1.2 · scout-kmp 0.1.1/0.1.2

### Added
- **RUM attribute constants** in the core.
- **Device and network attributes** on Android and iOS.
- **Screen, tap, and lifecycle attributes** with delegation-aware screen tracking.
- **Dynamic framework + `ScoutNative` product** for iOS.
- **scout-kmp publishing** (publishes only the KMP facade, pinning core/android/ios).

## 2026-07-06 — scout-core 0.1.1 · scout-android 0.1.1 · scout-ios 0.1.1

### Added
- **Maven Central publishing.** Per-SDK publishing workflows so each artifact publishes only itself and pins its Scout dependencies; releases gated on CI (`make ci`).
- xcframework checksum pinning for the iOS release.

## 0.1.0 — Initial release

### Added
- **scout-android** — Android RUM SDK with auto-instrumentation, published to Maven Central (vanniktech), MIT licensed, `minSdk 26`.
- **scout-ios** — iOS SDK (Kotlin 2.3) with reportError, resource attributes, metrics, taps, jank, MetricKit, `URLSession.shared` HTTP coverage, `screen_view` root spans, breadcrumbs on error/crash/anr, and an `app_crash` span.
- **scout-kmp** — unified Kotlin Multiplatform module exposing the full manual API on iOS and KMP.
