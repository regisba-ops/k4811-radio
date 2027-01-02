package com.lelong.k4811.radio;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;

/**
 * Native Hardware Radio Bridge for FYT / SYU Android Head Units
 * (UIS7862, UIS8581, SC9863, Teyes, Mekede, Joying, Navifly, etc.).
 *
 * Binds directly to system service `com.syu.ms` (`com.syu.ms.toolkit` / `app.ToolkitService`)
 * using standard public SYU AIDL IPC (`IRemoteToolkit` -> `IRemoteModule` -> `IModuleCallback`)
 * without requiring root!
 */
public class FytRadioBridge implements ServiceConnection {
    public static final String PKG = "com.syu.ms";
    private static final String D_TOOLKIT = "com.syu.ipc.IRemoteToolkit";
    private static final String D_MODULE = "com.syu.ipc.IRemoteModule";
    private static final String D_CALLBACK = "com.syu.ipc.IModuleCallback";

    // SYU Module IDs
    private static final int M_MAIN = 0;
    private static final int M_RADIO = 1;

    // FinalMain audio source IDs
    public static final int APP_ID_RADIO = 1;
    public static final int APP_ID_BTAV = 3;
    public static final int APP_ID_THIRD_PLAYER = 10;

    // FinalRadio command codes (C_*)
    private static final int C_NEXT_CHANNEL = 0;
    private static final int C_PREV_CHANNEL = 1;
    private static final int C_FREQ_UP = 3;
    private static final int C_FREQ_DOWN = 4;
    private static final int C_SEEK_UP = 5;
    private static final int C_SEEK_DOWN = 6;
    private static final int C_SCAN = 9;
    private static final int C_BAND = 11;
    private static final int C_FREQ = 13;
    private static final int C_RDS_ENABLE = 16;
    private static final int C_STEREO = 17;
    private static final int C_LOC = 18;
    private static final int C_SEARCH = 22;

    private static final int BAND_SWITCH_ALL = -1;
    private static final int BAND_SWITCH_AM = -2;
    private static final int BAND_SWITCH_FM = -3;
    private static final int FREQ_DIRECT = 1;

    // FinalRadio update codes (U_*)
    private static final int U_BAND = 0;
    private static final int U_FREQ = 1;
    private static final int U_RDS_TEXT = 13;
    private static final int U_STEREO = 21;
    private static final int U_SEARCH_STATE = 22;
    private static final int U_LOC = 23;
    private static final int U_PS_TEXT = 26;

    private static final int[] RADIO_CODES = new int[]{
            U_BAND, U_FREQ, U_RDS_TEXT, U_STEREO, U_SEARCH_STATE, U_LOC, U_PS_TEXT
    };

    public interface Listener {
        void onFytConnected(boolean connected);
        void onFytFrequency(boolean isAm, int freqRaw, String psName);
        void onFytRdsText(String rtText);
        void onFytStereoLoc(boolean stereo, boolean loc);
        void onFytScanState(int state);
    }

    private final Context ctx;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private IBinder toolkit;
    private IBinder modMain;
    private IBinder modRadio;
    private boolean bound = false;
    private boolean closed = false;

    private volatile boolean isAm = false;
    private volatile int curFreqRaw = 9850;
    private volatile String curPs = "";
    private volatile boolean curStereo = false;
    private volatile boolean curLoc = false;

