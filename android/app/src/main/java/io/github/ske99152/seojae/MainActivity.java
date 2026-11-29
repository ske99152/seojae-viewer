package io.github.ske99152.seojae;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

public class MainActivity extends Activity {
    static final String HOME = "https://ske99152.github.io/seojae-viewer/";
    static final int REQ_FILE = 1;
    static MainActivity self;
    WebView web;
    ValueCallback<Uri[]> fileCb;
    volatile boolean volKeys; // 책을 보는 중일 때만 볼륨 키로 쪽을 넘긴다

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        self = this;
        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        web.addJavascriptInterface(new Bridge(), "AndroidApp");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                if (r.getUrl().toString().startsWith(HOME)) return false;
                openExternal(r.getUrl().toString());
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    startActivityForResult(i, REQ_FILE);
                } catch (Exception e) {
                    fileCb = null;
                    return false;
                }
                return true;
            }
        });
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 2);
        }
        web.loadUrl(HOME);
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    // seojae://auth#access_token=...&expires_in=...  (구글 로그인 뒤 브라우저에서 돌아옴)
    void handleIntent(Intent intent) {
        Uri d = intent == null ? null : intent.getData();
        if (d == null || !"seojae".equals(d.getScheme())) return;
        String frag = d.getEncodedFragment();
        if (frag == null) return;
        String token = "", exp = "3600";
        for (String kv : frag.split("&")) {
            if (kv.startsWith("access_token=")) token = kv.substring(13).replaceAll("[^A-Za-z0-9._~-]", "");
            if (kv.startsWith("expires_in=")) exp = kv.substring(11).replaceAll("[^0-9]", "");
        }
        if (exp.isEmpty()) exp = "3600";
        js("window.__gAuth&&__gAuth('" + token + "'," + exp + ")");
    }

    void openExternal(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) { /* 열 수 있는 앱 없음 */ }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req != REQ_FILE || fileCb == null) return;
        Uri[] out = null;
        if (res == RESULT_OK && data != null) {
            ClipData clip = data.getClipData();
            if (clip != null) {
                out = new Uri[clip.getItemCount()];
                for (int i = 0; i < out.length; i++) out[i] = clip.getItemAt(i).getUri();
            } else if (data.getData() != null) {
                out = new Uri[]{data.getData()};
            }
        }
        fileCb.onReceiveValue(out);
        fileCb = null;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (volKeys && (k == KeyEvent.KEYCODE_VOLUME_DOWN || k == KeyEvent.KEYCODE_VOLUME_UP)) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) js("window.appKey&&appKey(" + (k == KeyEvent.KEYCODE_VOLUME_DOWN ? 1 : -1) + ")");
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("(window.appBack?appBack():false)", v -> {
            if (!"true".equals(v)) moveTaskToBack(true);
        });
    }

    @Override
    protected void onDestroy() {
        stopService(new Intent(this, TtsService.class));
        if (self == this) self = null;
        super.onDestroy();
    }

    static void js(String code) {
        MainActivity a = self;
        if (a != null) a.runOnUiThread(() -> a.web.evaluateJavascript(code, null));
    }

    class Bridge {
        @JavascriptInterface
        public void openExternal(String url) {
            if (url != null && url.startsWith("https://")) MainActivity.this.openExternal(url);
        }

        @JavascriptInterface
        public void ttsStart(String title) {
            Intent i = new Intent(MainActivity.this, TtsService.class).putExtra("title", title);
            TtsService.halted = false;
            startForegroundService(i);
        }

        // 문단 사이 쉼을 엔진의 무음으로 낸다 (화면이 꺼지면 웹 쪽 타이머는 늦어진다)
        @JavascriptInterface
        public void ttsSilence(String id, int ms) {
            TtsService.silence(id, ms);
        }

        // min분 뒤 낭독을 멈춘다. motion이면 폰이 움직일 때마다 다시 센다. 0이면 끈다
        @JavascriptInterface
        public void ttsTimer(int min, boolean motion) {
            TtsService.setTimer(min, motion);
        }

        @JavascriptInterface
        public void ttsSpeak(String id, String text, double rate) {
            TtsService.speak(id, text, (float) rate, "", 1f);
        }

        @JavascriptInterface
        public void ttsSpeakV(String id, String text, double rate, String voice) {
            TtsService.speak(id, text, (float) rate, voice == null ? "" : voice, 1f);
        }

        @JavascriptInterface
        public void ttsSpeakP(String id, String text, double rate, String voice, double pitch) {
            TtsService.speak(id, text, (float) rate, voice == null ? "" : voice, (float) pitch);
        }

        // 폰에 깔린 읽기 엔진 목록: [{"p":"패키지","n":"이름"}]
        @JavascriptInterface
        public String ttsEngines() {
            StringBuilder sb = new StringBuilder("[");
            for (ResolveInfo r : getPackageManager().queryIntentServices(new Intent("android.intent.action.TTS_SERVICE"), 0)) {
                if (sb.length() > 1) sb.append(',');
                String name = String.valueOf(r.loadLabel(getPackageManager())).replaceAll("[\\\\\"\\p{Cntrl}]", " ");
                sb.append("{\"p\":\"").append(r.serviceInfo.packageName).append("\",\"n\":\"").append(name).append("\"}");
            }
            return sb.append("]").toString();
        }

        @JavascriptInterface
        public String ttsEngine() {
            return getSharedPreferences("seojae", 0).getString("engine", "");
        }

        @JavascriptInterface
        public void ttsSetEngine(String pkg) {
            getSharedPreferences("seojae", 0).edit().putString("engine", pkg == null ? "" : pkg).apply();
        }

        @JavascriptInterface
        public void setVolumeKeys(boolean on) {
            volKeys = on;
        }

        @JavascriptInterface
        public void ttsStop() {
            TtsService.cancel();
        }

        @JavascriptInterface
        public void ttsEnd() {
            TtsService.cancel();
            stopService(new Intent(MainActivity.this, TtsService.class));
        }
    }
}
