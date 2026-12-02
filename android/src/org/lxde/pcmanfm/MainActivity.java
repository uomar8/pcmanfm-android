package org.lxde.pcmanfm;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.Stack;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

public class MainActivity extends Activity {

    private static final int COLOR_BG          = Color.parseColor("#12151A");
    private static final int COLOR_SURFACE     = Color.parseColor("#1C2128");
    private static final int COLOR_SURFACE_ALT = Color.parseColor("#242B35");
    private static final int COLOR_ACCENT      = Color.parseColor("#4DA3FF");
    private static final int COLOR_DIR         = Color.parseColor("#F5C26B");
    private static final int COLOR_TEXT        = Color.parseColor("#ECEFF4");
    private static final int COLOR_SUBTEXT     = Color.parseColor("#9AA4B2");
    private static final int COLOR_SELECTED    = Color.parseColor("#253952");
    private static final int COLOR_ACTIVE_BDR  = Color.parseColor("#4DA3FF");
    private static final int COLOR_IDLE_BDR    = Color.parseColor("#262D37");

    private static final String TRASH_URI = "trash:///";

    private static final class TabState {
        String currentPath;
        final Stack<String> backStack = new Stack<>();
        final Stack<String> forwardStack = new Stack<>();
        boolean isSearchMode = false;
        String searchQuery = "";
        String filterPattern = "";

        TabState(String path) {
            this.currentPath = path;
        }

        boolean isTrash() {
            return TRASH_URI.equals(currentPath);
        }

        String title() {
            if (isTrash()) return "Trash";
            if (isSearchMode) return "Search: " + searchQuery;
            if ("/".equals(currentPath)) return "/";
            if ("/storage/emulated/0".equals(currentPath)) return "Internal";
            File f = new File(currentPath);
            String n = f.getName();
            return n.isEmpty() ? currentPath : n;
        }
    }

    private final class Pane {
        final int index;
        final List<TabState> tabs = new ArrayList<>();
        int activeTab = 0;

        final List<NativeCore.FileEntry> allEntries = new ArrayList<>();
        final List<NativeCore.FileEntry> visibleEntries = new ArrayList<>();
        final List<NativeCore.TrashItem> trashItems = new ArrayList<>();

        LinearLayout container;
        LinearLayout tabStrip;
        LinearLayout breadcrumbBar;
        GridView gridView;
        PaneAdapter adapter;

        Pane(int index, String startPath) {
            this.index = index;
            this.tabs.add(new TabState(startPath));
        }

        TabState currentTab() {
            if (activeTab < 0 || activeTab >= tabs.size()) activeTab = 0;
            return tabs.get(activeTab);
        }
    }

    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat mDateFmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
    private ThumbnailLoader mThumbLoader;

    private NativeCore.AppConfig mCfg = new NativeCore.AppConfig();
    private String mEngineVersion = "PCManFM";

    private final Pane[] mPanes = new Pane[2];
    private int mActivePane = 0;

    private final Set<String> mSelectedPaths = new HashSet<>();
    private boolean mSelectionMode = false;

    private final List<String> mClipboardPaths = new ArrayList<>();
    private boolean mClipboardCut = false;

    // Top-level Views
    private LinearLayout mRoot;
    private LinearLayout mPanesHost;
    private LinearLayout mPermissionBanner;
    private LinearLayout mFilterBar;
    private EditText mFilterInput;
    private LinearLayout mClipboardBanner;
    private TextView mClipboardText;
    private LinearLayout mSelectionBar;
    private TextView mSelectionCount;
    private LinearLayout mSelectionBtns;
    private TextView mStatusBar;
    private TextView mDualBtn;
    private boolean mPromptedAllFiles = false;
    private boolean mUpdatingFilterText = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        NativeCore.ensureLoaded();
        File extDir = getExternalFilesDir(null);
        mEngineVersion = NativeCore.nativeInit(
                getFilesDir().getAbsolutePath(),
                getCacheDir().getAbsolutePath(),
                extDir != null ? extDir.getAbsolutePath() : getFilesDir().getAbsolutePath()
        );
        mThumbLoader = new ThumbnailLoader();

        mCfg = NativeCore.loadConfig();
        String defaultHome = Environment.getExternalStorageDirectory().getAbsolutePath();
        if (mCfg.homePath == null || mCfg.homePath.isEmpty()) {
            mCfg.homePath = defaultHome;
        }
        String startPath = defaultHome;
        if (mCfg.lastPath != null && !mCfg.lastPath.isEmpty() && new File(mCfg.lastPath).isDirectory()) {
            startPath = mCfg.lastPath;
        }

        mPanes[0] = new Pane(0, startPath);
        mPanes[1] = new Pane(1, defaultHome);

        buildUi();
        setContentView(mRoot);

