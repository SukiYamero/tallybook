package androidx.datastore.core;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

// Replaces DataStore's class of the same name in host tests on Windows. Outside Robolectric the
// stubbed SDK_INT is 0, so DataStore falls back to File.renameTo, which on Windows cannot replace
// an existing file.
public final class FileMoves_androidKt {
    private FileMoves_androidKt() {}

    public static boolean atomicMoveTo(File source, File target) {
        try {
            Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
