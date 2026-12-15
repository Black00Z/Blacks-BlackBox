package top.niunaijun.blackbox.core.system.pm;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.zip.CRC32;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class AppIdRegistryRecoveryTest {
    @Test
    public void interruptedFirstInstallRestoresUidCounterMapAndSharedUserState() {
        Map<String, Integer> appIds = new HashMap<>();
        appIds.put("installed.package", 4);
        appIds.put("stale.package", 2);
        Map<String, AppIdRegistryRecovery.SharedUserState> sharedUsers = new HashMap<>();
        sharedUsers.put("existing.shared", new AppIdRegistryRecovery.SharedUserState(
                "existing.shared", 11004, 28));
        AppIdRegistryRecovery.State before = new AppIdRegistryRecovery.State(4, appIds, sharedUsers);

        AppIdRegistryRecovery.Journal journal = AppIdRegistryRecovery.prepare(
                "new.package", "new.shared", 0, null, before,
                new HashSet<>(Collections.singletonList("installed.package")),
                10000, 19999);

        assertEquals(10005, journal.expectedAppId);
        assertEquals(Integer.valueOf(5), journal.after.appIds.get("new.package"));
        assertFalse(journal.after.appIds.containsKey("stale.package"));
        assertTrue(journal.after.sharedUsers.containsKey("new.shared"));
        try {
            journal = AppIdRegistryRecovery.decode(AppIdRegistryRecovery.encode(journal));
        } catch (IOException error) {
            throw new AssertionError(error);
        }
        assertTrue(AppIdRegistryRecovery.hasCommittedPackageSettings(journal,
                "published", "new.package", "new.shared", journal.expectedAppId, true));
        assertFalse(AppIdRegistryRecovery.hasCommittedPackageSettings(journal,
                "published", "new.package", "different.shared", journal.expectedAppId, true));

        AppIdRegistryRecovery.State recovered = AppIdRegistryRecovery.recover(
                journal, journal.after, false);

        assertEquals(4, recovered.currentCounter);
        assertEquals(Integer.valueOf(4), recovered.appIds.get("installed.package"));
        assertFalse(recovered.appIds.containsKey("new.package"));
        assertEquals(Integer.valueOf(2), recovered.appIds.get("stale.package"));
        assertEquals(sharedUsers, recovered.sharedUsers);
        AppIdRegistryRecovery.State recoveredAgain = AppIdRegistryRecovery.recover(
                journal, recovered, false);
        assertEquals(recovered.currentCounter, recoveredAgain.currentCounter);
        assertEquals(recovered.appIds, recoveredAgain.appIds);
        assertEquals(recovered.sharedUsers, recoveredAgain.sharedUsers);

        Map<String, Integer> appIdsAfterUnrelatedChange = new HashMap<>(journal.after.appIds);
        appIdsAfterUnrelatedChange.put("later.package", 6);
        AppIdRegistryRecovery.State currentWithUnrelatedChange = new AppIdRegistryRecovery.State(
                6, appIdsAfterUnrelatedChange, journal.after.sharedUsers);
        AppIdRegistryRecovery.State merged = AppIdRegistryRecovery.recover(
                journal, currentWithUnrelatedChange, false);
        assertEquals(6, merged.currentCounter);
        assertEquals(Integer.valueOf(6), merged.appIds.get("later.package"));
        assertFalse(merged.appIds.containsKey("new.package"));
        assertEquals(Integer.valueOf(2), merged.appIds.get("stale.package"));
    }

    @Test
    public void packageConfFingerprintDetectsOnlyPersistedSettingsChanges() {
        assertFalse(AppIdRegistryRecovery.hasPackageConfChanged(null, null));
        assertFalse(AppIdRegistryRecovery.hasPackageConfChanged("before", "before"));
        assertTrue(AppIdRegistryRecovery.hasPackageConfChanged(null, "created"));
        assertTrue(AppIdRegistryRecovery.hasPackageConfChanged("before", null));
        assertTrue(AppIdRegistryRecovery.hasPackageConfChanged("before", "after"));
    }

    @Test
    public void packageDirectoryExistenceSurvivesJournalRoundTripAndAbortMarking() throws Exception {
        AppIdRegistryRecovery.State before = new AppIdRegistryRecovery.State(
                0, Collections.<String, Integer>emptyMap(),
                Collections.<String, AppIdRegistryRecovery.SharedUserState>emptyMap());
        AppIdRegistryRecovery.Journal journal = AppIdRegistryRecovery.prepare(
                "new.package", null, 0, null, false, before,
                Collections.<String>emptySet(), 10000, 19999);

        journal = AppIdRegistryRecovery.decode(AppIdRegistryRecovery.encode(journal));

        assertFalse(journal.packageDirectoryExistedBefore);
        assertFalse(journal.markAborting().packageDirectoryExistedBefore);
    }

    @Test
    public void versionOneJournalPreservesUnknownPreexistingDirectoryState() throws Exception {
        AppIdRegistryRecovery.Journal journal = AppIdRegistryRecovery.decode(
                encodeVersionOneJournal());

        assertTrue(journal.packageDirectoryExistedBefore);
    }

    @Test
    public void validPublishedPackageSettingsCommitTheFirstInstall() throws Exception {
        AppIdRegistryRecovery.State before = new AppIdRegistryRecovery.State(
                0, Collections.<String, Integer>emptyMap(),
                Collections.<String, AppIdRegistryRecovery.SharedUserState>emptyMap());
        AppIdRegistryRecovery.Journal journal = AppIdRegistryRecovery.prepare(
                "new.package", null, 0, "package-settings-before-publication", before,
                Collections.<String>emptySet(), 10000, 19999);
        String publishedFingerprint = "package-settings-after-publication";
        journal = AppIdRegistryRecovery.decode(AppIdRegistryRecovery.encode(journal));

        assertTrue(AppIdRegistryRecovery.hasCommittedPackageSettings(journal,
                publishedFingerprint, "new.package", null, journal.expectedAppId, true));
        assertFalse(AppIdRegistryRecovery.hasCommittedPackageSettings(journal,
                "package-settings-before-publication", "new.package", null,
                journal.expectedAppId, true));
        assertFalse(AppIdRegistryRecovery.hasCommittedPackageSettings(journal,
                publishedFingerprint, "another.package", null, journal.expectedAppId, true));
        assertFalse(AppIdRegistryRecovery.hasCommittedPackageSettings(journal,
                publishedFingerprint, "new.package", "unexpected.shared",
                journal.expectedAppId, true));
        assertFalse(AppIdRegistryRecovery.hasCommittedPackageSettings(journal,
                publishedFingerprint, "new.package", null, journal.expectedAppId + 1, true));
        assertFalse(AppIdRegistryRecovery.hasCommittedPackageSettings(journal,
                publishedFingerprint, "new.package", null, journal.expectedAppId, false));
        assertFalse(AppIdRegistryRecovery.hasCommittedPackageSettings(journal.markAborting(),
                publishedFingerprint, "new.package", null, journal.expectedAppId, true));

        AppIdRegistryRecovery.State recovered = AppIdRegistryRecovery.recover(
                journal, journal.after, true);
        assertEquals(journal.after.currentCounter, recovered.currentCounter);
        assertEquals(journal.after.appIds, recovered.appIds);
    }

    @Test
    public void malformedOrIncompleteJournalIsRejectedWithoutChangingRegistryState() throws Exception {
        AppIdRegistryRecovery.State before = new AppIdRegistryRecovery.State(
                3, Collections.singletonMap("existing.package", 3),
                Collections.<String, AppIdRegistryRecovery.SharedUserState>emptyMap());
        AppIdRegistryRecovery.Journal journal = AppIdRegistryRecovery.prepare(
                "new.package", null, 0, null, before,
                new HashSet<>(Arrays.asList("existing.package")), 10000, 19999);
        byte[] completeJournal = AppIdRegistryRecovery.encode(journal);
        byte[] truncatedJournal = Arrays.copyOf(completeJournal, completeJournal.length - 3);
        AppIdRegistryRecovery.State current = journal.after.copy();
        Map<String, Integer> unchangedAppIds = new HashMap<>(current.appIds);
        Map<String, AppIdRegistryRecovery.SharedUserState> unchangedSharedUsers =
                new HashMap<>(current.sharedUsers);
        int unchangedCounter = current.currentCounter;

        try {
            AppIdRegistryRecovery.decode(truncatedJournal);
            fail("Expected truncated journal to be rejected");
        } catch (IOException expected) {
            assertNotNull(expected.getMessage());
        }

        byte[] corruptedJournal = completeJournal.clone();
        corruptedJournal[0] ^= 0x01;
        try {
            AppIdRegistryRecovery.decode(corruptedJournal);
            fail("Expected corrupted journal to be rejected");
        } catch (IOException expected) {
            assertNotNull(expected.getMessage());
        }

        assertEquals(unchangedCounter, current.currentCounter);
        assertEquals(unchangedAppIds, current.appIds);
        assertEquals(unchangedSharedUsers, current.sharedUsers);
    }

    private static byte[] encodeVersionOneJournal() throws IOException {
        ByteArrayOutputStream contentBytes = new ByteArrayOutputStream();
        DataOutputStream content = new DataOutputStream(contentBytes);
        content.writeInt(0x42414944);
        content.writeInt(1);
        content.writeUTF("legacy.package");
        content.writeBoolean(false);
        content.writeInt(0);
        content.writeInt(10001);
        content.writeBoolean(false);
        content.writeBoolean(false);
        writeEmptyState(content);
        writeEmptyState(content);
        content.flush();

        byte[] payload = contentBytes.toByteArray();
        CRC32 checksum = new CRC32();
        checksum.update(payload);
        ByteArrayOutputStream encodedBytes = new ByteArrayOutputStream();
        encodedBytes.write(payload);
        DataOutputStream encoded = new DataOutputStream(encodedBytes);
        encoded.writeLong(checksum.getValue());
        encoded.flush();
        return encodedBytes.toByteArray();
    }

    private static void writeEmptyState(DataOutputStream output) throws IOException {
        output.writeInt(0);
        output.writeInt(0);
        output.writeInt(0);
    }
}
