package top.niunaijun.blackbox.core.system.pm;

import android.os.Parcel;
import android.os.Parcelable;
import android.util.AtomicFile;

import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.user.BUserHandle;
import top.niunaijun.blackbox.entity.pm.InstallOption;
import top.niunaijun.blackbox.utils.CloseUtils;
import top.niunaijun.blackbox.utils.BzFileUtils;


public class BPackageSettings implements Parcelable {
    private static final int RESTORE_INSTALL_ID_TRAILER_MAGIC = 0x42525349;
    private static final int RESTORE_INSTALL_ID_TRAILER_VERSION = 1;
    private static final Pattern RESTORE_INSTALL_ID_PATTERN = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    public BPackage pkg;
    public int appId;
    public InstallOption installOption;
    private String restoreInstallId;
    public Map<Integer, BPackageUserState> userState = new HashMap<>();
    static final BPackageUserState DEFAULT_USER_STATE = new BPackageUserState();

    public BPackageSettings() {
    }

    public List<BPackageUserState> getUserState() {
        return new ArrayList<>(userState.values());
    }

    public String getRestoreInstallId() {
        return restoreInstallId;
    }

    public void setRestoreInstallId(String restoreInstallId) {
        if (restoreInstallId != null && !isValidRestoreInstallId(restoreInstallId)) {
            throw new IllegalArgumentException("Invalid restore install UUID");
        }
        this.restoreInstallId = restoreInstallId;
    }

    public static boolean isValidRestoreInstallId(String restoreInstallId) {
        return restoreInstallId != null && RESTORE_INSTALL_ID_PATTERN.matcher(restoreInstallId).matches();
    }

    static String readOptionalRestoreInstallIdTrailer(Parcel in) {
        if (in.dataAvail() == 0) {
            return null;
        }
        if (in.dataAvail() < 8) {
            throw new IllegalArgumentException("Malformed package settings trailer");
        }
        int magic = in.readInt();
        int version = in.readInt();
        String restoreInstallId = in.readString();
        if (magic != RESTORE_INSTALL_ID_TRAILER_MAGIC
                || version != RESTORE_INSTALL_ID_TRAILER_VERSION
                || !isValidRestoreInstallId(restoreInstallId)
                || in.dataAvail() != 0) {
            throw new IllegalArgumentException("Malformed package settings trailer");
        }
        return restoreInstallId;
    }

    private void writeRestoreInstallIdTrailer(Parcel dest) {
        if (restoreInstallId == null) {
            return;
        }
        if (!isValidRestoreInstallId(restoreInstallId)) {
            throw new IllegalArgumentException("Invalid restore install UUID");
        }
        dest.writeInt(RESTORE_INSTALL_ID_TRAILER_MAGIC);
        dest.writeInt(RESTORE_INSTALL_ID_TRAILER_VERSION);
        dest.writeString(restoreInstallId);
    }

    public List<Integer> getUserIds() {
        return new ArrayList<>(userState.keySet());
    }

    public void setInstalled(boolean inst, int userId) {
        modifyUserState(userId).installed = inst;
    }

    public boolean getInstalled(int userId) {
        return readUserState(userId).installed;
    }

    public boolean getStopped(int userId) {
        return readUserState(userId).stopped;
    }

    public void setStopped(boolean stop, int userId) {
        modifyUserState(userId).stopped = stop;
    }

    public boolean getHidden(int userId) {
        return readUserState(userId).hidden;
    }

    public void setHidden(boolean hidden, int userId) {
        modifyUserState(userId).hidden = hidden;
    }

    public void removeUser(int userId) {
        userState.remove(userId);
    }

    public BPackageUserState readUserState(int userId) {
        BPackageUserState state = userState.get(userId);
        if (state == null && userId >= 0) {
            state = userState.get(BUserHandle.USER_ALL);
        }
        if (state == null) {
            state = new BPackageUserState();
        }
        state = new BPackageUserState(state);
        

        if (userId == BUserHandle.USER_ALL) {
            state.installed = true;
        }
        return state;
    }

    private BPackageUserState modifyUserState(int userId) {
        BPackageUserState state = userState.get(userId);
        if (state == null) {
            state = new BPackageUserState();
            userState.put(userId, state);
        }
        return state;
    }

    public boolean save() {
        synchronized (this) {
            Parcel parcel = Parcel.obtain();
            AtomicFile atomicFile = new AtomicFile(BEnvironment.getPackageConf(pkg.packageName));
            FileOutputStream fileOutputStream = null;
            try {
                writeToParcel(parcel, 0);
                writeRestoreInstallIdTrailer(parcel);
                parcel.setDataPosition(0);
                fileOutputStream = atomicFile.startWrite();
                BzFileUtils.writeParcelToOutput(parcel, fileOutputStream);
                atomicFile.finishWrite(fileOutputStream);
                return true;
            } catch (Throwable e) {
                e.printStackTrace();
                if (fileOutputStream != null) {
                    try {
                        atomicFile.failWrite(fileOutputStream);
                    } catch (Throwable failError) {
                        e.addSuppressed(failError);
                    }
                }
                return false;
            } finally {
                parcel.recycle();
                CloseUtils.close(fileOutputStream);
            }
        }
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeParcelable(this.pkg, flags);
        dest.writeInt(this.appId);
        dest.writeParcelable(this.installOption, flags);
        dest.writeInt(this.userState.size());
        for (Map.Entry<Integer, BPackageUserState> entry : this.userState.entrySet()) {
            dest.writeValue(entry.getKey());
            dest.writeParcelable(entry.getValue(), flags);
        }
    }

    protected BPackageSettings(Parcel in) {
        this.pkg = in.readParcelable(BPackage.class.getClassLoader());
        this.appId = in.readInt();
        this.installOption = in.readParcelable(InstallOption.class.getClassLoader());
        int userStateSize = in.readInt();
        this.userState = new HashMap<Integer, BPackageUserState>(userStateSize);
        for (int i = 0; i < userStateSize; i++) {
            Integer key = (Integer) in.readValue(Integer.class.getClassLoader());
            BPackageUserState value = in.readParcelable(BPackageUserState.class.getClassLoader());
            this.userState.put(key, value);
        }
    }

    public static final Creator<BPackageSettings> CREATOR = new Creator<BPackageSettings>() {
        @Override
        public BPackageSettings createFromParcel(Parcel source) {
            return new BPackageSettings(source);
        }

        @Override
        public BPackageSettings[] newArray(int size) {
            return new BPackageSettings[size];
        }
    };
}
