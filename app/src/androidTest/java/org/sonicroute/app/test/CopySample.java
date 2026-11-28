package org.sonicroute.app.test;

import android.app.Activity;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.widget.TextView;

/** Runs in the test APK's own UID. Every sample is synthesized here, with a bounded lifetime. */
public final class CopySample extends ContentProvider {
    private static final String OWNER = "org.sonicroute.app";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable expiry = this::stopSample;
    private AudioTrack sample;

    public static final class Source extends Activity {
        @Override public void onCreate(Bundle state) {
            super.onCreate(state);
            TextView label = new TextView(this);
            label.setText("Synthetic audio source for the SonicRoute local copy test.");
            setContentView(label);
        }
    }

    static AudioTrack play(boolean silence, int policy) {
        return playTone(silence ? 0 : 440, policy);
    }

    static AudioTrack playTone(int frequency, int policy) {
        int rate = 48000;
        short[] pcm = new short[4800];
        if (frequency > 0) {
            for (int i = 0; i < pcm.length; i++) {
                pcm[i] = (short) (1000 * Math.sin(2 * Math.PI * frequency * i / rate));
            }
        }
        AudioTrack track = new AudioTrack.Builder()
            .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).setAllowedCapturePolicy(policy).build())
            .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.length * 2).build();
        try {
            if (track.write(pcm, 0, pcm.length) != pcm.length || track.setLoopPoints(0, pcm.length, -1) != AudioTrack.SUCCESS) {
                throw new IllegalStateException("sample_write_failed");
            }
            track.play();
            return track;
        } catch (RuntimeException e) {
            track.release();
            throw e;
        }
    }

    private synchronized void stopSample() {
        main.removeCallbacks(expiry);
        if (sample != null) { sample.release(); sample = null; }
    }

    @Override public synchronized Bundle call(String method, String arg, Bundle extras) {
        if (!OWNER.equals(getCallingPackage()) || getContext().getPackageManager()
            .checkSignatures(Binder.getCallingUid(), Process.myUid()) != PackageManager.SIGNATURE_MATCH) {
            throw new SecurityException();
        }
        long caller = Binder.clearCallingIdentity();
        try {
            return sampleState(method, arg);
        } finally {
            Binder.restoreCallingIdentity(caller);
        }
    }

    private Bundle sampleState(String method, String arg) {
        switch (method) {
            case "start":
                if (sample != null) throw new IllegalStateException("sample_in_use");
                int policy;
                switch (arg) {
                    case "protected": policy = AudioAttributes.ALLOW_CAPTURE_BY_NONE; break;
                    case "system_only": policy = AudioAttributes.ALLOW_CAPTURE_BY_SYSTEM; break;
                    case "renewal_tone":
                    case "tone":
                    case "silent": policy = AudioAttributes.ALLOW_CAPTURE_BY_ALL; break;
                    default: throw new IllegalArgumentException();
                }
                sample = play("silent".equals(arg), policy);
                main.postDelayed(expiry, "renewal_tone".equals(arg) ? 375_000L : 90_000L);
                break;
            case "read": break;
            case "stop": stopSample(); break;
            default: throw new UnsupportedOperationException();
        }
        Bundle reply = new Bundle();
        reply.putInt("uid", Process.myUid());
        if (sample != null) {
            AudioDeviceInfo device = sample.getRoutedDevice();
            reply.putInt("output", device == null ? 0 : device.getId());
            reply.putInt("head", sample.getPlaybackHeadPosition());
            reply.putInt("session", sample.getAudioSessionId());
            reply.putInt("policy", sample.getAudioAttributes().getAllowedCapturePolicy());
        }
        return reply;
    }

    @Override public boolean onCreate() { return true; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { throw new UnsupportedOperationException(); }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public String getType(Uri u) { return null; }
}
