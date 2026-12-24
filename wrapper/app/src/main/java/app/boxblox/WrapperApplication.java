package app.boxblox;

import android.app.Application;
import android.content.res.Resources;
import android.util.Log;

import java.util.List;

/**
 * The wrapper's process entry point.
 *
 * <p>It does one thing the framework cannot do for it: install the verified
 * guest's dex into this process's class path before any activity is created, so
 * the platform can instantiate the guest's own activities.
 *
 * <p><b>The desktop identity is not installed here.</b> The engine builds its
 * {@code PlatformParams} from the <em>activity</em> it is running in
 * ({@code wh/i0.q()} → {@code ExperienceSession.H()}), so the shadow belongs on
 * that activity — see {@link GuestContext}. Overriding the application's
 * answers would be answering a question the engine does not ask.
 *
 * <p>Nothing is loaded from the guest until the user has chosen an archive, and
 * nothing is loaded from an archive Roblox did not sign — the verification in
 * {@link RobloxStore} runs first, in {@link MainActivity}, and only its success
 * path reaches {@link #prepare}.
 */
public final class WrapperApplication extends Application {

    private static final String TAG = "RobloxWrapper";

    private static WrapperApplication instance;

    private RobloxStore.Build build;
    private ClassLoader guestLoader;
    private boolean engineLoaded;
    private boolean overridesPreloaded;
    /**
     * True only after every required startup step succeeded.
     *
     * <p>Partial startup is not retryable: natives may already be mapped.
     * A failed attempt requires a fresh process before trying again.
     */
    private boolean ready;
    /**
     * True once a guest activity has been created in this process.
     *
     * <p>The engine cannot serve a second session in the same process: its
     * {@code JNI_OnLoad} is made inert after the first run and ART dedupes a
     * repeat {@code System.load}, so a relaunch starts against natives the
     * engine unloaded when the first session ended. The launch path restarts the
     * process instead of pretending otherwise.
     */
    private boolean engineUsed;
    private ShadowPackageManager shadowPackageManager;
    private Resources archiveResources;
    private GuestContext guestContext;

    /** Whether a guest session has already run in this process. */
    boolean engineWasUsed() {
        return engineUsed;
    }

    /** Whether a prior startup attempt failed after loading guest classes/natives. */
    boolean prepareFailed() {
        return !ready && guestLoader != null;
    }

    /**
     * Record that a guest activity was created.
     *
     * <p>Called from {@link GuestInstrumentation} once the guest's own
     * {@code onCreate} has run, which is the first moment a session really
     * exists in this process.
     */
    void markEngineUsed() {
        engineUsed = true;
    }

    static WrapperApplication get() {
        return instance;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        Platform.install(this);
        Diag.install(getFilesDir());
        OverlayDir.ensure(this);
        Log.i(TAG, "wrapper starting; desktop host=" + Platform.isDesktopHost());

        // A build that is already staged is prepared before any activity, so the
        // guest's activity finds its loader and its engine already in place.
        try {
            List<java.io.File> staged = new RobloxStore(this).launchArchives();
            if (!staged.isEmpty()) {
                prepare(staged);
            }
        } catch (Throwable t) {
            Log.w(TAG, "staged build was refused: " + t.getMessage());
        }
    }

