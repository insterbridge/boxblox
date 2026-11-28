package app.boxblox;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

import static org.junit.Assert.*;

public final class AccountStoreTest {

    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    private File shared;
    private File target;

    private void prepare() throws Exception {
        shared = new File(temporary.newFolder("files"), "account/appStorage-account.json");
        target = new File(temporary.newFolder("target"), "files/appData/LocalStorage/appStorage.json");
    }

    @Test public void freshTargetIsSeededFromNewestSignedInBuild() throws Exception {
        prepare();
        File old = storage("old", 1000L, signedIn("111", "old"));
        File newest = storage("newest", 2000L, signedIn("222", "new"));

        AccountStore.syncFiles(Arrays.asList(old, newest), shared, target);

        JSONObject result = read(target);
        assertEquals("222", result.getString("UserId"));
        assertEquals("new", result.getString("Username"));
        JSONObject sharedState = read(shared);
        assertEquals("222", sharedState.getString("UserId"));
    }

    @Test public void newerSignOutClearsTargetAndPreventsOlderResurrection() throws Exception {
        prepare();
        File olderSignIn = storage("older", 1000L, signedIn("111", "old"));
        File activeBuild = storage("active", 2000L, signedIn("999", "current"));
        write(target, signedIn("999", "current"), 2000L);

        // Seed shared state from the active signed-in build.
        AccountStore.syncFiles(Arrays.asList(olderSignIn, activeBuild), shared, target);
        assertEquals("999", read(shared).getString("UserId"));

        // User explicitly signs out on activeBuild later (mtime newer than shared).
        long afterShared = Math.max(shared.lastModified(), 3000L) + 2000L;
        write(activeBuild, signedOut(), afterShared);

        AccountStore.syncFiles(Arrays.asList(olderSignIn, activeBuild), shared, target);
        assertFalse(read(target).has("UserId"));
        assertTrue(read(shared).isNull("UserId"));

        // The old signed-in build is still on disk, but the shared sign-out is
        // newer, so a later launch must not adopt it again.
        AccountStore.syncFiles(Arrays.asList(olderSignIn), shared, target);
        assertFalse(read(target).has("UserId"));
        assertTrue(read(shared).isNull("UserId"));
    }

    @Test public void freshNeverSignedInBuildDoesNotClobberSignedInAccount() throws Exception {
        prepare();
        File signedInBuild = storage("signed_in", 1000L, signedIn("111", "alice"));
        AccountStore.syncFiles(Arrays.asList(signedInBuild), shared, target);
        assertEquals("111", read(target).getString("UserId"));

        // A separate never-signed-in build starts briefly and writes config keys.
        long later = Math.max(shared.lastModified(), target.lastModified()) + 2000L;
        File freshBuild = storage("fresh", later, signedOut());

        AccountStore.syncFiles(Arrays.asList(signedInBuild, freshBuild), shared, target);
        assertEquals("111", read(shared).getString("UserId"));
        assertEquals("111", read(target).getString("UserId"));
    }

    @Test public void unchangedSemanticContentDoesNotRewriteTarget() throws Exception {
        prepare();
        File source = storage("source", 1000L, signedIn("111", "alice"));
        // Different key insertion order than ACCOUNT_KEYS, same values.
        JSONObject reordered = new JSONObject();
        reordered.put("AppInstallationId", "abc");
        reordered.put("Username", "alice");
        reordered.put("HasRobloxSubscription", "false");
        reordered.put("CountryCode", "US");
        reordered.put("IsUnder13", "false");
        reordered.put("Membership", "0");
        reordered.put("DisplayName", "alice");
        reordered.put("UserId", "111");
        write(target, reordered, 2000L);

        AccountStore.syncFiles(Arrays.asList(source), shared, target);
        assertEquals(2000L, target.lastModified());
    }

    @Test public void corruptNewestCandidateIsSkippedInFavorOfNewestReadable() throws Exception {
        prepare();
        File valid = storage("valid", 1000L, signedIn("777", "bob"));
        File corrupt = new File(temporary.newFolder("corrupt"), "appStorage.json");
        Files.write(corrupt.toPath(), "{not-json".getBytes(StandardCharsets.UTF_8));
        assertTrue(corrupt.setLastModified(5000L));

        AccountStore.syncFiles(Arrays.asList(valid, corrupt), shared, target);
        assertEquals("777", read(target).getString("UserId"));
        assertEquals("bob", read(target).getString("Username"));
    }

    @Test public void targetSignedInIsNotOverwrittenByOlderSource() throws Exception {
        prepare();
        File source = storage("source", 1000L, signedIn("111", "old"));
        write(target, signedIn("999", "current"), 3000L);

        AccountStore.syncFiles(Arrays.asList(source), shared, target);

        JSONObject result = read(target);
        assertEquals("999", result.getString("UserId"));
        assertEquals("current", result.getString("Username"));
        assertEquals("999", read(shared).getString("UserId"));
    }

    @Test public void nonAccountTargetKeysAndValuesArePreserved() throws Exception {
        prepare();
        File source = storage("source", 2000L, signedIn("222", "new"));
        JSONObject original = signedIn("111", "old");
        original.put("AppInstallationId", "123456");
        original.put("DeviceLevelTheme", "{\"111\":\"dark\"}");
        original.put("IsFirstLaunchAfterInstall", "true");
        write(target, original, 1000L);

        AccountStore.syncFiles(Arrays.asList(source), shared, target);

        JSONObject result = read(target);
        assertEquals("222", result.getString("UserId"));
        assertEquals("123456", result.getString("AppInstallationId"));
        assertEquals("{\"111\":\"dark\"}", result.getString("DeviceLevelTheme"));
        assertEquals("true", result.getString("IsFirstLaunchAfterInstall"));
    }

    @Test public void absentSharedCopyAdoptsNewestBuild() throws Exception {
        prepare();
        File older = storage("older", 1000L, signedIn("111", "old"));
        File newest = storage("newest", 2000L, signedIn("222", "new"));
        assertFalse(shared.exists());

        AccountStore.syncFiles(Arrays.asList(older, newest), shared, target);

        JSONObject sharedState = read(shared);
        assertEquals("222", sharedState.getString("UserId"));
        assertEquals("new", sharedState.getString("Username"));
    }

    private File storage(String name, long modified, JSONObject content) throws Exception {
        File file = new File(temporary.newFolder(name), "appStorage.json");
        write(file, content, modified);
        return file;
    }

    private static JSONObject signedIn(String userId, String username) throws Exception {
        JSONObject state = new JSONObject();
        state.put("UserId", userId);
        state.put("Username", username);
        state.put("DisplayName", username);
        state.put("Membership", "0");
        state.put("IsUnder13", "false");
        state.put("CountryCode", "US");
        state.put("HasRobloxSubscription", "false");
        return state;
    }

    private static JSONObject signedOut() throws Exception {
        JSONObject state = new JSONObject();
        state.put("AppInstallationId", "123456");
        state.put("IsFirstLaunchAfterInstall", "true");
        return state;
    }

    private static void write(File file, JSONObject content, long modified) throws Exception {
        Files.createDirectories(file.getParentFile().toPath());
        Files.write(file.toPath(), content.toString().getBytes(StandardCharsets.UTF_8));
        assertTrue(file.setLastModified(modified));
        assertEquals(modified, file.lastModified());
    }

    private static JSONObject read(File file) throws Exception {
        assertTrue("expected " + file, file.isFile());
        return new JSONObject(new String(Files.readAllBytes(file.toPath()),
                StandardCharsets.UTF_8));
    }
}
