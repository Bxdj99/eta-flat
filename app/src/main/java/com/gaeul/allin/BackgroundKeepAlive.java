package com.gaeul.allin;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import com.gaeul.allin.json.JSONObject;

/**
 * User-controlled background keep-alive experiments.
 * Audio mode binds a real MediaSession (PLAYING state + Notification.MediaStyle token),
 * yields during phone/VOIP calls, emits ultra-low (-84 dBFS) inaudible micro-dither PCM
 * instead of pure all-zero silence, and uses extended backoff recovery so it does not die permanently.
 */
final class BackgroundKeepAlive {
    private static final String PREFS = "allin_background_experiment";
    private static volatile BackgroundKeepAlive current;
    private final Context context;
    private View overlay;
    private volatile boolean overlayAttached, audioPlaying, mediaSessionActive;
    private boolean closed;
    private final AudioRetryPolicy retryPolicy = new AudioRetryPolicy();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable retry = () -> requestAudioRefresh(true);
    private volatile String overlayError = "", audioError = "", audioPausedReason = "";
    private volatile AudioWorker audio;
    private volatile MediaSession mediaSession;

    BackgroundKeepAlive(Context context) {
        this.context = context;
        current = this;
    }

    static boolean audioEnabled(Context c) {
        return enabled(c, "audio");
    }

    private static boolean enabled(Context c, String key) {
        return c != null && c.getSharedPreferences(PREFS, 0).getBoolean(key, false);
    }

    static boolean setOption(Context c, String option, boolean value) {
        return c != null && ("overlay".equals(option) || "audio".equals(option))
                && c.getSharedPreferences(PREFS, 0).edit().putBoolean(option, value).commit();
    }

    static boolean overlayGranted(Context c) {
        try {
            return Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(c);
        } catch (RuntimeException e) {
            return false;
        }
    }

