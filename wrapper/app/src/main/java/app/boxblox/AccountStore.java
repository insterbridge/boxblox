package app.boxblox;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Carries the signed-in account between per-build guest data directories.
 *
 * <p>Roblox keeps its session in {@code files/appData/LocalStorage/appStorage.json}
 * below the directory the engine is given for user data. That directory is
 * per-build, so signing in on one build left the next build looking signed out
 * (and signing out on one left the next build signed in). This class keeps one
 * small shared file under the wrapper's own files directory and reconciles
 * only the account keys; every other guest setting stays where the guest wrote
 * it.
 *
 * <p>Everything here is best effort: a missing or unreadable file is reported
 * to {@link Diag} and otherwise ignored, because a startup that cannot migrate
 * an account must still start the guest.
 */
final class AccountStore {

    /** The guest's account-state keys. Nothing else is copied between builds. */
    static final List<String> ACCOUNT_KEYS = Collections.unmodifiableList(Arrays.asList(
            "UserId",
            "Username",
            "DisplayName",
            "PreviousAccountsList",
            "Membership",
            "IsUnder13",
            "CountryCode",
            "PlayerHydrationSignature",
            "PlayerHydrationBlob",
            "HasRobloxSubscription",
            "AccountBlob",
            "ContactImporterOptedInUsers",
            "MobileAdvertisingId"));

    /** Path of the guest's storage file below a build's data directory. */
    private static final String STORAGE_PATH = "files/appData/LocalStorage/appStorage.json";

    /** Path of the shared copy below the wrapper's files directory. */
    private static final String SHARED_PATH = "account/appStorage-account.json";

    private AccountStore() {
    }

    /**
     * Reconcile every build's stored account with the shared copy and seed the
     * build that is about to run.
     *
     * <p>Called after the build's data directory exists and before the guest's
     * {@code Application.onCreate} reads its settings.
     */
    static void sync(android.content.Context context, RobloxStore.Build build) {
        if (context == null || build == null) return;
        try {
            File files = context.getFilesDir();
            List<File> candidates = new ArrayList<>();
            File[] buildDirs = new File(files, "roblox/builds").listFiles();
            if (buildDirs != null) {
                for (File dir : buildDirs) {
                    if (dir != null && dir.isDirectory()) {
                        candidates.add(new File(dir, "data/" + STORAGE_PATH));
                    }
                }
            }
            syncFiles(candidates, new File(files, SHARED_PATH),
                    new File(build.getDataDir(), STORAGE_PATH));
        } catch (Throwable t) {
            Diag.set("account store: " + t);
        }
    }

    /**
     * Reconcile one target storage file with the newest build's account state.
     *
     * <p>The newest candidate (including the target itself) is authoritative
     * when it is newer than the shared copy; the shared copy is then merged
     * into the target. The method never throws.
     */
    static void syncFiles(List<File> candidateBuildStorageFiles, File shared, File target) {
        try {
            reconcile(candidateBuildStorageFiles, shared, target);
        } catch (Throwable t) {
            Diag.set("account store: " + t);
        }
    }

    /** Internal shared-file key tracking build storage paths previously synced with an account. */
    private static final String SYNCED_BUILDS_KEY = "_syncedBuilds";

