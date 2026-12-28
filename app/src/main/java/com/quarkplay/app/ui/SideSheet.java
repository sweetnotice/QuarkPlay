package com.quarkplay.app.ui;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;

import com.quarkplay.app.R;

/**
 * 播放页侧边抽屉：从屏幕右缘滑入、贴边弹出的面板（上下贴满、右侧贴屏幕边）。
 * 窗口必须是铺满全屏的（含挖孔区），左侧留一整块透明遮罩：点遮罩/返回键/右上角关闭按钮关闭。
 * 注意：窗口的 MATCH_PARENT 必须等 DecorView 装好后再设（onStart 里改 WindowManager.LayoutParams），
 * 在 onCreate 里调 Window.setLayout 会被 DecorView 安装流程覆盖回 wrap×wrap 居中，导致面板不贴边、
 * 且窗口外的一圈空白（如挖孔一侧）点不到遮罩、关不掉菜单。
 */
public class SideSheet extends android.app.Dialog {
    private static final int PANEL_WIDTH_DP = 344;
    private static final int PANEL_MAX_SCREEN_PCT = 72;

    private View content;
    private FrameLayout panelWrap;
    private boolean dismissing;
    private boolean dismissNotified;

    /** 关闭动画期间吞掉所有触摸，避免连点已选项重复触发回调。 */
    private class SheetRootLayout extends FrameLayout {
        SheetRootLayout(Context ctx) { super(ctx); }
        @Override public boolean dispatchTouchEvent(MotionEvent ev) {
            if (dismissing) return true;
            return super.dispatchTouchEvent(ev);
        }
    }

    public interface OnDismissListener { void onDismiss(); }
    /** 系统返回键拦截：返回 true 表示已消费（如返回上一级菜单），false 走默认关闭抽屉。 */
    public interface BackInterceptor { boolean onBack(); }

    private OnDismissListener dismissListener;
    private BackInterceptor backInterceptor;

    public SideSheet(@NonNull Context context) {
        super(context, R.style.Theme_QuarkPlay_SideSheet);
    }

    public void setContent(View content) {
        this.content = content;
    }

    public void setOnDismissListener(OnDismissListener l) { this.dismissListener = l; }

    public void setBackInterceptor(BackInterceptor l) { this.backInterceptor = l; }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window w = getWindow();
        if (w == null) return;
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        // 只让背景变暗一点，面板本身不遮住整个画面
        w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        w.setDimAmount(0.35f);
    }

    /** 让弹窗窗口真正铺满整块屏幕（含刘海/挖孔区），保证面板贴边、遮罩覆盖每一处空白。 */
    private void applyFullscreenWindow(Window w) {
        WindowManager.LayoutParams lp = w.getAttributes();
        lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
        lp.height = ViewGroup.LayoutParams.MATCH_PARENT;
        // 不加 FLAG_LAYOUT_IN_SCREEN 的话窗口会被状态栏/导航栏的 inset 裁掉
        lp.flags |= WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // 不设的话挖孔一侧会留一条窗口外区域：面板贴着窗口而不是屏幕，点那一条也关不掉
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        }
        w.setAttributes(lp);
        w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        // 与播放页一致的沉浸式：不设的话弹窗一出来系统栏就冒出来，窗口还会被导航栏裁掉底部一条（实测 frame 到 1017）
        View decorView = w.getDecorView();
        if (decorView != null) {
            decorView.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN);
        }
    }

    @Override protected void onStart() {
        super.onStart();
        if (content == null) return;
        Window w = getWindow();
        if (w == null) return;
        // 顺序关键：先 getDecorView() 触发 DecorView 安装——floating 主题的 generateLayout 会把窗口重置成
        // wrap×wrap 居中（并调用 setLayout(WRAP_CONTENT, WRAP_CONTENT)），必须在它之后再改成铺满全屏
        View decor = w.getDecorView();
        applyFullscreenWindow(w);
        if (!(decor instanceof ViewGroup)) return;

        FrameLayout root = new SheetRootLayout(getContext());
        root.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 透明点击遮罩：点面板外关闭（不加暗色，视频区仍清晰可见）
        View scrim = new View(getContext());
        scrim.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        scrim.setOnClickListener(v -> dismiss());
        root.addView(scrim);

        panelWrap = new FrameLayout(getContext());
        int screenW = getContext().getResources().getDisplayMetrics().widthPixels;
        int width = Math.min(dp(PANEL_WIDTH_DP), screenW * PANEL_MAX_SCREEN_PCT / 100);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                width, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END);
        lp.setMargins(0, 0, 0, 0); // 贴边：右缘贴屏幕右边、上下贴满，不留缝
        panelWrap.setLayoutParams(lp);

        // 只有靠屏幕内的一侧（左边）做圆角，贴边的一侧保持直角
        float r = dp(18);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(getContext().getColor(R.color.surface));
        bg.setCornerRadii(new float[]{r, r, 0f, 0f, 0f, 0f, r, r});
        bg.setStroke(dp(1), getContext().getColor(R.color.outline));
        panelWrap.setBackground(bg);
        panelWrap.setElevation(dp(10));
        panelWrap.setClipToOutline(true);
        // 面板自身消费点击，避免误触遮罩关闭
        panelWrap.setClickable(true);

        if (content.getParent() instanceof ViewGroup) {
            ((ViewGroup) content.getParent()).removeView(content);
        }
        panelWrap.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(panelWrap);

        ((ViewGroup) decor).removeAllViews();
        ((ViewGroup) decor).addView(root);

        // 从右侧滑入
        panelWrap.setTranslationX(width);
        panelWrap.setAlpha(0f);
        panelWrap.animate().translationX(0f).alpha(1f).setDuration(220)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.5f)).start();
    }

    public boolean isDismissing() { return dismissing; }

    @Override public void onBackPressed() {
        if (backInterceptor != null && backInterceptor.onBack()) return;
        dismiss();
    }

    @Override public void dismiss() {
        if (dismissing) return;
        dismissing = true;
        if (panelWrap != null) {
            int w = panelWrap.getWidth() > 0 ? panelWrap.getWidth() : dp(PANEL_WIDTH_DP);
            panelWrap.animate().translationX(w).alpha(0f).setDuration(150)
                    .setInterpolator(new android.view.animation.AccelerateInterpolator(1.5f))
                    .withEndAction(() -> {
                        SideSheet.super.dismiss();
                        notifyDismissOnce();
                    }).start();
        } else {
            SideSheet.super.dismiss();
            notifyDismissOnce();
        }
    }

    /** \u7ACB\u5373\u5173\u95ED\u4E0D\u505A\u52A8\u753B\uFF08\u4F9B Activity.onDestroy \u8C03\u7528\uFF0C\u907F\u514D\u7A97\u53E3\u968F\u751F\u547D\u5468\u671F\u9500\u6BC1\u65F6 WindowLeaked\uFF09\u3002 */
    public void dismissImmediately() {
        dismissing = true;
        if (panelWrap != null) panelWrap.animate().cancel();
        try { super.dismiss(); } catch (Exception ignored) { }
        notifyDismissOnce();
    }

    private void notifyDismissOnce() {
        if (dismissNotified) return;
        dismissNotified = true;
        if (dismissListener != null) dismissListener.onDismiss();
    }

    private int dp(int v) {
        return Math.round(v * getContext().getResources().getDisplayMetrics().density);
    }
}
