package app.boxblox;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.AbstractList;
import java.util.List;

public final class WrapperApplicationTest {

    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void missingEngineRejectsStartupAndRestoresContextClassLoader() throws Exception {
        WrapperApplication application = new WrapperApplication();
        File nativeDir = temporary.newFolder("native");
        File engine = new File(nativeDir, RobloxStore.REQUIRED_LIB);
        assertFalse(engine.exists());
        RobloxStore.Build build = new RobloxStore.Build(
                List.of(), "unused", "test", 1, nativeDir,
                temporary.newFolder("assets"), temporary.newFolder("data"));
        Method loadEngine = WrapperApplication.class.getDeclaredMethod(
                "loadEngine", RobloxStore.Build.class, ClassLoader.class);
        loadEngine.setAccessible(true);

        Thread thread = Thread.currentThread();
        ClassLoader original = thread.getContextClassLoader();
        ClassLoader previous = new ClassLoader(null) { };
        ClassLoader guest = new ClassLoader(null) { };
        try {
            thread.setContextClassLoader(previous);
            InvocationTargetException failure = assertThrows(InvocationTargetException.class,
                    () -> loadEngine.invoke(application, build, guest));

            assertTrue(failure.getCause() instanceof RobloxStore.Rejected);
            String message = failure.getCause().getMessage();
            assertTrue(message, message.contains("UnsatisfiedLinkError"));
            assertTrue(message, message.contains(engine.getAbsolutePath()));
            assertSame(previous, thread.getContextClassLoader());
        } finally {
            thread.setContextClassLoader(original);
        }
    }

    @Test
    public void missingGuestApplicationRejectsStartup() throws Exception {
        WrapperApplication application = new WrapperApplication();
        // With no parent, only bootstrap classes are available; the guest class
        // really is absent rather than replaced by a test implementation.
        ClassLoader guest = new ClassLoader(null) { };
        Method runGuestApplication = WrapperApplication.class.getDeclaredMethod(
                "runGuestApplication", ClassLoader.class);
        runGuestApplication.setAccessible(true);

        InvocationTargetException failure = assertThrows(InvocationTargetException.class,
                () -> runGuestApplication.invoke(application, guest));

        assertTrue(failure.getCause() instanceof RobloxStore.Rejected);
        String message = failure.getCause().getMessage();
        assertTrue(message, message.contains("ClassNotFoundException"));
        assertTrue(message, message.contains(RobloxStore.APPLICATION_CLASS));
    }

    @Test
    public void failedStartupRefusesRetryBeforeReadingArchives() throws Exception {
        WrapperApplication application = new WrapperApplication();
        Field guestLoader = WrapperApplication.class.getDeclaredField("guestLoader");
        guestLoader.setAccessible(true);
        guestLoader.set(application, new ClassLoader(null) { });
        Field ready = WrapperApplication.class.getDeclaredField("ready");
        ready.setAccessible(true);
        ready.setBoolean(application, false);
        List<File> unreadableArchives = new AbstractList<>() {
            @Override
            public File get(int index) {
                throw new AssertionError("A poisoned process must not read archives");
            }

            @Override
            public int size() {
                throw new AssertionError("A poisoned process must not inspect archives");
            }
        };

        RobloxStore.Rejected failure = assertThrows(RobloxStore.Rejected.class,
                () -> application.prepare(unreadableArchives));

        assertTrue(failure.getMessage(), failure.getMessage().contains("restart"));
    }

    @Test
    public void prepareFailedDistinguishesPoisonedStateFromFreshAndReady() throws Exception {
        WrapperApplication application = new WrapperApplication();
        assertFalse(application.prepareFailed());

        Field loaderField = WrapperApplication.class.getDeclaredField("guestLoader");
        loaderField.setAccessible(true);
        loaderField.set(application, new ClassLoader(null) { });
        assertTrue(application.prepareFailed());

        Field readyField = WrapperApplication.class.getDeclaredField("ready");
        readyField.setAccessible(true);
        readyField.setBoolean(application, true);
        assertFalse(application.prepareFailed());
    }
}
