package com.quarkplay.app.ui;

import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.text.TextUtils;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.ui.PlayerView;

import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.quarkplay.app.HistoryStore;
import com.quarkplay.app.R;
import com.quarkplay.app.SettingsStore;
import com.quarkplay.app.net.QuarkClient;
import com.quarkplay.app.net.QuarkFile;
import com.quarkplay.app.player.ChannelBalanceProcessor;
import com.quarkplay.app.player.EqualizerProcessor;
import com.quarkplay.app.player.LoudnessNormalizer;
import com.quarkplay.app.player.PlaybackService;
import com.quarkplay.app.player.SeekCoalescer;
import com.quarkplay.app.player.SeekMath;
import com.quarkplay.app.player.SleepTimer;
import com.quarkplay.app.player.SystemTuning;
import com.quarkplay.app.player.VocalRepairProcessor;
import com.quarkplay.app.subtitle.QuarkAiSubtitleClient;
import com.quarkplay.app.subtitle.SubtitleCue;
import com.quarkplay.app.subtitle.SubtitleParser;
import com.quarkplay.app.subtitle.SubtitleStyle;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 播放页：ExoPlayer 播放夸克网盘视频 + 夸克 AI 字幕 + 音量统一 + 本地历史 + 定时关闭。
 * 控制层为自绘（单击显隐控制条；双击左右 ±10s；长按 2x；左右竖滑亮度/音量）。
 */
public class PlayerActivity extends BaseActivity {
    public static final String EXTRA_FID = "fid";
    public static final String EXTRA_NAME = "name";
    public static final String EXTRA_PDIR_FID = "pdir_fid";
    public static final String EXTRA_SIZE = "size";
    public static final String EXTRA_THUMB = "thumb";
    public static final String EXTRA_PARTITION = "partition";

    private static final String[] LANG_LABELS = {"中文", "英文", "日语", "韩语", "泰语"};
    private static final String[] LANG_CODES = {"cn", "en", "ja", "ko", "th"};
    private static final String[] TRANS_LABELS = {"不翻译", "中文", "英文", "日语", "韩语", "泰语"};
    private static final String[] TRANS_CODES = {"", "cn", "en", "ja", "ko", "th"};
    /** 倍速档位（点选面板用：0.5x–2.5x，1.4/1.6 更细档） */
    private static final float[] SPEEDS = {0.5f, 0.75f, 1.0f, 1.25f, 1.4f, 1.5f, 1.6f, 1.75f, 2.0f, 2.5f};
    private static final long CONTROLS_AUTO_HIDE_MS = 3000L;

    private PlayerView playerView;
    private ExoPlayer player;
    private LoudnessNormalizer normalizer;
    private EqualizerProcessor equalizer;
    private VocalRepairProcessor vocalRepair;
    private ChannelBalanceProcessor channelBalance;
    /** 后台播放服务：ExoPlayer/MediaSession 都在服务里，页面退出或息屏由它继续播放。 */
    private PlaybackService playbackService;
    private boolean serviceBound = false;
    /** 页面是否在前台（决定 ticker 刷新频率：后台降到 1 秒一次，省电）。 */
    private boolean inForeground = true;
    private QuarkClient client;
    private SettingsStore settings;
    private HistoryStore history;

    private String fid, name, pdirFid;
    /** 当前播放归属的历史分区：我的网盘（空串）或 preset:名称 */
    private String partition = HistoryStore.PARTITION_DEFAULT;
    private String thumbUrl = "";
    private long size;
    private String playUrl;
    /** 当前实际播放源：直链 or 转码流，及对应档位 */
    private boolean usingTranscode = false;
    private boolean transcodeHls = false;
    /** 当前用户选择的档位：auto / low / normal / high / super / 2k / 4k；auto 才允许自动降档 */
    private String quality = "auto";
    /** 最近一次拉到的转码流清单（清晰度面板与切档复用） */
    private com.quarkplay.app.net.PlaySource.Catalog catalog;
    private boolean catalogLoading = false;
    private boolean retriedTranscode = false;
    private boolean transcodeTrying = false;
    private long lastTranscodeTryMs = 0;
    private long lastKnownDuration = 0;
    private long lastSavedPos = -1;
    private int speedIndex = 0;
    private boolean scrubbing = false;

    // 播放地址过期自愈：出错/恢复播放时按当前档位重取链接（夸克 CDN 链接有效期约 3 小时）
    /** 自动重新取链冷却：冷却期内只自动重取一次，避免出错循环 */
    private static final long AUTO_RELINK_COOLDOWN_MS = 20_000L;
    /** 距过期不足 5 分钟就算“临近过期”，恢复播放前提前换新链接 */
    private static final long LINK_REFRESH_MARGIN_MS = 5 * 60_000L;
    /** URL 里解析不到过期时间时按夸克 CDN 默认 3 小时估算 */
    private static final long LINK_DEFAULT_TTL_MS = 3 * 60 * 60 * 1000L;
    private long lastAutoRelinkMs = 0;
    private boolean autoRelinking = false;
    /** 当前播放地址的取链时刻 / 过期时刻（用于恢复播放前判断是否临近过期） */
    private long linkFetchedAtMs = 0;
    private long linkExpiresAtMs = 0;
    /** 当前 player 里实际装载的 MediaItem 归属 fid：写历史必须校验一致，防切集窗口污染新集 */
    private String playingSourceFid = "";
    /** 取链/切清晰度代际号：使过期异步响应自动作废 */
    private int playReqGen = 0;
    /** 网络恢复自动重试状态 */
    private android.net.ConnectivityManager connectivityManager;
    private android.net.ConnectivityManager.NetworkCallback networkCallback;
    private boolean waitingForNetwork = false;
    private long lastRelinkResumeAtMs = 0L;
    private int netRecoveryAttempts = 0;
    /** 用户显式选定的音轨序号（1 起；跨清晰度/重取链保持，换集清零） */
    private int preferredAudioNumber = 0;

    // 选集：当前目录下的视频列表（按网盘当前排序）
    private List<QuarkFile> episodes;
    private int episodeIndex = -1;
    private boolean episodesLoading = false;
    private final List<QuarkClient.Cb<List<QuarkFile>>> episodeWaiters = new ArrayList<>();
    private SideSheet episodesDialog;
    private LinearLayout episodesList;
    private TextView episodesHint;

    // 视图
    private View touchLayer, topBar, bottomPanel, bannerTimer, gestureBar, subtitleBox;
    private ImageView ivCover;
    private TextView tvSubOrig, tvSubTrans, tvStatus, tvTitle, tvPos, tvDur, tvToolSpeed, tvToolQuality;
    private TextView tvTimer, tvBannerText, tvGestureHint, tvGestureValue, tvTimerState;
    private ImageView ivTimer, ivGestureBar;
    private TextView tvClock, tvBattery;
    private ImageView ivBattery;
    private ImageButton btnBack;
    private ImageButton btnPlayPause;
    private ImageButton btnCenterPlay;
    private SeekBar sbProgress, sbVolumeHint;

    // 字幕状态
    private final List<SubtitleCue> aiCues = new ArrayList<>();
    private final List<SubtitleCue> extCues = new ArrayList<>();
    private volatile String partialOrig = "", partialTrans = "";
    private QuarkAiSubtitleClient aiClient;
    private boolean aiRunning = false;
    private int aiGen = 0;
    private final Deque<String> logs = new ArrayDeque<>();
    private String lastSubtitleShown = "";
    private int appliedSubStyleKey = -1;

    // 手势 / 控制层
    private GestureDetector gestureDetector;
    private boolean controlsVisible = true;
    private boolean longPressSpeedOn = false;
    private float downX, downY;
    private int gestureMode = GESTURE_NONE; // 0 无 1 亮度 2 音量 3 进度
    private float gestureBaseBrightness = 0f; // 手势开始时的亮度（固定基准，不随 MOVE 累加）
    private float gestureBaseVolume = 0f;     // 手势开始时的音量（固定基准）
    private float gestureAppliedValue = 0f;   // 当前手势实际应用到的值（0..1，仅用于显示）
    private long gestureSeekBaseMs = 0;       // 横向滑动起点对应的播放位置
    private long gestureSeekTargetMs = 0;     // 横向滑动预览的目标位置
    private static final int GESTURE_NONE = 0, GESTURE_BRIGHTNESS = 1, GESTURE_VOLUME = 2, GESTURE_SEEK = 3;
    private static final float GESTURE_SENSITIVITY = 1.2f;
    /** 本次手势起点落在禁滑区（底部播放栏 / 底部系统手势区）：只响应点按，不做亮度/音量/进度滑动。 */
    private boolean gestureBlocked = false;
    /** 底部系统手势区（上滑回桌面）高度 px：贴近屏幕底部的手势不拦截、不调节。 */
    private int bottomGestureGuardPx = 0;

    // 顶部状态（时间/电量）刷新节流
    private long lastClockMinute = -1;
    private long lastBatteryCheckElapsed = -1;

    // 缓冲卡顿监测：连续卡顿或反复卡顿自动切转码流（HLS 更稳）
    private long bufferingSinceMs = 0;
    private long lastBufferingEndMs = 0;
    private int stallCount = 0;
    private long stalledTotalMs = 0;
    /** 所有模式兜底：连续缓冲超过该时长且冷却已过则重连当前源（手动档不降清晰度）。 */
    private static final long STALL_WATCHDOG_MS = 25_000L;
    private long userSeekSeq = 0L; // 用户主动 seek 序号：用于在途异步取链回调识别用户是否中途改过位置
    private final java.util.Set<SideSheet> trackedSideSheets = new java.util.HashSet<>(); // 所有本页创建的右侧抽屉统一登记，onDestroy 全量立即释放

    // 连点快进/快退合并：首跳立即生效（单点零延迟），连点只累计目标，停手 450ms 后补一次合并跳转
    private final SeekCoalescer seekCoalescer = new SeekCoalescer(450L);
    private final Runnable commitSeekRunnable = new Runnable() {
        @Override public void run() {
            long target = seekCoalescer.onFlush();
            if (target == SeekCoalescer.NONE) return;
            if (player == null || isFinishing() || isDestroyed()) return;
            player.seekTo(target);
            log("双击跳转执行(合并) → " + Ui.formatDuration(target));
        }
    };

    // 暂停中央播放键：显示 1.2s 后用 0.6s 渐渐淡出消失，不挡板书
    private static final long CENTER_ICON_HOLD_MS = 1200L;
    private final Runnable centerIconFadeRunnable = new Runnable() {
        @Override public void run() {
            if (btnCenterPlay == null) return;
            btnCenterPlay.animate().alpha(0f).setDuration(600L).withEndAction(() -> {
                if (btnCenterPlay == null) return;
                btnCenterPlay.setVisibility(View.GONE);
                btnCenterPlay.setAlpha(1f);
            }).start();
        }
    };

