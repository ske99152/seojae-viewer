package io.github.ske99152.seojae;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;

import java.util.Locale;

/** 화면이 꺼져도 계속 읽도록 포그라운드 서비스에서 기기 TTS(삼성 TTS 우선)를 돌린다. */
public class TtsService extends Service implements TextToSpeech.OnInitListener, SensorEventListener {
    static final String SAMSUNG = "com.samsung.SMT";
    static TtsService self;
    static String[] pending; // 서비스/엔진 준비 전에 들어온 요청 {id, text, rate, voice, pitch}
    String curVoice = "";

    TextToSpeech tts;
    boolean ready, triedDefault;
    PowerManager.WakeLock wake;

    // 타이머: 서비스가 멈췄다 다시 켜져도(일시정지 → 이어 듣기) 설정은 남고, 켜질 때 처음부터 다시 센다
    static volatile int timerMin;
    static volatile boolean timerMotion;
    static volatile boolean halted; // 타이머가 끝난 뒤에는 화면(웹)이 멈출 때까지 새 낭독 요청을 받지 않는다
    static final Handler main = new Handler(Looper.getMainLooper());
    static final Runnable expire = () -> {
        halted = true;
        timerMin = 0;
        TtsService s = self;
        if (s != null) {
            s.unwatch();
            if (s.ready) s.tts.stop();
        }
        MainActivity.js("window.__ttsTimerEnd&&__ttsTimerEnd()");
    };
    final float[] grav = new float[3];
    boolean watching, gravSet;
    long lastMove;

    static void setTimer(int min, boolean motion) {
        timerMin = min;
        timerMotion = motion;
        main.post(TtsService::arm);
    }

    static void arm() {
        main.removeCallbacks(expire);
        TtsService s = self;
        if (s != null) s.unwatch();
        if (timerMin <= 0 || s == null) return;
        main.postDelayed(expire, timerMin * 60000L);
        if (timerMotion) s.watch();
    }

    void watch() {
        SensorManager sm = (SensorManager) getSystemService(SENSOR_SERVICE);
        Sensor acc = sm == null ? null : sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (acc == null) return;
        gravSet = false;
        watching = sm.registerListener(this, acc, SensorManager.SENSOR_DELAY_NORMAL);
    }

    void unwatch() {
        if (!watching) return;
        watching = false;
        ((SensorManager) getSystemService(SENSOR_SERVICE)).unregisterListener(this);
    }

    // 중력을 뺀 흔들림이 1m/s²를 넘으면 움직인 것으로 보고 타이머를 처음부터 다시 센다 (5초에 한 번까지만)
    @Override
    public void onSensorChanged(SensorEvent e) {
        if (!gravSet) {
            System.arraycopy(e.values, 0, grav, 0, 3);
            gravSet = true;
            return;
        }
        double d = 0;
        for (int i = 0; i < 3; i++) {
            grav[i] = 0.9f * grav[i] + 0.1f * e.values[i];
            float v = e.values[i] - grav[i];
            d += v * v;
        }
        long now = System.currentTimeMillis();
        if (d > 1.0 && now - lastMove > 5000 && timerMin > 0) {
            lastMove = now;
            main.removeCallbacks(expire);
            main.postDelayed(expire, timerMin * 60000L);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    static synchronized void silence(String id, int ms) {
        if (halted) return;
        TtsService s = self;
        if (s != null && s.ready && ms > 0) s.tts.playSilentUtterance(ms, TextToSpeech.QUEUE_FLUSH, id);
        else done(id);
    }

    static synchronized void speak(String id, String text, float rate, String voice, float pitch) {
        if (halted) return;
        TtsService s = self;
        if (s != null && s.ready) s.doSpeak(id, text, rate, voice, pitch);
        else pending = new String[]{id, text, String.valueOf(rate), voice, String.valueOf(pitch)};
    }

    static synchronized void cancel() {
        pending = null;
        TtsService s = self;
        if (s != null && s.ready) s.tts.stop();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        self = this;
        wake = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "seojae:tts");
        wake.acquire(6 * 60 * 60 * 1000L);
        // 사용자가 고른 엔진 → 없으면 삼성 TTS → 그것도 없으면 폰 기본 엔진
        String engine = getSharedPreferences("seojae", 0).getString("engine", "");
        if (engine.isEmpty()) engine = SAMSUNG;
        boolean has;
        try {
            getPackageManager().getPackageInfo(engine, 0);
            has = true;
        } catch (Exception e) {
            has = false;
        }
        triedDefault = !has;
        tts = has ? new TextToSpeech(this, this, engine) : new TextToSpeech(this, this);
        main.post(TtsService::arm);
    }

    @Override
    public void onInit(int status) {
        if (status != TextToSpeech.SUCCESS) {
            if (!triedDefault) {
                triedDefault = true;
                tts = new TextToSpeech(this, this);
            }
            return;
        }
        tts.setLanguage(Locale.KOREAN);
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String id) { }
            @Override public void onDone(String id) { done(id); }
            @Override public void onError(String id) { done(id); }
            @Override public void onStop(String id, boolean interrupted) { done(id); }
        });
        synchronized (TtsService.class) {
            ready = true;
            if (pending != null) {
                String[] p = pending;
                pending = null;
                doSpeak(p[0], p[1], Float.parseFloat(p[2]), p[3], Float.parseFloat(p[4]));
            }
        }
        sendVoices();
    }

    // 한국어 음성 목록을 화면(웹)으로 보낸다
    void sendVoices() {
        StringBuilder sb = new StringBuilder("[");
        try {
            for (Voice v : tts.getVoices()) {
                if (!"ko".equals(v.getLocale().getLanguage())) continue;
                if (sb.length() > 1) sb.append(',');
                sb.append("{n:'").append(v.getName().replaceAll("[^A-Za-z0-9_#.-]", "")).append("',net:").append(v.isNetworkConnectionRequired()).append('}');
            }
        } catch (Exception e) { /* 음성 목록을 주지 않는 엔진 */ }
        MainActivity.js("window.__ttsVoices&&__ttsVoices(" + sb.append("]") + ")");
    }

    void doSpeak(String id, String text, float rate, String voice, float pitch) {
        if (!voice.equals(curVoice)) {
            curVoice = voice;
            try {
                if (voice.isEmpty()) tts.setLanguage(Locale.KOREAN);
                else for (Voice v : tts.getVoices()) if (v.getName().equals(voice)) { tts.setVoice(v); break; }
            } catch (Exception e) { /* 기본 음성으로 계속 */ }
        }
        tts.setSpeechRate(rate);
        tts.setPitch(pitch);
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, new Bundle(), id);
    }

    static void done(String id) {
        MainActivity.js("window.__ttsDone&&__ttsDone('" + id.replaceAll("[^A-Za-z0-9]", "") + "')");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String title = intent == null ? null : intent.getStringExtra("title");
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("tts", "듣기", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "tts")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("서재 뷰어가 읽는 중")
                .setContentText(title == null ? "" : title)
                .setContentIntent(open)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        else startForeground(1, n);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        synchronized (TtsService.class) {
            ready = false;
            if (self == this) self = null;
        }
        main.removeCallbacks(expire);
        unwatch();
        if (tts != null) tts.shutdown();
        if (wake.isHeld()) wake.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
