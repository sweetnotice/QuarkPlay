package com.quarkplay.app.ui;

import android.content.Intent;
import android.os.Bundle;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.quarkplay.app.QuarkPlayApp;
import com.quarkplay.app.SettingsStore;

/** 所有页面的基类：进入前按偏好同步深浅色主题。 */
public class BaseActivity extends AppCompatActivity {
    @Override protected void onCreate(@Nullable Bundle savedInstanceState) {
        // 启动前同步已保存主题，避免首帧闪烁（AppCompatDelegate 内部会去重，不会重复重建）
        QuarkPlayApp.applyTheme(SettingsStore.peekThemeMode(this));
        super.onCreate(savedInstanceState);
    }

    protected void openSettings() {
        startActivity(new Intent(this, SettingsActivity.class));
    }
}
