package top.niunaijun.blackbox.fake.service;

import android.content.Context;
import android.os.IBinder;
import android.os.Bundle;
import android.telephony.CellInfo;
import android.telephony.CellIdentityCdma;
import android.telephony.CellIdentityGsm;
import android.telephony.NeighboringCellInfo;
import android.text.TextUtils;
import android.telephony.TelephonyManager;
import android.telephony.cdma.CdmaCellLocation;
import android.telephony.CellInfoCdma;
import android.telephony.CellInfoGsm;
import android.telephony.CellSignalStrengthCdma;
import android.telephony.CellSignalStrengthGsm;
import android.telephony.gsm.GsmCellLocation;
import android.util.Log;

import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import black.android.os.BRServiceManager;
import black.android.telephony.BRCellIdentityCdma;
import black.android.telephony.BRCellIdentityGsm;
import black.android.telephony.BRCellInfoCdma;
import black.android.telephony.BRCellInfoGsm;
import black.android.telephony.BRCellSignalStrengthCdma;
import black.android.telephony.BRCellSignalStrengthGsm;
import black.com.android.internal.telephony.BRITelephonyStub;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.entity.location.BCell;
import top.niunaijun.blackbox.fake.frameworks.BLocationManager;
import top.niunaijun.blackbox.fake.hook.BinderInvocationStub;
import top.niunaijun.blackbox.fake.hook.MethodHook;
import top.niunaijun.blackbox.fake.hook.ProxyMethod;
import top.niunaijun.blackbox.utils.Md5Utils;
import top.niunaijun.blackbox.utils.Slog;


public class ITelephonyManagerProxy extends BinderInvocationStub {
    public static final String TAG = "ITelephonyManagerProxy";

    public ITelephonyManagerProxy() {
        super(BRServiceManager.get().getService(Context.TELEPHONY_SERVICE));
    }

    @Override
    protected Object getWho() {
        IBinder telephony = BRServiceManager.get().getService(Context.TELEPHONY_SERVICE);
        return BRITelephonyStub.get().asInterface(telephony);
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
        replaceSystemService(Context.TELEPHONY_SERVICE);
    }