    private static void reconcile(List<File> candidates, File shared, File target)
            throws Exception {
        if (shared == null || target == null) return;

        List<File> existing = new ArrayList<>();
        if (candidates != null) {
            for (File candidate : candidates) {
                if (candidate != null && candidate.isFile()) existing.add(candidate);
            }
        }
        // The build that is starting is a candidate too; otherwise a signed-in
        // target newer than every other build could be cleared by an old shared
        // copy before it has a chance to become the source.
        if (target.isFile() && !hasPath(existing, target)) existing.add(target);

        // Sort newest-first so a corrupt newest file is skipped rather than
        // silently falling back to a stale shared state.
        existing.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));

        File newest = null;
        JSONObject newestSource = null;
        for (File candidate : existing) {
            JSONObject parsed = read(candidate);
            if (parsed != null) {
                newest = candidate;
                newestSource = parsed;
                break;
            }
        }

        JSONObject sharedDoc = shared.isFile() ? read(shared) : null;
        long sharedTime = shared.isFile() ? shared.lastModified() : Long.MIN_VALUE;
        java.util.LinkedHashSet<String> syncedBuilds = readSyncedBuilds(sharedDoc);
        JSONObject sharedAccount = sharedDoc == null ? new JSONObject() : accountState(sharedDoc);
        boolean sharedModified = false;

        if (newest != null && (sharedDoc == null || newest.lastModified() > sharedTime)) {
            JSONObject candidateAccount = accountState(newestSource);
            boolean candidateSignedIn = hasSignedInAccount(candidateAccount);
            String newestPath = canonicalKey(newest);
            if (candidateSignedIn) {
                if (sharedDoc == null || !jsonEquals(sharedAccount, candidateAccount)) {
                    sharedAccount = candidateAccount;
                    sharedModified = true;
                }
                if (syncedBuilds.add(newestPath)) {
                    sharedModified = true;
                }
            } else if (isExplicitSignOut(newestSource, newestPath, syncedBuilds)) {
                // Only a build that was previously synced with an account (or
                // carries explicit sign-out markers) clears the shared session.
                // A fresh build writing non-account config/cache keys must not
                // wipe a signed-in account on another build.
                if (sharedDoc == null || sharedAccount.length() > 0) {
                    sharedAccount = new JSONObject();
                    sharedModified = true;
                }
                if (!syncedBuilds.isEmpty()) {
                    syncedBuilds.clear();
                    sharedModified = true;
                }
            } else if (sharedDoc == null) {
                // Look for the newest signed-in readable candidate if the newest
                // file is a never-signed-in build writing config keys.
                for (File candidate : existing) {
                    if (candidate == newest) continue;
                    JSONObject parsed = read(candidate);
                    if (parsed == null) continue;
                    JSONObject fallbackAccount = accountState(parsed);
                    if (hasSignedInAccount(fallbackAccount)) {
                        sharedAccount = fallbackAccount;
                        syncedBuilds.add(canonicalKey(candidate));
                        sharedModified = true;
                        break;
                    }
                }
            }
        }

        if (hasSignedInAccount(sharedAccount) && syncedBuilds.add(canonicalKey(target))) {
            sharedModified = true;
        }
        if (sharedModified) {
            write(shared, buildSharedDocument(sharedAccount, syncedBuilds));
        }

        if (!shared.isFile()) return;

        JSONObject targetState;
        if (target.isFile()) {
            targetState = read(target);
            if (targetState == null) return;
        } else {
            if (sharedAccount.length() == 0) return;
            targetState = new JSONObject();
        }

        JSONObject merged = new JSONObject(targetState.toString());
        for (String key : ACCOUNT_KEYS) merged.remove(key);
        for (String key : ACCOUNT_KEYS) {
            if (sharedAccount.has(key)) merged.put(key, sharedAccount.get(key));
        }
        if (!jsonEquals(merged, targetState)) {
            write(target, merged);
        }
    }

    private static boolean hasSignedInAccount(JSONObject account) {
        if (account == null || !account.has("UserId")) {
            return false;
        }
        String userId = account.optString("UserId", "");
        return !userId.isEmpty() && !"null".equals(userId);
    }

    private static boolean isExplicitSignOut(JSONObject source, String path,
                                             java.util.Set<String> syncedBuilds) {
        if (syncedBuilds.contains(path)) {
            return true;
        }
        // Explicit empty UserId or retained PreviousAccountsList marks a build
        // that previously had a session and cleared it.
        return source.has("UserId") || source.has("PreviousAccountsList");
    }

    private static java.util.LinkedHashSet<String> readSyncedBuilds(JSONObject sharedDoc) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        if (sharedDoc == null) {
            return out;
        }
        org.json.JSONArray arr = sharedDoc.optJSONArray(SYNCED_BUILDS_KEY);
        if (arr == null) {
            return out;
        }
        for (int i = 0; i < arr.length(); i++) {
            String item = arr.optString(i, "");
            if (!item.isEmpty()) {
                out.add(item);
            }
        }
        return out;
    }

    private static JSONObject buildSharedDocument(JSONObject account,
                                                  java.util.Set<String> syncedBuilds)
            throws Exception {
        JSONObject doc = accountState(account);
        if (!syncedBuilds.isEmpty()) {
            org.json.JSONArray arr = new org.json.JSONArray();
            for (String path : syncedBuilds) {
                arr.put(path);
            }
            doc.put(SYNCED_BUILDS_KEY, arr);
        }
        return doc;
    }

    private static String canonicalKey(File file) {
        try {
            return file.getCanonicalPath();
        } catch (IOException e) {
            return file.getAbsolutePath();
        }
    }

    private static boolean jsonEquals(JSONObject a, JSONObject b) throws Exception {
        if (a == b) return true;
        if (a == null || b == null || a.length() != b.length()) return false;
        java.util.Iterator<String> keys = a.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (!b.has(key) || !valueEquals(a.get(key), b.get(key))) {
                return false;
            }
        }
        return true;
    }

    private static boolean valueEquals(Object a, Object b) throws Exception {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a instanceof JSONObject && b instanceof JSONObject) {
            return jsonEquals((JSONObject) a, (JSONObject) b);
        }
        if (a instanceof org.json.JSONArray && b instanceof org.json.JSONArray) {
            org.json.JSONArray arrA = (org.json.JSONArray) a;
            org.json.JSONArray arrB = (org.json.JSONArray) b;
            if (arrA.length() != arrB.length()) return false;
            for (int i = 0; i < arrA.length(); i++) {
                if (!valueEquals(arrA.get(i), arrB.get(i))) return false;
            }
            return true;
        }
        return a.equals(b);
    }

    private static JSONObject accountState(JSONObject source) throws Exception {
        JSONObject account = new JSONObject();
        for (String key : ACCOUNT_KEYS) {
            if (source.has(key)) account.put(key, source.get(key));
        }
        return account;
    }

    private static boolean hasPath(List<File> files, File target) {
        String key = canonicalKey(target);
        for (File file : files) {
            if (canonicalKey(file).equals(key)) return true;
        }
        return false;
    }

    private static JSONObject read(File file) {
        try {
            String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            return new JSONObject(text);
        } catch (Exception e) {
            Diag.set("account store: cannot read " + file + ": " + e.getMessage());
            return null;
        }
    }

    private static void write(File file, JSONObject value) {
        File parent = file.getParentFile();
        File temporary = null;
        try {
            if (parent != null) Files.createDirectories(parent.toPath());
            temporary = File.createTempFile(file.getName(), ".tmp", parent);
            Files.write(temporary.toPath(), value.toString().getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(temporary.toPath(), file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary.toPath(), file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
            }
            temporary = null;
            Diag.set("account store: wrote " + file);
        } catch (IOException e) {
            Diag.set("account store: cannot write " + file + ": " + e.getMessage());
        } finally {
            if (temporary != null) {
                //noinspection ResultOfMethodCallIgnored
                temporary.delete();
            }
        }
    }
}
