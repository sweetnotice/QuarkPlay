package com.quarkplay.app.ui;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.button.MaterialButton;
import com.quarkplay.app.R;
import com.quarkplay.app.SettingsStore;
import com.quarkplay.app.net.QuarkClient;

/** 登录页：内嵌夸克网页登录（扫码/手机号），自动抓取 Cookie；也支持手动粘贴 Cookie。 */
public class LoginActivity extends BaseActivity {
    private WebView webView;
    private MaterialButton btnDone, btnCookie;
    private android.widget.TextView tvStatus;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean verifying = false;
    private boolean navigated = false;
    private int verifyGen = 0;
    private String lastVerifyingCookie = null;
    private String lastFailedWebCookie = null;

    private final Runnable cookiePoller = new Runnable() {
        @Override public void run() {
            if (verifying || navigated) { handler.postDelayed(this, 1500); return; }
            String cookie = CookieManager.getInstance().getCookie(QuarkClient.COOKIE_URL);
            if (QuarkClient.looksLikeCookie(cookie) && !cookie.equals(lastFailedWebCookie)) {
                onCookieFound(cookie);
            }
            handler.postDelayed(this, 1200);
        }
    };

    @SuppressLint("SetJavaScriptEnabled")
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 已登录直接进入网盘
        if (QuarkClient.looksLikeCookie(SettingsStore.get(this).getCookie())) {
            startActivity(new Intent(this, DriveActivity.class));
            finish();
            return;
        }
        setContentView(R.layout.activity_login);
        Ui.applyInsets(findViewById(R.id.login_root));
        webView = findViewById(R.id.webview);
        btnDone = findViewById(R.id.btn_done);
        btnCookie = findViewById(R.id.btn_cookie);
        tvStatus = findViewById(R.id.tv_login_status);

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(webView, true);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setUserAgentString(QuarkClient.UA_WEB);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setSupportZoom(false);

        webView.setBackgroundColor(androidx.core.content.ContextCompat.getColor(this, R.color.surface));
        webView.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return false;
            }
            @Override public void onPageFinished(WebView view, String url) {
                String cookie = CookieManager.getInstance().getCookie(QuarkClient.COOKIE_URL);
                if (QuarkClient.looksLikeCookie(cookie)) onCookieFound(cookie);
            }
        });
        webView.loadUrl(QuarkClient.LOGIN_URL);

        btnDone.setOnClickListener(v -> {
            CookieManager.getInstance().flush();
            String cookie = CookieManager.getInstance().getCookie(QuarkClient.COOKIE_URL);
            if (QuarkClient.looksLikeCookie(cookie)) {
                onCookieFound(cookie);
            } else {
                tvStatus.setText("还没有检测到夸克登录 Cookie：请先在页面里完成登录（登录成功后会自动跳转）");
            }
        });
        btnCookie.setOnClickListener(v -> showPasteCookieDialog());

        handler.postDelayed(cookiePoller, 1200);
        updateCookieHint();
    }

    private void updateCookieHint() {
        tvStatus.setText("请在下方登录夸克网盘（支持扫码 / 手机号）。登录成功会自动进入网盘；如未自动跳转，点「我已完成登录」。");
    }

    private void showPasteCookieDialog() {
        EditText et = new EditText(this);
        et.setHint("\u7C98\u8D34 pan.quark.cn \u7684 Cookie\uFF08\u9700\u5305\u542B __pus= \u548C __puus=\uFF09");
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        et.setTextSize(12);
        et.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text));
        FrameLayout box = new FrameLayout(this);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(et);
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("\u624B\u52A8\u7C98\u8D34 Cookie")
                .setView(box)
                .setNegativeButton("\u53D6\u6D88", null)
                .setPositiveButton("\u4F7F\u7528", null)
                .create();
        // \u81EA\u5B9A\u4E49\u6B63\u6309\u94AE\u76D1\u542C\uFF1A\u683C\u5F0F\u4E0D\u5BF9\u65F6 Toast \u5E76\u4FDD\u7559\u5F39\u7A97\u4E0E\u5DF2\u8F93\u5165\u5185\u5BB9\uFF0C\u4E0D\u81EA\u52A8\u5173\u7A97
        dlg.setOnShowListener(d -> {
            android.widget.Button b = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
            b.setOnClickListener(v -> {
                String c = et.getText().toString().trim();
                if (!QuarkClient.looksLikeCookie(c)) {
                    Toast.makeText(this, "Cookie \u7F3A\u5C11 __pus \u6216 __puus", Toast.LENGTH_LONG).show();
                    return;
                }
                dlg.dismiss();
                onCookieFound(c);
            });
        });
        dlg.show();
    }

    private void onCookieFound(String cookie) {
        String c = cookie == null ? "" : cookie.trim();
        if (navigated) return;
        if (verifying && c.equals(lastVerifyingCookie)) return;
        verify(c);
    }

    private void verify(String cookie) {
        final String candidate = cookie.trim();
        verifying = true;
        lastVerifyingCookie = candidate;
        final int gen = ++verifyGen;
        tvStatus.setText("\u5DF2\u83B7\u53D6\u767B\u5F55 Cookie\uFF0C\u6B63\u5728\u6821\u9A8C\u8D26\u53F7\u2026");
        QuarkClient.get(this).fetchAccount(candidate, new QuarkClient.Cb<String>() {
            @Override public void onOk(String nickname) {
                if (gen != verifyGen || navigated || isFinishing() || isDestroyed()) return;
                // \u6821\u9A8C\u901A\u8FC7\u540E\u624D\u5199\u5165\u672C\u5730 Cookie\uFF0C\u907F\u514D\u65E0\u6548 Cookie \u6301\u4E45\u5316\u540E\u7ED5\u8FC7\u767B\u5F55
                verifying = false;
                navigated = true;
                SettingsStore.get(LoginActivity.this).setCookie(candidate);
                SettingsStore.get(LoginActivity.this).setNickname(nickname);
                Toast.makeText(LoginActivity.this, "\u6B22\u8FCE\uFF0C" + nickname, Toast.LENGTH_SHORT).show();
                startActivity(new Intent(LoginActivity.this, DriveActivity.class));
                finish();
            }
            @Override public void onErr(String message) {
                if (gen != verifyGen || isFinishing() || isDestroyed()) return;
                verifying = false;
                lastFailedWebCookie = candidate;
                tvStatus.setText("\u6821\u9A8C\u5931\u8D25\uFF1A" + message + "\n\u8BF7\u91CD\u65B0\u767B\u5F55\u540E\u518D\u70B9\u300C\u6211\u5DF2\u5B8C\u6210\u767B\u5F55\u300D\u3002");
            }
        });
    }

    @Override protected void onDestroy() {
        verifyGen++;
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
