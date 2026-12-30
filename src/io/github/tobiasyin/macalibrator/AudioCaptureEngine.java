package io.github.tobiasyin.macalibrator;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.MediaRecorder;
import android.os.Process;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Continuous 48 kHz audio capture and real-time chirp phase detector.
 *
 * Keeps a SINGLE AudioRecord running for the entire calibration session so the
 * sample timeline never resets between speakers. Uses AudioRecord.getTimestamp()
 * with TIMEBASE_MONOTONIC to anchor every frame to CLOCK_MONOTONIC, surviving
 * buffer xruns without phase corruption.
 */
public final class AudioCaptureEngine {
    private static final int SAMPLE_RATE = ChirpDetector.SAMPLE_RATE;
    private static final int PERIOD_FRAMES = ChirpDetector.PERIOD_FRAMES;
    private static final int OVERLAP_FRAMES = ChirpDetector.CHIRP_FRAMES;
    private static final int WINDOW_FRAMES = ChirpDetector.WINDOW_FRAMES;
    private static final double NS_PER_FRAME = 1_000_000_000.0 / SAMPLE_RATE;

    public interface Listener {
        void onLiveFrame(ChirpDetector.DetectionResult det, int settlingRemaining,
                         int collectedCount, int targetCount, boolean measuring);
        void onChirpCollected(String playerId, DelayMath.ChirpSample sample,
                              int collectedCount, int targetCount);
        void onMeasurementCompleted(String playerId, List<DelayMath.ChirpSample> samples);
        void onCaptureError(String message);
    }

    private final Context appContext;
    private final Listener listener;
    private final ChirpDetector detector = new ChirpDetector();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread workerThread;

    private final Object stateLock = new Object();
    private String activePlayerId = null;
    private int targetChirps = 20;
    private int settlingBlocksLeft = 0;
    private final List<DelayMath.ChirpSample> collected = new ArrayList<>();

    public AudioCaptureEngine(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
    }

    public boolean isRunning() {
        return running.get();
    }

    public void startSessionCapture() {
        if (running.getAndSet(true)) return;
        workerThread = new Thread(this::captureLoop, "ChirpCaptureThread");
        workerThread.start();
    }

