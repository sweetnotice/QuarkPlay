package com.quarkplay.app.ui;

import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.quarkplay.app.HistoryStore;
import com.quarkplay.app.R;
import com.quarkplay.app.SettingsStore;
import com.quarkplay.app.net.QuarkClient;
import com.quarkplay.app.net.QuarkFile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 网盘首页：底部双 Tab（网盘 / 最近播放）+ 顶部模式胶囊（我的网盘 / 预设）+ 设置入口。 */
public class DriveActivity extends BaseActivity {
    private static final int TYPE_SECTION = 0, TYPE_FILE = 1;
    private static final int TAB_DRIVE = 0, TAB_RECENT = 1;

    private RecyclerView recycler, rvRecent;
    private LinearLayout recentPanel;
    private TextView tvPath, tvEmpty, tvRecentEmpty, tvNickname, tvPresetChip;
    private TextView tvTabDrive, tvTabRecent;
    private ImageView ivTabDrive, ivTabRecent;
    private View indTabDrive, indTabRecent, btnSort, btnRefresh;
    private ProgressBar progress;
    private QuarkClient client;
    private SettingsStore settings;
    private HistoryStore history;
    private com.quarkplay.app.net.ThumbnailLoader thumbs;
    private final List<Row> rows = new ArrayList<>();
    private Adapter adapter;
    private RecentAdapter recentAdapter;
    private final List<String[]> pathStack = new ArrayList<>(); // [fid, name]
    private boolean firstResume = true;
    private boolean loading = false;
    private int currentTab = TAB_DRIVE;
    /** 分区变化（切换我的网盘/预设、增删预设、清空历史）后需要重新加载两端内容。 */
    private boolean dirtyFiles = true, dirtyRecent = true;
    private int dirReqGen = 0;
    private String appliedRootKey = "";
    private SideSheet presetSheet;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        settings = SettingsStore.get(this);
        if (!QuarkClient.looksLikeCookie(settings.getCookie())) {
            goLogin();
            return;
        }
        setContentView(R.layout.activity_drive);
        Ui.applyInsets(findViewById(R.id.drive_root));
        recycler = findViewById(R.id.recycler);
        rvRecent = findViewById(R.id.rv_recent_list);
        recentPanel = findViewById(R.id.recent_panel);
        tvPath = findViewById(R.id.tv_path);
        tvEmpty = findViewById(R.id.tv_empty);
        tvRecentEmpty = findViewById(R.id.tv_recent_empty);
        tvNickname = findViewById(R.id.tv_nickname);
        tvPresetChip = findViewById(R.id.btn_preset_mode);
        progress = findViewById(R.id.progress);
        btnSort = findViewById(R.id.btn_sort);
        btnRefresh = findViewById(R.id.btn_refresh);
        tvTabDrive = findViewById(R.id.tv_tab_drive);
        tvTabRecent = findViewById(R.id.tv_tab_recent);
        ivTabDrive = findViewById(R.id.iv_tab_drive);
        ivTabRecent = findViewById(R.id.iv_tab_recent);
        indTabDrive = findViewById(R.id.ind_tab_drive);
        indTabRecent = findViewById(R.id.ind_tab_recent);
        client = QuarkClient.get(this);
        history = HistoryStore.get(this);
        thumbs = com.quarkplay.app.net.ThumbnailLoader.get(this);

        updateHeader();
        adapter = new Adapter();
        recycler.setLayoutManager(new LinearLayoutManager(this));
        recycler.setAdapter(adapter);
        recentAdapter = new RecentAdapter();
        rvRecent.setLayoutManager(new LinearLayoutManager(this));
        rvRecent.setAdapter(recentAdapter);

