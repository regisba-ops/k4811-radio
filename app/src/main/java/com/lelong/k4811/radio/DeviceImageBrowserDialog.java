package com.lelong.k4811.radio;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Environment;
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
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Built-in storage browser for Android automotive head units (Internal storage, SD card, USB drives,
 * Download, Pictures, DCIM, RegisCar) with real image thumbnails, folder navigation, filename filtering
 * and fallback button to Android's native system gallery picker.
 */
public class DeviceImageBrowserDialog {

    public interface OnImageSelectedListener {
        void onImagePicked(Bitmap bitmap, String suggestedName, File sourceFile);
        void onRequestSystemGallery();
    }

    private final Activity activity;
    private final LogoManager logoManager;
    private final String stationTitle;
    private final OnImageSelectedListener listener;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService thumbPool = Executors.newFixedThreadPool(4);

    private AlertDialog dialog;
    private File currentDir;
    private String nameFilter = "";
    private int renderGeneration = 0;

    private TextView tvCurrentPath;
    private TextView tvFolderStats;
    private Button btnUp;
    private LinearLayout listContainer;
    private LinearLayout previewBar;
    private ImageView ivSelectedPrev;
    private TextView tvSelectedName;
    private Button btnConfirmUse;

    private File selectedFile;
    private Bitmap selectedBitmap;

    public DeviceImageBrowserDialog(Activity activity, LogoManager logoManager, String stationTitle,
                                    OnImageSelectedListener listener) {
        this.activity = activity;
        this.logoManager = logoManager;
        this.stationTitle = stationTitle;
        this.listener = listener;
    }

