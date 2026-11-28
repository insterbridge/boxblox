package app.boxblox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Regression for assets carried by a split.
 *
 * <p>The FMOD-visible {@code AssetManager} is built by {@link ArchiveResources}
 * from the whole verified archive set. Mounting only the base made a split's
 * {@code assets/} unreachable, so these tests pin the order and the
 * all-or-nothing rule that method relies on. The reflection call and the real
 * {@code AssetManager} only exist on Android; the order and refusal behavior
 * are pure and are checked here.
 */
public final class ArchiveResourcesTest {

    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void mountOrderPutsBaseFirstThenSplitsInRetainedOrder() throws Exception {
        File splitB = apk("config.extra.apk");
        File base = apk("roblox.apk", "classes.dex",
                "assets/content/fonts/font.dat");
        File splitA = apk("config.arm64_v8a.apk",
                "lib/arm64-v8a/libroblox.so",
                "assets/content/sounds/engine.bank");

        // Extraction walks the retained list in this order and a later archive
        // can contribute assets of its own.
        List<File> retained = List.of(splitB, base, splitA);
        assertEquals(List.of(base, splitB, splitA),
                ArchiveResources.mountOrder(retained, base));
    }

    @Test
    public void mountAllAddsEveryVerifiedMemberOnce() throws Exception {
        File base = apk("roblox.apk", "classes.dex");
        File abi = apk("config.arm64_v8a.apk", "lib/arm64-v8a/libroblox.so");
        File assets = apk("config.assets.apk", "assets/content/sounds/engine.bank");
        List<File> order = ArchiveResources.mountOrder(
                List.of(base, abi, assets), base);

        List<String> added = new ArrayList<>();
        assertTrue(ArchiveResources.mountAll(order, path -> {
            added.add(path);
            return 7;
        }));
        assertEquals(List.of(
                base.getAbsolutePath(),
                abi.getAbsolutePath(),
                assets.getAbsolutePath()), added);
    }

    @Test
    public void aRefusedSplitMakesTheWholeMountIncomplete() throws Exception {
        File base = apk("roblox.apk", "classes.dex");
        File split = apk("config.arm64_v8a.apk", "lib/arm64-v8a/libroblox.so");
        File assets = apk("config.assets.apk", "assets/content/sounds/engine.bank");
        List<File> order = ArchiveResources.mountOrder(
                List.of(base, split, assets), base);

        List<String> attempted = new ArrayList<>();
        assertFalse(ArchiveResources.mountAll(order, path -> {
            attempted.add(path);
            // The second path is refused: the caller must discard the manager
            // rather than hand a base-only or partly mounted set to the guest.
            return attempted.size() == 2 ? 0 : 1;
        }));
        assertEquals(List.of(base.getAbsolutePath(), split.getAbsolutePath()), attempted);
    }

    private File apk(String name, String... entries) throws IOException {
        File file = temporary.newFile(name);
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(file))) {
            for (String entry : entries) {
                out.putNextEntry(new ZipEntry(entry));
                out.write(1);
                out.closeEntry();
            }
        }
        return file;
    }

}
