package top.niunaijun.blackbox.core.system.user;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class UserInfoFileTest {
    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void readRestoresAtomicFileBackupWhenBaseIsMissing() throws Exception {
        File userInfo = new File(temporaryFolder.newFolder("user-info"), "user.conf");
        File backup = new File(userInfo.getPath() + ".bak");
        byte[] recoveredContents = new byte[]{1, 2, 3, 4};
        write(backup, recoveredContents);

        List<String> users = UserInfoFile.read(userInfo, contents -> {
            assertArrayEquals(recoveredContents, contents);
            return Collections.singletonList("existing-user");
        });

        assertEquals(Collections.singletonList("existing-user"), users);
        assertTrue(userInfo.isFile());
        assertArrayEquals(recoveredContents, read(userInfo));
        assertFalse(backup.exists());
    }

    @Test
    public void readTreatsOnlyMissingBaseAndBackupAsAnEmptyList() throws Exception {
        File userInfo = new File(temporaryFolder.newFolder("empty-user-info"), "user.conf");

        List<String> users = UserInfoFile.read(userInfo, contents -> {
            throw new AssertionError("Decoder should not run for a missing user list");
        });

        assertTrue(users.isEmpty());
    }

    @Test
    public void malformedExistingUserListFailsWithoutReplacingPreviouslyLoadedState() throws Exception {
        File userInfo = new File(temporaryFolder.newFolder("malformed-user-info"), "user.conf");
        write(userInfo, new byte[]{0, 1, 2});
        List<String> loadedUsers = Collections.singletonList("preserved-user");

        try {
            loadedUsers = UserInfoFile.read(userInfo, contents -> {
                throw new IOException("Invalid parcel data");
            });
            fail("Expected malformed existing user info to fail closed");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("Could not decode"));
        }

        assertEquals(Collections.singletonList("preserved-user"), loadedUsers);
    }

    private static void write(File file, byte[] contents) throws IOException {
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(contents);
        }
    }

    private static byte[] read(File file) throws IOException {
        byte[] contents = new byte[(int) file.length()];
        try (java.io.FileInputStream input = new java.io.FileInputStream(file)) {
            int offset = 0;
            while (offset < contents.length) {
                int count = input.read(contents, offset, contents.length - offset);
                if (count == -1) {
                    throw new IOException("Unexpected end of file");
                }
                offset += count;
            }
        }
        return contents;
    }
}