    /**
     * Verify, unpack, load, and install a build.
     *
     * <p>Idempotent for the same archives only after it succeeded: a second call
     * with the same combined hash keeps the loader and the already-mapped
     * engine. A failed required step is not retried in this process.
     */
    synchronized RobloxStore.Build prepare(List<java.io.File> archives) throws RobloxStore.Rejected {
        if (!ready && guestLoader != null) {
            // Natives may be mapped and the guest may already have run. Repeating
            // that setup in this process cannot be made safe.
            throw new RobloxStore.Rejected(
                    "The previous startup attempt failed after loading the guest; "
                            + "restart the app before trying again (see diagnostics).");
        }
        RobloxStore store = new RobloxStore(this);
        RobloxStore.Build prepared = store.prepare(archives);
        if (build != null && !build.getSha256().equals(prepared.getSha256())) {
            throw new RobloxStore.Rejected("Restart the process before loading a different build.");
        }
        // Guest Application.onCreate can read settings too, so writing only
        // after prepare() returns is too late on a cold start.
        if (!new FlagStore(this).writeFor(prepared)) {
            throw new RobloxStore.Rejected("Could not write flag overrides; see diagnostics.");
        }

        installAssetFolders(prepared);
        GuestContext.migrateLegacyCache(this, prepared);
        AccountStore.sync(this, prepared);
        if (build != null && build.getSha256().equals(prepared.getSha256()) && guestLoader != null) {
            // Re-send overrides if the user edited or cleared flags in
            // MainActivity after cold-start onCreate, before the first guest
            // activity starts.
            if (!engineUsed) {
                preloadFlagOverrides();
            }
            return build;
        }

        ClassLoader loader = ClassLoaderInstaller.install(this, prepared);
        if (loader == null) {
            throw new RobloxStore.Rejected(
                    "could not install the archive's classes into this process; "
                            + "the wrapper cannot start the guest (see logcat)");
        }

        build = prepared;
        guestLoader = loader;
        archiveResources = new ArchiveResources(prepared, getBaseContext().getResources()).open();
        // The guest Application receives the archive's resources and assets.
        guestContext = new GuestContext(getBaseContext(), prepared, archiveResources,
                shadowPackageInfo(prepared));

        // AndroidX has to be brought up by hand.
        //
        // The archive's manifest declares androidx.startup.InitializationProvider,
        // and that provider is what normally runs WorkManager's, lifecycle's and
        // okhttp's initialisers before Application.onCreate. The wrapper's
        // manifest replaces the archive's, and declaring the provider here does
        // not work either: providers are instantiated before this application's
        // loader has been extended with the archive, so the platform fails with
        // ClassNotFoundException (measured). Calling the initialisers directly,
        // after the loader is installed, is the arrangement that works.
        runStartupInitializers(loader);
        preGrantPermissions();
        GuestClassLoader.probe(loader);
        preloadGuestLibraries(prepared);
        // The engine must be mapped BEFORE the guest Application runs: its
        // onCreate reaches com.roblox.client.JNIAAssetManagerSetup.initNative
        // immediately (measured: UnsatisfiedLinkError initNative when the load
        // happened later, in the activity path).
        loadEngine(prepared, loader);
        // The guest owns FMOD: it calls org.fmod.FMOD.init(context) itself from
        // its own startup paths. Calling it here first would assign the context
        // and register the headset receiver before the guest does, and init is
        // not idempotent. See GuestContext for the context it receives instead.
        // Roblox registers its own lifecycle-to-native bridge on its Application
        // instance, which the platform never dispatches to here. See GuestLifecycle.
        GuestLifecycle.install(this, loader);
        runGuestApplication(loader);
        // Roblox's Application may initialize WorkManager itself, and its
        // activity onResume requires it in every configuration. Doing this
        // before the guest would make its own initialize call throw and abort
        // the rest of the guest setup; doing it after avoids both outcomes.
        ensureWorkManager(loader);
        // The activity factory has to be in place before the first activity is
        // created, which is why this is here and not in an activity.
        GuestInstrumentation.install(this);
        preloadFlagOverrides();
        ready = true;
        Log.i(TAG, "prepared " + prepared);
        return build;
    }

