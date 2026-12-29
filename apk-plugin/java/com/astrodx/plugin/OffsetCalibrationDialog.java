package com.astrodx.plugin;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Pro Audio + Visual Offset Calibration Wizard for AstroDX.
 *
 * Sign convention verified directly from AstroDX localization & Judgement settings:
 *   - music_offset (seconds):   "如果 Late 较多请提高，Early 较多请降低"
 *     => music_offset_sec = trimmedMedian(tapTime - idealBeatTime)
 *   - judgment_offset (seconds): "如果 Late 较多请提高，Early 较多请降低"
 *     => judgment_offset_sec = trimmedMedian(tapTime - idealVisualHitTime)
 *
 * 3 Steps:
 *   Step 1: Audio Calibration  (120 BPM low-latency 48kHz PCM AudioTrack metronome, eyes-free)
 *   Step 2: Visual Calibration (Muted, 60/120fps Choreographer maimai expanding ring hit test)
 *   Step 3: Live Sync Verify   (Both audio + visual with calibrated offsets applied + ±5ms fine-tune + Save)
 */
public final class OffsetCalibrationDialog {
    private static final String TAG = "AstroDXPlugin";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static final int SAMPLE_RATE = 48000;
    private static final double BEAT_PERIOD_MS = 500.0; // Exact 120 BPM (500ms/beat)
    private static final int WARMUP_TAPS = 2;
    private static final int TARGET_TAPS = 14;

    private static volatile View sSettingsFloatingBtn;
    private static volatile Dialog sDialog;

