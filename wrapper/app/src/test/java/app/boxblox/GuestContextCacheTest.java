package app.boxblox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public final class GuestContextCacheTest {

    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void migratesLegacyCacheIntoAbsentTarget() throws Exception {
        File legacy = temporary.newFolder("legacy_cache");
        Files.write(new File(legacy, "rbx.bin").toPath(), "old".getBytes(StandardCharsets.UTF_8));
        File target = new File(temporary.newFolder("app_cache"), "guest/abc/cache");

        GuestContext.migrateLegacyCacheDir(legacy, target);

        assertFalse(legacy.exists());
        assertEquals("old", read(new File(target, "rbx.bin")));
    }

    @Test
    public void migratesLegacyCacheWhenTargetDirectoryAlreadyExistsEmpty() throws Exception {
        File legacy = temporary.newFolder("legacy_cache");
        Files.write(new File(legacy, "blob.dat").toPath(), "cached".getBytes(StandardCharsets.UTF_8));
        File target = temporary.newFolder("empty_target");
        assertTrue(target.isDirectory());

        GuestContext.migrateLegacyCacheDir(legacy, target);

        assertFalse(legacy.exists());
        assertEquals("cached", read(new File(target, "blob.dat")));
    }

    @Test
    public void mergesLegacyCacheWithoutClobberingExistingTargetFiles() throws Exception {
        File legacy = temporary.newFolder("legacy_cache");
        Files.write(new File(legacy, "shared.dat").toPath(), "stale".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(legacy, "only_old.dat").toPath(), "keep".getBytes(StandardCharsets.UTF_8));

        File target = temporary.newFolder("nonempty_target");
        Files.write(new File(target, "shared.dat").toPath(), "fresh".getBytes(StandardCharsets.UTF_8));

        GuestContext.migrateLegacyCacheDir(legacy, target);

        assertFalse(legacy.exists());
        assertEquals("fresh", read(new File(target, "shared.dat")));
        assertEquals("keep", read(new File(target, "only_old.dat")));
    }

    private static String read(File file) throws Exception {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }
}
