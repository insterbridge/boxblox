package app.boxblox;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;

/**
 * Registers the guest's native lifecycle bridge on the actual Application;
 * Android does not dispatch callbacks registered on the separate guest instance.
 * Forwards non-wrapper activities, including guest SDK activities in other packages.
 * Any causal link between this registration gap and NoSound remains unproven.
 */
final class GuestLifecycle {

    /** Roblox's Application-level lifecycle bridge to native. */
    private static final String CALLBACKS_CLASS =
            "com.roblox.universalapp.activitylifecyclecallbacks.JNIActivityLifecycleCallbacks";
    private static final String SYSTEM_DIALOG_CLASS =
            "com.roblox.protocols.systemdialog.PlatformSystemDialogHandler";

    private static volatile boolean jniInstalled;
    private static volatile boolean dialogInstalled;

    private GuestLifecycle() {
    }

    /** Register the optional guest bridges, loaded through the guest's class loader. */
    static void install(Application host, ClassLoader loader) {
        if (host == null || loader == null) {
            return;
        }
        String wrapperPrefix = host.getPackageName() + ".";
        if (!jniInstalled) {
            try {
                Class<?> type = Class.forName(CALLBACKS_CLASS, true, loader);
                Object callbacks = instantiate(type);
                Application.ActivityLifecycleCallbacks bridge =
                        (Application.ActivityLifecycleCallbacks) callbacks;
                host.registerActivityLifecycleCallbacks(new GuestOnly(bridge, wrapperPrefix));
                jniInstalled = true;
                Diag.set("lifecycle: guest callbacks registered on the real Application");
            } catch (ClassNotFoundException e) {
                Diag.set("lifecycle: this client has no " + CALLBACKS_CLASS);
            } catch (Throwable t) {
                Throwable cause = t.getCause() == null ? t : t.getCause();
                Diag.set("lifecycle: could not register the guest callbacks: " + cause);
            }
        }
        if (!dialogInstalled) {
            try {
                Class<?> type = Class.forName(SYSTEM_DIALOG_CLASS, true, loader);
                Object instance = type.getField("INSTANCE").get(null);
                if (instance instanceof Application.ActivityLifecycleCallbacks bridge) {
                    host.registerActivityLifecycleCallbacks(new GuestOnly(bridge, wrapperPrefix));
                    dialogInstalled = true;
                    Diag.set("lifecycle: PlatformSystemDialogHandler registered on the real Application");
                }
            } catch (ClassNotFoundException e) {
                Diag.set("lifecycle: this client has no " + SYSTEM_DIALOG_CLASS);
            } catch (Throwable t) {
                Throwable cause = t.getCause() == null ? t : t.getCause();
                Diag.set("lifecycle: could not register PlatformSystemDialogHandler: " + cause);
            }
        }
    }

    /**
     * Construct a guest lifecycle bridge, tolerating a constructor-less DEX class.
     *
     * <p>The 2.750 callback class declares no {@code <init>}; Roblox itself
     * constructs it by calling {@code Object.<init>} directly. JNI's
     * {@code AllocObject} produces the same zeroed instance without requiring a
     * DEX constructor. A constructor is still preferred when one exists.
     */
    private static Object instantiate(Class<?> type) throws Exception {
        try {
            java.lang.reflect.Constructor<?> ctor = type.getDeclaredConstructor();
            ctor.setAccessible(true);
            return ctor.newInstance();
        } catch (NoSuchMethodException noConstructor) {
            Object instance = EngineBridge.allocateInstance(type);
            if (instance == null) {
                throw noConstructor;
            }
            return instance;
        }
    }

    /** Excludes the wrapper's package, not guest SDK packages outside com.roblox.client. */
    private static final class GuestOnly implements Application.ActivityLifecycleCallbacks {

        private final Application.ActivityLifecycleCallbacks delegate;
        private final String wrapperActivityPrefix;

        GuestOnly(Application.ActivityLifecycleCallbacks delegate, String wrapperActivityPrefix) {
            this.delegate = delegate;
            this.wrapperActivityPrefix = wrapperActivityPrefix;
        }

        private boolean isGuest(Activity activity) {
            return activity != null
                    && !activity.getClass().getName().startsWith(wrapperActivityPrefix);
        }

        @Override
        public void onActivityCreated(Activity activity, Bundle state) {
            if (isGuest(activity)) delegate.onActivityCreated(activity, state);
        }

        @Override
        public void onActivityStarted(Activity activity) {
            if (isGuest(activity)) delegate.onActivityStarted(activity);
        }

        @Override
        public void onActivityResumed(Activity activity) {
            if (isGuest(activity)) delegate.onActivityResumed(activity);
        }

        @Override
        public void onActivityPaused(Activity activity) {
            if (isGuest(activity)) delegate.onActivityPaused(activity);
        }

        @Override
        public void onActivityStopped(Activity activity) {
            if (isGuest(activity)) delegate.onActivityStopped(activity);
        }

        @Override
        public void onActivitySaveInstanceState(Activity activity, Bundle state) {
            if (isGuest(activity)) delegate.onActivitySaveInstanceState(activity, state);
        }

        @Override
        public void onActivityDestroyed(Activity activity) {
            if (isGuest(activity)) delegate.onActivityDestroyed(activity);
        }

        // Forward pre/post callbacks individually: each has its own guest native entry point.

        @Override
        public void onActivityPreCreated(Activity activity, Bundle state) {
            if (isGuest(activity)) delegate.onActivityPreCreated(activity, state);
        }

        @Override
        public void onActivityPostCreated(Activity activity, Bundle state) {
            if (isGuest(activity)) delegate.onActivityPostCreated(activity, state);
        }

        @Override
        public void onActivityPreStarted(Activity activity) {
            if (isGuest(activity)) delegate.onActivityPreStarted(activity);
        }

        @Override
        public void onActivityPostStarted(Activity activity) {
            if (isGuest(activity)) delegate.onActivityPostStarted(activity);
        }

        @Override
        public void onActivityPreResumed(Activity activity) {
            if (isGuest(activity)) delegate.onActivityPreResumed(activity);
        }

        @Override
        public void onActivityPostResumed(Activity activity) {
            if (isGuest(activity)) delegate.onActivityPostResumed(activity);
        }

        @Override
        public void onActivityPrePaused(Activity activity) {
            if (isGuest(activity)) delegate.onActivityPrePaused(activity);
        }

        @Override
        public void onActivityPostPaused(Activity activity) {
            if (isGuest(activity)) delegate.onActivityPostPaused(activity);
        }

        @Override
        public void onActivityPreStopped(Activity activity) {
            if (isGuest(activity)) delegate.onActivityPreStopped(activity);
        }

        @Override
        public void onActivityPostStopped(Activity activity) {
            if (isGuest(activity)) delegate.onActivityPostStopped(activity);
        }

        @Override
        public void onActivityPreSaveInstanceState(Activity activity, Bundle state) {
            if (isGuest(activity)) delegate.onActivityPreSaveInstanceState(activity, state);
        }

        @Override
        public void onActivityPostSaveInstanceState(Activity activity, Bundle state) {
            if (isGuest(activity)) delegate.onActivityPostSaveInstanceState(activity, state);
        }

        @Override
        public void onActivityPreDestroyed(Activity activity) {
            if (isGuest(activity)) delegate.onActivityPreDestroyed(activity);
        }

        @Override
        public void onActivityPostDestroyed(Activity activity) {
            if (isGuest(activity)) delegate.onActivityPostDestroyed(activity);
        }
    }
}
