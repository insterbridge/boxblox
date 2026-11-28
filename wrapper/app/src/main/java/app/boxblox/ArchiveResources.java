package app.boxblox;

import android.content.res.AssetManager;
import android.content.res.Resources;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.function.ToIntFunction;

/**
 * The guest's own {@code Resources}, opened from the archive set.
 *
 * Roblox's Java resolves its layouts, strings and assets from its own
 * {@code resources.arsc}. The wrapper's resources have none of them, so a
 * {@code Resources} over the archive is what the guest has to be handed — the
 * same thing the platform does when it loads an installed app.
 *
 * Every verified archive is added to a fresh {@code AssetManager} by path, the
 * base first and the splits in the order the build retained (and unpacked)
 * them. Mounting only the base dropped assets that a split carries — the
 * engine's asset pass and FMOD read through this manager, so a bank that lives
 * in a split looked absent. That is the documented-but-hidden mechanism the
 * platform itself uses, and it reads the files without extracting them.
 */
final class ArchiveResources {

    private static final String TAG = "RobloxWrapper";

    private final RobloxStore.Build build;
    private final Resources host;

    ArchiveResources(RobloxStore.Build build, Resources host) {
        this.build = build;
        this.host = host;
    }

    /**
     * A {@code Resources} over every verified archive, or the host's own when
     * the set cannot be opened completely.
     *
     * Falling back is deliberate: the guest's resources are how it draws its
     * own UI, but a client that cannot open them still has a native surface,
     * and losing the whole session over a resource table would be worse than
     * losing the Java-drawn chrome. The fallback is all-or-nothing: a manager
     * with only the base or only some splits would silently answer "no such
     * asset" for the missing half, which is the failure this class must not
     * hand to the engine.
     */
    Resources open() {
        AssetManager assets = null;
        try {
            assets = AssetManager.class.getDeclaredConstructor().newInstance();
            Method addAssetPath = AssetManager.class.getMethod("addAssetPath", String.class);
            AssetManager manager = assets;
            boolean complete = mountAll(mountOrder(build.getArchives(), build.getApk()), path -> {
                try {
                    Object cookie = addAssetPath.invoke(manager, path);
                    int id = cookie instanceof Integer value ? value : 0;
                    if (id == 0) {
                        Log.w(TAG, "addAssetPath refused " + path);
                    }
                    return id;
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            });
            if (!complete) {
                Log.w(TAG, "addAssetPath refused part of the archive set; using the host's resources");
                close(assets);
                return host;
            }
            Resources resources = new Resources(
                    assets,
                    host.getDisplayMetrics(),
                    host.getConfiguration());
            Log.i(TAG, "opened the archive's resources: " + build.getArchives().size()
                    + " archive(s), base first");
            return resources;
        } catch (Throwable t) {
            Log.w(TAG, "could not open the archive's resources", t);
            close(assets);
            return host;
        }
    }

    /**
     * The mount order: the base archive first, then every split in the order
     * the build retained and unpacked it.
     *
     * <p>The base is forced first because it holds the resource table and the
     * archive's identity. Splits keep their extraction order, so a member that
     * carried assets does not move relative to its neighbours.
     */
    static List<File> mountOrder(List<File> archives, File base) {
        List<File> order = new ArrayList<>(archives.size());
        order.add(base);
        for (File archive : archives) {
            if (!archive.equals(base)) {
                order.add(archive);
            }
        }
        return order;
    }

    /**
     * Add every path, stopping at the first refusal. Returns false when the
     * set is incomplete; the caller must discard the manager instead of
     * returning a partial mount.
     */
    static boolean mountAll(List<File> order, ToIntFunction<String> add) {
        for (File archive : order) {
            if (add.applyAsInt(archive.getAbsolutePath()) == 0) {
                return false;
            }
        }
        return true;
    }

    private static void close(AssetManager assets) {
        if (assets == null) return;
        try {
            assets.close();
        } catch (Throwable ignored) {
            // The manager is being discarded; a close failure changes nothing.
        }
    }
}
