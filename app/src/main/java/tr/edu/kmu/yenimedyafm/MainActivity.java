package tr.edu.kmu.yenimedyafm;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONObject;

import java.io.FileOutputStream;

public class MainActivity extends Activity implements RadioState.Listener {

    private static final int CREAM = 0xFFEFE6D6;
    private static final String PAGE = "file:///android_asset/www/index.html";

    private WebView web;
    private boolean pageReady;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(CREAM);
        web = new WebView(this);
        web.setBackgroundColor(CREAM);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        setupSystemBars(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setTextZoom(100);
        // Sayfa cihazdaki dosyalardan açıldığı için Android dış adreslere istekleri varsayılan olarak engeller.
        // Kapak araması (Apple Music kataloğu) ve Stüdyoya yaz (Google Form) bu izinle çalışır.
        s.setAllowUniversalAccessFromFileURLs(true);

        web.addJavascriptInterface(new Bridge(), "AndroidRadio");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if ("file".equals(uri.getScheme())) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (ActivityNotFoundException ignored) {
                    // açacak uygulama yok
                }
                return true;
            }
        });

        RadioState.addListener(this);
        web.loadUrl(PAGE);
    }

    private void setupSystemBars(View root) {
        getWindow().setStatusBarColor(CREAM);
        getWindow().setNavigationBarColor(CREAM);
        if (Build.VERSION.SDK_INT >= 30) {
            // Kenardan kenara çizim: sistem çubuklarının altında kalan alanı boşlukla telafi ediyoruz.
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets b = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                        | WindowInsets.Type.ime());
                v.setPadding(b.left, b.top, b.right, b.bottom);
                return WindowInsets.CONSUMED;
            });
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                c.setSystemBarsAppearance(light, light);
            }
        } else {
            int flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (Build.VERSION.SDK_INT >= 27) flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            getWindow().getDecorView().setSystemUiVisibility(flags);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        MetadataClient.acquire();
    }

    @Override
    protected void onStop() {
        MetadataClient.release();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        RadioState.removeListener(this);
        if (web != null) {
            web.removeJavascriptInterface("AndroidRadio");
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        // Radyo çalmaya devam etsin diye uygulamayı kapatmak yerine arka plana alıyoruz.
        moveTaskToBack(true);
    }

    // ---------------------------------------------------------------- servis → sayfa

    @Override
    public void onStatusChanged(int status) {
        js("YMFM.onState(" + JSONObject.quote(RadioState.statusName(status)) + ")");
    }

    @Override
    public void onTrackChanged(String rawTitle) {
        js("YMFM.onTrack(" + JSONObject.quote(rawTitle) + ")");
    }

    @Override
    public void onSleepChanged(long endAt) {
        js("YMFM.onSleep && YMFM.onSleep(" + endAt + ")");
    }

    private void js(String code) {
        if (web != null && pageReady) web.evaluateJavascript("window.YMFM && " + code, null);
    }

    private void sendToService(String action) {
        Intent i = new Intent(this, RadioService.class).setAction(action);
        startForegroundService(i);
    }

    private void askNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < 33) return;
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return;
        SharedPreferences p = getSharedPreferences("ymfm", MODE_PRIVATE);
        if (p.getBoolean("askedNotif", false)) return;
        p.edit().putBoolean("askedNotif", true).apply();
        requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 1);
    }

    // ---------------------------------------------------------------- sayfa → uygulama

    private final class Bridge {

        @JavascriptInterface
        public void play() {
            runOnUiThread(() -> {
                askNotificationPermissionOnce();
                sendToService(RadioService.ACTION_PLAY);
            });
        }

        @JavascriptInterface
        public void pause() {
            runOnUiThread(() -> sendToService(RadioService.ACTION_PAUSE));
        }

        /** Uyku zamanlayıcısı: dakika > 0 kurar (radyo kapalıysa çalmaya da başlar), 0 iptal eder. */
        @JavascriptInterface
        public void setSleep(int minutes) {
            final int m = Math.max(0, Math.min(24 * 60, minutes));
            runOnUiThread(() -> {
                if (m > 0) askNotificationPermissionOnce();
                else if (RadioState.sleepEnd() == 0L) return; // kapatılacak bir şey yok, servisi uyandırma
                Intent i = new Intent(MainActivity.this, RadioService.class)
                        .setAction(RadioService.ACTION_SLEEP)
                        .putExtra(RadioService.EXTRA_MINUTES, m);
                startForegroundService(i);
            });
        }

        @JavascriptInterface
        public void setVolume(float v) {
            RadioState.volume = Math.max(0f, Math.min(1f, v));
            runOnUiThread(RadioService::applyVolume);
        }

        @JavascriptInterface
        public void share(String text) {
            runOnUiThread(() -> {
                Intent send = new Intent(Intent.ACTION_SEND)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_SUBJECT, "Yeni Medya FM")
                        .putExtra(Intent.EXTRA_TEXT, text);
                startActivity(Intent.createChooser(send, "Paylaş"));
            });
        }

        @JavascriptInterface
        public void setArtwork(String url) {
            runOnUiThread(() -> RadioService.applyArtwork(url));
        }

        @JavascriptInterface
        public void openUrl(String url) {
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                } catch (ActivityNotFoundException ignored) {
                    // açacak uygulama yok
                }
            });
        }

        @JavascriptInterface
        public void copy(String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Yeni Medya FM", text));
            });
        }

        @JavascriptInterface
        public void shareImage(String base64Png, String text) {
            try {
                byte[] png = Base64.decode(base64Png, Base64.DEFAULT);
                try (FileOutputStream out = new FileOutputStream(ShareProvider.file(MainActivity.this))) {
                    out.write(png);
                }
            } catch (Exception e) {
                share(text);
                return;
            }
            runOnUiThread(() -> {
                Uri uri = ShareProvider.uri();
                Intent send = new Intent(Intent.ACTION_SEND)
                        .setType("image/png")
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .putExtra(Intent.EXTRA_TEXT, text)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                send.setClipData(ClipData.newRawUri("Yeni Medya FM", uri));
                Intent chooser = Intent.createChooser(send, "Görseli paylaş");
                chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(chooser);
            });
        }

        @JavascriptInterface
        public String getState() {
            try {
                return new JSONObject()
                        .put("status", RadioState.statusName(RadioState.status()))
                        .put("track", RadioState.track())
                        .put("sleepEnd", RadioState.sleepEnd())
                        .toString();
            } catch (Exception e) {
                return "{}";
            }
        }
    }
}
