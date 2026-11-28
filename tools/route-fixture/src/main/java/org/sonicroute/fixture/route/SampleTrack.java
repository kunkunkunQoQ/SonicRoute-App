package org.sonicroute.fixture.route;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

public final class SampleTrack extends Service {
    static final String RENEWAL = "renewal_sample";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable end = this::stopSelf;
    private AudioTrack track;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        boolean renewal = intent != null && intent.getBooleanExtra(RENEWAL, false);
        NotificationManager notices = getSystemService(NotificationManager.class);
        notices.createNotificationChannel(new NotificationChannel("route_sample", "Route sample", NotificationManager.IMPORTANCE_LOW));
        startForeground(1, new Notification.Builder(this, "route_sample").setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(renewal ? "Route renewal test tone" : "Silent route verification sample").build());
        if (track != null) return START_NOT_STICKY;
        try {
            short[] pcm = new short[8000];
            if (renewal) {
                for (int i = 0; i < pcm.length; i++) {
                    pcm[i] = (short) (1000 * Math.sin(2 * Math.PI * 440 * i / 8000));
                }
            }
            track = new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(8000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(pcm.length * 2).setTransferMode(AudioTrack.MODE_STATIC).build();
            if (track.write(pcm, 0, pcm.length) != pcm.length ||
                track.setLoopPoints(0, pcm.length, -1) != AudioTrack.SUCCESS) throw new IllegalStateException();
            track.play();
            main.postDelayed(end, renewal ? 480_000L : 90_000L);
        } catch (RuntimeException unavailable) { stopSelf(); }
        return START_NOT_STICKY;
    }
    @Override public void onDestroy() {
        main.removeCallbacks(end);
        if (track != null) { track.release(); track = null; }
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent ignored) { return null; }
}