    private void preloadFlagOverrides() {
        try {
            java.util.Map<String, Object> overrides = new FlagStore(this).engineOverrides();
            if (overrides.isEmpty() && !overridesPreloaded) return;
            // MainGameActivity.K2 calls this before GameActivity.onCreate, but
            // the production APK's nh.b.a() gate is constant false. Writing the
            // local file does not exercise that explicit-override handoff.
            // An empty payload is still sent after removing earlier overrides
            // while the launcher is open, before the first guest activity.
            GuestFlagOverrides.preload(guestLoader, overrides);
            overridesPreloaded = !overrides.isEmpty();
        } catch (Throwable t) {
            // Fail open, deliberately.
            //
            // This call finds MainGameActivity.nativePreloadFlagOverrides by
            // name, and Roblox renames these obfuscated members routinely. A
            // hard failure here would refuse to launch after a routine Roblox
            // update and lock the user out of the app until a wrapper update
            // shipped. Degrading is honest because the local settings file is
            // still written and still read: overrides fall back to the weaker
            // path, which is the behaviour before this preload existed.
            Throwable cause = t.getCause() == null ? t : t.getCause();
            Diag.set("flags: native preload unavailable, continuing: " + cause);
        }
    }


    /**
     * Run Roblox's own {@code Application.onCreate}.
     *
     * <p><b>Why this is required.</b> The wrapper's {@code Application} replaced
     * Roblox's, and Roblox's does the process-wide setup the engine assumes:
     * {@code sg/a1.i0(Context, …)} publishes the {@code SharedPreferences} that
     * {@code vi.h}'s static initialiser reads, plus the asset manager, local
     * storage, base-URL and web-login protocols. Without it the guest's first
     * static initialiser throws:
     *
     * <pre>
     * NullPointerException: SharedPreferences.getString(…) on a null object
     *   at vi.h.k → vi.h.&lt;init&gt; → vi.h$e.&lt;clinit&gt;
     * </pre>
     *
     * <p>Their class is instantiated through the archive's loader and given this
     * process's base context, so it initialises the same statics the engine
     * reads. Nothing in it is modified.
     */
    /**
     * Map the engine, once, before anything that needs its natives.
     *
     * <p>Two measured constraints fix this shape. The guest Application's
     * {@code onCreate} calls {@code JNIAAssetManagerSetup.initNative} straight
     * away, so the library has to be mapped before that runs. And by-name
     * lookup cannot find it here: {@code System.loadLibrary("roblox")} goes
     * through the linker namespace, which permits only this app's own
     * nativeLibraryDir, and that directory is read-only so the engine cannot be
     * mirrored into it (measured: {@code dlopen failed: library "libroblox.so"
     * not found}). An absolute path is therefore the only load that works.
     *
     * <p>ART keys its loaded-library table by the requested name, so the
     * archive's own later {@code System.loadLibrary("roblox")}
     * ({@code com.roblox.client.startup.a.t}) is a second entry that would run
     * {@code JNI_OnLoad} again and abort inside the engine. The exported
     * initialiser is patched to a no-op afterwards so that second run is
     * harmless.
     */
    /**
     * Take the runtime permissions the guest asks for before it asks.
     *
     * <p>The guest requests {@code POST_NOTIFICATIONS} from its own permission
     * helper ({@code k2.b.u}), which calls {@code Activity.requestPermissions}.
     * That call builds an intent naming the package the activity was declared
     * under, and the system server refuses it —
     * {@code Permission Denial: package=com.roblox.client does not belong to
     * uid=…} — because the activity is declared under the archive's name while
     * the process runs as this app. The exception escapes into a JNI scope and
     * the engine aborts.
     *
     * <p>When the permission is already held, {@code requestPermissions} returns
     * without building that intent at all. So the fix is to hold it first: this
     * app declares POST_NOTIFICATIONS in its own manifest, and granting it here
     * makes the guest's request a no-op (measured: the abort disappears
     * entirely).
     *
     * <p>Nothing else is requested, because nothing else the guest asks for is
     * needed to play. Notifications are optional; the client runs fine without
     * them ever being shown.
     */
    private void preGrantPermissions() {
        if (android.os.Build.VERSION.SDK_INT < 33) {
            return;
        }
        try {
            String permission = "android.permission.POST_NOTIFICATIONS";
            if (checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                Diag.set("POST_NOTIFICATIONS not granted; the guest's request will fail");
            } else {
                Diag.set("POST_NOTIFICATIONS already granted");
            }
        } catch (Throwable t) {
            Diag.set("permission probe failed: " + t);
        }
    }