    @Override
    public boolean isBadEnv() {
        return false;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        try {
            rewriteCallingPackage(args);
            return super.invoke(proxy, method, args);
        } catch (Throwable e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof SecurityException || cause instanceof IllegalArgumentException) {
                String msg = cause.getMessage();
                if (msg != null && (msg.contains("does not belong to")
                        || msg.contains("callingPackage")
                        || msg.contains("Calling uid"))) {
                    Slog.w(TAG, "UID/package enforcement in telephony call " + method.getName() + ", returning safe default: " + msg);
                    return safeReturnValue(method);
                }
            }
            throw e;
        }
    }

    private static void rewriteCallingPackage(Object[] args) {
        if (args == null || args.length == 0) {
            return;
        }

        String vPkg = null;
        try {
            vPkg = BActivityThread.getAppPackageName();
        } catch (Throwable ignored) {
        }
        String hostPkg = BlackBoxCore.getHostPkg();
        if (TextUtils.isEmpty(vPkg) || TextUtils.isEmpty(hostPkg) || TextUtils.equals(vPkg, hostPkg)) {
            return;
        }

        for (int i = 0; i < args.length; i++) {
            if (args[i] instanceof String && TextUtils.equals((String) args[i], vPkg)) {
                args[i] = hostPkg;
            }
        }
    }

    private static Object safeReturnValue(Method method) {
        Class<?> rt = method.getReturnType();
        if (rt == null || rt == Void.TYPE) {
            return null;
        }
        if (rt == Boolean.TYPE) {
            return false;
        }
        if (rt == Integer.TYPE) {
            return 0;
        }
        if (rt == Long.TYPE) {
            return 0L;
        }
        if (rt == Float.TYPE) {
            return 0f;
        }
        if (rt == Double.TYPE) {
            return 0d;
        }
        if (rt == String.class) {
            return "";
        }
        if (List.class.isAssignableFrom(rt)) {
            return Collections.emptyList();
        }
        if (rt == Bundle.class) {
            return new Bundle();
        }
        if (rt.isArray()) {
            return Array.newInstance(rt.getComponentType(), 0);
        }
        return null;
    }

    @ProxyMethod("getDeviceId")
    public static class GetDeviceId extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {


            return Md5Utils.md5(BlackBoxCore.getHostPkg());
        }
    }

    @ProxyMethod("getImeiForSlot")
    public static class getImeiForSlot extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {


            return Md5Utils.md5(BlackBoxCore.getHostPkg());
        }
    }

    @ProxyMethod("getMeidForSlot")
    public static class GetMeidForSlot extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {


            return Md5Utils.md5(BlackBoxCore.getHostPkg());
        }
    }

    @ProxyMethod("isUserDataEnabled")
    public static class IsUserDataEnabled extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            return true;
        }
    }


    @ProxyMethod("getLine1NumberForDisplay")
    public static class getLine1NumberForDisplay extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            return "";
        }
    }

    @ProxyMethod("getSubscriberId")
    public static class GetSubscriberId extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            return Md5Utils.md5(BlackBoxCore.getHostPkg());
        }
    }

    @ProxyMethod("getDeviceIdWithFeature")
    public static class GetDeviceIdWithFeature extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            return Md5Utils.md5(BlackBoxCore.getHostPkg());
        }
    }

    @ProxyMethod("getCellLocation")
    public static class GetCellLocation extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            Log.d(TAG, "getCellLocation");
            if (BLocationManager.isFakeLocationEnable()) {
                BCell cell = BLocationManager.get().getCell(
                        BActivityThread.getUserId(), BActivityThread.getAppPackageName());
                return toCellLocation(cell);
            }
            return method.invoke(who, args);
        }
    }

    @ProxyMethod("getAllCellInfo")
    public static class GetAllCellInfo extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            if (BLocationManager.isFakeLocationEnable()) {
                List<BCell> cells = BLocationManager.get().getAllCell(
                        BActivityThread.getUserId(), BActivityThread.getAppPackageName());
                if (cells == null || cells.isEmpty()) {
                    return Collections.emptyList();
                }
                List<CellInfo> cellInfo = new ArrayList<>(cells.size());
                for (BCell cell : cells) {
                    CellInfo converted = toCellInfo(cell);
                    if (converted != null) {
                        cellInfo.add(converted);
                    }
                }
                return cellInfo;
            }
            try {
                return method.invoke(who, args);
            } catch (Throwable e) {
                return null;
            }
        }
    }

    @ProxyMethod("getNetworkOperator")
    public static class GetNetworkOperator extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            Log.d(TAG, "getNetworkOperator");
            return method.invoke(who, args);
        }
    }

    @ProxyMethod("getNetworkTypeForSubscriber")
    public static class GetNetworkTypeForSubscriber extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(who, args);
            } catch (Throwable e) {
                return 0;
            }
        }
    }

    @ProxyMethod("getNeighboringCellInfo")
    public static class GetNeighboringCellInfo extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            Log.d(TAG, "getNeighboringCellInfo");
            if (BLocationManager.isFakeLocationEnable()) {
                List<BCell> cells = BLocationManager.get().getNeighboringCell(
                        BActivityThread.getUserId(), BActivityThread.getAppPackageName());
                if (cells == null || cells.isEmpty()) {
                    return Collections.emptyList();
                }

                List<NeighboringCellInfo> neighboringCells = new ArrayList<>(cells.size());
                for (BCell cell : cells) {
                    if (cell == null || cell.TYPE != BCell.PHONE_TYPE_GSM) {
                        continue;
                    }
                    String location = String.format(Locale.ROOT, "%04x%04x",
                            cell.LAC >= 0 && cell.LAC <= 0xffff ? cell.LAC : 0xffff,
                            cell.CID >= 0 && cell.CID <= 0xffff ? cell.CID : 0xffff);
                    neighboringCells.add(new NeighboringCellInfo(
                            NeighboringCellInfo.UNKNOWN_RSSI,
                            location,
                            TelephonyManager.NETWORK_TYPE_GPRS));
                }
                return neighboringCells;
            }
            return method.invoke(who, args);
        }
    }

    private static android.telephony.CellLocation toCellLocation(BCell cell) {
        if (cell == null) {
            return null;
        }
        if (cell.TYPE == BCell.PHONE_TYPE_GSM) {
            GsmCellLocation location = new GsmCellLocation();
            int lac = cell.LAC >= 0 && cell.LAC <= 0xffff ? cell.LAC : -1;
            int cid = cell.CID >= 0 && cell.CID <= 0xffff ? cell.CID : -1;
            location.setLacAndCid(lac, cid);
            return location;
        }
        if (cell.TYPE == BCell.PHONE_TYPE_CDMA) {
            CdmaCellLocation location = new CdmaCellLocation();
            location.setCellLocationData(
                    inRange(cell.CID, 0, 0xffff) ? cell.CID : -1,
                    -1,
                    -1,
                    inRange(cell.MCC, 0, 0x7fff) ? cell.MCC : -1,
                    inRange(cell.MNC, 0, 0xffff) ? cell.MNC : -1);
            return location;
        }
        return null;
    }

    private static CellInfo toCellInfo(BCell cell) {
        if (cell == null) {
            return null;
        }
        try {
            if (cell.TYPE == BCell.PHONE_TYPE_GSM) {
                CellIdentityGsm identity = BRCellIdentityGsm.getWithException()._new();
                BRCellIdentityGsm.getWithException(identity)._set_mLac(
                        inRange(cell.LAC, 0, 0xffff) ? cell.LAC : -1);
                BRCellIdentityGsm.getWithException(identity)._set_mCid(
                        inRange(cell.CID, 0, 0xffff) ? cell.CID : -1);
                setOptionalGsmIdentityFields(identity, cell);

                CellSignalStrengthGsm signalStrength =
                        BRCellSignalStrengthGsm.getWithException()._new();
                CellInfoGsm info = BRCellInfoGsm.getWithException()._new();
                BRCellInfoGsm.getWithException(info)._set_mCellIdentityGsm(identity);
                BRCellInfoGsm.getWithException(info)._set_mCellSignalStrengthGsm(signalStrength);
                return info;
            }
            if (cell.TYPE == BCell.PHONE_TYPE_CDMA) {
                CellIdentityCdma identity = BRCellIdentityCdma.getWithException()._new();
                BRCellIdentityCdma.getWithException(identity)._set_mBasestationId(
                        inRange(cell.CID, 0, 0xffff) ? cell.CID : -1);
                BRCellIdentityCdma.getWithException(identity)._set_mNetworkId(
                        inRange(cell.MNC, 0, 0xffff) ? cell.MNC : -1);
                BRCellIdentityCdma.getWithException(identity)._set_mSystemId(
                        inRange(cell.MCC, 0, 0x7fff) ? cell.MCC : -1);

                CellSignalStrengthCdma signalStrength =
                        BRCellSignalStrengthCdma.getWithException()._new();
                CellInfoCdma info = BRCellInfoCdma.getWithException()._new();
                BRCellInfoCdma.getWithException(info)._set_mCellIdentityCdma(identity);
                BRCellInfoCdma.getWithException(info)._set_mCellSignalStrengthCdma(signalStrength);
                return info;
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not convert fake cell information", error);
        }
        return null;
    }

    private static void setOptionalGsmIdentityFields(CellIdentityGsm identity, BCell cell) {
        if (inRange(cell.MCC, 1, 999)) {
            try {
                BRCellIdentityGsm.getWithException(identity)._set_mMcc(cell.MCC);
            } catch (Throwable ignored) {
            }
            try {
                BRCellIdentityGsm.getWithException(identity)._set_mMccStr(
                        String.format(Locale.ROOT, "%03d", cell.MCC));
            } catch (Throwable ignored) {
            }
        }
        if (inRange(cell.MNC, 0, 999)) {
            try {
                BRCellIdentityGsm.getWithException(identity)._set_mMnc(cell.MNC);
            } catch (Throwable ignored) {
            }
            try {
                String mnc = cell.MNC < 100
                        ? String.format(Locale.ROOT, "%02d", cell.MNC)
                        : Integer.toString(cell.MNC);
                BRCellIdentityGsm.getWithException(identity)._set_mMncStr(mnc);
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean inRange(int value, int minimum, int maximum) {
        return value >= minimum && value <= maximum;
    }
}