    public void stopSessionCapture() {
        running.set(false);
        synchronized (stateLock) {
            activePlayerId = null;
            collected.clear();
        }
        Thread t = workerThread;
        if (t != null) {
            try {
                t.join(1500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            workerThread = null;
        }
    }

    public void beginMeasuring(String playerId, int chirpCount, int settlingSeconds) {
        synchronized (stateLock) {
            this.activePlayerId = playerId;
            this.targetChirps = Math.max(5, chirpCount);
            this.settlingBlocksLeft = Math.max(1, settlingSeconds);
            this.collected.clear();
        }
    }

    public void cancelMeasuring() {
        synchronized (stateLock) {
            this.activePlayerId = null;
            this.settlingBlocksLeft = 0;
            this.collected.clear();
        }
    }

    public String getActivePlayerId() {
        synchronized (stateLock) {
            return activePlayerId;
        }
    }

    private AudioRecord openAudioRecord() {
        int minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
        );
        int bufSize = Math.max(minBuf * 4, SAMPLE_RATE * 2);

        int[] sources = new int[]{
                MediaRecorder.AudioSource.UNPROCESSED,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
        };
        for (int src : sources) {
            try {
                AudioRecord rec = new AudioRecord(
                        src,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize
                );
                if (rec.getState() == AudioRecord.STATE_INITIALIZED) {
                    return rec;
                }
                rec.release();
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private void captureLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        AudioRecord recorder = openAudioRecord();
        if (recorder == null) {
            running.set(false);
            listener.onCaptureError(appContext.getString(R.string.err_audio_init));
            return;
        }

        short[] readChunk = new short[4096];
        short[] window = new short[WINDOW_FRAMES];
        int windowFill = 0;
        long totalFramesRead = 0;

        boolean originInitialized = false;
        double originNs = 0.0;
        long sessionStartMonoNs = System.nanoTime();
        AudioTimestamp ts = new AudioTimestamp();

        try {
            recorder.startRecording();
            while (running.get()) {
                int read = recorder.read(readChunk, 0, readChunk.length);
                if (read < 0) {
                    listener.onCaptureError(appContext.getString(R.string.err_audio_read, read));
                    break;
                }
                if (read == 0) continue;

                if (recorder.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
                        && ts.framePosition > 0 && ts.nanoTime > 0) {
                    double estOrigin = ts.nanoTime - ts.framePosition * NS_PER_FRAME;
                    if (!originInitialized) {
                        originNs = estOrigin;
                        sessionStartMonoNs = ts.nanoTime;
                        originInitialized = true;
                    } else {
                        double diffNs = estOrigin - originNs;
                        if (Math.abs(diffNs) > 3_000_000.0) {
                            originNs = estOrigin;
                        } else {
                            originNs += 0.05 * diffNs;
                        }
                    }
                } else if (!originInitialized) {
                    long nowNs = System.nanoTime();
                    originNs = nowNs - (totalFramesRead + read) * NS_PER_FRAME;
                    sessionStartMonoNs = nowNs;
                    originInitialized = true;
                }

                int srcPos = 0;
                while (srcPos < read) {
                    int toCopy = Math.min(read - srcPos, WINDOW_FRAMES - windowFill);
                    System.arraycopy(readChunk, srcPos, window, windowFill, toCopy);
                    windowFill += toCopy;
                    srcPos += toCopy;
                    totalFramesRead += toCopy;

                    if (windowFill == WINDOW_FRAMES) {
                        long blockStartFrame = totalFramesRead - WINDOW_FRAMES;
                        double blockStartMonoNs = originNs + blockStartFrame * NS_PER_FRAME;

                        ChirpDetector.DetectionResult det = detector.detect(window, 0, WINDOW_FRAMES);
                        handleDetectedPeriod(det, blockStartMonoNs, sessionStartMonoNs);

                        System.arraycopy(window, PERIOD_FRAMES, window, 0, OVERLAP_FRAMES);
                        windowFill = OVERLAP_FRAMES;
                    }
                }
            }
        } catch (Throwable t) {
            if (running.get()) {
                listener.onCaptureError(appContext.getString(R.string.err_audio_exception, String.valueOf(t.getMessage())));
            }
        } finally {
            try {
                recorder.stop();
            } catch (Throwable ignored) {
            }
            try {
                recorder.release();
            } catch (Throwable ignored) {
            }
            running.set(false);
        }
    }

    private void handleDetectedPeriod(ChirpDetector.DetectionResult det,
                                      double blockStartMonoNs,
                                      long sessionStartMonoNs) {
        String playerId;
        int settlingLeft;
        int collectedCount;
        int target;
        List<DelayMath.ChirpSample> completedCopy = null;
        DelayMath.ChirpSample newSample = null;

        synchronized (stateLock) {
            playerId = this.activePlayerId;
            target = this.targetChirps;
            if (playerId == null) {
                settlingLeft = 0;
                collectedCount = 0;
            } else if (this.settlingBlocksLeft > 0) {
                this.settlingBlocksLeft--;
                settlingLeft = this.settlingBlocksLeft;
                collectedCount = this.collected.size();
            } else {
                settlingLeft = 0;
                if (det.valid) {
                    double chirpMonoNs = blockStartMonoNs + det.offsetSamples * NS_PER_FRAME;
                    double captureTimeSec = (chirpMonoNs - sessionStartMonoNs) / 1_000_000_000.0;
                    double phaseMs = DelayMath.modPeriod(captureTimeSec * 1000.0);
                    newSample = new DelayMath.ChirpSample(captureTimeSec, phaseMs, det.snr);
                    this.collected.add(newSample);
                    if (this.collected.size() >= this.targetChirps) {
                        completedCopy = new ArrayList<>(this.collected);
                        this.activePlayerId = null;
                    }
                }
                collectedCount = this.collected.size();
            }
        }

        listener.onLiveFrame(det, settlingLeft, collectedCount, target, playerId != null);
        if (newSample != null && playerId != null) {
            listener.onChirpCollected(playerId, newSample, collectedCount, target);
        }
        if (completedCopy != null && playerId != null) {
            listener.onMeasurementCompleted(playerId, completedCopy);
        }
    }
}
