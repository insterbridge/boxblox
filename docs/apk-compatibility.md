# Roblox APK compatibility and updates

## What “outdated” means

Three different versions matter, and they are not the same thing:

- **Older Roblox APK:** older than some other available client release. Older by itself does not make an archive invalid to import.
- **Wrapper reference target:** `RobloxStore.HOOKED_VERSION` is **2.750.2046**. This is the reference the native mouse hooks were written against, not a supported-version range and not a promise that every client build works end to end.
- **Roblox service minimum:** the client versions Roblox currently accepts for sign-in and joining. That is service policy, not a constant in this repo.

**Service policy is unknown here.** This repository does not establish a current minimum version, cutoff, or exact server rejection. An imported build can pass local checks and still fail to sign in or join.

## What the wrapper does today

Boxblox does **not** download or update Roblox for you. Imports are explicit copies.

- **Import from files:** choose a complete XAPK, or the matching base APK and arm64 split together.
- **Use the installed Roblox:** copies the archives from the official app already on the device. Updating the official app later does not update that retained copy; import again to pick up newer archives.

Both older and newer imports are allowed if they pass the actual checks:

- Every archive must belong to `com.roblox.client` and pass the pinned Roblox signing-certificate and signed-payload verification.
- Base and splits must share the same **version code**.
- The set must contain exactly one base APK with DEX and the required `libroblox.so` for the selected ABI (the current device workflow is arm64).

These checks decide whether an archive can be imported, not whether the client will run correctly or be accepted by Roblox services. See [RobloxStore][store] (`importInstalledRoblox`, `prepare`, `prepareSnapshot`, `ROBLOX_CERT_SHA256`, `ROBLOX_PACKAGE`, `ABI`, `REQUIRED_LIB`).

**Account and cache:** the signed-in account fields are carried between builds through the wrapper's own `files/account/` copy, so signing in or out on one build applies to the next one launched without letting an unseeded fresh build clobber a signed-in session. All other guest settings and game data remain per-build. Guest cache and code cache are written to the app's real cache directories under a per-build subtree (cleaned up when a build is deleted), so Android can trim them and does not count them as app data; an older build's `data/cache` is moved or merged there once.

On launch, a version name different from **2.750.2046** shows **“Untested Roblox version”**. That warning does not reject the build by itself: `MainActivity.onLaunch` warns and continues toward starting the guest. Other preparation or runtime failures can still stop launch. See [MainActivity][launcher] and [strings][strings].

The mouse enhancement selects a layout only when exact native instruction fingerprints match. It supports 2.750.2046, 2.748.1527, and 2.745.1142; every other build keeps the safe fallback. For 2.750.2046, the matching base APK is SHA-256 `952e0dea51f421f495d3447696646171c629f50cba66f7092a81c7d92db583c5` (version code **25104**), the arm64 split is SHA-256 `f9c0192b46d16f5869f79a8be80723e2c60aa7057ac5963f6f490baeb03e4a53`, and the arm64 engine is SHA-256 `5249f241dcc63dc2ea573355ec3a1526a694a84206d2ab2a39ef489d5e44bf28`. The package and Roblox signing certificate match the previous reference.

Current-build checks: `NativeInputInterface` retains its getter/button/move signatures; the `zj.q.e(MotionEvent)` path still maps Android `getActionButton() - 1`, so the native secondary button remains 1. The generic/captured listener checks still request or release capture around `nativeGetMainWindowIsMouseLockedCenter`. The native getter is `0x2a4e088` and calls accessor `0x2078e18`, then getter `0x58f5718`; it loads WindowInputState at guard offset `0x13e8` and MouseBehavior at state offset `0x90`, between the two engine synchronization helpers. Previous 2.748.1527 and 2.745.1142 profiles are preserved rather than overwritten.

The identity config moved from `bh.b1` to `og.k0`. Its `j` is the User-Agent, `k` is assigned from the tablet resource boolean, and `l`/`m` are the ChromeOS/leanback feature booleans. `j()` returns the ChromeOS boolean, `l()` the tablet-or-ChromeOS predicate, `p(Context)` assigns `k`/`l`/`m`, and `e(Context, String)` builds the User-Agent. Java identity adjustments resolve only a complete known signature; a missing or changed shape reports failure rather than guessing fields.

