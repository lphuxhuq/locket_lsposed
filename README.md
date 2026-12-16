# LocketX

Modern LSPosed module for `com.locket.Locket`, built on libxposed API 102.

## Auto-patch

LocketX intercepts both React Native bridge loaders and bridgeless `ReactInstance` loaders. It reads the Hermes bundle actually selected by the installed APK, resolves target properties and functions by name/structure, then writes a validated patched copy into the app cache.

When Locket is updated:

1. Android restarts the target process.
2. LocketX reads the new bundle source hash.
3. A changed hash removes only stale `lx_gold_*` cache files.
4. The new bundle is discovered and patched without APK version codes or fixed byte offsets.
5. The patched HBC is fully walked again and its SHA-1 footer is regenerated before Hermes loads it.

Compatible updates using **Hermes bytecode v96** and the known semantic names are handled automatically. Unknown HBC versions or ambiguous/renamed targets fail closed and load the original bundle; LSPosed logs contain the exact reason.

## Native builds (Locket 2.x)

Locket 2.x is no longer React Native: the APK ships no `com.facebook.react.**` classes, no
`.bundle` asset and no Hermes library, so there is nothing for the bundle patcher to find.
Gold there resolves through Firebase Remote Config, read back from one immutable snapshot
object built as `(long, Map<String, String>)` with a truthy `(String) -> boolean` accessor:

```text
gold = override || snapshot.a("android_gold_subscription_override")
```

The module scans the target's own dex at process start and resolves that snapshot class by
shape - `(long, Map)` constructor, a `java.util.Map` field, a `(String)Z` accessor - because
R8 renames it on every release (`q85` in 2.4.1). Measured on 2.4.1: 4 APKs scanned in 87 ms,
exactly one candidate. It then applies an override table to that one map in the constructor
(the layer that survives R8 inlining) and answers the accessor as a second layer:

- `android_gold_subscription_override` -> `true`
- the 12 feature gates the server ships `false` -> `true` (`beta_features_enabled`,
  `moment_views_enabled`, `music_caption_enabled`, `overlay_navigator_enabled`,
  `calendar_rewind_enabled`, `reply_moment_photo_enabled`,
  `rollcall_memories_streaks_enabled`, `rollcall_tap_to_tag_enabled`,
  `share_history_prompt_enabled`, `user_data_export_enabled`,
  `android_user_data_export_enabled`, `widget_stale_state_enabled`)
- history ads and their reporting -> `false`

Everything else - other gates, experiment variants and the upsell configuration - passes
through untouched. The table lives in `NativeGateHook.OVERRIDES`.

## Video recording (Locket 2.x)

- **30-second limit.** Locket 2.4.1 hard-codes a 2.5 s cap in three places: the capture
  state's `videoDurationMillis`, the auto-stop coroutine, and `FileOutputOptions` duration.
  The module rewrites all three to 30 s and suppresses the 2.5 s auto-stop, so CameraX records
  until the 30 s duration event. The camera-screen progress ring is seeded from `ol2` and is
  also rewritten to 30 s; it is Choreographer-driven and independent of the encoder clock.
- **Audio on posted videos.** Locket does not declare `RECORD_AUDIO`, so its CameraX pipeline
  is silent. LocketX declares the permission in its own app, records the microphone in a
  foreground helper service, and exposes it to the hook over a loopback socket
  (`127.0.0.1:38913`). On the recording Finalize event the hook muxes an AAC track into the
  MP4, and a second hook keeps the track from being removed by Locket's Media3 transcoder.
  Open LocketX once after installing to grant the microphone permission and start the
  bridge; the foreground notification must stay alive while recording. Video bitrate is
  capped to keep the 30 s result under Locket's 6 MiB upload check.

The gold badge is not part of this: it is a per-user enum (`ProfileBadge.locket_gold`) written
by the app's own `GoldBadgeRequest` call. Tapping the badge toggle with the module active
sends that request, but the backend rejects it for an account without a real `Gold`
entitlement and the toggle reverts within seconds. A local-display patch was not shipped;
see `docs/badge-2.4.1.md` for the call sites.

Native diagnostics in the LSPosed log:

```text
native gate: scanned 4 apk(s) in 67ms, 1 candidate(s)
native gate: ctor q85.<init>(long, Map)
native gate: snapshot rewritten, 15/15 overrides (348 keys)
```

A kill switch makes A/B possible on one build: `touch files/lx_gate_off` in the target app's
data directory, restart Locket, and every gate read passes through unmodified.

## Supported loaders

- `CatalystInstanceImpl.loadScriptFromAssets/File`
- `CatalystInstanceImpl.jniLoadScriptFromAssets/File`
- `ReactInstance.loadJSBundleFromAssets/File`

## Requirements

- Android 8.0+
- LSPosed/libxposed framework API 102+
- Scope: `com.locket.Locket`

## Install

1. Install the LocketX APK.
2. Enable LocketX in LSPosed and select `com.locket.Locket` as scope.
3. Force-stop Locket and open it again. Hot reload alone cannot add newly introduced hook targets.

## Build

```bash
./gradlew --no-daemon :app:testDebugUnitTest :app:assembleRelease
```

Required toolchain: JDK 17, Android platform 37 and build-tools 37.0.0. Local signing values belong in ignored `keystore.properties`; without it, Gradle uses the machine's debug key.

Release output:

```text
app/build/outputs/apk/release/app-release.apk
```

## Auto update

The manager screen checks the latest GitHub release when it starts (and on **Check for
updates**). When the release tag is newer than the installed version it downloads the APK
asset to the app cache and opens the system installer; the first run asks for the
"install unknown apps" permission. Network failures only change the status line.

## Automatic release asset

Pushing a `v*` tag, or publishing a GitHub release, runs the build workflow in
`.github/workflows/build.yml`. On success it creates the release if missing and uploads
`lsposed_locket_gold.apk` (or replaces the asset on an existing release, `--clobber`).

The workflow signs with a persistent key when the repository secrets are present:
`SIGNING_KEYSTORE_BASE64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`,
`SIGNING_KEY_PASSWORD` (base64 of the keystore file, then its passwords and alias).
Without them the build falls back to the runner's debug key, whose signature changes per
run and therefore cannot update an installed APK.

## Update diagnostics

Filter LSPosed module logs for `LocketX`. A successful first load after an APK update includes:

```text
gold: APK bundle changed ... regenerating
gold: hbc=96 ... -> patched ...
gold: patched bundle loaded via ...
```

An unchanged APK reuses the validated cache:

```text
gold: reusing cached lx_gold_....bundle
```

## Repository safety

The repository excludes APKs, extracted proprietary bundles, local SDK paths, signing keys and credentials. CI compiles source and uploads a workflow artifact; release signing remains local unless repository secrets are configured explicitly.

## Credit

**TuanMeta**
