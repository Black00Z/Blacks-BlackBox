package top.niunaijun.blackboxa.automation;

import static androidx.test.espresso.Espresso.onData;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.matcher.RootMatchers.isDialog;
import static org.hamcrest.Matchers.anything;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeFalse;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.net.Uri;
import android.os.SystemClock;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.system.user.BUserInfo;
import com.onebitmonochrome.blacksbbox.view.install.ApkInstallImportActivity;

@RunWith(AndroidJUnit4.class)
public class SharedSplitApkImportTest {
    private static final String FIXTURE_PACKAGE = "com.onebitmonochrome.puzzle8448";
    private static final String APK_MIME_TYPE = "application/vnd.android.package-archive";

    @Test
    public void sharedInstalledSplitSetIsImportedAsOneGuestAndTemporaryArchiveIsRemoved() {
        Context context = ApplicationProvider.getApplicationContext();
        ApplicationInfo fixture;
        try {
            fixture = context.getPackageManager().getApplicationInfo(FIXTURE_PACKAGE, 0);
        } catch (Exception missingFixture) {
            assumeTrue("Install the split APK test fixture to run this device case", false);
            return;
        }

        List<File> apkFiles = new ArrayList<>();
        apkFiles.add(new File(fixture.sourceDir));
        if (fixture.splitSourceDirs != null) {
            for (String splitPath : fixture.splitSourceDirs) {
                apkFiles.add(new File(splitPath));
            }
        }
        assumeTrue("Fixture must contain a base APK and splits", apkFiles.size() >= 3);
        assertTrue("Fixture base must use the recognizable base.apk name",
                "base.apk".equals(apkFiles.get(0).getName()));
        assertTrue("Fixture must include a split APK",
                apkFiles.stream().anyMatch(file -> file.getName().startsWith("split_")));
        for (File apkFile : apkFiles) {
            assertTrue("Fixture APK must be readable: " + apkFile.getName(), apkFile.canRead());
        }

        BlackBoxCore blackBox = BlackBoxCore.get();
        List<BUserInfo> users = blackBox.getUsers();
        int targetUserId = users.isEmpty() ? 0 : users.get(0).id;
        assumeFalse("Preserving the pre-existing guest fixture", blackBox.isInstalled(FIXTURE_PACKAGE, targetUserId));

        ArrayList<Uri> streams = new ArrayList<>();
        for (File apkFile : apkFiles) {
            streams.add(Uri.fromFile(apkFile));
        }
        Intent intent = new Intent(context, ApkInstallImportActivity.class)
                .setAction(Intent.ACTION_SEND_MULTIPLE)
                .setType(APK_MIME_TYPE)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, streams)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

        try (ActivityScenario<ApkInstallImportActivity> scenario = ActivityScenario.launch(intent)) {
            onData(anything()).inRoot(isDialog()).atPosition(0).perform(click());
            assertTrue("All base and split APKs should install together",
                    waitUntilInstalled(blackBox, targetUserId, 45_000));
            assertTrue("The import Activity should finish after reporting the result",
                    waitUntilDestroyed(scenario, 10_000));
        } finally {
            if (blackBox.isInstalled(FIXTURE_PACKAGE, targetUserId)) {
                blackBox.uninstallPackageAsUser(FIXTURE_PACKAGE, targetUserId);
            }
        }

        File[] leftovers = context.getCacheDir().listFiles(
                (directory, name) -> name.startsWith("blackbox-shared-splits-"));
        assertTrue("Temporary APKS archive must be removed after import",
                leftovers == null || leftovers.length == 0);
        assertFalse("Test guest should be cleaned up", blackBox.isInstalled(FIXTURE_PACKAGE, targetUserId));
    }

    private static boolean waitUntilInstalled(BlackBoxCore blackBox, int userId, long timeoutMs) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (SystemClock.uptimeMillis() < deadline) {
            if (blackBox.isInstalled(FIXTURE_PACKAGE, userId)) return true;
            SystemClock.sleep(100);
        }
        return blackBox.isInstalled(FIXTURE_PACKAGE, userId);
    }

    private static boolean waitUntilDestroyed(ActivityScenario<?> scenario, long timeoutMs) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (SystemClock.uptimeMillis() < deadline) {
            if (scenario.getState() == androidx.lifecycle.Lifecycle.State.DESTROYED) return true;
            SystemClock.sleep(50);
        }
        return scenario.getState() == androidx.lifecycle.Lifecycle.State.DESTROYED;
    }
}
