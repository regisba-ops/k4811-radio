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
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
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
    private static final String[] BAND_NAMES = new String[]{"FM1", "FM2", "FM3", "AM1", "AM2"};

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newFixedThreadPool(3);

    private LogoManager logoManager;
    private PresetStore presetStore;
    private UpdateManager updateManager;
    private RadioFeature radioFeature;
    private boolean isBound = false;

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
    private String lastAutoFetchKey = "";

    // Dynamic station list (unlimited stations!)
    private List<String> stationList = new ArrayList<>();
    private final List<LinearLayout> stationCards = new ArrayList<>();

    // Full Auto-Scan state
    private boolean isFullScanning = false;
    private boolean scanBandIsAm = false;
    private boolean sawScanActiveState = false;
    private final Set<String> scannedStations = new LinkedHashSet<>();
    private Runnable scanFinishTimeoutRunnable;
    private Runnable scanIdleFinishRunnable;

    // UI elements
    private TextView tvBandBadge, tvStatusBadge, tvCityBtn, tvAutoLogoBtn, btnScanAll;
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
                    tvRdsText.setText(currentRdsRt.isEmpty() ? "Aguardando RDS / Toque na logo para buscar online" : currentRdsRt);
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
                    tvRdsText.setText(currentRdsRt);
                }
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
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        logoManager = new LogoManager(this);
        presetStore = new PresetStore(this);
        updateManager = new UpdateManager(this);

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
    }

    @Override
    protected void onResume() {
        super.onResume();
        activateRadioAudioSource();
        requestRadioAudioFocus();
        if (radioFeature != null) {
            try { radioFeature.setRadioBackServiceOn(true); } catch (Exception ignored) {}
        }
    }

    private void activateRadioAudioSource() {
        try {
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
            if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                }, 101);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        loadStationsForCurrentBand();
        refreshCurrentStationUi(false);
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
        registerReceiver(nwdBroadcastReceiver, f);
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
        rebuildStationGrid();
    }

    // ---- FULL AUTO-SCAN + AUTOMATIC LOGOS ----
    private void toggleFullScanAndLogos() {
        if (isFullScanning) {
            finishFullScan(true);
            return;
        }
        if (radioFeature == null) {
            Toast.makeText(this, "Aguardando conexão com o RadioService K4811...", Toast.LENGTH_SHORT).show();
            return;
        }
        isFullScanning = true;
        scanBandIsAm = isAmBand(currentBand);
        sawScanActiveState = false;
        scannedStations.clear();
        updateScanButtonUi();

        tvLogoHint.setText("Iniciando busca automática de todas as emissoras " + (scanBandIsAm ? "AM" : "FM") + "...");
        Toast.makeText(this, "Buscando todas as rádios disponíveis agora...", Toast.LENGTH_SHORT).show();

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

        // Replace current band's list with all found stations and save!
        stationList = finalFound;
        presetStore.saveStationList(scanBandIsAm, stationList);
        rebuildStationGrid();

        // Tune to the first found station immediately
        tuneToDisplayFreq(stationList.get(0));

        // Automatically download photos/logos for ALL found stations!
        tvLogoHint.setText("Encontradas " + stationList.size() + " rádios! Baixando fotos pela internet...");
        Toast.makeText(this, "Encontradas " + stationList.size() + " rádios! Baixando logomarcas...", Toast.LENGTH_LONG).show();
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
            tvLogoPlaceholder.setText(freqDisp + "\n" + (am ? "AM" : "FM"));
            tvLogoPlaceholder.setVisibility(View.VISIBLE);
            if (allowAutoFetch && !isFullScanning && logoManager.isAutoFetchEnabled() && !key.equals(lastAutoFetchKey)) {
                lastAutoFetchKey = key;
                triggerAutoLogoFetch(am, freqDisp, currentRdsPs, key);
            } else if (!isFullScanning) {
                tvLogoHint.setText("Sem logo salva • Toque na foto para buscar online");
            }
        }
        highlightActiveStation(freqDisp);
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
        Toast.makeText(this, "Buscando emissoras para " + freqDisp + " na internet...", Toast.LENGTH_SHORT).show();
        tvLogoHint.setText("Pesquisando emissoras para " + freqDisp + "...");

        bg.execute(new Runnable() {
            @Override
            public void run() {
                final List<LogoManager.StationCandidate> candidates = logoManager.searchCandidatesOnline(am, freqDisp, rdsHint);
                int maxLoad = Math.min(8, candidates.size());
                for (int i = 0; i < maxLoad; i++) {
                    candidates.get(i).preview = logoManager.downloadBitmap(candidates.get(i).favicon);
                }
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        showCandidateDialog(key, freqDisp, candidates);
                    }
                });
            }
        });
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
        for (int i = 0; i < Math.min(8, candidates.size()); i++) {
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
        input.setHint("Ex: Jovem Pan, CBN, Antena 1, Interativa");
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        new AlertDialog.Builder(this)
                .setTitle("Buscar emissora por nome (" + freqDisp + ")")
                .setView(input)
                .setPositiveButton("Buscar", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        final String q = input.getText().toString().trim();
                        if (q.isEmpty()) return;
                        bg.execute(new Runnable() {
                            @Override
                            public void run() {
                                final List<LogoManager.StationCandidate> candidates =
                                        logoManager.searchCandidatesOnline(isAmBand(currentBand), freqDisp, q);
                                for (int i = 0; i < Math.min(8, candidates.size()); i++) {
                                    candidates.get(i).preview = logoManager.downloadBitmap(candidates.get(i).favicon);
                                }
                                uiHandler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        showCandidateDialog(key, freqDisp, candidates);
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

        final EditText etCity = new EditText(this);
        etCity.setHint("Cidade (ex: Goiânia, São Paulo)");
        etCity.setText(logoManager.getCity());
        final EditText etState = new EditText(this);
        etState.setHint("Estado (ex: Goiás, São Paulo)");
        etState.setText(logoManager.getState());
        box.addView(etCity);
        box.addView(etState);

        new AlertDialog.Builder(this)
                .setTitle("Sua Cidade / Estado (para priorizar logos locais)")
                .setView(box)
                .setPositiveButton("Salvar", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        logoManager.setLocation(etCity.getText().toString(), etState.getText().toString());
                        updateCityBadge();
                        lastAutoFetchKey = "";
                        Toast.makeText(MainActivity.this, "Localização salva!", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Cancelar", null)
                .show();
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

    private void openStationOptionsDialog(final int idx) {
        if (idx < 0 || idx >= stationList.size()) return;
        final String freqDisp = stationList.get(idx);
        final boolean am = isAmBand(currentBand);
        final String key = LogoManager.makeKey(am, freqDisp);
        String[] opts = new String[]{
                "Trocar logomarca pela internet",
                "Substituir pela frequência atual (" + formatFreq(am, currentFreqRaw) + ")",
                "Remover " + freqDisp + " da lista"
        };
        new AlertDialog.Builder(this)
                .setTitle("Emissora " + freqDisp + (am ? " kHz" : " MHz"))
                .setItems(opts, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (which == 0) {
                            openOnlineLogoPicker(am, freqDisp, logoManager.getSavedStationName(key));
                        } else if (which == 1) {
                            String curDisp = formatFreq(am, currentFreqRaw);
                            stationList.set(idx, curDisp);
                            presetStore.saveStationList(am, stationList);
                            stationList = presetStore.loadStationList(am);
                            rebuildStationGrid();
                            Toast.makeText(MainActivity.this, "Atualizado para " + curDisp, Toast.LENGTH_SHORT).show();
                        } else if (which == 2) {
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
        if (radioFeature != null) {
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
        if (radioFeature != null) {
            try { radioFeature.setCurrentFrequency(next, currentBand, 0); } catch (Exception ignored) {}
        }
        refreshCurrentStationUi(true);
    }

    private void doSeek(boolean up) {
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
        if (radioFeature != null) {
            try { radioFeature.changeBand(); return; } catch (Exception ignored) {}
        }
        currentBand = (byte) ((currentBand + 1) % BAND_NAMES.length);
        loadStationsForCurrentBand();
        refreshCurrentStationUi(true);
    }

    // ---- UI Construction ----
    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0D1117"));
        root.setPadding(dp(16), dp(10), dp(16), dp(10));

        // 1. TOP BAR
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        tvBandBadge = makePill("FM1", "#00D4FF", "#0D1117", 14, true);
        tvBandBadge.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doChangeBand(); }
        });
        topBar.addView(tvBandBadge);

        tvStatusBadge = makePill("Conectando K4811...", "#1F2937", "#9CA3AF", 12, false);
        addMarginStart(tvStatusBadge, 8);
        topBar.addView(tvStatusBadge);

        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
        topBar.addView(spacer);

        tvCityBtn = makePill("Cidade: Auto", "#161B22", "#E6EDF3", 12, false);
        tvCityBtn.setBackground(makeRoundedBg("#161B22", "#30363D", 16, 1));
        tvCityBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openCityDialog(); }
        });
        topBar.addView(tvCityBtn);

        tvAutoLogoBtn = makePill("Auto-Logo: ON", "#0F2F24", "#3FB950", 12, true);
        addMarginStart(tvAutoLogoBtn, 8);
        tvAutoLogoBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                logoManager.setAutoFetchEnabled(!logoManager.isAutoFetchEnabled());
                updateAutoLogoBadge();
            }
        });
        topBar.addView(tvAutoLogoBtn);

        TextView btnBatchLogos = makePill("Baixar Fotos", "#1C2541", "#58A6FF", 12, true);
        addMarginStart(btnBatchLogos, 8);
        btnBatchLogos.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                batchDownloadLogosForList(new ArrayList<>(stationList), isAmBand(currentBand));
            }
        });
        topBar.addView(btnBatchLogos);

        // NEW PROMINENT BUTTON: Full Auto-Scan + Automatic Logos!
        btnScanAll = makePill("Escanear Rádios + Fotos", "#FF9500", "#0D1117", 13, true);
        addMarginStart(btnScanAll, 8);
        btnScanAll.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleFullScanAndLogos(); }
        });
        topBar.addView(btnScanAll);

        TextView btnOta = makePill("Atualizações", "#162436", "#00D4FF", 12, true);
        addMarginStart(btnOta, 8);
        btnOta.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openUpdatesDialog(); }
        });
        topBar.addView(btnOta);

        root.addView(topBar);

        // 2. CENTER HERO CARD
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setPadding(dp(16), dp(10), dp(16), dp(10));
        hero.setBackground(makeRoundedBg("#161B22", "#26303D", 16, 2));
        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        heroLp.topMargin = dp(8);
        heroLp.bottomMargin = dp(6);
        hero.setLayoutParams(heroLp);

        FrameLayout logoBox = new FrameLayout(this);
        logoBox.setLayoutParams(new LinearLayout.LayoutParams(dp(150), dp(150)));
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
        tvLogoPlaceholder.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        tvLogoPlaceholder.setTypeface(null, Typeface.BOLD);
        logoBox.addView(tvLogoPlaceholder);
        hero.addView(logoBox);

        LinearLayout rightCol = new LinearLayout(this);
        rightCol.setOrientation(LinearLayout.VERTICAL);
        rightCol.setPadding(dp(18), 0, 0, 0);
        rightCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        rightCol.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout freqRow = new LinearLayout(this);
        freqRow.setOrientation(LinearLayout.HORIZONTAL);
        freqRow.setGravity(Gravity.BOTTOM);

        tvFreqValue = new TextView(this);
        tvFreqValue.setText("106.7");
        tvFreqValue.setTextColor(Color.WHITE);
        tvFreqValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 46);
        tvFreqValue.setTypeface(Typeface.DEFAULT_BOLD);
        freqRow.addView(tvFreqValue);

        tvFreqUnit = new TextView(this);
        tvFreqUnit.setText("MHz");
        tvFreqUnit.setTextColor(Color.parseColor("#00D4FF"));
        tvFreqUnit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        tvFreqUnit.setTypeface(null, Typeface.BOLD);
        tvFreqUnit.setPadding(dp(8), 0, 0, dp(6));
        freqRow.addView(tvFreqUnit);

        View freqSpacer = new View(this);
        freqSpacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
        freqRow.addView(freqSpacer);

        Button btnSaveCur = makeControlBtn("+ Salvar", "#0F2F24", "#3FB950");
        btnSaveCur.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { addCurrentStationToList(); }
        });
        freqRow.addView(btnSaveCur);

        Button btnPickLogo = makeControlBtn("Trocar Logo", "#1C2541", "#58A6FF");
        LinearLayout.LayoutParams plLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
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
        tvRdsText.setText("Aguardando RDS...");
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

        Button bSeekDown = makeControlBtn("<< Seek", "#21262D", "#FFFFFF");
        bSeekDown.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { doSeek(false); } });

        Button bStepDown = makeControlBtn("- 0.1", "#21262D", "#00D4FF");
        bStepDown.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { stepFrequency(-1); } });

        Button bStepUp = makeControlBtn("+ 0.1", "#21262D", "#00D4FF");
        bStepUp.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { stepFrequency(1); } });

        Button bSeekUp = makeControlBtn("Seek >>", "#21262D", "#FFFFFF");
        bSeekUp.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { doSeek(true); } });

        Button bBand = makeControlBtn("Banda", "#21262D", "#FF9500");
        bBand.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { doChangeBand(); } });

        btnLoc = makeControlBtn("LOC", "#21262D", "#9CA3AF");
        btnLoc.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                isLocOn = !isLocOn;
                if (radioFeature != null) { try { radioFeature.setNearOn(isLocOn); } catch (Exception ignored) {} }
                updateToggleButtons();
            }
        });

        btnSt = makeControlBtn("ST", "#21262D", "#9CA3AF");
        btnSt.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                isStereoOn = !isStereoOn;
                if (radioFeature != null) { try { radioFeature.setStreroOn(isStereoOn); } catch (Exception ignored) {} }
                updateToggleButtons();
            }
        });

        Button[] ctrls = new Button[]{bSeekDown, bStepDown, bStepUp, bSeekUp, bBand, btnLoc, btnSt};
        for (int i = 0; i < ctrls.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(42), 1f);
            if (i > 0) lp.leftMargin = dp(6);
            ctrls[i].setLayoutParams(lp);
            ctrlRow.addView(ctrls[i]);
        }
        rightCol.addView(ctrlRow);
        hero.addView(rightCol);
        root.addView(hero);

        // 3. SCROLLABLE STATIONS HEADER + DYNAMIC GRID (supports 6, 12, 18, 24, 30+ stations!)
        tvListHeader = new TextView(this);
        tvListHeader.setTextColor(Color.parseColor("#8B949E"));
        tvListHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvListHeader.setPadding(dp(4), 0, dp(4), dp(4));
        root.addView(tvListHeader);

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
    }

    private void rebuildStationGrid() {
        stationGridContainer.removeAllViews();
        stationCards.clear();
        boolean am = isAmBand(currentBand);
        String curDisp = formatFreq(am, currentFreqRaw);
        int total = stationList.size();
        tvListHeader.setText("Emissoras " + (am ? "AM" : "FM") + " (" + total
                + ") — toque para sintonizar • segure para trocar logo ou remover");

        int rows = (total + GRID_COLS - 1) / GRID_COLS;
        for (int row = 0; row < rows; row++) {
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(76));
            if (row > 0) rlp.topMargin = dp(8);
            r.setLayoutParams(rlp);

            for (int col = 0; col < GRID_COLS; col++) {
                final int idx = row * GRID_COLS + col;
                if (idx >= total) {
                    View empty = new View(this);
                    LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                    if (col > 0) elp.leftMargin = dp(8);
                    empty.setLayoutParams(elp);
                    r.addView(empty);
                    continue;
                }

                final String freqDisp = stationList.get(idx);
                String key = LogoManager.makeKey(am, freqDisp);
                String name = logoManager.getSavedStationName(key);
                Bitmap bmp = logoManager.loadLocalLogo(key);
                boolean active = curDisp.equals(freqDisp);

                LinearLayout card = new LinearLayout(this);
                card.setOrientation(LinearLayout.HORIZONTAL);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setPadding(dp(8), dp(6), dp(8), dp(6));
                card.setBackground(makeRoundedBg(
                        active ? "#132A3E" : "#161B22",
                        active ? "#00D4FF" : "#26303D",
                        12, active ? 2 : 1));
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (col > 0) clp.leftMargin = dp(8);
                card.setLayoutParams(clp);

                if (bmp != null) {
                    ImageView icon = new ImageView(this);
                    icon.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
                    icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    icon.setImageBitmap(bmp);
                    card.addView(icon);
                }

                LinearLayout txtCol = new LinearLayout(this);
                txtCol.setOrientation(LinearLayout.VERTICAL);
                txtCol.setPadding(bmp != null ? dp(8) : dp(4), 0, 0, 0);
                txtCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView tf = new TextView(this);
                tf.setText(freqDisp);
                tf.setTextColor(Color.WHITE);
                tf.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                tf.setTypeface(null, Typeface.BOLD);
                tf.setSingleLine(true);

                TextView tn = new TextView(this);
                tn.setText(TextUtils.isEmpty(name) ? (am ? "AM" : "FM") : name);
                tn.setTextColor(Color.parseColor("#8B949E"));
                tn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                tn.setSingleLine(true);
                tn.setEllipsize(TextUtils.TruncateAt.END);

                txtCol.addView(tf);
                txtCol.addView(tn);
                card.addView(txtCol);

                card.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { tuneToDisplayFreq(freqDisp); }
                });
                card.setOnLongClickListener(new View.OnLongClickListener() {
                    @Override public boolean onLongClick(View v) { openStationOptionsDialog(idx); return true; }
                });

                stationCards.add(card);
                r.addView(card);
            }
            stationGridContainer.addView(r);
        }
    }

    private void highlightActiveStation(String curDisp) {
        int n = Math.min(stationList.size(), stationCards.size());
        for (int i = 0; i < n; i++) {
            boolean active = curDisp.equals(stationList.get(i));
            stationCards.get(i).setBackground(makeRoundedBg(
                    active ? "#132A3E" : "#161B22",
                    active ? "#00D4FF" : "#26303D",
                    12, active ? 2 : 1));
        }
    }

    private void updateScanButtonUi() {
        if (btnScanAll == null) return;
        if (isFullScanning) {
            btnScanAll.setText("Parar Busca...");
            btnScanAll.setBackground(makeRoundedBg("#DA3633", "#F85149", 16, 1));
            btnScanAll.setTextColor(Color.WHITE);
        } else {
            btnScanAll.setText("Escanear Rádios + Fotos");
            btnScanAll.setBackground(makeRoundedBg("#FF9500", "#FF9500", 16, 0));
            btnScanAll.setTextColor(Color.parseColor("#0D1117"));
        }
    }

    private void updateStatusBadge() {
        if (isBound && radioFeature != null) {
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
        boolean on = logoManager.isAutoFetchEnabled();
        tvAutoLogoBtn.setText(on ? "Auto-Logo: ON" : "Auto-Logo: OFF");
        tvAutoLogoBtn.setBackground(makeRoundedBg(on ? "#0F2F24" : "#21262D", on ? "#238636" : "#30363D", 16, 1));
        tvAutoLogoBtn.setTextColor(Color.parseColor(on ? "#3FB950" : "#8B949E"));
    }

    private void updateCityBadge() {
        String c = logoManager.getCity(), s = logoManager.getState();
        if (!TextUtils.isEmpty(c)) {
            tvCityBtn.setText(c + (TextUtils.isEmpty(s) ? "" : " - " + s));
        } else if (!TextUtils.isEmpty(s)) {
            tvCityBtn.setText(s);
        } else {
            tvCityBtn.setText("Definir Cidade");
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

    private int dp(int val) { return Math.round(val * getResources().getDisplayMetrics().density); }
}