    static MediaSession.Token activeMediaToken() {
        BackgroundKeepAlive s = current;
        MediaSession session = s == null ? null : s.mediaSession;
        if (s == null || !s.mediaSessionActive || session == null) return null;
        try {
            return session.getSessionToken();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    static JSONObject status(Context c) {
        JSONObject o = new JSONObject();
        BackgroundKeepAlive s = current;
        try {
            o.put("overlayEnabled", enabled(c, "overlay"));
            o.put("audioEnabled", audioEnabled(c));
            o.put("overlayGranted", overlayGranted(c));
            o.put("overlayAttached", s != null && s.overlayAttached);
            o.put("audioPlaying", s != null && s.audioPlaying);
            o.put("mediaSessionActive", s != null && s.mediaSessionActive);
            o.put("audioPausedReason", s == null ? "" : s.audioPausedReason);
            o.put("overlayError", s == null ? "" : s.overlayError);
            o.put("audioError", s == null ? "" : s.audioError);
            o.put("experimental", true);
        } catch (Exception ignored) { }
        return o;
    }

    // All lifecycle methods run on the main thread; each audio worker owns its track.
    void refresh(boolean audioAllowed) {
        refresh(audioAllowed, false);
    }

    void refresh(boolean audioAllowed, boolean fromRetry) {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("main thread required");
        if (enabled(context, "overlay") && overlayGranted(context)) attach();
        else {
            detach();
            overlayError = enabled(context, "overlay") ? "需要授予悬浮窗权限" : "";
        }
        if (audioEnabled(context) && audioAllowed) {
            if (!fromRetry) {
                retryPolicy.onExternalRefresh();
                main.removeCallbacks(retry);
            }
            if (audio == null) {
                audioError = "";
                audioPausedReason = "";
                audio = new AudioWorker();
                audio.start();
            }
        } else {
            retryPolicy.reset();
            main.removeCallbacks(retry);
            stopAudio();
            releaseMediaSession();
            audioPausedReason = "";
            audioError = audioEnabled(context) ? "媒体前台服务未启动" : "";
        }
    }

    private void ensureMediaSession(boolean playing) {
        try {
            if (mediaSession == null) {
                MediaSession session = new MediaSession(context, "AllInGatewayMedia");
                mediaSession = session;
                session.setMetadata(new MediaMetadata.Builder()
                        .putString(MediaMetadata.METADATA_KEY_TITLE, "All In 网关后台保活")
                        .putString(MediaMetadata.METADATA_KEY_ARTIST, "本地 HTTP 网关常驻通道")
                        .build());
                session.setCallback(new MediaSession.Callback() {
                    @Override
                    public void onPlay() {
                        main.post(() -> {
                            if (!closed) requestAudioRefresh(false);
                        });
                    }
                });
            }
            int state = playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED;
            mediaSession.setPlaybackState(new PlaybackState.Builder()
                    .setActions(0L)
                    .setState(state, 0L, playing ? 1.0f : 0.0f)
                    .build());
            mediaSession.setActive(true);
            mediaSessionActive = true;
            GatewayService.mediaSessionChanged(context);
        } catch (RuntimeException ignored) {
            releaseMediaSession();
        }
    }

    private void releaseMediaSession() {
        MediaSession session = mediaSession;
        mediaSession = null;
        mediaSessionActive = false;
        if (session != null) {
            try {
                session.setActive(false);
            } catch (Throwable ignored) { }
            try {
                session.release();
            } catch (Throwable ignored) { }
            GatewayService.mediaSessionChanged(context);
        }
    }

    private void attach() {
        if (overlay != null) return;
        try {
            WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            View v = new View(context);
            // Actual faint pixel, not an entirely transparent background with View alpha.
            v.setBackgroundColor(Color.WHITE);
            WindowManager.LayoutParams p = new WindowManager.LayoutParams(1, 1,
                    Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY : WindowManager.LayoutParams.TYPE_PHONE,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT);
            p.gravity = Gravity.TOP | Gravity.START;
            p.alpha = 0.01f;
            wm.addView(v, p);
            overlay = v;
            overlayAttached = true;
            overlayError = "";
        } catch (RuntimeException e) {
            overlayError = e.getClass().getSimpleName();
            overlayAttached = false;
        }
    }

    private void detach() {
        if (overlay != null) {
            try {
                ((WindowManager) context.getSystemService(Context.WINDOW_SERVICE)).removeViewImmediate(overlay);
            } catch (RuntimeException e) {
                overlayError = e.getClass().getSimpleName();
            } finally {
                overlay = null;
                overlayAttached = false;
            }
        }
    }

    private void stopAudio() {
        if (audio != null) audio.shutdown();
        audioPlaying = false;
    }

    private void requestAudioRefresh(boolean fromRetry) {
        if (!closed) GatewayService.refreshKeepAlive(context, fromRetry);
    }

    void close() {
        closed = true;
        retryPolicy.reset();
        main.removeCallbacks(retry);
        detach();
        stopAudio();
        releaseMediaSession();
        if (current == this) current = null;
    }

    private static boolean isCallOrCommunicationActive(AudioManager am) {
        if (am == null) return false;
        try {
            int mode = am.getMode();
            return mode == AudioManager.MODE_IN_CALL
                    || mode == AudioManager.MODE_IN_COMMUNICATION
                    || mode == AudioManager.MODE_RINGTONE;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static byte[] createInaudibleMicroDitherPcm() {
        // 100 ms mono PCM16 at 8 kHz = 800 samples = 1600 bytes.
        // ±2 amplitude (-84 dBFS) is far below human hearing and speaker noise floor,
        // while keeping HAL/DSP audio pipeline active instead of pure all-zero silence.
        byte[] pcm = new byte[1600];
        for (int i = 0; i < 800; i++) {
            short sample = (short) ((i & 3) == 0 ? 2 : (i & 3) == 2 ? -2 : 0);
            pcm[i * 2] = (byte) (sample & 0xff);
            pcm[i * 2 + 1] = (byte) ((sample >>> 8) & 0xff);
        }
        return pcm;
    }

    private final class AudioWorker extends Thread {
        private volatile boolean stopped;

        AudioWorker() {
            super("allin-mediasession-audio");
            setDaemon(true);
        }

        void shutdown() {
            stopped = true;
            interrupt();
        }

        @Override
        public void run() {
            AudioTrack track = null;
            AudioManager am = null;
            try {
                am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
                int size = AudioTrack.getMinBufferSize(8000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                if (size <= 0) throw new IllegalStateException("unsupported audio format");
                track = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setSampleRate(8000)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build())
                        .setBufferSizeInBytes(Math.max(3200, size))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build();
                if (stopped) return;
                byte[] frame = createInaudibleMicroDitherPcm();
                boolean pausedForCall = false;
                boolean announced = false;
                int loopCounter = 0;
                long next = android.os.SystemClock.elapsedRealtime();

                if (!isCallOrCommunicationActive(am)) {
                    track.play();
                } else {
                    pausedForCall = true;
                    main.post(() -> {
                        if (!stopped && !closed && audio == this) {
                            audioPlaying = false;
                            audioPausedReason = "call";
                        }
                    });
                }

                while (!stopped) {
                    if (pausedForCall || (loopCounter++ % 5) == 0) {
                        boolean inCall = isCallOrCommunicationActive(am);
                        if (inCall && !pausedForCall) {
                            pausedForCall = true;
                            try { track.pause(); track.flush(); } catch (RuntimeException ignored) { }
                            main.post(() -> {
                                if (!stopped && !closed && audio == this) {
                                    audioPlaying = false;
                                    audioPausedReason = "call";
                                    ensureMediaSession(false);
                                }
                            });
                        } else if (!inCall && pausedForCall) {
                            pausedForCall = false;
                            track.play();
                            next = android.os.SystemClock.elapsedRealtime();
                            main.post(() -> {
                                if (!stopped && !closed && audio == this) {
                                    audioPlaying = true;
                                    audioPausedReason = "";
                                    retryPolicy.onCallOrFocusResumed();
                                    ensureMediaSession(true);
                                }
                            });
                        }
                    }

                    if (pausedForCall) {
                        Thread.sleep(1000);
                        continue;
                    }

                    int offset = 0;
                    while (!stopped && offset < frame.length) {
                        int n = track.write(frame, offset, frame.length - offset, AudioTrack.WRITE_NON_BLOCKING);
                        if (n < 0) throw new IllegalStateException("audio write " + n);
                        offset += n;
                        if (n == 0) Thread.sleep(10);
                    }
                    if (stopped) break;
                    if (!announced) {
                        announced = true;
                        main.post(() -> {
                            if (!stopped && !closed && audio == this) {
                                audioPlaying = true;
                                audioPausedReason = "";
                                retryPolicy.onPlaying();
                                ensureMediaSession(true);
                            }
                        });
                    }
                    next += 100;
                    long delay = next - android.os.SystemClock.elapsedRealtime();
                    if (delay > 0) Thread.sleep(delay);
                    else next = android.os.SystemClock.elapsedRealtime();
                }
            } catch (InterruptedException ignored) {
            } catch (RuntimeException e) {
                if (!stopped && current == BackgroundKeepAlive.this) {
                    audioError = e.getClass().getSimpleName();
                }
            } finally {
                if (track != null) {
                    try { track.stop(); } catch (RuntimeException ignored) { }
                    try { track.release(); } catch (RuntimeException ignored) { }
                }
                // An old worker must not overwrite a replacement worker's state.
                main.post(() -> {
                    if (audio != this) return;
                    audioPlaying = false;
                    audio = null;
                    if (closed) {
                        releaseMediaSession();
                        return;
                    }
                    if (stopped) {
                        requestAudioRefresh(false);
                    } else if (audioEnabled(context)) {
                        releaseMediaSession();
                        long delay = retryPolicy.nextDelayWithExtendedMs();
                        main.removeCallbacks(retry);
                        main.postDelayed(retry, delay);
                    } else {
                        releaseMediaSession();
                    }
                });
            }
        }
    }
}
