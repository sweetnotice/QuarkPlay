package com.quarkplay.app;

import android.app.Application;

import androidx.appcompat.app.AppCompatDelegate;

/** 应用入口：启动时恢复用户选择的主题模式（跟随系统 / 浅色 / 深色）。 */
public class QuarkPlayApp extends Application {
    @Override public void onCreate() {
        super.onCreate();
        applyTheme(AppCompatDelegate.getDefaultNightMode());
        applyTheme(SettingsStore.peekThemeMode(this));
    }

    public static void applyTheme(int themeMode) {
        int mode;
        if (themeMode == SettingsStore.THEME_LIGHT) mode = AppCompatDelegate.MODE_NIGHT_NO;
        else if (themeMode == SettingsStore.THEME_DARK) mode = AppCompatDelegate.MODE_NIGHT_YES;
        else mode = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
        if (AppCompatDelegate.getDefaultNightMode() != mode) {
            AppCompatDelegate.setDefaultNightMode(mode);
        }
    }
}