    // 定时关闭
    private SleepTimer sleepTimer;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (inForeground) {
                updateOverlay();
                updateTimerUi();
                updatePositionUi();
                updateTopStatus();
                saveProgressPeriodically();
                checkBufferingStall();
                handler.postDelayed(this, 100);
            } else {
                // 息屏/切后台：播放继续，只保留定时关闭计时、进度落库与卡顿判定
                updateTimerUi();
                saveProgressPeriodically();
                checkBufferingStall();
                handler.postDelayed(this, 1000);
            }
        }
    };

    /**
     * 卡顿判定与处理：
     * ⓪ 全模式兜底看门狗（仅 playWhenReady=true 且 BUFFERING 中触发）：连续缓冲 ≥25s（覆盖转码流/已降档/手动档，
     *    且避开 10s 连接超时+退避的正常重试窗口），按 20s 冷却重连当前源——手动档直接重开原 URL 不降清晰度；
     * ① 自动档（quality=auto）：单次连续缓冲 ≥6s，或 20s 窗口内反复小卡（≥2 次且累计 ≥5s），
     *    自动切一次更低清的转码流（原画直链 → low 流畅）；
     * ② 手动档：25s 内不自动降档，只在状态栏提示可切低（25s 后走看门狗重连原档）。
     */
    private void checkBufferingStall() {
        if (bufferingSinceMs == 0 || player == null) return;
        // 只在「想要播放（playWhenReady=true）且当前确实处于 BUFFERING」时才触发自动降档/看门狗：暂停态或 IDLE 绝不拉起播放
        if (player.getPlaybackState() != Player.STATE_BUFFERING || !player.getPlayWhenReady()) return;
        long stalled = System.currentTimeMillis() - bufferingSinceMs;
        boolean manual = quality != null && !"auto".equals(quality);

        // 通用看门狗：连 ExoPlayer 内部静默重试/转码流卡死也兜住，不再只改状态文字干等
        if (stalled >= STALL_WATCHDOG_MS && !autoRelinking && !transcodeTrying) {
            long now = System.currentTimeMillis();
            if (now - lastAutoRelinkMs >= AUTO_RELINK_COOLDOWN_MS) {
                if (!isNetworkAvailable()) {
                    lastRelinkResumeAtMs = Math.max(0, player.getCurrentPosition());
                    enterWaitingForNetwork("持续卡顿且当前无网络");
                    return;
                }
                long curPos = Math.max(0, player.getCurrentPosition());
                lastAutoRelinkMs = now;
                if (playbackService != null) playbackService.setLastAutoRelinkMs(now);
                if (manual && playUrl != null) {
                    log("卡顿看门狗：手动档持续缓冲 " + stalled + "ms，重连原清晰度源（不自动降档）");
                    tvStatus.setText("加载超时，正在按当前清晰度重新连接…");
                    startWithUrl(playUrl, curPos, usingTranscode && transcodeHls, true);
                    return;
                }
                refreshLink(curPos, "加载超时，正在重新连接播放源…",
                        "卡顿看门狗：连续缓冲 " + stalled + "ms，自动重取链重连（当前档 " + quality + "）", null);
                return;
            }
        }

        if (manual) {
            if (stalled >= 6000) {
                com.quarkplay.app.net.PlaySource.Catalog c = catalog;
                boolean canLower = com.quarkplay.app.net.PlaySource.rank(quality) > 1
                        && (c == null || c.available.size() > 1);
                tvStatus.setText(canLower
                        ? "缓冲较慢（当前：" + com.quarkplay.app.net.PlaySource.label(quality) + "），可点「清晰度」切低"
                        : "缓冲较慢，正在自动恢复…");
            }
            return;
        }
        if (usingTranscode || retriedTranscode || transcodeTrying || autoRelinking) {
            if (stalled >= 6000 && !transcodeTrying && !autoRelinking) {
                tvStatus.setText("缓冲较慢，持续监测中（超时将自动重连）…");
            }
            return;
        }
        boolean singleLong = stalled >= 6000;
        boolean frequent = stallCount >= 2 && stalledTotalMs + stalled >= 5000;
        if (!singleLong && !frequent) return;
        final long resumeAt = Math.max(0, player.getCurrentPosition());
        final String reqFid = fid;
        final int gen = ++playReqGen;
        autoRelinking = false;
        final long seekSeqAtStart = userSeekSeq;
        log("卡顿判定：连续 " + stalled + "ms，次数 " + stallCount + "，累计 " + (stalledTotalMs + stalled) + "ms");
        retriedTranscode = true;
        transcodeTrying = true;
        lastTranscodeTryMs = System.currentTimeMillis();
        tvStatus.setText("缓冲过慢，自动降档中…");
        client.getPlayCatalog(fid, new QuarkClient.Cb<com.quarkplay.app.net.PlaySource.Catalog>() {
            @Override public void onOk(com.quarkplay.app.net.PlaySource.Catalog cat) {
                if (gen != playReqGen || isFinishing() || isDestroyed() || !reqFid.equals(fid)) return;
                transcodeTrying = false;
                catalog = cat;
                com.quarkplay.app.net.PlaySource src = cat == null ? null : cat.lowest();
                if (src == null || src.url == null || src.url.isEmpty()) {
                    log("自动降档失败：无可用转码流");
                    tvStatus.setText("缓冲很慢，请检查网络");
                    return;
                }
                log("自动降档成功：" + src.resolution + " " + (src.hls ? "hls" : "mp4") + " "
                        + src.url.substring(0, Math.min(120, src.url.length())));
                toast("播放卡顿，已自动降到「" + com.quarkplay.app.net.PlaySource.label(src.resolution) + "」");
                long at = resolveRecoveryPos(resumeAt, seekSeqAtStart);
                applyPlaySource(src, at, true);
            }
            @Override public void onErr(String message) {
                if (gen != playReqGen || isFinishing() || isDestroyed() || !reqFid.equals(fid)) return;
                transcodeTrying = false;
                log("自动降档失败：" + message);
                tvStatus.setText("缓冲很慢：" + message);
            }
        });
    }

    private final Runnable hideControlsRunnable = () -> setControlsVisible(false);
    private final Runnable gestureHintHide = () -> {
        if (tvGestureHint != null) tvGestureHint.setVisibility(View.GONE);
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_player);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Ui.applyInsets(findViewById(R.id.player_root));
        applyWindowInsetsToControls();
        enterImmersive();

        client = QuarkClient.get(this);
        settings = SettingsStore.get(this);
        history = HistoryStore.get(this);
        sleepTimer = new SleepTimer();

        Intent it = getIntent();
        fid = it.getStringExtra(EXTRA_FID);
        name = it.getStringExtra(EXTRA_NAME);
        pdirFid = it.getStringExtra(EXTRA_PDIR_FID);
        size = it.getLongExtra(EXTRA_SIZE, 0);
        thumbUrl = it.getStringExtra(EXTRA_THUMB);
        if (thumbUrl == null) thumbUrl = "";
        partition = it.getStringExtra(EXTRA_PARTITION);
        if (partition == null) partition = HistoryStore.PARTITION_DEFAULT;
        if (fid == null) { finish(); return; }

        bindViews();
        bindCover();
        bindPlaybackService();
        setupControls();
        setupGestures();
        applySubtitleStyle(true);

        quality = settings.getQuality();
        tvTitle.setText(name == null ? "" : name);
        updateQualityUi();
        /* 进入播放后预取当前目录视频列表：选集面板可直接展示，播完也不必临时等网络。 */
        if (pdirFid != null && !pdirFid.isEmpty()) loadEpisodes(null);
        registerNetworkRecovery();
        handler.post(ticker);
    }

    private void bindViews() {
        playerView = findViewById(R.id.player_view);
        touchLayer = findViewById(R.id.touch_layer);
        topBar = findViewById(R.id.top_bar);
        bottomPanel = findViewById(R.id.bottom_panel);
        bannerTimer = findViewById(R.id.banner_timer);
        gestureBar = findViewById(R.id.gesture_bar);
        subtitleBox = findViewById(R.id.subtitle_box);

        tvSubOrig = findViewById(R.id.tv_sub_orig);
        tvSubTrans = findViewById(R.id.tv_sub_trans);
        tvStatus = findViewById(R.id.tv_status);
        tvTitle = findViewById(R.id.tv_title);
        tvPos = findViewById(R.id.tv_pos);
        tvDur = findViewById(R.id.tv_dur);
        tvToolSpeed = findViewById(R.id.tv_tool_speed);
        tvToolQuality = findViewById(R.id.tv_tool_quality);
        tvTimer = findViewById(R.id.tv_timer);
        tvBannerText = findViewById(R.id.tv_banner_text);
        tvGestureHint = findViewById(R.id.tv_gesture_hint);
        tvGestureValue = findViewById(R.id.tv_gesture_value);
        ivTimer = findViewById(R.id.iv_timer);
        ivGestureBar = findViewById(R.id.iv_gesture_bar);
        tvClock = findViewById(R.id.tv_clock);
        tvBattery = findViewById(R.id.tv_battery);
        ivBattery = findViewById(R.id.iv_battery);
        ivCover = findViewById(R.id.iv_cover);
        btnBack = findViewById(R.id.btn_back);
        btnPlayPause = findViewById(R.id.btn_play_pause);
        btnCenterPlay = findViewById(R.id.btn_center_play);
        sbProgress = findViewById(R.id.sb_progress);
        sbVolumeHint = null;
    }

    private void applyWindowInsetsToControls() {
        getWindow().getDecorView().setOnApplyWindowInsetsListener((v, insets) -> {
            androidx.core.view.WindowInsetsCompat wic = androidx.core.view.WindowInsetsCompat.toWindowInsetsCompat(insets);
            androidx.core.graphics.Insets b = wic.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars());
            topBar.setPadding(topBar.getPaddingLeft(), b.top + dp(8), topBar.getPaddingRight(), topBar.getPaddingBottom());
            bottomPanel.setPadding(bottomPanel.getPaddingLeft(), bottomPanel.getPaddingTop(),
                    bottomPanel.getPaddingRight(), b.bottom + dp(6));
            // 底部系统手势区（上滑回桌面）：即使沉浸隐藏系统栏也按稳定值留出，避免被亮度/音量手势抢占
            int g = wic.getInsetsIgnoringVisibility(androidx.core.view.WindowInsetsCompat.Type.systemGestures()).bottom;
            g = Math.max(g, wic.getInsetsIgnoringVisibility(androidx.core.view.WindowInsetsCompat.Type.mandatorySystemGestures()).bottom);
            g = Math.max(g, wic.getInsetsIgnoringVisibility(androidx.core.view.WindowInsetsCompat.Type.systemBars()).bottom);
            bottomGestureGuardPx = g + dp(8);
            gestureBar.setTranslationY(0);
            return insets;
        });
        // 触发一次 inset 分发
        getWindow().getDecorView().requestApplyInsets();
    }

    /** 起播前在黑底上显示缩略图封面，首帧就绪后淡出移除。 */
    private void bindCover() {
        if (ivCover == null || thumbUrl == null || thumbUrl.isEmpty()) return;
        ivCover.setVisibility(View.VISIBLE);
        ivCover.setAlpha(0f);
        com.quarkplay.app.net.ThumbnailLoader.get(this).bind(ivCover, thumbUrl, false);
    }

    private void hideCover() {
        if (ivCover == null || ivCover.getVisibility() != View.VISIBLE) return;
        ivCover.setTag(null); // 丢弃仍在途的封面回调，避免淡出后又把封面显示出来
        ivCover.animate().alpha(0f).setDuration(180).withEndAction(() -> {
            ivCover.setVisibility(View.GONE);
            ivCover.setAlpha(1f);
        }).start();
    }

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            playbackService = ((PlaybackService.LocalBinder) binder).getService();
            attachPlayer();
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            playbackService = null;
        }
    };

    /** 绑定后台播放服务：ExoPlayer 常驻服务，息屏/切后台由服务继续播放。 */
    private void bindPlaybackService() {
        Intent intent = new Intent(this, PlaybackService.class).setAction(PlaybackService.ACTION_BIND_LOCAL);
        serviceBound = bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE);
    }

    private void attachPlayer() {
        if (playbackService == null) return;
        player = playbackService.getPlayer();
        sleepTimer = playbackService.getSleepTimer();
        playbackService.setOnSleepTimerListener(() -> {
            if (!isFinishing() && !isDestroyed()) onSleepTimerFiredUi();
        });
        normalizer = playbackService.getNormalizer();
        equalizer = playbackService.getEqualizer();
        vocalRepair = playbackService.getVocalRepair();
        channelBalance = playbackService.getChannelBalance();
        if (player == null) return;
        updateAudioTrackTool();
        playerView.setPlayer(player);
        player.addListener(playerListener);
        preferredAudioNumber = playbackService.getPreferredAudioNumber();

        float savedSpeed = settings.getSpeed();
        speedIndex = -1;
        for (int i = 0; i < SPEEDS.length; i++) if (Math.abs(SPEEDS[i] - savedSpeed) < 0.01f) { speedIndex = i; break; }
        if (speedIndex < 0) {
            speedIndex = 0;
            for (int i = 0; i < SPEEDS.length; i++) if (Math.abs(SPEEDS[i] - 1.0f) < 0.001f) speedIndex = i;
            settings.setSpeed(SPEEDS[speedIndex]);
            log("\u65E7\u500D\u901F " + savedSpeed + " \u5DF2\u4E0D\u652F\u6301\uFF0C\u56DE\u9000\u5230 " + SPEEDS[speedIndex] + "x");
        }
        player.setPlaybackSpeed(SPEEDS[speedIndex]);
        tvToolSpeed.setText(trimSpeed(SPEEDS[speedIndex]) + "x");

        if (playbackService.isPlayingFid(fid)) {
            playUrl = playbackService.getCurrentUrl();
            usingTranscode = playbackService.isUsingTranscode();
            transcodeHls = playbackService.isTranscodeHls();
            retriedTranscode = usingTranscode;
            linkFetchedAtMs = playbackService.getLinkFetchedAtMs();
            linkExpiresAtMs = playbackService.getLinkExpiresAtMs();
            lastAutoRelinkMs = playbackService.getLastAutoRelinkMs();
            if (linkExpiresAtMs <= 0 && playUrl != null && !playUrl.isEmpty()) noteLinkInfo(playUrl);
            playingSourceFid = fid;
            log("\u63A5\u4E0A\u540E\u53F0\u64AD\u653E\u4F1A\u8BDD\uFF1A" + name);
            hideCover();
            if (player.getPlaybackState() == Player.STATE_ENDED) tvStatus.setText("\u64AD\u653E\u5B8C\u6210");
            else tvStatus.setText(player.isPlaying() ? "\u64AD\u653E\u4E2D" : "\u5DF2\u6682\u505C");
            updatePlayPauseIcon();
            applyPreferredAudioTrack();
            return;
        }
        resolveAndPlay();
    }

    private final Player.Listener playerListener = new Player.Listener() {
            @Override public void onPlaybackStateChanged(int state) {
                if (isFinishing() || isDestroyed() || player == null) return;
                if (state == Player.STATE_READY) {
                    long d = player.getDuration();
                    if (d > 0 && d != C.TIME_UNSET) lastKnownDuration = d;
                    if (bufferingSinceMs != 0) {
                        long now = System.currentTimeMillis();
                        long dur = now - bufferingSinceMs;
                        if (dur >= 1500) {
                            if (lastBufferingEndMs != 0 && now - lastBufferingEndMs > 20000) {
                                stallCount = 0;
                                stalledTotalMs = 0;
                            }
                            stallCount++;
                            stalledTotalMs += dur;
                            lastBufferingEndMs = now;
                            log("\u7F13\u51B2\u7ED3\u675F\uFF1A\u672C\u6B21 " + dur + "ms\uFF0C\u7A97\u53E3\u5185\u7B2C " + stallCount + " \u6B21\uFF0C\u7D2F\u8BA1 " + stalledTotalMs + "ms");
                        }
                        bufferingSinceMs = 0;
                    }
                    hideCover();
                    if (!aiRunning) tvStatus.setText(player.isPlaying() ? "\u64AD\u653E\u4E2D" : "\u5DF2\u6682\u505C");
                } else if (state == Player.STATE_BUFFERING) {
                    if (bufferingSinceMs == 0) bufferingSinceMs = System.currentTimeMillis();
                    if (!aiRunning) tvStatus.setText("\u7F13\u51B2\u4E2D\u2026");
                } else if (state == Player.STATE_IDLE) {
                    bufferingSinceMs = 0;
                } else if (state == Player.STATE_ENDED) {
                    bufferingSinceMs = 0;
                    if (aiRunning) stopAi();
                    long d = player.getDuration();
                    if (d > 0 && d != C.TIME_UNSET) saveHistory(d, d);
                    tvStatus.setText("\u64AD\u653E\u5B8C\u6210");
                    if (sleepTimer != null && sleepTimer.getMode() == SleepTimer.Mode.END_OF_VIDEO) {
                        onPlaybackEnded();
                    } else if (!maybePlayNextEpisode()) {
                        onPlaybackEnded();
                    }
                }
                updatePlayPauseIcon();
            }

            @Override public void onIsPlayingChanged(boolean isPlaying) {
                if (isFinishing() || isDestroyed()) return;
                if (!aiRunning && player != null) {
                    if (!isPlaying && player.getPlaybackState() == Player.STATE_READY) {
                        tvStatus.setText("\u5DF2\u6682\u505C");
                    } else if (isPlaying && "\u5DF2\u6682\u505C".contentEquals(tvStatus.getText())) {
                        tvStatus.setText("\u64AD\u653E\u4E2D");
                    }
                }
                updatePlayPauseIcon();
            }

            @Override public void onTracksChanged(@NonNull androidx.media3.common.Tracks tracks) {
                applyPreferredAudioTrack();
                updateAudioTrackTool();
            }

            @Override public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
                if (playWhenReady && waitingForNetwork && isNetworkAvailable()) { scheduleNetRecovery(); return; }
                if (playWhenReady) maybeRefreshExpiringLink();
            }

            @Override public void onPlayerError(@NonNull androidx.media3.common.PlaybackException error) {
                bufferingSinceMs = 0; // 错误后已进入非缓冲态，清掉看门狗计时防止冷却到点在错误弹窗背后自动复活播放
                String detail = error.getMessage() == null ? error.getErrorCodeName() : firstLine(error.getMessage());
                log("\u64AD\u653E\u51FA\u9519\uFF1A" + error.getErrorCodeName() + " " + detail);
                if (isFinishing() || isDestroyed()) return;
                Throwable c = error.getCause();
                for (int depth = 0; c != null && depth < 6; depth++) {
                    log("\u64AD\u653E\u51FA\u9519 cause[" + depth + "] " + c.getClass().getSimpleName() + ": " + c.getMessage());
                    c = c.getCause();
                }
                if (autoRelinking || transcodeTrying) {
                    log("\u91CD\u53D6\u94FE\u8FDB\u884C\u4E2D\uFF0C\u5FFD\u7565\u672C\u6B21\u5E76\u53D1\u9519\u8BEF\u56DE\u8C03");
                    return;
                }
                if (isRetryablePlayerError(error) && !isNetworkAvailable()) {
                    lastRelinkResumeAtMs = player == null ? 0 : Math.max(0, player.getCurrentPosition());
                    enterWaitingForNetwork("\u64AD\u653E\u7F51\u7EDC\u4E2D\u65AD\u4E14\u5F53\u524D\u65E0\u7F51\u7EDC");
                    return;
                }
                if (isRetryablePlayerError(error) && canAutoRelink()) {
                    long resumeAt = player == null ? 0 : Math.max(0, player.getCurrentPosition());
                    refreshLink(resumeAt, "\u64AD\u653E\u5730\u5740\u5DF2\u8FC7\u671F\u6216\u5931\u6548\uFF0C\u6B63\u5728\u91CD\u65B0\u83B7\u53D6\u2026",
                            "\u64AD\u653E\u51FA\u9519(" + error.getErrorCodeName() + ")\uFF0C\u6309\u5F53\u524D\u6863\u4F4D\u91CD\u65B0\u53D6\u94FE\u7EED\u64AD", error);
                    return;
                }
                handlePlayerError(error);
            }

            @Override public void onPositionDiscontinuity(@NonNull Player.PositionInfo oldPosition,
                                                         @NonNull Player.PositionInfo newPosition, int reason) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK && aiRunning) {
                    log("\u68C0\u6D4B\u5230\u62D6\u52A8\u8FDB\u5EA6\uFF0CAI \u5B57\u5E55\u4ECE\u65B0\u4F4D\u7F6E\u91CD\u65B0\u5F00\u59CB");
                    restartAi();
                }
            }
        };

    // ---------------------------------------------------------------- 控制层

    private void setupControls() {
        btnBack.setOnClickListener(v -> finish());
        btnPlayPause.setOnClickListener(v -> togglePlayPause());
        btnCenterPlay.setOnClickListener(v -> togglePlayPause());
        findViewById(R.id.tool_sub).setOnClickListener(v -> {
            showSubtitleSheet();
            showControlsTemporarily();
        });
        findViewById(R.id.tool_audio_track).setOnClickListener(v -> {
            showAudioTrackSheet();
            showControlsTemporarily();
        });
        findViewById(R.id.tool_episodes).setOnClickListener(v -> {
            showEpisodesSheet();
            showControlsTemporarily();
        });
        findViewById(R.id.tv_tool_quality).setOnClickListener(v -> {
            showQualitySheet();
            showControlsTemporarily();
        });
        findViewById(R.id.tv_tool_speed).setOnClickListener(v -> {
            showSpeedSheet();
            showControlsTemporarily();
        });
        findViewById(R.id.tool_more).setOnClickListener(v -> {
            showMoreSheet();
            showControlsTemporarily();
        });

        // 定时关闭入口
        findViewById(R.id.btn_timer).setOnClickListener(v -> {
            showTimerSheet();
            showControlsTemporarily();
        });
        findViewById(R.id.btn_banner_extend).setOnClickListener(v -> {
            sleepTimer.extend(SleepTimer.EXTEND_MS, player != null && player.getPlayWhenReady());
            updateTimerUi();
            bannerTimer.setVisibility(View.GONE);
            toast("已延长 10 分钟");
        });
        findViewById(R.id.btn_banner_cancel).setOnClickListener(v -> {
            sleepTimer.dismissWarn();
            bannerTimer.setVisibility(View.GONE);
        });

        // 进度条：标准全片刻度拖动（全条对应全片时长），拖动时实时预览时间、松手跳转；横滑手势另行减速防误跳
        sbProgress.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser || player == null) return;
                long dur = player.getDuration();
                if (dur <= 0 || dur == C.TIME_UNSET) return;
                long pos = (long) (dur * (progress / 1000f));
                tvPos.setText(Ui.formatDuration(pos));
                showControlsTemporarily();
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {
                cancelPendingSeek();
                scrubbing = true;
                handler.removeCallbacks(hideControlsRunnable);
            }
            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                scrubbing = false;
                if (player == null) return;
                long dur = player.getDuration();
                if (dur <= 0 || dur == C.TIME_UNSET) return;
                cancelPendingSeek();
                userSeekSeq++;
                player.seekTo((long) (dur * (seekBar.getProgress() / 1000f)));
                showControlsTemporarily();
            }
        });

        setControlsVisible(true);
        scheduleHideControls();
    }

    private void updatePlayPauseIcon() {
        if (btnPlayPause == null || player == null) return;
        boolean playing = player.isPlaying();
        btnPlayPause.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        if (btnCenterPlay == null) return;
        boolean show = !playing && player.getPlaybackState() != Player.STATE_IDLE;
        handler.removeCallbacks(centerIconFadeRunnable);
        if (show) {
            // 暂停时短暂亮起再渐隐（已在显示则只重排计时，不闪跳）
            if (btnCenterPlay.getVisibility() != View.VISIBLE) {
                btnCenterPlay.animate().cancel();
                btnCenterPlay.setAlpha(1f);
                btnCenterPlay.setVisibility(View.VISIBLE);
            } else {
                btnCenterPlay.animate().cancel();
                btnCenterPlay.setAlpha(1f);
            }
            handler.postDelayed(centerIconFadeRunnable, CENTER_ICON_HOLD_MS);
        } else {
            // 恢复播放：快速淡出收起并清理计时器
            btnCenterPlay.animate().cancel();
            btnCenterPlay.animate().alpha(0f).setDuration(180L).withEndAction(() -> {
                if (btnCenterPlay == null) return;
                btnCenterPlay.setVisibility(View.GONE);
                btnCenterPlay.setAlpha(1f);
            }).start();
        }
    }

    private void togglePlayPause() {
        if (player == null) return;
        cancelPendingSeek(); // 暂停或播完重播都以用户这次操作为准，取消未落地的尾随跳转
        if (player.isPlaying()) {
            player.pause();
            if (!aiRunning) tvStatus.setText("\u5DF2\u6682\u505C");
        } else {
            if (player.getPlaybackState() == Player.STATE_ENDED) {
                userSeekSeq++;
                player.seekTo(0);
            }
            player.play();
        }
        updatePlayPauseIcon();
        showControlsTemporarily();
    }

    private void setControlsVisible(boolean visible) {
        controlsVisible = visible;
        int vis = visible ? View.VISIBLE : View.GONE;
        topBar.setVisibility(vis);
        bottomPanel.setVisibility(vis);
        applySubtitleStyle(true);
        if (visible) {
            scheduleHideControls();
        } else {
            handler.removeCallbacks(hideControlsRunnable);
        }
    }

    private void scheduleHideControls() {
        handler.removeCallbacks(hideControlsRunnable);
        if (player != null && !player.isPlaying()) return;
        handler.postDelayed(hideControlsRunnable, CONTROLS_AUTO_HIDE_MS);
    }

    private void showControlsTemporarily() {
        if (!controlsVisible) {
            controlsVisible = true;
            topBar.setVisibility(View.VISIBLE);
            bottomPanel.setVisibility(View.VISIBLE);
            applySubtitleStyle(true);
        }
        scheduleHideControls();
    }

    private void updatePositionUi() {
        if (player == null || scrubbing) return;
        long pos = player.getCurrentPosition();
        long dur = player.getDuration();
        if (dur <= 0 || dur == C.TIME_UNSET) dur = lastKnownDuration;
        tvPos.setText(Ui.formatDuration(pos));
        tvDur.setText(Ui.formatDuration(dur));
        if (dur > 0) {
            sbProgress.setProgress((int) Math.max(0, Math.min(1000, Math.round(pos * 1000.0 / dur))));
        }
    }

    // ---------------------------------------------------------------- 顶部状态（时间 / 电量）

    /** 刷新顶部栏时间与电量：时间按分钟变、电量 10 秒查一次（ticker 每 100ms 调，内部节流）。 */
    private void updateTopStatus() {
        long now = System.currentTimeMillis();
        long minute = now / 60_000L;
        if (minute != lastClockMinute && tvClock != null) {
            lastClockMinute = minute;
            tvClock.setText(new java.text.SimpleDateFormat("HH:mm", Locale.getDefault()).format(new java.util.Date(now)));
        }
        long elapsed = SystemClock.elapsedRealtime();
        if (lastBatteryCheckElapsed < 0 || elapsed - lastBatteryCheckElapsed >= 10_000L) {
            lastBatteryCheckElapsed = elapsed;
            updateBattery();
        }
    }

    /** 读电池粘性广播更新顶部栏电量；充电绿、≤20% 红，其余跟顶栏文字色。 */
    private void updateBattery() {
        if (tvBattery == null || ivBattery == null) return;
        int pct = -1;
        boolean charging = false;
        try {
            Intent it = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (it != null) {
                int level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                int status = it.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                if (level >= 0 && scale > 0) pct = Math.round(level * 100f / scale);
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                        || status == BatteryManager.BATTERY_STATUS_FULL;
            }
        } catch (Exception e) {
            pct = -1;
        }
        if (pct < 0) {
            tvBattery.setText("--");
            return;
        }
        tvBattery.setText(pct + "%");
        int color = getColor(R.color.player_fg);
        if (charging) color = 0xFF5CCB6A;
        else if (pct <= 20) color = 0xFFFF5C5C;
        tvBattery.setTextColor(color);
        ivBattery.setImageTintList(android.content.res.ColorStateList.valueOf(color));
    }

    // ---------------------------------------------------------------- 手势

    @SuppressLint("ClickableViewAccessibility")
    private void setupGestures() {
        gestureDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onSingleTapConfirmed(@NonNull MotionEvent e) {
                setControlsVisible(!controlsVisible);
                return true;
            }

            @Override public boolean onDoubleTap(@NonNull MotionEvent e) {
                if (player == null) return true;
                if (gestureBlocked) return true;
                int w = touchLayer.getWidth();
                if (w <= 0) { togglePlayPause(); return true; }
                float x = e.getX();
                // 中间大部分区域：暂停/播放；最左/最右 22% 区域：快退/快进 10s
                float edge = w * 0.22f;
                if (x <= edge) {
                    seekRelative(-10_000, false);
                } else if (x >= w - edge) {
                    seekRelative(10_000, true);
                } else {
                    togglePlayPause();
                }
                return true;
            }

            @Override public void onLongPress(@NonNull MotionEvent e) {
                if (player == null || longPressSpeedOn || gestureBlocked) return;
                longPressSpeedOn = true;
                player.setPlaybackSpeed(2.0f);
                showGestureHint("长按 2x 倍速中…", 0L);
            }
        });

        touchLayer.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                int action = e.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    downX = e.getX();
                    downY = e.getY();
                    gestureMode = GESTURE_NONE;
                    gestureBlocked = false;
                    gestureSeekBaseMs = 0;
                    gestureSeekTargetMs = 0;
                    gestureAppliedValue = 0f;
                    // 底边系统手势区（上滑回桌面）：直接不消费，把触摸留给系统，也不进入任何调节手势
                    if (isInBottomSystemGestureZone(downY)) {
                        gestureBlocked = true;
                        return false;
                    }
                    // 控制层显示期间底部播放栏区域：只响应点按/自己的按钮，不从空白处起滑动调节
                    gestureBlocked = controlsVisible && isInBottomPanelZone(downY);
                    gestureBaseBrightness = SystemTuning.currentBrightness(getWindow(), PlayerActivity.this);
                    gestureBaseVolume = SystemTuning.currentVolume(PlayerActivity.this);
                }
                gestureDetector.onTouchEvent(e);
                if (action == MotionEvent.ACTION_MOVE) {
                    float dx = e.getX() - downX;
                    float dy = e.getY() - downY;
                    float h = Math.max(1f, touchLayer.getHeight());
                    float w = Math.max(1f, touchLayer.getWidth());
                    long dur = player == null ? 0 : player.getDuration();
                    if (dur <= 0 || dur == C.TIME_UNSET) dur = lastKnownDuration;
                    if (gestureMode == GESTURE_NONE && !gestureBlocked) {
                        // 横滑触发阈值提高（48dp、明显横向才触发），避免轻微手抖误入快进快退
                        boolean horizontal = Math.abs(dx) > dp(48) && Math.abs(dx) > Math.abs(dy) * 1.5f && dur > 0;
                        boolean vertical = Math.abs(dy) > dp(24) && Math.abs(dy) > Math.abs(dx) * 1.3f;
                        if (vertical) {
                            gestureMode = downX < w / 2f ? GESTURE_BRIGHTNESS : GESTURE_VOLUME;
                        } else if (horizontal) {
                            gestureMode = GESTURE_SEEK;
                            long peekTarget = seekCoalescer.peekPendingTargetMs();
                            gestureSeekBaseMs = peekTarget >= 0 ? peekTarget : (player == null ? 0 : Math.max(0, player.getCurrentPosition()));
                            gestureSeekTargetMs = gestureSeekBaseMs;
                        }
                        if (gestureMode != GESTURE_NONE) {
                            // 取消长按倍速（如果正在）
                            if (longPressSpeedOn) {
                                longPressSpeedOn = false;
                                if (player != null) player.setPlaybackSpeed(SPEEDS[speedIndex]);
                                tvGestureHint.setVisibility(View.GONE);
                            }
                            if (gestureMode == GESTURE_SEEK) {
                                cancelPendingSeek();
                                scrubbing = true;
                                handler.removeCallbacks(hideControlsRunnable);
                            } else {
                                gestureBar.setVisibility(View.VISIBLE);
                                showGestureBarValue();
                            }
                        }
                    }
                    if (gestureMode == GESTURE_BRIGHTNESS) {
                        // 关键：以手势开始时的基准值 + 总位移计算，不能把结果再写回基准（否则会指数累加直接跳到 0/100）
                        float delta = -dy / h; // 上滑变亮
                        float val = SystemTuning.clamp(gestureBaseBrightness + delta * GESTURE_SENSITIVITY);
                        SystemTuning.setBrightness(getWindow(), val);
                        gestureAppliedValue = val;
                        showGestureBarValue();
                    } else if (gestureMode == GESTURE_VOLUME) {
                        float delta = -dy / h; // 上滑变大
                        float val = SystemTuning.clamp(gestureBaseVolume + delta * GESTURE_SENSITIVITY);
                        SystemTuning.setVolume(PlayerActivity.this, val);
                        gestureAppliedValue = val;
                        showGestureBarValue();
                    } else if (gestureMode == GESTURE_SEEK) {
                        // 减速映射：满屏宽度对应 2～5 分钟（按片长自适应），不再一屏跳完全片
                        long target = SeekMath.targetMs(gestureSeekBaseMs, dx, w, dur);
                        gestureSeekTargetMs = target;
                        showGestureHint("拖动  " + Ui.formatDuration(gestureSeekBaseMs) + " → "
                                + Ui.formatDuration(target) + "（松手跳转）");
                        handler.removeCallbacks(gestureHintHide);
                    }
                    return true;
                }
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    boolean gestureCancelled = action == MotionEvent.ACTION_CANCEL;
                    gestureBlocked = false;
                    if (longPressSpeedOn) {
                        longPressSpeedOn = false;
                        if (player != null) player.setPlaybackSpeed(SPEEDS[speedIndex]);
                        tvGestureHint.setVisibility(View.GONE);
                    }
                    if (gestureMode == GESTURE_SEEK) {
                        gestureMode = GESTURE_NONE;
                        scrubbing = false;
                        long target = gestureSeekTargetMs;
                        if (gestureCancelled) {
                            // 系统取消手势（来电/手势抢占）不提交中途预览跳转
                            tvGestureHint.setVisibility(View.GONE);
                            showControlsTemporarily();
                            return true;
                        }
                        cancelPendingSeek();
                        if (player != null && target != gestureSeekBaseMs) {
                            userSeekSeq++;
                            player.seekTo(target);
                        }
                        showGestureHint("已跳转到 " + Ui.formatDuration(target));
                        showControlsTemporarily();
                        return true;
                    }
                    if (gestureMode != GESTURE_NONE) {
                        gestureMode = GESTURE_NONE;
                        handler.postDelayed(() -> gestureBar.setVisibility(View.GONE), 600);
                    }
                    return true;
                }
                return true;
            }
        });
    }

    /** 触摸起点是否在屏幕最底部的系统手势区（手势导航上滑回桌面 / 底部导航栏）。 */
    private boolean isInBottomSystemGestureZone(float layerY) {
        if (touchLayer == null || bottomGestureGuardPx <= 0) return false;
        return layerY >= touchLayer.getHeight() - bottomGestureGuardPx;
    }

    /** 触摸起点是否落在当前显示的底部播放栏区域（含其底边渐变带）。 */
    private boolean isInBottomPanelZone(float layerY) {
        if (bottomPanel == null || bottomPanel.getVisibility() != View.VISIBLE) return false;
        int[] layerLoc = new int[2];
        int[] panelLoc = new int[2];
        touchLayer.getLocationInWindow(layerLoc);
        bottomPanel.getLocationInWindow(panelLoc);
        return layerY + layerLoc[1] >= panelLoc[1];
    }

    private void showGestureBarValue() {
        boolean isBright = gestureMode == GESTURE_BRIGHTNESS;
        ivGestureBar.setImageResource(isBright ? R.drawable.ic_brightness : R.drawable.ic_volume);
        int pct = Math.round(gestureAppliedValue * 100);
        tvGestureValue.setText(pct + "%");
    }

    private void showGestureHint(String text) {
        showGestureHint(text, 700L);
    }

    private void showGestureHint(String text, long durationMs) {
        tvGestureHint.setText(text);
        tvGestureHint.setVisibility(View.VISIBLE);
        handler.removeCallbacks(gestureHintHide);
        if (durationMs > 0) handler.postDelayed(gestureHintHide, durationMs);
    }

    private void seekRelative(long deltaMs, boolean forward) {
        if (player == null) return;
        long dur = player.getDuration();
        if (dur <= 0 || dur == C.TIME_UNSET) dur = lastKnownDuration;
        long curPos = Math.max(0L, player.getCurrentPosition());
        long commitNow = seekCoalescer.onSeekRequest(curPos, deltaMs, dur);
        long hintPos = commitNow != SeekCoalescer.NONE ? commitNow : seekCoalescer.peekPendingTargetMs();
        showGestureHint((forward ? "快进 10 秒" : "快退 10 秒") + "  →  " + Ui.formatDuration(hintPos));
        handler.removeCallbacks(commitSeekRunnable);
        handler.postDelayed(commitSeekRunnable, seekCoalescer.getWindowMs());
        if (commitNow != SeekCoalescer.NONE) {
            player.seekTo(commitNow);
            log("双击跳转执行(即时) → " + Ui.formatDuration(commitNow));
        }
    }

    private void cancelPendingSeek() {
        handler.removeCallbacks(commitSeekRunnable);
        seekCoalescer.cancel();
    }

    /** 在途恢复取链/切档落地位置：若请求期间用户主动 seek 过，优先尊重用户最新 seek/尾随目标；否则防自然进度倒退。 */
    private long resolveRecoveryPos(long resumeAt, long seekSeqAtStart) {
        if (player == null) return Math.max(0L, resumeAt);
        if (userSeekSeq != seekSeqAtStart) {
            long pending = seekCoalescer.peekPendingTargetMs();
            return Math.max(0L, pending >= 0 ? pending : player.getCurrentPosition());
        }
        return Math.max(resumeAt, Math.max(0L, player.getCurrentPosition()));
    }


    // ---------------------------------------------------------------- 定时关闭

    private void showTimerSheet() {
        View v = LayoutInflater.from(this).inflate(R.layout.sheet_timer, null);
        final SideSheet dlg = newSideSheet(v);

        final TextView state = v.findViewById(R.id.tv_timer_state);
        state.setText(timerStateText());

        final int[] btnIds = {R.id.btn_timer_15, R.id.btn_timer_30, R.id.btn_timer_45,
                R.id.btn_timer_60, R.id.btn_timer_90};
        int[] minutes = {15, 30, 45, 60, 90};
        for (int i = 0; i < btnIds.length; i++) {
            final int m = minutes[i];
            v.findViewById(btnIds[i]).setOnClickListener(view -> {
                startCountdown(m * 60_000L);
                dlg.dismiss();
            });
        }
        v.findViewById(R.id.btn_timer_end_of_video).setOnClickListener(view -> {
            sleepTimer.startEndOfVideo();
            bannerTimer.setVisibility(View.GONE);
            tvTimer.setText("播完关闭");
            tvTimer.setVisibility(View.VISIBLE);
            ivTimer.setImageTintList(android.content.res.ColorStateList.valueOf(getColor(R.color.player_accent)));
            toast("将在当前视频播完后暂停");
            dlg.dismiss();
        });
        v.findViewById(R.id.btn_timer_custom).setOnClickListener(view -> {
            dlg.dismiss();
            showCustomMinutesDialog();
        });
        v.findViewById(R.id.btn_timer_cancel).setOnClickListener(view -> {
            sleepTimer.cancel();
            bannerTimer.setVisibility(View.GONE);
            tvTimer.setVisibility(View.GONE);
            ivTimer.setImageTintList(android.content.res.ColorStateList.valueOf(getColor(R.color.player_fg)));
            toast("已关闭定时");
            dlg.dismiss();
        });

        dlg.show();
    }

    private void showCustomMinutesDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(8), dp(14), dp(14));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("自定义定时");
        title.setTextColor(getColor(R.color.text));
        title.setTextSize(18);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(title);
        ImageButton close = new ImageButton(this);
        close.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        close.setBackgroundResource(android.R.color.transparent);
        close.setImageResource(R.drawable.ic_close);
        close.setColorFilter(getColor(R.color.muted));
        close.setContentDescription("关闭");
        close.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        header.addView(close);
        box.addView(header);

        TextView hint = new TextView(this);
        hint.setText("多少分钟后暂停播放");
        hint.setTextColor(getColor(R.color.muted));
        hint.setTextSize(12);
        hint.setPadding(dp(4), dp(6), dp(4), dp(8));
        box.addView(hint);

        EditText et = new EditText(this);
        et.setHint("分钟数，例如 25");
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setTextColor(getColor(R.color.text));
        et.setTextSize(16);
        et.setBackgroundResource(R.drawable.bg_card);
        et.setPadding(dp(14), dp(12), dp(14), dp(12));
        box.addView(et);

        com.google.android.material.button.MaterialButton start =
                new com.google.android.material.button.MaterialButton(this);
        start.setText("开始");
        start.setAllCaps(false);
        start.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));
        LinearLayout.LayoutParams slp = (LinearLayout.LayoutParams) start.getLayoutParams();
        slp.topMargin = dp(14);
        box.addView(start);

        SideSheet dlg = newSideSheet(box);
        close.setOnClickListener(x -> dlg.dismiss());
        start.setOnClickListener(x -> {
            String str = et.getText().toString().trim();
            int min;
            try { min = Integer.parseInt(str); } catch (Exception e) { min = 0; }
            if (min <= 0) { toast("请输入大于 0 的分钟数"); return; }
            dlg.dismiss();
            startCountdown(min * 60_000L);
        });
        dlg.show();
    }

    private void startCountdown(long ms) {
        if (playbackService != null) sleepTimer = playbackService.getSleepTimer();
        boolean playing = player != null && player.getPlayWhenReady();
        sleepTimer.startCountdown(ms, playing);
        bannerTimer.setVisibility(View.GONE);
        tvTimer.setVisibility(View.VISIBLE);
        ivTimer.setImageTintList(android.content.res.ColorStateList.valueOf(getColor(R.color.player_accent)));
        updateTimerUi();
        toast("\u5B9A\u65F6\u5173\u95ED\uFF1A" + formatRemaining(ms) + "\u540E\u6682\u505C" + (playing ? "" : "\uFF08\u6682\u505C\u65F6\u4E0D\u8D70\u8868\uFF09"));
    }

    private String timerStateText() {
        SleepTimer.Mode m = sleepTimer.getMode();
        if (m == SleepTimer.Mode.COUNTDOWN) return "当前已设置：" + formatRemaining(sleepTimer.remainingMs()) + "后暂停";
        if (m == SleepTimer.Mode.END_OF_VIDEO) return "当前已设置：当前视频播完后暂停";
        return "定时仅对本次播放有效；息屏/切后台播放时照常计时。到点会暂停播放并保留续播进度。";
    }

    private void updateTimerUi() {
        if (sleepTimer == null) return;
        if (sleepTimer.getMode() == SleepTimer.Mode.OFF) {
            bannerTimer.setVisibility(View.GONE);
            return;
        }
        if (sleepTimer.getMode() == SleepTimer.Mode.END_OF_VIDEO) {
            tvTimer.setText("播完关闭");
            tvTimer.setVisibility(View.VISIBLE);
            return;
        }
        long remain = sleepTimer.remainingMs();
        // 到点触发由 PlaybackService 统一执行（暂停+落库后回调本页 UI），此处只短暂展示 0 秒等待回调
        if (remain <= 0) {
            tvTimer.setText("0秒");
            return;
        }
        tvTimer.setText(formatRemaining(remain));
        tvTimer.setVisibility(View.VISIBLE);
        if (sleepTimer.inWarnWindow() && !sleepTimer.isWarnDismissed()) {
            tvBannerText.setText(formatRemaining(remain) + "后暂停播放");
            bannerTimer.setVisibility(View.VISIBLE);
        } else if (!sleepTimer.inWarnWindow()) {
            bannerTimer.setVisibility(View.GONE);
        }
    }

    /** \u670D\u52A1\u4FA7\u5DF2\u5B8C\u6210\u6682\u505C\u4E0E\u843D\u5E93\u540E\u56DE\u8C03\u672C\u65B9\u6CD5\uFF0C\u4EC5\u5237\u65B0\u524D\u53F0 UI\uFF08\u4E0D\u518D\u5199\u5E93\u6216\u91CD\u590D\u89E6\u53D1\u6682\u505C\uFF09\u3002 */
    private void onSleepTimerFiredUi() {
        bannerTimer.setVisibility(View.GONE);
        tvTimer.setVisibility(View.GONE);
        ivTimer.setImageTintList(android.content.res.ColorStateList.valueOf(getColor(R.color.player_fg)));
        updatePlayPauseIcon();
        showControlsTemporarily();
        tvStatus.setText("\u5B9A\u65F6\u5173\u95ED\u5DF2\u751F\u6548\uFF1A\u5DF2\u6682\u505C\uFF0C\u70B9\u64AD\u653E\u53EF\u7EE7\u7EED\uFF08\u7EED\u64AD\u8FDB\u5EA6\u5DF2\u4FDD\u5B58\uFF09");
        log("\u5B9A\u65F6\u5173\u95ED\u5230\u70B9\uFF1A\u5DF2\u6682\u505C\u5E76\u4FDD\u5B58\u8FDB\u5EA6");
        toast("\u5B9A\u65F6\u5173\u95ED\u5DF2\u751F\u6548\uFF0C\u64AD\u653E\u5DF2\u6682\u505C");
    }

    private void onPlaybackEnded() {
        if (sleepTimer.getMode() == SleepTimer.Mode.END_OF_VIDEO) {
            sleepTimer.cancel();
            tvTimer.setVisibility(View.GONE);
            ivTimer.setImageTintList(android.content.res.ColorStateList.valueOf(getColor(R.color.player_fg)));
            showControlsTemporarily();
            tvStatus.setText("播完关闭已生效：当前视频播完，已停留在此页");
            log("播完关闭：视频结束");
            toast("当前视频已播完，定时关闭生效");
        }
        updateTimerUi();
    }

    private static String formatRemaining(long ms) {
        long totalSec = Math.max(0, (ms + 999) / 1000);
        long m = totalSec / 60;
        long s = totalSec % 60;
        if (m > 0) return String.format(Locale.US, "%d:%02d", m, s);
        return s + "秒";
    }

    // ---------------------------------------------------------------- 取链 & 起播

    private static boolean isRetryablePlayerError(androidx.media3.common.PlaybackException e) {
        int code = e.errorCode;
        if (code == androidx.media3.common.PlaybackException.ERROR_CODE_TIMEOUT) return true;
        if (code == androidx.media3.common.PlaybackException.ERROR_CODE_UNSPECIFIED) return true;
        return code >= 2000 && code <= 2999; // IO 类错误（超时/断连/HTTP 状态）
    }

    /** 直链不可用时的回退：走夸克转码播放接口 file/v2/play 取 m3u8/fmp4 流续播。 */
    private void tryTranscodeFallback(androidx.media3.common.PlaybackException error) {
        final long resumeAt = player == null ? 0 : Math.max(0, player.getCurrentPosition());
        final String reqFid = fid;
        final int gen = ++playReqGen;
        final long seekSeqAtStart = userSeekSeq;
        autoRelinking = false;
        transcodeTrying = true;
        lastTranscodeTryMs = System.currentTimeMillis();
        client.getPlayCatalog(fid, new QuarkClient.Cb<com.quarkplay.app.net.PlaySource.Catalog>() {
            @Override public void onOk(com.quarkplay.app.net.PlaySource.Catalog cat) {
                if (gen != playReqGen || isFinishing() || isDestroyed() || !reqFid.equals(fid)) return;
                transcodeTrying = false;
                catalog = cat;
                com.quarkplay.app.net.PlaySource src = cat == null ? null
                        : ("auto".equals(quality) ? cat.lowest() : cat.pick(quality));
                if (src == null && "auto".equals(quality) && cat != null) src = cat.lowest();
                if (src == null || src.url == null || src.url.isEmpty()) {
                    log("\u8F6C\u7801\u6D41\u56DE\u9000\u5931\u8D25\uFF1A\u672A\u53D6\u5230\u53EF\u7528\u5730\u5740");
                    showPlaybackError(error);
                    return;
                }
                log("\u8F6C\u7801\u6D41\u5C31\u7EEA\uFF1A" + src.resolution + " " + (src.hls ? "hls" : "mp4"));
                long at = resolveRecoveryPos(resumeAt, seekSeqAtStart);
                applyPlaySource(src, at, true);
            }
            @Override public void onErr(String message) {
                if (gen != playReqGen || isFinishing() || isDestroyed() || !reqFid.equals(fid)) return;
                transcodeTrying = false;
                log("\u8F6C\u7801\u6D41\u56DE\u9000\u5931\u8D25\uFF1A" + message);
                showPlaybackError(error);
            }
        });
    }

    // ---------------------------------------------------------------- 播放地址过期自愈

    /**
     * 播放出错、且不再自动重取链接时的处理：
     * auto 档直链失败 → 回退到夸克转码流重试一次；手动档/转码流 → 弹「无法播放」。
     */
    private void handlePlayerError(@NonNull androidx.media3.common.PlaybackException error) {
        if (isFinishing() || isDestroyed()) return;
        if (isRetryablePlayerError(error) && !isNetworkAvailable()) {
            lastRelinkResumeAtMs = player == null ? 0 : Math.max(0, player.getCurrentPosition());
            enterWaitingForNetwork("IO/\u7F51\u7EDC\u9519\u8BEF\u4E14\u5F53\u524D\u65E0\u7F51\u7EDC");
            return;
        }
        if (quality == null || "auto".equals(quality)) {
            if (!usingTranscode && playUrl != null && !retriedTranscode && !transcodeTrying
                    && isRetryablePlayerError(error)) {
                log("\u76F4\u94FE\u64AD\u653E\u5931\u8D25\uFF0C\u5C1D\u8BD5\u56DE\u9000\u8F6C\u7801\u6D41\uFF08file/v2/play\uFF09");
                tvStatus.setText("\u76F4\u94FE\u64AD\u653E\u5931\u8D25\uFF0C\u6B63\u5728\u5207\u6362\u8F6C\u7801\u6D41\u2026");
                tryTranscodeFallback(error);
                return;
            }
        }
        String detail = error.getMessage() == null ? error.getErrorCodeName() : firstLine(error.getMessage());
        tvStatus.setText("\u64AD\u653E\u5931\u8D25\uFF1A" + detail);
        StringBuilder sb = new StringBuilder();
        sb.append("\u9519\u8BEF\uFF1A").append(error.getErrorCodeName()).append('\n');
        if (error.getMessage() != null) sb.append(error.getMessage()).append('\n');
        if (error.getCause() != null) {
            sb.append("\u5E95\u5C42\u539F\u56E0\uFF1A").append(error.getCause().getClass().getSimpleName());
            if (error.getCause().getMessage() != null) sb.append(' ').append(firstLine(error.getCause().getMessage()));
            sb.append('\n');
        }
        sb.append("\n\u53EF\u80FD\u539F\u56E0\uFF1A\u89C6\u9891\u7F16\u7801\u8BBE\u5907\u4E0D\u652F\u6301\uFF08\u5982 HEVC 10bit\uFF09\u3001\u76F4\u94FE\u5931\u6548/\u8D85\u65F6\u6216\u7F51\u7EDC\u5F02\u5E38\u3002");
        new AlertDialog.Builder(PlayerActivity.this)
                .setTitle("\u65E0\u6CD5\u64AD\u653E")
                .setMessage(sb.toString())
                .setPositiveButton("\u91CD\u8BD5", (d, w) -> retryPlayback())
                .setNeutralButton("\u67E5\u770B\u8BCA\u65AD", (d, w) -> showDiagnostics())
                .setNegativeButton("\u5173\u95ED", null)
                .show();
    }

    /** 记录当前播放地址的取链/过期时刻：优先解析 URL 里 auth_key 的过期秒时间戳，解析不到按 3 小时估。 */
    private void noteLinkInfo(String url) {
        linkFetchedAtMs = System.currentTimeMillis();
        long exp = com.quarkplay.app.net.PlaySource.parseAuthKeyExpiryMs(url);
        linkExpiresAtMs = exp > 0 ? exp : (linkFetchedAtMs + LINK_DEFAULT_TTL_MS);
        if (playbackService != null) playbackService.setLinkTiming(linkFetchedAtMs, linkExpiresAtMs);
    }

    /** 当前播放地址是否已过期或距过期不足 5 分钟。 */
    private boolean isLinkExpiringSoon() {
        if (linkFetchedAtMs <= 0 || linkExpiresAtMs <= 0) return false;
        return System.currentTimeMillis() >= linkExpiresAtMs - LINK_REFRESH_MARGIN_MS;
    }

    private boolean canAutoRelink() {
        if (player == null || fid == null || autoRelinking) return false;
        return System.currentTimeMillis() - lastAutoRelinkMs >= AUTO_RELINK_COOLDOWN_MS;
    }

    /** 恢复播放时若链接临近过期，先按当前档位换新链接续播，避免播到一半 403 卡住。 */
    private void maybeRefreshExpiringLink() {
        if (!isLinkExpiringSoon() || !canAutoRelink()) return;
        long resumeAt = Math.max(0, player.getCurrentPosition());
        refreshLink(resumeAt, "正在刷新播放地址…", "播放地址临近过期（距过期不足 5 分钟），恢复播放前刷新", null);
    }

    /**
     * 按当前档位重新取链并从 resumeAt 续播：
     *  - auto 且当前是直链：重新取直链；auto 且已在转码流：取最低可用转码流（与卡顿自动降档一致）；
     *  - 手动档：取当前清晰度的转码流，不主动降档（原档位暂不可用时才退到最高可用并同步清晰度）。
     * 失败时：pendingError 非空（出错触发）→ 交回 handlePlayerError；为空（恢复前预防性刷新）→ 只改状态文字，继续用旧链接。
     */
    private void refreshLink(final long resumeAt, final String statusText, final String logReason,
                             @Nullable final androidx.media3.common.PlaybackException pendingError) {
        if (player == null || fid == null) return;
        final String reqFid = fid;
        final int gen = ++playReqGen;
        final long seekSeqAtStart = userSeekSeq;
        lastRelinkResumeAtMs = Math.max(0, resumeAt);
        transcodeTrying = false;
        autoRelinking = true;
        lastAutoRelinkMs = System.currentTimeMillis();
        if (playbackService != null) playbackService.setLastAutoRelinkMs(lastAutoRelinkMs);
        log(logReason);
        tvStatus.setText(statusText);
        if ("auto".equals(quality) && !usingTranscode) {
            client.getDownloadUrl(fid, new QuarkClient.Cb<QuarkClient.Link>() {
                @Override public void onOk(QuarkClient.Link link) {
                    if (gen != playReqGen || isFinishing() || isDestroyed() || !reqFid.equals(fid)) return;
                    autoRelinking = false;
                    playUrl = link.url;
                    log("\u91CD\u65B0\u53D6\u94FE\u6210\u529F\uFF1A\u76F4\u94FE");
                    long at = resolveRecoveryPos(resumeAt, seekSeqAtStart);
                    usingTranscode = false;
                    transcodeHls = false;
                    startWithUrl(playUrl, at, false, player == null || player.getPlayWhenReady());
                }
                @Override public void onErr(String message) {
                    if (gen != playReqGen || isFinishing() || isDestroyed() || !reqFid.equals(fid)) return;
                    autoRelinking = false;
                    log("\u91CD\u65B0\u53D6\u94FE\u5931\u8D25\uFF1A" + message);
                    onRelinkFailed(pendingError, message);
                }
            });
            return;
        }
        client.getPlayCatalog(fid, new QuarkClient.Cb<com.quarkplay.app.net.PlaySource.Catalog>() {
            @Override public void onOk(com.quarkplay.app.net.PlaySource.Catalog cat) {
                if (gen != playReqGen || isFinishing() || isDestroyed() || !reqFid.equals(fid)) return;
                autoRelinking = false;
                catalog = cat;
                com.quarkplay.app.net.PlaySource src = cat == null ? null
                        : ("auto".equals(quality) ? cat.lowest() : cat.pick(quality));
                if (src == null && cat != null) src = cat.pick("auto");
                if (src == null || src.url == null || src.url.isEmpty()) {
                    log("\u91CD\u65B0\u53D6\u94FE\u5931\u8D25\uFF1A\u5F53\u524D\u6863\u4F4D\u65E0\u53EF\u7528\u8F6C\u7801\u6D41");
                    onRelinkFailed(pendingError, "\u5F53\u524D\u6863\u4F4D\u65E0\u53EF\u7528\u8F6C\u7801\u6D41");
                    return;
                }
                if (!"auto".equals(quality) && src.resolution != null && !src.resolution.isEmpty()
                        && !quality.equals(src.resolution)) {
                    log("\u6E05\u6670\u5EA6 " + quality + " \u6682\u4E0D\u53EF\u7528\uFF0C\u6539\u7528 " + src.resolution);
                    toast(com.quarkplay.app.net.PlaySource.label(quality) + " \u6682\u4E0D\u53EF\u7528\uFF0C\u5DF2\u5207\u5230 "
                            + com.quarkplay.app.net.PlaySource.label(src.resolution));
                    quality = src.resolution;
                    settings.setQuality(quality);
                    updateQualityUi();
                }
                log("\u91CD\u65B0\u53D6\u94FE\u6210\u529F\uFF1A" + src.resolution + " " + (src.hls ? "hls" : "mp4"));
                long at = resolveRecoveryPos(resumeAt, seekSeqAtStart);
                applyPlaySource(src, at, true);
            }
            @Override public void onErr(String message) {
                if (gen != playReqGen || isFinishing() || isDestroyed() || !reqFid.equals(fid)) return;
                autoRelinking = false;
                log("\u91CD\u65B0\u53D6\u94FE\u5931\u8D25\uFF1A" + message);
                onRelinkFailed(pendingError, message);
            }
        });
    }

    private void onRelinkFailed(@Nullable androidx.media3.common.PlaybackException pendingError, String message) {
        // \u7F51\u7EDC\u6062\u590D\u81EA\u52A8\u91CD\u8BD5\u9014\u4E2D\u5931\u8D25\uFF1A\u6709\u9650\u6B21\u9000\u907F\u8865\u8BD5\uFF0C\u8986\u76D6 Wi-Fi \u91CD\u8FDE\u540E DNS/\u5916\u7F51\u9A8C\u8BC1\u5C1A\u672A\u5C31\u7EEA\u7684\u7A97\u53E3
        if (netRecoveryAttempts > 0 && pendingError == null && player != null && player.getPlayWhenReady()) {
            if (netRecoveryAttempts < 4) {
                waitingForNetwork = true;
                tvStatus.setText("\u7F51\u7EDC\u8FDE\u63A5\u4E2D\uFF0C\u7A0D\u540E\u81EA\u52A8\u91CD\u8BD5\u2026");
                log("\u7F51\u7EDC\u6062\u590D\u91CD\u8BD5\u7B2C " + netRecoveryAttempts + " \u6B21\u672A\u6210\u529F\uFF0C\u7A0D\u540E\u8865\u8BD5\uFF1A" + message);
                handler.postDelayed(this::tryNetworkRecovery, 4000L);
            } else {
                waitingForNetwork = true;
                tvStatus.setText("\u7F51\u7EDC\u4ECD\u4E0D\u7A33\u5B9A\uFF0C\u5F85\u7F51\u7EDC\u7A33\u5B9A\u540E\u81EA\u52A8\u91CD\u8BD5");
                log("\u7F51\u7EDC\u6062\u590D\u91CD\u8BD5\u5DF2\u8FBE 4 \u6B21\u4ECD\u672A\u6210\u529F\uFF0C\u7EE7\u7EED\u76D1\u542C\u7F51\u7EDC\u72B6\u6001\u53D8\u5316\uFF1A" + message);
            }
            return;
        }
        if (!isNetworkAvailable()) {
            enterWaitingForNetwork("\u91CD\u53D6\u94FE\u65F6\u7F51\u7EDC\u672A\u6062\u590D\uFF1A" + message);
        } else if (pendingError != null) {
            handlePlayerError(pendingError);
        } else {
            tvStatus.setText("\u64AD\u653E\u5730\u5740\u5237\u65B0\u5931\u8D25\uFF1A" + message);
        }
    }

    private void enterWaitingForNetwork(String reason) {
        if (isFinishing() || isDestroyed()) return;
        if (!waitingForNetwork) netRecoveryAttempts = 0;
        if (player != null) {
            long cur = player.getCurrentPosition();
            if (cur > 0 && netRecoveryAttempts == 0) lastRelinkResumeAtMs = cur;
        }
        waitingForNetwork = true;
        autoRelinking = false;
        transcodeTrying = false;
        bufferingSinceMs = 0;
        tvStatus.setText("\u7F51\u7EDC\u4E0D\u53EF\u7528\uFF0C\u6062\u590D\u7F51\u7EDC\u540E\u5C06\u81EA\u52A8\u91CD\u8BD5\u2026");
        log("\u7B49\u5F85\u7F51\u7EDC\u6062\u590D\u540E\u81EA\u52A8\u91CD\u8BD5\u7EED\u64AD\uFF08" + reason + "\uFF09");
        showControlsTemporarily();
    }

    private boolean isNetworkAvailable() {
        try {
            android.net.ConnectivityManager cm = connectivityManager != null
                    ? connectivityManager
                    : (android.net.ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            android.net.Network n = cm.getActiveNetwork();
            if (n == null) return false;
            android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(n);
            return caps != null && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) {
            return true;
        }
    }

    private void registerNetworkRecovery() {
        try {
            connectivityManager = (android.net.ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (connectivityManager == null) return;
            networkCallback = new android.net.ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(android.net.Network network) { scheduleNetRecovery(); }
                @Override public void onCapabilitiesChanged(android.net.Network network, android.net.NetworkCapabilities nc) {
                    if (nc != null && (nc.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                            || nc.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET))) {
                        scheduleNetRecovery();
                    }
                }
            };
            connectivityManager.registerNetworkCallback(
                    new android.net.NetworkRequest.Builder()
                            .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            .build(), networkCallback);
        } catch (Exception e) {
            log("\u6CE8\u518C\u7F51\u7EDC\u6062\u590D\u76D1\u542C\u5931\u8D25\uFF1A" + e.getMessage());
        }
    }

    private void scheduleNetRecovery() {
        handler.post(() -> {
            if (isFinishing() || isDestroyed() || !waitingForNetwork) return;
            handler.postDelayed(this::tryNetworkRecovery, 1200L);
        });
    }

    private void tryNetworkRecovery() {
        if (isFinishing() || isDestroyed() || !waitingForNetwork || autoRelinking || player == null) return;
        if (!isNetworkAvailable()) return;
        if (!player.getPlayWhenReady()) {
            // \u7528\u6237\u5728\u65AD\u7F51\u671F\u95F4\u4E3B\u52A8\u6682\u505C\uFF1A\u4E0D\u5F3A\u884C\u81EA\u52A8\u8D77\u64AD\uFF0C\u4FDD\u7559\u7B49\u5F85\u6807\u8BB0\u4EE5\u4FBF\u5176\u6062\u590D\u64AD\u653E\u65F6\u7ACB\u5373\u91CD\u53D6
            log("\u7F51\u7EDC\u5DF2\u6062\u590D\uFF08\u5F53\u524D\u4E3A\u6682\u505C\u72B6\u6001\uFF0C\u4E0D\u81EA\u52A8\u8D77\u64AD\uFF09");
            tvStatus.setText("\u7F51\u7EDC\u5DF2\u6062\u590D\uFF0C\u70B9\u64AD\u653E\u53EF\u7EE7\u7EED");
            return;
        }
        waitingForNetwork = false;
        netRecoveryAttempts++;
        lastAutoRelinkMs = 0L;
        if (playbackService != null) playbackService.setLastAutoRelinkMs(0L);
        autoRelinking = false;
        refreshLink(lastRelinkResumeAtMs, "\u7F51\u7EDC\u5DF2\u6062\u590D\uFF0C\u6B63\u5728\u91CD\u65B0\u83B7\u53D6\u64AD\u653E\u5730\u5740\u2026",
                "\u7F51\u7EDC\u6062\u590D\u81EA\u52A8\u91CD\u53D6\u94FE\u7EED\u64AD\uFF08\u7B2C " + netRecoveryAttempts + " \u6B21\uFF09", null);
    }

    private void showPlaybackError(androidx.media3.common.PlaybackException error) {
        if (isFinishing() || isDestroyed()) return;
        if (error != null && isRetryablePlayerError(error) && !isNetworkAvailable()) {
            lastRelinkResumeAtMs = player == null ? 0 : Math.max(0, player.getCurrentPosition());
            enterWaitingForNetwork("\u8F6C\u7801\u56DE\u9000\u7F51\u7EDC\u9519\u8BEF\u4E14\u5F53\u524D\u65E0\u7F51\u7EDC");
            return;
        }
        String detail = error == null ? "" : (error.getMessage() == null ? error.getErrorCodeName() : firstLine(error.getMessage()));
        tvStatus.setText("\u64AD\u653E\u5931\u8D25\uFF1A" + detail);
        StringBuilder sb = new StringBuilder();
        sb.append("\u9519\u8BEF\uFF1A").append(error == null ? "UNKNOWN" : error.getErrorCodeName()).append('\n');
        if (error != null && error.getMessage() != null) sb.append(error.getMessage()).append('\n');
        if (error != null && error.getCause() != null) {
            sb.append("\u5E95\u5C42\u539F\u56E0\uFF1A").append(error.getCause().getClass().getSimpleName());
            if (error.getCause().getMessage() != null) sb.append(' ').append(firstLine(error.getCause().getMessage()));
            sb.append('\n');
        }
        sb.append("\n\u53EF\u80FD\u539F\u56E0\uFF1A\u89C6\u9891\u7F16\u7801\u8BBE\u5907\u4E0D\u652F\u6301\u3001\u76F4\u94FE/\u8F6C\u7801\u6D41\u5931\u6548\u6216\u7F51\u7EDC\u5F02\u5E38\u3002");
        new AlertDialog.Builder(PlayerActivity.this)
                .setTitle("\u65E0\u6CD5\u64AD\u653E")
                .setMessage(sb.toString())
                .setPositiveButton("\u91CD\u8BD5", (d, w) -> retryPlayback())
                .setNeutralButton("\u67E5\u770B\u8BCA\u65AD", (d, w) -> showDiagnostics())
                .setNegativeButton("\u5173\u95ED", null)
                .show();
    }

    private void startWithUrl(String url, long startAt) {
        // 用当前源的真实类型起播：直链不是 HLS；转码流以 catalog 的 file_format 为准
        usingTranscode = false;
        transcodeHls = false;
        startWithUrl(url, startAt, false, true);
    }

    /**
     * 统一起播入口。hls=true 时显式用 HlsMediaSource：夸克转码流地址不一定带 .m3u8 后缀，
     * DefaultMediaSourceFactory 按后缀推断会把它当普通 mp4 处理导致一直缓冲。
     */
    private void startWithUrl(String url, long startAt, boolean hls) {
        startWithUrl(url, startAt, hls, true);
    }

    private void startWithUrl(String url, long startAt, boolean hls, boolean playWhenReady) {
        if (player == null) { toast("播放器尚未就绪，请稍后重试"); return; }
        // 新源落地：取消尚未提交的合并 seek，并作废所有在途的旧异步取链/降档回调，防互相覆盖重装
        cancelPendingSeek();
        playReqGen++;
        transcodeTrying = false;
        autoRelinking = false;
        playingSourceFid = fid;
        waitingForNetwork = false;
        netRecoveryAttempts = 0;
        // 新源重新计数，避免旧源的卡顿记录影响判定
        bufferingSinceMs = 0;
        stallCount = 0;
        stalledTotalMs = 0;
        lastBufferingEndMs = 0;
        // 同步后台播放服务的会话信息：通知标题、点击回跳参数、页面重建后续播状态
        if (playbackService != null) {
            playbackService.setPlayContext(fid, name, pdirFid, size, thumbUrl, partition, url, hls, usingTranscode);
        }
        // 记录取链时刻并解析链接过期时间：恢复播放前据此判断要不要提前换新链接
        noteLinkInfo(url);
        // 收紧连接/读取超时（10s/20s），配合较小静默重试次数让挂死请求尽快进入 onPlayerError 自愈
        Map<String, String> headers = new HashMap<>();
        headers.put("Cookie", settings.getCookie());
        headers.put("User-Agent", QuarkClient.UA_API);
        headers.put("Referer", QuarkClient.REFERER);
        DefaultHttpDataSource.Factory ds = new DefaultHttpDataSource.Factory()
                .setDefaultRequestProperties(headers)
                .setUserAgent(QuarkClient.UA_API)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(10000)
                .setReadTimeoutMs(20000);
        androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy loadPolicy =
                new androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy(2);
        MediaItem item = new MediaItem.Builder()
                .setUri(url)
                // 缓存键固定用 fid：重取链换签名 URL 后仍命中同一份磁盘缓存区间
                .setCustomCacheKey((fid != null && !fid.isEmpty() ? fid : url) + ":direct")
                .setMediaMetadata(new MediaMetadata.Builder().setTitle(name == null ? "" : name).build())
                .build();
        MediaSource ms;
        if (hls) {
            ms = new androidx.media3.exoplayer.hls.HlsMediaSource.Factory(ds)
                    .setLoadErrorHandlingPolicy(loadPolicy)
                    .setAllowChunklessPreparation(true)
                    .createMediaSource(item);
        } else if (!usingTranscode) {
            // 只有原画直链启用本地磁盘字节缓存（独立 ":direct" 键），往回快退命中本地缓存免 CDN 首字节延迟
            androidx.media3.datasource.cache.CacheDataSource.Factory cds =
                    com.quarkplay.app.player.PlaybackCache.buildDataSourceFactory(this, ds);
            ms = new DefaultMediaSourceFactory(cds)
                    .setLoadErrorHandlingPolicy(loadPolicy)
                    .createMediaSource(item);
        } else {
            // 非 HLS 转码 MP4（fmp4/mp4）与原画字节布局不同，严禁共用缓存命名空间：直接走网络不挂磁盘缓存
            ms = new DefaultMediaSourceFactory(ds)
                    .setLoadErrorHandlingPolicy(loadPolicy)
                    .createMediaSource(item);
        }
        player.setMediaSource(ms);
        player.seekTo(Math.max(0, startAt));
        player.prepare();
        player.setPlayWhenReady(playWhenReady);
        tvStatus.setText(!playWhenReady ? "已暂停" : (startAt > 0 ? ("已从 " + Ui.formatDuration(startAt) + " 继续播放") : "播放中"));
        updatePlayPauseIcon();
    }

    /** 当前实际播放源应用：设置状态并起播。manual 记录是否用户/自动切档。 */
    private void applyPlaySource(com.quarkplay.app.net.PlaySource src, long resumeAt, boolean fromTranscode) {
        applyPlaySource(src, resumeAt, fromTranscode, player == null || player.getPlayWhenReady());
    }

    private void applyPlaySource(com.quarkplay.app.net.PlaySource src, long resumeAt, boolean fromTranscode, boolean playWhenReady) {
        usingTranscode = fromTranscode;
        transcodeHls = src.hls;
        playUrl = src.url;
        retriedTranscode = true;
        if (src.resolution != null && !src.resolution.isEmpty()) {
            updateQualityUi();
        }
        startWithUrl(src.url, resumeAt, src.hls, playWhenReady);
    }

    /** 用户点「重试」：重置转码标记并重新走取链流程。 */
    private void retryPlayback() {
        if (player == null) return;
        waitingForNetwork = false;
        playReqGen++;
        lastAutoRelinkMs = 0;
        if (playbackService != null) playbackService.setLastAutoRelinkMs(0L);
        autoRelinking = false;
        usingTranscode = false;
        transcodeHls = false;
        retriedTranscode = false;
        transcodeTrying = false;
        bufferingSinceMs = 0;
        stallCount = 0;
        stalledTotalMs = 0;
        lastBufferingEndMs = 0;
        playUrl = null;
        tvStatus.setText("\u6B63\u5728\u91CD\u65B0\u83B7\u53D6\u64AD\u653E\u5730\u5740\u2026");
        resolveAndPlay();
    }

    /**
     * 起播取源：
     * auto 档：先取原画直链（清晰度高、带宽够就流畅），卡顿时由 checkBufferingStall 自动降到流畅；
     * 手动档（low/normal/...）：直接从 file/v2/play 清单里取对应档位的转码流，不走原画直链。
     */
    private void resolveAndPlay() {
        autoRelinking = false;
        transcodeTrying = false;
        final long resumeAt = resumePositionMs();
        final String reqFid = fid;
        if (!"auto".equals(quality)) {
            tvStatus.setText("\u6B63\u5728\u83B7\u53D6\u6E05\u6670\u5EA6\uFF1A" + com.quarkplay.app.net.PlaySource.label(quality) + "\u2026");
            loadCatalogAndPlay(quality, resumeAt, true);
            loadExternalSubtitleIfNeeded();
            return;
        }
        final int gen = ++playReqGen;
        tvStatus.setText("\u6B63\u5728\u83B7\u53D6\u64AD\u653E\u5730\u5740\u2026");
        client.getDownloadUrl(fid, new QuarkClient.Cb<QuarkClient.Link>() {
            @Override public void onOk(QuarkClient.Link link) {
                if (gen != playReqGen || isFinishing() || isDestroyed() || !reqFid.equals(fid)) return;
                playUrl = link.url;
                startWithUrl(playUrl, resumeAt);
                loadExternalSubtitleIfNeeded();
            }
            @Override public void onErr(String message) {
                if (gen != playReqGen || isFinishing() || isDestroyed() || !reqFid.equals(fid)) return;
                if (message != null && (message.contains("require login") || message.contains("\u5C1A\u672A\u767B\u5F55") || message.contains("\u767B\u5F55\u72B6\u6001\u5DF2\u5931\u6548"))) {
                    settings.logout();
                    toast("\u767B\u5F55\u5DF2\u5931\u6548\uFF0C\u8BF7\u91CD\u65B0\u767B\u5F55");
                    finish();
                    return;
                }
                tvStatus.setText(message);
                log("\u83B7\u53D6\u64AD\u653E\u5730\u5740\u5931\u8D25\uFF1A" + message);
                new AlertDialog.Builder(PlayerActivity.this)
                        .setTitle("\u65E0\u6CD5\u64AD\u653E")
                        .setMessage(message + "\n\n\u53EF\u80FD\u539F\u56E0\uFF1A\u767B\u5F55\u6001\u8FC7\u671F / \u6587\u4EF6\u88AB\u79FB\u52A8 / \u5938\u514B\u63A5\u53E3\u8FD4\u56DE\u53D8\u5316\u3002\u53EF\u76F4\u63A5\u91CD\u8BD5\uFF0C\u6216\u5173\u95ED\u540E\u6362\u4E00\u96C6\u3002")
                        .setPositiveButton("\u91CD\u8BD5", (d, w) -> retryPlayback())
                        .setNegativeButton("\u5173\u95ED", null)
                        .setCancelable(true)
                        .show();
            }
        });
    }

    private long resumePositionMs() {
        HistoryStore.Record rec = history.find(partition, fid);
        if (rec != null && rec.positionMs > 5000) {
            if (rec.durationMs <= 0 || rec.positionMs < rec.durationMs - 8000) return rec.positionMs;
        }
        return 0;
    }

    private void loadExternalSubtitleIfNeeded() {
        if (settings.isAutoExternalSubtitle()) tryLoadExternalSubtitle(false);
    }

    private void loadCatalogAndPlay(String wanted, long resumeAt, boolean playWhenReady) {
        autoRelinking = false;
        transcodeTrying = true;
        final int gen = ++playReqGen;
        final long seekSeqAtStart = userSeekSeq;
        final String reqFid = fid;
        client.getPlayCatalog(fid, new QuarkClient.Cb<com.quarkplay.app.net.PlaySource.Catalog>() {
            @Override public void onOk(com.quarkplay.app.net.PlaySource.Catalog cat) {
                if (gen != playReqGen || isFinishing() || isDestroyed() || !reqFid.equals(fid)) return;
                transcodeTrying = false;
                catalog = cat;
                com.quarkplay.app.net.PlaySource src = cat == null ? null : cat.pick(wanted);
                if (src == null) {
                    log("\u6E05\u6670\u5EA6 " + wanted + " \u4E0D\u53EF\u7528\uFF0C\u53EF\u7528\uFF1A" + (cat == null ? "\u65E0" : com.quarkplay.app.net.PlaySource.sortedAvailable(cat)));
                    src = cat == null ? null : cat.pick("auto");
                    if (src != null) {
                        toast(com.quarkplay.app.net.PlaySource.label(wanted) + " \u6682\u4E0D\u53EF\u7528\uFF0C\u5DF2\u5207\u5230 "
                                + com.quarkplay.app.net.PlaySource.label(src.resolution));
                        quality = src.resolution;
                        settings.setQuality(quality);
                    }
                }
                if (src == null) {
                    tvStatus.setText("\u6CA1\u6709\u53EF\u7528\u7684\u8F6C\u7801\u6D41");
                    toast("\u6CA1\u6709\u53EF\u7528\u7684\u8F6C\u7801\u6D41\uFF0C\u8BF7\u7A0D\u540E\u91CD\u8BD5");
                    updateQualityUi();
                    return;
                }
                log("\u6E05\u6670\u5EA6\u5207\u6362\uFF1A" + wanted + " \u2192 " + src.resolution + " " + (src.hls ? "hls" : "mp4"));
                long at = resolveRecoveryPos(resumeAt, seekSeqAtStart);
                applyPlaySource(src, at, true, playWhenReady);
            }
            @Override public void onErr(String message) {
                if (gen != playReqGen || isFinishing() || isDestroyed() || !reqFid.equals(fid)) return;
                transcodeTrying = false;
                log("\u83B7\u53D6\u6E05\u6670\u5EA6\u5931\u8D25\uFF1A" + message);
                toast("\u83B7\u53D6\u6E05\u6670\u5EA6\u5931\u8D25\uFF1A" + message);
                updateQualityUi();
            }
        });
    }

    // ---------------------------------------------------------------- AI 字幕

    private void showAiDialog() {
        View v = LayoutInflater.from(this).inflate(R.layout.dialog_ai_subtitle, null);
        final SideSheet dlg = newSideSheet(v);
        bindAiDialogContent(v, dlg::dismiss);
        dlg.show();
    }

    /** AI 字幕面板内容绑定（不含关闭逻辑）：点开始保存设置后执行 closeAction 再 startAi。 */
    private void bindAiDialogContent(View v, Runnable closeAction) {
        Spinner spSource = v.findViewById(R.id.sp_source);
        Spinner spTranslate = v.findViewById(R.id.sp_translate);
        spSource.setAdapter(makeSpinnerAdapter(LANG_LABELS));
        spTranslate.setAdapter(makeSpinnerAdapter(TRANS_LABELS));

        String curSrc = settings.getSubtitleLang();
        for (int i = 0; i < LANG_CODES.length; i++) if (LANG_CODES[i].equals(curSrc)) { spSource.setSelection(i); break; }
        String curTr = settings.getSubtitleTranslateLang();
        for (int i = 0; i < TRANS_CODES.length; i++) if (TRANS_CODES[i].equals(curTr)) { spTranslate.setSelection(i); break; }

        v.findViewById(R.id.btn_ai_start).setOnClickListener(x -> {
            int si = spSource.getSelectedItemPosition();
            int ti = spTranslate.getSelectedItemPosition();
            settings.setSubtitleLang(LANG_CODES[Math.max(0, si)]);
            settings.setSubtitleTranslateLang(TRANS_CODES[Math.max(0, ti)]);
            closeAction.run();
            startAi();
        });
    }

    private ArrayAdapter<String> makeSpinnerAdapter(String[] labels) {
        return new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, labels) {
            @NonNull @Override public View getView(int position, View convertView, @NonNull android.view.ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                tv.setTextColor(getColor(R.color.text));
                return tv;
            }
            @Override public View getDropDownView(int position, View convertView, @NonNull android.view.ViewGroup parent) {
                TextView tv = (TextView) super.getDropDownView(position, convertView, parent);
                tv.setTextColor(getColor(R.color.text));
                tv.setBackgroundColor(getColor(R.color.surface2));
                return tv;
            }
        };
    }

    private void startAi() {
        if (playUrl == null) { toast("播放地址还未准备好"); return; }
        if (aiRunning) return;
        aiCues.clear();
        partialOrig = ""; partialTrans = ""; lastSubtitleShown = "";
        aiRunning = true;
        final int gen = ++aiGen;
        tvStatus.setText("AI字幕：查询权限…");
        log("开始 AI 字幕：lang=" + settings.getSubtitleLang() + " translate=" + settings.getSubtitleTranslateLang());

        QuarkAiSubtitleClient.Listener listener = new QuarkAiSubtitleClient.Listener() {
            private boolean stale() { return gen != aiGen; }

            @Override public void onStatus(String text) {
                handler.post(() -> { if (!stale()) tvStatus.setText("AI字幕：" + text); });
            }
            @Override public void onLog(String line) {
                log(line);
            }
            @Override public void onCue(SubtitleCue cue) {
                handler.post(() -> {
                    if (stale()) return;
                    addOrUpdateCue(aiCues, cue);
                });
            }
            @Override public void onPartial(String text, String translation) {
                handler.post(() -> {
                    if (stale()) return;
                    partialOrig = text == null ? "" : text;
                    partialTrans = translation == null ? "" : translation;
                });
            }
            @Override public void onError(String message) {
                handler.post(() -> {
                    if (stale()) return;
                    aiRunning = false;
                    partialOrig = ""; partialTrans = "";
                    tvStatus.setText("AI字幕失败：" + firstLine(message));
                    new AlertDialog.Builder(PlayerActivity.this)
                            .setTitle("AI 字幕生成失败")
                            .setMessage(message)
                            .setPositiveButton("查看诊断", (d, w) -> showDiagnostics())
                            .setNegativeButton("关闭", null)
                            .show();
                });
            }
            @Override public void onFinished() {
                handler.post(() -> {
                    if (stale()) return;
                    aiRunning = false;
                    partialOrig = ""; partialTrans = "";
                    if (!aiCues.isEmpty()) {
                        tvStatus.setText("AI字幕就绪：已生成 " + aiCues.size() + " 条字幕");
                        toast("AI 字幕已就绪（" + aiCues.size() + " 条）");
                    }
                });
            }
        };
        aiClient = new QuarkAiSubtitleClient(this, fid,
                settings.getSubtitleLang(), settings.getSubtitleTranslateLang(), listener);
        aiClient.start();
    }

    private void stopAi() {
        aiGen++;
        QuarkAiSubtitleClient c = aiClient;
        aiClient = null;
        if (c != null) { try { c.stop(); } catch (Exception ignored) { } }
        aiRunning = false;
        partialOrig = ""; partialTrans = "";
        if (!aiCues.isEmpty()) tvStatus.setText("AI字幕已停止（保留已生成字幕）");
    }

    private void restartAi() {
        aiGen++;
        final int gen = aiGen;
        QuarkAiSubtitleClient c = aiClient;
        aiClient = null;
        if (c != null) { try { c.stop(); } catch (Exception ignored) { } }
        aiRunning = false;
        partialOrig = ""; partialTrans = "";
        aiCues.clear();
        handler.postDelayed(() -> {
            if (gen == aiGen && inForeground && !isFinishing() && !isDestroyed() && player != null && !aiRunning) {
                startAi();
            }
        }, 500);
    }

    private static void addOrUpdateCue(List<SubtitleCue> list, SubtitleCue c) {
        if (c == null || c.text == null || c.text.isEmpty()) return;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).startMs == c.startMs) {
                list.set(i, c);
                return;
            }
        }
        list.add(c);
        list.sort((a, b) -> Long.compare(a.startMs, b.startMs));
    }

    // ---------------------------------------------------------------- 外挂字幕

    // ---------------------------------------------------------------- 字幕统一面板

    /** 底部「字幕」入口：AI 字幕 / 外挂字幕 / 字幕样式 统一面板。 */
    private void showSubtitleSheet() {
        View v = LayoutInflater.from(this).inflate(R.layout.sheet_subtitle, null);
        final SideSheet dlg = newSideSheet(v);
        TextView state = v.findViewById(R.id.tv_sub_state);
        TextView aiState = v.findViewById(R.id.tv_sub_ai_state);
        TextView extState = v.findViewById(R.id.tv_sub_ext_state);
        if (aiRunning) {
            aiState.setText("生成中…");
        } else if (!aiCues.isEmpty()) {
            aiState.setText("已就绪 " + aiCues.size() + " 条");
        } else {
            aiState.setText("未开启");
        }
        extState.setText(extCues.isEmpty() ? "未加载" : "已加载 " + extCues.size() + " 条");
        state.setText("AI 字幕由夸克云端转写，外挂字幕自动匹配同目录 .srt / .vtt");

        v.findViewById(R.id.sub_ai).setOnClickListener(x -> {
            dlg.dismiss();
            handler.postDelayed(() -> {
                if (aiRunning) stopAi(); else showAiDialog();
            }, 120);
        });
        v.findViewById(R.id.sub_ext).setOnClickListener(x -> {
            dlg.dismiss();
            handler.postDelayed(this::showExternalSubtitleDialog, 120);
        });
        v.findViewById(R.id.sub_style).setOnClickListener(x -> {
            dlg.dismiss();
            handler.postDelayed(this::showSubtitleStyleSheet, 120);
        });
        dlg.show();
    }

    // ---------------------------------------------------------------- 选集 & 自动连播

    /** 拉取当前视频所在目录的视频列表（按网盘当前排序），用于选集面板与自动连播。 */
    private void loadEpisodes(QuarkClient.Cb<List<QuarkFile>> cb) {
        if (episodes != null) {
            if (cb != null) cb.onOk(episodes);
            return;
        }
        if (pdirFid == null || pdirFid.isEmpty()) {
            if (cb != null) cb.onErr("\u7F3A\u5C11\u76EE\u5F55\u4FE1\u606F\uFF0C\u65E0\u6CD5\u52A0\u8F7D\u9009\u96C6");
            return;
        }
        if (cb != null) episodeWaiters.add(cb);
        if (episodesLoading) return;
        episodesLoading = true;
        final String dirFid = pdirFid;
        client.listDir(dirFid, settings.getSort(), new QuarkClient.Cb<List<QuarkFile>>() {
            private List<QuarkClient.Cb<List<QuarkFile>>> drainWaiters() {
                List<QuarkClient.Cb<List<QuarkFile>>> list = new ArrayList<>(episodeWaiters);
                episodeWaiters.clear();
                return list;
            }
            @Override public void onOk(List<QuarkFile> files) {
                episodesLoading = false;
                List<QuarkFile> vids = new ArrayList<>();
                for (QuarkFile f : files) if (!f.dir && f.isVideo) vids.add(f);
                episodes = vids;
                updateEpisodeIndex();
                for (QuarkClient.Cb<List<QuarkFile>> w : drainWaiters()) {
                    if (w != null) w.onOk(episodes);
                }
            }
            @Override public void onErr(String message) {
                episodesLoading = false;
                for (QuarkClient.Cb<List<QuarkFile>> w : drainWaiters()) {
                    if (w != null) w.onErr(message);
                }
            }
        });
    }

    private void updateEpisodeIndex() {
        episodeIndex = -1;
        if (episodes != null && fid != null) {
            for (int i = 0; i < episodes.size(); i++) {
                if (fid.equals(episodes.get(i).fid)) { episodeIndex = i; break; }
            }
        }
    }

    private void showEpisodesSheet() {
        View v = LayoutInflater.from(this).inflate(R.layout.sheet_episodes, null);
        final SideSheet dlg = newSideSheet(v);
        episodesDialog = dlg;
        episodesList = v.findViewById(R.id.episode_list);
        episodesHint = v.findViewById(R.id.tv_episode_hint);
        dlg.setOnDismissListener(() -> {
            if (episodesDialog == dlg) {
                episodesDialog = null;
                episodesList = null;
                episodesHint = null;
            }
        });
        episodesHint.setText("\u6B63\u5728\u52A0\u8F7D\u5F53\u524D\u76EE\u5F55\u7684\u89C6\u9891\u2026");
        dlg.show();

        final QuarkClient.Cb<List<QuarkFile>> cb = new QuarkClient.Cb<List<QuarkFile>>() {
            @Override public void onOk(List<QuarkFile> list) {
                if (episodesDialog != dlg || isFinishing() || isDestroyed()) return;
                fillEpisodesList(list);
            }
            @Override public void onErr(String message) {
                if (episodesDialog != dlg || isFinishing() || isDestroyed()) return;
                episodesHint.setText("\u52A0\u8F7D\u9009\u96C6\u5931\u8D25\uFF1A" + message + "\uFF08\u70B9\u6B64\u91CD\u8BD5\uFF09");
            }
        };
        episodesHint.setOnClickListener(x -> {
            if (episodesHint == null) return;
            episodesHint.setText("\u6B63\u5728\u52A0\u8F7D\u5F53\u524D\u76EE\u5F55\u7684\u89C6\u9891\u2026");
            episodes = null;
            loadEpisodes(cb);
        });
        loadEpisodes(cb);
    }

    private void fillEpisodesList(List<QuarkFile> list) {
        if (episodesList == null || episodesHint == null) return;
        episodesList.removeAllViews();
        if (list == null || list.isEmpty()) {
            episodesHint.setText("当前目录没有其他视频");
            return;
        }
        if (episodeIndex < 0) {
            episodesHint.setText("当前视频不在该目录列表中（共 " + list.size() + " 集）");
        } else {
            episodesHint.setText("第 " + (episodeIndex + 1) + " 集 / 共 " + list.size() + " 集");
        }

        for (int i = 0; i < list.size(); i++) {
            final QuarkFile f = list.get(i);
            final int idx = i;
            boolean current = idx == episodeIndex;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(12), dp(12), dp(12));
            row.setLayoutParams(new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setCornerRadius(dp(10));
            if (current) {
                bg.setColor(getColor(R.color.secondary_container));
                row.setBackground(bg);
            } else {
                android.util.TypedValue tv = new android.util.TypedValue();
                getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true);
                if (tv.resourceId != 0) row.setBackgroundResource(tv.resourceId);
            }

            TextView num = new TextView(this);
            num.setText(String.valueOf(idx + 1));
            num.setTextSize(12);
            num.setTextColor(current ? getColor(R.color.primary) : getColor(R.color.muted));
            num.setMinWidth(dp(26));
            row.addView(num);

            LinearLayout mid = new LinearLayout(this);
            mid.setOrientation(LinearLayout.VERTICAL);
            mid.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            TextView name = new TextView(this);
            name.setText(f.name);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            name.setTextSize(14);
            name.setTextColor(current ? getColor(R.color.primary) : getColor(R.color.text));
            name.setTypeface(null, current ? Typeface.BOLD : Typeface.NORMAL);
            mid.addView(name);

            HistoryStore.Record rec = history.find(partition, f.fid);
            String sub = current ? "播放中" : "";
            if (rec != null && rec.positionMs > 5000) {
                String prog = "看到 " + Ui.formatDuration(rec.positionMs);
                sub = sub.isEmpty() ? prog : sub + " · " + prog;
            }
            if (!sub.isEmpty()) {
                TextView st = new TextView(this);
                st.setText(sub);
                st.setTextSize(11);
                st.setTextColor(current ? getColor(R.color.primary) : getColor(R.color.muted));
                mid.addView(st);
            }
            row.addView(mid);

            ImageView check = new ImageView(this);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(18), dp(18));
            clp.leftMargin = dp(8);
            check.setLayoutParams(clp);
            check.setImageResource(R.drawable.ic_check);
            check.setColorFilter(getColor(R.color.primary));
            check.setVisibility(current ? View.VISIBLE : View.INVISIBLE);
            row.addView(check);

            row.setOnClickListener(x -> {
                if (idx == episodeIndex) { dlgDismissEpisodes(); return; }
                dlgDismissEpisodes();
                switchEpisode(f);
            });
            episodesList.addView(row);
        }
    }

    private void dlgDismissEpisodes() {
        SideSheet d = episodesDialog;
        episodesDialog = null;
        episodesList = null;
        episodesHint = null;
        if (d != null) d.dismiss();
    }

    /** 切换到目录里的另一集：保存当前进度 → 更新标识 → 重新取链起播（有历史则续播）。 */
    private void switchEpisode(QuarkFile f) {
        if (f == null || f.fid == null) return;
        cancelPendingSeek();
        if (player != null) {
            long pos = player.getCurrentPosition();
            long dur = player.getDuration();
            if (dur > 0 && dur != C.TIME_UNSET) lastKnownDuration = dur;
            if (pos > 0 && fid != null && fid.equals(playingSourceFid)) saveHistory(pos, lastKnownDuration);
            player.pause();
        }
        playReqGen++;
        waitingForNetwork = false;
        preferredAudioNumber = 0;
        if (playbackService != null) playbackService.setPreferredAudioNumber(0);
        if (aiRunning) stopAi();
        aiCues.clear();
        extCues.clear();
        partialOrig = ""; partialTrans = "";
        lastSubtitleShown = "";
        appliedSubStyleKey = -1;

        fid = f.fid;
        name = f.name;
        size = f.size;
        thumbUrl = f.thumbnail == null ? "" : f.thumbnail;
        updateEpisodeIndex();
        playUrl = null;
        usingTranscode = false;
        transcodeHls = false;
        retriedTranscode = false;
        transcodeTrying = false;
        catalog = null;
        lastKnownDuration = 0;
        lastSavedPos = -1;
        bufferingSinceMs = 0;
        stallCount = 0;
        stalledTotalMs = 0;
        lastBufferingEndMs = 0;
        lastAutoRelinkMs = 0;
        if (playbackService != null) playbackService.setLastAutoRelinkMs(0L);
        autoRelinking = false;
        linkFetchedAtMs = 0;
        linkExpiresAtMs = 0;
        tvTitle.setText(name == null ? "" : name);
        bindCover();
        log("\u9009\u96C6\u5207\u6362\uFF1A" + name + "\uFF08" + (episodeIndex + 1) + "/" + (episodes == null ? 0 : episodes.size()) + "\uFF09");
        if (episodesDialog != null) dlgDismissEpisodes();
        resolveAndPlay();
        showControlsTemporarily();
    }

    /** 播完自动切下一集；返回 true 表示已切走（或已发起切集）。 */
    private boolean maybePlayNextEpisode() {
        if (!settings.isAutoNextEnabled()) return false;
        if (episodes == null) {
            // 预取可能失败（当时网络抖动）：再试一次，成功且有下一集则自动切
            if (pdirFid == null || pdirFid.isEmpty() || episodesLoading) return false;
            loadEpisodes(new QuarkClient.Cb<List<QuarkFile>>() {
                @Override public void onOk(List<QuarkFile> list) {
                    if (player == null || player.getPlaybackState() != Player.STATE_ENDED) return;
                    int next = episodeIndex + 1;
                    if (next > 0 && next < list.size()) {
                        tvStatus.setText("自动连播下一集…");
                        switchEpisode(list.get(next));
                    } else {
                        onPlaybackEnded();
                    }
                }
                @Override public void onErr(String message) { onPlaybackEnded(); }
            });
            return true;
        }
        if (episodeIndex < 0) return false;
        int next = episodeIndex + 1;
        if (next < 0 || next >= episodes.size()) return false;
        final QuarkFile f = episodes.get(next);
        switchEpisode(f);
        return true;
    }

    private void showExternalSubtitleDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(8), dp(14), dp(14));

        // 头部
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("外挂字幕");
        title.setTextColor(getColor(R.color.text));
        title.setTextSize(18);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(title);
        ImageButton close = new ImageButton(this);
        close.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        close.setBackgroundResource(android.R.color.transparent);
        close.setImageResource(R.drawable.ic_close);
        close.setColorFilter(getColor(R.color.muted));
        close.setContentDescription("关闭");
        close.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        header.addView(close);
        box.addView(header);

        final SideSheet[] holder = new SideSheet[1];
        box.addView(buildExternalSubBody(() -> { if (holder[0] != null) holder[0].dismiss(); }));

        SideSheet dlg = newSideSheet(box);
        close.setOnClickListener(x -> dlg.dismiss());
        holder[0] = dlg;
        dlg.show();
    }

    /** 外挂字幕内容（不含标题栏）：自动查找 / 关闭外挂字幕 执行后先调 closeAction 再执行结果。 */
    private View buildExternalSubBody(Runnable closeAction) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        TextView hint = new TextView(this);
        hint.setText("自动在视频同目录下查找同名 .srt / .vtt 字幕文件");
        hint.setTextColor(getColor(R.color.muted));
        hint.setTextSize(12);
        hint.setPadding(dp(4), dp(6), dp(4), dp(10));
        body.addView(hint);

        TextView find = new TextView(this);
        find.setText("自动查找同目录同名字幕（.srt / .vtt）");
        find.setTextColor(getColor(R.color.text));
        find.setTextSize(15);
        find.setBackgroundResource(R.drawable.bg_card);
        find.setPadding(dp(14), dp(14), dp(14), dp(14));
        find.setOnClickListener(x -> {
            closeAction.run();
            tryLoadExternalSubtitle(true);
        });
        body.addView(find);

        TextView off = new TextView(this);
        off.setText("关闭外挂字幕");
        off.setTextColor(getColor(R.color.muted));
        off.setTextSize(15);
        off.setPadding(dp(14), dp(14), dp(14), dp(14));
        off.setOnClickListener(x -> {
            closeAction.run();
            extCues.clear();
            tvStatus.setText("已关闭外挂字幕");
        });
        body.addView(off);
        return body;
    }

    private void tryLoadExternalSubtitle(boolean manual) {
        if (pdirFid == null || pdirFid.isEmpty() || name == null) {
            if (manual) toast("缺少目录信息，无法查找外挂字幕");
            return;
        }
        final String base = stripExt(name);
        client.listDir(pdirFid, new QuarkClient.Cb<List<QuarkFile>>() {
            @Override public void onOk(List<QuarkFile> files) {
                QuarkFile best = null;
                for (QuarkFile f : files) {
                    if (f.dir) continue;
                    String lower = f.name.toLowerCase(Locale.ROOT);
                    if (!(lower.endsWith(".srt") || lower.endsWith(".vtt"))) continue;
                    String b = f.name.substring(0, f.name.length() - 4);
                    if (b.equalsIgnoreCase(base)) { best = f; if (lower.endsWith(".srt")) break; }
                    else if (best == null && b.toLowerCase(Locale.ROOT).startsWith(base.toLowerCase(Locale.ROOT))) best = f;
                }
                if (best == null) {
                    if (manual) toast("同目录没有找到同名字幕文件（.srt / .vtt）");
                    return;
                }
                final QuarkFile chosen = best;
                client.getDownloadUrl(chosen.fid, new QuarkClient.Cb<QuarkClient.Link>() {
                    @Override public void onOk(QuarkClient.Link link) {
                        client.fetchText(link.url, 3_000_000, new QuarkClient.Cb<String>() {
                            @Override public void onOk(String text) {
                                List<SubtitleCue> parsed = SubtitleParser.parse(text);
                                if (parsed.isEmpty()) {
                                    if (manual) toast("字幕文件解析结果为空");
                                    return;
                                }
                                extCues.clear();
                                extCues.addAll(parsed);
                                tvStatus.setText("已加载外挂字幕：" + chosen.name + "（" + parsed.size() + " 条）");
                                if (manual) toast("已加载 " + parsed.size() + " 条字幕");
                                log("外挂字幕已加载：" + chosen.name + "，" + parsed.size() + " 条");
                            }
                            @Override public void onErr(String message) {
                                if (manual) toast("读取字幕失败：" + message);
                            }
                        });
                    }
                    @Override public void onErr(String message) {
                        if (manual) toast("获取字幕地址失败：" + message);
                    }
                });
            }
            @Override public void onErr(String message) {
                if (manual) toast("列目录失败：" + message);
            }
        });
    }

    private static String stripExt(String n) {
        if (n == null) return "";
        int i = n.lastIndexOf('.');
        return i > 0 ? n.substring(0, i) : n;
    }

    // ---------------------------------------------------------------- 字幕叠加层

    private void applySubtitleStyle(boolean force) {
        int size = settings.getSubtitleSizeLevel();
        int pos = settings.getSubtitlePositionLevel();
        int alpha = settings.getSubtitleBgAlpha();
        boolean showOrig = settings.isShowSubtitleOriginal();
        boolean showTrans = settings.isShowSubtitleTranslation();
        int key = (size * 1000 + pos * 100 + alpha) * 4 + (showOrig ? 2 : 0) + (showTrans ? 1 : 0);
        if (!force && key == appliedSubStyleKey) return;
        appliedSubStyleKey = key;

        tvSubOrig.setTextSize(SubtitleStyle.origSp(size));
        tvSubTrans.setTextSize(SubtitleStyle.transSp(size));
        tvSubOrig.setVisibility(showOrig ? View.VISIBLE : View.GONE);
        tvSubTrans.setVisibility(showTrans ? View.VISIBLE : View.GONE);

        // 底边距：控制层可见时上移到控制条上方；隐藏时按位置档位贴近底部（低档 36dp）
        int margin = Math.round(SubtitleStyle.marginBottomDp(pos) * getResources().getDisplayMetrics().density);
        if (controlsVisible) {
            margin = Math.max(margin, bottomPanel.getHeight() > 0 ? bottomPanel.getHeight() + dp(12) : dp(136));
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) subtitleBox.getLayoutParams();
        lp.bottomMargin = margin;
        subtitleBox.setLayoutParams(lp);

        // 背景不透明度（保留圆角形状，改 solid 颜色的 alpha）
        int bgColor = SubtitleStyle.withAlpha(Color.BLACK, alpha);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(10));
        bg.setColor(bgColor);
        subtitleBox.setBackground(bg);

        lastSubtitleShown = "";
    }

    private void updateOverlay() {
        applySubtitleStyle(false);
        boolean showOrig = settings.isShowSubtitleOriginal();
        boolean showTrans = settings.isShowSubtitleTranslation();
        String orig = "", trans = "";
        if (!partialOrig.isEmpty() || !partialTrans.isEmpty()) {
            orig = partialOrig;
            trans = partialTrans;
        } else {
            long pos = player == null ? 0 : player.getCurrentPosition();
            SubtitleCue cue = null;
            if (!aiCues.isEmpty()) cue = SubtitleParser.findAt(aiCues, pos);
            if (cue == null && !extCues.isEmpty()) cue = SubtitleParser.findAt(extCues, pos);
            orig = cue == null || cue.text == null ? "" : cue.text;
            trans = cue == null || cue.translation == null ? "" : cue.translation;
        }
        if (!showOrig) orig = "";
        if (!showTrans) trans = "";
        String key = orig + "\u0001" + trans;
        if (key.equals(lastSubtitleShown)) return;
        lastSubtitleShown = key;
        if (orig.isEmpty() && trans.isEmpty()) {
            subtitleBox.setVisibility(View.GONE);
            return;
        }
        subtitleBox.setVisibility(View.VISIBLE);
        tvSubOrig.setText(orig);
        tvSubOrig.setVisibility(orig.isEmpty() ? View.GONE : View.VISIBLE);
        tvSubTrans.setText(trans);
        tvSubTrans.setVisibility(trans.isEmpty() ? View.GONE : View.VISIBLE);
        subtitleBox.post(() -> {
            int maxW = (int) (getResources().getDisplayMetrics().widthPixels * 0.86f);
            if (subtitleBox.getWidth() > maxW) {
                int textW = maxW - subtitleBox.getPaddingLeft() - subtitleBox.getPaddingRight();
                tvSubOrig.setMaxWidth(Math.max(10, textW));
                tvSubTrans.setMaxWidth(Math.max(10, textW));
            }
        });
    }

    // ---------------------------------------------------------------- 更多 / 清晰度 / 字幕样式 / 诊断

    /** 统一构造侧边抽屉（不遮挡全屏视频），并挂好关闭按钮。 */
    private SideSheet newSideSheet(View content) {
        SideSheet dlg = new SideSheet(this);
        trackedSideSheets.add(dlg);
        dlg.setContent(content);
        View close = content.findViewById(R.id.side_close);
        if (close != null) close.setOnClickListener(x -> dlg.dismiss());
        return dlg;
    }

    // ---------------------------------------------------------------- 「更多」多层级菜单（原地替换 + 返回栈）

    private static class MorePage {
        final String title;
        final View view;
        MorePage(String title, View view) { this.title = title; this.view = view; }
    }

    private interface MorePageFactory { MorePage create(); }

    private final Deque<MorePageFactory> moreBackStack = new ArrayDeque<>();
    private MorePageFactory currentMoreFactory;
    private SideSheet moreSheet;
    private FrameLayout moreContainer;
    private TextView moreHeaderTitle;
    private View moreHeaderBack;
    private boolean moreAnimating = false;

    private void showMoreSheet() {
        moreBackStack.clear();
        currentMoreFactory = this::buildMoreRootPage;
        moreAnimating = false;

        LinearLayout host = new LinearLayout(this);
        host.setOrientation(LinearLayout.VERTICAL);
        host.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 统一导航头：左上返回（一级隐藏占位）、标题、右上 × 全关
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(14), dp(8), dp(10), dp(4));

        ImageButton backBtn = new ImageButton(this);
        backBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        backBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        backBtn.setImageResource(R.drawable.ic_back);
        backBtn.setColorFilter(getColor(R.color.text));
        backBtn.setContentDescription("返回上一级");
        android.util.TypedValue borderless = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, borderless, true);
        if (borderless.resourceId != 0) backBtn.setBackgroundResource(borderless.resourceId);
        backBtn.setOnClickListener(x -> { if (!moreGoBack() && moreSheet != null) moreSheet.dismiss(); });
        moreHeaderBack = backBtn;
        header.addView(backBtn);

        TextView title = new TextView(this);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = dp(6);
        title.setLayoutParams(tlp);
        title.setTextSize(18);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(getColor(R.color.text));
        moreHeaderTitle = title;
        header.addView(title);

        ImageButton closeBtn = new ImageButton(this);
        closeBtn.setId(R.id.side_close); // newSideSheet 自动绑定关闭当前抽屉
        closeBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        closeBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        closeBtn.setImageResource(R.drawable.ic_close);
        closeBtn.setColorFilter(getColor(R.color.muted));
        closeBtn.setContentDescription("关闭");
        if (borderless.resourceId != 0) closeBtn.setBackgroundResource(borderless.resourceId);
        header.addView(closeBtn);
        host.addView(header);

        moreContainer = new FrameLayout(this);
        host.addView(moreContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        final SideSheet dlg = newSideSheet(host);
        moreSheet = dlg;
        dlg.setBackInterceptor(() -> moreGoBack());
        dlg.setOnDismissListener(() -> {
            moreBackStack.clear();
            moreAnimating = false;
            if (moreSheet == dlg) moreSheet = null;
        });
        showMorePage(currentMoreFactory.create(), true, true);
        dlg.show();
    }

    private void moreNavigate(MorePageFactory next) {
        if (moreSheet == null || moreContainer == null || moreAnimating) return;
        moreBackStack.push(currentMoreFactory);
        currentMoreFactory = next;
        showMorePage(next.create(), true, false);
    }

    /** 返回上一级：栈非空则 pop 并消费返回键，栈空返回 false 由抽屉执行全关。 */
    private boolean moreGoBack() {
        if (moreAnimating) return true;
        if (moreBackStack.isEmpty()) return false;
        currentMoreFactory = moreBackStack.pop();
        showMorePage(currentMoreFactory.create(), false, false);
        return true;
    }

    /** 不进出栈，原地无动画刷新当前页（用于音效点选后更新勾选）。 */
    private void moreRefreshCurrent() {
        if (currentMoreFactory == null || moreContainer == null || moreAnimating) return;
        showMorePage(currentMoreFactory.create(), true, true);
    }

    private void showMorePage(MorePage page, boolean forward, boolean immediate) {
        if (moreContainer == null) return;
        moreHeaderTitle.setText(page.title);
        moreHeaderBack.setVisibility(moreBackStack.isEmpty() ? View.INVISIBLE : View.VISIBLE);
        if (page.view.getParent() instanceof ViewGroup) {
            ((ViewGroup) page.view.getParent()).removeView(page.view);
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        if (immediate || moreContainer.getChildCount() == 0) {
            moreContainer.animate().cancel();
            moreContainer.removeAllViews();
            moreContainer.addView(page.view, lp);
            moreAnimating = false;
            return;
        }

        final View oldView = moreContainer.getChildAt(0);
        moreAnimating = true;
        float w = moreContainer.getWidth() > 0 ? moreContainer.getWidth() : dp(320);
        page.view.setAlpha(0f);
        page.view.setTranslationX(forward ? w * 0.3f : -w * 0.25f);
        moreContainer.addView(page.view, lp);
        android.view.animation.DecelerateInterpolator interp =
                new android.view.animation.DecelerateInterpolator(1.5f);
        oldView.animate().translationX(forward ? -w * 0.2f : w * 0.3f).alpha(0f)
                .setDuration(180).setInterpolator(interp).start();
        page.view.animate().translationX(0f).alpha(1f).setDuration(180).setInterpolator(interp)
                .withEndAction(() -> {
                    if (oldView.getParent() == moreContainer) moreContainer.removeView(oldView);
                    page.view.setTranslationX(0f);
                    page.view.setAlpha(1f);
                    moreAnimating = false;
                }).start();
    }

    // ---- 通用行构建 ----

    private void addMoreRipple(View v) {
        android.util.TypedValue tv = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true);
        if (tv.resourceId != 0) v.setBackgroundResource(tv.resourceId);
    }

    private ImageView moreChevronIcon() {
        ImageView c = new ImageView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(18), dp(18));
        c.setLayoutParams(lp);
        c.setImageResource(R.drawable.ic_chevron);
        c.setColorFilter(Color.rgb(152, 162, 179));
        return c;
    }

    /** 右侧「状态摘要 + ›」视图；state 为空只显示 ›。 */
    private View moreChevView(String state, boolean accent) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        if (state != null && !state.isEmpty()) {
            TextView st = new TextView(this);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(6);
            st.setLayoutParams(lp);
            st.setText(state);
            st.setTextSize(13);
            st.setSingleLine(true);
            st.setMaxWidth(dp(130));
            st.setEllipsize(TextUtils.TruncateAt.END);
            st.setTextColor(getColor(accent ? R.color.player_accent : R.color.muted));
            box.addView(st);
        }
        box.addView(moreChevronIcon());
        return box;
    }

    /** 一级纯目录行（左图标 + 名称 + 右侧摘要/箭头）。 */
    private void addMoreDirRow(LinearLayout parent, int iconRes, String title, String state,
                               boolean accent, boolean divider, Runnable action) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(54));
        row.setPadding(dp(8), 0, dp(10), 0);
        addMoreRipple(row);
        row.setOnClickListener(v -> action.run());

        ImageView iv = new ImageView(this);
        iv.setLayoutParams(new LinearLayout.LayoutParams(dp(22), dp(22)));
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setImageResource(iconRes);
        iv.setColorFilter(getColor(R.color.text));
        row.addView(iv);

        TextView tv = new TextView(this);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = dp(14);
        tv.setLayoutParams(tlp);
        tv.setText(title);
        tv.setTextSize(15);
        tv.setTextColor(getColor(R.color.text));
        row.addView(tv);
        row.addView(moreChevView(state, accent));
        parent.addView(row);

        if (divider) {
            View line = new View(this);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
            llp.leftMargin = dp(4);
            llp.rightMargin = dp(4);
            line.setLayoutParams(llp);
            line.setBackgroundColor(getColor(R.color.outline));
            parent.addView(line);
        }
    }

    /** 二级带副标题行（返回 row 便于自行绑开关或点击跳转）。 */
    private LinearLayout addMoreSubRow(LinearLayout parent, String title, String sub,
                                      View rightView, boolean divider) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(13), dp(12), dp(13));
        addMoreRipple(row);

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextSize(15);
        tv.setTextColor(getColor(R.color.text));
        mid.addView(tv);
        if (sub != null && !sub.isEmpty()) {
            TextView st = new TextView(this);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(4);
            st.setLayoutParams(slp);
            st.setText(sub);
            st.setTextSize(12);
            st.setTextColor(getColor(R.color.muted));
            mid.addView(st);
        }
        row.addView(mid, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (rightView != null) {
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.leftMargin = dp(12);
            row.addView(rightView, rlp);
        }
        parent.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (divider) {
            View line = new View(this);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
            llp.leftMargin = dp(8);
            llp.rightMargin = dp(8);
            line.setLayoutParams(llp);
            line.setBackgroundColor(getColor(R.color.outline));
            parent.addView(line);
        }
        return row;
    }

    private LinearLayout newMoreColumn() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), dp(6), dp(14), dp(14));
        return root;
    }

    // ---- 各级页面 builder（每次 build 都读最新状态，pop 回来时摘要/勾选自然最新） ----

    private MorePage buildMoreRootPage() {
        LinearLayout root = newMoreColumn();
        boolean aiOn = aiRunning || !aiCues.isEmpty();
        String subSum = aiRunning ? "AI 生成中" : (!aiCues.isEmpty() ? "AI 字幕" : (!extCues.isEmpty() ? "外挂字幕" : "默认"));
        addMoreDirRow(root, R.drawable.ic_subtitle, "字幕", subSum, aiOn, true,
                () -> moreNavigate(this::buildMoreSubtitlePage));
        String soundSum = buildMoreSoundSummary();
        addMoreDirRow(root, R.drawable.ic_volume, "声音", soundSum, !"默认".equals(soundSum), true,
                () -> moreNavigate(this::buildMoreSoundPage));
        boolean autoNext = settings.isAutoNextEnabled();
        addMoreDirRow(root, R.drawable.ic_play, "播放", autoNext ? "自动连播开" : "默认", autoNext, true,
                () -> moreNavigate(this::buildMorePlayPage));
        addMoreDirRow(root, R.drawable.ic_bug, "诊断", "", false, false,
                () -> moreNavigate(this::buildMoreDiagPage));
        return new MorePage("更多", root);
    }

    private String buildMoreSoundSummary() {
        List<String> parts = new ArrayList<>();
        if (settings.isNormalizeOn()) parts.add("音量统一");
        if (settings.isVocalRepairOn()) parts.add("修音");
        if (settings.isMonoOn()) parts.add("单声道");
        else if (settings.getChannelBalance() != 0) parts.add(ChannelBalanceProcessor.balanceLabel(settings.getChannelBalance()));
        if (!"off".equals(settings.getEqPreset())) parts.add(EqualizerProcessor.labelOf(settings.getEqPreset()));
        StringBuilder sb = new StringBuilder();
        for (String p : parts) { if (sb.length() > 0) sb.append(" · "); sb.append(p); }
        return sb.length() > 0 ? sb.toString() : "默认";
    }

    private MorePage buildMoreSubtitlePage() {
        LinearLayout root = newMoreColumn();
        String aiState = aiRunning ? "生成中" : (!aiCues.isEmpty() ? "已就绪 " + aiCues.size() + " 条" : "未开启");
        LinearLayout r1 = addMoreSubRow(root, "AI 字幕", "夸克云端实时转写语音为字幕",
                moreChevView(aiState, aiRunning || !aiCues.isEmpty()), true);
        r1.setOnClickListener(x -> moreNavigate(this::buildMoreAiPage));

        String extState = extCues.isEmpty() ? "未加载" : "已加载 " + extCues.size() + " 条";
        LinearLayout r2 = addMoreSubRow(root, "外挂字幕", "自动匹配同目录同名 .srt / .vtt",
                moreChevView(extState, !extCues.isEmpty()), true);
        r2.setOnClickListener(x -> moreNavigate(this::buildMoreExternalSubPage));

        LinearLayout r3 = addMoreSubRow(root, "字幕样式", "字号、位置、原文/译文、背景不透明度",
                moreChevView(null, false), false);
        r3.setOnClickListener(x -> moreNavigate(this::buildMoreSubStylePage));
        return new MorePage("字幕", root);
    }

    private MorePage buildMoreAiPage() {
        ViewGroup v = (ViewGroup) LayoutInflater.from(this).inflate(R.layout.dialog_ai_subtitle, null);
        if (v.getChildCount() > 0) v.removeViewAt(0); // 去掉子布局自带头部，用统一导航头
        v.setPadding(v.getPaddingLeft(), dp(4), v.getPaddingRight(), v.getPaddingBottom());
        bindAiDialogContent(v, () -> { if (moreSheet != null) moreSheet.dismiss(); });
        return new MorePage("AI 字幕", v);
    }

    private MorePage buildMoreExternalSubPage() {
        LinearLayout root = newMoreColumn();
        root.setPadding(dp(14), dp(4), dp(14), dp(14));
        root.addView(buildExternalSubBody(() -> { if (moreSheet != null) moreSheet.dismiss(); }));
        return new MorePage("外挂字幕", root);
    }

    private MorePage buildMoreSubStylePage() {
        ViewGroup v = (ViewGroup) LayoutInflater.from(this).inflate(R.layout.sheet_sub_style, null);
        if (v.getChildCount() > 0) v.removeViewAt(0); // 去掉子布局自带头部
        bindSubtitleStyleContent(v);
        return new MorePage("字幕样式", v);
    }

    private MorePage buildMoreSoundPage() {
        LinearLayout root = newMoreColumn();
        boolean normOn = normalizer != null && normalizer.isEnabled();
        String normSub = normOn
                ? String.format(Locale.US, "自动拉平说话音量（当前 %+.0f dB）", normalizer.getGainDb())
                : "自动拉平说话音量（已关闭）";
        MaterialSwitch swNorm = new MaterialSwitch(this);
        swNorm.setChecked(normOn);
        LinearLayout rNorm = addMoreSubRow(root, "音量统一", normSub, swNorm, true);
        swNorm.setOnCheckedChangeListener((b, on) -> {
            if (normalizer == null) return;
            normalizer.setEnabled(on);
            settings.setNormalizeOn(on);
            log("音量统一：" + (on ? "开" : "关"));
        });
        rNorm.setOnClickListener(x -> {
            if (normalizer == null) { toast("播放器尚未就绪，请稍后再试"); return; }
            swNorm.toggle();
        });

        String vs = settings.isVocalRepairOn() ? "修音开" : "关";
        if (settings.isMonoOn()) vs = settings.isVocalRepairOn() ? "修音 · 单声道" : "单声道";
        else if (settings.getChannelBalance() != 0) vs = (settings.isVocalRepairOn() ? "修音 · " : "") + ChannelBalanceProcessor.balanceLabel(settings.getChannelBalance());
        boolean vOn = settings.isVocalRepairOn() || settings.isMonoOn() || settings.getChannelBalance() != 0;
        LinearLayout rVocal = addMoreSubRow(root, "网课修音 / 声道", "去低频闷轰、单声道合并、左右平衡",
                moreChevView(vs, vOn), true);
        rVocal.setOnClickListener(x -> moreNavigate(this::buildMoreVocalPage));

        boolean eqOn = !"off".equals(settings.getEqPreset());
        LinearLayout rEq = addMoreSubRow(root, "音效", "均衡器预设，调整声音风格",
                moreChevView(EqualizerProcessor.labelOf(settings.getEqPreset()), eqOn), false);
        rEq.setOnClickListener(x -> moreNavigate(this::buildMoreEqPage));
        return new MorePage("声音", root);
    }

    private MorePage buildMoreVocalPage() {
        return new MorePage("网课修音与声道", buildVocalView());
    }

    private MorePage buildMoreEqPage() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        TextView hint = new TextView(this);
        hint.setText("点选后立即生效并留在本页，方便连续试听（左上返回「声音」）");
        hint.setTextSize(12);
        hint.setTextColor(getColor(R.color.muted));
        hint.setPadding(dp(16), dp(6), dp(16), dp(8));
        root.addView(hint);

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < EqualizerProcessor.PRESET_IDS.length; i++) {
            final String id = EqualizerProcessor.PRESET_IDS[i];
            boolean selected = id.equals(settings.getEqPreset());
            LinearLayout row = optionRow(EqualizerProcessor.PRESET_LABELS[i],
                    EqualizerProcessor.PRESET_DESCS[i], selected);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(4);
            lp.rightMargin = dp(4);
            lp.bottomMargin = dp(6);
            row.setLayoutParams(lp);
            row.setOnClickListener(x -> {
                applyEqPreset(id);
                moreRefreshCurrent();
            });
            list.addView(row);
        }
        sv.addView(list);
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return new MorePage("音效", root);
    }

    private MorePage buildMorePlayPage() {
        LinearLayout root = newMoreColumn();
        MaterialSwitch sw = new MaterialSwitch(this);
        sw.setChecked(settings.isAutoNextEnabled());
        LinearLayout row = addMoreSubRow(root, "自动连播", "当前集播完后自动播放下一集", sw, false);
        sw.setOnCheckedChangeListener((b, on) -> {
            settings.setAutoNextEnabled(on);
            log("自动连播：" + (on ? "开" : "关"));
        });
        row.setOnClickListener(x -> sw.toggle());
        return new MorePage("播放", root);
    }

    private MorePage buildMoreDiagPage() {
        LinearLayout root = newMoreColumn();
        LinearLayout row = addMoreSubRow(root, "诊断日志", "查看取链、解码、音频链路与最近运行日志",
                moreChevView(null, false), false);
        row.setOnClickListener(x -> moreNavigate(this::buildMoreDiagLogPage));
        return new MorePage("诊断", root);
    }

    private void applyEqPreset(String id) {
        settings.setEqPreset(id);
        if (equalizer != null) equalizer.setPreset(id);
        String label = EqualizerProcessor.labelOf(id);
        toast("音效：" + label);
        log("切换音效：" + label + "（" + id + "，" + EqualizerProcessor.describe(id) + "）");
        showControlsTemporarily();
    }

    // ---------------------------------------------------------------- 网课修音与声道

    /** 同步平衡值：持久化与处理器只在此写，非零平衡自动关单声道（交给 swMono 监听器写 mono 状态）。 */
    private void applyBalanceValue(int bal, SeekBar sb, MaterialSwitch swMono, TextView tv) {
        bal = Math.max(-100, Math.min(100, bal));
        tv.setText(ChannelBalanceProcessor.balanceLabel(bal));
        if (sb.getProgress() != bal + 100) sb.setProgress(bal + 100); // 程序设置 fromUser=false，不会重入
        if (bal != 0 && swMono.isChecked()) swMono.setChecked(false);
        settings.setChannelBalance(bal);
        if (channelBalance != null) channelBalance.setBalance(bal);
    }

    /** 网课修音与声道内容视图（不含标题栏，供更多菜单三级页原地嵌入）。 */
    private View buildVocalView() {
        ViewGroup v = (ViewGroup) LayoutInflater.from(this).inflate(R.layout.sheet_vocal, null);
        if (v.getChildCount() > 0) v.removeViewAt(0); // 去掉自带标题栏，用宿主统一导航头
        final MaterialSwitch swRepair = v.findViewById(R.id.sw_vocal_repair);
        final MaterialSwitch swMono = v.findViewById(R.id.sw_mono);
        final SeekBar sbBalance = v.findViewById(R.id.sb_balance);
        final TextView tvBalance = v.findViewById(R.id.tv_balance_value);
        View btnReset = v.findViewById(R.id.btn_balance_reset);

        swRepair.setChecked(settings.isVocalRepairOn());
        swMono.setChecked(settings.isMonoOn());
        sbBalance.setProgress(settings.getChannelBalance() + 100);
        tvBalance.setText(ChannelBalanceProcessor.balanceLabel(settings.getChannelBalance()));

        bindSwitchRow(swRepair);
        bindSwitchRow(swMono);

        swRepair.setOnCheckedChangeListener((b, on) -> {
            settings.setVocalRepairOn(on);
            if (vocalRepair != null) vocalRepair.setEnabled(on);
            log("网课修音：" + (on ? "开" : "关"));
        });

        swMono.setOnCheckedChangeListener((b, on) -> {
            settings.setMonoOn(on);
            if (channelBalance != null) channelBalance.setMono(on);
            if (on) applyBalanceValue(0, sbBalance, swMono, tvBalance);
            log("单声道合并：" + (on ? "开" : "关"));
        });

        sbBalance.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                applyBalanceValue(progress - 100, sbBalance, swMono, tvBalance);
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) { }
            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                log("声道平衡：" + ChannelBalanceProcessor.balanceLabel(settings.getChannelBalance())
                        + "，单声道=" + settings.isMonoOn());
            }
        });

        btnReset.setOnClickListener(x -> {
            swMono.setChecked(false);
            applyBalanceValue(0, sbBalance, swMono, tvBalance);
            settings.setMonoOn(false);
            if (channelBalance != null) channelBalance.setMono(false);
            toast("已恢复居中，并关闭单声道合并");
            log("声道恢复居中并关闭单声道");
        });
        return v;
    }

    // ---------------------------------------------------------------- 音轨切换（MKV 多音轨）

    /** 底部工具栏「音轨」仅当识别到 2 条及以上音轨时显示，单音轨/未识别时 gone 不占位。 */
    private void updateAudioTrackTool() {
        TextView btn = findViewById(R.id.tool_audio_track);
        if (btn == null) return;
        int total = Integer.parseInt(audioTrackSummary()[0]);
        int vis = total > 1 ? View.VISIBLE : View.GONE;
        if (btn.getVisibility() != vis) btn.setVisibility(vis);
    }

    /** 当前已识别音频轨汇总：{总数, 当前选中序号(1 起), 当前名称}。 */
    private String[] audioTrackSummary() {
        if (player == null) return new String[]{"0", "0", ""};
        int total = 0, curIndex = 0;
        String curName = "";
        try {
            Tracks tracks = player.getCurrentTracks();
            for (Tracks.Group g : tracks.getGroups()) {
                if (g.getType() != C.TRACK_TYPE_AUDIO) continue;
                for (int i = 0; i < g.length; i++) {
                    total++;
                    if (g.isTrackSelected(i)) {
                        curIndex = total;
                        curName = audioTrackName(g.getTrackFormat(i), total);
                    }
                }
            }
        } catch (Exception ignored) { }
        return new String[]{String.valueOf(total), String.valueOf(curIndex), curName};
    }

    /** 音轨面板：列出当前识别到的音频轨（语言 / 编码 / 声道），点选立即切换。 */
    private void showAudioTrackSheet() {
        View v = LayoutInflater.from(this).inflate(R.layout.sheet_option_list, null);
        final SideSheet dlg = newSideSheet(v);
        TextView title = v.findViewById(R.id.side_title);
        TextView hint = v.findViewById(R.id.tv_option_hint);
        LinearLayout list = v.findViewById(R.id.option_list);
        title.setText("音轨");
        if (player == null) {
            hint.setText("播放器还没就绪，请稍后再试");
            dlg.show();
            return;
        }
        List<Tracks.Group> audioGroups = new ArrayList<>();
        int total = 0;
        try {
            Tracks tracks = player.getCurrentTracks();
            for (Tracks.Group g : tracks.getGroups()) {
                if (g.getType() != C.TRACK_TYPE_AUDIO) continue;
                audioGroups.add(g);
                total += g.length;
            }
        } catch (Exception ignored) { }
        if (total == 0) {
            hint.setText("还没识别到音轨，等视频开始播放后再打开这里");
            dlg.show();
            return;
        }
        hint.setText(total > 1
                ? "共识别到 " + total + " 条音轨，点选立即切换（语言 / 编码 / 声道）"
                : "该视频只有 1 条音轨");
        int n = 0;
        for (final Tracks.Group g : audioGroups) {
            for (int i = 0; i < g.length; i++) {
                n++;
                final int trackIndex = i;
                final int number = n;
                final Format f = g.getTrackFormat(i);
                boolean selected = g.isTrackSelected(i);
                boolean isDefault = (f.selectionFlags & C.SELECTION_FLAG_DEFAULT) != 0;
                String main = "音轨 " + number + " · " + audioTrackName(f, number);
                if (isDefault) main += "（默认）";
                LinearLayout row = optionRow(main, audioTrackDetail(f), selected);
                row.setOnClickListener(x -> {
                    dlg.dismiss();
                    selectAudioTrack(g, trackIndex, number, f);
                });
                list.addView(row);
            }
        }
        dlg.show();
    }

    /** 切换音频轨：对当前音频组设置 override（同视频重取链/切清晰度后仍保持所选音轨）。 */
    private void selectAudioTrack(Tracks.Group group, int trackIndex, int number, Format f) {
        if (player == null || group == null) return;
        try {
            TrackSelectionParameters params = player.getTrackSelectionParameters().buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                    .setOverrideForType(new TrackSelectionOverride(group.getMediaTrackGroup(), trackIndex))
                    .build();
            player.setTrackSelectionParameters(params);
            preferredAudioNumber = number;
            if (playbackService != null) playbackService.setPreferredAudioNumber(number);
            String label = audioTrackName(f, number);
            toast("\u5DF2\u5207\u6362\u97F3\u8F68\uFF1A" + label);
            log("\u5207\u6362\u97F3\u8F68\uFF1A" + number + " " + label + " " + audioTrackDetail(f));
            showControlsTemporarily();
        } catch (Exception e) {
            toast("\u5207\u6362\u97F3\u8F68\u5931\u8D25\uFF1A" + e.getMessage());
            log("\u5207\u6362\u97F3\u8F68\u5931\u8D25\uFF1A" + e);
        }
    }

    private void applyPreferredAudioTrack() {
        if (player == null || preferredAudioNumber <= 0 || isFinishing() || isDestroyed()) return;
        try {
            Tracks tracks = player.getCurrentTracks();
            int total = 0, selectedNumber = 0;
            Tracks.Group targetGroup = null;
            int targetIndex = 0;
            for (Tracks.Group g : tracks.getGroups()) {
                if (g.getType() != C.TRACK_TYPE_AUDIO) continue;
                for (int i = 0; i < g.length; i++) {
                    total++;
                    if (g.isTrackSelected(i)) selectedNumber = total;
                    if (total == preferredAudioNumber) {
                        targetGroup = g;
                        targetIndex = i;
                    }
                }
            }
            if (targetGroup != null && selectedNumber != preferredAudioNumber) {
                TrackSelectionParameters params = player.getTrackSelectionParameters().buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                        .setOverrideForType(new TrackSelectionOverride(targetGroup.getMediaTrackGroup(), targetIndex))
                        .build();
                player.setTrackSelectionParameters(params);
                log("\u8DE8\u6E90\u4FDD\u6301\u97F3\u8F68\uFF1A\u5DF2\u5BF9\u9F50\u5230\u7B2C " + preferredAudioNumber + " \u6761");
            }
        } catch (Exception e) {
            log("\u4FDD\u6301\u97F3\u8F68\u9009\u62E9\u5F02\u5E38\uFF1A" + e.getMessage());
        }
    }

    /** 音轨显示名：优先 MKV 里的 label（如"国语"），没有就用语言码翻中文名。 */
    private static String audioTrackName(Format f, int number) {
        if (f == null) return "未标注语言";
        String label = f.label == null ? "" : f.label.trim();
        String lang = languageLabel(f.language);
        if (!label.isEmpty()) {
            if (!lang.isEmpty() && !label.contains(lang) && !lang.contains(label)) return lang + " · " + label;
            return label;
        }
        return lang.isEmpty() ? "未标注语言" : lang;
    }

    private static String audioTrackDetail(Format f) {
        if (f == null) return "";
        StringBuilder sb = new StringBuilder();
        String codec = f.codecs != null && !f.codecs.isEmpty() ? f.codecs : f.sampleMimeType;
        if (codec != null && !codec.isEmpty()) {
            int slash = codec.indexOf('/');
            if (slash >= 0) codec = codec.substring(slash + 1);
            sb.append(codec.toUpperCase(Locale.ROOT));
        }
        if (f.channelCount > 0) {
            if (sb.length() > 0) sb.append(" · ");
            if (f.channelCount == 1) sb.append("单声道");
            else if (f.channelCount == 2) sb.append("立体声");
            else sb.append(f.channelCount).append(" 声道");
        }
        if (f.sampleRate > 0) {
            if (sb.length() > 0) sb.append(" · ");
            if (f.sampleRate % 1000 == 0) sb.append(f.sampleRate / 1000).append("kHz");
            else sb.append(String.format(Locale.US, "%.1f", f.sampleRate / 1000f)).append("kHz");
        }
        return sb.toString();
    }

    /** 音轨语言码（ISO 639-1/639-2 以及 MKV 常见写法）转中文名；不认识的保留大写原码。 */
    private static String languageLabel(String code) {
        if (code == null) return "";
        String c = code.trim().toLowerCase(Locale.ROOT);
        if (c.isEmpty() || "und".equals(c) || "unknown".equals(c)) return "";
        switch (c) {
            case "zh": case "chi": case "zho": case "cmn": case "yue":
            case "zh-cn": case "zh-tw": case "zh-hans": case "zh-hant": case "zho-cn": case "zho-tw":
                return "中文";
            case "en": case "eng": return "英语";
            case "ja": case "jpn": return "日语";
            case "ko": case "kor": return "韩语";
            case "fr": case "fra": case "fre": return "法语";
            case "de": case "deu": case "ger": return "德语";
            case "es": case "spa": return "西班牙语";
            case "ru": case "rus": return "俄语";
            case "th": case "tha": return "泰语";
            case "pt": case "por": return "葡萄牙语";
            case "it": case "ita": return "意大利语";
            case "ar": case "ara": return "阿拉伯语";
            case "vi": case "vie": return "越南语";
            case "id": case "ind": return "印尼语";
            default: return code.trim().toUpperCase(Locale.ROOT);
        }
    }

    /** 选项列表通用行：主标题 + 副说明 + 选中勾（音效 / 音轨面板复用）。 */
    private LinearLayout optionRow(String title, String sub, boolean selected) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(12), dp(12), dp(12));
        row.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        if (selected) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(getColor(R.color.secondary_container));
            bg.setCornerRadius(dp(10));
            row.setBackground(bg);
        } else {
            android.util.TypedValue tv = new android.util.TypedValue();
            getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true);
            if (tv.resourceId != 0) row.setBackgroundResource(tv.resourceId);
        }
        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        mid.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView name = new TextView(this);
        name.setText(title);
        name.setTextSize(15);
        name.setTextColor(selected ? getColor(R.color.primary) : getColor(R.color.text));
        name.setTypeface(null, selected ? Typeface.BOLD : Typeface.NORMAL);
        mid.addView(name);
        if (sub != null && !sub.isEmpty()) {
            TextView st = new TextView(this);
            st.setText(sub);
            st.setTextSize(12);
            st.setTextColor(getColor(R.color.muted));
            mid.addView(st);
        }
        row.addView(mid);
        ImageView check = new ImageView(this);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(18), dp(18));
        clp.leftMargin = dp(8);
        check.setLayoutParams(clp);
        check.setImageResource(R.drawable.ic_check);
        check.setColorFilter(getColor(R.color.primary));
        check.setVisibility(selected ? View.VISIBLE : View.INVISIBLE);
        row.addView(check);
        return row;
    }

    /** 底部「清晰度」按钮文字：显示当前档位。 */
    private void updateQualityUi() {
        if (tvToolQuality == null) return;
        tvToolQuality.setText(com.quarkplay.app.net.PlaySource.label(quality));
    }

    /**
     * 清晰度面板：自动 + 当前可用的转码档位（按画质高→低）。
     * 点选后立即换源续播并持久化；选「自动」时恢复自动降档逻辑。
     */
    private void showQualitySheet() {
        View v = LayoutInflater.from(this).inflate(R.layout.sheet_quality, null);
        final SideSheet dlg = newSideSheet(v);
        final LinearLayout list = v.findViewById(R.id.quality_list);
        TextView hint = v.findViewById(R.id.tv_quality_hint);
        hint.setText("自动：先播原画，卡顿自动降到最低可用档\n手动选定后不再自动降档");
        populateQualityRows(list, dlg);

        dlg.show();
        // 未取过清单时后台拉一次，拉完后原地刷新面板可选档位（不销毁重开，避免双窗口叠加与已销毁页面 BadToken 崩溃）
        if (catalog == null && !catalogLoading) {
            catalogLoading = true;
            client.getPlayCatalog(fid, new QuarkClient.Cb<com.quarkplay.app.net.PlaySource.Catalog>() {
                @Override public void onOk(com.quarkplay.app.net.PlaySource.Catalog cat) {
                    catalogLoading = false;
                    catalog = cat;
                    if (isFinishing() || isDestroyed()) return;
                    if (dlg.isShowing() && !dlg.isDismissing()) {
                        list.removeAllViews();
                        populateQualityRows(list, dlg);
                    }
                }
                @Override public void onErr(String message) {
                    catalogLoading = false;
                    if (isFinishing() || isDestroyed()) return;
                    log("获取清晰度列表失败：" + message);
                }
            });
        }
    }

    private void populateQualityRows(LinearLayout list, SideSheet dlg) {
        list.addView(qualityRow(dlg, "auto", "自动（原画）", null));
        if (catalog != null && !catalog.isEmpty()) {
            for (String res : com.quarkplay.app.net.PlaySource.sortedAvailable(catalog)) {
                list.addView(qualityRow(dlg, res, com.quarkplay.app.net.PlaySource.label(res),
                        catalog.pick(res) != null && catalog.pick(res).hls ? "HLS" : "MP4"));
            }
        } else {
            // 未取过清单：先展示常见档位，点击时再拉取
            for (String res : new String[]{"4k", "2k", "super", "high", "normal", "low"}) {
                list.addView(qualityRow(dlg, res, com.quarkplay.app.net.PlaySource.label(res), "点击获取"));
            }
        }
    }

    private View qualityRow(SideSheet dlg, String res, String label, String suffix) {
        boolean selected = res.equals(quality);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(14), dp(12), dp(14));
        // 选中行用主色淡底圆角；未选中保留水波纹
        if (selected) {
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(getColor(R.color.secondary_container));
            bg.setCornerRadius(dp(10));
            row.setBackground(bg);
        } else {
            android.util.TypedValue tv = new android.util.TypedValue();
            getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true);
            if (tv.resourceId != 0) row.setBackgroundResource(tv.resourceId);
        }
        row.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView name = new TextView(this);
        name.setText(label);
        name.setTextColor(selected ? getColor(R.color.primary) : getColor(R.color.text));
        name.setTextSize(15);
        name.setTypeface(null, selected ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        name.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(name);

        if (suffix != null && !suffix.isEmpty()) {
            TextView s = new TextView(this);
            s.setText(suffix);
            s.setTextColor(getColor(R.color.muted));
            s.setTextSize(12);
            row.addView(s);
        }

        ImageView check = new ImageView(this);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(20), dp(20));
        clp.leftMargin = dp(10);
        check.setLayoutParams(clp);
        check.setImageResource(R.drawable.ic_check);
        check.setVisibility(selected ? View.VISIBLE : View.INVISIBLE);
        check.setColorFilter(getColor(R.color.primary));
        row.addView(check);

        row.setOnClickListener(x -> {
            dlg.dismiss();
            selectQuality(res);
        });
        return row;
    }

    /** 切换清晰度档位（面板点选 / 持久化 / 立即换源续播）。 */
    private void selectQuality(String res) {
        if (res == null || res.isEmpty()) res = "auto";
        if (res.equals(quality) && !(quality.equals("auto") && usingTranscode)) {
            toast("\u5F53\u524D\u5DF2\u662F " + com.quarkplay.app.net.PlaySource.label(res));
            return;
        }
        waitingForNetwork = false;
        quality = res;
        settings.setQuality(res);
        updateQualityUi();
        log("\u7528\u6237\u5207\u6362\u6E05\u6670\u5EA6\uFF1A" + res);
        showControlsTemporarily();
        long resumeAt = player == null ? 0 : Math.max(0, player.getCurrentPosition());
        if ("auto".equals(res)) {
            retriedTranscode = false;
            usingTranscode = false;
            transcodeHls = false;
            tvStatus.setText("\u6B63\u5728\u83B7\u53D6\u64AD\u653E\u5730\u5740\u2026");
            autoRelinking = false;
            transcodeTrying = false;
            final int gen = ++playReqGen;
            final long seekSeqAtStart = userSeekSeq;
            final String reqFid = fid;
            client.getDownloadUrl(fid, new QuarkClient.Cb<QuarkClient.Link>() {
                @Override public void onOk(QuarkClient.Link link) {
                    if (gen != playReqGen || isFinishing() || isDestroyed() || !reqFid.equals(fid)) return;
                    playUrl = link.url;
                    long at = resolveRecoveryPos(resumeAt, seekSeqAtStart);
                    startWithUrl(playUrl, at, false, player == null || player.getPlayWhenReady());
                }
                @Override public void onErr(String message) {
                    if (gen != playReqGen || isFinishing() || isDestroyed() || !reqFid.equals(fid)) return;
                    autoRelinking = false;
                    transcodeTrying = false;
                    tvStatus.setText(message);
                    toast("\u5207\u6362\u6E05\u6670\u5EA6\u5931\u8D25\uFF1A" + message);
                }
            });
        } else {
            loadCatalogAndPlay(res, resumeAt, player == null || player.getPlayWhenReady());
        }
    }

    /** 倍速面板：点选档位立即生效并持久化。 */
    private void showSpeedSheet() {
        View v = LayoutInflater.from(this).inflate(R.layout.sheet_speed, null);
        final SideSheet dlg = newSideSheet(v);
        LinearLayout list = v.findViewById(R.id.speed_list);
        TextView hint = v.findViewById(R.id.tv_speed_hint);
        hint.setText("当前倍速 " + trimSpeed(currentSpeed()) + "x，点选档位立即生效");

        // 按从低到高排列，1.0x 单独突出
        for (float sp : SPEEDS) {
            boolean selected = Math.abs(sp - currentSpeed()) < 0.01f;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(13), dp(12), dp(13));
            row.setLayoutParams(new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            if (selected) {
                android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
                bg.setColor(getColor(R.color.secondary_container));
                bg.setCornerRadius(dp(10));
                row.setBackground(bg);
            } else {
                android.util.TypedValue tv = new android.util.TypedValue();
                getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true);
                if (tv.resourceId != 0) row.setBackgroundResource(tv.resourceId);
            }

            TextView name = new TextView(this);
            name.setText(trimSpeed(sp) + "x");
            name.setTextSize(15);
            name.setTextColor(selected ? getColor(R.color.primary) : getColor(R.color.text));
            name.setTypeface(null, selected ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
            name.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(name);

            if (Math.abs(sp - 1.0f) < 0.01f) {
                TextView tag = new TextView(this);
                tag.setText("标准");
                tag.setTextColor(getColor(R.color.muted));
                tag.setTextSize(12);
                row.addView(tag);
            }

            ImageView check = new ImageView(this);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(20), dp(20));
            clp.leftMargin = dp(10);
            check.setLayoutParams(clp);
            check.setImageResource(R.drawable.ic_check);
            check.setVisibility(selected ? View.VISIBLE : View.INVISIBLE);
            check.setColorFilter(getColor(R.color.primary));
            row.addView(check);

            final float fsp = sp;
            row.setOnClickListener(x -> {
                dlg.dismiss();
                applySpeed(fsp);
            });
            list.addView(row);
        }
        dlg.show();
    }

    private float currentSpeed() {
        if (player != null) {
            float s = player.getPlaybackParameters().speed;
            if (s > 0f) return s;
        }
        return SPEEDS[Math.max(0, Math.min(SPEEDS.length - 1, speedIndex))];
    }

    /** 设置倍速（同步倍速索引 + 持久化 + 文字显示）。 */
    private void applySpeed(float sp) {
        if (sp <= 0f) return;
        for (int i = 0; i < SPEEDS.length; i++) {
            if (Math.abs(SPEEDS[i] - sp) < 0.01f) { speedIndex = i; break; }
        }
        if (player != null) player.setPlaybackSpeed(sp);
        settings.setSpeed(sp);
        tvToolSpeed.setText(trimSpeed(sp) + "x");
        showControlsTemporarily();
        log("切换倍速：" + trimSpeed(sp) + "x");
    }

    private void showSubtitleStyleSheet() {
        View v = LayoutInflater.from(this).inflate(R.layout.sheet_sub_style, null);
        final SideSheet dlg = newSideSheet(v);
        bindSubtitleStyleContent(v);
        dlg.show();
    }

    private void bindSubtitleStyleContent(View v) {
        MaterialButtonToggleGroup sizeGroup = v.findViewById(R.id.sheet_toggle_size);
        MaterialButtonToggleGroup posGroup = v.findViewById(R.id.sheet_toggle_pos);
        MaterialSwitch swOrig = v.findViewById(R.id.sheet_show_orig);
        MaterialSwitch swTrans = v.findViewById(R.id.sheet_show_trans);
        final SeekBar sbAlpha = v.findViewById(R.id.sheet_bg_alpha);
        final TextView tvAlpha = v.findViewById(R.id.sheet_bg_alpha_value);

        int[] sizeIds = {R.id.sheet_size_0, R.id.sheet_size_1, R.id.sheet_size_2, R.id.sheet_size_3};
        int[] posIds = {R.id.sheet_pos_0, R.id.sheet_pos_1, R.id.sheet_pos_2};
        sizeGroup.check(sizeIds[SubtitleStyle.clampSize(settings.getSubtitleSizeLevel())]);
        posGroup.check(posIds[SubtitleStyle.clampPos(settings.getSubtitlePositionLevel())]);

        sizeGroup.addOnButtonCheckedListener((g, checkedId, isChecked) -> {
            if (!isChecked) return;
            for (int i = 0; i < sizeIds.length; i++) {
                if (sizeIds[i] == checkedId) settings.setSubtitleSizeLevel(i);
            }
            applySubtitleStyle(true);
        });
        posGroup.addOnButtonCheckedListener((g, checkedId, isChecked) -> {
            if (!isChecked) return;
            for (int i = 0; i < posIds.length; i++) {
                if (posIds[i] == checkedId) settings.setSubtitlePositionLevel(i);
            }
            applySubtitleStyle(true);
        });

        swOrig.setChecked(settings.isShowSubtitleOriginal());
        swOrig.setOnCheckedChangeListener((b, on) -> {
            settings.setShowSubtitleOriginal(on);
            applySubtitleStyle(true);
        });
        swTrans.setChecked(settings.isShowSubtitleTranslation());
        swTrans.setOnCheckedChangeListener((b, on) -> {
            settings.setShowSubtitleTranslation(on);
            applySubtitleStyle(true);
        });
        bindSwitchRow(swOrig);
        bindSwitchRow(swTrans);

        sbAlpha.setProgress(settings.getSubtitleBgAlpha());
        tvAlpha.setText(settings.getSubtitleBgAlpha() + "%");
        sbAlpha.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                tvAlpha.setText(progress + "%");
                settings.setSubtitleBgAlpha(progress);
                applySubtitleStyle(true);
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) { }
            @Override public void onStopTrackingTouch(SeekBar seekBar) { }
        });
    }

    private void bindSwitchRow(final MaterialSwitch sw) {
        if (sw.getParent() instanceof View) {
            View row = (View) sw.getParent();
            row.setClickable(true);
            row.setOnClickListener(v -> sw.toggle());
        }
    }

    private MorePage buildMoreDiagLogPage() {
        LinearLayout root = newMoreColumn();
        root.setPadding(dp(14), dp(4), dp(14), dp(14));
        root.addView(buildDiagnosticsBody(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return new MorePage("诊断日志", root);
    }

    private void showDiagnostics() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(8), dp(14), dp(14));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("诊断日志");
        title.setTextColor(getColor(R.color.text));
        title.setTextSize(18);
        title.setTypeface(null, Typeface.BOLD);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(title);
        ImageButton close = new ImageButton(this);
        close.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        close.setBackgroundResource(android.R.color.transparent);
        close.setImageResource(R.drawable.ic_close);
        close.setColorFilter(getColor(R.color.muted));
        close.setContentDescription("关闭");
        close.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        header.addView(close);
        box.addView(header);
        box.addView(buildDiagnosticsBody(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        SideSheet dlg = newSideSheet(box);
        close.setOnClickListener(x -> dlg.dismiss());
        dlg.show();
    }

    /** 诊断日志正文 + 复制按钮（不含标题栏），供独立弹窗和更多三级页共用。 */
    private View buildDiagnosticsBody() {
        final String text = buildDiagnosticsText();
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(11);
        tv.setTextColor(getColor(R.color.text));
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        int pad = dp(10);
        tv.setPadding(pad, pad, pad, pad);
        GradientDrawable dbg = new GradientDrawable();
        dbg.setColor(getColor(R.color.surface2));
        dbg.setCornerRadius(dp(10));
        tv.setBackground(dbg);

        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        sv.setPadding(0, dp(8), 0, dp(8));
        sv.addView(tv);
        body.addView(sv);

        com.google.android.material.button.MaterialButton copy =
                new com.google.android.material.button.MaterialButton(this);
        copy.setText("复制全部");
        copy.setAllCaps(false);
        copy.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        copy.setOnClickListener(x -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("quarkplay-diag", text));
            toast("诊断日志已复制");
        });
        body.addView(copy);
        return body;
    }

    private String buildDiagnosticsText() {
        StringBuilder sb = new StringBuilder();
        sb.append("缓存网络统计: ").append(com.quarkplay.app.player.PlaybackCache.statsSummary()).append('\n');
        sb.append("fid: ").append(fid).append('\n');
        sb.append("url: ").append(playUrl == null ? "-" : playUrl).append('\n');
        if (linkExpiresAtMs > 0) {
            long leftMs = linkExpiresAtMs - System.currentTimeMillis();
            sb.append("链接过期: ")
                    .append(new java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(new java.util.Date(linkExpiresAtMs)))
                    .append(leftMs > 0 ? "（还剩约 " + (leftMs / 60000 + 1) + " 分钟）" : "（已过期）")
                    .append('\n');
        }
        sb.append("清晰度: ").append(com.quarkplay.app.net.PlaySource.label(quality)).append("（")
                .append(quality).append("）").append('\n');
        sb.append("源: ").append(usingTranscode ? (transcodeHls ? "转码流(HLS)" : "转码流(MP4)") : "直链").append('\n');
        sb.append("音效: ").append(EqualizerProcessor.labelOf(settings.getEqPreset()))
                .append("（").append(EqualizerProcessor.describe(settings.getEqPreset())).append("）")
                .append("，音量统一: ").append(!settings.isNormalizeOn() ? "关"
                        : (normalizer != null && normalizer.isActive() ? "开（当前生效）" : "开（多声道>2未生效）")).append('\n');
        sb.append("网课修音: ").append(settings.isVocalRepairOn() ? "开" : "关")
                .append("，声道: ").append(settings.isMonoOn() ? "单声道合并"
                        : ChannelBalanceProcessor.balanceLabel(settings.getChannelBalance())).append('\n');
        String[] audioInfo = audioTrackSummary();
        if (!"0".equals(audioInfo[0])) {
            sb.append("音轨: 共 ").append(audioInfo[0]).append(" 条，当前第 ").append(audioInfo[1]).append(" 条")
                    .append(audioInfo[2].isEmpty() ? "" : "（" + audioInfo[2] + "）").append('\n');
        }
        if (catalog != null) {
            sb.append("可用档位: ").append(com.quarkplay.app.net.PlaySource.sortedAvailable(catalog)).append('\n');
        }
        sb.append("卡顿: 当前连续 ").append(bufferingSinceMs == 0 ? 0 : (System.currentTimeMillis() - bufferingSinceMs))
                .append("ms，次数 ").append(stallCount).append("，累计 ").append(stalledTotalMs).append("ms\n");
        sb.append("AI 任务: ").append(aiClient == null ? "-" : aiClient.taskSummary()).append('\n');
        sb.append("AI 字幕条数: ").append(aiCues.size()).append("，外挂字幕: ").append(extCues.size()).append('\n');
        sb.append("-------- 日志 --------\n");
        synchronized (logs) {
            List<String> copy = new ArrayList<>(logs);
            if (aiClient != null) copy.addAll(aiClient.logsCopy());
            for (String l : copy) sb.append(l).append('\n');
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- 历史记录

    private void saveProgressPeriodically() {
        if (player == null) return;
        long pos = player.getCurrentPosition();
        long dur = player.getDuration();
        if (dur > 0 && dur != C.TIME_UNSET) lastKnownDuration = dur;
        if (pos > 0 && Math.abs(pos - lastSavedPos) >= 4000) {
            lastSavedPos = pos;
            saveHistory(pos, lastKnownDuration);
        }
    }

    private void saveHistory(long pos, long dur) {
        if (fid == null || player == null || !fid.equals(playingSourceFid)) return;
        try {
            history.upsert(partition, fid, name == null ? "" : name, pdirFid, size, thumbUrl, dur, pos);
        } catch (Exception e) {
            log("\u4FDD\u5B58\u5386\u53F2\u5931\u8D25\uFF1A" + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- 生命周期

    private void enterImmersive() {
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN);
        decor.setOnSystemUiVisibilityChangeListener(visibility -> {
            if ((visibility & View.SYSTEM_UI_FLAG_FULLSCREEN) == 0) {
                // 用户滑出系统栏后自动重新隐藏，保持沉浸
                handler.postDelayed(this::enterImmersive, 2500);
            }
        });
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // 从通知栏点回播放页：页面还在，直接沿用当前播放会话
        setIntent(intent);
    }

    @Override protected void onStart() {
        super.onStart();
        inForeground = true;
    }

    @Override protected void onPause() {
        super.onPause();
        // 切后台/息屏不停播：只落库进度，播放与定时关闭都由后台服务继续
        if (player != null) {
            long pos = player.getCurrentPosition();
            long dur = player.getDuration();
            if (dur > 0 && dur != C.TIME_UNSET) lastKnownDuration = dur;
            if (pos > 0) saveHistory(pos, lastKnownDuration);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        // 回到前台强制刷新一次时间/电量
        lastClockMinute = -1;
        lastBatteryCheckElapsed = -1;
        updateTopStatus();
        applySubtitleStyle(true);
    }

    @Override protected void onStop() {
        super.onStop();
        inForeground = false;
        // 息屏/切后台：播放继续（前台媒体服务 + 通知栏控制）；AI 字幕依赖页面叠加层，随页面停止
        if (aiRunning) stopAi();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        aiGen++;
        if (aiClient != null) { try { aiClient.stop(); } catch (Exception ignored) { } aiClient = null; }
        if (player != null) {
            try { saveHistory(player.getCurrentPosition(), lastKnownDuration); } catch (Exception ignored) { }
            player.removeListener(playerListener);
            if (playbackService != null) playbackService.setOnSleepTimerListener(null);
        }
        if (playerView != null) playerView.setPlayer(null);
        if (serviceBound) {
            // 用户返回离开播放页才停播；页面只是被系统回收（非 finishing）时播放继续
            if (playbackService != null && isFinishing()) playbackService.shutdownPlayback();
            try { unbindService(serviceConnection); } catch (Exception ignored) { }
            serviceBound = false;
        }
        playbackService = null;
        player = null;
        // 统一销毁本页所有已创建的 SideSheet（含清晰度/字幕/定时/选集/AI字幕等局部变量抽屉），防非主动重建 WindowLeaked 崩溃
        for (SideSheet s : new java.util.ArrayList<>(trackedSideSheets)) {
            if (s != null) { try { s.dismissImmediately(); } catch (Exception ignored) { } }
        }
        trackedSideSheets.clear();
        moreSheet = null;
        episodesDialog = null;
        episodesList = null;
        episodesHint = null;
        normalizer = null;
        equalizer = null;
        vocalRepair = null;
        channelBalance = null;
        playReqGen++;
        cancelPendingSeek();
        handler.removeCallbacks(centerIconFadeRunnable);
        if (btnCenterPlay != null) btnCenterPlay.animate().cancel();
        if (connectivityManager != null && networkCallback != null) {
            try { connectivityManager.unregisterNetworkCallback(networkCallback); } catch (Exception ignored) { }
            networkCallback = null;
        }
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 工具

    private void log(String line) {
        String stamped = "[" + new java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(new java.util.Date()) + "] " + line;
        synchronized (logs) {
            logs.addLast(stamped);
            while (logs.size() > 400) logs.removeFirst();
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static String trimSpeed(float f) {
        if (Math.abs(f - Math.round(f)) < 0.001f) return String.format(Locale.US, "%.1f", f);
        return String.format(Locale.US, "%.2f", f).replaceAll("0$", "");
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i);
    }
}