    public void show() {
        boolean isPort = ScreenOrientationHelper.isPortrait(activity);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0D1117"));
        root.setPadding(dp(14), dp(10), dp(14), dp(10));

        // 1. Quick storage roots & shortcuts bar (Internal, SD Card, USB, Download, Pictures, DCIM, RegisCar)
        HorizontalScrollView rootsScroll = new HorizontalScrollView(activity);
        rootsScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout rootsRow = new LinearLayout(activity);
        rootsRow.setOrientation(LinearLayout.HORIZONTAL);
        rootsRow.setGravity(Gravity.CENTER_VERTICAL);
        rootsScroll.addView(rootsRow);

        Map<String, File> locations = discoverStorageLocations();
        boolean firstLoc = true;
        for (final Map.Entry<String, File> entry : locations.entrySet()) {
            TextView pill = makePill(entry.getKey(), "#161B22", "#00D4FF", "#30363D", 12);
            if (!firstLoc) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.leftMargin = dp(6);
                pill.setLayoutParams(lp);
            }
            firstLoc = false;
            pill.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    navigateTo(entry.getValue());
                }
            });
            rootsRow.addView(pill);
        }

        // System Gallery fallback pill
        TextView btnGallery = makePill("🖼 Galeria do Android", "#1C2541", "#2EE59D", "#2EE59D", 12);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        glp.leftMargin = dp(8);
        btnGallery.setLayoutParams(glp);
        btnGallery.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dismiss();
                if (listener != null) listener.onRequestSystemGallery();
            }
        });
        rootsRow.addView(btnGallery);
        root.addView(rootsScroll);

        // 2. Path navigation + Up button + filter row
        LinearLayout navRow = new LinearLayout(activity);
        navRow.setOrientation(isPort ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        navRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams nrlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nrlp.topMargin = dp(8);
        nrlp.bottomMargin = dp(6);
        navRow.setLayoutParams(nrlp);

        LinearLayout pathBar = new LinearLayout(activity);
        pathBar.setOrientation(LinearLayout.HORIZONTAL);
        pathBar.setGravity(Gravity.CENTER_VERTICAL);
        pathBar.setLayoutParams(isPort
                ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                : new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f));

        btnUp = makeBtn("⬆ Voltar", "#21262D", "#FFFFFF");
        btnUp.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)));
        btnUp.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (currentDir != null && currentDir.getParentFile() != null) {
                    File parent = currentDir.getParentFile();
                    if (parent.canRead()) {
                        navigateTo(parent);
                    } else {
                        Toast.makeText(activity, "Raiz do armazenamento atingida.", Toast.LENGTH_SHORT).show();
                    }
                }
            }
        });
        pathBar.addView(btnUp);

        tvCurrentPath = new TextView(activity);
        tvCurrentPath.setTextColor(Color.parseColor("#E6EDF3"));
        tvCurrentPath.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvCurrentPath.setTypeface(null, Typeface.BOLD);
        tvCurrentPath.setSingleLine(true);
        tvCurrentPath.setEllipsize(TextUtils.TruncateAt.START);
        tvCurrentPath.setPadding(dp(8), dp(6), dp(8), dp(6));
        tvCurrentPath.setBackground(makeRoundedBg("#161B22", "#30363D", 8, 1));
        LinearLayout.LayoutParams cplp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cplp.leftMargin = dp(8);
        tvCurrentPath.setLayoutParams(cplp);
        pathBar.addView(tvCurrentPath);
        navRow.addView(pathBar);

        EditText etFilter = new EditText(activity);
        etFilter.setHint("Filtrar arquivo ou pasta...");
        etFilter.setTextColor(Color.WHITE);
        etFilter.setHintTextColor(Color.parseColor("#6E7681"));
        etFilter.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        etFilter.setSingleLine(true);
        etFilter.setPadding(dp(10), dp(6), dp(10), dp(6));
        etFilter.setBackground(makeRoundedBg("#161B22", "#30363D", 8, 1));
        LinearLayout.LayoutParams flp = isPort
                ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38))
                : new LinearLayout.LayoutParams(0, dp(38), 0.7f);
        if (isPort) flp.topMargin = dp(6);
        else flp.leftMargin = dp(8);
        etFilter.setLayoutParams(flp);
        etFilter.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                nameFilter = s == null ? "" : s.toString().trim().toLowerCase(Locale.ROOT);
                renderDirectory();
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        navRow.addView(etFilter);
        root.addView(navRow);

        tvFolderStats = new TextView(activity);
        tvFolderStats.setTextColor(Color.parseColor("#8B949E"));
        tvFolderStats.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tvFolderStats.setPadding(dp(2), 0, dp(2), dp(6));
        root.addView(tvFolderStats);

        // 3. Scrollable file & image list
        ScrollView sv = new ScrollView(activity);
        int listH = isPort ? dp(360) : dp(260);
        sv.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, listH));
        sv.setBackground(makeRoundedBg("#11161E", "#26303D", 10, 1));

        listContainer = new LinearLayout(activity);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        listContainer.setPadding(dp(8), dp(8), dp(8), dp(8));
        sv.addView(listContainer);
        root.addView(sv);

        // 4. Bottom selection preview bar
        previewBar = new LinearLayout(activity);
        previewBar.setOrientation(LinearLayout.HORIZONTAL);
        previewBar.setGravity(Gravity.CENTER_VERTICAL);
        previewBar.setPadding(dp(10), dp(8), dp(10), dp(8));
        previewBar.setBackground(makeRoundedBg("#132A3E", "#00D4FF", 12, 2));
        LinearLayout.LayoutParams pblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pblp.topMargin = dp(8);
        previewBar.setLayoutParams(pblp);
        previewBar.setVisibility(View.GONE);

        ivSelectedPrev = new ImageView(activity);
        ivSelectedPrev.setLayoutParams(new LinearLayout.LayoutParams(dp(58), dp(58)));
        ivSelectedPrev.setScaleType(ImageView.ScaleType.FIT_CENTER);
        ivSelectedPrev.setBackground(makeRoundedBg("#0D1117", "#30363D", 8, 1));
        ivSelectedPrev.setPadding(dp(3), dp(3), dp(3), dp(3));
        previewBar.addView(ivSelectedPrev);

        tvSelectedName = new TextView(activity);
        tvSelectedName.setTextColor(Color.WHITE);
        tvSelectedName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvSelectedName.setTypeface(null, Typeface.BOLD);
        tvSelectedName.setMaxLines(2);
        tvSelectedName.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams snlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        snlp.leftMargin = dp(10);
        snlp.rightMargin = dp(10);
        tvSelectedName.setLayoutParams(snlp);
        previewBar.addView(tvSelectedName);

        btnConfirmUse = makeBtn("✓ Usar Imagem", "#2EE59D", "#0D1117");
        btnConfirmUse.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
        btnConfirmUse.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (selectedBitmap != null && selectedFile != null) {
                    String suggested = stripExtension(selectedFile.getName());
                    Bitmap bmp = selectedBitmap;
                    File src = selectedFile;
                    dismiss();
                    if (listener != null) listener.onImagePicked(bmp, suggested, src);
                }
            }
        });
        previewBar.addView(btnConfirmUse);
        root.addView(previewBar);

        dialog = new AlertDialog.Builder(activity)
                .setTitle("📁 Procurar Imagem na Central / SD / USB — " + stationTitle)
                .setView(root)
                .setNegativeButton("Voltar", null)
                .create();
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface d) {
                thumbPool.shutdownNow();
            }
        });
        dialog.show();
        if (dialog.getWindow() != null) {
            int screenW = activity.getResources().getDisplayMetrics().widthPixels;
            dialog.getWindow().setLayout((int) (screenW * (isPort ? 0.96f : 0.90f)), ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        // Start in internal storage root (or Download if images exist there)
        File startDir = Environment.getExternalStorageDirectory();
        if (startDir == null || !startDir.exists()) startDir = new File("/sdcard");
        navigateTo(startDir);
    }

    public void dismiss() {
        if (dialog != null && dialog.isShowing()) {
            dialog.dismiss();
        }
    }

    private Map<String, File> discoverStorageLocations() {
        Map<String, File> map = new LinkedHashMap<>();
        File internal = Environment.getExternalStorageDirectory();
        if (internal == null || !internal.exists()) internal = new File("/sdcard");
        if (internal.exists() && internal.canRead()) {
            map.put("📱 Interno", internal);
        }

        // Discover SD cards & USB drives via getExternalFilesDirs
        try {
            File[] extDirs = activity.getExternalFilesDirs(null);
            int sdIdx = 1;
            if (extDirs != null) {
                for (int i = 1; i < extDirs.length; i++) {
                    if (extDirs[i] == null) continue;
                    String p = extDirs[i].getAbsolutePath();
                    int idx = p.indexOf("/Android/data/");
                    File volRoot = idx > 0 ? new File(p.substring(0, idx)) : extDirs[i];
                    if (volRoot.exists() && volRoot.canRead() && !containsCanonical(map, volRoot)) {
                        map.put("💾 SD / USB " + (sdIdx++), volRoot);
                    }
                }
            }
        } catch (Exception ignored) {}

        // Scan common Android head-unit mount roots (/storage, /mnt/media_rw, /mnt)
        String[] scanParents = new String[]{"/storage", "/mnt/media_rw", "/mnt"};
        int extraIdx = 1;
        for (String sp : scanParents) {
            File parent = new File(sp);
            File[] children = parent.listFiles();
            if (children == null) continue;
            for (File c : children) {
                if (!c.isDirectory() || !c.canRead()) continue;
                String n = c.getName().toLowerCase(Locale.ROOT);
                if (n.equals("self") || n.equals("emulated") || n.equals("runtime")
                        || n.equals("secure") || n.equals("asec") || n.equals("obb")
                        || n.equals("appfuse") || n.equals("user") || n.equals("expand")
                        || n.equals("vendor") || n.equals("product") || n.equals("shell")) {
                    continue;
                }
                if (sp.equals("/mnt") && !(n.contains("usb") || n.contains("sd") || n.contains("ext") || n.contains("udisk"))) {
                    continue;
                }
                if (!containsCanonical(map, c)) {
                    String icon = (n.contains("usb") || n.contains("udisk")) ? "🔌 USB " : "💾 SD ";
                    map.put(icon + c.getName() + (extraIdx > 1 ? "" : ""), c);
                    extraIdx++;
                }
            }
        }

        // Useful quick subfolders on internal storage
        String[][] shortcuts = new String[][]{
                {"⬇ Download", "Download"},
                {"🖼 Pictures", "Pictures"},
                {"📷 DCIM", "DCIM"},
                {"🚗 RegisCar", "RegisCar"},
                {"📻 Logos Rádio", "K4811/radio"}
        };
        for (String[] sc : shortcuts) {
            File f = new File(internal, sc[1]);
            if (f.exists() && f.isDirectory() && f.canRead() && !containsCanonical(map, f)) {
                map.put(sc[0], f);
            }
        }
        return map;
    }

    private boolean containsCanonical(Map<String, File> map, File target) {
        String tp = safePath(target);
        for (File existing : map.values()) {
            if (tp.equals(safePath(existing))) return true;
        }
        return false;
    }

    private String safePath(File f) {
        try { return f.getCanonicalPath(); } catch (Exception e) { return f.getAbsolutePath(); }
    }

    private void navigateTo(File dir) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) {
            Toast.makeText(activity, "Pasta indisponível.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!dir.canRead()) {
            Toast.makeText(activity, "Sem permissão para ler: " + dir.getAbsolutePath(), Toast.LENGTH_SHORT).show();
            return;
        }
        currentDir = dir;
        tvCurrentPath.setText(dir.getAbsolutePath());
        File parent = dir.getParentFile();
        btnUp.setEnabled(parent != null && parent.canRead());
        btnUp.setAlpha(btnUp.isEnabled() ? 1.0f : 0.45f);
        renderDirectory();
    }

    private void renderDirectory() {
        final int gen = ++renderGeneration;
        listContainer.removeAllViews();
        if (currentDir == null) return;

        File[] raw = currentDir.listFiles();
        List<File> dirs = new ArrayList<>();
        List<File> images = new ArrayList<>();
        if (raw != null) {
            for (File f : raw) {
                if (f == null || f.isHidden() || f.getName().startsWith(".")) continue;
                String low = f.getName().toLowerCase(Locale.ROOT);
                if (!TextUtils.isEmpty(nameFilter) && !low.contains(nameFilter)) continue;
                if (f.isDirectory()) {
                    if (f.canRead()) dirs.add(f);
                } else if (isImageFile(low)) {
                    images.add(f);
                }
            }
        }

        Comparator<File> byName = new Comparator<File>() {
            @Override public int compare(File a, File b) {
                return a.getName().compareToIgnoreCase(b.getName());
            }
        };
        Collections.sort(dirs, byName);
        Collections.sort(images, byName);

        tvFolderStats.setText(dirs.size() + " pasta(s)  •  " + images.size()
                + " imagem(ns) encontrada(s) aqui  •  Toque numa pasta para abrir ou numa imagem para usar");

        if (dirs.isEmpty() && images.isEmpty()) {
            TextView emp = new TextView(activity);
            emp.setText(TextUtils.isEmpty(nameFilter)
                    ? "Nenhuma imagem (.png, .jpg, .webp) nesta pasta.\nNavegue em outra pasta acima ou use 'Galeria do Android'."
                    : "Nenhum arquivo ou pasta combina com \"" + nameFilter + "\".");
            emp.setTextColor(Color.parseColor("#8B949E"));
            emp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            emp.setPadding(dp(12), dp(24), dp(12), dp(24));
            emp.setGravity(Gravity.CENTER);
            listContainer.addView(emp);
            return;
        }

        // Render folders in compact rows (2 cols in landscape, 1 col in portrait)
        boolean isPort = ScreenOrientationHelper.isPortrait(activity);
        int dirCols = isPort ? 1 : 2;
        for (int i = 0; i < dirs.size(); i += dirCols) {
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
            rlp.bottomMargin = dp(6);
            row.setLayoutParams(rlp);

            for (int c = 0; c < dirCols; c++) {
                int idx = i + c;
                if (idx >= dirs.size()) {
                    View sp = new View(activity);
                    LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                    if (c > 0) slp.leftMargin = dp(6);
                    sp.setLayoutParams(slp);
                    row.addView(sp);
                    continue;
                }
                final File d = dirs.get(idx);
                LinearLayout tile = new LinearLayout(activity);
                tile.setOrientation(LinearLayout.HORIZONTAL);
                tile.setGravity(Gravity.CENTER_VERTICAL);
                tile.setPadding(dp(10), dp(6), dp(10), dp(6));
                tile.setBackground(makeRoundedBg("#161B22", "#30363D", 10, 1));
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (c > 0) tlp.leftMargin = dp(6);
                tile.setLayoutParams(tlp);

                TextView tv = new TextView(activity);
                tv.setText("📁  " + d.getName());
                tv.setTextColor(Color.parseColor("#FFB74D"));
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                tv.setTypeface(null, Typeface.BOLD);
                tv.setSingleLine(true);
                tv.setEllipsize(TextUtils.TruncateAt.END);
                tv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                tile.addView(tv);

                TextView arr = new TextView(activity);
                arr.setText("›");
                arr.setTextColor(Color.parseColor("#8B949E"));
                arr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
                tile.addView(arr);

                tile.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { navigateTo(d); }
                });
                row.addView(tile);
            }
            listContainer.addView(row);
        }

        // Render image grid with real async thumbnails (4 cols landscape, 2 cols portrait)
        int imgCols = isPort ? 2 : 4;
        for (int i = 0; i < images.size(); i += imgCols) {
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(122));
            rlp.bottomMargin = dp(8);
            row.setLayoutParams(rlp);

            for (int c = 0; c < imgCols; c++) {
                int idx = i + c;
                if (idx >= images.size()) {
                    View sp = new View(activity);
                    LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                    if (c > 0) slp.leftMargin = dp(8);
                    sp.setLayoutParams(slp);
                    row.addView(sp);
                    continue;
                }
                final File imgFile = images.get(idx);
                boolean isSel = selectedFile != null && selectedFile.getAbsolutePath().equals(imgFile.getAbsolutePath());

                final LinearLayout tile = new LinearLayout(activity);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setGravity(Gravity.CENTER);
                tile.setPadding(dp(6), dp(6), dp(6), dp(6));
                tile.setBackground(makeRoundedBg(
                        isSel ? "#132A3E" : "#161B22",
                        isSel ? "#2EE59D" : "#30363D",
                        10, isSel ? 2 : 1));
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (c > 0) tlp.leftMargin = dp(8);
                tile.setLayoutParams(tlp);

                final ImageView iv = new ImageView(activity);
                iv.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                iv.setBackgroundColor(Color.parseColor("#0D1117"));
                tile.addView(iv);

                TextView tvName = new TextView(activity);
                tvName.setText(imgFile.getName());
                tvName.setTextColor(Color.WHITE);
                tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
                tvName.setTypeface(null, Typeface.BOLD);
                tvName.setSingleLine(true);
                tvName.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                tvName.setPadding(0, dp(4), 0, 0);
                tile.addView(tvName);

                TextView tvSz = new TextView(activity);
                tvSz.setText(Math.max(1, imgFile.length() / 1024) + " KB");
                tvSz.setTextColor(Color.parseColor("#8B949E"));
                tvSz.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);
                tile.addView(tvSz);

                // Async thumbnail decode
                try {
                    thumbPool.execute(new Runnable() {
                        @Override public void run() {
                            if (gen != renderGeneration) return;
                            final Bitmap thumb = logoManager.decodeLocalImageFile(imgFile, 160);
                            if (thumb != null && gen == renderGeneration) {
                                uiHandler.post(new Runnable() {
                                    @Override public void run() {
                                        if (gen == renderGeneration) iv.setImageBitmap(thumb);
                                    }
                                });
                            }
                        }
                    });
                } catch (Exception ignored) {}

                tile.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        selectImageFile(imgFile);
                    }
                });
                row.addView(tile);
            }
            listContainer.addView(row);
        }
    }

    private void selectImageFile(final File imgFile) {
        try {
            thumbPool.execute(new Runnable() {
                @Override public void run() {
                    final Bitmap full = logoManager.decodeLocalImageFile(imgFile, 512);
                    uiHandler.post(new Runnable() {
                        @Override public void run() {
                            if (full == null) {
                                Toast.makeText(activity, "Não foi possível abrir esta imagem: " + imgFile.getName(), Toast.LENGTH_SHORT).show();
                                return;
                            }
                            selectedFile = imgFile;
                            selectedBitmap = full;
                            ivSelectedPrev.setImageBitmap(full);
                            tvSelectedName.setText(imgFile.getName() + "\n" + full.getWidth() + "×" + full.getHeight() + " px");
                            previewBar.setVisibility(View.VISIBLE);
                            renderDirectory();
                        }
                    });
                }
            });
        } catch (Exception ignored) {}
    }

    private static boolean isImageFile(String lowerName) {
        return lowerName.endsWith(".png")
                || lowerName.endsWith(".jpg")
                || lowerName.endsWith(".jpeg")
                || lowerName.endsWith(".webp")
                || lowerName.endsWith(".bmp")
                || lowerName.endsWith(".gif");
    }

    private static String stripExtension(String name) {
        if (TextUtils.isEmpty(name)) return "";
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        return base.replace('_', ' ').replace('-', ' ').trim();
    }

    private TextView makePill(String text, String bgHex, String fgHex, String strokeHex, int sp) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextColor(Color.parseColor(fgHex));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(dp(10), dp(6), dp(10), dp(6));
        tv.setBackground(makeRoundedBg(bgHex, strokeHex, 14, 1));
        return tv;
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

    private int dp(int v) {
        return Math.round(v * activity.getResources().getDisplayMetrics().density);
    }
}
