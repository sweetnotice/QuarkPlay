package com.quarkplay.app.ui;

import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.quarkplay.app.HistoryStore;
import com.quarkplay.app.QuarkPlayApp;
import com.quarkplay.app.R;
import com.quarkplay.app.SettingsStore;
import com.quarkplay.app.net.QuarkClient;

import java.util.List;

/** 设置页：主题、字幕样式、播放偏好、预设管理、账号与数据。 */
public class SettingsActivity extends BaseActivity {
    private SettingsStore settings;
    private MaterialButtonToggleGroup toggleTheme, toggleSubSize, toggleSubPos;
    private MaterialSwitch switchOrig, switchTrans, switchNormalize, switchAutoExt;
    private SeekBar sbBgAlpha;
    private TextView tvBgAlpha;
    private LinearLayout presetsContainer;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        settings = SettingsStore.get(this);

        findViewById(R.id.btn_settings_back).setOnClickListener(v -> finish());
        Ui.applyInsets(findViewById(R.id.settings_root));

        bindTheme();
        bindSubtitleStyle();
        bindPlayback();
        bindPresets();
        bindAccount();
    }

    // ---------------------------------------------------------------- 主题

    private void bindTheme() {
        toggleTheme = findViewById(R.id.toggle_theme);
        toggleTheme.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (!isChecked) return;
            int mode;
            if (checkedId == R.id.btn_theme_light) mode = SettingsStore.THEME_LIGHT;
            else if (checkedId == R.id.btn_theme_dark) mode = SettingsStore.THEME_DARK;
            else mode = SettingsStore.THEME_SYSTEM;
            if (mode == settings.getThemeMode()) return;
            settings.setThemeMode(mode);
            QuarkPlayApp.applyTheme(mode);
        });
        int mode = settings.getThemeMode();
        int id = mode == SettingsStore.THEME_LIGHT ? R.id.btn_theme_light
                : mode == SettingsStore.THEME_DARK ? R.id.btn_theme_dark : R.id.btn_theme_system;
        toggleTheme.check(id);
    }

    // ---------------------------------------------------------------- 字幕样式

    private void bindSubtitleStyle() {
        toggleSubSize = findViewById(R.id.toggle_sub_size);
        toggleSubPos = findViewById(R.id.toggle_sub_pos);
        switchOrig = findViewById(R.id.switch_show_orig);
        switchTrans = findViewById(R.id.switch_show_trans);
        sbBgAlpha = findViewById(R.id.sb_bg_alpha);
        tvBgAlpha = findViewById(R.id.tv_bg_alpha);

        toggleSubSize.check(sizeId(settings.getSubtitleSizeLevel()));
        toggleSubSize.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (!isChecked) return;
            int level = checkedId == R.id.btn_size_small ? 0
                    : checkedId == R.id.btn_size_large ? 2
                    : checkedId == R.id.btn_size_xlarge ? 3 : 1;
            settings.setSubtitleSizeLevel(level);
        });

        toggleSubPos.check(posId(settings.getSubtitlePositionLevel()));
        toggleSubPos.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (!isChecked) return;
            int level = checkedId == R.id.btn_pos_low ? 0 : checkedId == R.id.btn_pos_high ? 2 : 1;
            settings.setSubtitlePositionLevel(level);
        });

        switchOrig.setChecked(settings.isShowSubtitleOriginal());
        switchOrig.setOnCheckedChangeListener((b, on) -> settings.setShowSubtitleOriginal(on));
        switchTrans.setChecked(settings.isShowSubtitleTranslation());
        switchTrans.setOnCheckedChangeListener((b, on) -> settings.setShowSubtitleTranslation(on));
        bindSwitchRow(switchOrig);
        bindSwitchRow(switchTrans);

        sbBgAlpha.setProgress(settings.getSubtitleBgAlpha());
        tvBgAlpha.setText(settings.getSubtitleBgAlpha() + "%");
        sbBgAlpha.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                tvBgAlpha.setText(progress + "%");
                if (fromUser) settings.setSubtitleBgAlpha(progress);
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) { }
            @Override public void onStopTrackingTouch(SeekBar seekBar) { }
        });
    }

    private static int sizeId(int level) {
        if (level <= 0) return R.id.btn_size_small;
        if (level == 2) return R.id.btn_size_large;
        if (level >= 3) return R.id.btn_size_xlarge;
        return R.id.btn_size_medium;
    }

    private static int posId(int level) {
        if (level <= 0) return R.id.btn_pos_low;
        if (level >= 2) return R.id.btn_pos_high;
        return R.id.btn_pos_mid;
    }

    // ---------------------------------------------------------------- 播放偏好

    private void bindPlayback() {
        switchNormalize = findViewById(R.id.switch_normalize);
        switchAutoExt = findViewById(R.id.switch_auto_ext_sub);

        switchNormalize.setChecked(settings.isNormalizeOn());
        switchNormalize.setOnCheckedChangeListener((b, on) -> settings.setNormalizeOn(on));
        switchAutoExt.setChecked(settings.isAutoExternalSubtitle());
        switchAutoExt.setOnCheckedChangeListener((b, on) -> settings.setAutoExternalSubtitle(on));
        bindSwitchRow(switchNormalize);
        bindSwitchRow(switchAutoExt);
    }

    // ---------------------------------------------------------------- 预设管理

    private void bindPresets() {
        presetsContainer = findViewById(R.id.settings_presets_container);
        renderPresets();
    }

    private void renderPresets() {
        presetsContainer.removeAllViews();
        List<SettingsStore.Preset> presets = settings.getPresets();

        // 「我的网盘」默认模式行
        presetsContainer.addView(makePresetRow("我的网盘（默认模式）", "", -1, !settings.isPresetMode()));

        for (int i = 0; i < presets.size(); i++) {
            SettingsStore.Preset p = presets.get(i);
            boolean active = settings.isPresetMode() && p.name.equals(settings.getActivePreset());
            presetsContainer.addView(makePresetRow(
                    p.name,
                    p.pathName.isEmpty() ? "根目录" : p.pathName,
                    i, active));
        }

        MaterialButton add = new MaterialButton(this, null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle);
        add.setText("新增预设（去网盘目录设置）");
        add.setAllCaps(false);
        add.setTextSize(13);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        add.setLayoutParams(lp);
        add.setOnClickListener(v -> {
            toast("在网盘文件夹右侧点「…」→ 设为预设，或点顶部模式胶囊新增");
            finish();
        });
        presetsContainer.addView(add);
    }

    /**
     * 预设行。
     * @param index -1 表示「我的网盘」，>=0 为预设下标
     */
    private View makePresetRow(String name, String pathName, int index, boolean active) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setBackgroundResource(R.drawable.bg_card);
        row.setPadding(dp(14), dp(10), dp(8), dp(10));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(6);
        row.setLayoutParams(rowLp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView tvName = new TextView(this);
        tvName.setText(name + (active ? "  · 当前" : ""));
        tvName.setTextColor(getColor(R.color.text));
        tvName.setTextSize(14);
        tvName.setSingleLine(true);
        tvName.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(tvName);
        if (!pathName.isEmpty()) {
            TextView tvPath = new TextView(this);
            tvPath.setText(pathName);
            tvPath.setTextColor(getColor(R.color.muted));
            tvPath.setTextSize(11);
            tvPath.setSingleLine(true);
            texts.addView(tvPath);
        }
        row.addView(texts);

        if (active) {
            TextView badge = new TextView(this);
            badge.setText("使用中");
            badge.setTextColor(getColor(R.color.primary));
            badge.setTextSize(12);
            badge.setPadding(dp(6), 0, dp(6), 0);
            row.addView(badge);
        } else {
            MaterialButton use = new MaterialButton(this, null,
                    com.google.android.material.R.attr.borderlessButtonStyle);
            use.setMinWidth(0);
            use.setMinHeight(0);
            use.setAllCaps(false);
            use.setText("使用");
            use.setTextSize(12);
            use.setOnClickListener(v -> {
                if (index < 0) {
                    settings.setPresetMode(false);
                    settings.setActivePreset("");
                } else {
                    List<SettingsStore.Preset> cur = settings.getPresets();
                    if (index >= cur.size()) return;
                    settings.setPresetMode(true);
                    settings.setActivePreset(cur.get(index).name);
                }
                renderPresets();
                toast("已切换，回到网盘页查看");
            });
            row.addView(use);
        }

        if (index >= 0) {
            MaterialButton del = new MaterialButton(this, null,
                    com.google.android.material.R.attr.borderlessButtonStyle);
            del.setMinWidth(0);
            del.setMinHeight(0);
            del.setAllCaps(false);
            del.setText("删除");
            del.setTextColor(getColor(R.color.danger));
            del.setTextSize(12);
            del.setOnClickListener(v -> confirmDeletePreset(index));
            row.addView(del);
        }
        return row;
    }

    private void confirmDeletePreset(int index) {
        List<SettingsStore.Preset> cur = settings.getPresets();
        if (index < 0 || index >= cur.size()) return;
        final SettingsStore.Preset p = cur.get(index);
        new AlertDialog.Builder(this)
                .setTitle("删除预设")
                .setMessage("删除预设「" + p.name + "」？\n\n将同时删除该预设的最近播放记录与续播进度；网盘里的文件夹和文件不会受影响。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (d, w) -> {
                    List<SettingsStore.Preset> list = settings.getPresets();
                    if (index < list.size()) list.remove(index);
                    settings.setPresets(list);
                    HistoryStore.get(this).clearPartition(SettingsStore.presetPartition(p.name));
                    if (p.name.equals(settings.getActivePreset())) {
                        settings.setPresetMode(false);
                        settings.setActivePreset("");
                    }
                    renderPresets();
                    toast("已删除预设：" + p.name);
                }).show();
    }

    // ---------------------------------------------------------------- 账号与数据

    private void bindAccount() {
        findViewById(R.id.btn_settings_logout).setOnClickListener(v -> {
            new AlertDialog.Builder(this)
                    .setTitle("退出登录")
                    .setMessage("将清除本机保存的夸克登录 Cookie 与昵称（本地播放历史保留）。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("退出", (d, w) -> {
                        settings.logout();
                        Intent i = new Intent(this, LoginActivity.class);
                        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(i);
                        finish();
                    }).show();
        });
        findViewById(R.id.btn_clear_history).setOnClickListener(v -> {
            String part = settings.currentPartition();
            String partLabel = settings.partitionLabel(part);
            new AlertDialog.Builder(this)
                    .setTitle("清空播放历史")
                    .setMessage("将清空当前分区「" + partLabel + "」的全部播放记录与续播进度（其他预设分区的记录不受影响，夸克网盘里的文件不受影响）。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("清空", (d, w) -> {
                        HistoryStore.get(this).clearPartition(part);
                        toast("已清空「" + partLabel + "」播放历史");
                    }).show();
        });
    }

    /** 开关所在整行可点（点标签文字或空白也能切换，点 Switch 自身不会重复切换）。 */
    private void bindSwitchRow(final MaterialSwitch sw) {
        if (sw.getParent() instanceof View) {
            View row = (View) sw.getParent();
            row.setClickable(true);
            row.setOnClickListener(v -> sw.toggle());
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