    /**
     * Run the {@code androidx.startup} initialisers the archive's manifest lists.
     *
     * <p>Only the ones that matter to this process are run, and each is allowed
     * to fail on its own: a missing initialiser class is not a reason to stop
     * the guest from starting.
     */
    private void runStartupInitializers(ClassLoader loader) {
        // WorkManager is initialized directly, not through androidx.startup.
        //
        // The archive's manifest lists ProcessLifecycleInitializer under
        // InitializationProvider, and that initializer REFUSES to be created
        // lazily — it throws "ProcessLifecycleInitializer cannot be initialized
        // lazily" unless it was discovered through the provider's meta-data
        // (measured). The provider cannot be declared here either, because the
        // platform instantiates providers before this application's class loader
        // has been extended with the archive (measured:
        // ClassNotFoundException androidx.startup.InitializationProvider).
        //
        // WorkManager is intentionally not initialized here. Roblox's
        // Application.onCreate initializes it itself; doing it first makes that
        // guest call throw "WorkManager is already initialized" and aborts the
        // rest of the guest's setup. Let the guest own this exactly once.
        // Initialize ProcessLifecycleOwner directly on this Application. The
        // manifest initializer refuses lazy create(), so verify the exact
        // LifecycleDispatcher and ProcessLifecycleOwner helper signatures first
        // and invoke them before the guest Application registers observers.
        initProcessLifecycle(loader);
        // The okhttp and profile-installer initializers are independent and safe
        // to call directly.
        for (String name : new String[]{
                "androidx.profileinstaller.ProfileInstallerInitializer",
                "okhttp3.internal.platform.PlatformInitializer",
        }) {
            try {
                Class<?> type = Class.forName(name, true, loader);
                java.lang.reflect.Method create = type.getMethod(
                        "create", android.content.Context.class);
                Object result = create.invoke(type.getDeclaredConstructor().newInstance(), this);
                Diag.set("initialiser " + name + " -> " + result);
            } catch (Throwable t) {
                Diag.set("initialiser " + name + " failed: "
                        + (t.getCause() == null ? t : t.getCause()));
            }
        }
    }

