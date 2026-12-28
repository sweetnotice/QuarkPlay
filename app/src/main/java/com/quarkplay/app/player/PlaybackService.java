package com.quarkplay.app.player;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.Player;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.session.DefaultMediaNotificationProvider;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;

import com.quarkplay.app.HistoryStore;
import com.quarkplay.app.R;
import com.quarkplay.app.SettingsStore;
import com.quarkplay.app.ui.PlayerActivity;

/**
 * 后台播放服务：ExoPlayer 与 MediaSession 常驻于此，息屏/切后台时播放不中断，
 * 通知栏/耳机按键通过 MediaSession 控制；播放页本地绑定本服务直接操作同一个播放器实例。
 */
@OptIn(markerClass = UnstableApi.class)
public class PlaybackService extends MediaSessionService {

    /** 播放页本地绑定用的 action（区别于 MediaSessionService 给 MediaController 的绑定）。 */
    public static final String ACTION_BIND_LOCAL = "com.quarkplay.app.action.BIND_PLAYBACK";

    public class LocalBinder extends Binder {
        public PlaybackService getService() { return PlaybackService.this; }
    }

    private final LocalBinder binder = new LocalBinder();
    private LoudnessNormalizer normalizer;
    private EqualizerProcessor equalizer;
    private VocalRepairProcessor vocalRepair;
    private ChannelBalanceProcessor channelBalance;
    private ExoPlayer player;
    private MediaSession session;

    // 当前播放会话信息：通知点击回到播放页、播放页重建后重新接上时复用
    private String fid = "";
    private String name = "";
    private String pdirFid = "";
    private String thumb = "";
    private String partition = HistoryStore.PARTITION_DEFAULT;
    private long size;
    private String currentUrl = "";
    private boolean usingTranscode = false;
    private boolean transcodeHls = false;
    // 链接过期与重取冷却（页面非主动销毁重接后仍需用于临期刷新）
    private long linkFetchedAtMs = 0L;
    private long linkExpiresAtMs = 0L;
    private long lastAutoRelinkMs = 0L;
    // 用户显式选择的音轨序号（1 起，跨清晰度/换源保持；换集时自动清零回落默认）
    private int preferredAudioNumber = 0;

    // 睡眠定时与后台落库归属服务：Activity 非主动销毁/主题切换/后台回收都不影响定时触发和进度写入
    private final SleepTimer sleepTimer = new SleepTimer();
    private final android.os.Handler timerHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private OnSleepTimerListener sleepTimerListener;
    private long lastServiceSavedPos = -1L;
    private long lastKnownDurMs = 0L;
    private String loadedMediaFid = "";

    private final Runnable serviceTickRunnable = new Runnable() {
        @Override public void run() {
            if (sleepTimer.getMode() == SleepTimer.Mode.COUNTDOWN && sleepTimer.remainingMs() <= 0) {
                fireCountdownTimerInternal();
            }
            saveProgressPeriodicInternal();
            timerHandler.postDelayed(this, 1000L);
        }
    };

