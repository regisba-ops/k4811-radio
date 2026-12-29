package com.lelong.k4811.radio;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Rich Interactive Radio Logo Picker:
 * - Shows ALL logos found on the internet for the station + session online catalog
 * - Live filter by name (TextWatcher) + on-demand online search by any custom name
 * - Two browse modes:
 *     1) Grid ("Ver Todas") showing all matching logos at once
 *     2) One-by-One Carousel ("Passar 1 a 1") with large preview, light/dark backdrop toggle, Prev/Next buttons
 * - Direct button to pick any local image from the head unit's internal storage, SD card, USB drive or Android Gallery
 */
public class LogoPickerDialog {

    public interface OnLogoChosenListener {
        void onLogoSaved(String key, Bitmap bitmap, String stationName);
        void onRequestSystemGallery(String key, String freqDisp, String currentName);
    }

    private final Activity activity;
    private final LogoManager logoManager;
    private final boolean isAm;
    private final String freqDisp;
    private final String key;
    private final String initialName;
    private final OnLogoChosenListener listener;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    private final List<LogoManager.StationCandidate> allLoaded = new ArrayList<>();
    private final List<LogoManager.StationCandidate> filtered = new ArrayList<>();
    private final Set<String> loadedKeys = new LinkedHashSet<>();

    private boolean isOneByOneMode = false;
    private boolean lightPreviewBg = false;
    private int carouselIndex = 0;
    private int selectedGridIndex = -1;
    private String currentFilter = "";

    private AlertDialog dialog;
    private EditText etSearchFilter;
    private Button btnModeGrid, btnModeSingle, btnBrowseDevice, btnMoreBr;
    private ProgressBar pbLoading;
    private TextView tvStatus;
    private ScrollView gridScroll;
    private LinearLayout gridContainer;
    private LinearLayout singleContainer;
    private FrameLayout singleImgBox;
    private ImageView ivSingle;
    private TextView tvSingleCounter, tvSingleName, tvSingleMeta;
    private Button btnPrev, btnNext, btnUseSingle, btnToggleBg;
    private LinearLayout gridActionBar;
    private ImageView ivGridSelPrev;
    private TextView tvGridSelName;
    private Button btnUseGridSel;

    public LogoPickerDialog(Activity activity, LogoManager logoManager,
                            boolean isAm, String freqDisp, String initialName,
                            OnLogoChosenListener listener) {
        this.activity = activity;
        this.logoManager = logoManager;
        this.isAm = isAm;
        this.freqDisp = freqDisp;
        this.key = LogoManager.makeKey(isAm, freqDisp);
        this.initialName = initialName == null ? "" : initialName.trim();
        this.listener = listener;
    }

    public void show() {
        boolean isPort = ScreenOrientationHelper.isPortrait(activity);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0D1117"));
        root.setPadding(dp(14), dp(10), dp(14), dp(10));

        // 1. Filter / Online Search Row
        LinearLayout searchRow = new LinearLayout(activity);
        searchRow.setOrientation(isPort ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams srlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srlp.bottomMargin = dp(8);
        searchRow.setLayoutParams(srlp);

        etSearchFilter = new EditText(activity);
        etSearchFilter.setHint("Filtrar logos por nome ou digitar rádio para pesquisar online...");
        etSearchFilter.setTextColor(Color.WHITE);
        etSearchFilter.setHintTextColor(Color.parseColor("#6E7681"));
        etSearchFilter.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        etSearchFilter.setSingleLine(true);
        etSearchFilter.setPadding(dp(12), dp(8), dp(12), dp(8));
        etSearchFilter.setBackground(makeRoundedBg("#161B22", "#30363D", 10, 1));
        etSearchFilter.setLayoutParams(isPort
                ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42))
                : new LinearLayout.LayoutParams(0, dp(42), 1f));
        etSearchFilter.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                currentFilter = s == null ? "" : s.toString().trim();
                applyFilterAndRender();
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        searchRow.addView(etSearchFilter);