2.750 also changed AndroidX lifecycle startup: `ProcessLifecycleOwner` is now `androidx.lifecycle.ProcessLifecycleOwner` with singleton `i`, and its initializer is `androidx.lifecycle.ProcessLifecycleInitializer` backed by the `f5.a` AppInitializer graph. `WrapperApplication` seeds the pending set and invokes the initializer's own `create(Context)` after verifying its contract; retained 2.748 builds use the old `o`/`h0` path. `JNIActivityLifecycleCallbacks` declares no DEX constructor, so `GuestLifecycle` falls back to JNI `AllocObject` when no constructor exists. `nativePreloadFlagOverrides` is absent from the 2.750 DEX while the native symbol remains in `libroblox.so`; flag overrides therefore use the local `ClientAppSettings.json` path and report the unavailable preload as a non-fatal diagnostic.

Other assumptions can break independently: guest application/activity classes, `NativeInputInterface`, obfuscated listeners/button translation, the resolved identity config fields, resources/theme, and loader behavior. See [GuestInstrumentation][instrumentation], [GuestContext][context], [GuestClassLoader][loader], and the mouse-capture implementation in this tree. Importing a different Roblox build does not upgrade the wrapper’s hooks; hooks ship with the wrapper.

### Audio

The guest owns FMOD initialization. The wrapper supplies the guest Application's context and resources, but does not call `org.fmod.FMOD.init(Context)` or `close()`. The reference client has its own init call sites. Adding a wrapper call can register the headset receiver before the guest registers it; `checkInit()` only tests whether a context was assigned, not whether playback started. [GuestLifecycle][lifecycle] forwards `JNIActivityLifecycleCallbacks` and `PlatformSystemDialogHandler.INSTANCE`, and `WrapperApplication` initializes `ProcessLifecycleOwner` on the real `Application` when its verified contract matches; any causal link to audio remains unproven on-device.

Required engine loading and guest Application startup refuse launch on failure. Preparation is reusable only after successful completion (re-sending any updated flag overrides before the first guest activity starts); a failed cold-start attempt triggers at most one clean-process restart from **Launch** before surfacing the error.

The guest AssetManager mounts the base APK first and all verified splits afterward, preserving the splits' retained order. A refused mount discards the incomplete manager and retains the existing logged host-resource fallback. Split asset access and guest-owned FMOD initialization still require Android playback validation; JVM checks alone cannot establish that an output route works.

**Retained 2.745.1142 audio evidence:** at that investigation the phone used **2.745.1142**, version code **20136**. Its matching base APK (SHA-256 `fff6fcb4b29a8d4ecf294e249ec4dd473a0dcabae01ceb4c063466145742498a`) and arm64 engine (`3d3dc6e858676b2a1bdbde94d5a20c5ff4ff5e88d2ed066f683a7da76487b319`) confirm that `checkInit()` tests `gContext != null`, while `init(Context)` assigns the context and registers a receiver. A false `checkInit()` takes a different output-selection branch; it does **not** itself return error 28. The previous missing-context root-cause claim was not established.

**Fresh device evidence:** after entering an experience, the raw engine log for the session started at `2026-11-15T05:51:04Z` recorded a new error at `06:12:46.741Z`, and the live settings screen showed `NoSound Driver`:

```
Error [FLog::FMOD] FMOD API error, FMOD_RESULT:28, functionname:System::init, functionparams:600, 131076, 0x0
Error [FLog::Audio] FMOD initialization failed with error code 28!
```

`FMOD_RESULT:28` is `FMOD_ERR_INTERNAL`. This failure was recorded **with the old wrapper bootstrap** and lifecycle registration. Android had selected the HyperX USB headset for media; HDMI was also connected. On the same installed APK, a later speaker session opened and started an AAudio stream and playback was audible. These sessions do not isolate USB from DeX or establish the failing native operation. To compare builds or routes, use the same experience, set the route before a fresh launch, and distinguish Java initialization, stream start, and audible playback.

