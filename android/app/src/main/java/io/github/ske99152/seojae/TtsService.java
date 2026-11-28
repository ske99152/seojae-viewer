package io.github.ske99152.seojae;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;

import java.util.Locale;

/** 화면이 꺼져도 계속 읽도록 포그라운드 서비스에서 기기 TTS(삼성 TTS 우선)를 돌린다. */
public class TtsService extends Service implements TextToSpeech.OnInitListener {
    static final String SAMSUNG = "com.samsung.SMT";
    static TtsService self;
    static String[] pending; // 서비스/엔진 준비 전에 들어온 요청 {id, text, rate, voice, pitch}
    String curVoice = "";

    TextToSpeech tts;
    boolean ready, triedDefault;
    PowerManager.WakeLock wake;

    static synchronized void speak(String id, String text, float rate, String voice, float pitch) {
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
        if (tts != null) tts.shutdown();
        if (wake.isHeld()) wake.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
