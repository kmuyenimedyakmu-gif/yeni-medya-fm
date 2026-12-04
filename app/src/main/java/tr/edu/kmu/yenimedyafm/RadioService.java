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

    private static final String STREAM_URL = "https://stream.zeno.fm/fehl0wb907xuv";
    private static final String CHANNEL_ID = "yayin";
    private static final int NOTIFICATION_ID = 7;
    private static final int MAX_RETRIES = 8;

    private static RadioService instance;
    private static volatile String artUrl = "";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable retryRunnable = this::preparePlayer;

    private MediaPlayer player;
    private MediaSession session;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private AudioAttributes audioAttributes;
    private WifiManager.WifiLock wifiLock;
    private Bitmap artwork;
    private Bitmap trackArt;

    private boolean wantPlaying;
    private boolean resumeOnFocusGain;
    private boolean ducked;
    private boolean noisyRegistered;
    private int retries;

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                pausePlayback(true); // kulaklık çıkarıldı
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
            @Override public void onPause() { pausePlayback(true); }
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
            pausePlayback(true);
        } else if (ACTION_TOGGLE.equals(action)) {
            if (wantPlaying) pausePlayback(true); else startPlayback();
        } else if (ACTION_STOP.equals(action)) {
            stopEverything();
        } else if (!wantPlaying) {
            stopForeground(STOP_FOREGROUND_DETACH);
        }
        return START_NOT_STICKY;
    }

    // ---------------------------------------------------------------- oynatma

    private void startPlayback() {
        int result = audioManager.requestAudioFocus(focusRequest);
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return;
        wantPlaying = true;
        resumeOnFocusGain = false;
        retries = 0;
        if (!noisyRegistered) {
            registerReceiver(noisyReceiver, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
            noisyRegistered = true;
        }
        if (wifiLock != null) wifiLock.acquire();
        session.setActive(true);
        RadioState.setStatus(RadioState.LOADING);
        goForeground();
        preparePlayer();
    }

    private void preparePlayer() {
        handler.removeCallbacks(retryRunnable);
        releasePlayer();
        if (!wantPlaying) return;
        RadioState.setStatus(RadioState.LOADING);
        MediaPlayer mp = new MediaPlayer();
        player = mp;
        mp.setAudioAttributes(audioAttributes);
        mp.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
        mp.setOnPreparedListener(this);
        mp.setOnErrorListener(this);
        mp.setOnCompletionListener(this);
        mp.setOnInfoListener(this);
        try {
            mp.setDataSource(STREAM_URL);
            mp.prepareAsync();
        } catch (Exception e) {
            scheduleRetry();
        }
    }

    @Override
    public void onPrepared(MediaPlayer mp) {
        if (mp != player || !wantPlaying) {
            mp.release();
            return;
        }
        updateVolume();
        mp.start();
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
        if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) RadioState.setStatus(RadioState.LOADING);
        if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) RadioState.setStatus(RadioState.PLAYING);
        return false;
    }

    private void scheduleRetry() {
        releasePlayer();
        if (!wantPlaying) return;
        if (retries >= MAX_RETRIES) {
            pausePlayback(true);
            RadioState.setStatus(RadioState.ERROR);
            return;
        }
        retries++;
        RadioState.setStatus(RadioState.LOADING);
        handler.postDelayed(retryRunnable, Math.min(1500L * retries, 10000L));
    }

    private void pausePlayback(boolean abandonFocus) {
        wantPlaying = false;
        handler.removeCallbacks(retryRunnable);
        releasePlayer();
        if (abandonFocus) {
            resumeOnFocusGain = false;
            audioManager.abandonAudioFocusRequest(focusRequest);
        }
        if (noisyRegistered) {
            unregisterReceiver(noisyReceiver);
            noisyRegistered = false;
        }
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        RadioState.setStatus(RadioState.IDLE);
        updateSession();
        stopForeground(STOP_FOREGROUND_DETACH);
        postNotification();
    }

    private void stopEverything() {
        pausePlayback(true);
        stopForeground(STOP_FOREGROUND_REMOVE);
        getSystemService(NotificationManager.class).cancel(NOTIFICATION_ID);
        stopSelf();
    }

    private void releasePlayer() {
        if (player != null) {
            MediaPlayer mp = player;
            player = null;
            try {
                mp.reset();
            } catch (Exception ignored) {
                // zaten serbest bırakılmış olabilir
            }
            mp.release();
        }
    }

    private void updateVolume() {
        if (player == null) return;
        float v = RadioState.volume * (ducked ? 0.25f : 1f);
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
                pausePlayback(true);
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                if (wantPlaying) {
                    pausePlayback(false);
                    resumeOnFocusGain = true;
                }
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                ducked = true;
                updateVolume();
                break;
            case AudioManager.AUDIOFOCUS_GAIN:
                ducked = false;
                updateVolume();
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false;
                    startPlayback();
                }
                break;
            default:
                break;
        }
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
        MediaMetadata.Builder meta = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, t[0])
                .putString(MediaMetadata.METADATA_KEY_ARTIST, t[1])
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "Yeni Medya FM · Online Radyo");
        Bitmap art = currentArt();
        if (art != null) meta.putBitmap(MediaMetadata.METADATA_KEY_ART, art);
        session.setMetadata(meta.build());
    }

    private Notification buildNotification() {
        boolean active = wantPlaying;
        String[] t = RadioState.split(RadioState.track());
        int s = RadioState.status();
        String sub = s == RadioState.LOADING ? "Bağlanıyor…"
                : s == RadioState.ERROR ? "Bağlantı yok"
                : s == RadioState.PLAYING ? "Canlı yayın" : "Yeni Medya FM";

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
                .setOngoing(active)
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
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIFICATION_ID, n);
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
        if (!wantPlaying) stopEverything();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        wantPlaying = false;
        handler.removeCallbacksAndMessages(null);
        releasePlayer();
        if (noisyRegistered) {
            unregisterReceiver(noisyReceiver);
            noisyRegistered = false;
        }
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