    public FytRadioBridge(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    public static boolean isFytPlatform(Context ctx) {
        try {
            ctx.getPackageManager().getPackageInfo(PKG, 0);
            return true;
        } catch (Throwable ignored) {}
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            String p1 = (String) sp.getMethod("get", String.class, String.class).invoke(null, "ro.fyt.platform", "");
            if (p1 != null && !p1.trim().isEmpty()) return true;
            String p2 = (String) sp.getMethod("get", String.class, String.class).invoke(null, "sys.fyt.platform", "");
            if (p2 != null && !p2.trim().isEmpty()) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    public boolean isConnected() {
        return modRadio != null;
    }

    public void start() {
        closed = false;
        boolean ok = false;
        try {
            Intent i = new Intent("com.syu.ms.toolkit");
            i.setPackage(PKG);
            ok = ctx.bindService(i, this, Context.BIND_AUTO_CREATE);
        } catch (Throwable ignored) {}
        if (!ok) {
            try { ctx.unbindService(this); } catch (Throwable ignored) {}
            try {
                Intent e = new Intent();
                e.setComponent(new ComponentName(PKG, "app.ToolkitService"));
                ok = ctx.bindService(e, this, Context.BIND_AUTO_CREATE);
            } catch (Throwable ignored) {}
        }
        bound = ok;
    }

    public void stop() {
        closed = true;
        main.removeCallbacksAndMessages(null);
        IBinder mr;
        synchronized (this) {
            mr = modRadio;
            modRadio = null;
            modMain = null;
            toolkit = null;
        }
        if (mr != null) {
            for (int c : RADIO_CODES) unregister(mr, cbRadio, c);
        }
        if (bound) {
            try { ctx.unbindService(this); } catch (Throwable ignored) {}
            bound = false;
        }
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder service) {
        IBinder mm = getModule(service, M_MAIN);
        IBinder mr = getModule(service, M_RADIO);
        synchronized (this) {
            toolkit = service;
            modMain = mm;
            modRadio = mr;
        }
        if (mr != null) {
            for (int c : RADIO_CODES) register(mr, cbRadio, c);
            // Enable RDS automatically on FYT tuner
            sendCmd(mr, C_RDS_ENABLE, new int[]{1});
        }
        activateRadioSource();
        main.post(new Runnable() {
            @Override public void run() {
                if (!closed && listener != null) listener.onFytConnected(modRadio != null);
            }
        });
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        synchronized (this) {
            toolkit = null;
            modMain = null;
            modRadio = null;
        }
        main.post(new Runnable() {
            @Override public void run() {
                if (!closed && listener != null) listener.onFytConnected(false);
            }
        });
    }

    // --- Hardware Controls ---

    public void activateRadioSource() {
        IBinder mm = modMain;
        if (mm != null) sendCmd(mm, 0, new int[]{APP_ID_RADIO});
    }

    public void activateAndroidAudioSource() {
        IBinder mm = modMain;
        if (mm != null) sendCmd(mm, 0, new int[]{APP_ID_THIRD_PLAYER});
    }

    public void setFrequency(int freqRaw, boolean am) {
        IBinder mr = modRadio;
        if (mr == null) return;
        activateRadioSource();
        if (am != this.isAm) {
            sendCmd(mr, C_BAND, new int[]{am ? BAND_SWITCH_AM : BAND_SWITCH_FM});
            this.isAm = am;
        }
        // FYT expects FM frequency in 10kHz units (e.g. 9850 for 98.5 MHz), AM in kHz (e.g. 1000)
        sendCmd(mr, C_FREQ, new int[]{FREQ_DIRECT, freqRaw});
    }

    public void stepFrequency(boolean up) {
        IBinder mr = modRadio;
        if (mr != null) {
            activateRadioSource();
            sendCmd(mr, up ? C_FREQ_UP : C_FREQ_DOWN, null);
        }
    }

    public void seek(boolean up) {
        IBinder mr = modRadio;
        if (mr != null) {
            activateRadioSource();
            sendCmd(mr, up ? C_SEEK_UP : C_SEEK_DOWN, null);
        }
    }

    public void changeBand() {
        IBinder mr = modRadio;
        if (mr != null) {
            activateRadioSource();
            sendCmd(mr, C_BAND, new int[]{BAND_SWITCH_ALL});
        }
    }

    public void startAutoSearch() {
        IBinder mr = modRadio;
        if (mr != null) {
            activateRadioSource();
            sendCmd(mr, C_SEARCH, null);
        }
    }

    public void setLoc(boolean on) {
        IBinder mr = modRadio;
        if (mr != null) sendCmd(mr, C_LOC, new int[]{on ? 1 : 0});
    }

    public void setStereo(boolean on) {
        IBinder mr = modRadio;
        if (mr != null) sendCmd(mr, C_STEREO, new int[]{on ? 1 : 0});
    }

    // --- Manual AIDL Binder Transactions ---

    private static IBinder getModule(IBinder tk, int moduleId) {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(D_TOOLKIT);
            d.writeInt(moduleId);
            tk.transact(1, d, r, 0);
            r.readException();
            return r.readStrongBinder();
        } catch (Throwable ignored) {
            return null;
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    private static void sendCmd(IBinder mod, int cmdCode, int[] ints) {
        Parcel d = Parcel.obtain();
        try {
            d.writeInterfaceToken(D_MODULE);
            d.writeInt(cmdCode);
            d.writeIntArray(ints);
            d.writeFloatArray(null);
            d.writeStringArray(null);
            mod.transact(1, d, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable ignored) {
        } finally {
            d.recycle();
        }
    }

    private static void register(IBinder mod, IBinder cb, int code) {
        Parcel d = Parcel.obtain();
        try {
            d.writeInterfaceToken(D_MODULE);
            d.writeStrongBinder(cb);
            d.writeInt(code);
            d.writeInt(1); // 1 = immediately send current value
            mod.transact(3, d, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable ignored) {
        } finally {
            d.recycle();
        }
    }

    private static void unregister(IBinder mod, IBinder cb, int code) {
        Parcel d = Parcel.obtain();
        try {
            d.writeInterfaceToken(D_MODULE);
            d.writeStrongBinder(cb);
            d.writeInt(code);
            mod.transact(4, d, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable ignored) {
        } finally {
            d.recycle();
        }
    }

    private final Binder cbRadio = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                if (reply != null) reply.writeString(D_CALLBACK);
                return true;
            }
            if (code == 1) {
                try {
                    data.enforceInterface(D_CALLBACK);
                    int uCode = data.readInt();
                    int[] ints = data.createIntArray();
                    data.createFloatArray();
                    String[] strs = data.createStringArray();
                    handleUpdate(uCode, ints, strs);
                } catch (Throwable ignored) {}
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    };

    private void handleUpdate(int uCode, int[] ints, String[] strs) {
        int v = (ints != null && ints.length > 0) ? ints[0] : Integer.MIN_VALUE;
        String s = (strs != null && strs.length > 0 && strs[0] != null) ? strs[0].trim() : "";

        if (uCode == U_BAND && v != Integer.MIN_VALUE) {
            isAm = (v < 65536);
            notifyFreq();
        } else if (uCode == U_FREQ && v > 0) {
            // Normalize FYT frequency: FM is typically 8750..10800 (10kHz) or 87500..108000 (1kHz)
            int norm = v;
            if (!isAm && norm > 20000) norm = norm / 10;
            curFreqRaw = norm;
            notifyFreq();
        } else if (uCode == U_PS_TEXT) {
            curPs = s;
            notifyFreq();
        } else if (uCode == U_RDS_TEXT) {
            final String rt = s;
            main.post(new Runnable() {
                @Override public void run() {
                    if (!closed && listener != null) listener.onFytRdsText(rt);
                }
            });
        } else if (uCode == U_STEREO && v != Integer.MIN_VALUE) {
            curStereo = (v != 0);
            notifyStereoLoc();
        } else if (uCode == U_LOC && v != Integer.MIN_VALUE) {
            curLoc = (v != 0);
            notifyStereoLoc();
        } else if (uCode == U_SEARCH_STATE && v != Integer.MIN_VALUE) {
            final int st = v;
            main.post(new Runnable() {
                @Override public void run() {
                    if (!closed && listener != null) listener.onFytScanState(st);
                }
            });
        }
    }

    private void notifyFreq() {
        final boolean am = isAm;
        final int fr = curFreqRaw;
        final String ps = curPs;
        main.post(new Runnable() {
            @Override public void run() {
                if (!closed && listener != null) listener.onFytFrequency(am, fr, ps);
            }
        });
    }

    private void notifyStereoLoc() {
        final boolean st = curStereo;
        final boolean lc = curLoc;
        main.post(new Runnable() {
            @Override public void run() {
                if (!closed && listener != null) listener.onFytStereoLoc(st, lc);
            }
        });
    }
}