    /**
     * Shows or hides a clean unobtrusive "⏱ 延迟校准向导" pill button ONLY while SettingsScreen is active.
     */
    public static void setSettingsOverlayVisible(final boolean visible) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                Activity act = WebViewSessionEngine.getUnityActivity();
                if (act == null || act.isFinishing()) return;
                ViewGroup decor = (ViewGroup) act.getWindow().getDecorView();
                if (visible) {
                    if (sSettingsFloatingBtn == null || sSettingsFloatingBtn.getParent() == null) {
                        Button btn = new Button(act);
                        btn.setText("⏱ 延迟校准向导");
                        btn.setAllCaps(false);
                        btn.setTextColor(Color.WHITE);
                        btn.setTypeface(null, Typeface.BOLD);
                        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                        btn.setPadding(dp(act, 14), dp(act, 6), dp(act, 14), dp(act, 6));
                        btn.setMinWidth(0);
                        btn.setMinimumWidth(0);
                        btn.setMinHeight(0);
                        btn.setMinimumHeight(dp(act, 36));
                        GradientDrawable gd = new GradientDrawable();
                        gd.setColor(Color.parseColor("#E61D4ED8"));
                        gd.setCornerRadius(dp(act, 18));
                        gd.setStroke(dp(act, 1), Color.parseColor("#60A5FA"));
                        btn.setBackground(gd);
                        btn.setOnClickListener(new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                float[] cur = SpacePluginBridge.nativeGetCurrentOffsets();
                                float curMusicMs = (cur != null && cur.length >= 1) ? (cur[0] * 1000f) : 0f;
                                float curJudgeMs = (cur != null && cur.length >= 2) ? (cur[1] * 1000f) : 0f;
                                showWizard(curMusicMs, curJudgeMs);
                            }
                        });
                        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        lp.gravity = Gravity.BOTTOM | Gravity.START;
                        lp.leftMargin = dp(act, 22);
                        lp.bottomMargin = dp(act, 48);
                        decor.addView(btn, lp);
                        sSettingsFloatingBtn = btn;
                    }
                    sSettingsFloatingBtn.setVisibility(View.VISIBLE);
                } else {
                    if (sSettingsFloatingBtn != null) {
                        sSettingsFloatingBtn.setVisibility(View.GONE);
                    }
                }
            }
        });
    }

    public static void showWizard(final float initialMusicMs, final float initialJudgeMs) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                Activity act = WebViewSessionEngine.getUnityActivity();
                if (act == null || act.isFinishing()) return;
                if (sDialog != null && sDialog.isShowing()) {
                    try {
                        sDialog.dismiss();
                    } catch (Throwable ignored) {
                    }
                }
                WizardController ctrl = new WizardController(act, initialMusicMs, initialJudgeMs);
                sDialog = ctrl.dialog;
                ctrl.start();
            }
        });
    }

    private static int dp(Context ctx, int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics()));
    }

    private static GradientDrawable pillBg(Context ctx, int fill, int stroke) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setCornerRadius(dp(ctx, 8));
        if (stroke != 0) gd.setStroke(dp(ctx, 1), stroke);
        return gd;
    }

    private static Button makeBtn(Context ctx, String text, int fill, View.OnClickListener l) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTypeface(null, Typeface.BOLD);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setPadding(dp(ctx, 12), dp(ctx, 4), dp(ctx, 12), dp(ctx, 4));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(dp(ctx, 34));
        b.setBackground(pillBg(ctx, fill, 0));
        b.setOnClickListener(l);
        return b;
    }

    /**
     * Synthesizes a 4-beat (2.0s @ 120 BPM) 48kHz stereo PCM16 metronome loop.
     * Beat 0: sharp 1320Hz woodblock ping (18ms); Beats 1-3: crisp 880Hz tick (15ms).
     */
    private static short[] buildMetronomeLoopPcm() {
        int framesPerBeat = (int) Math.round(SAMPLE_RATE * (BEAT_PERIOD_MS / 1000.0)); // 24000
        int totalFrames = framesPerBeat * 4;
        short[] pcm = new short[totalFrames * 2]; // stereo
        for (int b = 0; b < 4; b++) {
            double freq = (b == 0) ? 1320.0 : 880.0;
            int clickFrames = (b == 0) ? 900 : 720; // ~18ms / 15ms
            int start = b * framesPerBeat;
            for (int i = 0; i < clickFrames; i++) {
                double t = i / (double) SAMPLE_RATE;
                double env = Math.exp(-t * 220.0);
                // Fast 0.5ms attack to avoid DC thump while keeping razor-sharp transient
                if (i < 24) env *= (i / 24.0);
                double wave = Math.sin(2.0 * Math.PI * freq * t)
                        + 0.35 * Math.sin(2.0 * Math.PI * (freq * 2.0) * t);
                short sample = (short) Math.max(-32000, Math.min(32000, Math.round(wave * env * 22000.0)));
                int idx = (start + i) * 2;
                pcm[idx] = sample;
                pcm[idx + 1] = sample;
            }
        }
        return pcm;
    }

    private static final class WizardController implements Choreographer.FrameCallback {
        final Activity act;
        final Dialog dialog;

        // 0 = Audio Offset, 1 = Visual Offset, 2 = Sync Verify & Apply
        int step = 0;
        float audioOffsetMs;
        float visualOffsetMs;
        final float origAudioMs;
        final float origVisualMs;

        final List<Double> rawTapsMs = new ArrayList<>();
        double lastTapErrorMs = 0.0;
        long lastTapFlashMs = 0L;
        boolean hasLastTap = false;

        // AudioTrack metronome state
        private AudioTrack audioTrack;
        private Thread audioThread;
        private volatile boolean running = false;
        private volatile boolean audioEnabled = true;
        private volatile long anchorNano = 0L;
        private volatile long visualStartNano = 0L;

        // UI references
        final Button tabAudio, tabVisual, tabVerify;
        final TextView currentInfoTv, hintTv, statsTv;
        final LinearLayout fineTuneBar;
        final TextView audioValTv, visualValTv;
        final CalibrationCanvas canvasView;

        WizardController(Activity act, float initAudioMs, float initVisualMs) {
            this.act = act;
            this.origAudioMs = initAudioMs;
            this.origVisualMs = initVisualMs;
            this.audioOffsetMs = initAudioMs;
            this.visualOffsetMs = initVisualMs;

            dialog = new Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
            dialog.setOwnerActivity(act);
            dialog.setCancelable(true);
            Window w = dialog.getWindow();
            if (w != null) {
                w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            }

            LinearLayout root = new LinearLayout(act);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(Color.parseColor("#0B101B"));
            root.setPadding(dp(act, 16), dp(act, 10), dp(act, 16), dp(act, 10));

            // --- TOP HEADER ---
            LinearLayout top = new LinearLayout(act);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            top.setPadding(0, 0, 0, dp(act, 8));

            TextView title = new TextView(act);
            title.setText("⏱ AstroDX 音画延迟校准向导");
            title.setTextColor(Color.WHITE);
            title.setTypeface(null, Typeface.BOLD);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            top.addView(title);

            currentInfoTv = new TextView(act);
            currentInfoTv.setTextColor(Color.parseColor("#93C5FD"));
            currentInfoTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            currentInfoTv.setPadding(dp(act, 14), 0, dp(act, 10), 0);
            currentInfoTv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
            top.addView(currentInfoTv);

            tabAudio = makeBtn(act, "① 音频延迟", Color.parseColor("#2563EB"), new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    switchStep(0);
                }
            });
            tabVisual = makeBtn(act, "② 视觉延迟", Color.parseColor("#1E293B"), new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    switchStep(1);
                }
            });
            tabVerify = makeBtn(act, "③ 复测 & 应用", Color.parseColor("#1E293B"), new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    switchStep(2);
                }
            });
            Button closeBtn = makeBtn(act, "✕ 关闭", Color.parseColor("#475569"), new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    stopAndDismiss();
                }
            });

            for (Button b : new Button[]{tabAudio, tabVisual, tabVerify, closeBtn}) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, dp(act, 34));
                lp.leftMargin = dp(act, 6);
                b.setLayoutParams(lp);
                top.addView(b);
            }
            root.addView(top);

            // --- INSTRUCTION BANNER ---
            hintTv = new TextView(act);
            hintTv.setTextColor(Color.parseColor("#E2E8F0"));
            hintTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            hintTv.setPadding(dp(act, 12), dp(act, 6), dp(act, 12), dp(act, 6));
            hintTv.setBackground(pillBg(act, Color.parseColor("#151F33"), Color.parseColor("#293B5E")));
            root.addView(hintTv);

            // --- INTERACTIVE CALIBRATION CANVAS ---
            canvasView = new CalibrationCanvas(act, this);
            LinearLayout.LayoutParams cvLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
            cvLp.topMargin = dp(act, 8);
            cvLp.bottomMargin = dp(act, 8);
            canvasView.setLayoutParams(cvLp);
            root.addView(canvasView);

            // --- FINE-TUNE BAR (visible in Step 3) ---
            fineTuneBar = new LinearLayout(act);
            fineTuneBar.setOrientation(LinearLayout.HORIZONTAL);
            fineTuneBar.setGravity(Gravity.CENTER_VERTICAL);
            fineTuneBar.setBackground(pillBg(act, Color.parseColor("#141E30"), Color.parseColor("#273A5C")));
            fineTuneBar.setPadding(dp(act, 10), dp(act, 6), dp(act, 10), dp(act, 6));
            LinearLayout.LayoutParams ftLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ftLp.bottomMargin = dp(act, 6);
            fineTuneBar.setLayoutParams(ftLp);

            audioValTv = new TextView(act);
            audioValTv.setTextColor(Color.parseColor("#60A5FA"));
            audioValTv.setTypeface(null, Typeface.BOLD);
            audioValTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);

            visualValTv = new TextView(act);
            visualValTv.setTextColor(Color.parseColor("#C084FC"));
            visualValTv.setTypeface(null, Typeface.BOLD);
            visualValTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);

            buildFineTuneGroup(fineTuneBar, audioValTv, true);
            View spacer = new View(act);
            spacer.setLayoutParams(new LinearLayout.LayoutParams(dp(act, 18), 1));
            fineTuneBar.addView(spacer);
            buildFineTuneGroup(fineTuneBar, visualValTv, false);
            root.addView(fineTuneBar);

            // --- BOTTOM STATS & ACTION BAR ---
            LinearLayout bottom = new LinearLayout(act);
            bottom.setOrientation(LinearLayout.HORIZONTAL);
            bottom.setGravity(Gravity.CENTER_VERTICAL);

            statsTv = new TextView(act);
            statsTv.setTextColor(Color.parseColor("#CBD5E1"));
            statsTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            statsTv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
            bottom.addView(statsTv);

            Button resetBtn = makeBtn(act, "重置本步", Color.parseColor("#334155"), new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    rawTapsMs.clear();
                    hasLastTap = false;
                    updateLabels();
                }
            });
            Button nextOrApplyBtn = makeBtn(act, "✓ 应用并保存到 AstroDX", Color.parseColor("#16A34A"), new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    float aSec = Math.round(audioOffsetMs) / 1000.0f;
                    float vSec = Math.round(visualOffsetMs) / 1000.0f;
                    SpacePluginBridge.nativeApplyOffsets(aSec, vSec);
                    WebViewSessionEngine.showToast(String.format(Locale.US,
                            "✓ 已保存延迟：音频 %+.0fms (%.3fs) / 判定 %+.0fms (%.3fs)",
                            audioOffsetMs, aSec, visualOffsetMs, vSec));
                    stopAndDismiss();
                }
            });
            LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(act, 38));
            rbLp.rightMargin = dp(act, 8);
            resetBtn.setLayoutParams(rbLp);
            nextOrApplyBtn.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(act, 38)));

            bottom.addView(resetBtn);
            bottom.addView(nextOrApplyBtn);
            root.addView(bottom);

            dialog.setContentView(root);
            dialog.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
                @Override
                public void onDismiss(android.content.DialogInterface d) {
                    stopEngine();
                }
            });

            switchStep(0);
        }

        private void buildFineTuneGroup(LinearLayout parent, TextView labelTv, final boolean isAudio) {
            labelTv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
            parent.addView(labelTv);
            int[] deltas = {-10, -5, +5, +10};
            for (final int d : deltas) {
                Button b = makeBtn(act, (d > 0 ? "+" : "") + d, Color.parseColor("#24324D"), new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (isAudio) audioOffsetMs = clamp(audioOffsetMs + d, -400f, 400f);
                        else visualOffsetMs = clamp(visualOffsetMs + d, -400f, 400f);
                        rawTapsMs.clear();
                        updateLabels();
                    }
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(act, 30));
                lp.leftMargin = dp(act, 4);
                b.setLayoutParams(lp);
                parent.addView(b);
            }
        }

        void start() {
            running = true;
            visualStartNano = System.nanoTime();
            startAudioMetronome();
            Choreographer.getInstance().postFrameCallback(this);
            dialog.show();
        }

        void stopAndDismiss() {
            stopEngine();
            try {
                dialog.dismiss();
            } catch (Throwable ignored) {
            }
        }

        private void stopEngine() {
            running = false;
            Choreographer.getInstance().removeFrameCallback(this);
            if (audioTrack != null) {
                try {
                    audioTrack.pause();
                    audioTrack.flush();
                    audioTrack.stop();
                    audioTrack.release();
                } catch (Throwable ignored) {
                }
                audioTrack = null;
            }
        }

        private void startAudioMetronome() {
            final short[] loopPcm = buildMetronomeLoopPcm();
            final int minBuf = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            final int bufBytes = Math.max(minBuf, 4096);

            try {
                AudioTrack.Builder builder = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_GAME)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setSampleRate(SAMPLE_RATE)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                .build())
                        .setBufferSizeInBytes(bufBytes)
                        .setTransferMode(AudioTrack.MODE_STREAM);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
                }
                audioTrack = builder.build();
                audioTrack.play();
                anchorNano = System.nanoTime();
            } catch (Throwable t) {
                Log.e(TAG, "AudioTrack init failed", t);
                return;
            }

            audioThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    short[] silent = new short[1024];
                    int offsetShorts = 0;
                    int chunkShorts = 1024; // 512 stereo frames = 10.67ms chunks
                    while (running && audioTrack != null) {
                        try {
                            int remaining = loopPcm.length - offsetShorts;
                            int toWrite = Math.min(chunkShorts, remaining);
                            if (audioEnabled) {
                                audioTrack.write(loopPcm, offsetShorts, toWrite);
                            } else {
                                audioTrack.write(silent, 0, toWrite);
                            }
                            offsetShorts = (offsetShorts + toWrite) % loopPcm.length;
                        } catch (Throwable t) {
                            break;
                        }
                    }
                }
            }, "AdxCalibMetronome");
            audioThread.setPriority(Thread.MAX_PRIORITY);
            audioThread.start();
        }

        /**
         * Returns the continuous stream elapsed time in milliseconds using AudioTrack playback head
         * interpolated smoothly with System.nanoTime().
         */
        double getStreamTimeMs(long nowNano) {
            AudioTrack at = audioTrack;
            if (at != null) {
                long headFrames = at.getPlaybackHeadPosition() & 0xFFFFFFFFL;
                if (headFrames > 0) {
                    double headMs = (headFrames * 1000.0) / SAMPLE_RATE;
                    // Re-anchor smoothly to eliminate jitter between hardware buffer updates
                    long expectedAnchor = nowNano - (long) (headMs * 1_000_000.0);
                    if (Math.abs(expectedAnchor - anchorNano) > 25_000_000L) {
                        anchorNano = expectedAnchor;
                    } else {
                        anchorNano = (long) (anchorNano * 0.92 + expectedAnchor * 0.08);
                    }
                    return (nowNano - anchorNano) / 1_000_000.0;
                }
            }
            return (nowNano - visualStartNano) / 1_000_000.0;
        }

        void switchStep(int newStep) {
            this.step = newStep;
            this.rawTapsMs.clear();
            this.hasLastTap = false;
            this.audioEnabled = (newStep != 1); // Step 2 (Visual) is strictly MUTED!

            tabAudio.setBackground(pillBg(act, newStep == 0 ? Color.parseColor("#2563EB") : Color.parseColor("#1E293B"), 0));
            tabVisual.setBackground(pillBg(act, newStep == 1 ? Color.parseColor("#7C3AED") : Color.parseColor("#1E293B"), 0));
            tabVerify.setBackground(pillBg(act, newStep == 2 ? Color.parseColor("#059669") : Color.parseColor("#1E293B"), 0));
            fineTuneBar.setVisibility(newStep == 2 ? View.VISIBLE : View.GONE);

            if (newStep == 0) {
                hintTv.setText("① 音频延迟（音押）：请闭眼或专注听 120 BPM 滴答节拍，跟着声音节奏点击下方任意区域（建议敲 10~14 次，前 2 次热身自动丢弃）");
            } else if (newStep == 1) {
                hintTv.setText("② 视觉延迟（目押）：当前已静音！请盯着扩散光环，在光环刚好重合外圈白线的瞬间点击屏幕（建议敲 10~14 次）");
            } else {
                hintTv.setText("③ 音画实战复测：已套用当前校准值！边听节拍边看圆环敲击验证误差是否归零，可用下方 ±5ms 微调，满意后点右下角【应用并保存】");
            }
            updateLabels();
        }

        void onUserTap(long tapNano) {
            double streamMs = getStreamTimeMs(tapNano);
            double refMs = streamMs;
            if (step == 2) {
                // In Step 3 (Verify), apply calibrated audioOffsetMs to evaluate residual error!
                refMs = streamMs - audioOffsetMs;
            }
            // Nearest beat phase error in [-250, +250] ms (+ means LATE, - means EARLY)
            double phase = ((refMs % BEAT_PERIOD_MS) + BEAT_PERIOD_MS) % BEAT_PERIOD_MS;
            double errMs = (phase <= BEAT_PERIOD_MS / 2.0) ? phase : (phase - BEAT_PERIOD_MS);

            rawTapsMs.add(errMs);
            lastTapErrorMs = errMs;
            lastTapFlashMs = System.currentTimeMillis();
            hasLastTap = true;

            if (rawTapsMs.size() > WARMUP_TAPS) {
                double est = computeTrimmedMean(rawTapsMs.subList(WARMUP_TAPS, rawTapsMs.size()));
                if (step == 0) {
                    audioOffsetMs = clamp((float) est, -400f, 400f);
                } else if (step == 1) {
                    visualOffsetMs = clamp((float) est, -400f, 400f);
                }
            }
            updateLabels();
        }

        static double computeTrimmedMean(List<Double> samples) {
            if (samples.isEmpty()) return 0.0;
            List<Double> sorted = new ArrayList<>(samples);
            Collections.sort(sorted);
            int n = sorted.size();
            int trim = (n >= 6) ? (n / 6) : 0;
            double sum = 0.0;
            int cnt = 0;
            for (int i = trim; i < n - trim; i++) {
                sum += sorted.get(i);
                cnt++;
            }
            return cnt > 0 ? (sum / cnt) : sorted.get(n / 2);
        }

        static double computeStdDev(List<Double> samples, double mean) {
            if (samples.size() < 2) return 0.0;
            double s = 0.0;
            for (double v : samples) {
                double d = v - mean;
                s += d * d;
            }
            return Math.sqrt(s / samples.size());
        }

        void updateLabels() {
            currentInfoTv.setText(String.format(Locale.US,
                    "原设置: 音频 %+.0fms / 判定 %+.0fms  →  校准值: 音频 %+.0fms / 判定 %+.0fms",
                    origAudioMs, origVisualMs, audioOffsetMs, visualOffsetMs));
            audioValTv.setText(String.format(Locale.US, "音频延迟: %+.0f ms (%.3fs)", audioOffsetMs, audioOffsetMs / 1000f));
            visualValTv.setText(String.format(Locale.US, "判定延迟: %+.0f ms (%.3fs)", visualOffsetMs, visualOffsetMs / 1000f));

            int valid = Math.max(0, rawTapsMs.size() - WARMUP_TAPS);
            if (valid == 0) {
                statsTv.setText(String.format(Locale.US, "已敲击 %d 次（前 %d 次热身）| 点击上方区域开始测试",
                        rawTapsMs.size(), WARMUP_TAPS));
            } else {
                List<Double> sub = rawTapsMs.subList(WARMUP_TAPS, rawTapsMs.size());
                double mean = computeTrimmedMean(sub);
                double sd = computeStdDev(sub, mean);
                if (step == 0) {
                    statsTv.setText(String.format(Locale.US,
                            "有效采样 %d/%d | 建议音频延迟: %+.0f ms (%.3fs) | 稳定度 σ=%.1fms",
                            valid, TARGET_TAPS - WARMUP_TAPS, audioOffsetMs, audioOffsetMs / 1000f, sd));
                } else if (step == 1) {
                    statsTv.setText(String.format(Locale.US,
                            "有效采样 %d/%d | 建议判定延迟: %+.0f ms (%.3fs) | 稳定度 σ=%.1fms",
                            valid, TARGET_TAPS - WARMUP_TAPS, visualOffsetMs, visualOffsetMs / 1000f, sd));
                } else {
                    statsTv.setText(String.format(Locale.US,
                            "复测采样 %d 次 | 当前残余误差: %+.1f ms (越接近 0ms 越准) | σ=%.1fms",
                            valid, mean, sd));
                }
            }
        }

        private static float clamp(float v, float lo, float hi) {
            return Math.max(lo, Math.min(hi, v));
        }

        @Override
        public void doFrame(long frameTimeNanos) {
            if (!running) return;
            canvasView.invalidate();
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    /**
     * Smooth 60/120fps custom calibration canvas:
     * - Draws maimai-style outer judgement ring + approaching visual ring (Steps 2 & 3)
     * - Draws live timing scatter bar (-150ms EARLY ... 0 PERFECT ... +150ms LATE)
     * - Captures ACTION_DOWN immediately for lowest possible touch latency
     */
    private static final class CalibrationCanvas extends View {
        private final WizardController ctrl;
        private final Paint ringOuter = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringApproach = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint flashPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textBig = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textSmall = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint barBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        CalibrationCanvas(Context ctx, WizardController ctrl) {
            super(ctx);
            this.ctrl = ctrl;

            ringOuter.setStyle(Paint.Style.STROKE);
            ringOuter.setStrokeWidth(dp(ctx, 4));
            ringOuter.setColor(Color.parseColor("#CBD5E1"));

            ringApproach.setStyle(Paint.Style.STROKE);
            ringApproach.setStrokeWidth(dp(ctx, 6));
            ringApproach.setColor(Color.parseColor("#38BDF8"));

            flashPaint.setStyle(Paint.Style.FILL);

            textBig.setColor(Color.WHITE);
            textBig.setTextAlign(Paint.Align.CENTER);
            textBig.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            textBig.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 26, ctx.getResources().getDisplayMetrics()));

            textSmall.setColor(Color.parseColor("#94A3B8"));
            textSmall.setTextAlign(Paint.Align.CENTER);
            textSmall.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13, ctx.getResources().getDisplayMetrics()));

            barBg.setColor(Color.parseColor("#1E293B"));
            dotPaint.setStyle(Paint.Style.FILL);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                ctrl.onUserTap(System.nanoTime());
                return true;
            }
            return super.onTouchEvent(event);
        }

        @Override
        protected void onDraw(Canvas c) {
            super.onDraw(c);
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            long nowNano = System.nanoTime();
            double streamMs = ctrl.getStreamTimeMs(nowNano);

            // Background rounded pad
            barBg.setColor(Color.parseColor("#101829"));
            c.drawRoundRect(0, 0, w, h, 24, 24, barBg);

            float cx = w * 0.5f;
            float cy = h * 0.43f;
            float maxR = Math.min(w, h) * 0.34f;

            // Tap flash ripple
            long sinceTap = System.currentTimeMillis() - ctrl.lastTapFlashMs;
            if (ctrl.hasLastTap && sinceTap < 220) {
                int alpha = (int) (90 * (1.0 - sinceTap / 220.0));
                flashPaint.setColor(Color.argb(alpha, 56, 189, 248));
                c.drawCircle(cx, cy, maxR * 1.08f, flashPaint);
            }

            // Draw maimai judgement outer ring + 8 button ticks
            ringOuter.setColor(Color.parseColor("#64748B"));
            c.drawCircle(cx, cy, maxR, ringOuter);
            for (int k = 0; k < 8; k++) {
                double ang = Math.toRadians(k * 45.0 + 22.5);
                float bx = cx + (float) (Math.cos(ang) * maxR);
                float by = cy + (float) (Math.sin(ang) * maxR);
                dotPaint.setColor(Color.parseColor("#94A3B8"));
                c.drawCircle(bx, by, 7f, dotPaint);
            }

            if (ctrl.step == 0) {
                // Step 1 (Audio only): do NOT draw approaching note so eyes never bias ears!
                int beatNum = ((int) Math.floor(streamMs / BEAT_PERIOD_MS) % 4 + 4) % 4 + 1;
                textBig.setColor(Color.parseColor("#60A5FA"));
                c.drawText("听节拍点击  ·  Beat " + beatNum, cx, cy - 12, textBig);
                textSmall.setTextAlign(Paint.Align.CENTER);
                c.drawText("（已隐藏视觉下落音符，避免视觉干扰听觉测试）", cx, cy + 28, textSmall);
            } else {
                // Step 2 (Visual) & Step 3 (Sync Verify): draw smooth approaching ring!
                // In Step 3, shift visual timing by (audioOffsetMs - visualOffsetMs) so audio & visual align!
                double visTimeMs = (ctrl.step == 2)
                        ? (streamMs - (ctrl.audioOffsetMs - ctrl.visualOffsetMs))
                        : streamMs;
                // Approach duration = 500ms (1 beat): radius grows from 0.20*maxR -> 1.00*maxR at beat hit
                double frac = ((visTimeMs % BEAT_PERIOD_MS) + BEAT_PERIOD_MS) % BEAT_PERIOD_MS / BEAT_PERIOD_MS;
                float curR = maxR * (float) (0.20 + 0.80 * frac);
                ringApproach.setColor(frac > 0.92 ? Color.parseColor("#FACC15") : Color.parseColor("#38BDF8"));
                c.drawCircle(cx, cy, curR, ringApproach);
            }

            // Instant tap feedback readout in center
            if (ctrl.hasLastTap) {
                double e = ctrl.lastTapErrorMs;
                String tag;
                int col;
                if (Math.abs(e) <= 18.0) {
                    tag = String.format(Locale.US, "CRITICAL  %+.0f ms", e);
                    col = Color.parseColor("#FACC15");
                } else if (e > 0) {
                    tag = String.format(Locale.US, "LATE  +%.0f ms", e);
                    col = Color.parseColor("#F87171");
                } else {
                    tag = String.format(Locale.US, "EARLY  %.0f ms", e);
                    col = Color.parseColor("#38BDF8");
                }
                textBig.setColor(col);
                c.drawText(tag, cx, (ctrl.step == 0) ? (cy + 76) : (cy + 10), textBig);
            }

            // Live timing scatter strip at bottom: -150ms .. 0 .. +150ms
            float barW = w * 0.72f;
            float barL = (w - barW) * 0.5f;
            float barY = h * 0.87f;
            float barH = 14f;

            barBg.setColor(Color.parseColor("#1E293B"));
            c.drawRoundRect(barL, barY - barH / 2, barL + barW, barY + barH / 2, 7, 7, barBg);

            // Perfect center zone (±20ms)
            float perfW = barW * (40f / 300f);
            dotPaint.setColor(Color.parseColor("#33FACC15"));
            c.drawRect(cx - perfW / 2, barY - barH, cx + perfW / 2, barY + barH, dotPaint);
            dotPaint.setColor(Color.parseColor("#FACC15"));
            c.drawRect(cx - 2f, barY - 18f, cx + 2f, barY + 18f, dotPaint);

            // Labels
            textSmall.setColor(Color.parseColor("#38BDF8"));
            c.drawText("EARLY -150ms", barL, barY + 34, textSmall);
            textSmall.setColor(Color.parseColor("#FACC15"));
            c.drawText("0ms", cx, barY + 34, textSmall);
            textSmall.setColor(Color.parseColor("#F87171"));
            c.drawText("LATE +150ms", barL + barW, barY + 34, textSmall);

            // Plot recent tap dots
            int start = Math.max(0, ctrl.rawTapsMs.size() - 16);
            for (int i = start; i < ctrl.rawTapsMs.size(); i++) {
                double v = ctrl.rawTapsMs.get(i);
                float norm = (float) Math.max(-1.0, Math.min(1.0, v / 150.0));
                float dx = cx + norm * (barW * 0.5f);
                boolean isWarmup = (i < WARMUP_TAPS);
                dotPaint.setColor(isWarmup ? Color.parseColor("#64748B")
                        : (Math.abs(v) <= 18.0 ? Color.parseColor("#FACC15")
                        : (v > 0 ? Color.parseColor("#FB7185") : Color.parseColor("#38BDF8"))));
                c.drawCircle(dx, barY, (i == ctrl.rawTapsMs.size() - 1) ? 9f : 6f, dotPaint);
            }
        }
    }
}
