package io.github.tobiasyin.macalibrator;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Host JVM unit test suite for ChirpDetector and DelayMath.
 */
public final class CalibrationSelfTest {
    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAILED: " + msg);
        }
    }

    private static void assertNear(double actual, double expected, double tol, String msg) {
        if (Math.abs(actual - expected) > tol) {
            throw new AssertionError(String.format(
                    "FAILED %s: actual=%.4f expected=%.4f (tol=%.4f)", msg, actual, expected, tol));
        }
    }

    private static short[] synthWindow(double delayMs, double amp, boolean invert,
                                       double reflectDelayMs, double reflectAmp, double noiseAmp) {
        short[] buf = new short[ChirpDetector.WINDOW_FRAMES];
        double[] tmpl = ChirpDetector.generateChirpTemplate();
        double maxT = 0;
        for (double v : tmpl) if (Math.abs(v) > maxT) maxT = Math.abs(v);
        double scale = (amp / maxT) * (invert ? -1.0 : 1.0);
        double rScale = (reflectAmp / maxT);

        double[] acc = new double[buf.length];
        Random rng = new Random(42);
        for (int i = 0; i < acc.length; i++) {
            acc[i] = noiseAmp * rng.nextGaussian();
        }

        addFractionalChirp(acc, tmpl, delayMs * 48.0, scale);
        if (reflectAmp > 0.0) {
            addFractionalChirp(acc, tmpl, reflectDelayMs * 48.0, rScale);
        }
        for (int i = 0; i < buf.length; i++) {
            int s = (int) Math.round(acc[i] * 32767.0);
            if (s > 32767) s = 32767;
            if (s < -32768) s = -32768;
            buf[i] = (short) s;
        }
        return buf;
    }

    private static void addFractionalChirp(double[] acc, double[] tmpl, double startSample, double gain) {
        int base = (int) Math.floor(startSample);
        double frac = startSample - base;
        for (int i = 0; i < tmpl.length; i++) {
            int idx0 = base + i;
            if (idx0 >= 0 && idx0 < acc.length) acc[idx0] += (1.0 - frac) * tmpl[i] * gain;
            if (idx0 + 1 >= 0 && idx0 + 1 < acc.length) acc[idx0 + 1] += frac * tmpl[i] * gain;
        }
    }

    public static void main(String[] args) {
        ChirpDetector det = new ChirpDetector();

        // 1. Subsample precision check
        short[] w1 = synthWindow(317.42, 0.4, false, 0, 0, 0.01);
        ChirpDetector.DetectionResult r1 = det.detect(w1, 0, w1.length);
        assertTrue(r1.valid, "test1 valid");
        assertNear(r1.offsetMs, 317.42, 0.06, "test1 subsample timing");
        System.out.printf("PASS 1: Clean chirp 317.42ms -> %.3fms (SNR=%.1fx)%n", r1.offsetMs, r1.snr);

        // 2. Inverted speaker polarity check
        short[] w2 = synthWindow(317.42, 0.4, true, 0, 0, 0.01);
        ChirpDetector.DetectionResult r2 = det.detect(w2, 0, w2.length);
        assertTrue(r2.valid, "test2 valid");
        assertNear(r2.offsetMs, 317.42, 0.06, "test2 inverted polarity timing");
        System.out.printf("PASS 2: Inverted polarity 317.42ms -> %.3fms (SNR=%.1fx)%n", r2.offsetMs, r2.snr);

        // 3. Straddling 1-second boundary (992.5 ms crosses 1000 ms into overlap zone)
        short[] w3 = synthWindow(992.50, 0.35, false, 0, 0, 0.01);
        ChirpDetector.DetectionResult r3 = det.detect(w3, 0, w3.length);
        assertTrue(r3.valid, "test3 valid");
        assertNear(r3.offsetMs, 992.50, 0.08, "test3 boundary straddle");
        System.out.printf("PASS 3: Boundary straddle 992.50ms -> %.3fms (SNR=%.1fx)%n", r3.offsetMs, r3.snr);

        // 4. Reverberant room: direct sound (200ms) + louder wall bounce (208ms)
        short[] w4 = synthWindow(200.00, 0.25, false, 208.00, 0.35, 0.01);
        ChirpDetector.DetectionResult r4 = det.detect(w4, 0, w4.length);
        assertTrue(r4.valid, "test4 valid");
        assertNear(r4.offsetMs, 200.00, 0.25, "test4 direct path beats louder reflection");
        System.out.printf("PASS 4: Direct-path peak 200.00ms vs 208ms bounce -> %.3fms (SNR=%.1fx)%n", r4.offsetMs, r4.snr);

        // 5. Noise-only window rejected
        short[] w5 = synthWindow(100.0, 0.0, false, 0, 0, 0.02);
        ChirpDetector.DetectionResult r5 = det.detect(w5, 0, w5.length);
        assertTrue(!r5.valid, "test5 noise rejected");
        System.out.printf("PASS 5: Noise-only rejected (SNR=%.1fx)%n", r5.snr);

        // 6. Multi-protocol DelayMath with +40 ppm clock drift, 0/1000ms wrap, outliers, existing delays
        double driftMsPerSec = 0.040; // +40 ppm
        double basePhase = 985.0;
        Random rng = new Random(123);

        List<DelayMath.ChirpSample> sSendspin = new ArrayList<>();
        for (int k = 0; k < 20; k++) {
            double t = 5.0 + k;
            double ph = basePhase + 0.0 + driftMsPerSec * t + rng.nextGaussian() * 0.2;
            sSendspin.add(new DelayMath.ChirpSample(t, ph, 25.0));
        }

        List<DelayMath.ChirpSample> sSqueezelite = new ArrayList<>();
        for (int k = 0; k < 20; k++) {
            double t = 45.0 + k;
            double ph = basePhase + 80.0 + driftMsPerSec * t + rng.nextGaussian() * 0.2;
            if (k == 7 || k == 14) ph += 250.0;
            sSqueezelite.add(new DelayMath.ChirpSample(t, ph, 20.0));
        }

        List<DelayMath.ChirpSample> sAirPlay = new ArrayList<>();
        for (int k = 0; k < 20; k++) {
            double t = 85.0 + k;
            double ph = basePhase + 140.0 + driftMsPerSec * t + rng.nextGaussian() * 0.2;
            sAirPlay.add(new DelayMath.ChirpSample(t, ph, 30.0));
        }

        List<DelayMath.SpeakerInput> inputs = Arrays.asList(
                new DelayMath.SpeakerInput("study_sendspin", "Study Sendspin",
                        DelayMath.DelayKind.SENDSPIN_STATIC_DELAY, null, 50, sSendspin),
                new DelayMath.SpeakerInput("kitchen_sl", "Kitchen Squeezelite",
                        DelayMath.DelayKind.SYNC_ADJUST, "sync_adjust", -20, sSqueezelite),
                new DelayMath.SpeakerInput("living_airplay", "Living Room AirPlay",
                        DelayMath.DelayKind.SYNC_ADJUST, "sync_adjust", 100, sAirPlay)
        );

        DelayMath.CalibrationSolution sol = DelayMath.solve(inputs);
        assertNear(sol.estimatedClockDriftPpm, 40.0, 12.0, "test6 clock drift ppm");
        assertTrue(sol.speakers.get(0).targetConfigMs == 0, "Sendspin target 0");
        assertTrue(Math.abs(sol.speakers.get(1).targetConfigMs - 60) <= 1, "Squeezelite target ~60");
        assertTrue(sol.speakers.get(1).keptCount == 18, "Squeezelite rejected 2 outliers");
        assertTrue(Math.abs(sol.speakers.get(2).targetConfigMs - 240) <= 1, "AirPlay target ~240");

        Map<String, Double> applyOffsets = DelayMath.buildSendspinApplyOffsets(sol);
        assertNear(applyOffsets.get("study_sendspin"), 0.0, 0.01, "applyOffsets sendspin");
        System.out.printf("PASS 6: Multi-protocol solver (drift=%.1f ppm): Sendspin=%dms, Squeezelite=%dms (%d/20), AirPlay=%dms%n",
                sol.estimatedClockDriftPpm,
                sol.speakers.get(0).targetConfigMs,
                sol.speakers.get(1).targetConfigMs,
                sol.speakers.get(1).keptCount,
                sol.speakers.get(2).targetConfigMs);

        // 7. Spread > 500ms across sync_adjust-only speakers uses signed [-500, +500]
        List<DelayMath.ChirpSample> fast = Arrays.asList(
                new DelayMath.ChirpSample(1, 100.0, 20), new DelayMath.ChirpSample(2, 100.0, 20));
        List<DelayMath.ChirpSample> slow = Arrays.asList(
                new DelayMath.ChirpSample(10, 400.0, 20), new DelayMath.ChirpSample(11, 400.0, 20));
        DelayMath.CalibrationSolution sol7 = DelayMath.solve(Arrays.asList(
                new DelayMath.SpeakerInput("a", "Fast", DelayMath.DelayKind.SYNC_ADJUST, "sync_adjust", -200, fast),
                new DelayMath.SpeakerInput("b", "Slow", DelayMath.DelayKind.SYNC_ADJUST, "sync_adjust", 200, slow)
        ));
        assertTrue(sol7.speakers.get(0).targetConfigMs == -350, "test7 fast=-350");
        assertTrue(sol7.speakers.get(1).targetConfigMs == 350, "test7 slow=+350");
        System.out.printf("PASS 7: 700ms spread centered into [-500,+500]: fast=%d, slow=%+d%n",
                sol7.speakers.get(0).targetConfigMs, sol7.speakers.get(1).targetConfigMs);

        System.out.println("ALL 7 SELF-TESTS PASSED!");
    }
}
