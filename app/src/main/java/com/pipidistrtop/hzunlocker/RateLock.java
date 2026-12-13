package com.pipidistrtop.hzunlocker;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.BadParcelableException;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class RateLock {
    public static final int DEFAULT_VOTE_CODE = 12;
    public static final int MODE_CYCLE_1TO5 = 1;
    public static final int MODE_IDLE = 0;
    public static final int MODE_WATCHDOG = 2;
    private static final int SCAN_MAX = 48;
    private static final int[] KNOWN_VOTE_CODES = new int[]{12, 11};
    private static final String[] MODELS_185 = new String[]{"OP64E1L1", "PYB110", "OnePlus 16"};
    private static final String[] MODELS_165 = new String[]{"PLK110", "CPH2747", "CPH2749", "CPH2767", "OnePlus 15"};
    private static final Set<String> NEVER_ARM;
    public static final String SERVICE_NAME = "oplusscreenmode";
    private static final String TAG = "RateLock";
    public static final String TOKEN = "com.oplus.screenmode.IOplusScreenMode";
    public static volatile int sArmedCount;
    public static final ExecutorService sExecutor;
    public static volatile long sLastCallTime;
    public static volatile int sLastHz;
    public static volatile String sLastPackage;
    public static volatile String sLastStatus;
    public static final Map<String, PackageDiag> sPackageDiags;
    public static volatile String sServiceAvailability;
    public static volatile boolean sOverlayServiceActive = false;
    public static volatile boolean sOverlayVisibleMode = false;
    public static volatile int sLastAppliedMode = -1;

    private static final Object BIND_LOCK = new Object();
    private static volatile int sBindState = 0;
    private static volatile int sVoteCode = DEFAULT_VOTE_CODE;
    private static volatile boolean sViaProxy = false;
    private static volatile boolean sProxyTried = false;
    private static volatile List<Integer> sCachedRates;

    static {
        HashSet hashSet = new HashSet();
        hashSet.add("android");
        hashSet.add("com.android.systemui");
        NEVER_ARM = Collections.unmodifiableSet(hashSet);
        sPackageDiags = new ConcurrentHashMap();
        sArmedCount = 0;
        sLastStatus = "idle";
        sLastCallTime = 0L;
        sLastPackage = "";
        sLastHz = 0;
        sServiceAvailability = "checking";
        sExecutor = Executors.newSingleThreadExecutor();
    }

    public static class PackageDiag {
        public int f1hz;
        public boolean inVendorList;
        public String packageName;
        public int rateId;
        public int resCode;
        public long timestamp = System.currentTimeMillis();

        public PackageDiag(String str, int i, int i2, int i3, boolean z) {
            this.packageName = str;
            this.rateId = i;
            this.f1hz = i2;
            this.resCode = i3;
            this.inVendorList = z;
        }
    }

    public static int hzToRateId(int hz) {
        switch (hz) {
            case 60:
                return 2;
            case 90:
                return 1;
            case 120:
                return 3;
            case 144:
                return 4;
            case 165:
                return 7;
            case 185:
                return 8;
            default:
                return 3;
        }
    }

    public static int rateIdToHz(int rateId) {
        switch (rateId) {
            case 1:
                return 90;
            case 2:
                return 60;
            case ThemeManager.THEME_AMOLED_BLACK:
                return 120;
            case 4:
                return 144;
            case 7:
                return 165;
            case 8:
                return 185;
            default:
                return 0;
        }
    }

    public static List<Integer> getSupportedRefreshRates(Context context) {
        List<Integer> cached = sCachedRates;
        if (cached != null) {
            return cached;
        }
        synchronized (RateLock.class) {
            if (sCachedRates != null) {
                return sCachedRates;
            }
            ArrayList<Integer> rates = new ArrayList<Integer>();
            boolean sawDisplay = collectDisplayRates(context, rates);
            int floor = modelFloorHz();
            if (floor > 0) {
                ensureFloor(rates, floor);
            }
            if (context != null && maxOf(rates) >= 120) {
                probeHigherRates(context, rates);
            }
            if (rates.isEmpty()) {
                addRate(rates, 60);
                addRate(rates, 90);
                addRate(rates, 120);
            }
            Collections.sort(rates);
            if (sawDisplay || floor > 0 || sBindState != 0) {
                sCachedRates = Collections.unmodifiableList(new ArrayList<Integer>(rates));
            }
            return new ArrayList<Integer>(rates);
        }
    }

    public static int getMaxSupportedRefreshRate(Context context) {
        List<Integer> rates = getSupportedRefreshRates(context);
        return rates.get(rates.size() - 1).intValue();
    }

    public static List<Integer> getSelectableRates(Context context) {
        ArrayList<Integer> rates = new ArrayList<Integer>(getSupportedRefreshRates(context));
        addRate(rates, 185);
        Collections.sort(rates);
        return rates;
    }

    public static int getAppRate(SharedPreferences sharedPreferences, Context context, String str) {
        List<Integer> supportedRefreshRates = getSupportedRefreshRates(context);
        int max = supportedRefreshRates.get(supportedRefreshRates.size() - 1).intValue();
        if (sharedPreferences == null || str == null || str.isEmpty()) {
            return max;
        }
        String key = "app_rate_" + str;
        if (!sharedPreferences.contains(key)) {
            return max;
        }
        int saved = sharedPreferences.getInt(key, max);
        if (isExplicitRate(saved)) {
            return saved;
        }
        if (supportedRefreshRates.contains(Integer.valueOf(saved))) {
            return saved;
        }
        int best = supportedRefreshRates.get(0).intValue();
        for (int i = 0; i < supportedRefreshRates.size(); i++) {
            int candidate = supportedRefreshRates.get(i).intValue();
            if (candidate <= saved) {
                best = candidate;
            }
        }
        return best;
    }

    private static boolean isExplicitRate(int hz) {
        return hz == 60 || hz == 90 || hz == 120 || hz == 144 || hz == 165 || hz == 185;
    }

    public static void recordPackageDiag(String str, int i, int i2, boolean z) {
        sPackageDiags.put(str, new PackageDiag(str, i, rateIdToHz(i), i2, z));
    }

    public static void removePackageDiag(String str) {
        sPackageDiags.remove(str);
    }

    public static List<PackageDiag> getPackageDiagList() {
        return new ArrayList<PackageDiag>(sPackageDiags.values());
    }

    public static boolean arm(Context context, String pkg, int rateId) {
        if (pkg == null || pkg.isEmpty() || (NEVER_ARM.contains(pkg) && rateId > 0)) {
            return false;
        }
        if (context != null) {
            ensureBound(context);
        }
        if (service() == null && !sViaProxy) {
            sServiceAvailability = "oplusscreenmode unavailable";
            sLastStatus = "service unavailable";
            sLastCallTime = System.currentTimeMillis();
            return false;
        }
        sServiceAvailability = "oplusscreenmode active";
        int result = voteResult(pkg, rateId);
        if (context != null) {
            SharedPreferences.Editor edit = context.getSharedPreferences("FpsPrefs", 0).edit();
            if (rateId > 0 && result == 1) {
                edit.putInt("armed_" + pkg, rateId);
            } else if (rateId == 0) {
                edit.remove("armed_" + pkg);
            }
            edit.apply();
            sArmedCount = getArmedMap(context).size();
        }
        sLastCallTime = System.currentTimeMillis();
        sLastPackage = pkg;
        sLastHz = rateIdToHz(rateId);
        if (result == 1) {
            sLastStatus = rateId == 0 ? "vote cleared" : sLastHz + " Hz (code 1, tx " + sVoteCode + ")";
        } else if (result == -1) {
            if (sLastStatus == null || !sLastStatus.startsWith("binder error")) {
                sLastStatus = "binder error";
            }
        } else {
            sLastStatus = "code: " + result;
        }
        return result == 1;
    }

    public static boolean release(Context context, String str) {
        return arm(context, str, 0);
    }

    public static Map<String, Integer> getArmedMap(Context context) {
        HashMap hashMap = new HashMap();
        for (Map.Entry<String, ?> entry : context.getSharedPreferences("FpsPrefs", 0).getAll().entrySet()) {
            String key = entry.getKey();
            if (key != null && key.startsWith("armed_")) {
                String substring = key.substring("armed_".length());
                Object value = entry.getValue();
                if (value instanceof Integer) {
                    hashMap.put(substring, (Integer) value);
                }
            }
        }
        return hashMap;
    }

    public static void releaseAll(Context context) {
        SharedPreferences sharedPreferences = context.getSharedPreferences("FpsPrefs", 0);
        HashSet<String> hashSet = new HashSet<String>();
        hashSet.addAll(getArmedMap(context).keySet());
        Map<String, ?> all = sharedPreferences.getAll();
        for (String str : all.keySet()) {
            if (str != null && str.startsWith("app_hz_")) {
                hashSet.add(str.substring("app_hz_".length()));
            }
        }
        for (String str2 : hashSet) {
            arm(context, str2, 0);
            Oiface.unregisterGame(str2);
        }
        SharedPreferences.Editor edit = sharedPreferences.edit();
        for (String str3 : all.keySet()) {
            if (str3 != null && str3.startsWith("armed_")) {
                edit.remove(str3);
            }
        }
        edit.apply();
        sPackageDiags.clear();
        sArmedCount = 0;
    }

    public static void applyState(final Context context) {
        if (context != null) {
            sExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    int i = 0;
                    try {
                        SharedPreferences sharedPreferences = context.getSharedPreferences("FpsPrefs", 0);
                        boolean master = sharedPreferences.getBoolean("fps_enabled", false)
                                && sharedPreferences.getBoolean("watchdog_mode", false);
                        boolean overlay = sharedPreferences.getBoolean("overlay_enabled", false);
                        if (master) {
                            i = MODE_WATCHDOG;
                        }
                        try {
                            context.stopService(new Intent(context, FpsOverlayService.class));
                        } catch (Throwable ignored) {
                        }
                        try {
                            FpsService.cancelRestart(context);
                            context.stopService(new Intent(context, FpsService.class));
                        } catch (Throwable ignored) {
                        }
                        if (i == MODE_IDLE) {
                            try {
                                context.stopService(new Intent(context, WatchdogService.class));
                            } catch (Throwable ignored) {
                            }
                            RateLock.releaseAll(context);
                            Oiface.unregisterAllOurGames();
                        } else {
                            Intent intent = new Intent(context, WatchdogService.class);
                            try {
                                context.startForegroundService(intent);
                            } catch (Throwable ignored) {
                            }
                        }
                        try {
                            if (master || overlay) {
                                context.startService(new Intent(context, MainUnlockerOverlayService.class));
                            } else {
                                context.stopService(new Intent(context, MainUnlockerOverlayService.class));
                            }
                        } catch (Throwable ignored) {
                        }
                        RateLock.sLastAppliedMode = i;
                        RateLock.sArmedCount = RateLock.getArmedMap(context).size();
                    } catch (Throwable th9) {
                        Log.e(RateLock.TAG, "applyState error: " + th9.getMessage());
                    }
                }
            });
        }
    }

    private static boolean collectDisplayRates(Context context, List<Integer> out) {
        if (context == null) {
            return false;
        }
        boolean saw = false;
        try {
            WindowManager windowManager = (WindowManager) context.getSystemService("window");
            Display display = windowManager != null ? windowManager.getDefaultDisplay() : null;
            if (display == null || Build.VERSION.SDK_INT < 23) {
                return false;
            }
            Display.Mode[] modes = display.getSupportedModes();
            if (modes != null) {
                for (int i = 0; i < modes.length; i++) {
                    Display.Mode mode = modes[i];
                    if (addRate(out, Math.round(mode.getRefreshRate()))) {
                        saw = true;
                    }
                    if (Build.VERSION.SDK_INT >= 31) {
                        float[] alternative = mode.getAlternativeRefreshRates();
                        if (alternative != null) {
                            for (int j = 0; j < alternative.length; j++) {
                                if (addRate(out, Math.round(alternative[j]))) {
                                    saw = true;
                                }
                            }
                        }
                    }
                }
            }
            if (collectDisplayInfoRates(display, out)) {
                saw = true;
            }
        } catch (Throwable ignored) {
        }
        return saw;
    }

    private static boolean collectDisplayInfoRates(Display display, List<Integer> out) {
        boolean saw = false;
        try {
            Method method = Display.class.getDeclaredMethod("getDisplayInfo");
            method.setAccessible(true);
            Object info = method.invoke(display);
            if (info == null) {
                return false;
            }
            Field[] fields = info.getClass().getDeclaredFields();
            for (int i = 0; i < fields.length; i++) {
                Field field = fields[i];
                field.setAccessible(true);
                Object value = field.get(info);
                if (value instanceof float[]) {
                    float[] numbers = (float[]) value;
                    for (int j = 0; j < numbers.length; j++) {
                        if (addRate(out, Math.round(numbers[j]))) {
                            saw = true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return saw;
    }

    private static int modelFloorHz() {
        String model = Build.MODEL != null ? Build.MODEL : "";
        for (int i = 0; i < MODELS_185.length; i++) {
            if (model.startsWith(MODELS_185[i])) {
                return 185;
            }
        }
        for (int i = 0; i < MODELS_165.length; i++) {
            if (model.startsWith(MODELS_165[i])) {
                return 165;
            }
        }
        return 0;
    }

    private static void ensureFloor(List<Integer> rates, int floorHz) {
        addRate(rates, 60);
        addRate(rates, 120);
        if (floorHz >= 144) {
            addRate(rates, 144);
        }
        if (floorHz >= 165) {
            addRate(rates, 165);
        }
        if (floorHz >= 185) {
            addRate(rates, 185);
        }
    }

    private static void probeHigherRates(Context context, List<Integer> rates) {
        ensureBound(context);
        if (service() == null) {
            return;
        }
        int floor = modelFloorHz();
        if (!contains(rates, 165) && floor < 185) {
            if (acceptsRate(context, 7)) {
                addRate(rates, 60);
                addRate(rates, 120);
                addRate(rates, 144);
                addRate(rates, 165);
            }
        }
        if (!contains(rates, 144) && acceptsRate(context, 4)) {
            addRate(rates, 144);
        }
        Log.i(TAG, "panel rates " + rates + " on " + Build.MODEL);
    }

    private static boolean acceptsRate(Context context, int rateId) {
        String pkg = context.getPackageName() + ".hzprobe";
        int accepted = voteResult(pkg, rateId);
        voteResult(pkg, 0);
        return accepted == 1;
    }

    private static boolean addRate(List<Integer> rates, int hz) {
        if (hz < 60 || hz > 240 || rates.contains(Integer.valueOf(hz))) {
            return false;
        }
        rates.add(Integer.valueOf(hz));
        return true;
    }

    private static boolean contains(List<Integer> rates, int hz) {
        return rates.contains(Integer.valueOf(hz));
    }

    private static int maxOf(List<Integer> rates) {
        int max = 0;
        for (int i = 0; i < rates.size(); i++) {
            int hz = rates.get(i).intValue();
            if (hz > max) {
                max = hz;
            }
        }
        return max;
    }

    private static void ensureBound(Context context) {
        if (sBindState != 0 || context == null) {
            return;
        }
        synchronized (BIND_LOCK) {
            if (sBindState != 0) {
                return;
            }
            resolve(context.getPackageName());
        }
    }

    private static void resolve(String self) {
        Integer stubCode = transactionCode("requestGameRefreshRate");
        if (stubCode != null) {
            sVoteCode = stubCode.intValue();
            sBindState = 1;
            Log.i(TAG, Build.MODEL + ": vote tx " + sVoteCode + " from stub");
            return;
        }
        if (service() == null) {
            sBindState = 2;
            sServiceAvailability = "oplusscreenmode unavailable";
            Log.w(TAG, "oplusscreenmode is not running");
            return;
        }
        String probePkg = self + ".probe";
        Boolean proxy = proxyVote(probePkg, 0);
        if (proxy != null) {
            sViaProxy = true;
            sBindState = 1;
            Log.i(TAG, Build.MODEL + ": vote via framework proxy");
            return;
        }
        for (int i = 0; i < KNOWN_VOTE_CODES.length; i++) {
            int code = KNOWN_VOTE_CODES[i];
            if (probeVote(code, probePkg)) {
                sVoteCode = code;
                sBindState = 1;
                Log.i(TAG, Build.MODEL + ": vote tx " + code + " probed");
                return;
            }
        }
        Integer scanned = scanForVote(probePkg);
        if (scanned != null) {
            sVoteCode = scanned.intValue();
            sBindState = 1;
            Log.i(TAG, Build.MODEL + ": vote tx " + sVoteCode + " scanned");
            return;
        }
        sVoteCode = DEFAULT_VOTE_CODE;
        sBindState = 1;
        Log.i(TAG, Build.MODEL + ": vote tx 12 assumed");
    }

    private static Integer transactionCode(String method) {
        try {
            Class<?> stub = Class.forName(TOKEN + "$Stub");
            Field field = stub.getDeclaredField("TRANSACTION_" + method);
            field.setAccessible(true);
            return Integer.valueOf(field.getInt(null));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static IBinder service() {
        try {
            Object binder = Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class)
                    .invoke(null, SERVICE_NAME);
            if (binder instanceof IBinder) {
                return (IBinder) binder;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean probeVote(int code, String pkg) {
        IBinder binder = service();
        if (binder == null) {
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TOKEN);
            data.writeString(pkg);
            data.writeInt(0);
            binder.transact(code, data, reply, 0);
            reply.readException();
            return reply.readInt() == 1;
        } catch (Throwable ignored) {
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static Integer scanForVote(String pkg) {
        for (int code = 1; code <= SCAN_MAX; code++) {
            if (code == 12 || code == 11) {
                continue;
            }
            if (!probeVote(code, "") && probeVote(code, pkg)) {
                return Integer.valueOf(code);
            }
        }
        return null;
    }

    private static int voteResult(String pkg, int rateId) {
        if (sViaProxy) {
            Boolean proxy = proxyVote(pkg, rateId);
            if (proxy == null) {
                return -1;
            }
            return proxy.booleanValue() ? 1 : 0;
        }
        IBinder binder = service();
        if (binder == null) {
            return -1;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(TOKEN);
            data.writeString(pkg);
            data.writeInt(rateId);
            binder.transact(sVoteCode, data, reply, 0);
            reply.readException();
            return reply.readInt();
        } catch (Throwable th) {
            Log.w(TAG, "vote tx " + sVoteCode + " failed: " + th.getMessage());
            if (isShapeError(th) && !sProxyTried) {
                sProxyTried = true;
                Boolean proxy = proxyVote(pkg, rateId);
                if (proxy != null) {
                    sViaProxy = true;
                    Log.i(TAG, "switched to framework proxy");
                    return proxy.booleanValue() ? 1 : 0;
                }
            }
            sLastStatus = "binder error: " + th.getMessage();
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static boolean isShapeError(Throwable th) {
        Throwable current = th;
        while (current != null) {
            if (current instanceof BadParcelableException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && (message.contains("not fully consumed")
                    || message.contains("Unmarshalling unknown type"))) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static Boolean proxyVote(String pkg, int rateId) {
        IBinder binder = service();
        if (binder == null) {
            return null;
        }
        Object proxy = asInterface(binder);
        if (proxy == null) {
            return null;
        }
        Method match = null;
        try {
            Method[] methods = proxy.getClass().getMethods();
            for (int i = 0; i < methods.length; i++) {
                Method method = methods[i];
                if (!"requestGameRefreshRate".equals(method.getName())) {
                    continue;
                }
                Class<?>[] params = method.getParameterTypes();
                if (params.length == 2 && params[0] == String.class
                        && (params[1] == Integer.TYPE || params[1] == Integer.class)) {
                    match = method;
                    break;
                }
            }
        } catch (Throwable ignored) {
            return null;
        }
        if (match == null) {
            return null;
        }
        try {
            Object result = match.invoke(proxy, pkg, Integer.valueOf(rateId));
            if (result instanceof Boolean) {
                return (Boolean) result;
            }
            if (result instanceof Integer) {
                return Boolean.valueOf(((Integer) result).intValue() == 1);
            }
            if (result == null) {
                return Boolean.TRUE;
            }
            return Boolean.FALSE;
        } catch (Throwable th) {
            Log.w(TAG, "proxy vote failed: " + th.getMessage());
            return null;
        }
    }

    private static Object asInterface(IBinder binder) {
        try {
            Class<?> stub = Class.forName(TOKEN + "$Stub");
            Method method = stub.getMethod("asInterface", IBinder.class);
            return method.invoke(null, binder);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