    private final Player.Listener servicePlayerListener = new Player.Listener() {
        @Override public void onPlaybackStateChanged(int state) {
            if (player == null) return;
            long d = player.getDuration();
            if (d > 0 && d != C.TIME_UNSET) lastKnownDurMs = d;
            if (state == Player.STATE_ENDED) {
                long atEnd = d > 0 && d != C.TIME_UNSET ? d : player.getCurrentPosition();
                saveHistoryDirect(atEnd, atEnd, true);
                // 后台播完时清掉「播完关闭」残留模式，避免下次重播/切集继续拦截自动连播
                if (sleepTimer.getMode() == SleepTimer.Mode.END_OF_VIDEO) sleepTimer.cancel();
            }
        }

        @Override public void onIsPlayingChanged(boolean isPlaying) {
            if (player == null) return;
            // 只有真正暂停（playWhenReady=false）才暂停倒计时；网络缓冲期间照常走表，防止半夜卡缓冲把定时冻结
            if (isPlaying) {
                sleepTimer.resume();
            } else if (!player.getPlayWhenReady()) {
                sleepTimer.pause();
            }
            if (!isPlaying && !player.getPlayWhenReady()) {
                saveHistoryDirect(player.getCurrentPosition(), player.getDuration(), true);
            }
        }

        @Override public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
            if (player == null) return;
            // 缓冲中（isPlaying=false 未变化）用户点暂停时只回调本方法：这里同步暂停/恢复定时，保持缓冲照常走表语义
            if (!playWhenReady) sleepTimer.pause();
            else if (player.isPlaying()) sleepTimer.resume();
            if (!playWhenReady && !player.isPlaying()) {
                saveHistoryDirect(player.getCurrentPosition(), player.getDuration(), true);
            }
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        normalizer = new LoudnessNormalizer();
        normalizer.setEnabled(SettingsStore.get(this).isNormalizeOn());
        equalizer = new EqualizerProcessor();
        equalizer.setPreset(SettingsStore.get(this).getEqPreset());
        channelBalance = new ChannelBalanceProcessor();
        channelBalance.setMono(SettingsStore.get(this).isMonoOn());
        channelBalance.setBalance(SettingsStore.get(this).getChannelBalance());
        vocalRepair = new VocalRepairProcessor();
        vocalRepair.setEnabled(SettingsStore.get(this).isVocalRepairOn());
        // 后台线程提前初始化磁盘字节缓存索引（SimpleCache 构造会阻塞等扫描完成），避免首次起播在主线程卡索引
        new Thread(() -> PlaybackCache.get(this), "PlaybackCache-Warm").start();

        DefaultRenderersFactory rf = new DefaultRenderersFactory(this) {
            @Override protected AudioSink buildAudioSink(Context context, boolean enableFloatOutput, boolean enableAudioTrackPlaybackParams) {
                return new DefaultAudioSink.Builder(context)
                        .setAudioProcessors(new AudioProcessor[]{channelBalance, vocalRepair, normalizer, equalizer})
                        .setEnableFloatOutput(false)
                        .setEnableAudioTrackPlaybackParams(true)
                        .build();
            }
        };
        // 缓冲策略：起播只要 1.5s 数据；卡顿后只需 2s 恢复；播放中最多提前缓冲 10 分钟，
        // 缓冲掉到 60s 以下才继续补货。10 分钟数据量可能很大，字节上限按应用堆上限的一半动态给
        // （64MB～300MB，配合 manifest 的 largeHeap），防止高码率长缓冲把堆撑爆。
        long maxHeap = Runtime.getRuntime().maxMemory();
        int bufferBytes = (int) Math.max(64L * 1024 * 1024, Math.min(300L * 1024 * 1024, maxHeap / 2));
        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(60_000, 600_000, 1500, 2000)
                .setTargetBufferBytes(bufferBytes)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build();
        player = new ExoPlayer.Builder(this, rf)
                .setReleaseTimeoutMs(8000)   // 防止 release 在进度条/字幕回调占用主线程时触发 ERROR_CODE_TIMEOUT
                .setLoadControl(loadControl)
                .build();
        player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(), true);
        // 息屏/后台继续播放：播放期间持有 CPU + WiFi 锁，避免缓冲被系统休眠打断
        player.setWakeMode(C.WAKE_MODE_NETWORK);

        DefaultMediaNotificationProvider provider =
                new DefaultMediaNotificationProvider.Builder(this)
                        .setChannelId("quarkplay_playback")
                        .setChannelName(R.string.notification_channel_playback)
                        .build();
        provider.setSmallIcon(R.drawable.ic_notification);
        setMediaNotificationProvider(provider);