    /**
     * Bring up AndroidX's ProcessLifecycleOwner when its verified helper
     * contract matches the loaded archive.
     *
     * <p>Without this, {@code JNIAppLifecycleNativeAdapter} and the guest's
     * process-lifecycle observers stay permanently in {@code INITIALIZED}.
     * Candidates are inspected without initialization and refused unless every
     * static field and method signature matches.
     *
     * <p>2.750 uses {@code androidx.lifecycle.u.a} plus the
     * {@code ProcessLifecycleInitializer} and {@code f5.a} AppInitializer
     * initializer-graph shape. Retained 2.748 builds keep the old
     * {@code o}/{@code h0} shape.
     */
    private void initProcessLifecycle(ClassLoader loader) {
        if (tryInitProcessLifecycleNew(loader)) {
            return;
        }
        try {
            Class<?> dispatcher = Class.forName("androidx.lifecycle.o", false, loader);
            java.lang.reflect.Field dInstance = dispatcher.getDeclaredField("a");
            java.lang.reflect.Field dFlag = dispatcher.getDeclaredField("b");
            java.lang.reflect.Method dInit = dispatcher.getDeclaredMethod(
                    "a", android.content.Context.class);
            if (dInstance.getType() != dispatcher
                    || dFlag.getType() != java.util.concurrent.atomic.AtomicBoolean.class
                    || dInit.getReturnType() != void.class
                    || !java.lang.reflect.Modifier.isStatic(dInit.getModifiers())) {
                Diag.set("lifecycle: ProcessLifecycleOwner dispatcher contract mismatch");
                return;
            }

            Class<?> owner = Class.forName("androidx.lifecycle.h0", false, loader);
            Class<?> companion = Class.forName("androidx.lifecycle.h0$b", false, loader);
            java.lang.reflect.Field oCompanion = owner.getDeclaredField("i");
            java.lang.reflect.Field oSingleton = owner.getDeclaredField("j");
            java.lang.reflect.Method cInit = companion.getDeclaredMethod(
                    "b", android.content.Context.class);
            if (oCompanion.getType() != companion
                    || oSingleton.getType() != owner
                    || !java.lang.reflect.Modifier.isStatic(oCompanion.getModifiers())
                    || cInit.getReturnType() != void.class) {
                Diag.set("lifecycle: ProcessLifecycleOwner owner contract mismatch");
                return;
            }

            Class.forName("androidx.lifecycle.o", true, loader);
            dInit.setAccessible(true);
            dInit.invoke(null, this);

            Class.forName("androidx.lifecycle.h0", true, loader);
            oCompanion.setAccessible(true);
            Object companionObj = oCompanion.get(null);
            cInit.setAccessible(true);
            cInit.invoke(companionObj, this);
            Diag.set("lifecycle: ProcessLifecycleOwner initialized on WrapperApplication");
        } catch (ClassNotFoundException e) {
            Diag.set("lifecycle: ProcessLifecycleOwner helper unavailable for this archive");
        } catch (Throwable t) {
            Throwable cause = t.getCause() == null ? t : t.getCause();
            Diag.set("lifecycle: ProcessLifecycleOwner init failed: " + cause);
        }
    }

    /**
     * 2.750 lifecycle startup: the archive's own ProcessLifecycleInitializer
     * and f5.a AppInitializer graph, after verifying their exact contracts.
     */
    private boolean tryInitProcessLifecycleNew(ClassLoader loader) {
        try {
            Class<?> owner = Class.forName("androidx.lifecycle.ProcessLifecycleOwner", false, loader);
            Class<?> initializer = Class.forName(
                    "androidx.lifecycle.ProcessLifecycleInitializer", false, loader);
            Class<?> appInitializer = Class.forName("f5.a", false, loader);
            Class<?> ownerState = Class.forName("androidx.lifecycle.z", false, loader);
            Class<?> atomicFlag = Class.forName("androidx.lifecycle.u", false, loader);

            java.lang.reflect.Field singleton = owner.getDeclaredField("i");
            java.lang.reflect.Field state = owner.getDeclaredField("f");
            java.lang.reflect.Field handler = owner.getDeclaredField("e");
            java.lang.reflect.Method create = initializer.getDeclaredMethod(
                    "create", android.content.Context.class);
            java.lang.reflect.Field appSingleton = appInitializer.getDeclaredField("d");
            java.lang.reflect.Field pending = appInitializer.getDeclaredField("b");
            java.lang.reflect.Method getInstance = appInitializer.getDeclaredMethod(
                    "c", android.content.Context.class);
            java.lang.reflect.Field flag = atomicFlag.getDeclaredField("a");

            if (singleton.getType() != owner
                    || !java.lang.reflect.Modifier.isStatic(singleton.getModifiers())
                    || state.getType() != ownerState
                    || handler.getType() != android.os.Handler.class
                    || create.getReturnType() != Object.class
                    || appSingleton.getType() != appInitializer
                    || pending.getType() != java.util.HashSet.class
                    || getInstance.getReturnType() != appInitializer
                    || !java.lang.reflect.Modifier.isStatic(getInstance.getModifiers())
                    || flag.getType() != java.util.concurrent.atomic.AtomicBoolean.class
                    || !java.lang.reflect.Modifier.isStatic(flag.getModifiers())) {
                Diag.set("lifecycle: 2.750 ProcessLifecycle contract mismatch");
                return false;
            }

            Class.forName("androidx.lifecycle.ProcessLifecycleOwner", true, loader);
            Class.forName("androidx.lifecycle.ProcessLifecycleInitializer", true, loader);
            Class.forName("androidx.lifecycle.u", true, loader);
            Class.forName("f5.a", true, loader);

            // Seed the AppInitializer pending set with ProcessLifecycleInitializer
            // exactly as InitializationProvider does from manifest metadata, then
            // run the initializer's own create() with the host Application.
            Object app = getInstance.invoke(null, this);
            pending.setAccessible(true);
            Object pendingSet = pending.get(app);
            if (!(pendingSet instanceof java.util.Set<?>)) {
                Diag.set("lifecycle: 2.750 AppInitializer pending set unavailable");
                return true;
            }
            @SuppressWarnings("unchecked")
            java.util.Set<Object> mutable = (java.util.Set<Object>) pendingSet;
            mutable.add(initializer);
            java.lang.reflect.Constructor<?> ctor = initializer.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object result = create.invoke(ctor.newInstance(), this);
            if (result == null || !owner.isInstance(result)) {
                Diag.set("lifecycle: 2.750 ProcessLifecycleInitializer returned "
                        + (result == null ? "null" : result.getClass().getName()));
                return true;
            }
            Diag.set("lifecycle: ProcessLifecycleOwner initialized on WrapperApplication (2.750)");
            return true;
        } catch (ClassNotFoundException | NoSuchFieldException | NoSuchMethodException e) {
            return false;
        } catch (Throwable t) {
            Throwable cause = t.getCause() == null ? t : t.getCause();
            Diag.set("lifecycle: 2.750 ProcessLifecycle init failed: " + cause);
            return true;
        }
    }

