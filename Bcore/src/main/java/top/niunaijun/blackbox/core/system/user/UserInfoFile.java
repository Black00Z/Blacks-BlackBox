package top.niunaijun.blackbox.core.system.user;

import androidx.core.util.AtomicFile;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.List;

/** Reads the persisted user list without treating damaged state as an empty list. */
final class UserInfoFile {
    interface Decoder<T> {
        List<T> decode(byte[] contents) throws Exception;
    }

    private UserInfoFile() {
    }

    static <T> List<T> read(File file, Decoder<T> decoder) throws IOException {
        File backup = new File(file.getPath() + ".bak");
        if (!file.exists() && !backup.exists()) {
            return Collections.emptyList();
        }

        byte[] contents;
        try (InputStream input = new AtomicFile(file).openRead()) {
            contents = readFully(input);
        }

        try {
            List<T> users = decoder.decode(contents);
            if (users == null) {
                throw new IOException("User info decoder returned no list");
            }
            return users;
        } catch (Exception error) {
            throw new IOException("Could not decode existing user info file: " + file, error);
        }
    }

    private static byte[] readFully(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }
}
