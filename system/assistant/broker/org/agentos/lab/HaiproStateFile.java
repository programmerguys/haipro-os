package org.agentos.lab;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import org.json.JSONObject;

/**
 * One owner-only JSON state file, atomically replaced (write a temporary file, fsync, rename), with the
 * same damage policy as {@link ProactiveEventStore}: an unreadable or foreign-version file is preserved
 * beside the store and the owner starts empty. Used by the HaiPro work-item board and the remote bridge.
 */
final class HaiproStateFile implements ProactiveEventBus.Persistence {
    static final long MAX_BYTES = 4L * 1024 * 1024;
    final File directory, file;
    private final String name;
    private final int version;

    HaiproStateFile(File directory, String name, int version) throws IOException {
        if (!name.matches("[a-z][a-z0-9-]{0,31}")) throw new IllegalArgumentException("STATE_NAME_INVALID");
        this.directory = directory;
        this.name = name;
        this.version = version;
        this.file = new File(directory, name + ".json");
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("STATE_STORE_UNAVAILABLE");
        owner(directory, "rwx------");
    }

    static void owner(File path, String mode) {
        try { Files.setPosixFilePermissions(path.toPath(), PosixFilePermissions.fromString(mode)); }
        catch (Exception unsupported) { /* Non-POSIX test filesystems keep their defaults. */ }
    }

    @Override public JSONObject load() throws Exception {
        if (!file.exists()) return null;
        try {
            if (file.length() > MAX_BYTES) throw new IOException("STATE_STORE_TOO_LARGE");
            JSONObject state = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            if (state.optInt("version") != version) throw new IOException("STATE_STORE_UNSUPPORTED_VERSION");
            return state;
        } catch (Exception damaged) {
            File preserved = new File(directory, name + ".invalid-" + System.currentTimeMillis() + ".json");
            if (!file.renameTo(preserved)) throw new IOException("STATE_STORE_DAMAGED", damaged);
            System.err.println("HaiPro state " + name + " was unreadable and has been preserved as " + preserved.getName());
            return null;
        }
    }

    @Override public void save(JSONObject state) throws Exception {
        byte[] bytes = state.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) throw new IOException("STATE_STORE_FULL");
        File tmp = new File(directory, name + ".json.tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            owner(tmp, "rw-------");
            out.write(bytes);
            out.getFD().sync();
        }
        if (!tmp.renameTo(file)) throw new IOException("STATE_STORE_WRITE_FAILED");
    }
}