        updatePermissionBanner();
        if (!Environment.isExternalStorageManager() && !mPromptedAllFiles) {
            mPromptedAllFiles = true;
            showAllFilesPrompt();
        }
        applyDualPaneLayout();
        applyViewModeToPanes();
        refreshPaneUi(mPanes[0]);
        refreshPaneUi(mPanes[1]);
        loadPane(mPanes[0]);
        if (mCfg.dualPane) loadPane(mPanes[1]);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyDualPaneLayout();
        applyViewModeToPanes();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updatePermissionBanner();
        loadPane(activePane());
    }

    @Override
    protected void onPause() {
        super.onPause();
        persistConfig();
    }

    @Override
    protected void onDestroy() {
        persistConfig();
        if (mThumbLoader != null) mThumbLoader.shutdown();
        mExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (mSelectionMode) {
            exitSelectionMode();
            return;
        }
        Pane p = activePane();
        TabState tab = p.currentTab();
        if (tab.isSearchMode) {
            tab.isSearchMode = false;
            tab.searchQuery = "";
            refreshPaneUi(p);
            loadPane(p);
            return;
        }
        if (!tab.backStack.isEmpty()) {
            goBack();
            return;
        }
        if (!tab.isTrash()) {
            File parent = new File(tab.currentPath).getParentFile();
            if (parent != null && !parent.getAbsolutePath().equals(tab.currentPath)) {
                navigatePane(p, parent.getAbsolutePath(), true);
                return;
            }
        }
        super.onBackPressed();
    }

    private Pane activePane() {
        return mPanes[mActivePane];
    }

    private Pane otherPane() {
        return mPanes[mActivePane == 0 ? 1 : 0];
    }

    private void setActivePane(int idx) {
        if (mActivePane != idx) {
            exitSelectionMode();
            mActivePane = idx;
            updatePaneBorders();
            syncFilterBarWithActivePane();
            updateStatusBar();
            rebuildSelectionButtons();
        }
    }

    private void persistConfig() {
        try {
            TabState t = activePane().currentTab();
            if (!t.isTrash()) mCfg.lastPath = t.currentPath;
            NativeCore.saveConfig(mCfg);
        } catch (Throwable ignored) {}
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable pillBg(int color, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(radiusDp));
        return gd;
    }

    private GradientDrawable borderedBg(int fill, int strokeColor, int strokeDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setStroke(dp(strokeDp), strokeColor);
        return gd;
    }

    private TextView makeBtn(String label, int bgColor, View.OnClickListener listener) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(COLOR_TEXT);
        tv.setTextSize(12f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(9), dp(7), dp(9), dp(7));
        tv.setBackground(pillBg(bgColor, 6));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(2), 0, dp(2), 0);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(listener);
        return tv;
    }

    // =========================================================================
    // UI Construction
    // =========================================================================

    private void buildUi() {
        mRoot = new LinearLayout(this);
        mRoot.setOrientation(LinearLayout.VERTICAL);
        mRoot.setBackgroundColor(COLOR_BG);
        mRoot.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(sys.left, sys.top, sys.right, sys.bottom);
            return insets;
        });

        // 1. Top Toolbar (horizontally scrollable so every PCManFM action fits cleanly on any screen)
        HorizontalScrollView topScroll = new HorizontalScrollView(this);
        topScroll.setHorizontalScrollBarEnabled(false);
        topScroll.setBackgroundColor(COLOR_SURFACE);

        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(6), dp(7), dp(6), dp(7));

        topBar.addView(makeBtn("☰", COLOR_SURFACE_ALT, v -> showPlacesDialog()));
        topBar.addView(makeBtn("←", COLOR_SURFACE_ALT, v -> goBack()));
        topBar.addView(makeBtn("→", COLOR_SURFACE_ALT, v -> goForward()));
        topBar.addView(makeBtn("↑", COLOR_SURFACE_ALT, v -> goUp()));
        topBar.addView(makeBtn("⌂", COLOR_SURFACE_ALT, v -> goHome()));
        topBar.addView(makeBtn("↻", COLOR_SURFACE_ALT, v -> loadPane(activePane())));

        mDualBtn = makeBtn("◫", mCfg.dualPane ? Color.parseColor("#2B4C7E") : COLOR_SURFACE_ALT, v -> toggleDualPane());
        topBar.addView(mDualBtn);

        topBar.addView(makeBtn("⊞", COLOR_SURFACE_ALT, v -> showViewModeDialog()));
        topBar.addView(makeBtn("▽", COLOR_SURFACE_ALT, v -> toggleFilterBar()));
        topBar.addView(makeBtn("🔍", COLOR_SURFACE_ALT, v -> showSearchDialog()));
        topBar.addView(makeBtn("↕", COLOR_SURFACE_ALT, v -> showSortDialog()));
        topBar.addView(makeBtn("+", COLOR_SURFACE_ALT, v -> showCreateDialog()));
        topBar.addView(makeBtn("⚙", COLOR_SURFACE_ALT, v -> showPreferencesDialog()));
        topBar.addView(makeBtn("FILES", Color.parseColor("#2B4C7E"), v -> openAllFilesSettings()));
        topBar.addView(makeBtn("LOG", COLOR_SURFACE_ALT, v -> showDiagnosticsDialog()));

        topScroll.addView(topBar);
        mRoot.addView(topScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 2. Live Folder Filter Bar (PCManFM Ctrl+E / View -> Filter)
        mFilterBar = new LinearLayout(this);
        mFilterBar.setOrientation(LinearLayout.HORIZONTAL);
        mFilterBar.setGravity(Gravity.CENTER_VERTICAL);
        mFilterBar.setBackgroundColor(Color.parseColor("#18202B"));
        mFilterBar.setPadding(dp(8), dp(4), dp(8), dp(4));
        mFilterBar.setVisibility(View.GONE);

        mFilterInput = new EditText(this);
        mFilterInput.setHint("Filter folder (e.g. *.apk, photo)...");
        mFilterInput.setTextColor(COLOR_TEXT);
        mFilterInput.setHintTextColor(COLOR_SUBTEXT);
        mFilterInput.setTextSize(13f);
        mFilterInput.setSingleLine(true);
        mFilterInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                if (mUpdatingFilterText) return;
                Pane p = activePane();
                p.currentTab().filterPattern = s.toString().trim();
                applyFilterAndSort(p);
            }
        });
        mFilterBar.addView(mFilterInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mFilterBar.addView(makeBtn("Clear", COLOR_SURFACE_ALT, v -> {
            mFilterInput.setText("");
            mFilterBar.setVisibility(View.GONE);
        }));
        mRoot.addView(mFilterBar);

        // 3. All Files Access Banner
        mPermissionBanner = new LinearLayout(this);
        mPermissionBanner.setOrientation(LinearLayout.HORIZONTAL);
        mPermissionBanner.setGravity(Gravity.CENTER_VERTICAL);
        mPermissionBanner.setBackgroundColor(Color.parseColor("#4A2B18"));
        mPermissionBanner.setPadding(dp(12), dp(6), dp(12), dp(6));

        TextView permMsg = new TextView(this);
        permMsg.setText("Grant All Files Access to browse shared storage");
        permMsg.setTextColor(Color.parseColor("#FFD7A8"));
        permMsg.setTextSize(12f);
        mPermissionBanner.addView(permMsg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mPermissionBanner.addView(makeBtn("Grant", Color.parseColor("#B85D19"), v -> openAllFilesSettings()));
        mRoot.addView(mPermissionBanner);

        // 4. Clipboard Banner
        mClipboardBanner = new LinearLayout(this);
        mClipboardBanner.setOrientation(LinearLayout.HORIZONTAL);
        mClipboardBanner.setGravity(Gravity.CENTER_VERTICAL);
        mClipboardBanner.setBackgroundColor(Color.parseColor("#1D3557"));
        mClipboardBanner.setPadding(dp(12), dp(6), dp(12), dp(6));
        mClipboardBanner.setVisibility(View.GONE);

        mClipboardText = new TextView(this);
        mClipboardText.setTextColor(COLOR_TEXT);
        mClipboardText.setTextSize(12f);
        mClipboardBanner.addView(mClipboardText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mClipboardBanner.addView(makeBtn("Paste Here", Color.parseColor("#2E7D32"), v -> performPaste()));
        mClipboardBanner.addView(makeBtn("Cancel", COLOR_SURFACE_ALT, v -> clearClipboard()));
        mRoot.addView(mClipboardBanner);

        // 5. Dual-Pane / Single-Pane Host
        mPanesHost = new LinearLayout(this);
        mPanesHost.setBackgroundColor(COLOR_BG);
        buildPaneView(mPanes[0]);
        buildPaneView(mPanes[1]);
        mPanesHost.addView(mPanes[0].container);
        mPanesHost.addView(mPanes[1].container);
        mRoot.addView(mPanesHost, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 6. Multi-Select Action Bar
        mSelectionBar = new LinearLayout(this);
        mSelectionBar.setOrientation(LinearLayout.VERTICAL);
        mSelectionBar.setBackgroundColor(COLOR_SURFACE);
        mSelectionBar.setPadding(dp(8), dp(6), dp(8), dp(6));
        mSelectionBar.setVisibility(View.GONE);

        LinearLayout selTop = new LinearLayout(this);
        selTop.setOrientation(LinearLayout.HORIZONTAL);
        selTop.setGravity(Gravity.CENTER_VERTICAL);
        mSelectionCount = new TextView(this);
        mSelectionCount.setTextColor(COLOR_ACCENT);
        mSelectionCount.setTextSize(13f);
        mSelectionCount.setTypeface(Typeface.DEFAULT_BOLD);
        selTop.addView(mSelectionCount, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        selTop.addView(makeBtn("All", COLOR_SURFACE_ALT, v -> selectAll()));
        selTop.addView(makeBtn("Invert", COLOR_SURFACE_ALT, v -> invertSelection()));
        selTop.addView(makeBtn("Done", COLOR_SURFACE_ALT, v -> exitSelectionMode()));
        mSelectionBar.addView(selTop);

        HorizontalScrollView selScroll = new HorizontalScrollView(this);
        selScroll.setHorizontalScrollBarEnabled(false);
        mSelectionBtns = new LinearLayout(this);
        mSelectionBtns.setOrientation(LinearLayout.HORIZONTAL);
        mSelectionBtns.setPadding(0, dp(6), 0, 0);
        selScroll.addView(mSelectionBtns);
        mSelectionBar.addView(selScroll);
        mRoot.addView(mSelectionBar);
        rebuildSelectionButtons();

        // 7. Status Bar (item count + free/total disk space)
        mStatusBar = new TextView(this);
        mStatusBar.setBackgroundColor(Color.parseColor("#0D1014"));
        mStatusBar.setTextColor(COLOR_SUBTEXT);
        mStatusBar.setTextSize(11f);
        mStatusBar.setPadding(dp(10), dp(4), dp(10), dp(4));
        mStatusBar.setText(mEngineVersion);
        mRoot.addView(mStatusBar);
    }

    private void buildPaneView(final Pane pane) {
        pane.container = new LinearLayout(this);
        pane.container.setOrientation(LinearLayout.VERTICAL);
        pane.container.setPadding(dp(2), dp(2), dp(2), dp(2));

        // Tab Strip
        HorizontalScrollView tabScroll = new HorizontalScrollView(this);
        tabScroll.setHorizontalScrollBarEnabled(false);
        tabScroll.setBackgroundColor(Color.parseColor("#171B22"));
        pane.tabStrip = new LinearLayout(this);
        pane.tabStrip.setOrientation(LinearLayout.HORIZONTAL);
        pane.tabStrip.setGravity(Gravity.CENTER_VERTICAL);
        pane.tabStrip.setPadding(dp(4), dp(3), dp(4), dp(3));
        tabScroll.addView(pane.tabStrip);
        pane.container.addView(tabScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Breadcrumb + Path Edit
        LinearLayout pathRow = new LinearLayout(this);
        pathRow.setOrientation(LinearLayout.HORIZONTAL);
        pathRow.setGravity(Gravity.CENTER_VERTICAL);
        pathRow.setBackgroundColor(COLOR_SURFACE);
        pathRow.setPadding(dp(4), dp(3), dp(4), dp(3));

        HorizontalScrollView crumbScroll = new HorizontalScrollView(this);
        crumbScroll.setHorizontalScrollBarEnabled(false);
        pane.breadcrumbBar = new LinearLayout(this);
        pane.breadcrumbBar.setOrientation(LinearLayout.HORIZONTAL);
        pane.breadcrumbBar.setGravity(Gravity.CENTER_VERTICAL);
        crumbScroll.addView(pane.breadcrumbBar);
        pathRow.addView(crumbScroll, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        pathRow.addView(makeBtn("✎", COLOR_SURFACE_ALT, v -> {
            setActivePane(pane.index);
            showPathInputDialog();
        }));
        pane.container.addView(pathRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // GridView (serves Detailed List, Compact, Icon Grid, and Thumbnail Grid)
        pane.gridView = new GridView(this);
        pane.gridView.setBackgroundColor(COLOR_BG);
        pane.gridView.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        pane.gridView.setFastScrollEnabled(true);
        pane.adapter = new PaneAdapter(pane);
        pane.gridView.setAdapter(pane.adapter);

        pane.gridView.setOnItemClickListener((parent, view, position, id) -> {
            setActivePane(pane.index);
            TabState tab = pane.currentTab();
            if (tab.isTrash()) {
                NativeCore.TrashItem ti = pane.trashItems.get(position);
                if (mSelectionMode) {
                    toggleSelection(ti.trashName);
                } else {
                    showTrashItemDialog(ti);
                }
                return;
            }
            NativeCore.FileEntry entry = pane.visibleEntries.get(position);
            if (mSelectionMode) {
                toggleSelection(entry.path);
            } else if (entry.isDir) {
                navigatePane(pane, entry.path, true);
            } else {
                openFile(entry);
            }
        });

        pane.gridView.setOnItemLongClickListener((parent, view, position, id) -> {
            setActivePane(pane.index);
            TabState tab = pane.currentTab();
            String key = tab.isTrash()
                    ? pane.trashItems.get(position).trashName
                    : pane.visibleEntries.get(position).path;
            if (!mSelectionMode) {
                mSelectionMode = true;
                mSelectedPaths.clear();
            }
            toggleSelection(key);
            return true;
        });

        pane.container.addView(pane.gridView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    private void applyDualPaneLayout() {
        boolean landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        mPanesHost.setOrientation(landscape ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);

        LinearLayout.LayoutParams lp0 = landscape
                ? new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        mPanes[0].container.setLayoutParams(lp0);

        if (mCfg.dualPane) {
            mPanes[1].container.setVisibility(View.VISIBLE);
            LinearLayout.LayoutParams lp1 = landscape
                    ? new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                    : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            mPanes[1].container.setLayoutParams(lp1);
        } else {
            mPanes[1].container.setVisibility(View.GONE);
            mActivePane = 0;
        }
        mDualBtn.setBackground(pillBg(mCfg.dualPane ? Color.parseColor("#2B4C7E") : COLOR_SURFACE_ALT, 6));
        updatePaneBorders();
        rebuildSelectionButtons();
    }

    private void updatePaneBorders() {
        for (int i = 0; i < 2; i++) {
            int stroke = (mCfg.dualPane && i == mActivePane) ? 2 : 0;
            int color = (i == mActivePane) ? COLOR_ACTIVE_BDR : COLOR_IDLE_BDR;
            mPanes[i].container.setBackground(borderedBg(COLOR_BG, color, stroke));
        }
    }

    private void applyViewModeToPanes() {
        boolean landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        int cols;
        switch (mCfg.viewMode) {
            case 1: cols = (landscape && !mCfg.dualPane) ? 3 : 2; break; // Compact
            case 2: cols = (landscape && !mCfg.dualPane) ? 5 : 3; break; // Icon Grid
            case 3: cols = (landscape && !mCfg.dualPane) ? 4 : 2; break; // Thumbnails
            default: cols = 1; break;                                     // Detailed List
        }
        if (mCfg.zoomLevel == 2 && cols > 2) cols--;
        if (mCfg.zoomLevel == 0 && mCfg.viewMode >= 2) cols++;

        for (Pane p : mPanes) {
            p.gridView.setNumColumns(cols);
            int spacing = mCfg.viewMode == 0 ? 1 : dp(4);
            p.gridView.setHorizontalSpacing(spacing);
            p.gridView.setVerticalSpacing(spacing);
            p.adapter.notifyDataSetChanged();
        }
    }

    private void rebuildSelectionButtons() {
        if (mSelectionBtns == null) return;
        mSelectionBtns.removeAllViews();
        TabState tab = activePane().currentTab();
        if (tab.isTrash()) {
            mSelectionBtns.addView(makeBtn("Restore", Color.parseColor("#2E7D32"), v -> restoreSelectedTrash()));
            mSelectionBtns.addView(makeBtn("Empty Trash", Color.parseColor("#7A2323"), v -> confirmEmptyTrash()));
            return;
        }
        mSelectionBtns.addView(makeBtn("Copy", COLOR_SURFACE_ALT, v -> stageClipboard(false)));
        mSelectionBtns.addView(makeBtn("Cut", COLOR_SURFACE_ALT, v -> stageClipboard(true)));
        if (mCfg.dualPane) {
            mSelectionBtns.addView(makeBtn("Copy → Other", Color.parseColor("#2B4C7E"), v -> transferToOtherPane(false)));
            mSelectionBtns.addView(makeBtn("Move → Other", Color.parseColor("#2B4C7E"), v -> transferToOtherPane(true)));
        }
        mSelectionBtns.addView(makeBtn(mCfg.useTrash ? "Trash" : "Delete", Color.parseColor("#7A2323"), v -> deleteSelected(mCfg.useTrash)));
        if (mCfg.useTrash) {
            mSelectionBtns.addView(makeBtn("Perm Del", Color.parseColor("#5C1919"), v -> deleteSelected(false)));
        }
        mSelectionBtns.addView(makeBtn("Rename", COLOR_SURFACE_ALT, v -> renameSelected()));
        mSelectionBtns.addView(makeBtn("Zip", COLOR_SURFACE_ALT, v -> compressSelectedToZip()));
        mSelectionBtns.addView(makeBtn("Unzip", COLOR_SURFACE_ALT, v -> extractSelectedZip()));
        mSelectionBtns.addView(makeBtn("New Tab", COLOR_SURFACE_ALT, v -> openSelectedInNewTab()));
        mSelectionBtns.addView(makeBtn("Copy Path", COLOR_SURFACE_ALT, v -> copySelectedPaths()));
        mSelectionBtns.addView(makeBtn("Share", COLOR_SURFACE_ALT, v -> shareSelected()));
        mSelectionBtns.addView(makeBtn("Info / chmod", COLOR_SURFACE_ALT, v -> showPropertiesSelected()));
    }

    // =========================================================================
    // Navigation & Loading
    // =========================================================================

    private void navigatePane(Pane p, String path, boolean pushBack) {
        if (path == null || path.isEmpty()) return;
        TabState tab = p.currentTab();
        if (pushBack && !path.equals(tab.currentPath)) {
            tab.backStack.push(tab.currentPath);
            tab.forwardStack.clear();
        }
        tab.currentPath = path;
        tab.isSearchMode = false;
        tab.searchQuery = "";
        exitSelectionMode();
        persistConfig();
        refreshPaneUi(p);
        syncFilterBarWithActivePane();
        loadPane(p);
    }

    private void goBack() {
        Pane p = activePane();
        TabState tab = p.currentTab();
        if (tab.backStack.isEmpty()) return;
        tab.forwardStack.push(tab.currentPath);
        tab.currentPath = tab.backStack.pop();
        tab.isSearchMode = false;
        exitSelectionMode();
        refreshPaneUi(p);
        loadPane(p);
    }

    private void goForward() {
        Pane p = activePane();
        TabState tab = p.currentTab();
        if (tab.forwardStack.isEmpty()) return;
        tab.backStack.push(tab.currentPath);
        tab.currentPath = tab.forwardStack.pop();
        tab.isSearchMode = false;
        exitSelectionMode();
        refreshPaneUi(p);
        loadPane(p);
    }

    private void goUp() {
        Pane p = activePane();
        TabState tab = p.currentTab();
        if (tab.isTrash()) {
            goHome();
            return;
        }
        File parent = new File(tab.currentPath).getParentFile();
        if (parent != null && !parent.getAbsolutePath().equals(tab.currentPath)) {
            navigatePane(p, parent.getAbsolutePath(), true);
        }
    }

    private void goHome() {
        String home = (mCfg.homePath != null && !mCfg.homePath.isEmpty())
                ? mCfg.homePath
                : Environment.getExternalStorageDirectory().getAbsolutePath();
        navigatePane(activePane(), home, true);
    }

    private void toggleDualPane() {
        mCfg.dualPane = !mCfg.dualPane;
        persistConfig();
        applyDualPaneLayout();
        applyViewModeToPanes();
        if (mCfg.dualPane) {
            refreshPaneUi(mPanes[1]);
            loadPane(mPanes[1]);
        }
    }

    private void toggleFilterBar() {
        if (mFilterBar.getVisibility() == View.VISIBLE) {
            mFilterBar.setVisibility(View.GONE);
            mFilterInput.setText("");
        } else {
            mFilterBar.setVisibility(View.VISIBLE);
            syncFilterBarWithActivePane();
            mFilterInput.requestFocus();
        }
    }

    private void syncFilterBarWithActivePane() {
        mUpdatingFilterText = true;
        mFilterInput.setText(activePane().currentTab().filterPattern);
        mUpdatingFilterText = false;
    }

    private void refreshPaneUi(final Pane p) {
        p.tabStrip.removeAllViews();
        for (int i = 0; i < p.tabs.size(); i++) {
            final int idx = i;
            TabState t = p.tabs.get(i);
            boolean active = (i == p.activeTab);

            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setBackground(pillBg(active ? Color.parseColor("#2B4C7E") : COLOR_SURFACE_ALT, 6));
            chip.setPadding(dp(8), dp(4), dp(6), dp(4));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(2), 0, dp(2), 0);
            chip.setLayoutParams(lp);

            TextView label = new TextView(this);
            label.setText(t.title());
            label.setTextColor(active ? Color.WHITE : COLOR_SUBTEXT);
            label.setTextSize(11.5f);
            label.setMaxLines(1);
            label.setOnClickListener(v -> {
                setActivePane(p.index);
                p.activeTab = idx;
                exitSelectionMode();
                refreshPaneUi(p);
                syncFilterBarWithActivePane();
                loadPane(p);
            });
            chip.addView(label);

            if (p.tabs.size() > 1) {
                TextView close = new TextView(this);
                close.setText(" ×");
                close.setTextColor(COLOR_SUBTEXT);
                close.setTextSize(12.5f);
                close.setPadding(dp(3), 0, dp(2), 0);
                close.setOnClickListener(v -> {
                    p.tabs.remove(idx);
                    if (p.activeTab >= p.tabs.size()) p.activeTab = p.tabs.size() - 1;
                    refreshPaneUi(p);
                    loadPane(p);
                });
                chip.addView(close);
            }
            p.tabStrip.addView(chip);
        }

        p.tabStrip.addView(makeBtn("+", COLOR_SURFACE, v -> {
            setActivePane(p.index);
            String cur = p.currentTab().isTrash()
                    ? Environment.getExternalStorageDirectory().getAbsolutePath()
                    : p.currentTab().currentPath;
            p.tabs.add(new TabState(cur));
            p.activeTab = p.tabs.size() - 1;
            refreshPaneUi(p);
            loadPane(p);
        }));

        // Breadcrumbs
        p.breadcrumbBar.removeAllViews();
        TabState cur = p.currentTab();
        if (cur.isTrash()) {
            addCrumb(p, "🗑 Trash", TRASH_URI);
            p.breadcrumbBar.addView(makeBtn("Empty Trash", Color.parseColor("#7A2323"), v -> confirmEmptyTrash()));
            return;
        }
        addCrumb(p, "/", "/");
        if (!"/".equals(cur.currentPath)) {
            String[] parts = cur.currentPath.split("/");
            StringBuilder accum = new StringBuilder();
            for (String part : parts) {
                if (part.isEmpty()) continue;
                accum.append("/").append(part);
                addCrumb(p, " › " + part, accum.toString());
            }
        }
    }

    private void addCrumb(final Pane p, String label, final String targetPath) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(COLOR_TEXT);
        tv.setTextSize(12.5f);
        tv.setPadding(dp(3), dp(5), dp(3), dp(5));
        tv.setOnClickListener(v -> {
            setActivePane(p.index);
            navigatePane(p, targetPath, true);
        });
        p.breadcrumbBar.addView(tv);
    }

    private void loadPane(final Pane p) {
        final TabState tab = p.currentTab();
        final String path = tab.currentPath;
        final boolean showHidden = mCfg.showHidden;

        mExecutor.execute(() -> {
            if (tab.isTrash()) {
                List<NativeCore.TrashItem> items = NativeCore.getTrashItems();
                mMain.post(() -> {
                    p.trashItems.clear();
                    p.trashItems.addAll(items);
                    p.allEntries.clear();
                    p.visibleEntries.clear();
                    p.adapter.notifyDataSetChanged();
                    rebuildSelectionButtons();
                    updateStatusBar();
                });
                return;
            }

            String[] rows = tab.isSearchMode
                    ? NativeCore.nativeSearchFiles(path, tab.searchQuery, showHidden, 500)
                    : NativeCore.nativeListDir(path, showHidden);
            List<NativeCore.FileEntry> parsed = NativeCore.parseEntries(rows);
            mMain.post(() -> {
                p.trashItems.clear();
                p.allEntries.clear();
                p.allEntries.addAll(parsed);
                applyFilterAndSort(p);
                rebuildSelectionButtons();
            });
        });
    }

    private void applyFilterAndSort(Pane p) {
        String pat = p.currentTab().filterPattern;
        List<NativeCore.FileEntry> filtered = new ArrayList<>();
        Pattern regex = null;
        String lowerNeedle = null;
        if (pat != null && !pat.isEmpty()) {
            if (pat.contains("*") || pat.contains("?")) {
                StringBuilder rx = new StringBuilder("^");
                for (char c : pat.toCharArray()) {
                    if (c == '*') rx.append(".*");
                    else if (c == '?') rx.append('.');
                    else if ("\\.^$+[]{}()|".indexOf(c) >= 0) rx.append('\\').append(c);
                    else rx.append(c);
                }
                rx.append('$');
                regex = Pattern.compile(rx.toString(), Pattern.CASE_INSENSITIVE);
            } else {
                lowerNeedle = pat.toLowerCase(Locale.US);
            }
        }

        for (NativeCore.FileEntry e : p.allEntries) {
            if (regex != null) {
                if (!regex.matcher(e.name).matches()) continue;
            } else if (lowerNeedle != null) {
                if (!e.name.toLowerCase(Locale.US).contains(lowerNeedle)) continue;
            }
            filtered.add(e);
        }

        Collections.sort(filtered, (a, b) -> {
            if (!mCfg.mingleDirs && a.isDir != b.isDir) return a.isDir ? -1 : 1;
            int cmp;
            switch (mCfg.sortMode) {
                case 1: cmp = Long.compare(a.size, b.size); break;
                case 2: cmp = Long.compare(a.mtime, b.mtime); break;
                case 3: cmp = a.mimeType.compareToIgnoreCase(b.mimeType); break;
                default:
                    cmp = mCfg.sortIgnoreCase
                            ? a.name.compareToIgnoreCase(b.name)
                            : a.name.compareTo(b.name);
                    break;
            }
            if (cmp == 0) {
                cmp = mCfg.sortIgnoreCase
                        ? a.name.compareToIgnoreCase(b.name)
                        : a.name.compareTo(b.name);
            }
            return mCfg.sortAsc ? cmp : -cmp;
        });

        p.visibleEntries.clear();
        p.visibleEntries.addAll(filtered);
        p.adapter.notifyDataSetChanged();
        updateStatusBar();
    }

    private void updateStatusBar() {
        Pane p = activePane();
        TabState tab = p.currentTab();
        if (tab.isTrash()) {
            mStatusBar.setText("Trash: " + p.trashItems.size() + " item(s)  •  " + mEngineVersion);
            return;
        }
        int dirs = 0, files = 0;
        for (NativeCore.FileEntry e : p.visibleEntries) {
            if (e.isDir) dirs++; else files++;
        }
        String fsInfo = "";
        try {
            StatFs sf = new StatFs(tab.currentPath);
            fsInfo = "  •  Free: " + humanSize(sf.getAvailableBytes()) + " / " + humanSize(sf.getTotalBytes());
        } catch (Throwable ignored) {}

        String filterNote = (tab.filterPattern != null && !tab.filterPattern.isEmpty())
                ? (" [filter: " + tab.filterPattern + "]") : "";
        String searchNote = tab.isSearchMode ? ("Search \"" + tab.searchQuery + "\": ") : "";
        mStatusBar.setText(searchNote + dirs + " folders, " + files + " files" + filterNote + fsInfo);
    }

    // =========================================================================
    // Selection & File Operations
    // =========================================================================

    private void toggleSelection(String key) {
        if (mSelectedPaths.contains(key)) mSelectedPaths.remove(key);
        else mSelectedPaths.add(key);

        if (mSelectedPaths.isEmpty()) {
            exitSelectionMode();
        } else {
            mSelectionBar.setVisibility(View.VISIBLE);
            mSelectionCount.setText(mSelectedPaths.size() + " selected");
            activePane().adapter.notifyDataSetChanged();
        }
    }

    private void selectAll() {
        mSelectedPaths.clear();
        Pane p = activePane();
        if (p.currentTab().isTrash()) {
            for (NativeCore.TrashItem ti : p.trashItems) mSelectedPaths.add(ti.trashName);
        } else {
            for (NativeCore.FileEntry e : p.visibleEntries) mSelectedPaths.add(e.path);
        }
        mSelectionCount.setText(mSelectedPaths.size() + " selected");
        p.adapter.notifyDataSetChanged();
    }

    private void invertSelection() {
        Pane p = activePane();
        Set<String> next = new HashSet<>();
        if (p.currentTab().isTrash()) {
            for (NativeCore.TrashItem ti : p.trashItems) {
                if (!mSelectedPaths.contains(ti.trashName)) next.add(ti.trashName);
            }
        } else {
            for (NativeCore.FileEntry e : p.visibleEntries) {
                if (!mSelectedPaths.contains(e.path)) next.add(e.path);
            }
        }
        mSelectedPaths.clear();
        mSelectedPaths.addAll(next);
        if (mSelectedPaths.isEmpty()) {
            exitSelectionMode();
        } else {
            mSelectionCount.setText(mSelectedPaths.size() + " selected");
            p.adapter.notifyDataSetChanged();
        }
    }

    private void exitSelectionMode() {
        mSelectionMode = false;
        mSelectedPaths.clear();
        if (mSelectionBar != null) mSelectionBar.setVisibility(View.GONE);
        for (Pane p : mPanes) {
            if (p != null && p.adapter != null) p.adapter.notifyDataSetChanged();
        }
    }

    private void stageClipboard(boolean cut) {
        if (mSelectedPaths.isEmpty()) return;
        mClipboardPaths.clear();
        mClipboardPaths.addAll(mSelectedPaths);
        mClipboardCut = cut;
        mClipboardText.setText((cut ? "Cut " : "Copied ") + mClipboardPaths.size() + " item(s)");
        mClipboardBanner.setVisibility(View.VISIBLE);
        exitSelectionMode();
    }

    private void clearClipboard() {
        mClipboardPaths.clear();
        mClipboardBanner.setVisibility(View.GONE);
    }

    private void performPaste() {
        if (mClipboardPaths.isEmpty() || activePane().currentTab().isTrash()) return;
        final String[] srcs = mClipboardPaths.toArray(new String[0]);
        final String dest = activePane().currentTab().currentPath;
        final boolean isCut = mClipboardCut;

        runOpWithProgress(isCut ? "Moving files..." : "Copying files...", cb ->
                isCut ? NativeCore.nativeMoveFiles(srcs, dest, false, cb)
                      : NativeCore.nativeCopyFiles(srcs, dest, false, cb),
                () -> {
                    if (isCut) clearClipboard();
                    reloadVisiblePanes();
                });
    }

    private void transferToOtherPane(boolean move) {
        if (!mCfg.dualPane || mSelectedPaths.isEmpty()) return;
        Pane other = otherPane();
        if (other.currentTab().isTrash()) {
            Toast.makeText(this, "Other pane is Trash", Toast.LENGTH_SHORT).show();
            return;
        }
        final String[] srcs = mSelectedPaths.toArray(new String[0]);
        final String dest = other.currentTab().currentPath;
        exitSelectionMode();
        runOpWithProgress(move ? "Moving to other pane..." : "Copying to other pane...", cb ->
                move ? NativeCore.nativeMoveFiles(srcs, dest, false, cb)
                     : NativeCore.nativeCopyFiles(srcs, dest, false, cb),
                this::reloadVisiblePanes);
    }

    private void deleteSelected(boolean toTrash) {
        if (mSelectedPaths.isEmpty()) return;
        final String[] srcs = mSelectedPaths.toArray(new String[0]);
        Runnable exec = () -> {
            exitSelectionMode();
            if (toTrash) {
                runOpWithProgress("Moving to Trash...", cb -> NativeCore.nativeTrashFiles(srcs), this::reloadVisiblePanes);
            } else {
                runOpWithProgress("Deleting permanently...", cb -> NativeCore.nativeDeleteFiles(srcs, cb), this::reloadVisiblePanes);
            }
        };
        if (mCfg.confirmDelete || !toTrash) {
            new AlertDialog.Builder(this)
                    .setTitle((toTrash ? "Move to Trash (" : "Delete permanently (") + srcs.length + ")?")
                    .setMessage(toTrash ? "Items can be restored from Trash." : "This cannot be undone.")
                    .setPositiveButton(toTrash ? "Move to Trash" : "Delete", (d, w) -> exec.run())
                    .setNegativeButton("Cancel", null)
                    .show();
        } else {
            exec.run();
        }
    }

    private void restoreSelectedTrash() {
        if (mSelectedPaths.isEmpty()) return;
        final String[] names = mSelectedPaths.toArray(new String[0]);
        exitSelectionMode();
        runOpWithProgress("Restoring from Trash...", cb -> NativeCore.nativeRestoreTrash(names), this::reloadVisiblePanes);
    }

    private void showTrashItemDialog(final NativeCore.TrashItem ti) {
        new AlertDialog.Builder(this)
                .setTitle(ti.trashName)
                .setMessage("Original path:\n" + ti.origPath + "\n\nDeleted: " + ti.deletionDate)
                .setPositiveButton("Restore", (d, w) ->
                        runOpWithProgress("Restoring...", cb -> NativeCore.nativeRestoreTrash(new String[]{ti.trashName}), this::reloadVisiblePanes))
                .setNegativeButton("Close", null)
                .show();
    }

    private void confirmEmptyTrash() {
        new AlertDialog.Builder(this)
                .setTitle("Empty Trash?")
                .setMessage("All items in Trash will be permanently deleted.")
                .setPositiveButton("Empty Trash", (d, w) -> {
                    exitSelectionMode();
                    runOpWithProgress("Emptying Trash...", cb -> NativeCore.nativeEmptyTrash(), this::reloadVisiblePanes);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void compressSelectedToZip() {
        if (mSelectedPaths.isEmpty()) return;
        final String[] srcs = mSelectedPaths.toArray(new String[0]);
        final String destDir = activePane().currentTab().currentPath;
        String defaultName = srcs.length == 1 ? (new File(srcs[0]).getName() + ".zip") : "archive.zip";

        EditText et = new EditText(this);
        et.setText(defaultName);
        et.selectAll();
        new AlertDialog.Builder(this)
                .setTitle("Compress to ZIP")
                .setView(et)
                .setPositiveButton("Compress", (d, w) -> {
                    String name = et.getText().toString().trim();
                    if (name.isEmpty()) return;
                    if (!name.toLowerCase(Locale.US).endsWith(".zip")) name += ".zip";
                    final File outZip = new File(destDir, name);
                    exitSelectionMode();
                    runOpWithProgress("Compressing " + outZip.getName() + "...",
                            cb -> ArchiveHelper.compressToZip(srcs, outZip, cb),
                            this::reloadVisiblePanes);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void extractSelectedZip() {
        if (mSelectedPaths.size() != 1) {
            Toast.makeText(this, "Select a single .zip file to extract", Toast.LENGTH_SHORT).show();
            return;
        }
        final File zip = new File(mSelectedPaths.iterator().next());
        if (!zip.getName().toLowerCase(Locale.US).endsWith(".zip")) {
            Toast.makeText(this, "Selected file is not a .zip archive", Toast.LENGTH_SHORT).show();
            return;
        }
        String base = zip.getName();
        base = base.substring(0, base.length() - 4);
        final File destDir = new File(activePane().currentTab().currentPath, base);
        exitSelectionMode();
        runOpWithProgress("Extracting " + zip.getName() + "...",
                cb -> ArchiveHelper.extractZip(zip, destDir, cb),
                this::reloadVisiblePanes);
    }

    private void openSelectedInNewTab() {
        if (mSelectedPaths.size() != 1) {
            Toast.makeText(this, "Select a single folder", Toast.LENGTH_SHORT).show();
            return;
        }
        File f = new File(mSelectedPaths.iterator().next());
        if (!f.isDirectory()) {
            Toast.makeText(this, "Selected item is not a folder", Toast.LENGTH_SHORT).show();
            return;
        }
        Pane p = activePane();
        exitSelectionMode();
        p.tabs.add(new TabState(f.getAbsolutePath()));
        p.activeTab = p.tabs.size() - 1;
        refreshPaneUi(p);
        loadPane(p);
    }

    private void copySelectedPaths() {
        if (mSelectedPaths.isEmpty()) return;
        StringBuilder sb = new StringBuilder();
        for (String p : mSelectedPaths) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(p);
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("File Path", sb.toString()));
            Toast.makeText(this, "Copied " + mSelectedPaths.size() + " path(s)", Toast.LENGTH_SHORT).show();
        }
        exitSelectionMode();
    }

    private void reloadVisiblePanes() {
        loadPane(mPanes[0]);
        if (mCfg.dualPane) loadPane(mPanes[1]);
    }

    private interface NativeOp {
        String run(NativeCore.ProgressCallback cb);
    }

    private void runOpWithProgress(String title, NativeOp op, Runnable onDone) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(16), dp(20), dp(16));

        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(100);
        box.addView(pb);

        TextView detail = new TextView(this);
        detail.setText("Working...");
        detail.setPadding(0, dp(8), 0, 0);
        box.addView(detail);

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(box)
                .setCancelable(false)
                .create();
        dlg.show();

        mExecutor.execute(() -> {
            String err = op.run((percent, curFile) -> mMain.post(() -> {
                pb.setProgress(Math.max(0, Math.min(100, percent)));
                detail.setText((curFile != null && !curFile.isEmpty()) ? (percent + "% — " + curFile) : (percent + "%"));
            }));
            mMain.post(() -> {
                dlg.dismiss();
                if (err != null && !err.isEmpty()) {
                    Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, "Done", Toast.LENGTH_SHORT).show();
                }
                if (onDone != null) onDone.run();
            });
        });
    }

    private void renameSelected() {
        if (mSelectedPaths.size() != 1) {
            Toast.makeText(this, "Select a single item to rename", Toast.LENGTH_SHORT).show();
            return;
        }
        final String path = mSelectedPaths.iterator().next();
        EditText et = new EditText(this);
        et.setText(new File(path).getName());
        et.selectAll();
        new AlertDialog.Builder(this)
                .setTitle("Rename")
                .setView(et)
                .setPositiveButton("Rename", (d, w) -> {
                    String newName = et.getText().toString().trim();
                    if (newName.isEmpty()) return;
                    String err = NativeCore.nativeRename(path, newName);
                    if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                    exitSelectionMode();
                    reloadVisiblePanes();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void shareSelected() {
        if (mSelectedPaths.isEmpty()) return;
        ArrayList<Uri> uris = new ArrayList<>();
        for (String p : mSelectedPaths) {
            File f = new File(p);
            if (f.isFile()) uris.add(FileOpenProvider.uriForFile(f));
        }
        if (uris.isEmpty()) {
            Toast.makeText(this, "Select at least one file to share", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent intent = (uris.size() == 1)
                ? new Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris.get(0))
                : new Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
        intent.setType("*/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(intent, "Share via"));
    }

    private void showPropertiesSelected() {
        if (mSelectedPaths.isEmpty()) return;
        final String path = mSelectedPaths.iterator().next();
        String props = NativeCore.nativeGetProperties(path);

        new AlertDialog.Builder(this)
                .setTitle(new File(path).getName())
                .setMessage(props)
                .setPositiveButton("OK", null)
                .setNeutralButton("Permissions (chmod)", (d, w) -> showChmodDialog(path))
                .show();
    }

    private void showChmodDialog(final String path) {
        int currentMode = 0644;
        for (NativeCore.FileEntry e : activePane().allEntries) {
            if (e.path.equals(path)) { currentMode = e.modeOctal; break; }
        }
        final int[] bits = {0400, 0200, 0100, 0040, 0020, 0010, 0004, 0002, 0001};
        String[] labels = {
                "Owner Read (0400)", "Owner Write (0200)", "Owner Exec (0100)",
                "Group Read (0040)", "Group Write (0020)", "Group Exec (0010)",
                "Other Read (0004)", "Other Write (0002)", "Other Exec (0001)"
        };
        boolean[] checked = new boolean[bits.length];
        for (int i = 0; i < bits.length; i++) checked[i] = (currentMode & bits[i]) != 0;

        new AlertDialog.Builder(this)
                .setTitle("Permissions: " + new File(path).getName())
                .setMultiChoiceItems(labels, checked, (d, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("Apply", (d, w) -> {
                    int mode = 0;
                    for (int i = 0; i < bits.length; i++) if (checked[i]) mode |= bits[i];
                    String err = NativeCore.nativeChmod(path, mode);
                    if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                    else Toast.makeText(this, String.format(Locale.US, "Applied mode %04o", mode), Toast.LENGTH_SHORT).show();
                    reloadVisiblePanes();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void openFile(NativeCore.FileEntry entry) {
        File f = new File(entry.path);
        Uri uri = FileOpenProvider.uriForFile(f);
        String mime = (entry.mimeType != null && !entry.mimeType.isEmpty() && !entry.mimeType.equals("application/octet-stream"))
                ? entry.mimeType : "*/*";
        Intent view = new Intent(Intent.ACTION_VIEW);
        view.setDataAndType(uri, mime);
        view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(view, "Open " + entry.name));
        } catch (Throwable t) {
            new AlertDialog.Builder(this)
                    .setTitle(entry.name)
                    .setMessage(NativeCore.nativeGetProperties(entry.path))
                    .setPositiveButton("OK", null)
                    .show();
        }
    }

    // =========================================================================
    // Dialogs: Places/Bookmarks, View Mode, Sort, Create, Preferences, About
    // =========================================================================

    private void showPlacesDialog() {
        final List<String> labels = new ArrayList<>();
        final List<String> paths = new ArrayList<>();

        String extRoot = Environment.getExternalStorageDirectory().getAbsolutePath();
        labels.add("📱 Internal Storage"); paths.add(extRoot);

        File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (dl != null) { labels.add("⬇ Downloads"); paths.add(dl.getAbsolutePath()); }

        File docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
        if (docs != null) { labels.add("📄 Documents"); paths.add(docs.getAbsolutePath()); }

        File dcim = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
        if (dcim != null) { labels.add("🖼 DCIM"); paths.add(dcim.getAbsolutePath()); }

        try {
            StorageManager sm = (StorageManager) getSystemService(Context.STORAGE_SERVICE);
            if (sm != null) {
                for (StorageVolume vol : sm.getStorageVolumes()) {
                    if (!vol.isPrimary()) {
                        File dir = vol.getDirectory();
                        if (dir != null && dir.exists()) {
                            labels.add("💾 " + vol.getDescription(this));
                            paths.add(dir.getAbsolutePath());
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        labels.add("🗑 Trash"); paths.add(TRASH_URI);
        labels.add("📦 App Storage"); paths.add(getFilesDir().getAbsolutePath());
        labels.add("🗂 Root (/)"); paths.add("/");

        List<NativeCore.BookmarkItem> bms = NativeCore.getBookmarks();
        for (NativeCore.BookmarkItem bm : bms) {
            labels.add("★ " + bm.label);
            paths.add(bm.path);
        }

        final int addBmIdx = labels.size();
        labels.add("➕ Bookmark current folder"); paths.add("");
        final int manageBmIdx = labels.size();
        labels.add("✏ Manage Bookmarks"); paths.add("");

        new AlertDialog.Builder(this)
                .setTitle("Places & Bookmarks")
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    if (which == addBmIdx) {
                        TabState cur = activePane().currentTab();
                        if (cur.isTrash()) return;
                        String name = new File(cur.currentPath).getName();
                        if (name.isEmpty()) name = cur.currentPath;
                        NativeCore.nativeAddBookmark(cur.currentPath, name);
                        Toast.makeText(this, "Bookmarked " + name, Toast.LENGTH_SHORT).show();
                    } else if (which == manageBmIdx) {
                        showManageBookmarksDialog();
                    } else {
                        navigatePane(activePane(), paths.get(which), true);
                    }
                })
                .show();
    }

    private void showManageBookmarksDialog() {
        final List<NativeCore.BookmarkItem> bms = NativeCore.getBookmarks();
        if (bms.isEmpty()) {
            Toast.makeText(this, "No bookmarks yet", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[bms.size()];
        for (int i = 0; i < bms.size(); i++) {
            labels[i] = bms.get(i).label + " (" + bms.get(i).path + ")";
        }
        new AlertDialog.Builder(this)
                .setTitle("Manage Bookmarks")
                .setItems(labels, (d, which) -> {
                    final NativeCore.BookmarkItem bm = bms.get(which);
                    String[] actions = {"Rename Bookmark", "Remove Bookmark"};
                    new AlertDialog.Builder(this)
                            .setTitle(bm.label)
                            .setItems(actions, (d2, act) -> {
                                if (act == 0) {
                                    EditText et = new EditText(this);
                                    et.setText(bm.label);
                                    et.selectAll();
                                    new AlertDialog.Builder(this)
                                            .setTitle("Rename Bookmark")
                                            .setView(et)
                                            .setPositiveButton("Save", (d3, w3) -> {
                                                String n = et.getText().toString().trim();
                                                if (!n.isEmpty()) NativeCore.nativeRenameBookmark(bm.path, n);
                                            })
                                            .setNegativeButton("Cancel", null)
                                            .show();
                                } else {
                                    NativeCore.nativeRemoveBookmark(bm.path);
                                    Toast.makeText(this, "Removed bookmark", Toast.LENGTH_SHORT).show();
                                }
                            })
                            .show();
                })
                .show();
    }

    private void showViewModeDialog() {
        String[] opts = {
                (mCfg.viewMode == 0 ? "● " : "   ") + "Detailed List View",
                (mCfg.viewMode == 1 ? "● " : "   ") + "Compact View",
                (mCfg.viewMode == 2 ? "● " : "   ") + "Icon Grid View",
                (mCfg.viewMode == 3 ? "● " : "   ") + "Thumbnail View",
                "Zoom In (+)",
                "Zoom Out (-)",
                "Reset Zoom"
        };
        new AlertDialog.Builder(this)
                .setTitle("View Mode & Zoom")
                .setItems(opts, (d, which) -> {
                    if (which <= 3) mCfg.viewMode = which;
                    else if (which == 4) mCfg.zoomLevel = Math.min(2, mCfg.zoomLevel + 1);
                    else if (which == 5) mCfg.zoomLevel = Math.max(0, mCfg.zoomLevel - 1);
                    else if (which == 6) mCfg.zoomLevel = 1;
                    persistConfig();
                    applyViewModeToPanes();
                })
                .show();
    }

    private void showSortDialog() {
        String[] options = {
                "Sort by Name" + (mCfg.sortMode == 0 ? (mCfg.sortAsc ? " ▲" : " ▼") : ""),
                "Sort by Size" + (mCfg.sortMode == 1 ? (mCfg.sortAsc ? " ▲" : " ▼") : ""),
                "Sort by Date" + (mCfg.sortMode == 2 ? (mCfg.sortAsc ? " ▲" : " ▼") : ""),
                "Sort by Type" + (mCfg.sortMode == 3 ? (mCfg.sortAsc ? " ▲" : " ▼") : ""),
                (mCfg.showHidden ? "✓ " : "   ") + "Show Hidden Files",
                (mCfg.mingleDirs ? "✓ " : "   ") + "Mingle Folders with Files",
                (mCfg.sortIgnoreCase ? "✓ " : "   ") + "Case-Insensitive Sort"
        };
        new AlertDialog.Builder(this)
                .setTitle("Sort & Display")
                .setItems(options, (d, which) -> {
                    if (which == 4) {
                        mCfg.showHidden = !mCfg.showHidden;
                        persistConfig();
                        reloadVisiblePanes();
                        return;
                    } else if (which == 5) {
                        mCfg.mingleDirs = !mCfg.mingleDirs;
                    } else if (which == 6) {
                        mCfg.sortIgnoreCase = !mCfg.sortIgnoreCase;
                    } else {
                        if (mCfg.sortMode == which) mCfg.sortAsc = !mCfg.sortAsc;
                        else { mCfg.sortMode = which; mCfg.sortAsc = true; }
                    }
                    persistConfig();
                    applyFilterAndSort(mPanes[0]);
                    if (mCfg.dualPane) applyFilterAndSort(mPanes[1]);
                })
                .show();
    }

    private void showSearchDialog() {
        if (activePane().currentTab().isTrash()) return;
        EditText et = new EditText(this);
        et.setHint("Filename contains...");
        et.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("Search in " + activePane().currentTab().title())
                .setView(et)
                .setPositiveButton("Search", (d, w) -> {
                    String q = et.getText().toString().trim();
                    if (q.isEmpty()) return;
                    Pane p = activePane();
                    p.currentTab().isSearchMode = true;
                    p.currentTab().searchQuery = q;
                    refreshPaneUi(p);
                    loadPane(p);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showCreateDialog() {
        if (activePane().currentTab().isTrash()) return;
        String[] opts = {"New Folder", "New Empty File", "New Symbolic Link"};
        new AlertDialog.Builder(this)
                .setTitle("Create in " + activePane().currentTab().title())
                .setItems(opts, (d, which) -> {
                    if (which == 2) {
                        showCreateSymlinkDialog();
                        return;
                    }
                    EditText et = new EditText(this);
                    et.setHint(which == 0 ? "Folder name" : "File name");
                    et.setSingleLine(true);
                    new AlertDialog.Builder(this)
                            .setTitle(opts[which])
                            .setView(et)
                            .setPositiveButton("Create", (d2, w2) -> {
                                String name = et.getText().toString().trim();
                                if (name.isEmpty()) return;
                                String cur = activePane().currentTab().currentPath;
                                String err = (which == 0)
                                        ? NativeCore.nativeMkdir(cur, name)
                                        : NativeCore.nativeCreateEmptyFile(cur, name);
                                if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                                reloadVisiblePanes();
                            })
                            .setNegativeButton("Cancel", null)
                            .show();
                })
                .show();
    }

    private void showCreateSymlinkDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(8));

        EditText targetEt = new EditText(this);
        targetEt.setHint("Target path (e.g. /storage/emulated/0/Download)");
        box.addView(targetEt);

        EditText nameEt = new EditText(this);
        nameEt.setHint("Link name");
        box.addView(nameEt);

        new AlertDialog.Builder(this)
                .setTitle("Create Symbolic Link")
                .setView(box)
                .setPositiveButton("Create", (d, w) -> {
                    String target = targetEt.getText().toString().trim();
                    String name = nameEt.getText().toString().trim();
                    if (target.isEmpty() || name.isEmpty()) return;
                    String linkPath = new File(activePane().currentTab().currentPath, name).getAbsolutePath();
                    String err = NativeCore.nativeCreateSymlink(target, linkPath);
                    if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                    reloadVisiblePanes();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showPathInputDialog() {
        EditText et = new EditText(this);
        et.setText(activePane().currentTab().currentPath);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        et.selectAll();
        new AlertDialog.Builder(this)
                .setTitle("Go to Path")
                .setView(et)
                .setPositiveButton("Go", (d, w) -> {
                    String p = et.getText().toString().trim();
                    if (!p.isEmpty()) navigatePane(activePane(), p, true);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showPreferencesDialog() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(12));

        CheckBox cbTrash = new CheckBox(this);
        cbTrash.setText("Move deleted files to Trash by default");
        cbTrash.setChecked(mCfg.useTrash);
        box.addView(cbTrash);

        CheckBox cbConfirm = new CheckBox(this);
        cbConfirm.setText("Confirm before deleting files");
        cbConfirm.setChecked(mCfg.confirmDelete);
        box.addView(cbConfirm);

        CheckBox cbThumbs = new CheckBox(this);
        cbThumbs.setText("Show image & video thumbnails");
        cbThumbs.setChecked(mCfg.showThumbnails);
        box.addView(cbThumbs);

        CheckBox cbHidden = new CheckBox(this);
        cbHidden.setText("Show hidden files (dotfiles)");
        cbHidden.setChecked(mCfg.showHidden);
        box.addView(cbHidden);

        CheckBox cbMingle = new CheckBox(this);
        cbMingle.setText("Mingle folders with files when sorting");
        cbMingle.setChecked(mCfg.mingleDirs);
        box.addView(cbMingle);

        CheckBox cbCase = new CheckBox(this);
        cbCase.setText("Case-insensitive sorting");
        cbCase.setChecked(mCfg.sortIgnoreCase);
        box.addView(cbCase);

        TextView homeLbl = new TextView(this);
        homeLbl.setText("Default Home Path:");
        homeLbl.setPadding(0, dp(10), 0, dp(2));
        box.addView(homeLbl);

        EditText homeEt = new EditText(this);
        homeEt.setText(mCfg.homePath);
        homeEt.setSingleLine(true);
        box.addView(homeEt);

        sv.addView(box);

        new AlertDialog.Builder(this)
                .setTitle("PCManFM Preferences")
                .setView(sv)
                .setPositiveButton("Save", (d, w) -> {
                    mCfg.useTrash = cbTrash.isChecked();
                    mCfg.confirmDelete = cbConfirm.isChecked();
                    mCfg.showThumbnails = cbThumbs.isChecked();
                    mCfg.showHidden = cbHidden.isChecked();
                    mCfg.mingleDirs = cbMingle.isChecked();
                    mCfg.sortIgnoreCase = cbCase.isChecked();
                    String hp = homeEt.getText().toString().trim();
                    if (!hp.isEmpty()) mCfg.homePath = hp;
                    persistConfig();
                    rebuildSelectionButtons();
                    reloadVisiblePanes();
                })
                .setNeutralButton("About", (d, w) -> showAboutDialog())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showAboutDialog() {
        new AlertDialog.Builder(this)
                .setTitle("About PCManFM Android")
                .setMessage(
                        mEngineVersion + "\n\n" +
                        "Experimental Android 16/17 port of LXDE PCManFM backed by cross-compiled headless libfm + GLib/GIO.\n\n" +
                        "Features: Multi-tab & Dual-Pane browsing, Detailed/Compact/Icon/Thumbnail views, " +
                        "Live folder filter, Recursive search, XDG Trash, ZIP compress/extract, " +
                        "Symlinks, chmod permissions, Bookmarks, and built-in diagnostics."
                )
                .setPositiveButton("OK", null)
                .show();
    }

    private void updatePermissionBanner() {
        boolean granted = Environment.isExternalStorageManager();
        mPermissionBanner.setVisibility(granted ? View.GONE : View.VISIBLE);
    }

    private void showAllFilesPrompt() {
        new AlertDialog.Builder(this)
                .setTitle("All Files Access")
                .setMessage("PCManFM needs All Files Access to browse Internal Storage, Downloads, SD cards, and USB OTG drives.")
                .setPositiveButton("Grant Access", (d, w) -> openAllFilesSettings())
                .setNegativeButton("Later", null)
                .show();
    }

    private void openAllFilesSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } catch (Throwable t) {
            startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
        }
    }

    private void showDiagnosticsDialog() {
        final String report = DiagnosticsHelper.buildReport(this);
        ScrollView sv = new ScrollView(this);
        TextView tv = new TextView(this);
        tv.setText(report);
        tv.setTextSize(10.5f);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(14), dp(10), dp(14), dp(10));
        sv.addView(tv);

        new AlertDialog.Builder(this)
                .setTitle("PCManFM Diagnostics")
                .setView(sv)
                .setPositiveButton("Copy", (d, w) -> DiagnosticsHelper.copyToClipboard(this, report))
                .setNeutralButton("Share", (d, w) -> DiagnosticsHelper.shareText(this, report))
                .setNegativeButton("Close", null)
                .show();
    }

    // =========================================================================
    // Adapter (Detailed List, Compact, Icon Grid, Thumbnail Grid, Trash)
    // =========================================================================

    private static String humanSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb);
        return String.format(Locale.US, "%.2f GB", mb / 1024.0);
    }

    private static String badgeFor(NativeCore.FileEntry e) {
        if (e.isDir) return "DIR";
        String m = e.mimeType != null ? e.mimeType : "";
        String n = e.name.toLowerCase(Locale.US);
        if (m.startsWith("image/")) return "IMG";
        if (m.startsWith("video/")) return "VID";
        if (m.startsWith("audio/")) return "AUD";
        if (n.endsWith(".apk")) return "APK";
        if (n.endsWith(".zip") || n.endsWith(".tar") || n.endsWith(".gz") || n.endsWith(".7z")) return "ZIP";
        if (n.endsWith(".pdf")) return "PDF";
        if (m.startsWith("text/") || n.endsWith(".txt") || n.endsWith(".md") || n.endsWith(".json") || n.endsWith(".conf")) return "TXT";
        return "FILE";
    }

    private final class PaneAdapter extends BaseAdapter {
        private final Pane mPane;

        PaneAdapter(Pane pane) {
            this.mPane = pane;
        }

        @Override
        public int getCount() {
            return mPane.currentTab().isTrash() ? mPane.trashItems.size() : mPane.visibleEntries.size();
        }

        @Override
        public Object getItem(int pos) {
            return mPane.currentTab().isTrash() ? mPane.trashItems.get(pos) : mPane.visibleEntries.get(pos);
        }

        @Override public long getItemId(int pos) { return pos; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            boolean isTrash = mPane.currentTab().isTrash();
            boolean isGrid = !isTrash && (mCfg.viewMode == 2 || mCfg.viewMode == 3);
            boolean isCompact = !isTrash && mCfg.viewMode == 1;
            float zoomScale = mCfg.zoomLevel == 0 ? 0.85f : (mCfg.zoomLevel == 2 ? 1.2f : 1.0f);

            LinearLayout root = new LinearLayout(MainActivity.this);
            root.setOrientation(isGrid ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
            root.setGravity(isGrid ? Gravity.CENTER_HORIZONTAL : Gravity.CENTER_VERTICAL);
            int pad = dp(isCompact ? 6 : 8);
            root.setPadding(pad, pad, pad, pad);

            if (isTrash) {
                NativeCore.TrashItem ti = mPane.trashItems.get(position);
                boolean sel = (mPane.index == mActivePane) && mSelectedPaths.contains(ti.trashName);
                root.setBackgroundColor(sel ? COLOR_SELECTED : COLOR_BG);

                if (mSelectionMode && mPane.index == mActivePane) {
                    CheckBox cb = new CheckBox(MainActivity.this);
                    cb.setFocusable(false); cb.setClickable(false); cb.setChecked(sel);
                    root.addView(cb);
                }

                TextView badge = new TextView(MainActivity.this);
                badge.setText(ti.isDir ? "DIR" : "DEL");
                badge.setTextSize(10f);
                badge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                badge.setGravity(Gravity.CENTER);
                badge.setTextColor(ti.isDir ? COLOR_BG : COLOR_TEXT);
                badge.setBackground(pillBg(ti.isDir ? COLOR_DIR : Color.parseColor("#5C2828"), 6));
                LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(dp(40), dp(30));
                bLp.setMargins(dp(2), 0, dp(8), 0);
                root.addView(badge, bLp);

                LinearLayout col = new LinearLayout(MainActivity.this);
                col.setOrientation(LinearLayout.VERTICAL);
                TextView name = new TextView(MainActivity.this);
                name.setText(ti.trashName);
                name.setTextColor(COLOR_TEXT);
                name.setTextSize(14f);
                name.setMaxLines(1);
                name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                col.addView(name);

                TextView meta = new TextView(MainActivity.this);
                meta.setText(ti.origPath + "  •  " + ti.deletionDate);
                meta.setTextColor(COLOR_SUBTEXT);
                meta.setTextSize(10.5f);
                meta.setMaxLines(1);
                meta.setEllipsize(TextUtils.TruncateAt.START);
                col.addView(meta);
                root.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                return root;
            }

            NativeCore.FileEntry e = mPane.visibleEntries.get(position);
            boolean sel = (mPane.index == mActivePane) && mSelectedPaths.contains(e.path);
            root.setBackgroundColor(sel ? COLOR_SELECTED : (isGrid ? COLOR_SURFACE : COLOR_BG));

            if (!isGrid && mSelectionMode && mPane.index == mActivePane) {
                CheckBox cb = new CheckBox(MainActivity.this);
                cb.setFocusable(false); cb.setClickable(false); cb.setChecked(sel);
                root.addView(cb);
            }

            boolean wantThumb = mCfg.showThumbnails && ThumbnailLoader.isThumbnailSupported(e)
                    && (mCfg.viewMode == 3 || mCfg.viewMode == 2 || mCfg.viewMode == 0);
            int thumbPx = isGrid
                    ? dp(Math.round((mCfg.viewMode == 3 ? 96 : 56) * zoomScale))
                    : dp(Math.round((isCompact ? 26 : 36) * zoomScale));

            if (wantThumb) {
                ImageView iv = new ImageView(MainActivity.this);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setBackground(pillBg(COLOR_SURFACE_ALT, 6));
                LinearLayout.LayoutParams ivLp = isGrid
                        ? new LinearLayout.LayoutParams(thumbPx, thumbPx)
                        : new LinearLayout.LayoutParams(dp(42), dp(32));
                if (!isGrid) ivLp.setMargins(dp(2), 0, dp(8), 0);
                else ivLp.setMargins(0, 0, 0, dp(6));
                root.addView(iv, ivLp);
                mThumbLoader.load(e.path, e.mimeType, Math.max(96, thumbPx), iv, null);
            } else {
                TextView badge = new TextView(MainActivity.this);
                badge.setText(badgeFor(e));
                badge.setTextSize(isGrid ? 13f : 10f);
                badge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                badge.setGravity(Gravity.CENTER);
                badge.setTextColor(e.isDir ? COLOR_BG : COLOR_TEXT);
                badge.setBackground(pillBg(e.isDir ? COLOR_DIR : COLOR_SURFACE_ALT, 6));
                LinearLayout.LayoutParams bLp = isGrid
                        ? new LinearLayout.LayoutParams(thumbPx, thumbPx)
                        : new LinearLayout.LayoutParams(dp(isCompact ? 34 : 42), dp(isCompact ? 24 : 32));
                if (!isGrid) bLp.setMargins(dp(2), 0, dp(8), 0);
                else bLp.setMargins(0, 0, 0, dp(6));
                root.addView(badge, bLp);
            }

            if (isGrid) {
                TextView name = new TextView(MainActivity.this);
                name.setText((sel ? "✓ " : "") + e.name);
                name.setTextColor(e.isHidden ? COLOR_SUBTEXT : COLOR_TEXT);
                name.setTextSize(12f * zoomScale);
                name.setGravity(Gravity.CENTER);
                name.setMaxLines(2);
                name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                name.setTypeface(e.isDir ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                root.addView(name);
            } else {
                LinearLayout col = new LinearLayout(MainActivity.this);
                col.setOrientation(LinearLayout.VERTICAL);

                TextView name = new TextView(MainActivity.this);
                name.setText(e.isSymlink ? (e.name + " → " + e.linkTarget) : e.name);
                name.setTextColor(e.isHidden ? COLOR_SUBTEXT : COLOR_TEXT);
                name.setTextSize((isCompact ? 12.5f : 14f) * zoomScale);
                name.setMaxLines(1);
                name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                name.setTypeface(e.isDir ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                col.addView(name);

                if (!isCompact) {
                    TextView meta = new TextView(MainActivity.this);
                    String dateStr = e.mtime > 0 ? mDateFmt.format(new Date(e.mtime * 1000L)) : "";
                    String sizeStr = e.isDir ? "Folder" : humanSize(e.size);
                    meta.setText(sizeStr + "  •  " + dateStr + "  •  " + e.permissions);
                    meta.setTextColor(COLOR_SUBTEXT);
                    meta.setTextSize(10.5f * zoomScale);
                    meta.setMaxLines(1);
                    col.addView(meta);
                }
                root.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }
            return root;
        }
    }
}
