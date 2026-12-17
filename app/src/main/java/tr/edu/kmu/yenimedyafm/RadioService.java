package tr.edu.kmu.yenimedyafm;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Canlı yayını arka planda çalan, bildirim ve kilit ekranı denetimlerini sağlayan servis. */
public class RadioService extends Service implements RadioState.Listener,
        MediaPlayer.OnPreparedListener, MediaPlayer.OnErrorListener,
        MediaPlayer.OnCompletionListener, MediaPlayer.OnInfoListener,
        AudioManager.OnAudioFocusChangeListener {

    static final String ACTION_PLAY = "tr.edu.kmu.yenimedyafm.PLAY";
    static final String ACTION_PAUSE = "tr.edu.kmu.yenimedyafm.PAUSE";
    static final String ACTION_TOGGLE = "tr.edu.kmu.yenimedyafm.TOGGLE";
    static final String ACTION_STOP = "tr.edu.kmu.yenimedyafm.STOP";
    /** Uyku zamanlayıcısı: EXTRA_MINUTES kadar sonra sesi kısarak kapanır, 0 dakika zamanlayıcıyı iptal eder. */
    static final String ACTION_SLEEP = "tr.edu.kmu.yenimedyafm.SLEEP";
    static final String EXTRA_MINUTES = "minutes";

    private static final String STREAM_URL = "https://stream.zeno.fm/fehl0wb907xuv";
    private static final String CHANNEL_ID = "yayin";
    private static final int NOTIFICATION_ID = 7;
    /** Yayın koparsa yaklaşık 15 dakika boyunca yeniden bağlanmayı dener. */
    private static final int MAX_RETRIES = 35;
    /** Başka bir uygulama sesi aldığında, ses bitince kendiliğinden devam etmek için en fazla bu kadar bekler. */
    private static final long RESUME_WINDOW_MS = 30 * 60 * 1000L;
    /** Diğer uygulamanın sesinin bitip bitmediğine bakma aralığı. */
    private static final long WATCH_INTERVAL_MS = 1500L;
    /** Art arda bu kadar sessiz ölçüm görülünce yayına dönülür (kısa geçişlerde hemen atlamasın diye). */
    private static final int QUIET_CHECKS_NEEDED = 2;
    /** Oynatıcı bu süre boyunca hazırlanamaz ya da tamponda takılı kalırsa yeniden bağlanılır. */
    private static final long STALL_TIMEOUT_MS = 25000L;
    /** Uyku zamanlayıcısı dolarken ses bu sürede yavaşça kısılır, sonra radyo durur. */
    private static final long SLEEP_FADE_MS = 8000L;
    private static final int SLEEP_FADE_STEPS = 40;

    private static RadioService instance;
    private static volatile String artUrl = "";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable retryRunnable = this::preparePlayer;
    private final Runnable stallRunnable = this::onStall;
    private final Runnable resumeWatcher = this::checkOtherAudio;
    private final Runnable giveUpRunnable = this::onResumeWindowExpired;
    private final Runnable sleepTick = this::onSleepTick;
    private final Runnable sleepFadeStep = this::onSleepFadeStep;

    private MediaPlayer player;
    private MediaSession session;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private AudioAttributes audioAttributes;
    private WifiManager.WifiLock wifiLock;
    private Bitmap artwork;
    private Bitmap trackArt;

    private boolean wantPlaying;
    /** Başka bir uygulama sesi aldığı için duraklatıldık; ses bitince kendiliğinden döneceğiz. */
    private boolean interrupted;
    /** Ses odağını kalıcı olarak kaybettik; geri dönüş için diğer sesin bitmesini kendimiz izliyoruz. */
    private boolean interruptedPermanent;
    private int quietChecks;
    private boolean ducked;
    private boolean noisyRegistered;
    private int retries;
    /** Uyku zamanlayıcısı dolarken sesin çarpanı (1 = normal, 0 = sessiz). */
    private float sleepFade = 1f;
    private boolean sleepFading;
    /** Bildirimde gösterilen kalan dakika; değişince bildirim yenilenir. */
    private int sleepShownMinutes = -1;

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                pausePlayback(); // kulaklık çıkarıldı
            }
        }
    };

    static void applyVolume() {
        if (instance != null) instance.updateVolume();
    }

    /** Sayfanın bulduğu kapak adresi; boşsa radyonun kendi görseli kullanılır. */
    static void applyArtwork(String url) {
        artUrl = url == null ? "" : url.trim();
        if (instance != null) instance.loadArtwork(artUrl);
    }

    private void loadArtwork(final String url) {
        if (url.isEmpty() || !url.startsWith("https://")) {
            trackArt = null;
            updateSession();
            postNotification();
            return;
        }
        new Thread(() -> {
            Bitmap b = null;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(15000);
                try (InputStream in = c.getInputStream()) {
                    b = BitmapFactory.decodeStream(in);
                }
            } catch (Exception ignored) {
                // kapak alınamadı, varsayılan görsel kalır
            } finally {
                if (c != null) c.disconnect();
            }
            final Bitmap bmp = b;
            handler.post(() -> {
                if (!url.equals(artUrl) || session == null) return;
                trackArt = bmp;
                updateSession();
                postNotification();
            });
        }, "ymfm-artwork").start();
    }

    private Bitmap currentArt() {
        return trackArt != null ? trackArt : artwork;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        audioAttributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(audioAttributes)
                .setOnAudioFocusChangeListener(this, handler)
                .setWillPauseWhenDucked(false)
                .setAcceptsDelayedFocusGain(true)
                .build();

        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wifi != null) {
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ymfm:wifi");
            wifiLock.setReferenceCounted(false);
        }

        artwork = BitmapFactory.decodeResource(getResources(), R.drawable.artwork);

        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "Canlı yayın",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Yeni Medya FM çalarken görünen denetimler");
        channel.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);

        session = new MediaSession(this, "YeniMedyaFM");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { startPlayback(); }
            @Override public void onPause() { pausePlayback(); }
            @Override public void onStop() { stopEverything(); }
        });
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        session.setSessionActivity(PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));

        RadioState.addListener(this);
        MetadataClient.acquire();
        updateSession();
        if (!artUrl.isEmpty()) loadArtwork(artUrl);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // startForegroundService ile başlatıldığımız için her durumda önce ön plana geçiyoruz.
        goForeground();
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_PLAY.equals(action)) {
            startPlayback();
        } else if (ACTION_PAUSE.equals(action)) {
            pausePlayback();
        } else if (ACTION_TOGGLE.equals(action)) {
            if (wantPlaying) pausePlayback(); else startPlayback();
        } else if (ACTION_STOP.equals(action)) {
            stopEverything();
        } else if (ACTION_SLEEP.equals(action)) {
            int minutes = intent.getIntExtra(EXTRA_MINUTES, 0);
            if (minutes > 0) {
                // Radyo kapalıyken süre seçildiyse dinlemeye de başlıyoruz.
                if (!wantPlaying && !interrupted) startPlayback();
                if (wantPlaying || interrupted) startSleepTimer(minutes);
            } else {
                clearSleepTimer();
            }
            if (!wantPlaying && !interrupted) stopForeground(STOP_FOREGROUND_DETACH);
        } else if (!wantPlaying && !interrupted) {
            stopForeground(STOP_FOREGROUND_DETACH);
        }
        return START_NOT_STICKY;
    }

    // ---------------------------------------------------------------- oynatma

    /** Kullanıcı dinlemek istedi (uygulama, bildirim ya da kilit ekranı). */
    private void startPlayback() {
        if (sleepFading) {
            // Ses kısılırken kullanıcı yeniden dinlemek istedi: kapanmayı bırak, sesi geri getir.
            clearSleepTimer();
        }
        clearInterruption();
        int result = audioManager.requestAudioFocus(focusRequest);
        if (result == AudioManager.AUDIOFOCUS_REQUEST_FAILED) {
            // Örneğin telefon görüşmesi sürüyor. Bekleyen bir şey yok, servisi ön plandan çıkar.
            RadioState.setStatus(RadioState.IDLE);
            updateSession();
            stopForeground(STOP_FOREGROUND_DETACH);
            postNotification();
            return;
        }
        if (result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
            // Sistem sesi biraz sonra verecek; AUDIOFOCUS_GAIN gelince çalmaya başlarız.
            registerNoisy();
            goForeground();
            enterInterruption(false);
            return;
        }
        beginPlayback();
    }

    /** Ses odağı bizdeyken yayını başlatır. */
    private void beginPlayback() {
        clearInterruption();
        wantPlaying = true;
        retries = 0;
        registerNoisy();
        if (wifiLock != null) wifiLock.acquire();
        session.setActive(true);
        RadioState.setStatus(RadioState.LOADING);
        goForeground();
        preparePlayer();
    }

    private void registerNoisy() {
        if (!noisyRegistered) {
            registerReceiver(noisyReceiver, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
            noisyRegistered = true;
        }
    }

    private void unregisterNoisy() {
        if (noisyRegistered) {
            try {
                unregisterReceiver(noisyReceiver);
            } catch (IllegalArgumentException ignored) {
                // zaten kaldırılmış
            }
            noisyRegistered = false;
        }
    }

    private void preparePlayer() {
        handler.removeCallbacks(retryRunnable);
        handler.removeCallbacks(stallRunnable);
        releasePlayer();
        if (!wantPlaying) return;
        RadioState.setStatus(RadioState.LOADING);
        try {
            MediaPlayer mp = new MediaPlayer();
            player = mp;
            mp.setAudioAttributes(audioAttributes);
            mp.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
            mp.setOnPreparedListener(this);
            mp.setOnErrorListener(this);
            mp.setOnCompletionListener(this);
            mp.setOnInfoListener(this);
            mp.setDataSource(STREAM_URL);
            mp.prepareAsync();
            // Hazırlık sonsuza kadar sürmesin: belli bir sürede bitmezse yeniden bağlan.
            handler.postDelayed(stallRunnable, STALL_TIMEOUT_MS);
        } catch (Exception e) {
            scheduleRetry();
        }
    }

    @Override
    public void onPrepared(MediaPlayer mp) {
        if (mp != player || !wantPlaying) {
            if (mp != player) safeRelease(mp);
            return;
        }
        handler.removeCallbacks(stallRunnable);
        try {
            updateVolume();
            mp.start();
        } catch (IllegalStateException e) {
            scheduleRetry();
            return;
        }
        retries = 0;
        RadioState.setStatus(RadioState.PLAYING);
    }

    @Override
    public boolean onError(MediaPlayer mp, int what, int extra) {
        if (mp == player) scheduleRetry();
        return true;
    }

    @Override
    public void onCompletion(MediaPlayer mp) {
        // Canlı yayında akışın bitmesi bağlantının koptuğu anlamına gelir.
        if (mp == player) scheduleRetry();
    }

    @Override
    public boolean onInfo(MediaPlayer mp, int what, int extra) {
        if (mp != player) return false;
        if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
            RadioState.setStatus(RadioState.LOADING);
            handler.removeCallbacks(stallRunnable);
            handler.postDelayed(stallRunnable, STALL_TIMEOUT_MS);
        } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
            handler.removeCallbacks(stallRunnable);
            RadioState.setStatus(RadioState.PLAYING);
        }
        return false;
    }

    /** Oynatıcı hazırlanırken ya da tamponda çok uzun takıldı. */
    private void onStall() {
        if (wantPlaying) scheduleRetry();
    }

    private void scheduleRetry() {
        handler.removeCallbacks(retryRunnable);
        handler.removeCallbacks(stallRunnable);
        releasePlayer();
        if (!wantPlaying) return;
        if (retries >= MAX_RETRIES) {
            pausePlayback();
            RadioState.setStatus(RadioState.ERROR);
            return;
        }
        retries++;
        RadioState.setStatus(RadioState.LOADING);
        // İlk denemeler hızlı, sonra yarım dakikada bir (mobil veri kısa süre gidip gelebilir).
        long delay = retries <= 6 ? 1500L * retries : 30000L;
        handler.postDelayed(retryRunnable, delay);
    }

    // ---------------------------------------------------------------- başka uygulamanın sesi

    /**
     * Başka bir uygulama (ör. Instagram videosu, telefon görüşmesi) sesi aldı. Oynatıcıyı bırakıyoruz ama
     * servisi ön planda tutuyoruz: Android 12 ve sonrası, arka plandaki bir uygulamanın servisi sonradan
     * yeniden ön plana almasına izin vermez. Önceki sürüm burada ön plandan çıkıp ses bitince yeniden
     * ön plana geçmeye çalıştığı için çöküyordu.
     */
    private void enterInterruption(boolean permanent) {
        wantPlaying = false;
        interrupted = true;
        interruptedPermanent = permanent;
        handler.removeCallbacks(retryRunnable);
        handler.removeCallbacks(stallRunnable);
        releasePlayer();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        handler.removeCallbacks(resumeWatcher);
        if (permanent) {
            // Kalıcı kayıpta sistem sesi bize geri vermez; diğer sesin bitmesini kendimiz izleriz.
            audioManager.abandonAudioFocusRequest(focusRequest);
            quietChecks = 0;
            handler.postDelayed(resumeWatcher, WATCH_INTERVAL_MS);
        }
        handler.removeCallbacks(giveUpRunnable);
        handler.postDelayed(giveUpRunnable, RESUME_WINDOW_MS);
        RadioState.setStatus(RadioState.IDLE);
        updateSession();
        // Servis zaten ön planda; yalnızca bildirimi güncelliyoruz.
        postNotification();
    }

    /** Diğer uygulamanın sesi çok uzun sürdü: kendiliğinden dönmekten vazgeç. */
    private void onResumeWindowExpired() {
        if (interrupted) pausePlayback();
    }

    private void clearInterruption() {
        interrupted = false;
        interruptedPermanent = false;
        quietChecks = 0;
        handler.removeCallbacks(resumeWatcher);
        handler.removeCallbacks(giveUpRunnable);
    }

    /** Kalıcı kayıptan sonra: başka uygulamanın müziği/videosu sustu mu? */
    private void checkOtherAudio() {
        if (!interrupted || !interruptedPermanent) return;
        boolean otherPlaying;
        try {
            otherPlaying = audioManager.isMusicActive();
        } catch (RuntimeException e) {
            otherPlaying = true;
        }
        quietChecks = otherPlaying ? 0 : quietChecks + 1;
        if (quietChecks < QUIET_CHECKS_NEEDED) {
            handler.postDelayed(resumeWatcher, WATCH_INTERVAL_MS);
            return;
        }
        int result = audioManager.requestAudioFocus(focusRequest);
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            beginPlayback();
        } else if (result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
            interruptedPermanent = false; // sistem sesi verince AUDIOFOCUS_GAIN gelecek
        } else {
            quietChecks = 0;
            handler.postDelayed(resumeWatcher, WATCH_INTERVAL_MS * 2);
        }
    }

    /** Kullanıcı duraklattı, kulaklık çıktı ya da bekleme süresi doldu: kendiliğinden dönüş yok. */
    private void pausePlayback() {
        wantPlaying = false;
        clearInterruption();
        // Radyo durduysa (kullanıcı, kulaklık ya da zamanlayıcının kendisi) bekleyen zamanlayıcıya gerek kalmaz.
        clearSleepTimer();
        handler.removeCallbacks(retryRunnable);
        handler.removeCallbacks(stallRunnable);
        releasePlayer();
        audioManager.abandonAudioFocusRequest(focusRequest);
        unregisterNoisy();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        RadioState.setStatus(RadioState.IDLE);
        updateSession();
        stopForeground(STOP_FOREGROUND_DETACH);
        postNotification();
    }

    private void stopEverything() {
        pausePlayback();
        stopForeground(STOP_FOREGROUND_REMOVE);
        getSystemService(NotificationManager.class).cancel(NOTIFICATION_ID);
        stopSelf();
    }

    private void releasePlayer() {
        if (player != null) {
            MediaPlayer mp = player;
            player = null;
            safeRelease(mp);
        }
    }

    private static void safeRelease(MediaPlayer mp) {
        try {
            mp.reset();
        } catch (Exception ignored) {
            // zaten serbest bırakılmış olabilir
        }
        try {
            mp.release();
        } catch (Exception ignored) {
            // zaten serbest bırakılmış
        }
    }

    private void updateVolume() {
        if (player == null) return;
        float v = RadioState.volume * (ducked ? 0.25f : 1f) * sleepFade;
        try {
            player.setVolume(v, v);
        } catch (IllegalStateException ignored) {
            // hazırlanma aşamasında
        }
    }

    @Override
    public void onAudioFocusChange(int change) {
        switch (change) {
            case AudioManager.AUDIOFOCUS_LOSS:
                // Başka bir uygulama sesi uzun süreliğine aldı (ör. Instagram videosu, başka müzik).
                if (wantPlaying || interrupted) enterInterruption(true);
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                // Kısa süreli kayıp (ör. bildirim sesi, sesli mesaj, telefon görüşmesi).
                if (wantPlaying) enterInterruption(false);
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                ducked = true;
                updateVolume();
                break;
            case AudioManager.AUDIOFOCUS_GAIN:
                ducked = false;
                updateVolume();
                if (interrupted) beginPlayback();
                break;
            default:
                break;
        }
    }

    // ---------------------------------------------------------------- uyku zamanlayıcısı

    private void startSleepTimer(int minutes) {
        handler.removeCallbacks(sleepTick);
        handler.removeCallbacks(sleepFadeStep);
        sleepFading = false;
        sleepFade = 1f;
        updateVolume();
        sleepShownMinutes = -1;
        RadioState.setSleepEnd(System.currentTimeMillis() + minutes * 60000L);
        onSleepTick();
    }

    private void clearSleepTimer() {
        handler.removeCallbacks(sleepTick);
        handler.removeCallbacks(sleepFadeStep);
        boolean wasActive = RadioState.sleepEnd() != 0L || sleepFading;
        sleepFading = false;
        sleepFade = 1f;
        sleepShownMinutes = -1;
        updateVolume();
        RadioState.setSleepEnd(0L);
        if (wasActive) {
            updateSession();
            postNotification();
        }
    }

    /** Kalan süreye bakar: dakika değiştiyse bildirimi yeniler, süre dolduysa sesi kısmaya başlar. */
    private void onSleepTick() {
        long end = RadioState.sleepEnd();
        if (end == 0L || sleepFading) return;
        long left = end - System.currentTimeMillis();
        if (left <= SLEEP_FADE_MS) {
            sleepFading = true;
            updateSession();
            postNotification();
            onSleepFadeStep();
            return;
        }
        int minutes = sleepMinutesLeft();
        if (minutes != sleepShownMinutes) {
            sleepShownMinutes = minutes;
            updateSession();
            postNotification();
        }
        // Bir sonraki dakika değişimine ya da kısma anına kadar bekle.
        long toNextMinute = left - (minutes - 1) * 60000L + 50L;
        long delay = Math.max(1000L, Math.min(toNextMinute, left - SLEEP_FADE_MS));
        handler.postDelayed(sleepTick, delay);
    }

    private void onSleepFadeStep() {
        if (!sleepFading) return;
        sleepFade = Math.max(0f, sleepFade - 1f / SLEEP_FADE_STEPS);
        updateVolume();
        if (sleepFade <= 0f || (!wantPlaying && !interrupted)) {
            pausePlayback(); // zamanlayıcıyı da temizler, ses çarpanını geri 1 yapar
            return;
        }
        handler.postDelayed(sleepFadeStep, SLEEP_FADE_MS / SLEEP_FADE_STEPS);
    }

    /** Zamanlayıcı açıksa kalan dakika (yukarı yuvarlanmış), kapalıysa 0. */
    private int sleepMinutesLeft() {
        long end = RadioState.sleepEnd();
        if (end == 0L) return 0;
        long left = Math.max(0L, end - System.currentTimeMillis());
        return (int) ((left + 59999L) / 60000L);
    }

    private String sleepLabel() {
        if (RadioState.sleepEnd() == 0L) return "";
        if (sleepFading) return "Kapanıyor…";
        return sleepMinutesLeft() + " dk sonra kapanır";
    }

    // ---------------------------------------------------------------- durum

    @Override
    public void onStatusChanged(int status) {
        updateSession();
        postNotification();
    }

    @Override
    public void onTrackChanged(String rawTitle) {
        // Yeni şarkının kapağı sayfadan gelene kadar radyonun kendi görseli görünür.
        trackArt = null;
        artUrl = "";
        updateSession();
        postNotification();
    }

    private void updateSession() {
        if (session == null) return;
        int s = RadioState.status();
        int state = s == RadioState.PLAYING ? PlaybackState.STATE_PLAYING
                : s == RadioState.LOADING ? PlaybackState.STATE_BUFFERING
                : s == RadioState.ERROR ? PlaybackState.STATE_ERROR
                : PlaybackState.STATE_PAUSED;
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP)
                .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build());
        String[] t = RadioState.split(RadioState.track());
        // Yeni Android sürümlerinde medya denetimi bildirim alt yazısını göstermez; kalan süreyi sanatçı satırına ekliyoruz.
        String sleep = sleepLabel();
        String artist = sleep.isEmpty() ? t[1] : t[1] + " · " + sleep;
        MediaMetadata.Builder meta = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, t[0])
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "Yeni Medya FM · Online Radyo");
        Bitmap art = currentArt();
        if (art != null) meta.putBitmap(MediaMetadata.METADATA_KEY_ART, art);
        session.setMetadata(meta.build());
    }

    private Notification buildNotification() {
        boolean active = wantPlaying;
        String[] t = RadioState.split(RadioState.track());
        int s = RadioState.status();
        String sub = interrupted ? "Duraklatıldı · ses bitince devam eder"
                : s == RadioState.LOADING ? "Bağlanıyor…"
                : s == RadioState.ERROR ? "Bağlantı yok"
                : s == RadioState.PLAYING ? "Canlı yayın" : "Yeni Medya FM";
        String sleep = sleepLabel();
        if (!sleep.isEmpty()) sub = sub + " · " + sleep;

        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Action toggle = new Notification.Action.Builder(
                Icon.createWithResource(this, active ? R.drawable.ic_pause : R.drawable.ic_play),
                active ? "Duraklat" : "Dinle", servicePending(ACTION_TOGGLE, 1)).build();
        Notification.Action close = new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_close), "Kapat",
                servicePending(ACTION_STOP, 2)).build();

        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_radio)
                .setContentTitle(t[0])
                .setContentText(t[1])
                .setSubText(sub)
                .setContentIntent(content)
                .setDeleteIntent(servicePending(ACTION_STOP, 3))
                .setOngoing(active || interrupted)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setColor(0xFFF65A4A)
                .addAction(toggle)
                .addAction(close)
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1));
        Bitmap art = currentArt();
        if (art != null) b.setLargeIcon(art);
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return b.build();
    }

    private PendingIntent servicePending(String action, int requestCode) {
        Intent i = new Intent(this, RadioService.class).setAction(action);
        return PendingIntent.getForegroundService(this, requestCode, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private void goForeground() {
        Notification n = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
        } catch (RuntimeException e) {
            // Android 12+ arka planda ön plana geçişi reddedebilir (ForegroundServiceStartNotAllowedException).
            // Uygulamayı çökertmek yerine bildirimi güncelleyip çalmaya devam ediyoruz.
            postNotification();
        }
    }

    private void postNotification() {
        if (session == null) return;
        try {
            getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, buildNotification());
        } catch (SecurityException ignored) {
            // bildirim izni verilmemiş
        }
    }

    // ---------------------------------------------------------------- yaşam döngüsü

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (!wantPlaying && !interrupted) stopEverything();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        wantPlaying = false;
        interrupted = false;
        handler.removeCallbacksAndMessages(null);
        sleepFading = false;
        RadioState.setSleepEnd(0L);
        releasePlayer();
        unregisterNoisy();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        audioManager.abandonAudioFocusRequest(focusRequest);
        RadioState.removeListener(this);
        MetadataClient.release();
        RadioState.setStatus(RadioState.IDLE);
        session.release();
        session = null;
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