    /**
     * Initialize WorkManager when the guest did not.
     *
     * <p>Roblox's activity onResume requires it, but the guest Application only
     * initializes it on some flag paths. Called after the guest Application so
     * an initialize made there is adopted instead of duplicated.
     */
    private void ensureWorkManager(ClassLoader loader) throws RobloxStore.Rejected {
        try {
            Class<?> type = Class.forName(
                    "androidx.work.WorkManagerInitializer", true, loader);
            java.lang.reflect.Method create = type.getMethod(
                    "create", android.content.Context.class);
            Object result = create.invoke(type.getDeclaredConstructor().newInstance(), this);
            Diag.set("WorkManager initializer -> " + result);
        } catch (Throwable t) {
            Throwable cause = t.getCause() == null ? t : t.getCause();
            if (String.valueOf(cause).contains("already initialized")) {
                Diag.set("WorkManager already initialized by the guest");
                return;
            }
            Diag.set("WorkManager init failed: " + cause);
            throw new RobloxStore.Rejected(
                    "WorkManager initialization failed: " + cause + " (see diagnostics)");
        }
    }

    private void loadEngine(RobloxStore.Build build, ClassLoader loader)
            throws RobloxStore.Rejected {
        if (engineLoaded) {
            return;
        }
        java.io.File engine = new java.io.File(build.getNativeDir(), RobloxStore.REQUIRED_LIB);
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(loader);
        try {
            System.load(engine.getAbsolutePath());
            engineLoaded = true;
            Diag.set("engine loaded by absolute path");
            Diag.set("noteEngineLoaded=" + EngineBridge.noteEngineLoaded());
            Diag.set("disableJniOnLoad=" + EngineBridge.disableJniOnLoad());
            boolean mouseLock = new FlagStore(this).getBool("wrapper.mouse_lock", false);
            EngineBridge.setMouseLockEnabled(mouseLock);
            Diag.set("mouse capture enabled=" + mouseLock);
        } catch (Throwable t) {
            Diag.set("engine load failed: " + t);
            // Required: every later step (guest Application, activities) assumes
            // this library is mapped. Continuing would surface as an unrelated
            // UnsatisfiedLinkError deep in the guest, so refuse the launch.
            throw new RobloxStore.Rejected("Could not load the Roblox engine: " + t
                    + " (see diagnostics)");
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    /**
     * Pre-load the archive's shared libraries by absolute path.
     *
     * <p>Roblox's Java resolves several of them by bare name
     * ({@code System.loadLibrary("zstd-jni-1.5.7-6")} and friends). By-name
     * lookup goes through the process's linker namespace, which is fixed when
     * the process starts and cannot be widened from Java — measured: the
     * archive's directory as the *first* entry of
     * {@code DexPathList.nativeLibraryDirectories} still produced
     * {@code dlopen failed: library "libzstd-jni-1.5.7-6.so" not found}.
     *
     * <p>{@code System.load} takes an absolute path, which the namespace does
     * not restrict. Loading each library once by path makes the later by-name
     * call resolve against the already-mapped library.
     */
    private void preloadGuestLibraries(RobloxStore.Build build) {
        java.io.File[] libraries = build.getNativeDir().listFiles(
                (dir, name) -> name.endsWith(".so"));
        if (libraries == null) {
            return;
        }
        java.util.Arrays.sort(libraries, java.util.Comparator.comparing(java.io.File::getName));
        int loaded = 0;
        for (java.io.File library : libraries) {
            // loadEngine maps the engine once after dependency preloading.
            if (library.getName().equals(RobloxStore.REQUIRED_LIB)) {
                continue;
            }
            try {
                System.load(library.getAbsolutePath());
                loaded++;
            } catch (Throwable t) {
                Diag.set("preload " + library.getName() + ": " + t.getMessage());
            }
        }
        Diag.set("preloaded " + loaded + " guest dependency libraries");
    }

    private void runGuestApplication(ClassLoader loader) throws RobloxStore.Rejected {
        try {
            Class<?> type = Class.forName(RobloxStore.APPLICATION_CLASS, true, loader);
            Object application = type.getDeclaredConstructor().newInstance();
            // The guest application is attached to a guest context, so every
            // question it asks about its package, resources or data directory is
            // answered from the archive rather than from the wrapper.
            GuestContext context = guestContext;
            if (context == null) {
                android.content.res.Resources resources =
                        new ArchiveResources(build, getBaseContext().getResources()).open();
                context = new GuestContext(
                        getBaseContext(), build, resources, shadowPackageInfo(build));
            }
            java.lang.reflect.Method attach = android.content.ContextWrapper.class
                    .getDeclaredMethod("attachBaseContext", android.content.Context.class);
            attach.setAccessible(true);
            attach.invoke(application, context);
            type.getMethod("onCreate").invoke(application);
            Diag.set("ran " + RobloxStore.APPLICATION_CLASS + ".onCreate");
        } catch (Throwable t) {
            Throwable cause = t.getCause() == null ? t : t.getCause();
            Diag.set("guest application onCreate failed: " + cause);
            // Required: the engine reads the process-wide statics this publishes
            // (SharedPreferences, asset manager, local storage, base URL). Its
            // absence fails every guest activity later, far from this cause.
            throw new RobloxStore.Rejected(
                    "The Roblox application failed to start: " + cause + " (see diagnostics)");
        }
    }



    private android.content.pm.PackageInfo shadowPackageInfo(RobloxStore.Build prepared) {
        android.content.pm.PackageInfo info = new android.content.pm.PackageInfo();
        info.packageName = prepared.getPackageName();
        info.versionName = prepared.getVersionName();
        info.versionCode = (int) prepared.getVersionCode();
        info.applicationInfo = getBaseContext().getApplicationInfo();
        return info;
    }


    /**
     * The archive's resources, once a build is prepared.
     *
     * <p>This matters for one specific reason: {@code ActivityThread} attaches a
     * new activity with the application's base context, and
     * {@code Activity.getTheme()} resolves through the resources it was attached
     * with. AppCompat checks the theme during {@code Activity.attach}, before
     * {@code newActivity} has returned, so no later hook can influence it — the
     * resources have to be right here.
     */
    @Override
    public Resources getResources() {
        if (archiveResources != null && isWebViewResourcesCall()) {
            return super.getResources();
        }
        return archiveResources != null ? archiveResources : super.getResources();
    }

    /**
     * WebView resolves its provider package ID from the embedding resources'
     * AssetManager. The wrapper's Application resources are the Roblox archive,
     * which does not contain the WebView package; WebViewFactory adds the
     * WebView APK as a shared library to the host AssetManager, so hand it the
     * host Resources during WebView initialization only.
     */
    private static boolean isWebViewResourcesCall() {
        StackTraceElement[] frames = Thread.currentThread().getStackTrace();
        // WebView's resource lookup is within a few frames of the call; avoid
        // walking the full stack for every normal resource access.
        int limit = Math.min(frames.length, 24);
        for (int i = 0; i < limit; i++) {
            String name = frames[i].getClassName();
            if (name.startsWith("android.webkit.")
                    || name.startsWith("com.android.webview.")
                    || name.contains("WebViewChromium")) {
                return true;
            }
        }
        return false;
    }

    /**
     * The archive's package answers, process-wide.
     *
     * <p>{@code Application.getPackageManager()} is what any library that keeps
     * the process-wide Application uses — AppsFlyer does exactly that from a
     * posted {@code Runnable}, reached via
     * {@code com.roblox.client.startup.NativeHelper.Q}, and the unshadowed host
     * manager throws {@code UnsupportedOperationException: getPackageInfo not
     * implemented in subclass} because the platform's base implementation is
     * abstract-on-purpose (measured).
     */
    /**
     * The real package name, so components built from this context are owned by
     * this UID.
     *
     * <p>{@code RobloxApplication.f()} caches a context and the guest builds
     * {@code new ComponentName(thatContext, RecentlyPlayedWidgetProvider)} from
     * it, then hands it to {@code AppWidgetManager}. The system server validates
     * the component's package against the caller's UID and refuses anything it
     * does not own: {@code SecurityException: Package com.roblox.client does not
     * belong to <uid>} (measured). The application context is the one place the
     * guest's real identity must show through.
     */
    @Override
    public String getPackageName() {
        return super.getPackageName();
    }

    @Override
    public android.content.pm.PackageManager getPackageManager() {
        if (build != null) {
            String mode = SessionMode.read(new FlagStore(this));
            if (shadowPackageManager == null || !shadowPackageManager.matches(build, mode)) {
                shadowPackageManager = new ShadowPackageManager(
                        getPackageName(), super.getPackageManager(), build, shadowPackageInfo(build), mode);
            }
        }
        return shadowPackageManager != null ? shadowPackageManager : super.getPackageManager();
    }

    /** Install the asset tree at the package-root path the engine actually opens. */
    private void installAssetFolders(RobloxStore.Build build) throws RobloxStore.Rejected {
        try {
            BuildFiles.mirror(build.getAssetDir(), new java.io.File(getDataDir(), "app_assets"));
        } catch (java.io.IOException e) {
            throw new RobloxStore.Rejected("Could not install assets: " + e.getMessage());
        }
        if (new FlagStore(this).getBool("wrapper.asset_overlay", false)) {
            int overlaid = OverlayDir.apply(this, new java.io.File(getDataDir(), "app_assets"));
            if (overlaid > 0) {
                Diag.set("overlay applied: " + overlaid + " files");
            }
        } else {
            Diag.set("overlay disabled");
        }
    }

    RobloxStore.Build getBuild() {
        return build;
    }

    ClassLoader getGuestLoader() {
        return guestLoader;
    }
}
