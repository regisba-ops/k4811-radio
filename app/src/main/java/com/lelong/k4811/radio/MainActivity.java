package com.lelong.k4811.radio;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.nwd.radio.service.RadioCallback;
import com.nwd.radio.service.RadioFeature;
import com.nwd.radio.service.data.Frequency;
import com.nwd.radio.service.data.RadioPoint;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int GRID_COLS = 6;
    private static final int REQ_PICK_GALLERY_IMAGE = 202;
    private static final String[] BAND_NAMES = new String[]{"FM1", "FM2", "FM3", "AM1", "AM2"};

    private String pendingGalleryKey = "";
    private String pendingGalleryFreq = "";
    private String pendingGalleryName = "";

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newFixedThreadPool(3);

    private LogoManager logoManager;
    private PresetStore presetStore;
    private UpdateManager updateManager;
    private WebRadioManager webRadioManager;
    private RadioFeature radioFeature;
    private FytRadioBridge fytBridge;
    private boolean isBound = false;

    // Mode toggle: false = FM/AM Hardware, true = Online Web Radio Brasil
    private boolean isOnlineMode = false;
    private MediaPlayer webPlayer;
    private boolean isWebPlaying = false;
    private boolean isWebBuffering = false;
    private String activeWebCategory = "top";
    private List<WebRadioManager.WebStation> webStations = new ArrayList<>();
    private WebRadioManager.WebStation currentWebStation = null;
    private int currentWebIndex = -1;

    // Radio state
    private byte currentBand = 0; // 0=FM1,1=FM2,2=FM3,3=AM1,4=AM2
    private int currentFreqRaw = 10670;
    private int fmScale = 100;
    private int fmMinRaw = 8750, fmMaxRaw = 10800, fmStepRaw = 10;
    private int amMinRaw = 530, amMaxRaw = 1710, amStepRaw = 10;
    private String currentRdsPs = "";
    private String currentRdsRt = "";
    private boolean isStereoOn = true;
    private boolean hasStereoSignal = false;
    private boolean isLocOn = false;
    private boolean isRadioMuted = false;
    private String lastAutoFetchKey = "";

    // Dynamic station list (unlimited stations with custom user order + pagination!)
    private List<String> stationList = new ArrayList<>();
    private final List<LinearLayout> stationCards = new ArrayList<>();
    private int currentPage = 0;
    private int currentPageStartIdx = 0;
    private String lastHighlightedStationDisp = "";
    private boolean isReorderMode = false;
    private boolean scanMergeKeepOrder = false;
    private Toast activeStationToast;

    // Full Auto-Scan state
    private boolean isFullScanning = false;
    private boolean scanBandIsAm = false;
    private boolean sawScanActiveState = false;
    private final Set<String> scannedStations = new LinkedHashSet<>();
    private Runnable scanFinishTimeoutRunnable;
    private Runnable scanIdleFinishRunnable;

    // UI elements
    private TextView tvBandBadge, tvStatusBadge, tvCityBtn, tvAutoLogoBtn, btnBatchLogos, btnScanAll, btnClearStations, btnHomeFavs;
    private TextView btnModeFm, btnModeWeb;
    private LinearLayout fmHeroContainer, webHeroContainer, webCatRow, paginationBar;
    private Button btnPagePrev, btnPageNext, btnPageSizeCycle, btnReorderMode, btnOrderManager, btnViewModeToggle, btnDirectKeypad;
    private TextView tvPageInfo;
    private ImageView ivWebLogo;
    private TextView tvWebLogoPlaceholder, tvWebName, tvWebSub, tvWebStatus;
    private Button btnWebPlayPause, btnWebFav;
    private TextView tvFreqValue, tvFreqUnit, tvStationName, tvRdsText, tvLogoHint, tvListHeader;
    private ImageView ivStationLogo;
    private TextView tvLogoPlaceholder;
    private Button btnLoc, btnSt;
    private LinearLayout stationGridContainer;

    private final RadioCallback.Stub radioCallback = new RadioCallback.Stub() {
        @Override public void notifyState(byte state) { }

        @Override
        public void notifyCurrentFrequency(final byte band, final int freq, final String psName, final int index) {
            uiHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (isFullScanning) {
                        if (freq > 0) {
                            currentBand = band;
                            currentFreqRaw = freq;
                            tvFreqValue.setText(formatFreq(isAmBand(band), freq));
                            tvLogoHint.setText("Escaneando... " + formatFreq(isAmBand(band), freq)
                                    + " (" + scannedStations.size() + " rádios encontradas)");
                        }
                        return;
                    }
                    applyFrequencyUpdate(band, freq, psName);
                }
            });
        }

        @Override
        public void notifyNearOn(final boolean on) {
            uiHandler.post(new Runnable() {
                @Override public void run() { isLocOn = on; updateToggleButtons(); }
            });
        }

        @Override
        public void notifyStereo(final boolean hasStereo) {
            uiHandler.post(new Runnable() {
                @Override public void run() { hasStereoSignal = hasStereo; updateStatusBadge(); }
            });
        }

        @Override
        public void notifyStereoOn(final boolean on) {
            uiHandler.post(new Runnable() {
                @Override public void run() { isStereoOn = on; updateToggleButtons(); }
            });
        }

        @Override public void notifyRDSStateChange() { }
        @Override public void notifyCurrentPTYType(byte pty) { }

        @Override
        public void notifyPrefabFrequency(final Frequency[] freqs) {
            uiHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (isFullScanning && freqs != null) {
                        collectScannedFrequencies(freqs);
                    }
                }
            });
        }

        @Override public void notifyPrefabPTYType(byte pty) { }

        @Override
        public void notifyRadioPoint(final RadioPoint[] points) {
            uiHandler.post(new Runnable() {
                @Override public void run() { applyRadioPoints(points); }
            });
        }

        @Override public void notifyCurrentIsTA(boolean isTa) { }
        @Override public void notifyRdsShowState(boolean show) { }

        @Override
        public void notifyRtMessage(final String rt) {
            uiHandler.post(new Runnable() {
                @Override
                public void run() {
                    currentRdsRt = rt == null ? "" : rt.trim();
                    updateRdsDisplay();
                }
            });
        }

        @Override
        public void notifyRadioScanState(final int state) {
            uiHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (isFullScanning) {
                        if (state != 0) {
                            sawScanActiveState = true;
                            tvLogoHint.setText("Escaneando emissoras... (" + scannedStations.size() + " encontradas)");
                        } else if (sawScanActiveState) {
                            // Hardware reported scan complete! Wait 1.2s for final prefab array then finish
                            scheduleIdleScanFinish(1200);
                        }
                    }
                }
            });
        }
    };

    private final ServiceConnection serviceConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            radioFeature = RadioFeature.Stub.asInterface(service);
            isBound = true;
            try {
                activateRadioAudioSource();
                radioFeature.registCallback(radioCallback);
                radioFeature.setRadioBackServiceOn(true);
                applyRadioPoints(radioFeature.getRadioPoint());
                Frequency cur = radioFeature.getCurrentFrequency();
                if (cur != null && cur.getFrequency() > 0) {
                    applyFrequencyUpdate(cur.getBandType(), cur.getFrequency(), cur.getPSName());
                }
                isLocOn = radioFeature.isNearOn();
                isStereoOn = radioFeature.isStreroOn();
                hasStereoSignal = radioFeature.isHasStrero();
                String rt = radioFeature.getRtMessage();
                if (!TextUtils.isEmpty(rt)) {
                    currentRdsRt = rt.trim();
                }
                updateRdsDisplay();
                scheduleRdsRefreshPoll();
            } catch (Exception e) {
                tvLogoHint.setText("Erro ao ler RadioService: " + e.getMessage());
            }
            updateStatusBadge();
            updateToggleButtons();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            radioFeature = null;
            isBound = false;
            updateStatusBadge();
        }
    };

    private final BroadcastReceiver nwdBroadcastReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String act = intent.getAction();
            if ("com.nwd.action.ACTION_SEND_SCAN_RADIO_FREQUENCE".equals(act) && isFullScanning) {
                try {
                    Frequency f = intent.getParcelableExtra("extra_radio_frequence");
                    if (f != null && f.getFrequency() > 0) {
                        addScannedStation(isAmBand(f.getBandType()), f.getFrequency(), f.getPSName());
                    }
                } catch (Exception ignored) {
                }
            } else if ("com.nwd.action.ACTION_SEND_RADIO_FREQUENCE".equals(act)
                    || "com.nwd.action.ACTION_SEND_RADIO_FREQUENCE_NEW".equals(act)) {
                if (!isFullScanning) {
                    int freq = intent.getIntExtra("extra_radio_frequence", 0);
                    if (freq > 0) {
                        applyFrequencyUpdate(currentBand, freq, currentRdsPs);
                    }
                }
            } else if ("com.regiscar.radio.ACTION_NEXT".equals(act)) {
                stepSavedStation(true);
            } else if ("com.regiscar.radio.ACTION_PREV".equals(act)) {
                stepSavedStation(false);
            } else if ("com.regiscar.radio.ACTION_TOGGLE_MUTE".equals(act)) {
                toggleRadioMute();
            } else if ("com.regiscar.radio.ACTION_SET_MUTE".equals(act)) {
                boolean wantMute = intent.getBooleanExtra("extra_mute", false);
                setRadioExplicitMute(wantMute);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScreenOrientationHelper.applyToActivity(this);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        logoManager = new LogoManager(this);
        presetStore = new PresetStore(this);
        updateManager = new UpdateManager(this);
        webRadioManager = new WebRadioManager(this);

        buildUi();
        requestStoragePermissionIfNeeded();
        loadStationsForCurrentBand();
        refreshCurrentStationUi(false);

        bg.execute(new Runnable() {
            @Override
            public void run() {
                logoManager.detectLocationIfEmpty();
                uiHandler.post(new Runnable() {
                    @Override public void run() { updateCityBadge(); }
                });
            }
        });

        activateRadioAudioSource();
        bindNwdRadioService();
        registerNwdBroadcasts();

        if (getIntent() != null && getIntent().getBooleanExtra("extra_open_home_favs", false)) {
            uiHandler.postDelayed(new Runnable() {
                @Override public void run() { openHomeFavoritesDialog(); }
            }, 350);
        }
        handleVoiceTuneIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra("extra_open_home_favs", false)) {
            if (isOnlineMode) switchRadioMode(false);
            uiHandler.postDelayed(new Runnable() {
                @Override public void run() { openHomeFavoritesDialog(); }
            }, 200);
        }
        handleVoiceTuneIntent(intent);
    }

    private void handleVoiceTuneIntent(Intent intent) {
        if (intent == null) return;
        final String query = intent.getStringExtra("extra_voice_tune_query");
        if (TextUtils.isEmpty(query)) return;
        if (isOnlineMode) switchRadioMode(false);
        uiHandler.postDelayed(new Runnable() {
            @Override public void run() {
                tuneByVoiceQuery(query);
            }
        }, 450);
    }

    private void tuneByVoiceQuery(String rawQuery) {
        if (TextUtils.isEmpty(rawQuery)) return;
        String q = rawQuery.trim().toLowerCase(new Locale("pt", "BR"));
        // 1. Direct numeric frequency (e.g. "106.7", "99,5", "102.1")
        String numCandidate = q.replace(',', '.').replaceAll("[^0-9.]", "");
        if (!numCandidate.isEmpty()) {
            try {
                double mhz = Double.parseDouble(numCandidate);
                if (mhz >= 87.5 && mhz <= 108.1) {
                    String disp = String.format(Locale.US, "%.1f", mhz);
                    tuneToDisplayFreq(disp);
                    Toast.makeText(this, "🎤 Rádio sintonizada: " + disp + " FM", Toast.LENGTH_LONG).show();
                    return;
                }
            } catch (Exception ignored) {}
        }
        // 2. Match saved stations (and Home Favorites) by saved station name or frequency
        boolean am = isAmBand(currentBand);
        try {
            List<PresetStore.HomeFavStation> favs = presetStore.loadHomeFavorites();
            for (PresetStore.HomeFavStation hf : favs) {
                if (hf == null) continue;
                String hay = ((hf.name == null ? "" : hf.name) + " " + hf.freq).toLowerCase(new Locale("pt", "BR"));
                if (hay.contains(q)) {
                    tuneToDisplayFreq(hf.freq);
                    Toast.makeText(this, "🎤 Sintonizando " + (!TextUtils.isEmpty(hf.name) ? hf.name : hf.freq) + " (" + hf.freq + ")", Toast.LENGTH_LONG).show();
                    return;
                }
            }
        } catch (Exception ignored) {}
        if (stationList != null) {
            for (int i = 0; i < stationList.size(); i++) {
                String disp = stationList.get(i);
                String name = logoManager.getSavedStationName(LogoManager.makeKey(am, disp));
                String hay = ((name == null ? "" : name) + " " + disp).toLowerCase(new Locale("pt", "BR"));
                if (hay.contains(q)) {
                    tuneToDisplayFreq(disp);
                    Toast.makeText(this, "🎤 Sintonizando " + (!TextUtils.isEmpty(name) ? name : disp) + " (" + disp + ")", Toast.LENGTH_LONG).show();
                    return;
                }
            }
        }
        Toast.makeText(this, "Rádio \"" + rawQuery + "\" não encontrada nas salvas. Sintonize ou escaneie FM.", Toast.LENGTH_LONG).show();
    }

    private void setRadioExplicitMute(boolean mute) {
        isRadioMuted = mute;
        if (isOnlineMode) {
            if (mute && isWebPlaying) toggleWebPlayPause();
            return;
        }
        try {
            Intent m = new Intent("com.nwd.action.ACTION_SET_MUTE");
            m.putExtra("extra_mute", mute);
            sendBroadcast(m);
        } catch (Exception ignored) {}
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        buildUi();
        loadStationsForCurrentBand();
        refreshCurrentStationUi(false);
        updateCityBadge();
        updateAutoLogoBadge();
        updateHomeFavsBadge();
    }

    @Override
    protected void onResume() {
        super.onResume();
        ScreenOrientationHelper.applyToActivity(this);
        if (isOnlineMode) {
            activateArmMediaAudioSource();
        } else {
            activateRadioAudioSource();
            if (radioFeature != null) {
                try { radioFeature.setRadioBackServiceOn(true); } catch (Exception ignored) {}
            }
        }
        requestRadioAudioFocus();
    }

    private void activateArmMediaAudioSource() {
        try {
            if (fytBridge != null && fytBridge.isConnected()) {
                fytBridge.activateAndroidAudioSource();
            }
            Intent src = new Intent("com.nwd.action.ACTION_REQUEST_CHANGE_SOURCE");
            src.putExtra("extra_source_id", (byte) 0);
            sendBroadcast(src);
            Intent unmute = new Intent("com.nwd.action.ACTION_SET_MUTE");
            unmute.putExtra("extra_mute", false);
            sendBroadcast(unmute);
            if (radioFeature != null) {
                radioFeature.setRadioBackServiceOn(false);
            }
        } catch (Exception ignored) {}
    }

    private void activateRadioAudioSource() {
        try {
            if (fytBridge != null && fytBridge.isConnected()) {
                fytBridge.activateRadioSource();
            }
            // Switch K4811 NWD MCU hardware audio mux from ARM (Spotify/YouTube) back to FM/AM Radio (source_id = 4)
            Intent src = new Intent("com.nwd.action.ACTION_REQUEST_CHANGE_SOURCE");
            src.putExtra("extra_source_id", (byte) 4);
            sendBroadcast(src);
            Intent unmute = new Intent("com.nwd.action.ACTION_SET_MUTE");
            unmute.putExtra("extra_mute", false);
            sendBroadcast(unmute);
            if (radioFeature != null) {
                radioFeature.setRadioBackServiceOn(true);
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onDestroy() {
        cancelScanTimers();
        stopWebPlayer();
        if (fytBridge != null) {
            try { fytBridge.stop(); } catch (Exception ignored) {}
            fytBridge = null;
        }
        try { unregisterReceiver(nwdBroadcastReceiver); } catch (Exception ignored) {}
        if (isBound) {
            try { if (radioFeature != null) radioFeature.unRegistCallback(radioCallback); } catch (Exception ignored) {}
            try { unbindService(serviceConn); } catch (Exception ignored) {}
            isBound = false;
        }
        bg.shutdownNow();
        super.onDestroy();
    }

    private void requestStoragePermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 23) {
            List<String> req = new ArrayList<>();
            if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                req.add(Manifest.permission.READ_EXTERNAL_STORAGE);
                req.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            }
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                req.add(Manifest.permission.ACCESS_FINE_LOCATION);
                req.add(Manifest.permission.ACCESS_COARSE_LOCATION);
            }
            if (!req.isEmpty()) {
                requestPermissions(req.toArray(new String[0]), 101);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        loadStationsForCurrentBand();
        refreshCurrentStationUi(false);
        bg.execute(new Runnable() {
            @Override public void run() {
                logoManager.detectLocationIfEmpty();
                uiHandler.post(new Runnable() {
                    @Override public void run() { updateCityBadge(); }
                });
            }
        });
    }

    private void requestRadioAudioFocus() {
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Exception ignored) {}
    }

    private void bindNwdRadioService() {
        if (FytRadioBridge.isFytPlatform(this)) {
            fytBridge = new FytRadioBridge(this, new FytRadioBridge.Listener() {
                @Override public void onFytConnected(boolean connected) {
                    updateStatusBadge();
                    updateToggleButtons();
                    if (connected) {
                        tvLogoHint.setText("Central FYT/SYU conectada! Rádio FM/AM nativo pronto.");
                    }
                }
                @Override public void onFytFrequency(boolean isAm, int freqRaw, String psName) {
                    byte b = isAm ? (byte) 3 : (byte) 0;
                    applyFrequencyUpdate(b, freqRaw, psName);
                }
                @Override public void onFytRdsText(String rtText) {
                    currentRdsRt = rtText == null ? "" : rtText.trim();
                    updateRdsDisplay();
                }
                @Override public void onFytStereoLoc(boolean stereo, boolean loc) {
                    hasStereoSignal = stereo;
                    isLocOn = loc;
                    updateStatusBadge();
                    updateRdsDisplay();
                }
                @Override public void onFytScanState(int state) {
                    if (isFullScanning) {
                        if (state != 0) {
                            sawScanActiveState = true;
                            tvLogoHint.setText("Escaneando emissoras FYT... (" + scannedStations.size() + " encontradas)");
                        } else if (sawScanActiveState) {
                            scheduleIdleScanFinish(1500);
                        }
                    }
                }
            });
            fytBridge.start();
            return;
        }
        try {
            Intent intent = new Intent("com.nwd.radio.service.ACTION_RADIO_SERVICE");
            intent.setComponent(new ComponentName("com.nwd.radio.service", "com.nwd.radio.service.RadioService"));
            boolean ok = bindService(intent, serviceConn, Context.BIND_AUTO_CREATE);
            if (!ok) {
                Intent fallback = new Intent("com.nwd.radio.service.ACTION_RADIO_SERVICE");
                fallback.setPackage("com.nwd.radio.service");
                bindService(fallback, serviceConn, Context.BIND_AUTO_CREATE);
            }
        } catch (Exception e) {
            tvStatusBadge.setText("Sem RadioService");
        }
    }

    private void registerNwdBroadcasts() {
        IntentFilter f = new IntentFilter();
        f.addAction("com.nwd.action.ACTION_SEND_RADIO_FREQUENCE");
        f.addAction("com.nwd.action.ACTION_SEND_RADIO_FREQUENCE_NEW");
        f.addAction("com.nwd.action.ACTION_SEND_SCAN_RADIO_FREQUENCE");
        f.addAction("com.regiscar.radio.ACTION_NEXT");
        f.addAction("com.regiscar.radio.ACTION_PREV");
        f.addAction("com.regiscar.radio.ACTION_TOGGLE_MUTE");
        f.addAction("com.regiscar.radio.ACTION_SET_MUTE");
        registerReceiver(nwdBroadcastReceiver, f);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_MEDIA_NEXT
                || keyCode == KeyEvent.KEYCODE_CHANNEL_UP
                || keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) {
            stepSavedStation(true);
            return true;
        } else if (keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS
                || keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN
                || keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) {
            stepSavedStation(false);
            return true;
        } else if (keyCode == KeyEvent.KEYCODE_VOLUME_MUTE
                || keyCode == KeyEvent.KEYCODE_MUTE
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY
                || keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE) {
            toggleRadioMute();
            return true;
        } else if (keyCode == KeyEvent.KEYCODE_HEADSETHOOK || keyCode == KeyEvent.KEYCODE_MENU) {
            if (!isOnlineMode) {
                doChangeBand();
                Toast.makeText(this, "Volante: Banda " + getBandName(currentBand), Toast.LENGTH_SHORT).show();
            } else {
                stepWebStation(1);
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private void stepSavedStation(boolean forward) {
        if (isOnlineMode) {
            stepWebStation(forward ? 1 : -1);
            Toast.makeText(this, forward ? "Volante: Próxima Web Rádio ⏭" : "Volante: Web Rádio Anterior ⏮", Toast.LENGTH_SHORT).show();
            return;
        }
        if (stationList == null || stationList.isEmpty()) {
            stepFrequency(forward ? 1 : -1);
            return;
        }
        boolean am = isAmBand(currentBand);
        String curDisp = formatFreq(am, currentFreqRaw);
        int curIdx = -1;
        for (int i = 0; i < stationList.size(); i++) {
            if (curDisp.equals(stationList.get(i))) { curIdx = i; break; }
        }
        int nextIdx;
        if (curIdx < 0) {
            nextIdx = forward ? 0 : (stationList.size() - 1);
        } else {
            nextIdx = (curIdx + (forward ? 1 : -1) + stationList.size()) % stationList.size();
        }
        String target = stationList.get(nextIdx);
        tuneToDisplayFreq(target);
        showStationInfoToast(am, target, nextIdx);
    }

    private void toggleRadioMute() {
        if (isOnlineMode) {
            toggleWebPlayPause();
            return;
        }
        isRadioMuted = !isRadioMuted;
        try {
            Intent m = new Intent("com.nwd.action.ACTION_SET_MUTE");
            m.putExtra("extra_mute", isRadioMuted);
            sendBroadcast(m);
        } catch (Exception ignored) {}
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                if (Build.VERSION.SDK_INT >= 23) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                            isRadioMuted ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE, 0);
                } else {
                    am.setStreamMute(AudioManager.STREAM_MUSIC, isRadioMuted);
                }
            }
        } catch (Exception ignored) {}
        Toast.makeText(this, isRadioMuted ? "Volante: Rádio Silenciado 🔇" : "Volante: Som do Rádio Ativo 🔊", Toast.LENGTH_SHORT).show();
    }

    private boolean isAmBand(byte band) { return band >= 3; }

    private String getBandName(byte band) {
        if (band >= 0 && band < BAND_NAMES.length) return BAND_NAMES[band];
        return "FM1";
    }

    private void applyRadioPoints(RadioPoint[] pts) {
        if (pts == null || pts.length == 0) return;
        for (RadioPoint pt : pts) {
            if (pt == null) continue;
            int min = pt.getFrequencyMin(), max = pt.getFrequencyMax(), step = pt.getFrequencyStep();
            if (max >= 80000) {
                fmScale = 1000; fmMinRaw = min; fmMaxRaw = max; fmStepRaw = step > 0 ? step : 100;
            } else if (max >= 8000) {
                fmScale = 100; fmMinRaw = min; fmMaxRaw = max; fmStepRaw = step > 0 ? step : 10;
            } else if (max >= 1000 && min >= 400) {
                amMinRaw = min; amMaxRaw = max; amStepRaw = step > 0 ? step : 10;
            }
        }
    }

    private String formatFreq(boolean isAm, int rawFreq) {
        if (isAm) return String.valueOf(rawFreq);
        int scale = (rawFreq > 20000) ? 1000 : 100;
        return String.format(Locale.US, "%.1f", rawFreq / (double) scale);
    }

    private int parseDisplayToRaw(boolean isAm, String disp) {
        try {
            double v = Double.parseDouble(disp.replace(',', '.'));
            return isAm ? (int) Math.round(v) : (int) Math.round(v * fmScale);
        } catch (Exception e) {
            return isAm ? amMinRaw : fmMinRaw;
        }
    }

    private boolean isValidStationFreq(boolean isAm, int rawFreq) {
        if (rawFreq <= 0) return false;
        if (isAm) return rawFreq >= 520 && rawFreq <= 1720;
        int scale = (rawFreq > 20000) ? 1000 : 100;
        double mhz = rawFreq / (double) scale;
        return mhz >= 87.5 && mhz <= 108.1;
    }

    private void applyFrequencyUpdate(byte band, int freqRaw, String psName) {
        boolean wasAm = isAmBand(currentBand);
        currentBand = band;
        if (freqRaw > 0) {
            if (!isAmBand(band)) fmScale = (freqRaw > 20000) ? 1000 : 100;
            currentFreqRaw = freqRaw;
        }
        currentRdsPs = psName == null ? "" : psName.trim();
        if (wasAm != isAmBand(band)) {
            loadStationsForCurrentBand();
        }
        refreshCurrentStationUi(true);
    }

    private void loadStationsForCurrentBand() {
        stationList = presetStore.loadStationList(isAmBand(currentBand));
        currentPage = 0;
        rebuildStationGrid();
    }

    // ---- FULL AUTO-SCAN + AUTOMATIC LOGOS (NavRadio-style Merge vs Replace!) ----
    private void toggleFullScanAndLogos() {
        if (isFullScanning) {
            finishFullScan(true);
            return;
        }
        if (radioFeature == null) {
            Toast.makeText(this, "Aguardando conexão com o RadioService K4811...", Toast.LENGTH_SHORT).show();
            return;
        }
        if (stationList != null && !stationList.isEmpty()) {
            openScanModeChooserDialog();
        } else {
            startHardwareFullScan(false);
        }
    }

    private void openScanModeChooserDialog() {
        boolean am = isAmBand(currentBand);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(Color.parseColor("#0D1117"));
        box.setPadding(dp(16), dp(14), dp(16), dp(14));

        TextView ttl = new TextView(this);
        ttl.setText("📡 ESCANEAR RÁDIOS " + (am ? "AM" : "FM"));
        ttl.setTextColor(Color.parseColor("#FF9500"));
        ttl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        ttl.setTypeface(null, Typeface.BOLD);
        box.addView(ttl);

        TextView desc = new TextView(this);
        desc.setText("Você já possui " + stationList.size() + " emissora(s) salvas.\nComo deseja atualizar a lista após a busca?");
        desc.setTextColor(Color.parseColor("#C9D1D9"));
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        desc.setPadding(0, dp(6), 0, dp(14));
        box.addView(desc);

        final AlertDialog[] dlgRef = new AlertDialog[1];

        Button btnMerge = makeControlBtn("➕ Adicionar novas (manter minha ordem atual)", "#0F2F24", "#3FB950");
        btnMerge.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58)));
        btnMerge.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                startHardwareFullScan(true);
            }
        });
        box.addView(btnMerge);

        Button btnReplace = makeControlBtn("🔄 Substituir toda a lista (nova busca limpa)", "#2B1E10", "#FF9500");
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58));
        rlp.topMargin = dp(10);
        btnReplace.setLayoutParams(rlp);
        btnReplace.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                startHardwareFullScan(false);
            }
        });
        box.addView(btnReplace);

        dlgRef[0] = new AlertDialog.Builder(this)
                .setView(box)
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void startHardwareFullScan(boolean mergeKeepOrder) {
        if (radioFeature == null) {
            Toast.makeText(this, "Aguardando conexão com o RadioService K4811...", Toast.LENGTH_SHORT).show();
            return;
        }
        isFullScanning = true;
        scanMergeKeepOrder = mergeKeepOrder;
        scanBandIsAm = isAmBand(currentBand);
        sawScanActiveState = false;
        scannedStations.clear();
        updateScanButtonUi();

        tvLogoHint.setText((mergeKeepOrder ? "Buscando novas emissoras (mantendo sua ordem)... " : "Iniciando busca automática de todas as emissoras ")
                + (scanBandIsAm ? "AM" : "FM") + "...");
        Toast.makeText(this, "Buscando todas as rádios disponíveis agora...", Toast.LENGTH_SHORT).show();

        if (fytBridge != null && fytBridge.isConnected()) {
            fytBridge.startAutoSearch();
            return;
        }
        try {
            radioFeature.AMS();
        } catch (Exception e) {
            Toast.makeText(this, "Erro ao iniciar busca: " + e.getMessage(), Toast.LENGTH_SHORT).show();
            isFullScanning = false;
            updateScanButtonUi();
            return;
        }

        // Max scan safety timeout (26s)
        cancelScanTimers();
        scanFinishTimeoutRunnable = new Runnable() {
            @Override
            public void run() {
                if (isFullScanning) finishFullScan(false);
            }
        };
        uiHandler.postDelayed(scanFinishTimeoutRunnable, 26000);
    }

    private void collectScannedFrequencies(Frequency[] freqs) {
        int before = scannedStations.size();
        for (Frequency f : freqs) {
            if (f == null) continue;
            boolean am = isAmBand(f.getBandType());
            if (am == scanBandIsAm && isValidStationFreq(am, f.getFrequency())) {
                addScannedStation(am, f.getFrequency(), f.getPSName());
            }
        }
        if (scannedStations.size() > before) {
            tvLogoHint.setText("Escaneando... " + scannedStations.size() + " emissoras encontradas!");
            // Reset idle timer: if no new stations for 5.5s, finish scan automatically
            scheduleIdleScanFinish(5500);
        }
    }

    private void addScannedStation(boolean isAm, int rawFreq, String psName) {
        if (isAm != scanBandIsAm || !isValidStationFreq(isAm, rawFreq)) return;
        String disp = formatFreq(isAm, rawFreq);
        // Ignore empty default 87.5/530 placeholders if we already have other stations, unless it's genuinely broadcast
        scannedStations.add(disp);
        if (!TextUtils.isEmpty(psName) && psName.trim().length() >= 2) {
            logoManager.saveStationName(LogoManager.makeKey(isAm, disp), psName.trim());
        }
    }

    private void scheduleIdleScanFinish(long delayMs) {
        if (scanIdleFinishRunnable != null) {
            uiHandler.removeCallbacks(scanIdleFinishRunnable);
        }
        scanIdleFinishRunnable = new Runnable() {
            @Override
            public void run() {
                if (isFullScanning) finishFullScan(false);
            }
        };
        uiHandler.postDelayed(scanIdleFinishRunnable, delayMs);
    }

    private void cancelScanTimers() {
        if (scanFinishTimeoutRunnable != null) {
            uiHandler.removeCallbacks(scanFinishTimeoutRunnable);
            scanFinishTimeoutRunnable = null;
        }
        if (scanIdleFinishRunnable != null) {
            uiHandler.removeCallbacks(scanIdleFinishRunnable);
            scanIdleFinishRunnable = null;
        }
    }

    private void finishFullScan(boolean cancelledByUser) {
        cancelScanTimers();
        isFullScanning = false;
        updateScanButtonUi();

        // Also pull final hardware prefab array directly from RadioService
        if (radioFeature != null) {
            try {
                Frequency[] hw = radioFeature.getPrefabFrequency();
                if (hw != null) {
                    for (Frequency f : hw) {
                        if (f != null && isAmBand(f.getBandType()) == scanBandIsAm && isValidStationFreq(scanBandIsAm, f.getFrequency())) {
                            addScannedStation(scanBandIsAm, f.getFrequency(), f.getPSName());
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }

        // Remove lone 87.5 / 530 placeholder if multiple stations were found (NWD pads empty slots with min freq)
        List<String> finalFound = new ArrayList<>(scannedStations);
        if (finalFound.size() > 1) {
            finalFound.remove(scanBandIsAm ? "530" : "87.5");
        }
        PresetStore.sortStations(finalFound);

        if (finalFound.isEmpty()) {
            tvLogoHint.setText(cancelledByUser ? "Busca cancelada." : "Nenhuma nova estação retornada pelo sintonizador.");
            Toast.makeText(this, "Nenhuma estação nova encontrada no scan.", Toast.LENGTH_SHORT).show();
            refreshCurrentStationUi(false);
            return;
        }

        if (scanMergeKeepOrder && stationList != null && !stationList.isEmpty()) {
            // Preserve existing custom user order and append only newly found stations!
            List<String> merged = new ArrayList<>(stationList);
            int addedCount = 0;
            for (String f : finalFound) {
                if (!merged.contains(f)) {
                    merged.add(f);
                    addedCount++;
                }
            }
            stationList = merged;
            presetStore.saveStationList(scanBandIsAm, stationList);
            rebuildStationGrid();
            tvLogoHint.setText("Mescladas +" + addedCount + " novas rádios mantendo sua ordem! Baixando logos...");
            Toast.makeText(this, "+" + addedCount + " novas rádios adicionadas! Use ↕ Ordenar para organizar.", Toast.LENGTH_LONG).show();
        } else {
            // Replace current band's list with all found stations and save!
            stationList = finalFound;
            currentPage = 0;
            presetStore.saveStationList(scanBandIsAm, stationList);
            rebuildStationGrid();
            // Tune to the first found station immediately
            tuneToDisplayFreq(stationList.get(0));
            tvLogoHint.setText("Encontradas " + stationList.size() + " rádios! Toque em '↕ Ordenar' para organizar na sua ordem.");
            Toast.makeText(this, "Encontradas " + stationList.size() + " rádios! Baixando logomarcas...", Toast.LENGTH_LONG).show();
        }
        batchDownloadLogosForList(new ArrayList<>(stationList), scanBandIsAm);
    }

    private void batchDownloadLogosForList(final List<String> targets, final boolean am) {
        bg.execute(new Runnable() {
            @Override
            public void run() {
                logoManager.detectLocationIfEmpty();
                int downloaded = 0;
                int alreadyHad = 0;
                final int total = targets.size();
                for (int i = 0; i < total; i++) {
                    final String f = targets.get(i);
                    final int stepNum = i + 1;
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            tvLogoHint.setText("Baixando logomarcas (" + stepNum + "/" + total + "): " + f + "...");
                        }
                    });
                    String key = LogoManager.makeKey(am, f);
                    if (logoManager.loadLocalLogo(key) != null) {
                        alreadyHad++;
                        continue;
                    }
                    String rdsHint = logoManager.getSavedStationName(key);
                    LogoManager.StationCandidate found = logoManager.fetchBestLogoOnline(am, f, rdsHint);
                    if (found != null) {
                        downloaded++;
                        uiHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                rebuildStationGrid();
                                refreshCurrentStationUi(false);
                            }
                        });
                    }
                }
                final int dCount = downloaded;
                final int hCount = alreadyHad;
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        rebuildStationGrid();
                        refreshCurrentStationUi(false);
                        notifyLauncherHomeFavsChanged();
                        String msg = "Pronto! " + total + " rádios na lista (" + (dCount + hCount) + " com foto, " + dCount + " novas baixadas).";
                        tvLogoHint.setText(msg);
                        Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
                    }
                });
            }
        });
    }

    private void refreshCurrentStationUi(boolean allowAutoFetch) {
        boolean am = isAmBand(currentBand);
        String freqDisp = formatFreq(am, currentFreqRaw);
        String key = LogoManager.makeKey(am, freqDisp);

        tvBandBadge.setText(getBandName(currentBand));
        tvFreqValue.setText(freqDisp);
        tvFreqUnit.setText(am ? "kHz" : "MHz");

        String savedName = logoManager.getSavedStationName(key);
        if (!TextUtils.isEmpty(currentRdsPs)) {
            tvStationName.setText(currentRdsPs);
            logoManager.saveStationName(key, currentRdsPs);
        } else if (!TextUtils.isEmpty(savedName)) {
            tvStationName.setText(savedName);
        } else {
            tvStationName.setText((am ? "Rádio AM " : "Rádio FM ") + freqDisp);
        }

        Bitmap localLogo = logoManager.loadLocalLogo(key);
        if (localLogo != null) {
            ivStationLogo.setImageBitmap(localLogo);
            ivStationLogo.setVisibility(View.VISIBLE);
            tvLogoPlaceholder.setVisibility(View.GONE);
            if (!isFullScanning) {
                tvLogoHint.setText("Logo carregada • Toque na foto para trocar online");
            }
        } else {
            ivStationLogo.setImageBitmap(null);
            ivStationLogo.setVisibility(View.GONE);
            tvLogoPlaceholder.setText(freqDisp + "\n🔍 Logo");
            tvLogoPlaceholder.setVisibility(View.VISIBLE);
            if (allowAutoFetch && !isFullScanning && logoManager.isAutoFetchEnabled() && !key.equals(lastAutoFetchKey)) {
                lastAutoFetchKey = key;
                triggerAutoLogoFetch(am, freqDisp, currentRdsPs, key);
            } else if (!isFullScanning) {
                tvLogoHint.setText("Sem logo • Toque no ícone para escolher online ou da central/SD");
            }
        }
        highlightActiveStation(freqDisp);
        updateRdsDisplay();
    }

    private final Runnable rdsPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (isBound && radioFeature != null) {
                try {
                    String rt = radioFeature.getRtMessage();
                    String cleanRt = rt == null ? "" : rt.trim();
                    if (!cleanRt.equals(currentRdsRt)) {
                        currentRdsRt = cleanRt;
                        updateRdsDisplay();
                    }
                    Frequency cur = radioFeature.getCurrentFrequency();
                    if (cur != null && cur.getPSName() != null) {
                        String ps = cur.getPSName().trim();
                        if (!ps.isEmpty() && !ps.equals(currentRdsPs)) {
                            currentRdsPs = ps;
                            tvStationName.setText(ps);
                            updateRdsDisplay();
                        }
                    }
                    boolean st = radioFeature.isHasStrero();
                    if (st != hasStereoSignal) {
                        hasStereoSignal = st;
                        updateStatusBadge();
                        updateRdsDisplay();
                    }
                } catch (Exception ignored) {}
            }
            uiHandler.postDelayed(this, 3000L);
        }
    };

    private void scheduleRdsRefreshPoll() {
        uiHandler.removeCallbacks(rdsPollRunnable);
        uiHandler.postDelayed(rdsPollRunnable, 2000L);
    }

    private void updateRdsDisplay() {
        if (tvRdsText == null) return;
        boolean am = isAmBand(currentBand);
        if (!TextUtils.isEmpty(currentRdsRt)) {
            tvRdsText.setText("RDS: " + currentRdsRt);
            tvRdsText.setTextColor(Color.parseColor("#7DD3FC"));
            return;
        }
        if (!TextUtils.isEmpty(currentRdsPs)) {
            tvRdsText.setText("RDS: " + currentRdsPs + (hasStereoSignal ? " • Estéreo" : ""));
            tvRdsText.setTextColor(Color.parseColor("#93C5FD"));
            return;
        }
        String city = logoManager != null ? logoManager.getCity() : "";
        String mode = am ? "Sinal AM" : (hasStereoSignal ? "FM Estéreo" : "Sinal FM");
        String freqDisp = formatFreq(am, currentFreqRaw);
        String suffix = !TextUtils.isEmpty(city) ? (" • " + city) : (" • " + getBandName(currentBand) + " " + freqDisp + (am ? " kHz" : " MHz"));
        tvRdsText.setText(mode + suffix);
        tvRdsText.setTextColor(Color.parseColor("#8B949E"));
    }

    private void triggerAutoLogoFetch(final boolean isAm, final String freqDisp, final String rdsPs, final String key) {
        tvLogoHint.setText("Buscando logomarca na internet...");
        bg.execute(new Runnable() {
            @Override
            public void run() {
                final LogoManager.StationCandidate found = logoManager.fetchBestLogoOnline(isAm, freqDisp, rdsPs);
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        String curKey = LogoManager.makeKey(isAmBand(currentBand), formatFreq(isAmBand(currentBand), currentFreqRaw));
                        if (!key.equals(curKey)) return;
                        if (found != null && found.preview != null) {
                            ivStationLogo.setImageBitmap(found.preview);
                            ivStationLogo.setVisibility(View.VISIBLE);
                            tvLogoPlaceholder.setVisibility(View.GONE);
                            if (TextUtils.isEmpty(currentRdsPs)) {
                                tvStationName.setText(found.name);
                            }
                            tvLogoHint.setText("Logo baixada: " + found.name + " (toque para trocar)");
                            rebuildStationGrid();
                        } else {
                            tvLogoHint.setText("Nenhuma logo automática para " + freqDisp + " • Toque para buscar");
                        }
                    }
                });
            }
        });
    }

    private void openOnlineLogoPicker(final boolean am, final String freqDisp, final String rdsHint) {
        final String key = LogoManager.makeKey(am, freqDisp);
        String savedName = logoManager.getSavedStationName(key);
        String bestHint = !TextUtils.isEmpty(savedName) ? savedName : (rdsHint == null ? "" : rdsHint.trim());

        LogoPickerDialog picker = new LogoPickerDialog(
                this, logoManager, am, freqDisp, bestHint,
                new LogoPickerDialog.OnLogoChosenListener() {
                    @Override
                    public void onLogoSaved(String savedKey, Bitmap bitmap, String stationName) {
                        refreshCurrentStationUi(false);
                        rebuildStationGrid();
                        notifyLauncherHomeFavsChanged();
                        Toast.makeText(MainActivity.this,
                                "Logo aplicada: " + (TextUtils.isEmpty(stationName) ? freqDisp : stationName),
                                Toast.LENGTH_SHORT).show();
                    }

                    @Override
                    public void onRequestSystemGallery(String reqKey, String reqFreq, String curName) {
                        launchSystemImagePicker(reqKey, reqFreq, curName);
                    }
                });
        picker.show();
    }

    private void launchSystemImagePicker(String key, String freqDisp, String currentName) {
        pendingGalleryKey = key;
        pendingGalleryFreq = freqDisp;
        pendingGalleryName = currentName == null ? "" : currentName;
        try {
            Intent pick = new Intent(Build.VERSION.SDK_INT >= 19 ? Intent.ACTION_OPEN_DOCUMENT : Intent.ACTION_GET_CONTENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.setType("image/*");
            startActivityForResult(Intent.createChooser(pick, "Selecionar Imagem da Logomarca"), REQ_PICK_GALLERY_IMAGE);
        } catch (Exception e) {
            Toast.makeText(this, "Galeria do sistema indisponível nesta central. Use o navegador de pastas interno!", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_GALLERY_IMAGE && resultCode == RESULT_OK && data != null && data.getData() != null) {
            final android.net.Uri uri = data.getData();
            final String targetKey = pendingGalleryKey;
            final String targetFreq = pendingGalleryFreq;
            if (TextUtils.isEmpty(targetKey)) return;
            Toast.makeText(this, "Carregando imagem selecionada...", Toast.LENGTH_SHORT).show();
            bg.execute(new Runnable() {
                @Override public void run() {
                    final Bitmap bmp = logoManager.decodeImageFromUri(uri, 512);
                    uiHandler.post(new Runnable() {
                        @Override public void run() {
                            if (bmp == null) {
                                Toast.makeText(MainActivity.this, "Não foi possível ler a imagem escolhida.", Toast.LENGTH_LONG).show();
                                return;
                            }
                            logoManager.saveLogo(targetKey, bmp);
                            refreshCurrentStationUi(false);
                            rebuildStationGrid();
                            notifyLauncherHomeFavsChanged();
                            Toast.makeText(MainActivity.this, "Logo da galeria aplicada para " + targetFreq + "!", Toast.LENGTH_LONG).show();
                        }
                    });
                }
            });
        }
    }

    private void confirmClearAllStationsDialog() {
        final boolean am = isAmBand(currentBand);
        final String bandLbl = am ? "AM" : "FM";
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(14), dp(20), dp(8));
        box.setBackgroundColor(Color.parseColor("#0D1117"));

        TextView msg = new TextView(this);
        msg.setText("Deseja apagar todas as " + stationList.size() + " rádios " + bandLbl
                + " da lista para poder escanear novamente do zero?\n\n"
                + "Você pode escolher 'Apagar e Escanear' para limpar e iniciar a nova busca automaticamente.");
        msg.setTextColor(Color.parseColor("#E6EDF3"));
        msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        msg.setPadding(0, 0, 0, dp(12));
        box.addView(msg);

        final CheckBox cbClearLogos = new CheckBox(this);
        cbClearLogos.setText("Também apagar logomarcas e nomes salvos");
        cbClearLogos.setTextColor(Color.parseColor("#FFB74D"));
        cbClearLogos.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        cbClearLogos.setChecked(false);
        box.addView(cbClearLogos);

        new AlertDialog.Builder(this)
                .setTitle("🗑 Apagar Rádios " + bandLbl + " Escaneadas")
                .setView(box)
                .setPositiveButton("Apagar e Escanear", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        performClearStations(am, cbClearLogos.isChecked());
                        toggleFullScanAndLogos();
                    }
                })
                .setNeutralButton("Só Apagar Lista", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        performClearStations(am, cbClearLogos.isChecked());
                    }
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void performClearStations(boolean am, boolean alsoClearLogos) {
        if (isFullScanning) {
            cancelScanTimers();
            isFullScanning = false;
            updateScanButtonUi();
        }
        if (alsoClearLogos) {
            for (String f : stationList) {
                logoManager.clearStationLogoAndName(LogoManager.makeKey(am, f));
            }
        }
        stationList.clear();
        presetStore.clearStationList(am);
        lastAutoFetchKey = "";
        rebuildStationGrid();
        refreshCurrentStationUi(false);
        updateHomeFavsBadge();
        notifyLauncherHomeFavsChanged();
        String bandLbl = am ? "AM" : "FM";
        tvLogoHint.setText("Todas as rádios " + bandLbl + " foram apagadas. Toque em 'Escanear FM' para buscar novamente.");
        Toast.makeText(this, "Rádios " + bandLbl + " apagadas! Pronto para novo scan.", Toast.LENGTH_LONG).show();
    }

    private void showCandidateDialog(final String key, final String freqDisp, List<LogoManager.StationCandidate> candidates) {
        ScrollView sv = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(16), dp(12), dp(16), dp(12));
        list.setBackgroundColor(Color.parseColor("#161B22"));
        sv.addView(list);

        final AlertDialog[] dlgRef = new AlertDialog[1];
        int shown = 0;
        for (int i = 0; i < Math.min(16, candidates.size()); i++) {
            final LogoManager.StationCandidate c = candidates.get(i);
            if (c.preview == null) continue;
            shown++;

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            row.setBackground(makeRoundedBg("#21262D", "#30363D", 12, 1));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = dp(8);
            row.setLayoutParams(rlp);

            ImageView img = new ImageView(this);
            img.setLayoutParams(new LinearLayout.LayoutParams(dp(64), dp(64)));
            img.setScaleType(ImageView.ScaleType.FIT_CENTER);
            img.setImageBitmap(c.preview);
            row.addView(img);

            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            info.setPadding(dp(14), 0, 0, 0);
            TextView t1 = new TextView(this);
            t1.setText(c.name);
            t1.setTextColor(Color.WHITE);
            t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            t1.setTypeface(null, Typeface.BOLD);
            TextView t2 = new TextView(this);
            t2.setText((TextUtils.isEmpty(c.state) ? "Brasil" : c.state) + (TextUtils.isEmpty(c.tags) ? "" : " • " + c.tags));
            t2.setTextColor(Color.parseColor("#8B949E"));
            t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            info.addView(t1);
            info.addView(t2);
            row.addView(info);

            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    logoManager.saveLogo(key, c.preview);
                    logoManager.saveStationName(key, c.name);
                    refreshCurrentStationUi(false);
                    rebuildStationGrid();
                    notifyLauncherHomeFavsChanged();
                    Toast.makeText(MainActivity.this, "Logo salva: " + c.name, Toast.LENGTH_SHORT).show();
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                }
            });
            list.addView(row);
        }

        if (shown == 0) {
            TextView empty = new TextView(this);
            empty.setText("Nenhuma logomarca encontrada automaticamente para " + freqDisp
                    + ".\nDica: toque em 'Cidade' no topo ou clique em 'Buscar por nome' abaixo.");
            empty.setTextColor(Color.parseColor("#C9D1D9"));
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            list.addView(empty);
        }

        AlertDialog.Builder b = new AlertDialog.Builder(this);
        b.setTitle("Escolher logomarca (" + freqDisp + ")");
        b.setView(sv);
        b.setPositiveButton("Buscar por nome", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                openManualNameSearchDialog(key, freqDisp);
            }
        });
        b.setNegativeButton("Fechar", null);
        dlgRef[0] = b.create();
        dlgRef[0].show();
    }

    private void openManualNameSearchDialog(final String key, final String freqDisp) {
        final EditText input = new EditText(this);
        input.setHint("Ex: Difusora Itapetininga, Jovem Pan, Clube FM, CBN");
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        String saved = logoManager.getSavedStationName(key);
        if (!TextUtils.isEmpty(saved)) input.setText(saved);
        new AlertDialog.Builder(this)
                .setTitle("Pesquisar logomarca por nome (" + freqDisp + ")")
                .setView(input)
                .setPositiveButton("Pesquisar", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        final String q = input.getText().toString().trim();
                        if (q.isEmpty()) return;
                        Toast.makeText(MainActivity.this, "Pesquisando logomarcas de '" + q + "' na internet...", Toast.LENGTH_SHORT).show();
                        bg.execute(new Runnable() {
                            @Override
                            public void run() {
                                final List<LogoManager.StationCandidate> candidates =
                                        logoManager.searchLogosByNameOnline(q, freqDisp);
                                final List<LogoManager.StationCandidate> ready =
                                        logoManager.downloadPreviewsParallel(candidates, 24, 16);
                                uiHandler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        showCandidateDialog(key, freqDisp, ready);
                                    }
                                });
                            }
                        });
                    }
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void openCityDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(8));
        box.setBackgroundColor(Color.parseColor("#0D1117"));

        String src = logoManager.getLocationSource();
        final TextView tvSrcInfo = new TextView(this);
        if ("IP".equals(src)) {
            tvSrcInfo.setText("⚠ Origem atual: IP da operadora (pode cair em outro estado!). Use o GPS ou informe sua cidade e estado abaixo:");
            tvSrcInfo.setTextColor(Color.parseColor("#FFB74D"));
        } else if ("GPS".equals(src)) {
            tvSrcInfo.setText("✓ Origem atual: GPS real da central (busca prioriza rádios próximas e bloqueia outros estados).");
            tvSrcInfo.setTextColor(Color.parseColor("#3FB950"));
        } else {
            tvSrcInfo.setText("Defina sua cidade e estado (UF ou nome completo) para buscar apenas rádios da sua região:");
            tvSrcInfo.setTextColor(Color.parseColor("#8B949E"));
        }
        tvSrcInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvSrcInfo.setPadding(0, 0, 0, dp(10));
        box.addView(tvSrcInfo);

        final EditText etCity = new EditText(this);
        etCity.setHint("Cidade (ex: Itapetininga, Goiânia, Sorocaba)");
        etCity.setText(logoManager.getCity());
        etCity.setTextColor(Color.WHITE);
        etCity.setHintTextColor(Color.parseColor("#6E7681"));
        etCity.setSingleLine(true);
        etCity.setPadding(dp(12), dp(8), dp(12), dp(8));
        etCity.setBackground(makeRoundedBg("#161B22", "#30363D", 10, 1));

        final EditText etState = new EditText(this);
        etState.setHint("Estado ou UF (ex: SP, São Paulo, GO, MG)");
        etState.setText(logoManager.getState());
        etState.setTextColor(Color.WHITE);
        etState.setHintTextColor(Color.parseColor("#6E7681"));
        etState.setSingleLine(true);
        etState.setPadding(dp(12), dp(8), dp(12), dp(8));
        etState.setBackground(makeRoundedBg("#161B22", "#30363D", 10, 1));
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = dp(8);
        stLp.bottomMargin = dp(10);
        etState.setLayoutParams(stLp);

        Button btnGpsNow = makeControlBtn("📍 Detectar Minha Cidade pelo GPS Agora", "#132A3E", "#00D4FF");
        btnGpsNow.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                tvSrcInfo.setText("Consultando GPS da central...");
                tvSrcInfo.setTextColor(Color.parseColor("#00D4FF"));
                bg.execute(new Runnable() {
                    @Override public void run() {
                        final boolean ok = logoManager.detectLocationFromGps();
                        uiHandler.post(new Runnable() {
                            @Override public void run() {
                                if (ok) {
                                    etCity.setText(logoManager.getCity());
                                    etState.setText(logoManager.getState());
                                    tvSrcInfo.setText("✓ GPS detectou: " + logoManager.getCity() + " - " + logoManager.getState());
                                    tvSrcInfo.setTextColor(Color.parseColor("#3FB950"));
                                    updateCityBadge();
                                } else {
                                    tvSrcInfo.setText("GPS sem sinal ainda — digite sua cidade e estado acima manualmente.");
                                    tvSrcInfo.setTextColor(Color.parseColor("#FFB74D"));
                                }
                            }
                        });
                    }
                });
            }
        });

        box.addView(etCity);
        box.addView(etState);
        box.addView(btnGpsNow);

        new AlertDialog.Builder(this)
                .setTitle("Sua Cidade / Estado (Filtro Regional de Rádios)")
                .setView(box)
                .setPositiveButton("Salvar Cidade", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        logoManager.setLocation(etCity.getText().toString(), etState.getText().toString());
                        updateCityBadge();
                        lastAutoFetchKey = "";
                        bg.execute(new Runnable() {
                            @Override public void run() { logoManager.geocodeManualCityInPlace(); }
                        });
                        Toast.makeText(MainActivity.this,
                                "Localização salva: " + logoManager.getCity() + " - " + logoManager.getState(),
                                Toast.LENGTH_SHORT).show();
                    }
                })
                .setNeutralButton("Salvar + Limpar Logos Antigas", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        logoManager.setLocation(etCity.getText().toString(), etState.getText().toString());
                        logoManager.clearAllLogosAndNames();
                        updateCityBadge();
                        lastAutoFetchKey = "";
                        rebuildStationGrid();
                        refreshCurrentStationUi(false);
                        notifyLauncherHomeFavsChanged();
                        Toast.makeText(MainActivity.this,
                                "Logos antigas limpas! Buscando rádios de " + logoManager.getCity() + " - " + logoManager.getState() + "...",
                                Toast.LENGTH_LONG).show();
                        bg.execute(new Runnable() {
                            @Override public void run() {
                                logoManager.geocodeManualCityInPlace();
                                uiHandler.post(new Runnable() {
                                    @Override public void run() {
                                        batchDownloadLogosForList(new ArrayList<>(stationList), isAmBand(currentBand));
                                    }
                                });
                            }
                        });
                    }
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    /**
     * Complete manual Radio Station Registration / Editor dialog:
     * Lets the user enter frequency + custom station name, search online for matching logos by that name
     * (Radio-Browser + Bing Images + Wikimedia), preview & pick the logo, and optionally pin to the 6 Home Favorites!
     */
    private void openRegisterOrEditStationDialog(boolean initAm, String initFreq, String initName, final boolean isEditMode) {
        final boolean[] selAm = new boolean[]{initAm};
        final String origKey = !TextUtils.isEmpty(initFreq) ? LogoManager.makeKey(initAm, initFreq) : "";
        final Bitmap[] selectedBmp = new Bitmap[]{!TextUtils.isEmpty(origKey) ? logoManager.loadLocalLogo(origKey) : null};
        final boolean[] clearLogoRequested = new boolean[]{false};
        final boolean[] pinToHome = new boolean[]{
                !TextUtils.isEmpty(initFreq) && presetStore.getHomeFavoriteSlot(initAm, initFreq) > 0
        };

        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(12), dp(16), dp(12));
        root.setBackgroundColor(Color.parseColor("#0D1117"));
        sv.addView(root);

        // Top row: Logo preview box (left) + Band / Frequency / Name inputs (right)
        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        trLp.bottomMargin = dp(10);
        topRow.setLayoutParams(trLp);

        LinearLayout previewCol = new LinearLayout(this);
        previewCol.setOrientation(LinearLayout.VERTICAL);
        previewCol.setGravity(Gravity.CENTER_HORIZONTAL);

        FrameLayout logoPrevBox = new FrameLayout(this);
        logoPrevBox.setLayoutParams(new LinearLayout.LayoutParams(dp(96), dp(96)));
        logoPrevBox.setBackground(makeRoundedBg("#161B22", "#00D4FF", 14, 2));
        logoPrevBox.setPadding(dp(6), dp(6), dp(6), dp(6));

        final ImageView ivPrev = new ImageView(this);
        ivPrev.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ivPrev.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logoPrevBox.addView(ivPrev);

        final TextView tvPrevPh = new TextView(this);
        tvPrevPh.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        tvPrevPh.setGravity(Gravity.CENTER);
        tvPrevPh.setText("Sem\nLogo");
        tvPrevPh.setTextColor(Color.parseColor("#8B949E"));
        tvPrevPh.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvPrevPh.setTypeface(null, Typeface.BOLD);
        logoPrevBox.addView(tvPrevPh);
        previewCol.addView(logoPrevBox);

        final TextView btnClearLogo = makePill("Limpar Logo", "#2D1B1B", "#F85149", 10, true);
        LinearLayout.LayoutParams clLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clLp.topMargin = dp(6);
        btnClearLogo.setLayoutParams(clLp);
        previewCol.addView(btnClearLogo);
        topRow.addView(previewCol);

        final Runnable refreshPreview = new Runnable() {
            @Override public void run() {
                if (selectedBmp[0] != null) {
                    ivPrev.setImageBitmap(selectedBmp[0]);
                    ivPrev.setVisibility(View.VISIBLE);
                    tvPrevPh.setVisibility(View.GONE);
                    btnClearLogo.setVisibility(View.VISIBLE);
                } else {
                    ivPrev.setImageBitmap(null);
                    ivPrev.setVisibility(View.GONE);
                    tvPrevPh.setVisibility(View.VISIBLE);
                    btnClearLogo.setVisibility(View.INVISIBLE);
                }
            }
        };
        refreshPreview.run();

        btnClearLogo.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                selectedBmp[0] = null;
                clearLogoRequested[0] = true;
                refreshPreview.run();
            }
        });

        LinearLayout formCol = new LinearLayout(this);
        formCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams fcLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        fcLp.leftMargin = dp(14);
        formCol.setLayoutParams(fcLp);

        // Band + Frequency row
        LinearLayout bfRow = new LinearLayout(this);
        bfRow.setOrientation(LinearLayout.HORIZONTAL);
        bfRow.setGravity(Gravity.CENTER_VERTICAL);

        final Button bFm = makeControlBtn("FM (MHz)", !selAm[0] ? "#00D4FF" : "#161B22", !selAm[0] ? "#0D1117" : "#8B949E");
        final Button bAm = makeControlBtn("AM (kHz)", selAm[0] ? "#00D4FF" : "#161B22", selAm[0] ? "#0D1117" : "#8B949E");
        bFm.setLayoutParams(new LinearLayout.LayoutParams(dp(96), dp(40)));
        LinearLayout.LayoutParams amLp = new LinearLayout.LayoutParams(dp(96), dp(40));
        amLp.leftMargin = dp(6);
        bAm.setLayoutParams(amLp);

        final EditText etFreq = new EditText(this);
        etFreq.setHint(selAm[0] ? "Frequência AM (ex: 820)" : "Frequência FM (ex: 90.1)");
        etFreq.setText(initFreq == null ? "" : initFreq);
        etFreq.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        etFreq.setTextColor(Color.WHITE);
        etFreq.setHintTextColor(Color.parseColor("#6E7681"));
        etFreq.setSingleLine(true);
        etFreq.setPadding(dp(12), dp(8), dp(12), dp(8));
        etFreq.setBackground(makeRoundedBg("#161B22", "#30363D", 10, 1));
        LinearLayout.LayoutParams efLp = new LinearLayout.LayoutParams(0, dp(40), 1f);
        efLp.leftMargin = dp(8);
        etFreq.setLayoutParams(efLp);

        View.OnClickListener bandClick = new View.OnClickListener() {
            @Override public void onClick(View v) {
                selAm[0] = (v == bAm);
                bFm.setBackground(makeRoundedBg(!selAm[0] ? "#00D4FF" : "#161B22", "#30363D", 10, 1));
                bFm.setTextColor(Color.parseColor(!selAm[0] ? "#0D1117" : "#8B949E"));
                bAm.setBackground(makeRoundedBg(selAm[0] ? "#00D4FF" : "#161B22", "#30363D", 10, 1));
                bAm.setTextColor(Color.parseColor(selAm[0] ? "#0D1117" : "#8B949E"));
                etFreq.setHint(selAm[0] ? "Frequência AM (ex: 820)" : "Frequência FM (ex: 90.1)");
            }
        };
        bFm.setOnClickListener(bandClick);
        bAm.setOnClickListener(bandClick);

        bfRow.addView(bFm);
        bfRow.addView(bAm);
        bfRow.addView(etFreq);
        formCol.addView(bfRow);

        // Station Name input + Pin Home toggle
        final EditText etName = new EditText(this);
        etName.setHint("Nome da rádio (ex: Difusora Itapetininga, Clube FM, Jovem Pan)");
        etName.setText(initName == null ? "" : initName);
        etName.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        etName.setTextColor(Color.WHITE);
        etName.setHintTextColor(Color.parseColor("#6E7681"));
        etName.setSingleLine(true);
        etName.setPadding(dp(12), dp(8), dp(12), dp(8));
        etName.setBackground(makeRoundedBg("#161B22", "#30363D", 10, 1));
        LinearLayout.LayoutParams enLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        enLp.topMargin = dp(8);
        etName.setLayoutParams(enLp);
        formCol.addView(etName);

        LinearLayout optRow = new LinearLayout(this);
        optRow.setOrientation(LinearLayout.HORIZONTAL);
        optRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams orLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(38));
        orLp.topMargin = dp(8);
        optRow.setLayoutParams(orLp);

        Button btnSearchLogos = makeControlBtn("🔍 Buscar Online", "#1C2541", "#00D4FF");
        btnSearchLogos.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.05f));

        Button btnLocalImg = makeControlBtn("📁 Da Central/SD", "#0F2F24", "#2EE59D");
        LinearLayout.LayoutParams liLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.05f);
        liLp.leftMargin = dp(6);
        btnLocalImg.setLayoutParams(liLp);
        btnLocalImg.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String qFreq = etFreq.getText().toString().trim();
                DeviceImageBrowserDialog browser = new DeviceImageBrowserDialog(
                        MainActivity.this, logoManager,
                        TextUtils.isEmpty(qFreq) ? "Nova Rádio" : qFreq,
                        new DeviceImageBrowserDialog.OnImageSelectedListener() {
                            @Override public void onImagePicked(Bitmap bitmap, String suggestedName, java.io.File sourceFile) {
                                selectedBmp[0] = bitmap;
                                clearLogoRequested[0] = false;
                                if (TextUtils.isEmpty(etName.getText().toString().trim()) && !TextUtils.isEmpty(suggestedName)) {
                                    etName.setText(suggestedName);
                                }
                                refreshPreview.run();
                                Toast.makeText(MainActivity.this, "Imagem selecionada da central! Toque em 'Salvar Rádio'.", Toast.LENGTH_SHORT).show();
                            }
                            @Override public void onRequestSystemGallery() {
                                String fStr = etFreq.getText().toString().trim().replace(',', '.');
                                if (!TextUtils.isEmpty(fStr)) {
                                    launchSystemImagePicker(LogoManager.makeKey(selAm[0], fStr), fStr, etName.getText().toString().trim());
                                } else {
                                    Toast.makeText(MainActivity.this, "Informe a frequência primeiro para usar a galeria do sistema.", Toast.LENGTH_SHORT).show();
                                }
                            }
                        });
                browser.show();
            }
        });

        final Button btnPinHome = makeControlBtn(
                pinToHome[0] ? "★ Home (ON)" : "☆ Fixar Home",
                pinToHome[0] ? "#3B2B16" : "#161B22",
                pinToHome[0] ? "#FFB74D" : "#8B949E");
        LinearLayout.LayoutParams phLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.9f);
        phLp.leftMargin = dp(6);
        btnPinHome.setLayoutParams(phLp);
        btnPinHome.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                pinToHome[0] = !pinToHome[0];
                btnPinHome.setText(pinToHome[0] ? "★ Home (ON)" : "☆ Fixar Home");
                btnPinHome.setBackground(makeRoundedBg(pinToHome[0] ? "#3B2B16" : "#161B22",
                        pinToHome[0] ? "#FFB74D" : "#30363D", 10, 1));
                btnPinHome.setTextColor(Color.parseColor(pinToHome[0] ? "#FFB74D" : "#8B949E"));
            }
        });

        optRow.addView(btnSearchLogos);
        optRow.addView(btnLocalImg);
        optRow.addView(btnPinHome);
        formCol.addView(optRow);
        topRow.addView(formCol);
        root.addView(topRow);

        // Search status + Logo Results Grid
        final TextView tvSearchStatus = new TextView(this);
        tvSearchStatus.setText("Digite o nome da rádio acima e toque em 'Pesquisar Logomarcas pelo Nome' para vincular um ícone oficial.");
        tvSearchStatus.setTextColor(Color.parseColor("#8B949E"));
        tvSearchStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvSearchStatus.setPadding(0, 0, 0, dp(8));
        root.addView(tvSearchStatus);

        final LinearLayout resultsGrid = new LinearLayout(this);
        resultsGrid.setOrientation(LinearLayout.VERTICAL);
        root.addView(resultsGrid);

        btnSearchLogos.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                final String qName = etName.getText().toString().trim();
                final String qFreq = etFreq.getText().toString().trim().replace(',', '.');
                if (qName.length() < 2) {
                    Toast.makeText(MainActivity.this, "Digite o nome da rádio primeiro!", Toast.LENGTH_SHORT).show();
                    return;
                }
                tvSearchStatus.setText("Pesquisando logomarcas para '" + qName + "' na internet...");
                tvSearchStatus.setTextColor(Color.parseColor("#00D4FF"));
                resultsGrid.removeAllViews();

                bg.execute(new Runnable() {
                    @Override public void run() {
                        final List<LogoManager.StationCandidate> found = logoManager.searchLogosByNameOnline(qName, qFreq);
                        final List<LogoManager.StationCandidate> ready = logoManager.downloadPreviewsParallel(found, 24, 16);
                        uiHandler.post(new Runnable() {
                            @Override public void run() {
                                resultsGrid.removeAllViews();
                                if (ready.isEmpty()) {
                                    tvSearchStatus.setText("Nenhuma logomarca encontrada para '" + qName + "'. Tente um nome mais curto (ex: 'Difusora' ou 'Clube FM').");
                                    tvSearchStatus.setTextColor(Color.parseColor("#FFB74D"));
                                    return;
                                }
                                tvSearchStatus.setText("Encontradas " + ready.size() + " logomarca(s) — toque na imagem desejada para vincular:");
                                tvSearchStatus.setTextColor(Color.parseColor("#3FB950"));

                                int cols = 4;
                                int rows = (ready.size() + cols - 1) / cols;
                                for (int r = 0; r < rows; r++) {
                                    LinearLayout row = new LinearLayout(MainActivity.this);
                                    row.setOrientation(LinearLayout.HORIZONTAL);
                                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                                            ViewGroup.LayoutParams.MATCH_PARENT, dp(110));
                                    if (r > 0) rlp.topMargin = dp(8);
                                    row.setLayoutParams(rlp);

                                    for (int c = 0; c < cols; c++) {
                                        int idx = r * cols + c;
                                        if (idx >= ready.size()) {
                                            View sp = new View(MainActivity.this);
                                            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                                            if (c > 0) slp.leftMargin = dp(8);
                                            sp.setLayoutParams(slp);
                                            row.addView(sp);
                                            continue;
                                        }
                                        final LogoManager.StationCandidate cand = ready.get(idx);
                                        LinearLayout tile = new LinearLayout(MainActivity.this);
                                        tile.setOrientation(LinearLayout.VERTICAL);
                                        tile.setGravity(Gravity.CENTER);
                                        tile.setPadding(dp(6), dp(6), dp(6), dp(6));
                                        tile.setBackground(makeRoundedBg("#161B22", "#30363D", 10, 1));
                                        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                                        if (c > 0) tlp.leftMargin = dp(8);
                                        tile.setLayoutParams(tlp);

                                        ImageView img = new ImageView(MainActivity.this);
                                        img.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
                                        img.setScaleType(ImageView.ScaleType.FIT_CENTER);
                                        img.setImageBitmap(cand.preview);
                                        tile.addView(img);

                                        TextView srcLbl = new TextView(MainActivity.this);
                                        srcLbl.setText(TextUtils.isEmpty(cand.sourceLabel) ? cand.name : cand.sourceLabel);
                                        srcLbl.setTextColor(Color.parseColor("#8B949E"));
                                        srcLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);
                                        srcLbl.setSingleLine(true);
                                        srcLbl.setEllipsize(TextUtils.TruncateAt.END);
                                        tile.addView(srcLbl);

                                        tile.setOnClickListener(new View.OnClickListener() {
                                            @Override public void onClick(View v) {
                                                selectedBmp[0] = cand.preview;
                                                clearLogoRequested[0] = false;
                                                refreshPreview.run();
                                                tvSearchStatus.setText("✓ Logo vinculada! Toque em 'Salvar Rádio' abaixo para confirmar.");
                                                tvSearchStatus.setTextColor(Color.parseColor("#3FB950"));
                                            }
                                        });
                                        row.addView(tile);
                                    }
                                    resultsGrid.addView(row);
                                }
                            }
                        });
                    }
                });
            }
        });

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(isEditMode ? "✎ Editar Rádio (Frequência, Nome e Logo)" : "+ Cadastrar Nova Rádio")
                .setView(sv)
                .setPositiveButton("Salvar Rádio", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        String rawF = etFreq.getText().toString().trim().replace(',', '.');
                        String stName = etName.getText().toString().trim();
                        if (rawF.isEmpty()) {
                            Toast.makeText(MainActivity.this, "Informe o número da estação (frequência)!", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        double val;
                        try {
                            val = Double.parseDouble(rawF);
                        } catch (Exception e) {
                            Toast.makeText(MainActivity.this, "Frequência inválida: " + rawF, Toast.LENGTH_SHORT).show();
                            return;
                        }
                        boolean am = selAm[0];
                        if (am && (val < 520 || val > 1720)) {
                            Toast.makeText(MainActivity.this, "Frequência AM deve estar entre 520 e 1720 kHz.", Toast.LENGTH_LONG).show();
                            return;
                        }
                        if (!am && (val < 87.5 || val > 108.0)) {
                            Toast.makeText(MainActivity.this, "Frequência FM deve estar entre 87.5 e 108.0 MHz.", Toast.LENGTH_LONG).show();
                            return;
                        }
                        String freqDisp = am ? String.valueOf((int) Math.round(val)) : String.format(Locale.US, "%.1f", val);
                        String key = LogoManager.makeKey(am, freqDisp);

                        // Save station into band list
                        List<String> list = presetStore.loadStationList(am);
                        if (!list.contains(freqDisp)) {
                            list.add(freqDisp);
                            presetStore.saveStationList(am, list);
                        }
                        if (am == isAmBand(currentBand)) {
                            stationList = presetStore.loadStationList(am);
                        }

                        // Save custom name & logo
                        if (clearLogoRequested[0]) {
                            logoManager.clearStationLogoAndName(key);
                        }
                        if (!TextUtils.isEmpty(stName)) {
                            logoManager.saveStationName(key, stName);
                        }
                        if (selectedBmp[0] != null) {
                            logoManager.saveLogo(key, selectedBmp[0]);
                        }

                        // Sync Home Favorites (6 slots) if toggled or if already present (updates name!)
                        List<PresetStore.HomeFavStation> homeFavs = presetStore.loadHomeFavorites();
                        int existingIdx = -1;
                        for (int i = 0; i < homeFavs.size(); i++) {
                            if (key.equals(homeFavs.get(i).key())) { existingIdx = i; break; }
                        }
                        if (pinToHome[0]) {
                            PresetStore.HomeFavStation updated = new PresetStore.HomeFavStation(am, freqDisp, stName);
                            if (existingIdx >= 0) {
                                homeFavs.set(existingIdx, updated);
                                presetStore.saveHomeFavorites(homeFavs);
                            } else if (homeFavs.size() < PresetStore.MAX_HOME_FAVORITES) {
                                homeFavs.add(updated);
                                presetStore.saveHomeFavorites(homeFavs);
                            } else {
                                Toast.makeText(MainActivity.this,
                                        "Rádio salva! (As 6 da Tela Principal já estão cheias — gerencie em ★ Home)",
                                        Toast.LENGTH_LONG).show();
                            }
                        } else if (existingIdx >= 0) {
                            homeFavs.remove(existingIdx);
                            presetStore.saveHomeFavorites(homeFavs);
                        }

                        notifyLauncherHomeFavsChanged();
                        updateHomeFavsBadge();
                        rebuildStationGrid();
                        if (am == isAmBand(currentBand)) {
                            tuneToDisplayFreq(freqDisp);
                        } else {
                            refreshCurrentStationUi(false);
                        }
                        Toast.makeText(MainActivity.this,
                                "Rádio salva: " + freqDisp + (TextUtils.isEmpty(stName) ? "" : " — " + stName),
                                Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("Cancelar", null)
                .create();
        dlg.show();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setLayout(
                    (int) (getResources().getDisplayMetrics().widthPixels * 0.88f),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void openUpdatesDialog() {
        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(12), dp(16), dp(12));
        root.setBackgroundColor(Color.parseColor("#0D1117"));
        sv.addView(root);

        final TextView tvStatus = new TextView(this);
        tvStatus.setText("Versão instalada: v" + updateManager.getInstalledVersionName()
                + "  •  Consultando github.com/" + UpdateManager.REPO + "...");
        tvStatus.setTextColor(Color.parseColor("#00D4FF"));
        tvStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvStatus.setPadding(0, 0, 0, dp(8));
        root.addView(tvStatus);

        final ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(100);
        pb.setVisibility(View.GONE);
        root.addView(pb);

        final LinearLayout listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(listBox);

        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("Atualizações do RegisCar Rádio (GitHub)")
                .setView(sv)
                .setNegativeButton("Fechar", null)
                .create();
        dlg.show();

        bg.execute(new Runnable() {
            @Override
            public void run() {
                final List<UpdateManager.ReleaseInfo> rels = updateManager.fetchReleases();
                final String err = updateManager.getLastError();
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!err.isEmpty()) {
                            tvStatus.setText(err);
                            tvStatus.setTextColor(Color.parseColor("#FF7043"));
                            return;
                        }
                        if (rels.isEmpty()) {
                            tvStatus.setText("Nenhuma versão encontrada nos Releases do GitHub.");
                            return;
                        }
                        tvStatus.setText("Versão instalada: v" + updateManager.getInstalledVersionName()
                                + "  •  " + rels.size() + " versão(ões) no GitHub:");
                        listBox.removeAllViews();
                        for (final UpdateManager.ReleaseInfo rel : rels) {
                            final boolean newer = rel.compareToInstalled > 0;
                            final boolean cur = rel.compareToInstalled == 0;
                            LinearLayout card = new LinearLayout(MainActivity.this);
                            card.setOrientation(LinearLayout.VERTICAL);
                            card.setPadding(dp(12), dp(10), dp(12), dp(10));
                            card.setBackground(makeRoundedBg("#161B22",
                                    newer ? "#2EE59D" : (cur ? "#00D4FF" : "#30363D"), 12, 1));
                            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                            clp.bottomMargin = dp(8);
                            card.setLayoutParams(clp);

                            TextView t1 = new TextView(MainActivity.this);
                            String tagState = newer ? " [NOVA]" : (cur ? " [INSTALADA]" : " [ANTERIOR]");
                            t1.setText(rel.tagName + " — " + rel.title + tagState);
                            t1.setTextColor(newer ? Color.parseColor("#2EE59D") : Color.WHITE);
                            t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                            t1.setTypeface(null, Typeface.BOLD);
                            card.addView(t1);

                            if (!rel.body.isEmpty()) {
                                TextView tb = new TextView(MainActivity.this);
                                tb.setText(rel.body);
                                tb.setTextColor(Color.parseColor("#9CA3AF"));
                                tb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                                tb.setPadding(0, dp(4), 0, dp(6));
                                card.addView(tb);
                            }

                            Button bAct = makeControlBtn(
                                    newer ? "Baixar e Atualizar (" + rel.tagName + ")"
                                            : (cur ? "Reinstalar " + rel.tagName : "Voltar p/ " + rel.tagName),
                                    newer ? "#2EE59D" : (cur ? "#1C2541" : "#3B2B16"),
                                    newer ? "#0D1117" : (cur ? "#E6EDF3" : "#FFB74D"));
                            bAct.setOnClickListener(new View.OnClickListener() {
                                @Override
                                public void onClick(View v) {
                                    pb.setVisibility(View.VISIBLE);
                                    pb.setProgress(0);
                                    tvStatus.setText("Baixando " + rel.apkName + "...");
                                    bg.execute(new Runnable() {
                                        @Override
                                        public void run() {
                                            final java.io.File apk = updateManager.downloadApk(rel, new UpdateManager.DownloadProgressListener() {
                                                @Override
                                                public void onProgress(final int pct, long dl, long tot) {
                                                    uiHandler.post(new Runnable() {
                                                        @Override public void run() {
                                                            if (pct >= 0) pb.setProgress(pct);
                                                            tvStatus.setText("Baixando " + rel.apkName + " " + Math.max(0, pct) + "%...");
                                                        }
                                                    });
                                                }
                                            });
                                            final String dErr = updateManager.getLastError();
                                            uiHandler.post(new Runnable() {
                                                @Override public void run() {
                                                    pb.setVisibility(View.GONE);
                                                    if (apk == null) {
                                                        tvStatus.setText("Erro: " + dErr);
                                                        tvStatus.setTextColor(Color.parseColor("#FF5252"));
                                                        return;
                                                    }
                                                    if (rel.compareToInstalled < 0) {
                                                        new AlertDialog.Builder(MainActivity.this)
                                                                .setTitle("Voltar para " + rel.tagName)
                                                                .setMessage("APK salvo em " + apk.getAbsolutePath()
                                                                        + "\n\nSuas estações e logos em /sdcard/K4811/radio/ permanecem salvas! Desinstale a versão atual e instale o APK na pasta Download.")
                                                                .setPositiveButton("Desinstalar Atual", new DialogInterface.OnClickListener() {
                                                                    @Override public void onClick(DialogInterface d, int w) { updateManager.launchUninstallCurrent(MainActivity.this); }
                                                                })
                                                                .setNeutralButton("Instalar Direto", new DialogInterface.OnClickListener() {
                                                                    @Override public void onClick(DialogInterface d, int w) { updateManager.launchApkInstaller(MainActivity.this, apk); }
                                                                })
                                                                .setNegativeButton("Fechar", null)
                                                                .show();
                                                    } else if (!updateManager.canInstallPackages(MainActivity.this)) {
                                                        Toast.makeText(MainActivity.this, "Ative 'Permitir desta fonte' e toque novamente", Toast.LENGTH_LONG).show();
                                                        updateManager.openUnknownSourcesSettings(MainActivity.this);
                                                    } else {
                                                        updateManager.launchApkInstaller(MainActivity.this, apk);
                                                    }
                                                }
                                            });
                                        }
                                    });
                                }
                            });
                            card.addView(bAct);
                            listBox.addView(card);
                        }
                    }
                });
            }
        });
    }

    private void notifyLauncherHomeFavsChanged() {
        try {
            Intent i = new Intent(PresetStore.ACTION_HOME_FAVS_CHANGED);
            sendBroadcast(i);
        } catch (Exception ignored) {
        }
    }

    private void updateHomeFavsBadge() {
        if (btnHomeFavs == null || presetStore == null) return;
        int count = presetStore.loadHomeFavorites().size();
        btnHomeFavs.setText("★ Home (" + count + "/6)");
    }

    private void openHomeFavoritesDialog() {
        final List<PresetStore.HomeFavStation> working = new ArrayList<>(presetStore.loadHomeFavorites());

        // Gather all available FM + AM saved stations (current band first!)
        final List<PresetStore.HomeFavStation> catalog = new ArrayList<>();
        boolean curIsAm = isAmBand(currentBand);
        boolean[] order = curIsAm ? new boolean[]{true, false} : new boolean[]{false, true};
        for (boolean am : order) {
            List<String> freqs = presetStore.loadStationList(am);
            for (String f : freqs) {
                String k = LogoManager.makeKey(am, f);
                String nm = logoManager.getSavedStationName(k);
                catalog.add(new PresetStore.HomeFavStation(am, f, nm));
            }
        }

        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(12), dp(16), dp(12));
        root.setBackgroundColor(Color.parseColor("#0D1117"));
        sv.addView(root);

        final TextView tvSub = new TextView(this);
        tvSub.setText("Escolha até 6 rádios para acesso rápido na Tela Principal do REGISCAR Launcher (3 à esquerda e 3 à direita):");
        tvSub.setTextColor(Color.parseColor("#8B949E"));
        tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvSub.setPadding(0, 0, 0, dp(8));
        root.addView(tvSub);

        // Quick action buttons row
        LinearLayout actRow = new LinearLayout(this);
        actRow.setOrientation(LinearLayout.HORIZONTAL);
        actRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.bottomMargin = dp(8);
        actRow.setLayoutParams(actLp);

        final TextView tvCount = new TextView(this);
        tvCount.setTextColor(Color.parseColor("#FFB74D"));
        tvCount.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tvCount.setTypeface(null, Typeface.BOLD);
        tvCount.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        actRow.addView(tvCount);

        Button btnAutoFill = makeControlBtn("Auto-preencher 6", "#1C2541", "#58A6FF");
        Button btnClearAll = makeControlBtn("Limpar", "#2D1B1B", "#F85149");
        LinearLayout.LayoutParams clrLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clrLp.leftMargin = dp(8);
        btnClearAll.setLayoutParams(clrLp);
        actRow.addView(btnAutoFill);
        actRow.addView(btnClearAll);
        root.addView(actRow);

        // 6-slot preview container (Left 3 | Right 3)
        final LinearLayout previewBox = new LinearLayout(this);
        previewBox.setOrientation(LinearLayout.HORIZONTAL);
        previewBox.setPadding(dp(8), dp(8), dp(8), dp(8));
        previewBox.setBackground(makeRoundedBg("#161B22", "#30363D", 12, 1));
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pbLp.bottomMargin = dp(12);
        previewBox.setLayoutParams(pbLp);
        root.addView(previewBox);

        TextView tvPickHdr = new TextView(this);
        tvPickHdr.setText("Toque nas emissoras abaixo para adicionar ou remover da Tela Principal:");
        tvPickHdr.setTextColor(Color.parseColor("#E6EDF3"));
        tvPickHdr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvPickHdr.setTypeface(null, Typeface.BOLD);
        tvPickHdr.setPadding(0, 0, 0, dp(6));
        root.addView(tvPickHdr);

        final LinearLayout catalogBox = new LinearLayout(this);
        catalogBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(catalogBox);

        final Runnable[] renderRef = new Runnable[1];
        renderRef[0] = new Runnable() {
            @Override
            public void run() {
                tvCount.setText("Selecionadas: " + working.size() + " / 6");

                // Render Left 3 + Right 3 preview
                previewBox.removeAllViews();
                for (int side = 0; side < 2; side++) {
                    LinearLayout col = new LinearLayout(MainActivity.this);
                    col.setOrientation(LinearLayout.VERTICAL);
                    LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    if (side == 1) colLp.leftMargin = dp(10);
                    col.setLayoutParams(colLp);

                    TextView sh = new TextView(MainActivity.this);
                    sh.setText(side == 0 ? "LADO ESQUERDO (1 - 3)" : "LADO DIREITO (4 - 6)");
                    sh.setTextColor(Color.parseColor("#00D4FF"));
                    sh.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                    sh.setTypeface(null, Typeface.BOLD);
                    sh.setPadding(dp(2), 0, 0, dp(4));
                    col.addView(sh);

                    for (int row = 0; row < 3; row++) {
                        final int slotIdx = side * 3 + row;
                        LinearLayout slotRow = new LinearLayout(MainActivity.this);
                        slotRow.setOrientation(LinearLayout.HORIZONTAL);
                        slotRow.setGravity(Gravity.CENTER_VERTICAL);
                        slotRow.setPadding(dp(8), dp(6), dp(8), dp(6));
                        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
                        if (row > 0) srLp.topMargin = dp(5);
                        slotRow.setLayoutParams(srLp);

                        if (slotIdx < working.size()) {
                            final PresetStore.HomeFavStation st = working.get(slotIdx);
                            slotRow.setBackground(makeRoundedBg("#132A3E", "#FFB74D", 10, 1));

                            TextView num = new TextView(MainActivity.this);
                            num.setText("#" + (slotIdx + 1));
                            num.setTextColor(Color.parseColor("#FFB74D"));
                            num.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                            num.setTypeface(null, Typeface.BOLD);
                            num.setPadding(0, 0, dp(6), 0);
                            slotRow.addView(num);

                            Bitmap bmp = logoManager.loadLocalLogo(st.key());
                            if (bmp != null) {
                                ImageView iv = new ImageView(MainActivity.this);
                                iv.setLayoutParams(new LinearLayout.LayoutParams(dp(32), dp(32)));
                                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                                iv.setImageBitmap(bmp);
                                slotRow.addView(iv);
                            }

                            TextView tv = new TextView(MainActivity.this);
                            String label = st.freq + (st.isAm ? " AM" : " FM")
                                    + (TextUtils.isEmpty(st.name) ? "" : " • " + st.name);
                            tv.setText(label);
                            tv.setTextColor(Color.WHITE);
                            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                            tv.setTypeface(null, Typeface.BOLD);
                            tv.setSingleLine(true);
                            tv.setEllipsize(TextUtils.TruncateAt.END);
                            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                            tlp.leftMargin = dp(6);
                            tv.setLayoutParams(tlp);
                            slotRow.addView(tv);

                            TextView btnRem = new TextView(MainActivity.this);
                            btnRem.setText("✕");
                            btnRem.setTextColor(Color.parseColor("#FF7043"));
                            btnRem.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                            btnRem.setTypeface(null, Typeface.BOLD);
                            btnRem.setPadding(dp(8), dp(2), dp(4), dp(2));
                            slotRow.addView(btnRem);

                            slotRow.setOnClickListener(new View.OnClickListener() {
                                @Override public void onClick(View v) {
                                    working.remove(slotIdx);
                                    renderRef[0].run();
                                }
                            });
                        } else {
                            slotRow.setBackground(makeRoundedBg("#0D1117", "#26303D", 10, 1));
                            TextView emp = new TextView(MainActivity.this);
                            emp.setText("Slot #" + (slotIdx + 1) + " — livre (toque numa rádio abaixo)");
                            emp.setTextColor(Color.parseColor("#6E7681"));
                            emp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                            slotRow.addView(emp);
                        }
                        col.addView(slotRow);
                    }
                    previewBox.addView(col);
                }

                // Render selectable catalog in 3 columns
                catalogBox.removeAllViews();
                int cols = 3;
                int rows = (catalog.size() + cols - 1) / cols;
                for (int r = 0; r < rows; r++) {
                    LinearLayout rowLayout = new LinearLayout(MainActivity.this);
                    rowLayout.setOrientation(LinearLayout.HORIZONTAL);
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(58));
                    if (r > 0) rlp.topMargin = dp(6);
                    rowLayout.setLayoutParams(rlp);

                    for (int c = 0; c < cols; c++) {
                        int idx = r * cols + c;
                        if (idx >= catalog.size()) {
                            View sp = new View(MainActivity.this);
                            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                            if (c > 0) slp.leftMargin = dp(6);
                            sp.setLayoutParams(slp);
                            rowLayout.addView(sp);
                            continue;
                        }
                        final PresetStore.HomeFavStation item = catalog.get(idx);
                        int foundSlot = -1;
                        for (int k = 0; k < working.size(); k++) {
                            if (item.key().equals(working.get(k).key())) {
                                foundSlot = k;
                                break;
                            }
                        }
                        final int selIndex = foundSlot;
                        boolean selected = selIndex >= 0;

                        LinearLayout card = new LinearLayout(MainActivity.this);
                        card.setOrientation(LinearLayout.HORIZONTAL);
                        card.setGravity(Gravity.CENTER_VERTICAL);
                        card.setPadding(dp(8), dp(4), dp(8), dp(4));
                        card.setBackground(makeRoundedBg(
                                selected ? "#1F2A1A" : "#161B22",
                                selected ? "#FFB74D" : "#26303D",
                                10, selected ? 2 : 1));
                        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                        if (c > 0) clp.leftMargin = dp(6);
                        card.setLayoutParams(clp);

                        Bitmap bmp = logoManager.loadLocalLogo(item.key());
                        if (bmp != null) {
                            ImageView iv = new ImageView(MainActivity.this);
                            iv.setLayoutParams(new LinearLayout.LayoutParams(dp(38), dp(38)));
                            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                            iv.setImageBitmap(bmp);
                            card.addView(iv);
                        }

                        LinearLayout tc = new LinearLayout(MainActivity.this);
                        tc.setOrientation(LinearLayout.VERTICAL);
                        tc.setPadding(bmp != null ? dp(6) : dp(2), 0, 0, 0);
                        tc.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                        TextView t1 = new TextView(MainActivity.this);
                        t1.setText(item.freq + (item.isAm ? " AM" : " FM"));
                        t1.setTextColor(selected ? Color.parseColor("#FFB74D") : Color.WHITE);
                        t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                        t1.setTypeface(null, Typeface.BOLD);
                        t1.setSingleLine(true);

                        TextView t2 = new TextView(MainActivity.this);
                        t2.setText(TextUtils.isEmpty(item.name) ? (item.isAm ? "Rádio AM" : "Rádio FM") : item.name);
                        t2.setTextColor(Color.parseColor("#8B949E"));
                        t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
                        t2.setSingleLine(true);
                        t2.setEllipsize(TextUtils.TruncateAt.END);

                        tc.addView(t1);
                        tc.addView(t2);
                        card.addView(tc);

                        if (selected) {
                            TextView bdg = new TextView(MainActivity.this);
                            bdg.setText("★" + (selIndex + 1));
                            bdg.setTextColor(Color.parseColor("#0D1117"));
                            bdg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                            bdg.setTypeface(null, Typeface.BOLD);
                            bdg.setPadding(dp(6), dp(2), dp(6), dp(2));
                            bdg.setBackground(makeRoundedBg("#FFB74D", "#FFB74D", 8, 0));
                            card.addView(bdg);
                        }

                        card.setOnClickListener(new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                if (selIndex >= 0) {
                                    working.remove(selIndex);
                                } else {
                                    if (working.size() >= PresetStore.MAX_HOME_FAVORITES) {
                                        Toast.makeText(MainActivity.this,
                                                "Limite de 6 rádios atingido! Remova uma acima primeiro.",
                                                Toast.LENGTH_SHORT).show();
                                        return;
                                    }
                                    working.add(item);
                                }
                                renderRef[0].run();
                            }
                        });
                        rowLayout.addView(card);
                    }
                    catalogBox.addView(rowLayout);
                }
            }
        };

        btnAutoFill.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                for (PresetStore.HomeFavStation item : catalog) {
                    if (working.size() >= PresetStore.MAX_HOME_FAVORITES) break;
                    boolean exists = false;
                    for (PresetStore.HomeFavStation w : working) {
                        if (item.key().equals(w.key())) { exists = true; break; }
                    }
                    if (!exists) working.add(item);
                }
                renderRef[0].run();
            }
        });

        btnClearAll.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                working.clear();
                renderRef[0].run();
            }
        });

        renderRef[0].run();

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("★ 6 Rádios Favoritas da Tela Principal")
                .setView(sv)
                .setPositiveButton("Salvar na Tela Principal", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        presetStore.saveHomeFavorites(working);
                        notifyLauncherHomeFavsChanged();
                        updateHomeFavsBadge();
                        rebuildStationGrid();
                        Toast.makeText(MainActivity.this,
                                "Salvas " + working.size() + " rádio(s) na Tela Principal da Launcher!",
                                Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("Cancelar", null)
                .create();
        dlg.show();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setLayout(
                    (int) (getResources().getDisplayMetrics().widthPixels * 0.86f),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void openStationOptionsDialog(final int idx) {
        if (idx < 0 || idx >= stationList.size()) return;
        final String freqDisp = stationList.get(idx);
        final boolean am = isAmBand(currentBand);
        final String key = LogoManager.makeKey(am, freqDisp);
        final String savedName = logoManager.getSavedStationName(key);
        final int homeSlot = presetStore.getHomeFavoriteSlot(am, freqDisp);
        String homeOpt = (homeSlot > 0)
                ? ("✕ Remover da Tela Principal (Slot #" + homeSlot + ")")
                : "★ Fixar na Tela Principal (6 Favoritas)";
        String[] opts = new String[]{
                "◀ Mover para Posição Anterior (#" + Math.max(1, idx) + ")",
                "▶ Mover para Próxima Posição (#" + Math.min(stationList.size(), idx + 2) + ")",
                "⬆ Colocar em 1º Lugar (#1)",
                "↕ Organizar Ordem de Todas as Rádios...",
                "✎ Editar Rádio (Nome, Frequência e Logo Online)",
                homeOpt,
                "Gerenciar as 6 Rádios da Tela Principal...",
                "Trocar logomarca pela internet",
                "✕ Limpar logo e nome desta rádio",
                "Remover " + freqDisp + " da lista"
        };
        new AlertDialog.Builder(this)
                .setTitle("#" + (idx + 1) + " • Emissora " + freqDisp + (am ? " kHz" : " MHz"))
                .setItems(opts, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (which == 0) {
                            if (idx > 0) moveStation(idx, idx - 1);
                            else Toast.makeText(MainActivity.this, "Já está na 1ª posição!", Toast.LENGTH_SHORT).show();
                        } else if (which == 1) {
                            if (idx < stationList.size() - 1) moveStation(idx, idx + 1);
                            else Toast.makeText(MainActivity.this, "Já está na última posição!", Toast.LENGTH_SHORT).show();
                        } else if (which == 2) {
                            if (idx > 0) moveStation(idx, 0);
                            else Toast.makeText(MainActivity.this, "Já está em 1º lugar!", Toast.LENGTH_SHORT).show();
                        } else if (which == 3) {
                            openOrderManagerDialog();
                        } else if (which == 4) {
                            openRegisterOrEditStationDialog(am, freqDisp, savedName, true);
                        } else if (which == 5) {
                            int res = presetStore.toggleHomeFavorite(am, freqDisp, savedName);
                            if (res < 0) {
                                Toast.makeText(MainActivity.this,
                                        "Já existem 6 rádios na Tela Principal! Escolha qual substituir.",
                                        Toast.LENGTH_LONG).show();
                                openHomeFavoritesDialog();
                            } else {
                                notifyLauncherHomeFavsChanged();
                                updateHomeFavsBadge();
                                rebuildStationGrid();
                                Toast.makeText(MainActivity.this,
                                        res > 0 ? ("Fixada no Slot #" + res + " da Tela Principal!")
                                                : ("Removida da Tela Principal: " + freqDisp),
                                        Toast.LENGTH_SHORT).show();
                            }
                        } else if (which == 6) {
                            openHomeFavoritesDialog();
                        } else if (which == 7) {
                            openOnlineLogoPicker(am, freqDisp, savedName);
                        } else if (which == 8) {
                            logoManager.clearStationLogoAndName(key);
                            rebuildStationGrid();
                            refreshCurrentStationUi(false);
                            notifyLauncherHomeFavsChanged();
                            Toast.makeText(MainActivity.this, "Logo e nome limpos para " + freqDisp, Toast.LENGTH_SHORT).show();
                        } else if (which == 9) {
                            stationList.remove(idx);
                            presetStore.saveStationList(am, stationList);
                            rebuildStationGrid();
                            Toast.makeText(MainActivity.this, "Removida: " + freqDisp, Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .show();
    }

    private void addCurrentStationToList() {
        boolean am = isAmBand(currentBand);
        String curDisp = formatFreq(am, currentFreqRaw);
        if (!stationList.contains(curDisp)) {
            stationList.add(curDisp);
            presetStore.saveStationList(am, stationList);
            stationList = presetStore.loadStationList(am);
            rebuildStationGrid();
            Toast.makeText(this, "Adicionada à lista: " + curDisp, Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, curDisp + " já está na lista!", Toast.LENGTH_SHORT).show();
        }
    }

    // ---- Hardware actions ----
    private void tuneToDisplayFreq(String freqDisp) {
        boolean am = isAmBand(currentBand);
        int raw = parseDisplayToRaw(am, freqDisp);
        currentFreqRaw = raw;
        currentRdsPs = "";
        if (fytBridge != null && fytBridge.isConnected()) {
            fytBridge.setFrequency(raw, am);
        } else if (radioFeature != null) {
            try {
                // param3 = 0 tunes directly to the exact frequency in NWD RadioService protocol
                radioFeature.setCurrentFrequency(raw, currentBand, 0);
            } catch (Exception ignored) {
            }
        }
        refreshCurrentStationUi(true);
    }

    private void stepFrequency(int dir) {
        boolean am = isAmBand(currentBand);
        int step = am ? amStepRaw : fmStepRaw;
        int min = am ? amMinRaw : fmMinRaw;
        int max = am ? amMaxRaw : fmMaxRaw;
        int next = currentFreqRaw + (dir * step);
        if (next > max) next = min;
        if (next < min) next = max;
        currentFreqRaw = next;
        currentRdsPs = "";
        if (fytBridge != null && fytBridge.isConnected()) {
            fytBridge.setFrequency(next, am);
        } else if (radioFeature != null) {
            try { radioFeature.setCurrentFrequency(next, currentBand, 0); } catch (Exception ignored) {}
        }
        refreshCurrentStationUi(true);
    }

    private void doSeek(boolean up) {
        if (fytBridge != null && fytBridge.isConnected()) {
            fytBridge.seek(up);
            tvLogoHint.setText(up ? "Buscando próxima emissora..." : "Buscando emissora anterior...");
            return;
        }
        if (radioFeature != null) {
            try {
                radioFeature.seek(up);
                tvLogoHint.setText(up ? "Buscando próxima emissora..." : "Buscando emissora anterior...");
                return;
            } catch (Exception ignored) {}
        }
        stepFrequency(up ? 1 : -1);
    }

    private void doChangeBand() {
        if (fytBridge != null && fytBridge.isConnected()) {
            fytBridge.changeBand();
            return;
        }
        if (radioFeature != null) {
            try { radioFeature.changeBand(); return; } catch (Exception ignored) {}
        }
        currentBand = (byte) ((currentBand + 1) % BAND_NAMES.length);
        loadStationsForCurrentBand();
        refreshCurrentStationUi(true);
    }

    // ---- UI Construction ----
    private void buildUi() {
        boolean isPort = ScreenOrientationHelper.isPortrait(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0D1117"));
        root.setPadding(dp(isPort ? 10 : 16), dp(10), dp(isPort ? 10 : 16), dp(10));

        // 1. TOP BAR — DRIVE-SAFE 3.0 (5 GIANT 46dp buttons + Grouped "☰ Mais" 3x3 Tools Modal!)
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        btnModeFm = makePill("📻 FM / AM", "#00D4FF", "#0D1117", 14, true);
        btnModeFm.setGravity(Gravity.CENTER);
        btnModeFm.setPadding(dp(14), dp(8), dp(14), dp(8));
        btnModeFm.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
        btnModeFm.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { switchRadioMode(false); }
        });
        topBar.addView(btnModeFm);

        btnModeWeb = makePill("🌐 Web Rádio", "#161B22", "#2EE59D", 14, true);
        btnModeWeb.setBackground(makeRoundedBg("#161B22", "#2EE59D", 14, 1));
        btnModeWeb.setGravity(Gravity.CENTER);
        btnModeWeb.setPadding(dp(14), dp(8), dp(14), dp(8));
        LinearLayout.LayoutParams wmLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        wmLp.leftMargin = dp(8);
        btnModeWeb.setLayoutParams(wmLp);
        btnModeWeb.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { switchRadioMode(true); }
        });
        topBar.addView(btnModeWeb);

        tvBandBadge = makePill("FM1", "#132A3E", "#00D4FF", 14, true);
        tvBandBadge.setGravity(Gravity.CENTER);
        tvBandBadge.setPadding(dp(14), dp(8), dp(14), dp(8));
        LinearLayout.LayoutParams bbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        bbLp.leftMargin = dp(8);
        tvBandBadge.setLayoutParams(bbLp);
        tvBandBadge.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doChangeBand(); }
        });
        topBar.addView(tvBandBadge);

        tvStatusBadge = makePill("Conectando...", "#1F2937", "#9CA3AF", 12, false);
        tvStatusBadge.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40));
        sbLp.leftMargin = dp(8);
        tvStatusBadge.setLayoutParams(sbLp);
        if (isPort) tvStatusBadge.setVisibility(View.GONE);
        topBar.addView(tvStatusBadge);

        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
        topBar.addView(spacer);

        // Secondary actions cleanly grouped inside the giant 3x3 "☰ Mais" Drive-Safe modal!
        tvCityBtn = null;
        tvAutoLogoBtn = null;
        btnBatchLogos = null;
        btnHomeFavs = null;
        btnClearStations = null;

        btnScanAll = makePill("📡 Escanear FM", "#FF9500", "#0D1117", 14, true);
        btnScanAll.setGravity(Gravity.CENTER);
        btnScanAll.setPadding(dp(14), dp(8), dp(14), dp(8));
        btnScanAll.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
        btnScanAll.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleFullScanAndLogos(); }
        });
        topBar.addView(btnScanAll);

        TextView btnMoreTools = makePill("☰ Mais", "#162436", "#00D4FF", 14, true);
        btnMoreTools.setBackground(makeRoundedBg("#162436", "#00D4FF", 14, 1));
        btnMoreTools.setGravity(Gravity.CENTER);
        btnMoreTools.setPadding(dp(16), dp(8), dp(16), dp(8));
        LinearLayout.LayoutParams mtLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        mtLp.leftMargin = dp(8);
        btnMoreTools.setLayoutParams(mtLp);
        btnMoreTools.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openRadioMoreToolsModal(); }
        });
        topBar.addView(btnMoreTools);

        TextView btnHome = new TextView(this);
        HomeButtonHelper.styleHomeButton(this, btnHome, "Home");
        LinearLayout.LayoutParams hmLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        hmLp.leftMargin = dp(8);
        btnHome.setLayoutParams(hmLp);
        btnHome.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    Intent h = new Intent(Intent.ACTION_MAIN);
                    h.addCategory(Intent.CATEGORY_HOME);
                    h.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(h);
                } catch (Exception e) {
                    finish();
                }
            }
        });
        topBar.addView(btnHome);

        root.addView(topBar);

        // 2. CENTER HERO CARD (FM / AM HARDWARE)
        LinearLayout hero = new LinearLayout(this);
        fmHeroContainer = hero;
        hero.setOrientation(isPort ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setPadding(dp(isPort ? 12 : 16), dp(10), dp(isPort ? 12 : 16), dp(10));
        hero.setBackground(makeRoundedBg("#161B22", "#26303D", 16, 2));
        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, isPort ? ViewGroup.LayoutParams.WRAP_CONTENT : 0, isPort ? 0f : 1.0f);
        heroLp.topMargin = dp(8);
        heroLp.bottomMargin = dp(6);
        hero.setLayoutParams(heroLp);

        FrameLayout logoBox = new FrameLayout(this);
        int logoSz = dp(isPort ? 108 : 150);
        LinearLayout.LayoutParams lbLp = new LinearLayout.LayoutParams(logoSz, logoSz);
        if (isPort) {
            lbLp.gravity = Gravity.CENTER_HORIZONTAL;
            lbLp.bottomMargin = dp(6);
        }
        logoBox.setLayoutParams(lbLp);
        logoBox.setBackground(makeRoundedBg("#0D1117", "#00D4FF", 18, 2));
        logoBox.setPadding(dp(6), dp(6), dp(6), dp(6));
        logoBox.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean am = isAmBand(currentBand);
                openOnlineLogoPicker(am, formatFreq(am, currentFreqRaw), currentRdsPs);
            }
        });

        ivStationLogo = new ImageView(this);
        ivStationLogo.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ivStationLogo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logoBox.addView(ivStationLogo);

        tvLogoPlaceholder = new TextView(this);
        tvLogoPlaceholder.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        tvLogoPlaceholder.setGravity(Gravity.CENTER);
        tvLogoPlaceholder.setTextColor(Color.parseColor("#00D4FF"));
        tvLogoPlaceholder.setTextSize(TypedValue.COMPLEX_UNIT_SP, isPort ? 16 : 20);
        tvLogoPlaceholder.setTypeface(null, Typeface.BOLD);
        logoBox.addView(tvLogoPlaceholder);
        hero.addView(logoBox);

        LinearLayout rightCol = new LinearLayout(this);
        rightCol.setOrientation(LinearLayout.VERTICAL);
        rightCol.setPadding(dp(isPort ? 0 : 18), 0, 0, 0);
        rightCol.setLayoutParams(isPort
                ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                : new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        rightCol.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout freqRow = new LinearLayout(this);
        freqRow.setOrientation(LinearLayout.HORIZONTAL);
        freqRow.setGravity(Gravity.BOTTOM);

        tvFreqValue = new TextView(this);
        tvFreqValue.setText("106.7");
        tvFreqValue.setTextColor(Color.WHITE);
        tvFreqValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 46);
        tvFreqValue.setTypeface(Typeface.DEFAULT_BOLD);
        tvFreqValue.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openDirectFrequencyKeypad(); }
        });
        freqRow.addView(tvFreqValue);

        tvFreqUnit = new TextView(this);
        tvFreqUnit.setText("MHz");
        tvFreqUnit.setTextColor(Color.parseColor("#00D4FF"));
        tvFreqUnit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        tvFreqUnit.setTypeface(null, Typeface.BOLD);
        tvFreqUnit.setPadding(dp(8), 0, 0, dp(6));
        tvFreqUnit.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openDirectFrequencyKeypad(); }
        });
        freqRow.addView(tvFreqUnit);

        View freqSpacer = new View(this);
        freqSpacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
        freqRow.addView(freqSpacer);

        Button btnSaveCur = makeControlBtn("+ Cadastrar Rádio", "#0F2F24", "#3FB950");
        btnSaveCur.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        btnSaveCur.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)));
        btnSaveCur.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean am = isAmBand(currentBand);
                String curDisp = formatFreq(am, currentFreqRaw);
                String saved = logoManager.getSavedStationName(LogoManager.makeKey(am, curDisp));
                if (TextUtils.isEmpty(saved)) saved = currentRdsPs;
                openRegisterOrEditStationDialog(am, curDisp, saved, false);
            }
        });
        freqRow.addView(btnSaveCur);

        Button btnPickLogo = makeControlBtn("Trocar Logo", "#1C2541", "#58A6FF");
        btnPickLogo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        LinearLayout.LayoutParams plLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
        plLp.leftMargin = dp(8);
        btnPickLogo.setLayoutParams(plLp);
        btnPickLogo.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean am = isAmBand(currentBand);
                openOnlineLogoPicker(am, formatFreq(am, currentFreqRaw), currentRdsPs);
            }
        });
        freqRow.addView(btnPickLogo);
        rightCol.addView(freqRow);

        tvStationName = new TextView(this);
        tvStationName.setText("Rádio FM 106.7");
        tvStationName.setTextColor(Color.parseColor("#E6EDF3"));
        tvStationName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        tvStationName.setTypeface(null, Typeface.BOLD);
        tvStationName.setSingleLine(true);
        tvStationName.setEllipsize(TextUtils.TruncateAt.END);
        rightCol.addView(tvStationName);

        tvRdsText = new TextView(this);
        tvRdsText.setText("Sinal FM");
        tvRdsText.setTextColor(Color.parseColor("#8B949E"));
        tvRdsText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvRdsText.setSingleLine(true);
        tvRdsText.setEllipsize(TextUtils.TruncateAt.END);
        rightCol.addView(tvRdsText);

        tvLogoHint = new TextView(this);
        tvLogoHint.setText("Toque em 'Escanear Rádios + Fotos' para buscar todas as emissoras");
        tvLogoHint.setTextColor(Color.parseColor("#58A6FF"));
        tvLogoHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvLogoHint.setPadding(0, dp(2), 0, dp(6));
        rightCol.addView(tvLogoHint);

        LinearLayout ctrlRow = new LinearLayout(this);
        ctrlRow.setOrientation(LinearLayout.HORIZONTAL);
        ctrlRow.setGravity(Gravity.CENTER_VERTICAL);

        // DRIVE-SAFE 2.0: 5 GIANT ergonomic buttons (62dp height, 10dp dead-zone gaps, bold 15-16sp!)
        Button bSeekDown = makeControlBtn("⏮ Seek", "#21262D", "#FFFFFF");
        bSeekDown.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        bSeekDown.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { doSeek(false); } });

        Button bStepDown = makeControlBtn("− 0.1", "#21262D", "#00D4FF");
        bStepDown.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        bStepDown.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { stepFrequency(-1); } });

        Button bStepUp = makeControlBtn("+ 0.1", "#21262D", "#00D4FF");
        bStepUp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        bStepUp.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { stepFrequency(1); } });

        Button bSeekUp = makeControlBtn("Seek ⏭", "#21262D", "#FFFFFF");
        bSeekUp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        bSeekUp.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { doSeek(true); } });

        Button bBandMore = makeControlBtn("⚙ Banda", "#132A3E", "#FF9500");
        bBandMore.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        bBandMore.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openRadioDriveSafeOptionsDialog(); }
        });

        btnLoc = null;
        btnSt = null;

        Button[] ctrls = new Button[]{bSeekDown, bStepDown, bStepUp, bSeekUp, bBandMore};
        for (int i = 0; i < ctrls.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(60), 1f);
            if (i > 0) lp.leftMargin = dp(10);
            ctrls[i].setLayoutParams(lp);
            ctrlRow.addView(ctrls[i]);
        }
        rightCol.addView(ctrlRow);
        hero.addView(rightCol);
        root.addView(hero);

        // 2B. WEB RADIO HERO CARD (Shown in Online Streaming Mode)
        webHeroContainer = buildWebRadioHeroCard();
        webHeroContainer.setVisibility(View.GONE);
        root.addView(webHeroContainer);

        // 2C. WEB RADIO CATEGORIES BAR
        webCatRow = new LinearLayout(this);
        webCatRow.setOrientation(LinearLayout.HORIZONTAL);
        webCatRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams wcrLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(38));
        wcrLp.bottomMargin = dp(6);
        webCatRow.setLayoutParams(wcrLp);
        webCatRow.setVisibility(View.GONE);
        root.addView(webCatRow);

        // 3. PAGINATION + REORDER + NAVRADIO TOOLS BAR (Drive-Safe!)
        tvListHeader = new TextView(this);
        tvListHeader.setTextColor(Color.parseColor("#8B949E"));
        tvListHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvListHeader.setPadding(dp(4), 0, dp(4), dp(4));
        root.addView(tvListHeader);

        paginationBar = buildPaginationAndToolsBar(isPort);
        root.addView(paginationBar);

        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.15f));
        scroll.setFillViewport(false);

        stationGridContainer = new LinearLayout(this);
        stationGridContainer.setOrientation(LinearLayout.VERTICAL);
        stationGridContainer.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.addView(stationGridContainer);

        root.addView(scroll);
        setContentView(root);
        updateAutoLogoBadge();
        updateCityBadge();
        updateStatusBadge();
        updateToggleButtons();
        updateScanButtonUi();
        updateHomeFavsBadge();
    }

    private LinearLayout buildPaginationAndToolsBar(boolean isPort) {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(isPort ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(6), dp(4), dp(6), dp(4));
        bar.setBackground(makeRoundedBg("#111722", "#26303D", 12, 1));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.bottomMargin = dp(6);
        bar.setLayoutParams(blp);

        btnPagePrev = makeControlBtn("◀ Ant.", "#1C2536", "#FFFFFF");
        btnPagePrev.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btnPagePrev.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                int totalPages = getTotalPages();
                if (totalPages <= 1) return;
                currentPage = (currentPage - 1 + totalPages) % totalPages;
                rebuildStationGrid();
            }
        });

        tvPageInfo = new TextView(this);
        tvPageInfo.setText("Pág. 1 / 1");
        tvPageInfo.setTextColor(Color.parseColor("#00D4FF"));
        tvPageInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tvPageInfo.setTypeface(null, Typeface.BOLD);
        tvPageInfo.setGravity(Gravity.CENTER);
        tvPageInfo.setPadding(dp(12), dp(6), dp(12), dp(6));
        tvPageInfo.setBackground(makeRoundedBg("#0D1520", "#00D4FF", 10, 1));
        tvPageInfo.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openPagePickerDialog(); }
        });

        btnPageNext = makeControlBtn("Próx. ▶", "#1C2536", "#FFFFFF");
        btnPageNext.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btnPageNext.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                int totalPages = getTotalPages();
                if (totalPages <= 1) return;
                currentPage = (currentPage + 1) % totalPages;
                rebuildStationGrid();
            }
        });

        btnPageSizeCycle = makeControlBtn("📑 6/pág", "#162436", "#00D4FF");
        btnPageSizeCycle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btnPageSizeCycle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                int cur = presetStore.getStationsPerPage();
                int next = (cur == 6) ? 10 : ((cur == 10) ? 12 : 6);
                presetStore.setStationsPerPage(next);
                currentPage = 0;
                rebuildStationGrid();
                Toast.makeText(MainActivity.this, "Exibindo " + next + " rádios por página", Toast.LENGTH_SHORT).show();
            }
        });
        btnPageSizeCycle.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) {
                openPageSizePickerDialog();
                return true;
            }
        });

        btnReorderMode = makeControlBtn("↕ Ordenar", "#21262D", "#FFB74D");
        btnReorderMode.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btnReorderMode.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                isReorderMode = !isReorderMode;
                rebuildStationGrid();
                Toast.makeText(MainActivity.this,
                        isReorderMode ? "Modo Reordenar ATIVO: toque em ◀ / ▶ nos cards para mover!"
                                : "Ordem personalizada salva!",
                        Toast.LENGTH_SHORT).show();
            }
        });

        btnOrderManager = makeControlBtn("📋 Lista Ordem", "#21262D", "#E6EDF3");
        btnOrderManager.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btnOrderManager.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openOrderManagerDialog(); }
        });

        btnViewModeToggle = makeControlBtn("⊞ Grade", "#21262D", "#58A6FF");
        btnViewModeToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btnViewModeToggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean nextList = !presetStore.isListViewMode();
                presetStore.setListViewMode(nextList);
                rebuildStationGrid();
            }
        });

        btnDirectKeypad = makeControlBtn("🔢 Freq.", "#1C2541", "#2EE59D");
        btnDirectKeypad.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btnDirectKeypad.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openDirectFrequencyKeypad(); }
        });

        int btnH = dp(50);
        if (isPort) {
            LinearLayout row1 = new LinearLayout(this);
            row1.setOrientation(LinearLayout.HORIZONTAL);
            row1.setGravity(Gravity.CENTER_VERTICAL);
            row1.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, btnH));
            LinearLayout.LayoutParams p1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            btnPagePrev.setLayoutParams(p1);
            LinearLayout.LayoutParams pi = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.15f);
            pi.leftMargin = dp(8);
            tvPageInfo.setLayoutParams(pi);
            LinearLayout.LayoutParams p2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            p2.leftMargin = dp(8);
            btnPageNext.setLayoutParams(p2);
            row1.addView(btnPagePrev);
            row1.addView(tvPageInfo);
            row1.addView(btnPageNext);
            bar.addView(row1);

            LinearLayout row2 = new LinearLayout(this);
            row2.setOrientation(LinearLayout.HORIZONTAL);
            row2.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams r2lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, btnH);
            r2lp.topMargin = dp(6);
            row2.setLayoutParams(r2lp);
            Button[] tools = new Button[]{btnPageSizeCycle, btnReorderMode, btnViewModeToggle, btnDirectKeypad};
            for (int i = 0; i < tools.length; i++) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (i > 0) lp.leftMargin = dp(6);
                tools[i].setLayoutParams(lp);
                row2.addView(tools[i]);
            }
            bar.addView(row2);
        } else {
            btnPagePrev.setLayoutParams(new LinearLayout.LayoutParams(dp(92), btnH));
            LinearLayout.LayoutParams pi = new LinearLayout.LayoutParams(dp(116), btnH);
            pi.leftMargin = dp(6);
            tvPageInfo.setLayoutParams(pi);
            LinearLayout.LayoutParams pn = new LinearLayout.LayoutParams(dp(92), btnH);
            pn.leftMargin = dp(6);
            btnPageNext.setLayoutParams(pn);

            bar.addView(btnPagePrev);
            bar.addView(tvPageInfo);
            bar.addView(btnPageNext);

            View sp = new View(this);
            sp.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
            bar.addView(sp);

            Button[] tools = new Button[]{btnPageSizeCycle, btnReorderMode, btnOrderManager, btnViewModeToggle, btnDirectKeypad};
            for (int i = 0; i < tools.length; i++) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, btnH);
                if (i > 0) lp.leftMargin = dp(6);
                tools[i].setLayoutParams(lp);
                tools[i].setPadding(dp(12), dp(4), dp(12), dp(4));
                bar.addView(tools[i]);
            }
        }
        return bar;
    }

    private int getTotalPages() {
        int total = stationList == null ? 0 : stationList.size();
        int perPage = presetStore != null ? presetStore.getStationsPerPage() : 6;
        return Math.max(1, (total + perPage - 1) / perPage);
    }

    private void updatePaginationControlsUi(int total, int perPage, int totalPages) {
        if (paginationBar == null) return;
        paginationBar.setVisibility(isOnlineMode ? View.GONE : View.VISIBLE);
        if (tvPageInfo != null) {
            tvPageInfo.setText("Pág. " + (currentPage + 1) + " / " + totalPages);
        }
        boolean multi = totalPages > 1;
        if (btnPagePrev != null) {
            btnPagePrev.setAlpha(multi ? 1.0f : 0.42f);
            btnPagePrev.setBackground(makeRoundedBg(multi ? "#1C2536" : "#151922", multi ? "#00D4FF" : "#26303D", 10, 1));
        }
        if (btnPageNext != null) {
            btnPageNext.setAlpha(multi ? 1.0f : 0.42f);
            btnPageNext.setBackground(makeRoundedBg(multi ? "#1C2536" : "#151922", multi ? "#00D4FF" : "#26303D", 10, 1));
        }
        if (btnPageSizeCycle != null) {
            btnPageSizeCycle.setText("📑 " + perPage + "/pág");
        }
        if (btnReorderMode != null) {
            if (isReorderMode) {
                btnReorderMode.setText("✓ Concluir Ordem");
                btnReorderMode.setBackground(makeRoundedBg("#FF9500", "#FF9500", 10, 0));
                btnReorderMode.setTextColor(Color.parseColor("#0D1117"));
            } else {
                btnReorderMode.setText("↕ Ordenar");
                btnReorderMode.setBackground(makeRoundedBg("#21262D", "#FFB74D", 10, 1));
                btnReorderMode.setTextColor(Color.parseColor("#FFB74D"));
            }
        }
        if (btnViewModeToggle != null) {
            boolean listMode = presetStore != null && presetStore.isListViewMode();
            btnViewModeToggle.setText(listMode ? "☰ Lista" : "⊞ Grade");
        }
    }

    private void rebuildStationGrid() {
        stationGridContainer.removeAllViews();
        stationCards.clear();
        final boolean am = isAmBand(currentBand);
        String curDisp = formatFreq(am, currentFreqRaw);
        int total = stationList.size();
        int perPage = presetStore != null ? presetStore.getStationsPerPage() : 6;
        boolean listMode = presetStore != null && presetStore.isListViewMode();
        int totalPages = getTotalPages();
        if (currentPage >= totalPages) currentPage = totalPages - 1;
        if (currentPage < 0) currentPage = 0;

        updatePaginationControlsUi(total, perPage, totalPages);

        if (isReorderMode) {
            tvListHeader.setText("↕ MODO REORDENAR ATIVO — Toque em ◀ / ▶ nos cards para mudar a posição (ordem salva automaticamente)");
            tvListHeader.setTextColor(Color.parseColor("#FFB74D"));
        } else {
            tvListHeader.setText("Emissoras " + (am ? "AM" : "FM") + " (" + total + " • " + perPage + "/pág • Pág. "
                    + (currentPage + 1) + "/" + totalPages + ") — toque p/ sintonizar • segure p/ mover/editar");
            tvListHeader.setTextColor(Color.parseColor("#8B949E"));
        }

        if (total == 0) {
            currentPageStartIdx = 0;
            LinearLayout emptyBox = new LinearLayout(this);
            emptyBox.setOrientation(LinearLayout.VERTICAL);
            emptyBox.setGravity(Gravity.CENTER);
            emptyBox.setPadding(dp(20), dp(28), dp(20), dp(28));
            emptyBox.setBackground(makeRoundedBg("#161B22", "#30363D", 14, 1));
            LinearLayout.LayoutParams eblp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            eblp.topMargin = dp(8);
            emptyBox.setLayoutParams(eblp);

            TextView tEmpty = new TextView(this);
            tEmpty.setText("Lista de rádios " + (am ? "AM" : "FM") + " vazia");
            tEmpty.setTextColor(Color.WHITE);
            tEmpty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
            tEmpty.setTypeface(null, Typeface.BOLD);
            tEmpty.setGravity(Gravity.CENTER);
            emptyBox.addView(tEmpty);

            TextView tSub = new TextView(this);
            tSub.setText("Toque no botão abaixo para escanear todas as emissoras disponíveis novamente ou cadastre manualmente:");
            tSub.setTextColor(Color.parseColor("#8B949E"));
            tSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            tSub.setGravity(Gravity.CENTER);
            tSub.setPadding(0, dp(6), 0, dp(14));
            emptyBox.addView(tSub);

            LinearLayout actRow = new LinearLayout(this);
            actRow.setOrientation(LinearLayout.HORIZONTAL);
            actRow.setGravity(Gravity.CENTER);

            Button bScanNow = makeControlBtn("📡 Escanear Rádios Agora", "#FF9500", "#0D1117");
            bScanNow.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { toggleFullScanAndLogos(); }
            });
            actRow.addView(bScanNow);

            Button bAddMan = makeControlBtn("+ Cadastrar Rádio", "#0F2F24", "#3FB950");
            LinearLayout.LayoutParams amlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            amlp.leftMargin = dp(10);
            bAddMan.setLayoutParams(amlp);
            bAddMan.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    openRegisterOrEditStationDialog(am, formatFreq(am, currentFreqRaw), currentRdsPs, false);
                }
            });
            actRow.addView(bAddMan);
            emptyBox.addView(actRow);

            stationGridContainer.addView(emptyBox);
            return;
        }

        final int startIdx = currentPage * perPage;
        final int endIdx = Math.min(total, startIdx + perPage);
        final int pageCount = endIdx - startIdx;
        currentPageStartIdx = startIdx;

        boolean isPort = ScreenOrientationHelper.isPortrait(this);
        int cols;
        int rowHeightDp;
        int iconSizeDp;
        int freqSp;
        int nameSp;
        int gapDp;

        if (listMode) {
            cols = isPort ? 1 : 2;
            rowHeightDp = 64;
            iconSizeDp = 46;
            freqSp = 16;
            nameSp = 12;
            gapDp = 8;
        } else if (perPage == 6) {
            cols = isPort ? 2 : 3;
            rowHeightDp = isPort ? 104 : 102;
            iconSizeDp = isPort ? 54 : 60;
            freqSp = 17;
            nameSp = 12;
            gapDp = 10;
        } else if (perPage == 10) {
            cols = isPort ? 2 : 5;
            rowHeightDp = isPort ? 84 : 96;
            iconSizeDp = isPort ? 46 : 44;
            freqSp = isPort ? 15 : 14;
            nameSp = 11;
            gapDp = 8;
        } else {
            // 12 per page
            cols = isPort ? 3 : 4;
            rowHeightDp = isPort ? 86 : 74;
            iconSizeDp = isPort ? 38 : 44;
            freqSp = isPort ? 14 : 14;
            nameSp = 10;
            gapDp = 8;
        }

        int rows = (pageCount + cols - 1) / cols;
        for (int row = 0; row < rows; row++) {
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(rowHeightDp));
            if (row > 0) rlp.topMargin = dp(gapDp);
            r.setLayoutParams(rlp);

            for (int col = 0; col < cols; col++) {
                final int localIdx = row * cols + col;
                final int idx = startIdx + localIdx;
                if (idx >= endIdx) {
                    View empty = new View(this);
                    LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                    if (col > 0) elp.leftMargin = dp(gapDp);
                    empty.setLayoutParams(elp);
                    r.addView(empty);
                    continue;
                }

                final String freqDisp = stationList.get(idx);
                String key = LogoManager.makeKey(am, freqDisp);
                final String name = logoManager.getSavedStationName(key);
                Bitmap bmp = logoManager.loadLocalLogo(key);
                boolean active = curDisp.equals(freqDisp);
                int homeSlot = presetStore.getHomeFavoriteSlot(am, freqDisp);

                LinearLayout card = new LinearLayout(this);
                card.setOrientation(LinearLayout.HORIZONTAL);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setPadding(dp(isReorderMode ? 6 : 10), dp(6), dp(isReorderMode ? 6 : 10), dp(6));
                String borderHex = isReorderMode ? "#FF9500" : (active ? "#00D4FF" : (homeSlot > 0 ? "#FFB74D" : "#26303D"));
                card.setBackground(makeRoundedBg(
                        active ? "#132A3E" : (isReorderMode ? "#1E1A12" : "#161B22"),
                        borderHex,
                        14, (isReorderMode || active || homeSlot > 0) ? 2 : 1));
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (col > 0) clp.leftMargin = dp(gapDp);
                card.setLayoutParams(clp);

                if (isReorderMode) {
                    Button bLeft = makeControlBtn("◀", idx > 0 ? "#2B2111" : "#151922", idx > 0 ? "#FFB74D" : "#484F58");
                    bLeft.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                    bLeft.setPadding(0, 0, 0, 0);
                    bLeft.setLayoutParams(new LinearLayout.LayoutParams(dp(38), ViewGroup.LayoutParams.MATCH_PARENT));
                    bLeft.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            if (idx > 0) moveStation(idx, idx - 1);
                        }
                    });
                    card.addView(bLeft);
                }

                if (!isReorderMode || perPage == 6 || listMode) {
                    int icSz = dp(isReorderMode ? Math.min(iconSizeDp, 40) : iconSizeDp);
                    if (bmp != null) {
                        ImageView icon = new ImageView(this);
                        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(icSz, icSz);
                        if (isReorderMode) ilp.leftMargin = dp(6);
                        icon.setLayoutParams(ilp);
                        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
                        icon.setImageBitmap(bmp);
                        if (!isReorderMode) {
                            icon.setOnClickListener(new View.OnClickListener() {
                                @Override public void onClick(View v) {
                                    openOnlineLogoPicker(am, freqDisp, name);
                                }
                            });
                        }
                        card.addView(icon);
                    } else if (!isReorderMode) {
                        TextView missingIcon = new TextView(this);
                        missingIcon.setLayoutParams(new LinearLayout.LayoutParams(icSz, icSz));
                        missingIcon.setGravity(Gravity.CENTER);
                        missingIcon.setText("🔍\nLogo");
                        missingIcon.setTextColor(Color.parseColor("#00D4FF"));
                        missingIcon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
                        missingIcon.setTypeface(null, Typeface.BOLD);
                        missingIcon.setBackground(makeRoundedBg("#102130", "#00D4FF", 10, 1));
                        missingIcon.setOnClickListener(new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                openOnlineLogoPicker(am, freqDisp, name);
                            }
                        });
                        card.addView(missingIcon);
                    }
                }

                LinearLayout txtCol = new LinearLayout(this);
                txtCol.setOrientation(LinearLayout.VERTICAL);
                txtCol.setGravity(Gravity.CENTER_VERTICAL);
                txtCol.setPadding(dp(isReorderMode ? 6 : 8), 0, dp(isReorderMode ? 6 : 2), 0);
                txtCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView tf = new TextView(this);
                String posPrefix = "#" + (idx + 1) + "  ";
                tf.setText(homeSlot > 0 ? (posPrefix + freqDisp + " ★" + homeSlot) : (posPrefix + freqDisp));
                tf.setTextColor(homeSlot > 0 ? Color.parseColor("#FFB74D") : Color.WHITE);
                tf.setTextSize(TypedValue.COMPLEX_UNIT_SP, freqSp);
                tf.setTypeface(null, Typeface.BOLD);
                tf.setSingleLine(true);
                tf.setEllipsize(TextUtils.TruncateAt.END);

                TextView tn = new TextView(this);
                tn.setText(TextUtils.isEmpty(name) ? (am ? "AM" : "FM") : name);
                tn.setTextColor(isReorderMode ? Color.parseColor("#FFB74D") : Color.parseColor("#8B949E"));
                tn.setTextSize(TypedValue.COMPLEX_UNIT_SP, nameSp);
                tn.setSingleLine(true);
                tn.setEllipsize(TextUtils.TruncateAt.END);

                txtCol.addView(tf);
                txtCol.addView(tn);
                card.addView(txtCol);

                if (isReorderMode) {
                    Button bRight = makeControlBtn("▶", idx < total - 1 ? "#2B2111" : "#151922", idx < total - 1 ? "#FFB74D" : "#484F58");
                    bRight.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                    bRight.setPadding(0, 0, 0, 0);
                    bRight.setLayoutParams(new LinearLayout.LayoutParams(dp(38), ViewGroup.LayoutParams.MATCH_PARENT));
                    bRight.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            if (idx < stationList.size() - 1) moveStation(idx, idx + 1);
                        }
                    });
                    card.addView(bRight);

                    card.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) { openMoveToPositionDialog(idx); }
                    });
                } else {
                    card.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) { tuneToDisplayFreq(freqDisp); }
                    });
                    card.setOnLongClickListener(new View.OnLongClickListener() {
                        @Override public boolean onLongClick(View v) { openStationOptionsDialog(idx); return true; }
                    });
                }

                stationCards.add(card);
                r.addView(card);
            }
            stationGridContainer.addView(r);
        }
    }

    private void highlightActiveStation(String curDisp) {
        if (stationList == null || stationList.isEmpty()) return;
        boolean am = isAmBand(currentBand);
        int perPage = presetStore != null ? presetStore.getStationsPerPage() : 6;

        // ONLY auto-flip page when the tuned frequency ACTUALLY CHANGED to a new station!
        // Never yank the user back to Page 1 during RDS/periodic callbacks while browsing other pages!
        boolean freqChanged = curDisp != null && !curDisp.equals(lastHighlightedStationDisp);
        if (curDisp != null) lastHighlightedStationDisp = curDisp;

        if (freqChanged && !isReorderMode) {
            int foundGlobal = -1;
            for (int i = 0; i < stationList.size(); i++) {
                if (curDisp.equals(stationList.get(i))) { foundGlobal = i; break; }
            }
            if (foundGlobal >= 0) {
                int targetPage = foundGlobal / perPage;
                if (targetPage != currentPage) {
                    currentPage = targetPage;
                    rebuildStationGrid();
                    return;
                }
            }
        }

        for (int i = 0; i < stationCards.size(); i++) {
            int globalIdx = currentPageStartIdx + i;
            if (globalIdx < 0 || globalIdx >= stationList.size()) continue;
            String f = stationList.get(globalIdx);
            boolean active = curDisp.equals(f);
            boolean isHome = presetStore != null && presetStore.getHomeFavoriteSlot(am, f) > 0;
            String borderHex = isReorderMode ? "#FF9500" : (active ? "#00D4FF" : (isHome ? "#FFB74D" : "#26303D"));
            stationCards.get(i).setBackground(makeRoundedBg(
                    active ? "#132A3E" : (isReorderMode ? "#1E1A12" : "#161B22"),
                    borderHex,
                    14, (isReorderMode || active || isHome) ? 2 : 1));
        }
    }

    private void moveStation(int fromIdx, int toIdx) {
        if (stationList == null || fromIdx < 0 || fromIdx >= stationList.size()
                || toIdx < 0 || toIdx >= stationList.size() || fromIdx == toIdx) return;
        String item = stationList.remove(fromIdx);
        stationList.add(toIdx, item);
        presetStore.saveStationList(isAmBand(currentBand), stationList);
        int perPage = presetStore.getStationsPerPage();
        currentPage = toIdx / perPage;
        rebuildStationGrid();
    }

    private void openMoveToPositionDialog(final int idx) {
        if (idx < 0 || idx >= stationList.size()) return;
        final String freqDisp = stationList.get(idx);
        final String[] positions = new String[stationList.size()];
        for (int i = 0; i < stationList.size(); i++) {
            String f = stationList.get(i);
            String n = logoManager.getSavedStationName(LogoManager.makeKey(isAmBand(currentBand), f));
            positions[i] = "Posição #" + (i + 1) + "  (" + f + (TextUtils.isEmpty(n) ? "" : " - " + n) + ")";
        }
        new AlertDialog.Builder(this)
                .setTitle("Mover " + freqDisp + " (atual #" + (idx + 1) + ") para:")
                .setItems(positions, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        moveStation(idx, which);
                        Toast.makeText(MainActivity.this, freqDisp + " movida para #" + (which + 1) + "!", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void openPagePickerDialog() {
        int totalPages = getTotalPages();
        int perPage = presetStore.getStationsPerPage();
        String[] labels = new String[totalPages];
        for (int p = 0; p < totalPages; p++) {
            int s = p * perPage;
            int e = Math.min(stationList.size(), s + perPage);
            String range = (s < e) ? (stationList.get(s) + " … " + stationList.get(e - 1)) : "";
            labels[p] = "Página " + (p + 1) + "  (#" + (s + 1) + "–#" + e + " • " + range + ")"
                    + (p == currentPage ? "  ✓" : "");
        }
        new AlertDialog.Builder(this)
                .setTitle("Ir para Página (" + perPage + " rádios/pág)")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        currentPage = which;
                        rebuildStationGrid();
                    }
                })
                .setNegativeButton("Fechar", null)
                .show();
    }

    private void openPageSizePickerDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(Color.parseColor("#0D1117"));
        box.setPadding(dp(16), dp(14), dp(16), dp(14));

        TextView ttl = new TextView(this);
        ttl.setText("📑 RÁDIOS POR PÁGINA");
        ttl.setTextColor(Color.parseColor("#00D4FF"));
        ttl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        ttl.setTypeface(null, Typeface.BOLD);
        ttl.setPadding(0, 0, 0, dp(10));
        box.addView(ttl);

        final int cur = presetStore.getStationsPerPage();
        final AlertDialog[] dlgRef = new AlertDialog[1];
        final int[] opts = new int[]{6, 10, 12};
        final String[] descs = new String[]{
                "6 Rádios por Página  (Cards Gigantes — Drive-Safe)",
                "10 Rádios por Página  (Equilibrado — 5×2 / 2×5)",
                "12 Rádios por Página  (Mais Rádios Visíveis — 4×3 / 3×4)"
        };
        for (int i = 0; i < opts.length; i++) {
            final int val = opts[i];
            boolean sel = (val == cur);
            Button b = makeControlBtn((sel ? "✓ " : "") + descs[i], sel ? "#132A3E" : "#161B22", sel ? "#00D4FF" : "#E6EDF3");
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58));
            if (i > 0) lp.topMargin = dp(8);
            b.setLayoutParams(lp);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    presetStore.setStationsPerPage(val);
                    currentPage = 0;
                    rebuildStationGrid();
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    Toast.makeText(MainActivity.this, "Definido: " + val + " rádios por página!", Toast.LENGTH_SHORT).show();
                }
            });
            box.addView(b);
        }
        dlgRef[0] = new AlertDialog.Builder(this)
                .setView(box)
                .setNegativeButton("Fechar", null)
                .show();
    }

    private void openOrderManagerDialog() {
        final boolean am = isAmBand(currentBand);
        if (stationList == null || stationList.isEmpty()) {
            Toast.makeText(this, "Nenhuma rádio na lista para organizar.", Toast.LENGTH_SHORT).show();
            return;
        }
        final LinearLayout rootBox = new LinearLayout(this);
        rootBox.setOrientation(LinearLayout.VERTICAL);
        rootBox.setBackgroundColor(Color.parseColor("#0D1117"));
        rootBox.setPadding(dp(14), dp(12), dp(14), dp(12));

        TextView ttl = new TextView(this);
        ttl.setText("↕ ORGANIZAR ORDEM DAS RÁDIOS " + (am ? "AM" : "FM"));
        ttl.setTextColor(Color.parseColor("#FFB74D"));
        ttl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        ttl.setTypeface(null, Typeface.BOLD);
        rootBox.addView(ttl);

        TextView sub = new TextView(this);
        sub.setText("Use ▲ / ▼ ou ⬆ 1º para montar sua ordem preferida (ex: suas favoritas na Página 1):");
        sub.setTextColor(Color.parseColor("#8B949E"));
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        sub.setPadding(0, dp(4), 0, dp(8));
        rootBox.addView(sub);

        // Quick sort toolbar
        LinearLayout sortBar = new LinearLayout(this);
        sortBar.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        sblp.bottomMargin = dp(8);
        sortBar.setLayoutParams(sblp);

        final ScrollView sv = new ScrollView(this);
        sv.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(300)));
        final LinearLayout listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        sv.addView(listContainer);

        final Runnable[] renderRef = new Runnable[1];
        renderRef[0] = new Runnable() {
            @Override
            public void run() {
                listContainer.removeAllViews();
                int perPage = presetStore.getStationsPerPage();
                for (int i = 0; i < stationList.size(); i++) {
                    final int pos = i;
                    final String freq = stationList.get(i);
                    String name = logoManager.getSavedStationName(LogoManager.makeKey(am, freq));
                    int pageNum = (i / perPage) + 1;

                    LinearLayout row = new LinearLayout(MainActivity.this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(dp(10), dp(6), dp(8), dp(6));
                    row.setBackground(makeRoundedBg("#161B22", "#26303D", 10, 1));
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
                    if (i > 0) rlp.topMargin = dp(6);
                    row.setLayoutParams(rlp);

                    TextView tNum = new TextView(MainActivity.this);
                    tNum.setText("#" + (i + 1) + "\nP" + pageNum);
                    tNum.setTextColor(Color.parseColor("#00D4FF"));
                    tNum.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                    tNum.setTypeface(null, Typeface.BOLD);
                    tNum.setGravity(Gravity.CENTER);
                    tNum.setLayoutParams(new LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.WRAP_CONTENT));
                    row.addView(tNum);

                    TextView tInfo = new TextView(MainActivity.this);
                    tInfo.setText(freq + (am ? " kHz" : " MHz") + (TextUtils.isEmpty(name) ? "" : "  •  " + name));
                    tInfo.setTextColor(Color.WHITE);
                    tInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                    tInfo.setTypeface(null, Typeface.BOLD);
                    tInfo.setSingleLine(true);
                    tInfo.setEllipsize(TextUtils.TruncateAt.END);
                    tInfo.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    row.addView(tInfo);

                    Button bTop = makeControlBtn("⬆ 1º", pos > 0 ? "#1C2541" : "#151922", pos > 0 ? "#00D4FF" : "#484F58");
                    bTop.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                    bTop.setLayoutParams(new LinearLayout.LayoutParams(dp(56), dp(38)));
                    bTop.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            if (pos > 0) {
                                String s = stationList.remove(pos);
                                stationList.add(0, s);
                                presetStore.saveStationList(am, stationList);
                                rebuildStationGrid();
                                renderRef[0].run();
                            }
                        }
                    });
                    row.addView(bTop);

                    Button bUp = makeControlBtn("▲", pos > 0 ? "#21262D" : "#151922", pos > 0 ? "#FFB74D" : "#484F58");
                    LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(dp(46), dp(38));
                    ulp.leftMargin = dp(6);
                    bUp.setLayoutParams(ulp);
                    bUp.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            if (pos > 0) {
                                String s = stationList.remove(pos);
                                stationList.add(pos - 1, s);
                                presetStore.saveStationList(am, stationList);
                                rebuildStationGrid();
                                renderRef[0].run();
                            }
                        }
                    });
                    row.addView(bUp);

                    Button bDn = makeControlBtn("▼", pos < stationList.size() - 1 ? "#21262D" : "#151922", pos < stationList.size() - 1 ? "#FFB74D" : "#484F58");
                    LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(46), dp(38));
                    dlp.leftMargin = dp(6);
                    bDn.setLayoutParams(dlp);
                    bDn.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            if (pos < stationList.size() - 1) {
                                String s = stationList.remove(pos);
                                stationList.add(pos + 1, s);
                                presetStore.saveStationList(am, stationList);
                                rebuildStationGrid();
                                renderRef[0].run();
                            }
                        }
                    });
                    row.addView(bDn);

                    listContainer.addView(row);
                }
            }
        };

        Button bSortFreq = makeControlBtn("🔢 Ordenar p/ Frequência", "#162436", "#00D4FF");
        bSortFreq.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        bSortFreq.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                PresetStore.sortStations(stationList);
                presetStore.saveStationList(am, stationList);
                rebuildStationGrid();
                renderRef[0].run();
                Toast.makeText(MainActivity.this, "Ordenado por frequência!", Toast.LENGTH_SHORT).show();
            }
        });
        sortBar.addView(bSortFreq);

        Button bSortName = makeControlBtn("🔤 Ordenar por Nome (A–Z)", "#162436", "#2EE59D");
        LinearLayout.LayoutParams snlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        snlp.leftMargin = dp(8);
        bSortName.setLayoutParams(snlp);
        bSortName.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                PresetStore.sortStationsByName(stationList, am, logoManager);
                presetStore.saveStationList(am, stationList);
                rebuildStationGrid();
                renderRef[0].run();
                Toast.makeText(MainActivity.this, "Ordenado por nome A–Z!", Toast.LENGTH_SHORT).show();
            }
        });
        sortBar.addView(bSortName);

        rootBox.addView(sortBar);
        rootBox.addView(sv);
        renderRef[0].run();

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setView(rootBox)
                .setPositiveButton("Concluir", null)
                .create();
        dlg.show();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setLayout(
                    (int) (getResources().getDisplayMetrics().widthPixels * 0.88f),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    /**
     * NavRadio-inspired Drive-Safe Direct Frequency Numeric Keypad!
     */
    private void openDirectFrequencyKeypad() {
        final boolean am = isAmBand(currentBand);
        final StringBuilder typed = new StringBuilder();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(Color.parseColor("#0D1117"));
        box.setPadding(dp(16), dp(14), dp(16), dp(14));

        TextView ttl = new TextView(this);
        ttl.setText("🔢 DIGITAR FREQUÊNCIA " + (am ? "AM (530–1710 kHz)" : "FM (87.5–108.0 MHz)"));
        ttl.setTextColor(Color.parseColor("#2EE59D"));
        ttl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        ttl.setTypeface(null, Typeface.BOLD);
        box.addView(ttl);

        final TextView tvDisplay = new TextView(this);
        tvDisplay.setText(formatFreq(am, currentFreqRaw) + (am ? " kHz" : " MHz"));
        tvDisplay.setTextColor(Color.WHITE);
        tvDisplay.setTextSize(TypedValue.COMPLEX_UNIT_SP, 32);
        tvDisplay.setTypeface(null, Typeface.BOLD);
        tvDisplay.setGravity(Gravity.CENTER);
        tvDisplay.setPadding(dp(10), dp(10), dp(10), dp(10));
        tvDisplay.setBackground(makeRoundedBg("#161B22", "#00D4FF", 12, 2));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(8);
        dlp.bottomMargin = dp(10);
        tvDisplay.setLayoutParams(dlp);
        box.addView(tvDisplay);

        final Runnable refreshDisplay = new Runnable() {
            @Override public void run() {
                String s = typed.toString();
                if (s.isEmpty()) {
                    tvDisplay.setText((am ? "___ kHz" : "___._ MHz"));
                    tvDisplay.setTextColor(Color.parseColor("#6E7681"));
                } else {
                    tvDisplay.setText(s + (am ? " kHz" : " MHz"));
                    tvDisplay.setTextColor(Color.WHITE);
                }
            }
        };

        String[][] rows = new String[][]{
                {"1", "2", "3"},
                {"4", "5", "6"},
                {"7", "8", "9"},
                {am ? "C" : ".", "0", "⌫"}
        };
        for (int r = 0; r < rows.length; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54));
            if (r > 0) rlp.topMargin = dp(8);
            row.setLayoutParams(rlp);
            for (int c = 0; c < 3; c++) {
                final String k = rows[r][c];
                Button b = makeControlBtn(k, "⌫".equals(k) || "C".equals(k) ? "#2D1B1B" : "#21262D",
                        "⌫".equals(k) || "C".equals(k) ? "#F85149" : "#FFFFFF");
                b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
                LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (c > 0) klp.leftMargin = dp(8);
                b.setLayoutParams(klp);
                b.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if ("⌫".equals(k)) {
                            if (typed.length() > 0) typed.deleteCharAt(typed.length() - 1);
                        } else if ("C".equals(k)) {
                            typed.setLength(0);
                        } else if (".".equals(k)) {
                            if (typed.indexOf(".") < 0 && typed.length() > 0) typed.append(".");
                        } else {
                            if (typed.length() < 6) typed.append(k);
                        }
                        refreshDisplay.run();
                    }
                });
                row.addView(b);
            }
            box.addView(row);
        }

        final AlertDialog[] dlgRef = new AlertDialog[1];

        LinearLayout actRow = new LinearLayout(this);
        actRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams arlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54));
        arlp.topMargin = dp(12);
        actRow.setLayoutParams(arlp);

        Button btnTuneOnly = makeControlBtn("✓ Sintonizar", "#132A3E", "#00D4FF");
        btnTuneOnly.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        btnTuneOnly.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String disp = parseKeypadFrequency(am, typed.toString());
                if (disp == null) {
                    Toast.makeText(MainActivity.this, am ? "Digite entre 530 e 1710 kHz" : "Digite entre 87.5 e 108.0 MHz", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                tuneToDisplayFreq(disp);
                showStationInfoToast(am, disp, stationList.indexOf(disp));
            }
        });

        Button btnTuneAndSave = makeControlBtn("★ Sintonizar & Salvar", "#0F2F24", "#3FB950");
        LinearLayout.LayoutParams tslp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.15f);
        tslp.leftMargin = dp(8);
        btnTuneAndSave.setLayoutParams(tslp);
        btnTuneAndSave.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String disp = parseKeypadFrequency(am, typed.toString());
                if (disp == null) {
                    Toast.makeText(MainActivity.this, am ? "Digite entre 530 e 1710 kHz" : "Digite entre 87.5 e 108.0 MHz", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!stationList.contains(disp)) {
                    stationList.add(disp);
                    presetStore.saveStationList(am, stationList);
                    rebuildStationGrid();
                }
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                tuneToDisplayFreq(disp);
                showStationInfoToast(am, disp, stationList.indexOf(disp));
            }
        });

        actRow.addView(btnTuneOnly);
        actRow.addView(btnTuneAndSave);
        box.addView(actRow);

        dlgRef[0] = new AlertDialog.Builder(this)
                .setView(box)
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private String parseKeypadFrequency(boolean am, String rawText) {
        if (rawText == null || rawText.trim().isEmpty()) return null;
        try {
            String clean = rawText.trim().replace(',', '.');
            double val = Double.parseDouble(clean);
            if (!am) {
                // Allow shorthand like "1067" -> 106.7 or "949" -> 94.9!
                if (val >= 875 && val <= 1080) val = val / 10.0;
                if (val < 87.5 || val > 108.0) return null;
                return String.format(Locale.US, "%.1f", val);
            } else {
                int khz = (int) Math.round(val);
                if (khz < 530 || khz > 1710) return null;
                return String.valueOf(khz);
            }
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * NavRadio-inspired Visual Station Info Toast with Station Logo + Name + Frequency!
     */
    private void showStationInfoToast(boolean am, String freqDisp, int globalIdx) {
        if (presetStore != null && !presetStore.isStationToastEnabled()) return;
        try {
            if (activeStationToast != null) activeStationToast.cancel();
            String key = LogoManager.makeKey(am, freqDisp);
            String name = logoManager.getSavedStationName(key);
            Bitmap bmp = logoManager.loadLocalLogo(key);

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(dp(14), dp(10), dp(18), dp(10));
            card.setBackground(makeRoundedBg("#101C2A", "#00D4FF", 16, 2));

            if (bmp != null) {
                ImageView iv = new ImageView(this);
                iv.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                iv.setImageBitmap(bmp);
                card.addView(iv);
            }

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(bmp != null ? dp(12) : 0, 0, 0, 0);

            TextView t1 = new TextView(this);
            String prefix = globalIdx >= 0 ? ("#" + (globalIdx + 1) + "  •  ") : "";
            t1.setText(prefix + freqDisp + (am ? " kHz" : " MHz"));
            t1.setTextColor(Color.parseColor("#00D4FF"));
            t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
            t1.setTypeface(null, Typeface.BOLD);
            col.addView(t1);

            TextView t2 = new TextView(this);
            t2.setText(TextUtils.isEmpty(name) ? (am ? "Rádio AM" : "Rádio FM") : name);
            t2.setTextColor(Color.WHITE);
            t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            t2.setTypeface(null, Typeface.BOLD);
            col.addView(t2);

            card.addView(col);

            Toast toast = new Toast(getApplicationContext());
            toast.setDuration(Toast.LENGTH_SHORT);
            toast.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0, dp(72));
            toast.setView(card);
            activeStationToast = toast;
            toast.show();
        } catch (Exception ignored) {
        }
    }

    /**
     * NavRadio-inspired Backup & Restore of Radio Presets, Custom Order & Names.
     */
    private void openBackupRestoreDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(Color.parseColor("#0D1117"));
        box.setPadding(dp(16), dp(14), dp(16), dp(14));

        TextView ttl = new TextView(this);
        ttl.setText("💾 BACKUP & RESTAURAR RÁDIOS");
        ttl.setTextColor(Color.parseColor("#00D4FF"));
        ttl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        ttl.setTypeface(null, Typeface.BOLD);
        box.addView(ttl);

        TextView sub = new TextView(this);
        sub.setText("Salve ou restaure sua lista FM/AM na ordem personalizada, nomes das estações, favoritas e paginação em:\n"
                + presetStore.getBackupFile().getAbsolutePath());
        sub.setTextColor(Color.parseColor("#8B949E"));
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        sub.setPadding(0, dp(6), 0, dp(12));
        box.addView(sub);

        final AlertDialog[] dlgRef = new AlertDialog[1];

        Button bExp = makeControlBtn("💾 Salvar Backup Agora (Exportar .json)", "#0F2F24", "#3FB950");
        bExp.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
        bExp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String path = presetStore.exportBackup(logoManager);
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                Toast.makeText(MainActivity.this,
                        path != null ? ("Backup salvo em: " + path) : "Erro ao salvar backup (verifique permissão de armazenamento).",
                        Toast.LENGTH_LONG).show();
            }
        });
        box.addView(bExp);

        Button bImp = makeControlBtn("📂 Restaurar Backup Salvo (Importar .json)", "#1C2541", "#58A6FF");
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56));
        ilp.topMargin = dp(10);
        bImp.setLayoutParams(ilp);
        bImp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                int count = presetStore.importBackup(logoManager);
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                if (count >= 0) {
                    loadStationsForCurrentBand();
                    updateHomeFavsBadge();
                    notifyLauncherHomeFavsChanged();
                    refreshCurrentStationUi(false);
                    Toast.makeText(MainActivity.this, "Backup restaurado! " + count + " estações recuperadas na sua ordem.", Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(MainActivity.this, "Nenhum arquivo de backup encontrado em /sdcard/K4811/radio/radio_backup.json", Toast.LENGTH_LONG).show();
                }
            }
        });
        box.addView(bImp);

        dlgRef[0] = new AlertDialog.Builder(this)
                .setView(box)
                .setNegativeButton("Fechar", null)
                .show();
    }

    private void updateScanButtonUi() {
        if (btnScanAll == null) return;
        if (isFullScanning) {
            btnScanAll.setText("Parar Busca...");
            btnScanAll.setBackground(makeRoundedBg("#DA3633", "#F85149", 16, 1));
            btnScanAll.setTextColor(Color.WHITE);
        } else {
            btnScanAll.setText("Escanear FM");
            btnScanAll.setBackground(makeRoundedBg("#FF9500", "#FF9500", 16, 0));
            btnScanAll.setTextColor(Color.parseColor("#0D1117"));
        }
    }

    // =========================================================================
    // ONLINE WEB RADIO BRASIL (STREAMING VIA INTERNET)
    // =========================================================================
    private LinearLayout buildWebRadioHeroCard() {
        LinearLayout wHero = new LinearLayout(this);
        wHero.setOrientation(LinearLayout.HORIZONTAL);
        wHero.setGravity(Gravity.CENTER_VERTICAL);
        wHero.setPadding(dp(16), dp(10), dp(16), dp(10));
        wHero.setBackground(makeRoundedBg("#101D24", "#2EE59D", 16, 2));
        LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.92f);
        wLp.topMargin = dp(8);
        wLp.bottomMargin = dp(6);
        wHero.setLayoutParams(wLp);

        FrameLayout wLogoBox = new FrameLayout(this);
        wLogoBox.setLayoutParams(new LinearLayout.LayoutParams(dp(136), dp(136)));
        wLogoBox.setBackground(makeRoundedBg("#0D1117", "#2EE59D", 18, 2));
        wLogoBox.setPadding(dp(6), dp(6), dp(6), dp(6));

        ivWebLogo = new ImageView(this);
        ivWebLogo.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ivWebLogo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        wLogoBox.addView(ivWebLogo);

        tvWebLogoPlaceholder = new TextView(this);
        tvWebLogoPlaceholder.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        tvWebLogoPlaceholder.setGravity(Gravity.CENTER);
        tvWebLogoPlaceholder.setText("WEB\nBR");
        tvWebLogoPlaceholder.setTextColor(Color.parseColor("#2EE59D"));
        tvWebLogoPlaceholder.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        tvWebLogoPlaceholder.setTypeface(null, Typeface.BOLD);
        wLogoBox.addView(tvWebLogoPlaceholder);
        wHero.addView(wLogoBox);

        LinearLayout infoCol = new LinearLayout(this);
        infoCol.setOrientation(LinearLayout.VERTICAL);
        infoCol.setPadding(dp(18), 0, 0, 0);
        infoCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        infoCol.setGravity(Gravity.CENTER_VERTICAL);

        tvWebName = new TextView(this);
        tvWebName.setText("Rádio Online Brasil");
        tvWebName.setTextColor(Color.WHITE);
        tvWebName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        tvWebName.setTypeface(null, Typeface.BOLD);
        tvWebName.setSingleLine(true);
        tvWebName.setEllipsize(TextUtils.TruncateAt.END);
        infoCol.addView(tvWebName);

        tvWebSub = new TextView(this);
        tvWebSub.setText("Escolha uma categoria ou emissora abaixo para ouvir via internet");
        tvWebSub.setTextColor(Color.parseColor("#8B9BB4"));
        tvWebSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tvWebSub.setSingleLine(true);
        tvWebSub.setEllipsize(TextUtils.TruncateAt.END);
        infoCol.addView(tvWebSub);

        tvWebStatus = new TextView(this);
        tvWebStatus.setText("○ Pronto para conectar");
        tvWebStatus.setTextColor(Color.parseColor("#2EE59D"));
        tvWebStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvWebStatus.setTypeface(null, Typeface.BOLD);
        tvWebStatus.setPadding(0, dp(4), 0, dp(10));
        infoCol.addView(tvWebStatus);

        LinearLayout ctrls = new LinearLayout(this);
        ctrls.setOrientation(LinearLayout.HORIZONTAL);
        ctrls.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));

        Button bWPrev = makeControlBtn("⏮ Anterior", "#21262D", "#FFFFFF");
        bWPrev.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        bWPrev.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { stepWebStation(-1); } });

        btnWebPlayPause = makeControlBtn("▶ Tocar", "#2EE59D", "#0D1117");
        LinearLayout.LayoutParams ppLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.2f);
        ppLp.leftMargin = dp(8);
        btnWebPlayPause.setLayoutParams(ppLp);
        btnWebPlayPause.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { toggleWebPlayPause(); } });

        Button bWNext = makeControlBtn("Próxima ⏭", "#21262D", "#FFFFFF");
        LinearLayout.LayoutParams nxLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        nxLp.leftMargin = dp(8);
        bWNext.setLayoutParams(nxLp);
        bWNext.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { stepWebStation(1); } });

        btnWebFav = makeControlBtn("★ Favoritar", "#21262D", "#FF9500");
        LinearLayout.LayoutParams fvLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        fvLp.leftMargin = dp(8);
        btnWebFav.setLayoutParams(fvLp);
        btnWebFav.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (currentWebStation == null) return;
                boolean added = webRadioManager.toggleFavorite(currentWebStation);
                Toast.makeText(MainActivity.this, added ? "Salva nas Favoritas!" : "Removida das Favoritas", Toast.LENGTH_SHORT).show();
                updateWebHeroUi();
                if ("fav".equals(activeWebCategory)) loadWebCategoryAsync("fav", "");
            }
        });

        Button bWSearch = makeControlBtn("Buscar Rádio", "#1C2541", "#00D4FF");
        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.15f);
        srLp.leftMargin = dp(8);
        bWSearch.setLayoutParams(srLp);
        bWSearch.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { openWebRadioSearchDialog(); } });

        ctrls.addView(bWPrev);
        ctrls.addView(btnWebPlayPause);
        ctrls.addView(bWNext);
        ctrls.addView(btnWebFav);
        ctrls.addView(bWSearch);
        infoCol.addView(ctrls);
        wHero.addView(infoCol);
        return wHero;
    }

    private void switchRadioMode(boolean online) {
        if (isOnlineMode == online) return;
        isOnlineMode = online;

        if (isOnlineMode) {
            activateArmMediaAudioSource();
            btnModeFm.setBackground(makeRoundedBg("#161B22", "#30363D", 16, 1));
            btnModeFm.setTextColor(Color.parseColor("#8B9BB4"));
            btnModeWeb.setBackground(makeRoundedBg("#2EE59D", "#2EE59D", 16, 0));
            btnModeWeb.setTextColor(Color.parseColor("#0D1117"));

            tvBandBadge.setVisibility(View.GONE);
            tvStatusBadge.setVisibility(View.GONE);
            if (tvCityBtn != null) tvCityBtn.setVisibility(View.GONE);
            if (tvAutoLogoBtn != null) tvAutoLogoBtn.setVisibility(View.GONE);
            if (btnBatchLogos != null) btnBatchLogos.setVisibility(View.GONE);
            if (btnHomeFavs != null) btnHomeFavs.setVisibility(View.GONE);
            if (btnScanAll != null) btnScanAll.setVisibility(View.GONE);
            if (btnClearStations != null) btnClearStations.setVisibility(View.GONE);

            fmHeroContainer.setVisibility(View.GONE);
            if (paginationBar != null) paginationBar.setVisibility(View.GONE);
            webHeroContainer.setVisibility(View.VISIBLE);
            webCatRow.setVisibility(View.VISIBLE);
            rebuildWebCategoriesBar();
            if (webStations.isEmpty()) {
                loadWebCategoryAsync(activeWebCategory, "");
            } else {
                rebuildWebStationsGrid();
            }
        } else {
            stopWebPlayer();
            activateRadioAudioSource();
            btnModeFm.setBackground(makeRoundedBg("#00D4FF", "#00D4FF", 16, 0));
            btnModeFm.setTextColor(Color.parseColor("#0D1117"));
            btnModeWeb.setBackground(makeRoundedBg("#161B22", "#2EE59D", 16, 1));
            btnModeWeb.setTextColor(Color.parseColor("#2EE59D"));

            tvBandBadge.setVisibility(View.VISIBLE);
            if (!ScreenOrientationHelper.isPortrait(this)) tvStatusBadge.setVisibility(View.VISIBLE);
            if (tvCityBtn != null) tvCityBtn.setVisibility(View.VISIBLE);
            if (tvAutoLogoBtn != null) tvAutoLogoBtn.setVisibility(View.VISIBLE);
            if (btnBatchLogos != null) btnBatchLogos.setVisibility(View.VISIBLE);
            if (btnHomeFavs != null) btnHomeFavs.setVisibility(View.VISIBLE);
            if (btnScanAll != null) btnScanAll.setVisibility(View.VISIBLE);
            if (btnClearStations != null) btnClearStations.setVisibility(View.VISIBLE);

            fmHeroContainer.setVisibility(View.VISIBLE);
            if (paginationBar != null) paginationBar.setVisibility(View.VISIBLE);
            webHeroContainer.setVisibility(View.GONE);
            webCatRow.setVisibility(View.GONE);
            rebuildStationGrid();
            refreshCurrentStationUi(false);
        }
    }

    private void rebuildWebCategoriesBar() {
        webCatRow.removeAllViews();
        final String[][] cats = new String[][]{
                {"fav", "★ Favoritas"},
                {"top", "Top Brasil"},
                {"sertanejo", "Sertanejo"},
                {"poprock", "Pop / Rock"},
                {"noticias", "Notícias"},
                {"flashback", "Flashback"},
                {"gospel", "Gospel"},
                {"esportes", "Esportes"}
        };
        for (int i = 0; i < cats.length; i++) {
            final String id = cats[i][0];
            String label = cats[i][1];
            boolean sel = id.equals(activeWebCategory);
            TextView tv = makePill(label, sel ? "#2EE59D" : "#161B22", sel ? "#0D1117" : "#E6EDF3", 12, true);
            if (!sel) tv.setBackground(makeRoundedBg("#161B22", "#30363D", 14, 1));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            if (i > 0) lp.leftMargin = dp(6);
            tv.setLayoutParams(lp);
            tv.setGravity(Gravity.CENTER);
            tv.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    activeWebCategory = id;
                    rebuildWebCategoriesBar();
                    loadWebCategoryAsync(id, "");
                }
            });
            webCatRow.addView(tv);
        }
    }

    private void loadWebCategoryAsync(final String catId, final String query) {
        // Show curated stations INSTANTLY (0ms) so the grid is never blank, then enrich online!
        if (!"search".equals(catId)) {
            webStations = webRadioManager.getCuratedStationsForCategory(catId);
            rebuildWebStationsGrid();
        } else {
            stationGridContainer.removeAllViews();
        }
        tvListHeader.setText("Web Rádios Brasil (" + webStations.size() + ") — sincronizando catálogo online...");
        bg.execute(new Runnable() {
            @Override public void run() {
                final List<WebRadioManager.WebStation> fetched = webRadioManager.fetchCategoryStations(catId, query);
                uiHandler.post(new Runnable() {
                    @Override public void run() {
                        if (!isOnlineMode) return;
                        if (fetched != null && !fetched.isEmpty()) {
                            webStations = fetched;
                        }
                        rebuildWebStationsGrid();
                        fetchWebLogosInBackground(webStations);
                    }
                });
            }
        });
    }

    private void fetchWebLogosInBackground(final List<WebRadioManager.WebStation> list) {
        bg.execute(new Runnable() {
            @Override public void run() {
                int loaded = 0;
                for (int i = 0; i < Math.min(24, list.size()); i++) {
                    WebRadioManager.WebStation s = list.get(i);
                    if (webRadioManager.getCachedLogoOnly(s) == null && !TextUtils.isEmpty(s.favicon)) {
                        if (webRadioManager.loadOrDownloadLogo(s) != null) {
                            loaded++;
                            if (loaded % 4 == 0) {
                                uiHandler.post(new Runnable() {
                                    @Override public void run() {
                                        if (isOnlineMode) {
                                            rebuildWebStationsGrid();
                                            updateWebHeroUi();
                                        }
                                    }
                                });
                            }
                        }
                    }
                }
                if (loaded > 0) {
                    uiHandler.post(new Runnable() {
                        @Override public void run() {
                            if (isOnlineMode) {
                                rebuildWebStationsGrid();
                                updateWebHeroUi();
                            }
                        }
                    });
                }
            }
        });
    }

    private void rebuildWebStationsGrid() {
        if (!isOnlineMode) return;
        stationGridContainer.removeAllViews();
        int total = webStations.size();
        tvListHeader.setText("Web Rádios Brasil (" + total + ") — toque para ouvir ao vivo • segure para favoritar");

        if (total == 0) {
            TextView emp = new TextView(this);
            emp.setText("Nenhuma rádio encontrada. Verifique a conexão Wi-Fi/4G ou tente outra busca.");
            emp.setTextColor(Color.parseColor("#8B949E"));
            emp.setPadding(dp(12), dp(20), dp(12), dp(12));
            stationGridContainer.addView(emp);
            return;
        }

        int cols = ScreenOrientationHelper.isPortrait(this) ? 2 : 4;
        int rows = (total + cols - 1) / cols;
        for (int r = 0; r < rows; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(76));
            if (r > 0) rlp.topMargin = dp(8);
            row.setLayoutParams(rlp);

            for (int c = 0; c < cols; c++) {
                final int idx = r * cols + c;
                if (idx >= total) {
                    View sp = new View(this);
                    LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                    if (c > 0) slp.leftMargin = dp(8);
                    sp.setLayoutParams(slp);
                    row.addView(sp);
                    continue;
                }

                final WebRadioManager.WebStation st = webStations.get(idx);
                boolean active = (currentWebStation != null && currentWebStation.streamUrl.equals(st.streamUrl));
                boolean fav = webRadioManager.isFavorite(st);
                Bitmap bmp = webRadioManager.getCachedLogoOnly(st);

                LinearLayout card = new LinearLayout(this);
                card.setOrientation(LinearLayout.HORIZONTAL);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setPadding(dp(8), dp(6), dp(8), dp(6));
                card.setBackground(makeRoundedBg(
                        active ? "#0F2D24" : "#161B22",
                        active ? "#2EE59D" : "#26303D",
                        12, active ? 2 : 1));
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (c > 0) clp.leftMargin = dp(8);
                card.setLayoutParams(clp);

                if (bmp != null) {
                    ImageView iv = new ImageView(this);
                    iv.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
                    iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    iv.setImageBitmap(bmp);
                    card.addView(iv);
                } else {
                    TextView bdg = new TextView(this);
                    bdg.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(44)));
                    bdg.setGravity(Gravity.CENTER);
                    bdg.setText("WEB");
                    bdg.setTextColor(Color.parseColor("#2EE59D"));
                    bdg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                    bdg.setTypeface(null, Typeface.BOLD);
                    bdg.setBackground(makeRoundedBg("#0D1117", "#2EE59D", 10, 1));
                    card.addView(bdg);
                }

                LinearLayout tc = new LinearLayout(this);
                tc.setOrientation(LinearLayout.VERTICAL);
                tc.setPadding(dp(8), 0, 0, 0);
                tc.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView t1 = new TextView(this);
                t1.setText((fav ? "★ " : "") + st.name);
                t1.setTextColor(active ? Color.parseColor("#2EE59D") : Color.WHITE);
                t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                t1.setTypeface(null, Typeface.BOLD);
                t1.setSingleLine(true);
                t1.setEllipsize(TextUtils.TruncateAt.END);

                TextView t2 = new TextView(this);
                t2.setText(st.getSubtitle());
                t2.setTextColor(Color.parseColor("#8B949E"));
                t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
                t2.setSingleLine(true);
                t2.setEllipsize(TextUtils.TruncateAt.END);

                tc.addView(t1);
                tc.addView(t2);
                card.addView(tc);

                card.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { playWebStation(st, idx); }
                });
                card.setOnLongClickListener(new View.OnLongClickListener() {
                    @Override public boolean onLongClick(View v) {
                        boolean added = webRadioManager.toggleFavorite(st);
                        Toast.makeText(MainActivity.this, (added ? "Favoritada: " : "Removida: ") + st.name, Toast.LENGTH_SHORT).show();
                        rebuildWebStationsGrid();
                        updateWebHeroUi();
                        return true;
                    }
                });
                row.addView(card);
            }
            stationGridContainer.addView(row);
        }
    }

    private void playWebStation(final WebRadioManager.WebStation st, int idx) {
        if (st == null || TextUtils.isEmpty(st.streamUrl)) return;
        stopWebPlayer();
        activateArmMediaAudioSource();
        requestRadioAudioFocus();

        currentWebStation = st;
        currentWebIndex = idx;
        isWebBuffering = true;
        isWebPlaying = false;
        updateWebHeroUi();
        rebuildWebStationsGrid();

        try {
            webPlayer = new MediaPlayer();
            if (Build.VERSION.SDK_INT >= 21) {
                webPlayer.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build());
            } else {
                webPlayer.setAudioStreamType(AudioManager.STREAM_MUSIC);
            }
            webPlayer.setDataSource(st.streamUrl);
            webPlayer.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override public void onPrepared(MediaPlayer mp) {
                    isWebBuffering = false;
                    isWebPlaying = true;
                    mp.start();
                    updateWebHeroUi();
                }
            });
            webPlayer.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer mp, int what, int extra) {
                    isWebBuffering = false;
                    isWebPlaying = false;
                    tvWebStatus.setText("⚠ Emissora fora do ar agora — tente outra da lista");
                    tvWebStatus.setTextColor(Color.parseColor("#FF7043"));
                    updateWebHeroUi();
                    return true;
                }
            });
            webPlayer.prepareAsync();
        } catch (Exception e) {
            isWebBuffering = false;
            tvWebStatus.setText("Erro ao conectar stream: " + e.getMessage());
            tvWebStatus.setTextColor(Color.parseColor("#FF5252"));
        }
    }

    private void stopWebPlayer() {
        isWebPlaying = false;
        isWebBuffering = false;
        if (webPlayer != null) {
            try { webPlayer.stop(); } catch (Exception ignored) {}
            try { webPlayer.release(); } catch (Exception ignored) {}
            webPlayer = null;
        }
    }

    private void toggleWebPlayPause() {
        if (currentWebStation == null) {
            if (!webStations.isEmpty()) playWebStation(webStations.get(0), 0);
            return;
        }
        if (isWebPlaying || isWebBuffering) {
            stopWebPlayer();
            updateWebHeroUi();
        } else {
            playWebStation(currentWebStation, Math.max(0, currentWebIndex));
        }
    }

    private void stepWebStation(int dir) {
        if (webStations.isEmpty()) return;
        int next = (currentWebIndex < 0) ? 0 : (currentWebIndex + dir + webStations.size()) % webStations.size();
        playWebStation(webStations.get(next), next);
    }

    private void updateWebHeroUi() {
        if (tvWebName == null) return;
        if (currentWebStation == null) {
            tvWebName.setText("Rádio Online Brasil");
            tvWebSub.setText("Toque em qualquer emissora abaixo para ouvir pela internet");
            tvWebStatus.setText("○ Pronto para conectar");
            tvWebStatus.setTextColor(Color.parseColor("#8B9BB4"));
            btnWebPlayPause.setText("▶ Tocar");
            return;
        }
        tvWebName.setText(currentWebStation.name);
        tvWebSub.setText(currentWebStation.getSubtitle());
        if (isWebBuffering) {
            tvWebStatus.setText("◌ Conectando stream ao vivo...");
            tvWebStatus.setTextColor(Color.parseColor("#FF9500"));
            btnWebPlayPause.setText("⏹ Parar");
        } else if (isWebPlaying) {
            tvWebStatus.setText("● AO VIVO — Tocando em streaming HD");
            tvWebStatus.setTextColor(Color.parseColor("#2EE59D"));
            btnWebPlayPause.setText("⏸ Pausar");
        } else {
            tvWebStatus.setText("⏸ Pausado");
            tvWebStatus.setTextColor(Color.parseColor("#8B9BB4"));
            btnWebPlayPause.setText("▶ Tocar");
        }
        boolean fav = webRadioManager.isFavorite(currentWebStation);
        btnWebFav.setText(fav ? "★ Favorita" : "☆ Favoritar");

        Bitmap bmp = webRadioManager.getCachedLogoOnly(currentWebStation);
        if (bmp != null) {
            ivWebLogo.setImageBitmap(bmp);
            ivWebLogo.setVisibility(View.VISIBLE);
            tvWebLogoPlaceholder.setVisibility(View.GONE);
        } else {
            ivWebLogo.setVisibility(View.GONE);
            tvWebLogoPlaceholder.setVisibility(View.VISIBLE);
        }
    }

    private void openWebRadioSearchDialog() {
        final EditText input = new EditText(this);
        input.setHint("Ex: Jovem Pan, Antena 1, CBN, Sertanejo, Goiânia");
        input.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("Buscar Web Rádio no Brasil")
                .setView(input)
                .setPositiveButton("Buscar", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        String q = input.getText().toString().trim();
                        if (!q.isEmpty()) {
                            activeWebCategory = "search";
                            rebuildWebCategoriesBar();
                            loadWebCategoryAsync("search", q);
                        }
                    }
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void updateStatusBadge() {
        if (fytBridge != null && fytBridge.isConnected()) {
            tvStatusBadge.setText(hasStereoSignal ? "FYT/SYU • STEREO" : "FYT/SYU Conectado");
            tvStatusBadge.setBackground(makeRoundedBg("#0F2F24", "#238636", 16, 1));
            tvStatusBadge.setTextColor(Color.parseColor("#3FB950"));
        } else if (isBound && radioFeature != null) {
            tvStatusBadge.setText(hasStereoSignal ? "K4811 • STEREO" : "K4811 Conectado");
            tvStatusBadge.setBackground(makeRoundedBg("#0F2F24", "#238636", 16, 1));
            tvStatusBadge.setTextColor(Color.parseColor("#3FB950"));
        } else {
            tvStatusBadge.setText("Aguardando RadioService");
            tvStatusBadge.setBackground(makeRoundedBg("#2D1B1B", "#6E2D2D", 16, 1));
            tvStatusBadge.setTextColor(Color.parseColor("#F85149"));
        }
    }

    private void updateAutoLogoBadge() {
        if (tvAutoLogoBtn == null) return;
        boolean on = logoManager.isAutoFetchEnabled();
        tvAutoLogoBtn.setText(on ? "Auto-Logo: ON" : "Auto-Logo: OFF");
        tvAutoLogoBtn.setBackground(makeRoundedBg(on ? "#0F2F24" : "#21262D", on ? "#238636" : "#30363D", 16, 1));
        tvAutoLogoBtn.setTextColor(Color.parseColor(on ? "#3FB950" : "#8B949E"));
    }

    private void updateCityBadge() {
        if (tvCityBtn == null) return;
        String c = logoManager.getCity(), s = logoManager.getState();
        String uf = LogoManager.extractBrazilianUf(s);
        String stateShort = !TextUtils.isEmpty(uf) ? uf : s;
        String src = logoManager.getLocationSource();
        String prefix = "IP".equals(src) ? "⚠ " : "📍 ";
        if (!TextUtils.isEmpty(c)) {
            tvCityBtn.setText(prefix + c + (TextUtils.isEmpty(stateShort) ? "" : " - " + stateShort));
        } else if (!TextUtils.isEmpty(stateShort)) {
            tvCityBtn.setText(prefix + stateShort);
        } else {
            tvCityBtn.setText("📍 Definir Cidade");
        }
        if ("IP".equals(src)) {
            tvCityBtn.setBackground(makeRoundedBg("#2E2212", "#FFB74D", 16, 1));
            tvCityBtn.setTextColor(Color.parseColor("#FFB74D"));
        } else {
            tvCityBtn.setBackground(makeRoundedBg("#161B22", "#30363D", 16, 1));
            tvCityBtn.setTextColor(Color.parseColor("#E6EDF3"));
        }
    }

    private void updateToggleButtons() {
        if (btnLoc != null) {
            btnLoc.setBackground(makeRoundedBg(isLocOn ? "#132A3E" : "#21262D", isLocOn ? "#00D4FF" : "#30363D", 10, 1));
            btnLoc.setTextColor(Color.parseColor(isLocOn ? "#00D4FF" : "#9CA3AF"));
        }
        if (btnSt != null) {
            btnSt.setBackground(makeRoundedBg(isStereoOn ? "#132A3E" : "#21262D", isStereoOn ? "#00D4FF" : "#30363D", 10, 1));
            btnSt.setTextColor(Color.parseColor(isStereoOn ? "#00D4FF" : "#9CA3AF"));
        }
    }

    private TextView makePill(String text, String bgHex, String fgHex, int sp, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor(fgHex));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        if (bold) tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(dp(12), dp(6), dp(12), dp(6));
        tv.setBackground(makeRoundedBg(bgHex, bgHex, 16, 0));
        return tv;
    }

    private Button makeControlBtn(String text, String bgHex, String fgHex) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor(fgHex));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTypeface(null, Typeface.BOLD);
        b.setBackground(makeRoundedBg(bgHex, "#30363D", 10, 1));
        b.setPadding(dp(10), dp(4), dp(10), dp(4));
        return b;
    }

    private GradientDrawable makeRoundedBg(String fillHex, String strokeHex, int radiusDp, int strokeDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(fillHex));
        gd.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) gd.setStroke(dp(strokeDp), Color.parseColor(strokeHex));
        return gd;
    }

    private void addMarginStart(View v, int dpVal) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(dpVal);
        v.setLayoutParams(lp);
    }

    private void openRadioMoreToolsModal() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(Color.parseColor("#0D1117"));
        box.setPadding(dp(16), dp(14), dp(16), dp(14));

        TextView ttl = new TextView(this);
        ttl.setText("☰ MAIS FUNÇÕES — REGISCAR RÁDIO");
        ttl.setTextColor(Color.parseColor("#00D4FF"));
        ttl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        ttl.setTypeface(null, Typeface.BOLD);
        ttl.setPadding(0, 0, 0, dp(12));
        box.addView(ttl);

        final AlertDialog[] dlgRef = new AlertDialog[1];
        boolean autoOn = logoManager != null && logoManager.isAutoFetchEnabled();
        String cityStr = logoManager != null && !TextUtils.isEmpty(logoManager.getCity()) ? logoManager.getCity() : "Auto";
        int favCnt = presetStore != null ? presetStore.loadHomeFavorites().size() : 0;
        int perPg = presetStore != null ? presetStore.getStationsPerPage() : 6;

        final Object[][] items = new Object[][]{
                {"📍 Cidade: " + cityStr, "#E6EDF3", new Runnable() { @Override public void run() { openCityDialog(); } }},
                {autoOn ? "🎨 Auto-Logo: LIGADO" : "🎨 Auto-Logo: DESLIG.", autoOn ? "#3FB950" : "#8B949E", new Runnable() { @Override public void run() {
                    logoManager.setAutoFetchEnabled(!logoManager.isAutoFetchEnabled());
                    Toast.makeText(MainActivity.this, logoManager.isAutoFetchEnabled() ? "Auto-Logo LIGADO" : "Auto-Logo DESLIGADO", Toast.LENGTH_SHORT).show();
                } }},
                {"🖼 Baixar Todas Logos", "#58A6FF", new Runnable() { @Override public void run() {
                    batchDownloadLogosForList(new ArrayList<>(stationList), isAmBand(currentBand));
                } }},
                {"★ Home (" + favCnt + "/6)", "#FFB74D", new Runnable() { @Override public void run() { openHomeFavoritesDialog(); } }},
                {"📑 Rádios/Pág (" + perPg + ")", "#00D4FF", new Runnable() { @Override public void run() { openPageSizePickerDialog(); } }},
                {"↕ Lista de Ordem", "#FFB74D", new Runnable() { @Override public void run() { openOrderManagerDialog(); } }},
                {"💾 Backup / Restaurar", "#2EE59D", new Runnable() { @Override public void run() { openBackupRestoreDialog(); } }},
                {"🗑 Apagar Rádios", "#F85149", new Runnable() { @Override public void run() { confirmClearAllStationsDialog(); } }},
                {"⬆ Atualizações", "#00D4FF", new Runnable() { @Override public void run() { openUpdatesDialog(); } }}
        };

        for (int r = 0; r < 3; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(66));
            if (r > 0) rlp.topMargin = dp(8);
            row.setLayoutParams(rlp);
            for (int c = 0; c < 3; c++) {
                int idx = r * 3 + c;
                final String lbl = (String) items[idx][0];
                final String fg = (String) items[idx][1];
                final Runnable act = (Runnable) items[idx][2];
                Button b = makeControlBtn(lbl, "#161B22", fg);
                b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (c > 0) blp.leftMargin = dp(8);
                b.setLayoutParams(blp);
                b.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        act.run();
                    }
                });
                row.addView(b);
            }
            box.addView(row);
        }

        dlgRef[0] = new AlertDialog.Builder(this)
                .setView(box)
                .setNegativeButton("Fechar", null)
                .show();
    }

    private void openRadioDriveSafeOptionsDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(Color.parseColor("#0D1117"));
        box.setPadding(dp(16), dp(14), dp(16), dp(14));

        TextView ttl = new TextView(this);
        ttl.setText("⚙ SINTONIA & OPÇÕES — NAVRADIO EDITION");
        ttl.setTextColor(Color.parseColor("#00D4FF"));
        ttl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        ttl.setTypeface(null, Typeface.BOLD);
        ttl.setPadding(0, 0, 0, dp(12));
        box.addView(ttl);

        final AlertDialog[] dlgRef = new AlertDialog[1];
        int curPerPage = presetStore != null ? presetStore.getStationsPerPage() : 6;
        final Object[][] items = new Object[][]{
                {"📻 Trocar Banda (FM / AM)", "#FF9500", new Runnable() { @Override public void run() { doChangeBand(); } }},
                {"📑 Rádios p/ Página (" + curPerPage + " / pág)", "#00D4FF", new Runnable() { @Override public void run() { openPageSizePickerDialog(); } }},
                {"↕ Organizar Ordem das Rádios", "#FFB74D", new Runnable() { @Override public void run() { openOrderManagerDialog(); } }},
                {"🔢 Digitar Frequência (Teclado)", "#2EE59D", new Runnable() { @Override public void run() { openDirectFrequencyKeypad(); } }},
                {isLocOn ? "📡 LOC (Local): LIGADO" : "📡 LOC (Local): DESLIGADO", isLocOn ? "#2EE59D" : "#E6EDF3", new Runnable() { @Override public void run() {
                    isLocOn = !isLocOn;
                    if (fytBridge != null && fytBridge.isConnected()) fytBridge.setLoc(isLocOn);
                    else if (radioFeature != null) { try { radioFeature.setNearOn(isLocOn); } catch (Exception ignored) {} }
                    Toast.makeText(MainActivity.this, isLocOn ? "LOC ligado" : "LOC desligado", Toast.LENGTH_SHORT).show();
                } }},
                {isStereoOn ? "🎧 ST (Estéreo): LIGADO" : "🎧 ST (Estéreo): MONO", isStereoOn ? "#00D4FF" : "#E6EDF3", new Runnable() { @Override public void run() {
                    isStereoOn = !isStereoOn;
                    if (fytBridge != null && fytBridge.isConnected()) fytBridge.setStereo(isStereoOn);
                    else if (radioFeature != null) { try { radioFeature.setStreroOn(isStereoOn); } catch (Exception ignored) {} }
                    Toast.makeText(MainActivity.this, isStereoOn ? "Estéreo ligado" : "Modo Mono", Toast.LENGTH_SHORT).show();
                } }},
                {"★ 6 Favoritas da Tela Principal", "#FFB74D", new Runnable() { @Override public void run() { openHomeFavoritesDialog(); } }},
                {"💾 Backup / Restaurar Rádios", "#58A6FF", new Runnable() { @Override public void run() { openBackupRestoreDialog(); } }}
        };

        for (int r = 0; r < 4; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64));
            if (r > 0) rlp.topMargin = dp(8);
            row.setLayoutParams(rlp);
            for (int c = 0; c < 2; c++) {
                int idx = r * 2 + c;
                final String lbl = (String) items[idx][0];
                final String fg = (String) items[idx][1];
                final Runnable act = (Runnable) items[idx][2];
                Button b = makeControlBtn(lbl, "#161B22", fg);
                b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (c > 0) blp.leftMargin = dp(10);
                b.setLayoutParams(blp);
                b.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        act.run();
                    }
                });
                row.addView(b);
            }
            box.addView(row);
        }

        dlgRef[0] = new AlertDialog.Builder(this)
                .setView(box)
                .setNegativeButton("Fechar", null)
                .show();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_MODERATE) {
            if (logoManager != null) logoManager.clearMemoryCache();
            if (webRadioManager != null) webRadioManager.clearMemoryCache();
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        if (logoManager != null) logoManager.clearMemoryCache();
        if (webRadioManager != null) webRadioManager.clearMemoryCache();
    }

    private int dp(int val) { return Math.round(val * getResources().getDisplayMetrics().density); }
}