        findViewById(R.id.btn_refresh).setOnClickListener(v -> loadDir(currentFid(), true));
        findViewById(R.id.btn_sort).setOnClickListener(v -> showSortDialog());
        findViewById(R.id.btn_settings).setOnClickListener(v -> openSettings());
        tvPresetChip.setOnClickListener(v -> showPresetDialog());
        findViewById(R.id.tab_drive).setOnClickListener(v -> switchTab(TAB_DRIVE));
        findViewById(R.id.tab_recent).setOnClickListener(v -> switchTab(TAB_RECENT));

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (currentTab == TAB_RECENT) {
                    // 规格：在「最近播放」Tab 按返回键直接退出应用
                    finish();
                } else if (pathStack.size() > 1) {
                    pathStack.remove(pathStack.size() - 1);
                    loadDir(currentFid(), false);
                } else {
                    finish();
                }
            }
        });

        setupInitialRoot();
        updateTabUi();
        loadDir(currentFid(), true);

        // 校验登录态（顺带刷新昵称）
        client.fetchAccount(new QuarkClient.Cb<String>() {
            @Override public void onOk(String nickname) {
                settings.setNickname(nickname);
                tvNickname.setText(nickname);
            }
            @Override public void onErr(String message) {
                if (isFinishing() || isDestroyed()) return;
                if (isAuthError(message)) {
                    settings.logout();
                    goLogin();
                    return;
                }
                Toast.makeText(DriveActivity.this, message, Toast.LENGTH_LONG).show();
            }
        });
    }

    // ---------------------------------------------------------------- 顶部与 Tab

    private void updateHeader() {
        tvNickname.setText(settings.getNickname().isEmpty() ? "已登录" : settings.getNickname());
        boolean preset = settings.isPresetMode();
        String name = settings.getActivePreset();
        tvPresetChip.setText(preset ? "预设 · " + name + "  ▾" : "我的网盘  ▾");
    }

    private void updateTabUi() {
        boolean drive = currentTab == TAB_DRIVE;
        recycler.setVisibility(drive ? View.VISIBLE : View.GONE);
        if (drive) {
            tvEmpty.setVisibility(rows.isEmpty() && !loading ? View.VISIBLE : View.GONE);
        } else {
            tvEmpty.setVisibility(View.GONE);
        }
        if (drive) tvRecentEmpty.setVisibility(View.GONE);
        recentPanel.setVisibility(drive ? View.GONE : View.VISIBLE);
        btnSort.setVisibility(drive ? View.VISIBLE : View.GONE);
        btnRefresh.setVisibility(drive ? View.VISIBLE : View.GONE);
        // 根目录隐藏冗余路径文本，子目录才显示
        boolean showPath = drive && pathStack.size() > 1;
        tvPath.setVisibility(showPath ? View.VISIBLE : View.GONE);
        tvTabDrive.setTextColor(getColor(drive ? R.color.primary : R.color.muted));
        tvTabDrive.setTypeface(null, drive ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        ivTabDrive.setImageTintList(android.content.res.ColorStateList.valueOf(getColor(drive ? R.color.primary : R.color.muted)));
        indTabDrive.setVisibility(drive ? View.VISIBLE : View.INVISIBLE);
        tvTabRecent.setTextColor(getColor(!drive ? R.color.primary : R.color.muted));
        tvTabRecent.setTypeface(null, !drive ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        ivTabRecent.setImageTintList(android.content.res.ColorStateList.valueOf(getColor(!drive ? R.color.primary : R.color.muted)));
        indTabRecent.setVisibility(!drive ? View.VISIBLE : View.INVISIBLE);
    }

    private void switchTab(int tab) {
        if (currentTab == tab) return;
        currentTab = tab;
        updateTabUi();
        if (tab == TAB_DRIVE) {
            // 保留上次目录状态；仅在数据变脏（清空历史/切换分区等）时重新加载
            if (dirtyFiles) loadDir(currentFid(), false);
        } else {
            refreshRecentList();
        }
    }

    /** 刷新最近播放 Tab（按当前分区查询），同时更新空状态。 */
    private void refreshRecentList() {
        List<HistoryStore.Record> recs = history.recentAll(settings.currentPartition());
        recentAdapter.setItems(recs);
        dirtyRecent = false;
        boolean empty = recs.isEmpty();
        tvRecentEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
        rvRecent.setVisibility(empty ? View.GONE : View.VISIBLE);
    }

    // ---------------------------------------------------------------- 目录与文件

    private String currentFid() {
        return pathStack.isEmpty() ? "0" : pathStack.get(pathStack.size() - 1)[0];
    }

    private String currentPathName() {
        return pathStack.isEmpty() ? "我的网盘" : pathStack.get(pathStack.size() - 1)[1];
    }

    /** 按当前模式（我的网盘 / 预设模式）重建根目录栈。 */
    private void setupInitialRoot() {
        pathStack.clear();
        if (settings.isPresetMode()) {
            String active = settings.getActivePreset();
            for (SettingsStore.Preset p : settings.getPresets()) {
                if (p.name.equals(active)) {
                    pathStack.add(new String[]{p.fid, "预设·" + p.name});
                    appliedRootKey = modeKey();
                    return;
                }
            }
            // 预设已被删除或不存在：退回普通模式
            settings.setPresetMode(false);
            settings.setActivePreset("");
        }
        pathStack.add(new String[]{"0", "我的网盘"});
        appliedRootKey = modeKey();
    }

    private String modeKey() {
        return settings.isPresetMode() ? "preset:" + settings.getActivePreset() : "";
    }

    private boolean presetExists(String name) {
        for (SettingsStore.Preset p : settings.getPresets()) if (p.name.equals(name)) return true;
        return false;
    }

    /** 当前目录的真实网盘路径（不带「预设·名称」伪前缀；预设根用预设原始 pathName 作为基础路径）。 */
    private String currentDirRealPath() {
        List<String> parts = new ArrayList<>();
        if (settings.isPresetMode()) {
            for (SettingsStore.Preset p : settings.getPresets()) {
                if (p.name.equals(settings.getActivePreset()) && p.pathName != null) {
                    for (String seg : p.pathName.split(" / ")) {
                        String s = seg.trim();
                        if (s.isEmpty() || s.startsWith("预设·") || s.equals("我的网盘") || s.equals("根目录")) continue;
                        parts.add(s);
                    }
                    break;
                }
            }
        } else {
            parts.add("我的网盘");
        }
        for (int i = 1; i < pathStack.size(); i++) parts.add(pathStack.get(i)[1]);
        StringBuilder sb = new StringBuilder();
        for (String s : parts) {
            if (sb.length() > 0) sb.append(" / ");
            sb.append(s);
        }
        return sb.toString();
    }

    /** 顶部胶囊：打开统一「浏览模式」侧边面板（我的网盘 / 预设 / 新增 / 删除）。 */
    private void showPresetDialog() {
        View v = LayoutInflater.from(this).inflate(R.layout.sheet_preset, null);
        final SideSheet dlg = new SideSheet(this);
        presetSheet = dlg;
        dlg.setOnDismissListener(() -> {
            if (presetSheet == dlg) presetSheet = null;
        });
        dlg.setContent(v);
        View close = v.findViewById(R.id.side_close);
        if (close != null) close.setOnClickListener(x -> dlg.dismiss());
        final LinearLayout list = v.findViewById(R.id.preset_list);
        final TextView hint = v.findViewById(R.id.tv_preset_hint);
        renderPresetSheetList(list, hint, dlg);

        v.findViewById(R.id.btn_preset_add).setOnClickListener(x -> {
            String dirPath = currentDirRealPath();
            String fid = currentFid();
            dlg.dismiss();
            addPresetDialog(settings.getPresets(), fid, dirPath);
        });
        dlg.show();
    }

    private void renderPresetSheetList(final LinearLayout list, final TextView hint, final SideSheet dlg) {
        list.removeAllViews();
        final List<SettingsStore.Preset> presets = settings.getPresets();
        list.addView(presetRow(
                "我的网盘", "默认模式 · 浏览整个网盘", !settings.isPresetMode(),
                () -> {
                    dlg.dismiss();
                    settings.setPresetMode(false);
                    settings.setActivePreset("");
                    switchRoot();
                    toast("已切换到：我的网盘");
                }, null));

        for (final SettingsStore.Preset p : presets) {
            boolean selected = settings.isPresetMode() && p.name.equals(settings.getActivePreset());
            list.addView(presetRow(
                    "预设 · " + p.name, "绑定目录：" + (p.pathName.isEmpty() ? "根目录" : p.pathName),
                    selected,
                    () -> {
                        if (!presetExists(p.name)) {
                            toast("该预设已被删除");
                            renderPresetSheetList(list, hint, dlg);
                            switchRoot();
                            return;
                        }
                        dlg.dismiss();
                        settings.setPresetMode(true);
                        settings.setActivePreset(p.name);
                        switchRoot();
                        toast("已切换到预设：" + p.name);
                    },
                    () -> confirmDeletePreset(p.name, () -> renderPresetSheetList(list, hint, dlg))));
        }
        hint.setText(presets.isEmpty()
                ? "还没有预设：点下方按钮把当前目录保存成「学习 / 助眠」这类快捷入口"
                : "切换后网盘与最近播放都会按所选分区展示");
    }

    /** 预设面板里的一行：主标题 + 副标题 + 选中勾 + 可选删除按钮。 */
    private View presetRow(String title, String subtitle, boolean selected,
                           Runnable onClick, Runnable onDelete) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        int padV = (int) (12 * getResources().getDisplayMetrics().density);
        row.setPadding(padV, padV, padV, padV);
        row.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        if (selected) {
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(getColor(R.color.secondary_container));
            bg.setCornerRadius((int) (10 * getResources().getDisplayMetrics().density));
            row.setBackground(bg);
        } else {
            android.util.TypedValue tvAttr = new android.util.TypedValue();
            getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tvAttr, true);
            if (tvAttr.resourceId != 0) row.setBackgroundResource(tvAttr.resourceId);
        }

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        mid.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextSize(15);
        tvTitle.setSingleLine(true);
        tvTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tvTitle.setTextColor(selected ? getColor(R.color.primary) : getColor(R.color.text));
        tvTitle.setTypeface(null, selected ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        mid.addView(tvTitle);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView tvSub = new TextView(this);
            tvSub.setText(subtitle);
            tvSub.setTextSize(12);
            tvSub.setSingleLine(true);
            tvSub.setEllipsize(android.text.TextUtils.TruncateAt.END);
            tvSub.setTextColor(getColor(R.color.muted));
            mid.addView(tvSub);
        }
        row.addView(mid);

        if (onDelete != null) {
            ImageButton del = new ImageButton(this);
            int sz = (int) (36 * getResources().getDisplayMetrics().density);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(sz, sz);
            dlp.leftMargin = (int) (6 * getResources().getDisplayMetrics().density);
            del.setLayoutParams(dlp);
            del.setBackgroundResource(android.R.color.transparent);
            del.setImageResource(R.drawable.ic_close);
            del.setColorFilter(getColor(R.color.muted));
            del.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            del.setContentDescription("删除预设");
            del.setOnClickListener(x -> onDelete.run());
            row.addView(del);
        }

        ImageView check = new ImageView(this);
        int csz = (int) (20 * getResources().getDisplayMetrics().density);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(csz, csz);
        clp.leftMargin = (int) (8 * getResources().getDisplayMetrics().density);
        check.setLayoutParams(clp);
        check.setImageResource(R.drawable.ic_check);
        check.setColorFilter(getColor(R.color.primary));
        check.setVisibility(selected ? View.VISIBLE : View.INVISIBLE);
        row.addView(check);

        row.setOnClickListener(x -> onClick.run());
        return row;
    }

    /** 分区切换/预设变化后：两端内容同步刷新。 */
    private void switchRoot() {
        setupInitialRoot();
        updateHeader();
        dirtyFiles = true;
        dirtyRecent = true;
        if (currentTab == TAB_RECENT) refreshRecentList();
        loadDir(currentFid(), true);
    }

    /** 从文件行「…」菜单把某个文件夹直接设为预设绑定。 */
    private void addPresetFromFolder(QuarkFile folder) {
        List<SettingsStore.Preset> presets = settings.getPresets();
        addPresetDialog(presets, folder.fid, currentDirRealPath());
    }

    private void addPresetDialog(List<SettingsStore.Preset> presets, final String fid, final String pathName) {
        final EditText et = new EditText(this);
        et.setHint("\u9884\u8BBE\u540D\u79F0\uFF0C\u4F8B\u5982\uFF1A\u5B66\u4E60\u3001\u52A9\u7720");
        et.setTextSize(14);
        int pad = (int) (18 * getResources().getDisplayMetrics().density);
        FrameLayout box = new FrameLayout(this);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(et);
        final String title = "\u65B0\u589E\u9884\u8BBE \u00B7 " + (pathName == null || pathName.isEmpty() ? "\u6839\u76EE\u5F55" : pathName);
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(box)
                .setNegativeButton("\u53D6\u6D88", null)
                .setPositiveButton("\u4FDD\u5B58", null)
                .create();
        dlg.setOnShowListener(d -> {
            android.widget.Button b = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
            b.setOnClickListener(v -> {
                String name = et.getText().toString().trim();
                if (name.isEmpty()) {
                    toast("\u8BF7\u8F93\u5165\u9884\u8BBE\u540D\u79F0");
                    return;
                }
                List<SettingsStore.Preset> latest = new ArrayList<>(settings.getPresets());
                for (SettingsStore.Preset p : latest) {
                    if (p.name.equals(name)) {
                        toast("\u5DF2\u6709\u540C\u540D\u9884\u8BBE\uFF1A" + name);
                        return;
                    }
                }
                latest.add(new SettingsStore.Preset(name, fid, pathName == null ? "" : pathName));
                settings.setPresets(latest);
                settings.setPresetMode(true);
                settings.setActivePreset(name);
                dlg.dismiss();
                switchRoot();
                toast("\u5DF2\u65B0\u589E\u5E76\u5207\u6362\u5230\u9884\u8BBE\uFF1A" + name);
            });
        });
        dlg.show();
    }

    private void deletePresetDialog(List<SettingsStore.Preset> presets) {
        final String[] names = new String[presets.size()];
        for (int i = 0; i < presets.size(); i++) names[i] = presets.get(i).name;
        new AlertDialog.Builder(this)
                .setTitle("删除预设")
                .setItems(names, (d, which) -> confirmDeletePreset(presets.get(which).name))
                .show();
    }

    /** 删除预设：弹窗说明并确认，同时清理该预设分区的最近播放记录与续播进度。 */
    private void confirmDeletePreset(String presetName) { confirmDeletePreset(presetName, null); }

    private void confirmDeletePreset(String presetName, final Runnable afterDelete) {
        new AlertDialog.Builder(this)
                .setTitle("删除预设")
                .setMessage("删除预设「" + presetName + "」？\n\n将同时删除该预设的最近播放记录与续播进度；网盘里的文件夹和文件不会受影响。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (d, w) -> {
                    List<SettingsStore.Preset> list = settings.getPresets();
                    for (int i = list.size() - 1; i >= 0; i--) {
                        if (list.get(i).name.equals(presetName)) list.remove(i);
                    }
                    settings.setPresets(list);
                    history.clearPartition(SettingsStore.presetPartition(presetName));
                    boolean wasActive = settings.isPresetMode() && presetName.equals(settings.getActivePreset());
                    if (presetName.equals(settings.getActivePreset())) {
                        settings.setPresetMode(false);
                        settings.setActivePreset("");
                    }
                    if (wasActive) switchRoot();
                    else dirtyRecent = true;
                    if (afterDelete != null) afterDelete.run();
                    toast("已删除预设：" + presetName);
                }).show();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private void goLogin() {
        Intent i = new Intent(this, LoginActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
        finish();
    }

    private void loadDir(final String fid, boolean silentRefresh) {
        final int gen = ++dirReqGen;
        loading = true;
        progress.setVisibility(View.VISIBLE);
        if (currentTab == TAB_DRIVE) tvEmpty.setVisibility(View.GONE);
        updatePathText();

        final String sort = settings.getSort();
        client.listDir(fid, sort, new QuarkClient.Cb<List<QuarkFile>>() {
            @Override public void onOk(List<QuarkFile> files) {
                if (gen != dirReqGen || isFinishing() || isDestroyed()) return;
                loading = false;
                progress.setVisibility(View.GONE);
                buildRows(fid, files);
            }
            @Override public void onErr(String message) {
                if (gen != dirReqGen || isFinishing() || isDestroyed()) return;
                loading = false;
                progress.setVisibility(View.GONE);
                if (isAuthError(message)) {
                    settings.logout();
                    Toast.makeText(DriveActivity.this, message, Toast.LENGTH_LONG).show();
                    goLogin();
                    return;
                }
                if (!fid.equals(currentFid())) {
                    loadDir(currentFid(), true);
                    return;
                }
                rows.clear();
                adapter.progressMap = new HashMap<>();
                adapter.notifyDataSetChanged();
                if (currentTab == TAB_DRIVE) {
                    tvEmpty.setText("加载失败：" + message + "\n点右上角刷新重试");
                    tvEmpty.setVisibility(View.VISIBLE);
                }
                Toast.makeText(DriveActivity.this, message, Toast.LENGTH_LONG).show();
            }
        });
    }

    private void updatePathText() {
        StringBuilder sb = new StringBuilder();
        for (String[] p : pathStack) sb.append(" / ").append(p[1]);
        tvPath.setText(sb.toString());
        tvPath.setVisibility(currentTab == TAB_DRIVE && pathStack.size() > 1 ? View.VISIBLE : View.GONE);
    }

    private static boolean isAuthError(String m) {
        return m != null && (m.contains("require login") || m.contains("尚未登录") || m.contains("登录状态已失效"));
    }

    private void buildRows(String fid, List<QuarkFile> files) {
        dirtyFiles = false;
        // 列表响应里带缩略图时，顺便回填当前分区历史记录（最近播放卡片即可显示封面）
        String part = settings.currentPartition();
        for (QuarkFile f : files) {
            if (!f.dir && f.thumbnail != null && !f.thumbnail.isEmpty()) {
                history.updateThumbnail(part, f.fid, f.thumbnail);
            }
        }
        rows.clear();
        Map<String, Float> progressMap = new HashMap<>();
        for (HistoryStore.Record r : history.recentAll(part)) {
            progressMap.put(r.fid, r.durationMs > 0 ? Math.min(1f, r.positionMs / (float) r.durationMs) : 0f);
        }

        int shown = 0;
        for (QuarkFile f : files) {
            if (f.dir || f.isVideo) {
                rows.add(file(f));
                shown++;
            }
        }
        adapter.progressMap = progressMap;
        adapter.notifyDataSetChanged();
        if (shown == 0 && currentTab == TAB_DRIVE) {
            tvEmpty.setText("这里还没有视频或文件夹\n把视频放进夸克网盘后回来刷新");
            tvEmpty.setVisibility(View.VISIBLE);
        } else if (currentTab == TAB_DRIVE) {
            tvEmpty.setVisibility(View.GONE);
        }
    }

    private static Row file(QuarkFile f) {
        Row r = new Row();
        r.type = TYPE_FILE;
        r.file = f;
        return r;
    }

    private void openFile(QuarkFile f) {
        if (f.dir) {
            pathStack.add(new String[]{f.fid, f.name});
            loadDir(f.fid, false);
        } else {
            // 列表里拿到的缩略图带回当前分区历史记录
            if (f.thumbnail != null && !f.thumbnail.isEmpty()) {
                history.updateThumbnail(settings.currentPartition(), f.fid, f.thumbnail);
            }
            play(f.fid, f.name, currentFid(), f.size, f.thumbnail, settings.currentPartition());
        }
    }

    private void play(String fid, String name, String pdirFid, long size, String thumbnail, String partition) {
        Intent i = new Intent(this, PlayerActivity.class);
        i.putExtra(PlayerActivity.EXTRA_FID, fid);
        i.putExtra(PlayerActivity.EXTRA_NAME, name);
        i.putExtra(PlayerActivity.EXTRA_PDIR_FID, pdirFid == null ? "" : pdirFid);
        i.putExtra(PlayerActivity.EXTRA_SIZE, size);
        i.putExtra(PlayerActivity.EXTRA_PARTITION, partition == null ? HistoryStore.PARTITION_DEFAULT : partition);
        if (thumbnail != null && !thumbnail.isEmpty()) {
            i.putExtra(PlayerActivity.EXTRA_THUMB, thumbnail);
        }
        startActivity(i);
    }

    /** 排序方式菜单：按名称 / 更新时间 / 大小，升降序均可；选择后持久化并重新加载当前目录。 */
    private void showSortDialog() {
        final String[] sorts = {
                QuarkClient.SORT_UPDATED_DESC, QuarkClient.SORT_UPDATED_ASC,
                QuarkClient.SORT_NAME_ASC, QuarkClient.SORT_NAME_DESC,
                QuarkClient.SORT_SIZE_DESC, QuarkClient.SORT_SIZE_ASC
        };
        final String[] labels = {
                "按更新时间（新 → 旧）", "按更新时间（旧 → 新）",
                "按名称（A → Z）", "按名称（Z → A）",
                "按大小（大 → 小）", "按大小（小 → 大）"
        };
        int checked = 0;
        String cur = settings.getSort();
        for (int i = 0; i < sorts.length; i++) if (sorts[i].equals(cur)) checked = i;
        new AlertDialog.Builder(this)
                .setTitle("排序方式")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    settings.setSort(sorts[which]);
                    d.dismiss();
                    toast("已切换到：" + labels[which]);
                    loadDir(currentFid(), false);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showFileMenu(QuarkFile f) {
        if (f.dir) {
            String[] items = {"进入文件夹", "设为预设（绑定此文件夹）"};
            new AlertDialog.Builder(this)
                    .setTitle(f.name)
                    .setItems(items, (d, which) -> {
                        if (which == 0) openFile(f);
                        else addPresetFromFolder(f);
                    }).show();
        } else {
            boolean hasHis = history.find(settings.currentPartition(), f.fid) != null;
            String[] items = hasHis ? new String[]{"播放", "从播放历史移除"} : new String[]{"播放"};
            new AlertDialog.Builder(this)
                    .setTitle(f.name)
                    .setItems(items, (d, which) -> {
                        if (which == 0) openFile(f);
                        else {
                            history.remove(settings.currentPartition(), f.fid);
                            toast("已从播放历史移除");
                            loadDir(currentFid(), false);
                        }
                    }).show();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (firstResume) { firstResume = false; return; }
        if (!QuarkClient.looksLikeCookie(settings.getCookie())) { goLogin(); return; }
        if (!modeKey().equals(appliedRootKey)) {
            switchRoot();
            return;
        }
        updateHeader();
        loadDir(currentFid(), true);
        if (currentTab == TAB_RECENT) refreshRecentList();
    }

    @Override protected void onDestroy() {
        if (presetSheet != null) {
            presetSheet.dismissImmediately();
            presetSheet = null;
        }
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 适配器

    static class Row {
        int type;
        QuarkFile file;
    }

    private class Adapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
        Map<String, Float> progressMap = new HashMap<>();

        @Override public int getItemViewType(int position) { return rows.get(position).type; }
        @Override public int getItemCount() { return rows.size(); }

        @NonNull @Override public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            LayoutInflater inf = LayoutInflater.from(parent.getContext());
            return new FileVH(inf.inflate(R.layout.item_file, parent, false));
        }

        @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            Row row = rows.get(position);
            FileVH h = (FileVH) holder;
            QuarkFile f = row.file;
            h.name.setText(f.name);
            if (f.dir) {
                h.icon.setImageResource(R.drawable.ic_folder);
                h.icon.setVisibility(View.VISIBLE);
                h.thumb.setTag(null);
                h.thumb.setVisibility(View.GONE);
                h.thumb.setImageDrawable(null);
                h.meta.setText("文件夹");
            } else {
                float p = progressMap.getOrDefault(f.fid, -1f);
                String meta = Ui.formatSize(f.size);
                if (p >= 0.005f && p < 0.995f) meta += " · 已看 " + Math.round(p * 100) + "%";
                h.meta.setText(meta);
                // 视频底层始终是播放图标；有缩略图时加载成功后覆盖其上
                h.icon.setImageResource(R.drawable.ic_video);
                h.icon.setVisibility(View.VISIBLE);
                if (f.thumbnail != null && !f.thumbnail.isEmpty()) {
                    thumbs.bind(h.thumb, f.thumbnail);
                } else {
                    h.thumb.setTag(null);
                    h.thumb.setVisibility(View.GONE);
                    h.thumb.setImageDrawable(null);
                }
            }
            h.root.setOnClickListener(v -> openFile(f));
            h.more.setOnClickListener(v -> showFileMenu(f));
            h.root.setOnLongClickListener(v -> { showFileMenu(f); return true; });
        }

        class FileVH extends RecyclerView.ViewHolder {
            View root;
            ImageView icon, thumb;
            TextView name, meta;
            ImageButton more;
            FileVH(View v) {
                super(v);
                root = v.findViewById(R.id.item_root);
                icon = v.findViewById(R.id.iv_icon);
                thumb = v.findViewById(R.id.iv_thumb);
                name = v.findViewById(R.id.tv_name);
                meta = v.findViewById(R.id.tv_meta);
                more = v.findViewById(R.id.btn_item_more);
            }
        }
    }

    /** 最近播放纵向列表（当前分区）。 */
    private class RecentAdapter extends RecyclerView.Adapter<RecentAdapter.VH> {
        List<HistoryStore.Record> items = new ArrayList<>();

        @Override public int getItemCount() { return items.size(); }

        void setItems(List<HistoryStore.Record> list) {
            items = list == null ? new ArrayList<>() : list;
            notifyDataSetChanged();
        }

        @NonNull @Override public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_recent_row, parent, false);
            return new VH(v);
        }

        @Override public void onBindViewHolder(@NonNull VH h, int position) {
            HistoryStore.Record r = items.get(position);
            h.name.setText(r.name);
            float p = r.durationMs > 0 ? Math.min(1f, r.positionMs / (float) r.durationMs) : 0f;
            String meta = "看到 " + Ui.formatDuration(r.positionMs);
            if (r.durationMs > 0) meta += " / " + Ui.formatDuration(r.durationMs) + " · 已看 " + Math.round(p * 100) + "%";
            meta += " · " + Ui.timeAgo(r.updatedAt);
            h.meta.setText(meta);
            h.pb.setProgress((int) Math.round(p * 1000));
            String rThumb = r.thumbnail;
            if (rThumb == null || rThumb.isEmpty()) {
                rThumb = com.quarkplay.app.net.ThumbnailLoader.urlForFid(r.fid);
            }
            thumbs.bind(h.thumb, rThumb);
            final String thumbForPlay = rThumb;
            h.itemView.setOnClickListener(v -> play(r.fid, r.name, r.pdirFid, r.size, thumbForPlay,
                    r.partition == null ? HistoryStore.PARTITION_DEFAULT : r.partition));
            h.itemView.setOnLongClickListener(v -> {
                new AlertDialog.Builder(DriveActivity.this)
                        .setTitle("移除历史记录")
                        .setMessage("从播放历史中移除「" + r.name + "」？")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("移除", (d, w) -> {
                            history.remove(r.partition == null ? HistoryStore.PARTITION_DEFAULT : r.partition, r.fid);
                            refreshRecentList();
                        }).show();
                return true;
            });
        }

        class VH extends RecyclerView.ViewHolder {
            ImageView thumb;
            TextView name, meta;
            ProgressBar pb;
            VH(View v) {
                super(v);
                thumb = v.findViewById(R.id.iv_recent_thumb);
                name = v.findViewById(R.id.tv_name);
                meta = v.findViewById(R.id.tv_meta);
                pb = v.findViewById(R.id.pb_progress);
            }
        }
    }
}