        session = new MediaSession.Builder(this, player)
                .setId("quarkplay_playback")
                .build();
        addSession(session);
        player.addListener(servicePlayerListener);
        timerHandler.postDelayed(serviceTickRunnable, 1000L);
    }

    @Override @Nullable public MediaSession onGetSession(MediaSession.ControllerInfo controllerInfo) {
        return session;
    }

    @Override @Nullable public IBinder onBind(@Nullable Intent intent) {
        if (intent != null && ACTION_BIND_LOCAL.equals(intent.getAction())) return binder;
        return super.onBind(intent);
    }

    @Override public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        if (intent == null) {
            // 进程被杀后系统按 START_STICKY 重启：播放状态已丢失，直接结束服务
            stopSelf();
            return START_NOT_STICKY;
        }
        return super.onStartCommand(intent, flags, startId);
    }

    @Override public void onDestroy() {
        timerHandler.removeCallbacks(serviceTickRunnable);
        if (session != null) {
            session.release();
            session = null;
        }
        if (player != null) {
            player.removeListener(servicePlayerListener);
            player.release();
            player = null;
        }
        super.onDestroy();
    }

    public ExoPlayer getPlayer() { return player; }

    public LoudnessNormalizer getNormalizer() { return normalizer; }

    public EqualizerProcessor getEqualizer() { return equalizer; }

    public VocalRepairProcessor getVocalRepair() { return vocalRepair; }

    public ChannelBalanceProcessor getChannelBalance() { return channelBalance; }

    public String getCurrentUrl() { return currentUrl; }

    public boolean isUsingTranscode() { return usingTranscode; }

    public boolean isTranscodeHls() { return transcodeHls; }

    public long getLinkFetchedAtMs() { return linkFetchedAtMs; }
    public long getLinkExpiresAtMs() { return linkExpiresAtMs; }
    public void setLinkTiming(long fetchedAtMs, long expiresAtMs) {
        this.linkFetchedAtMs = fetchedAtMs;
        this.linkExpiresAtMs = expiresAtMs;
    }

    public long getLastAutoRelinkMs() { return lastAutoRelinkMs; }
    public void setLastAutoRelinkMs(long ms) { this.lastAutoRelinkMs = ms; }

    public int getPreferredAudioNumber() { return preferredAudioNumber; }
    public void setPreferredAudioNumber(int n) { this.preferredAudioNumber = Math.max(0, n); }

    /** 服务里是否已经载入了同一个视频（播放页重建时据此直接接上，不重新取链）。 */
    public boolean isPlayingFid(String f) {
        if (f == null || player == null) return false;
        return f.equals(fid) && player.getMediaItemCount() > 0
                && player.getPlaybackState() != Player.STATE_IDLE;
    }

    /** 播放页每次起播新源时同步会话信息：通知标题、点击回跳参数、重新绑定时的续播状态。 */
    public void setPlayContext(String fid, String name, String pdirFid, long size, String thumb,
                               String partition, String url, boolean hls, boolean fromTranscode) {
        String newFid = fid == null ? "" : fid;
        if (!newFid.equals(this.fid)) {
            preferredAudioNumber = 0;
            lastKnownDurMs = 0L;
        }
        this.fid = newFid;
        this.loadedMediaFid = newFid;
        this.lastServiceSavedPos = -1L;
        this.name = name == null ? "" : name;
        this.pdirFid = pdirFid == null ? "" : pdirFid;
        this.size = size;
        this.thumb = thumb == null ? "" : thumb;
        this.partition = partition == null ? HistoryStore.PARTITION_DEFAULT : partition;
        this.currentUrl = url == null ? "" : url;
        this.transcodeHls = hls;
        this.usingTranscode = fromTranscode;
        if (session != null) session.setSessionActivity(buildSessionActivity());
    }

    /** 通知栏点击回到播放页（把原起播参数带上，播放页重建时才能接上当前播放）。 */
    private PendingIntent buildSessionActivity() {
        Intent it = new Intent(this, PlayerActivity.class);
        it.putExtra(PlayerActivity.EXTRA_FID, fid);
        it.putExtra(PlayerActivity.EXTRA_NAME, name);
        it.putExtra(PlayerActivity.EXTRA_PDIR_FID, pdirFid);
        it.putExtra(PlayerActivity.EXTRA_SIZE, size);
        it.putExtra(PlayerActivity.EXTRA_THUMB, thumb);
        it.putExtra(PlayerActivity.EXTRA_PARTITION, partition);
        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(this, 0, it,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** 用户离开播放页（返回退出）时调用：停止播放并结束服务。 */
    /** \u670D\u52A1\u6301\u6709\u7684\u7761\u7720\u5B9A\u65F6\u5B9E\u4F8B\uFF1A\u4E0E\u64AD\u653E\u5668\u540C\u751F\u547D\u5468\u671F\uFF0C\u9875\u9762\u9500\u6BC1/\u91CD\u5EFA\u4E0D\u4E22\u5B9A\u65F6\u3002 */
    public SleepTimer getSleepTimer() { return sleepTimer; }

    public interface OnSleepTimerListener {
        void onCountdownTimerFired();
    }

    public void setOnSleepTimerListener(OnSleepTimerListener l) { this.sleepTimerListener = l; }

    /** \u5012\u8BA1\u65F6\u5230\u70B9\uFF1A\u5148\u53D6\u6D88\u5B9A\u65F6\u3001\u6682\u505C\u64AD\u653E\u5668\u5E76\u628A\u5F53\u524D\u7CBE\u786E\u4F4D\u7F6E\u5199\u5165\u5386\u53F2\u5E93\uFF0C\u6700\u540E\u901A\u77E5\u9875\u9762\u5237\u65B0 UI\u3002 */
    private void fireCountdownTimerInternal() {
        sleepTimer.cancel();
        if (player != null) {
            player.pause();
            saveHistoryDirect(player.getCurrentPosition(), player.getDuration(), true);
        }
        OnSleepTimerListener cb = sleepTimerListener;
        if (cb != null) cb.onCountdownTimerFired();
    }

    private void saveProgressPeriodicInternal() {
        if (player == null || fid.isEmpty() || !fid.equals(loadedMediaFid)) return;
        if (!player.isPlaying() || player.getMediaItemCount() == 0 || player.getPlaybackState() == Player.STATE_IDLE) return;
        long pos = player.getCurrentPosition();
        if (pos > 0 && Math.abs(pos - lastServiceSavedPos) >= 5000) {
            saveHistoryDirect(pos, player.getDuration(), false);
        }
    }

    private void saveHistoryDirect(long pos, long dur, boolean force) {
        if (fid.isEmpty() || !fid.equals(loadedMediaFid) || player == null || player.getMediaItemCount() == 0) return;
        if (!force && pos == lastServiceSavedPos) return;
        long d = dur > 0 && dur != C.TIME_UNSET ? dur : lastKnownDurMs;
        long safePos = Math.max(0, pos);
        lastServiceSavedPos = safePos;
        try {
            HistoryStore.get(this).upsert(partition, fid, name == null ? "" : name, pdirFid, size,
                    thumb == null ? "" : thumb, Math.max(0, d), safePos);
        } catch (Exception e) {
            android.util.Log.w("PlaybackService", "\u4FDD\u5B58\u5386\u53F2\u5931\u8D25\uFF1A" + e.getMessage());
        }
    }

    public void shutdownPlayback() {
        sleepTimer.cancel();
        if (player != null) {
            player.stop();
            player.clearMediaItems();
        }
        linkFetchedAtMs = 0L;
        linkExpiresAtMs = 0L;
        lastAutoRelinkMs = 0L;
        preferredAudioNumber = 0;
        pauseAllPlayersAndStopSelf();
    }
}