Read the raw engine logs under the selected build's `files/appData/logs` and correlate their embedded timestamps with the launch being investigated. The removed background watcher copied old lines into `files/diag.txt` as `audio| …`, repeated overlapping lines, and stopped after 80 copied lines. The earlier repeated `04:47:51Z` error was replayed historical data, not two new failures. Existing `audio|` entries are not fresh runtime evidence. A missing audio line does not prove that no output was attempted.

Native debugger attachment can stop all application threads. A failed debugger-client connection must be followed by prompt resume or detach; leaving the app stopped can cause an Android ANR. That debugger-induced hang must be investigated separately from the audio failure.

[lifecycle]: ../wrapper/app/src/main/java/app/boxblox/GuestLifecycle.java

### Evidence limit

The matching 2.750.2046 base DEX and native library were compared offline. Static instruction/layout agreement is not device proof: sign-in, home/join, Roblox service acceptance, desktop identity, and the full mouse matrix remain to be tested after installation. Audio investigation is paused separately; these checks do not validate audio behavior.

## Trying another build safely

1. Keep the previous imported build in **Builds** before testing a new one. Record the wrapper commit/version, Roblox version/code, and build hash. Save the full diagnostic log before switching:
   `adb shell run-as app.boxblox cat files/diag.txt > diag-before-switch.txt`
2. Import a complete XAPK, or the matching base APK and arm64 split together. Do not mix releases. If you use the installed Roblox, import the archives from the specific installed version you mean to test.
3. Select the imported build in **Builds** and press **Launch**. A version warning is informational. If the engine was already used in this process, the launcher restarts for a clean session.
4. Verify sign-in, the home screen, joining an experience, and the intended desktop/session identity. For mouse changes, test the full matrix: shift lock on/off, edge-crossing right-drag, stationary hold, repeated drags, menu/ESC/F1, and focus/pause transitions. Record visible behavior together with diagnostics, not just a capture-request message.
5. Remove the previous build only after the new one passes the checks you care about. To roll back, select the preserved previous build and launch it again. Rollback is only useful if Roblox still accepts that client.

Selection and restart are handled in [MainActivity][launcher] (`showImportChooser`, `selectBuild`, `onLaunch`). The account is shared across builds; other guest settings and game data are per-build, so selecting an older build does not restore that build's earlier settings or session. Deleting a build removes its retained files and build-local data but does not sign out the shared account. See [RobloxStore][store] (`selectedBuild`, `select`, `delete`) and [GuestContext][context].

## Maintainer checklist for a new hook reference

- Obtain matching base DEX and native library from the same new version. Record version name/code, archive hashes, native hash, and ABI.
- Compare native JNI signatures, getter/helper code, and layout fingerprints. Separately compare Java button translation, generic/captured listeners, reflection targets, resources/theme, and loader assumptions.
- Do not just bump `HOOKED_VERSION`, repin constants to a mismatch, or bypass signer/fingerprint checks. Derive changed fingerprints and offsets from matching artifacts and reviewed access paths; a warning-free launch is not evidence.
- Update only the assumptions that are established to have changed, along with tests/docs. Run the host/native and JVM suites, then verify on-device (sign-in, home, joining, identity, and the full mouse matrix). Report artifact versions and observations separately from service-policy unknowns.

[store]: ../wrapper/app/src/main/java/app/boxblox/RobloxStore.java
[launcher]: ../wrapper/app/src/main/java/app/boxblox/MainActivity.java
[strings]: ../wrapper/app/src/main/res/values/strings.xml
[native]: ../wrapper/app/src/main/cpp/guest_native.cpp
[instrumentation]: ../wrapper/app/src/main/java/app/boxblox/GuestInstrumentation.java
[context]: ../wrapper/app/src/main/java/app/boxblox/GuestContext.java
[loader]: ../wrapper/app/src/main/java/app/boxblox/GuestClassLoader.java