        LinearLayout searchBtns = new LinearLayout(activity);
        searchBtns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(
                isPort ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT, dp(42));
        if (isPort) sblp.topMargin = dp(6);
        else sblp.leftMargin = dp(8);
        searchBtns.setLayoutParams(sblp);

        Button btnSearchWeb = makeBtn("🔍 Buscar Online", "#00D4FF", "#0D1117");
        btnSearchWeb.setLayoutParams(isPort
                ? new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.1f)
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        btnSearchWeb.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String q = etSearchFilter.getText().toString().trim();
                if (q.length() < 2) {
                    Toast.makeText(activity, "Digite o nome da rádio para buscar na internet!", Toast.LENGTH_SHORT).show();
                    return;
                }
                searchOnlineByCustomName(q);
            }
        });
        searchBtns.addView(btnSearchWeb);

        Button btnClearFilter = makeBtn("Limpar", "#21262D", "#E6EDF3");
        LinearLayout.LayoutParams cflp = isPort
                ? new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.7f)
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
        cflp.leftMargin = dp(6);
        btnClearFilter.setLayoutParams(cflp);
        btnClearFilter.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                etSearchFilter.setText("");
            }
        });
        searchBtns.addView(btnClearFilter);
        searchRow.addView(searchBtns);
        root.addView(searchRow);

        // 2. Mode Switch + Device Storage Browser Bar (scrollable so never clips!)
        HorizontalScrollView barScroll = new HorizontalScrollView(activity);
        barScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout.LayoutParams bslp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bslp.bottomMargin = dp(6);
        barScroll.setLayoutParams(bslp);

        LinearLayout modeRow = new LinearLayout(activity);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        modeRow.setGravity(Gravity.CENTER_VERTICAL);

        btnModeGrid = makeBtn("⊞ Ver Todas", "#00D4FF", "#0D1117");
        btnModeGrid.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)));
        btnModeGrid.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                isOneByOneMode = false;
                updateModeButtons();
                renderActiveView();
            }
        });
        modeRow.addView(btnModeGrid);

        btnModeSingle = makeBtn("◀ ▶ Passar 1 a 1", "#161B22", "#E6EDF3");
        LinearLayout.LayoutParams mslp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38));
        mslp.leftMargin = dp(6);
        btnModeSingle.setLayoutParams(mslp);
        btnModeSingle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                isOneByOneMode = true;
                if (selectedGridIndex >= 0 && selectedGridIndex < filtered.size()) {
                    carouselIndex = selectedGridIndex;
                }
                updateModeButtons();
                renderActiveView();
            }
        });
        modeRow.addView(btnModeSingle);

        btnBrowseDevice = makeBtn("📁 Imagem da Central / SD / USB", "#0F2F24", "#2EE59D");
        LinearLayout.LayoutParams bdlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38));
        bdlp.leftMargin = dp(8);
        btnBrowseDevice.setLayoutParams(bdlp);
        btnBrowseDevice.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                openLocalDeviceBrowser();
            }
        });
        modeRow.addView(btnBrowseDevice);

        btnMoreBr = makeBtn("🌐 + Rádios da Região", "#1C2541", "#58A6FF");
        LinearLayout.LayoutParams mblp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38));
        mblp.leftMargin = dp(8);
        btnMoreBr.setLayoutParams(mblp);
        btnMoreBr.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                loadRegionalCatalogMore();
            }
        });
        modeRow.addView(btnMoreBr);

        barScroll.addView(modeRow);
        root.addView(barScroll);

        // 3. Status + Loading Bar
        LinearLayout statusRow = new LinearLayout(activity);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.bottomMargin = dp(6);
        statusRow.setLayoutParams(stlp);

        pbLoading = new ProgressBar(activity, null, android.R.attr.progressBarStyleSmall);
        LinearLayout.LayoutParams pblp = new LinearLayout.LayoutParams(dp(20), dp(20));
        pblp.rightMargin = dp(8);
        pbLoading.setLayoutParams(pblp);
        statusRow.addView(pbLoading);

        tvStatus = new TextView(activity);
        tvStatus.setText("Pesquisando logomarcas na internet para " + freqDisp + "...");
        tvStatus.setTextColor(Color.parseColor("#00D4FF"));
        tvStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvStatus.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        statusRow.addView(tvStatus);
        root.addView(statusRow);

        // 4A. GRID VIEW ("Ver Todas")
        int bodyHeight = isPort ? dp(370) : dp(270);
        gridScroll = new ScrollView(activity);
        gridScroll.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, bodyHeight));
        gridScroll.setBackground(makeRoundedBg("#11161E", "#26303D", 10, 1));

        gridContainer = new LinearLayout(activity);
        gridContainer.setOrientation(LinearLayout.VERTICAL);
        gridContainer.setPadding(dp(8), dp(8), dp(8), dp(8));
        gridScroll.addView(gridContainer);
        root.addView(gridScroll);

        // Grid bottom confirm bar
        gridActionBar = new LinearLayout(activity);
        gridActionBar.setOrientation(LinearLayout.HORIZONTAL);
        gridActionBar.setGravity(Gravity.CENTER_VERTICAL);
        gridActionBar.setPadding(dp(10), dp(6), dp(10), dp(6));
        gridActionBar.setBackground(makeRoundedBg("#132A3E", "#00D4FF", 10, 2));
        LinearLayout.LayoutParams galp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        galp.topMargin = dp(8);
        gridActionBar.setLayoutParams(galp);
        gridActionBar.setVisibility(View.GONE);

        ivGridSelPrev = new ImageView(activity);
        ivGridSelPrev.setLayoutParams(new LinearLayout.LayoutParams(dp(52), dp(52)));
        ivGridSelPrev.setScaleType(ImageView.ScaleType.FIT_CENTER);
        ivGridSelPrev.setBackground(makeRoundedBg("#0D1117", "#30363D", 8, 1));
        ivGridSelPrev.setPadding(dp(3), dp(3), dp(3), dp(3));
        gridActionBar.addView(ivGridSelPrev);

        tvGridSelName = new TextView(activity);
        tvGridSelName.setTextColor(Color.WHITE);
        tvGridSelName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvGridSelName.setTypeface(null, Typeface.BOLD);
        tvGridSelName.setMaxLines(2);
        tvGridSelName.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams gnlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        gnlp.leftMargin = dp(10);
        gnlp.rightMargin = dp(10);
        tvGridSelName.setLayoutParams(gnlp);
        gridActionBar.addView(tvGridSelName);

        btnUseGridSel = makeBtn("✓ Usar esta Logo", "#2EE59D", "#0D1117");
        btnUseGridSel.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)));
        btnUseGridSel.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (selectedGridIndex >= 0 && selectedGridIndex < filtered.size()) {
                    applyCandidate(filtered.get(selectedGridIndex));
                }
            }
        });
        gridActionBar.addView(btnUseGridSel);
        root.addView(gridActionBar);

        // 4B. ONE-BY-ONE CAROUSEL VIEW ("Passar 1 a 1")
        singleContainer = new LinearLayout(activity);
        singleContainer.setOrientation(LinearLayout.VERTICAL);
        singleContainer.setGravity(Gravity.CENTER_HORIZONTAL);
        singleContainer.setPadding(dp(12), dp(10), dp(12), dp(10));
        singleContainer.setBackground(makeRoundedBg("#11161E", "#26303D", 12, 1));
        singleContainer.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        singleContainer.setVisibility(View.GONE);

        LinearLayout singleTopRow = new LinearLayout(activity);
        singleTopRow.setOrientation(LinearLayout.HORIZONTAL);
        singleTopRow.setGravity(Gravity.CENTER_VERTICAL);
        singleTopRow.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        tvSingleCounter = new TextView(activity);
        tvSingleCounter.setTextColor(Color.parseColor("#00D4FF"));
        tvSingleCounter.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvSingleCounter.setTypeface(null, Typeface.BOLD);
        tvSingleCounter.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        singleTopRow.addView(tvSingleCounter);

        btnToggleBg = makeBtn("☀ Fundo Claro", "#21262D", "#E6EDF3");
        btnToggleBg.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)));
        btnToggleBg.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                lightPreviewBg = !lightPreviewBg;
                btnToggleBg.setText(lightPreviewBg ? "☾ Fundo Escuro" : "☀ Fundo Claro");
                singleImgBox.setBackground(makeRoundedBg(
                        lightPreviewBg ? "#F0F4F8" : "#0D1117", "#00D4FF", 16, 2));
            }
        });
        singleTopRow.addView(btnToggleBg);
        singleContainer.addView(singleTopRow);

        int previewBoxSize = isPort ? dp(196) : dp(168);
        singleImgBox = new FrameLayout(activity);
        LinearLayout.LayoutParams siblp = new LinearLayout.LayoutParams(previewBoxSize, previewBoxSize);
        siblp.topMargin = dp(8);
        siblp.bottomMargin = dp(8);
        singleImgBox.setLayoutParams(siblp);
        singleImgBox.setBackground(makeRoundedBg("#0D1117", "#00D4FF", 16, 2));
        singleImgBox.setPadding(dp(10), dp(10), dp(10), dp(10));

        ivSingle = new ImageView(activity);
        ivSingle.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ivSingle.setScaleType(ImageView.ScaleType.FIT_CENTER);
        singleImgBox.addView(ivSingle);
        singleContainer.addView(singleImgBox);

        tvSingleName = new TextView(activity);
        tvSingleName.setTextColor(Color.WHITE);
        tvSingleName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tvSingleName.setTypeface(null, Typeface.BOLD);
        tvSingleName.setGravity(Gravity.CENTER);
        tvSingleName.setSingleLine(true);
        tvSingleName.setEllipsize(TextUtils.TruncateAt.END);
        singleContainer.addView(tvSingleName);

        tvSingleMeta = new TextView(activity);
        tvSingleMeta.setTextColor(Color.parseColor("#8B949E"));
        tvSingleMeta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvSingleMeta.setGravity(Gravity.CENTER);
        tvSingleMeta.setPadding(0, dp(2), 0, dp(10));
        singleContainer.addView(tvSingleMeta);

        LinearLayout navBtns = new LinearLayout(activity);
        navBtns.setOrientation(LinearLayout.HORIZONTAL);
        navBtns.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)));

        btnPrev = makeBtn("◀ Anterior", "#21262D", "#FFFFFF");
        btnPrev.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        btnPrev.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (filtered.isEmpty()) return;
                carouselIndex = (carouselIndex - 1 + filtered.size()) % filtered.size();
                renderSingleView();
            }
        });
        navBtns.addView(btnPrev);

        btnUseSingle = makeBtn("✓ USAR ESTA LOGO", "#2EE59D", "#0D1117");
        LinearLayout.LayoutParams uslp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.35f);
        uslp.leftMargin = dp(8);
        uslp.rightMargin = dp(8);
        btnUseSingle.setLayoutParams(uslp);
        btnUseSingle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (carouselIndex >= 0 && carouselIndex < filtered.size()) {
                    applyCandidate(filtered.get(carouselIndex));
                }
            }
        });
        navBtns.addView(btnUseSingle);

        btnNext = makeBtn("Próxima ▶", "#21262D", "#FFFFFF");
        btnNext.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        btnNext.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (filtered.isEmpty()) return;
                carouselIndex = (carouselIndex + 1) % filtered.size();
                renderSingleView();
            }
        });
        navBtns.addView(btnNext);
        singleContainer.addView(navBtns);

        root.addView(singleContainer);

        dialog = new AlertDialog.Builder(activity)
                .setTitle("Escolher Logomarca — " + freqDisp + (isAm ? " AM" : " FM")
                        + (TextUtils.isEmpty(initialName) ? "" : (" (" + initialName + ")")))
                .setView(root)
                .setNegativeButton("Fechar", null)
                .create();
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface d) {
                bg.shutdownNow();
            }
        });
        dialog.show();
        if (dialog.getWindow() != null) {
            int screenW = activity.getResources().getDisplayMetrics().widthPixels;
            dialog.getWindow().setLayout((int) (screenW * (isPort ? 0.96f : 0.90f)), ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        // Seed immediately with any logos already researched in this session (0ms instant view!)
        List<LogoManager.StationCandidate> cachedSession = logoManager.getSessionOnlineCatalog();
        addCandidates(cachedSession, false);
        applyFilterAndRender();

        // Fetch fresh online logos for this station right away!
        startInitialOnlineFetch();
    }

    private void startInitialOnlineFetch() {
        setLoading(true, "Pesquisando logomarcas na internet para " + freqDisp + "...");
        bg.execute(new Runnable() {
            @Override public void run() {
                final List<LogoManager.StationCandidate> raw = logoManager.searchCandidatesRichOnline(isAm, freqDisp, initialName);
                final List<LogoManager.StationCandidate> ready = logoManager.downloadPreviewsParallel(raw, 30, 22);
                uiHandler.post(new Runnable() {
                    @Override public void run() {
                        addCandidates(ready, true);
                        setLoading(false, allLoaded.isEmpty()
                                ? "Nenhuma logo encontrada automaticamente. Digite o nome acima ou use 'Imagem da Central / SD / USB'."
                                : ("Pronto! " + allLoaded.size() + " logomarca(s) carregada(s). Filtre por nome, passe 1 a 1 ou escolha da Central."));
                        applyFilterAndRender();
                    }
                });
            }
        });
    }

    private void searchOnlineByCustomName(final String query) {
        setLoading(true, "Pesquisando \"" + query + "\" na internet (Radio-Browser, Web Imagens, iTunes HD)...");
        bg.execute(new Runnable() {
            @Override public void run() {
                final List<LogoManager.StationCandidate> raw = logoManager.searchLogosByNameOnline(query, freqDisp);
                final List<LogoManager.StationCandidate> ready = logoManager.downloadPreviewsParallel(raw, 28, 20);
                uiHandler.post(new Runnable() {
                    @Override public void run() {
                        addCandidates(ready, true);
                        setLoading(false, ready.isEmpty()
                                ? ("Nenhuma nova logo encontrada online para \"" + query + "\".")
                                : ("+" + ready.size() + " logomarca(s) encontrada(s) para \"" + query + "\"! Total disponível: " + allLoaded.size()));
                        carouselIndex = 0;
                        selectedGridIndex = ready.isEmpty() ? -1 : 0;
                        applyFilterAndRender();
                    }
                });
            }
        });
    }

    private void loadRegionalCatalogMore() {
        setLoading(true, "Carregando mais logomarcas de rádios da sua região e do Brasil...");
        bg.execute(new Runnable() {
            @Override public void run() {
                final List<LogoManager.StationCandidate> raw = logoManager.searchRegionalDirectoryLogos(isAm, 36, null);
                final List<LogoManager.StationCandidate> ready = logoManager.downloadPreviewsParallel(raw, 36, 24);
                uiHandler.post(new Runnable() {
                    @Override public void run() {
                        int added = addCandidates(ready, false);
                        setLoading(false, added > 0
                                ? ("+" + added + " rádios da região carregadas! Total: " + allLoaded.size() + " logos para filtrar ou passar 1 a 1.")
                                : ("Catálogo completo já carregado (" + allLoaded.size() + " logos). Digite um nome acima para busca específica."));
                        applyFilterAndRender();
                    }
                });
            }
        });
    }

    private int addCandidates(List<LogoManager.StationCandidate> list, boolean prepend) {
        if (list == null || list.isEmpty()) return 0;
        int added = 0;
        List<LogoManager.StationCandidate> fresh = new ArrayList<>();
        for (LogoManager.StationCandidate c : list) {
            if (c == null || c.preview == null || c.preview.isRecycled()) continue;
            String k = !TextUtils.isEmpty(c.favicon) ? c.favicon.toLowerCase(Locale.US)
                    : (normalize(c.name) + "|" + c.preview.getWidth() + "x" + c.preview.getHeight());
            if (loadedKeys.add(k)) {
                fresh.add(c);
                added++;
            }
        }
        if (prepend) {
            allLoaded.addAll(0, fresh);
        } else {
            allLoaded.addAll(fresh);
        }
        return added;
    }

    private void applyFilterAndRender() {
        filtered.clear();
        String normQ = normalize(currentFilter);
        String[] tokens = TextUtils.isEmpty(normQ) ? new String[0] : normQ.split("\\s+");

        for (LogoManager.StationCandidate c : allLoaded) {
            if (c == null || c.preview == null || c.preview.isRecycled()) continue;
            if (tokens.length == 0) {
                filtered.add(c);
            } else {
                String hay = normalize(
                        (c.name == null ? "" : c.name) + " "
                        + (c.state == null ? "" : c.state) + " "
                        + (c.tags == null ? "" : c.tags) + " "
                        + (c.sourceLabel == null ? "" : c.sourceLabel));
                boolean allMatch = true;
                for (String tk : tokens) {
                    if (!tk.isEmpty() && !hay.contains(tk)) {
                        allMatch = false;
                        break;
                    }
                }
                if (allMatch) filtered.add(c);
            }
        }

        if (carouselIndex >= filtered.size()) carouselIndex = 0;
        if (selectedGridIndex >= filtered.size()) selectedGridIndex = -1;

        if (!TextUtils.isEmpty(currentFilter) && pbLoading.getVisibility() != View.VISIBLE) {
            tvStatus.setText("Filtro \"" + currentFilter + "\": " + filtered.size() + " de " + allLoaded.size()
                    + " logo(s)  •  Toque em 'Buscar Online' para pesquisar novas imagens");
        }
        renderActiveView();
    }

    private void updateModeButtons() {
        btnModeGrid.setBackground(makeRoundedBg(isOneByOneMode ? "#161B22" : "#00D4FF", "#30363D", 10, 1));
        btnModeGrid.setTextColor(Color.parseColor(isOneByOneMode ? "#E6EDF3" : "#0D1117"));

        btnModeSingle.setBackground(makeRoundedBg(isOneByOneMode ? "#00D4FF" : "#161B22", "#30363D", 10, 1));
        btnModeSingle.setTextColor(Color.parseColor(isOneByOneMode ? "#0D1117" : "#E6EDF3"));
    }

    private void renderActiveView() {
        if (isOneByOneMode) {
            gridScroll.setVisibility(View.GONE);
            gridActionBar.setVisibility(View.GONE);
            singleContainer.setVisibility(View.VISIBLE);
            renderSingleView();
        } else {
            singleContainer.setVisibility(View.GONE);
            gridScroll.setVisibility(View.VISIBLE);
            renderGridView();
        }
    }

    private void renderGridView() {
        gridContainer.removeAllViews();
        if (filtered.isEmpty()) {
            gridActionBar.setVisibility(View.GONE);
            TextView emp = new TextView(activity);
            emp.setText(TextUtils.isEmpty(currentFilter)
                    ? "Nenhuma logomarca carregada ainda.\nDigite o nome da rádio e toque em '🔍 Buscar Online' ou escolha uma '📁 Imagem da Central / SD / USB'."
                    : "Nenhuma logo já carregada combina com \"" + currentFilter
                      + "\".\nToque no botão azul '🔍 Buscar Online' acima para pesquisar \"" + currentFilter + "\" na internet!");
            emp.setTextColor(Color.parseColor("#C9D1D9"));
            emp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            emp.setGravity(Gravity.CENTER);
            emp.setPadding(dp(16), dp(36), dp(16), dp(36));
            gridContainer.addView(emp);
            return;
        }

        boolean isPort = ScreenOrientationHelper.isPortrait(activity);
        int cols = isPort ? 2 : 4;
        int rows = (filtered.size() + cols - 1) / cols;

        for (int r = 0; r < rows; r++) {
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(132));
            if (r > 0) rlp.topMargin = dp(8);
            row.setLayoutParams(rlp);

            for (int c = 0; c < cols; c++) {
                final int idx = r * cols + c;
                if (idx >= filtered.size()) {
                    View sp = new View(activity);
                    LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                    if (c > 0) slp.leftMargin = dp(8);
                    sp.setLayoutParams(slp);
                    row.addView(sp);
                    continue;
                }

                final LogoManager.StationCandidate cand = filtered.get(idx);
                boolean selected = (idx == selectedGridIndex);

                LinearLayout tile = new LinearLayout(activity);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setGravity(Gravity.CENTER);
                tile.setPadding(dp(6), dp(6), dp(6), dp(6));
                tile.setBackground(makeRoundedBg(
                        selected ? "#132A3E" : "#161B22",
                        selected ? "#2EE59D" : "#30363D",
                        10, selected ? 2 : 1));
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (c > 0) tlp.leftMargin = dp(8);
                tile.setLayoutParams(tlp);

                ImageView iv = new ImageView(activity);
                iv.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                iv.setImageBitmap(cand.preview);
                tile.addView(iv);

                TextView tName = new TextView(activity);
                tName.setText(TextUtils.isEmpty(cand.name) ? ("Rádio " + freqDisp) : cand.name);
                tName.setTextColor(selected ? Color.parseColor("#2EE59D") : Color.WHITE);
                tName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                tName.setTypeface(null, Typeface.BOLD);
                tName.setSingleLine(true);
                tName.setEllipsize(TextUtils.TruncateAt.END);
                tName.setPadding(0, dp(4), 0, 0);
                tile.addView(tName);

                TextView tMeta = new TextView(activity);
                String meta = !TextUtils.isEmpty(cand.state) ? cand.state : (cand.sourceLabel == null ? "Online" : cand.sourceLabel);
                tMeta.setText(meta);
                tMeta.setTextColor(Color.parseColor("#8B949E"));
                tMeta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);
                tMeta.setSingleLine(true);
                tMeta.setEllipsize(TextUtils.TruncateAt.END);
                tile.addView(tMeta);

                tile.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (selectedGridIndex == idx) {
                            // Second tap on already selected logo applies immediately!
                            applyCandidate(cand);
                        } else {
                            selectedGridIndex = idx;
                            carouselIndex = idx;
                            updateGridActionBar();
                            renderGridView();
                        }
                    }
                });
                tile.setOnLongClickListener(new View.OnLongClickListener() {
                    @Override public boolean onLongClick(View v) {
                        carouselIndex = idx;
                        isOneByOneMode = true;
                        updateModeButtons();
                        renderActiveView();
                        return true;
                    }
                });
                row.addView(tile);
            }
            gridContainer.addView(row);
        }
        updateGridActionBar();
    }

    private void updateGridActionBar() {
        if (selectedGridIndex >= 0 && selectedGridIndex < filtered.size()) {
            LogoManager.StationCandidate c = filtered.get(selectedGridIndex);
            ivGridSelPrev.setImageBitmap(c.preview);
            tvGridSelName.setText((TextUtils.isEmpty(c.name) ? freqDisp : c.name)
                    + "\nToque novamente ou clique em 'Usar esta Logo'");
            gridActionBar.setVisibility(View.VISIBLE);
        } else {
            gridActionBar.setVisibility(View.GONE);
        }
    }

    private void renderSingleView() {
        if (filtered.isEmpty()) {
            tvSingleCounter.setText("0 / 0");
            ivSingle.setImageBitmap(null);
            tvSingleName.setText("Nenhuma logo neste filtro");
            tvSingleMeta.setText("Limpe o filtro, clique em '🔍 Buscar Online' ou '📁 Imagem da Central / SD / USB'");
            btnPrev.setEnabled(false);
            btnNext.setEnabled(false);
            btnUseSingle.setEnabled(false);
            btnUseSingle.setAlpha(0.45f);
            return;
        }
        if (carouselIndex < 0 || carouselIndex >= filtered.size()) carouselIndex = 0;
        LogoManager.StationCandidate c = filtered.get(carouselIndex);

        tvSingleCounter.setText("Logo " + (carouselIndex + 1) + " de " + filtered.size());
        ivSingle.setImageBitmap(c.preview);
        tvSingleName.setText(TextUtils.isEmpty(c.name) ? ("Rádio " + freqDisp) : c.name);
        String meta = (TextUtils.isEmpty(c.sourceLabel) ? "Online" : c.sourceLabel)
                + (TextUtils.isEmpty(c.state) ? "" : " • " + c.state)
                + (c.preview != null ? (" • " + c.preview.getWidth() + "×" + c.preview.getHeight() + "px") : "");
        tvSingleMeta.setText(meta);

        boolean multi = filtered.size() > 1;
        btnPrev.setEnabled(multi);
        btnNext.setEnabled(multi);
        btnPrev.setAlpha(multi ? 1f : 0.45f);
        btnNext.setAlpha(multi ? 1f : 0.45f);
        btnUseSingle.setEnabled(true);
        btnUseSingle.setAlpha(1f);
    }

    private void applyCandidate(LogoManager.StationCandidate cand) {
        if (cand == null || cand.preview == null) return;
        String finalName = initialName;
        if (!TextUtils.isEmpty(cand.name) && !cand.name.startsWith("Rádio " + freqDisp)) {
            finalName = cand.name;
        }
        logoManager.saveLogo(key, cand.preview);
        if (!TextUtils.isEmpty(finalName)) {
            logoManager.saveStationName(key, finalName);
        }
        if (dialog != null && dialog.isShowing()) dialog.dismiss();
        if (listener != null) listener.onLogoSaved(key, cand.preview, finalName);
    }

    private void openLocalDeviceBrowser() {
        DeviceImageBrowserDialog browser = new DeviceImageBrowserDialog(
                activity, logoManager, freqDisp + (isAm ? " AM" : " FM"),
                new DeviceImageBrowserDialog.OnImageSelectedListener() {
                    @Override
                    public void onImagePicked(Bitmap bitmap, String suggestedName, File sourceFile) {
                        String finalName = !TextUtils.isEmpty(initialName) ? initialName : suggestedName;
                        logoManager.saveLogo(key, bitmap);
                        if (!TextUtils.isEmpty(finalName)) {
                            logoManager.saveStationName(key, finalName);
                        }
                        if (dialog != null && dialog.isShowing()) dialog.dismiss();
                        if (listener != null) listener.onLogoSaved(key, bitmap, finalName);
                    }

                    @Override
                    public void onRequestSystemGallery() {
                        if (dialog != null && dialog.isShowing()) dialog.dismiss();
                        if (listener != null) listener.onRequestSystemGallery(key, freqDisp, initialName);
                    }
                });
        browser.show();
    }

    private void setLoading(boolean loading, String msg) {
        pbLoading.setVisibility(loading ? View.VISIBLE : View.GONE);
        tvStatus.setText(msg);
        tvStatus.setTextColor(Color.parseColor(loading ? "#00D4FF" : "#3FB950"));
    }

    private Button makeBtn(String text, String bgHex, String fgHex) {
        Button b = new Button(activity);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor(fgHex));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setTypeface(null, Typeface.BOLD);
        b.setPadding(dp(12), dp(4), dp(12), dp(4));
        b.setBackground(makeRoundedBg(bgHex, "#30363D", 10, 1));
        return b;
    }

    private GradientDrawable makeRoundedBg(String fillHex, String strokeHex, int radiusDp, int strokeDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(fillHex));
        gd.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) gd.setStroke(dp(strokeDp), Color.parseColor(strokeHex));
        return gd;
    }

    private static String normalize(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFD);
        return n.replaceAll("\\p{InCombiningDiacriticalMarks}+", "").toLowerCase(Locale.ROOT).trim();
    }

    private int dp(int v) {
        return Math.round(v * activity.getResources().getDisplayMetrics().density);
    }
}
