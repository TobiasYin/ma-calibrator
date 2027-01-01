package io.github.tobiasyin.macalibrator;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Host JVM unit test suite for ChirpDetector and DelayMath
 * (Full-Group, Follow-Anchor, and >500 ms half-period unwrapping).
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

    private static List<DelayMath.ChirpSample> constantSamples(double startT, double phaseMs) {
        List<DelayMath.ChirpSample> list = new ArrayList<>();
        for (int k = 0; k < 20; k++) {
            list.add(new DelayMath.ChirpSample(startT + k, phaseMs, 25.0));
        }
        return list;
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

        // 3. Straddling 1-second boundary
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

        // 6. Full-Group multi-protocol solver with +40 ppm drift, 0/1000ms wrap, outliers
        double driftMsPerSec = 0.040;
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
                        DelayMath.DelayKind.SENDSPIN_STATIC_DELAY, "sendspin_static_delay", 50, sSendspin),
                new DelayMath.SpeakerInput("kitchen_sl", "Kitchen Squeezelite",
                        DelayMath.DelayKind.SYNC_ADJUST, "sync_adjust", -20, sSqueezelite),
                new DelayMath.SpeakerInput("living_airplay", "Living Room AirPlay",
                        DelayMath.DelayKind.SYNC_ADJUST, "sync_adjust", 100, sAirPlay)
        );

        DelayMath.CalibrationSolution sol = DelayMath.solve(inputs);
        assertNear(sol.estimatedClockDriftPpm, 40.0, 12.0, "test6 clock drift ppm");
        assertTrue(!sol.isFollowAnchorMode(), "test6 full group mode");
        assertTrue(sol.speakers.get(0).targetConfigMs == 0, "Sendspin target 0");
        assertTrue(Math.abs(sol.speakers.get(1).targetConfigMs - 60) <= 1, "Squeezelite target ~60");
        assertTrue(sol.speakers.get(1).keptCount == 18, "Squeezelite rejected 2 outliers");
        assertTrue(Math.abs(sol.speakers.get(2).targetConfigMs - 240) <= 1, "AirPlay target ~240");
        System.out.printf("PASS 6: Full-group solver (drift=%.1f ppm): Sendspin=%dms, Squeezelite=%dms (%d/20), AirPlay=%dms%n",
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

        // 8. Follow-Anchor: AirPlay Anchor (+150) -> Squeezelite New (+80)
        DelayMath.CalibrationSolution sol8 = DelayMath.solve(Arrays.asList(
                new DelayMath.SpeakerInput("anchor_ap", "Living AirPlay", DelayMath.DelayKind.SYNC_ADJUST, "sync_adjust", 150, constantSamples(0, 100.0)),
                new DelayMath.SpeakerInput("new_sl", "Bedroom Squeezelite", DelayMath.DelayKind.SYNC_ADJUST, "sync_adjust", 0, constantSamples(30, 180.0))
        ), "anchor_ap");
        assertTrue(sol8.isFollowAnchorMode(), "test8 follow anchor mode");
        assertTrue(sol8.speakers.get(0).isAnchor && sol8.speakers.get(0).targetConfigMs == 150, "test8 anchor untouched");
        assertTrue(!sol8.speakers.get(1).isAnchor && sol8.speakers.get(1).targetConfigMs == 80, "test8 new=+80");
        System.out.printf("PASS 8: Follow-Anchor (AirPlay +150 -> Squeezelite %+dms)%n",
                sol8.speakers.get(1).targetConfigMs);

        // 9. Follow-Anchor: Sendspin Anchor (120, zeroed) -> Slow AirPlay (+80) & Fast AirPlay (-40)
        DelayMath.CalibrationSolution sol9 = DelayMath.solve(Arrays.asList(
                new DelayMath.SpeakerInput("anchor_sp", "Study Sendspin", DelayMath.DelayKind.SENDSPIN_STATIC_DELAY, "sendspin_static_delay", 120, constantSamples(0, 220.0)),
                new DelayMath.SpeakerInput("new_ap1", "New AirPlay Slow", DelayMath.DelayKind.SYNC_ADJUST, "sync_adjust", 0, constantSamples(30, 180.0)),
                new DelayMath.SpeakerInput("new_ap2", "New AirPlay Fast", DelayMath.DelayKind.SYNC_ADJUST, "sync_adjust", 0, constantSamples(60, 60.0))
        ), "anchor_sp");
        assertTrue(sol9.speakers.get(0).targetConfigMs == 120, "test9 sendspin anchor untouched=120");
        assertTrue(sol9.speakers.get(1).targetConfigMs == 80, "test9 slow airplay=+80");
        assertTrue(sol9.speakers.get(2).targetConfigMs == -40, "test9 fast airplay=-40");
        System.out.printf("PASS 9: Follow-Anchor (Sendspin 120 zeroed -> Slow=%+dms, Fast=%+dms)%n",
                sol9.speakers.get(1).targetConfigMs, sol9.speakers.get(2).targetConfigMs);

        // 10. Follow-Anchor: Slightly faster Sendspin (-60ms, within [-100, 0]) -> clamped to 0 with negative warning!
        DelayMath.CalibrationSolution sol10 = DelayMath.solve(Arrays.asList(
                new DelayMath.SpeakerInput("anchor_sp", "Study Sendspin", DelayMath.DelayKind.SENDSPIN_STATIC_DELAY, "sendspin_static_delay", 120, constantSamples(0, 220.0)),
                new DelayMath.SpeakerInput("new_sp_slow", "New Sendspin Slow", DelayMath.DelayKind.SENDSPIN_STATIC_DELAY, "sendspin_static_delay", 0, constantSamples(30, 180.0)),
                new DelayMath.SpeakerInput("new_sp_fast", "New Sendspin Fast", DelayMath.DelayKind.SENDSPIN_STATIC_DELAY, "sendspin_static_delay", 0, constantSamples(60, 40.0))
        ), "anchor_sp");
        assertTrue(sol10.speakers.get(1).targetConfigMs == 80 && !sol10.speakers.get(1).clamped, "test10 slow=80");
        assertTrue(sol10.speakers.get(2).targetConfigMs == 0 && sol10.speakers.get(2).rawTargetConfigMs == -60
                && sol10.speakers.get(2).sendspinNegativeBlocked, "test10 slightly faster sendspin blocked");
        System.out.printf("PASS 10: Follow-Anchor (Sendspin->Sendspin: Slow=%dms, Fast -60ms blocked=%b)%n",
                sol10.speakers.get(1).targetConfigMs, sol10.speakers.get(2).sendspinNegativeBlocked);

        // 11. REAL-WORLD REGRESSION: 2-speaker Follow-Anchor with >500ms Bluetooth Sendspin speaker!
        //     Anchor: Squeezelite (sync_adjust=+12 active -> phase 0ms)
        //     New: Bluetooth Sendspin speaker (current=0, intrinsic +535ms -> arrives at phase 535ms!)
        //     Shortest arc folds +535ms to -465ms; solver MUST auto-unwrap +1000ms -> +535ms!
        DelayMath.CalibrationSolution sol11 = DelayMath.solve(Arrays.asList(
                new DelayMath.SpeakerInput("sl_anchor", "Bedroom Squeezelite", DelayMath.DelayKind.SYNC_ADJUST, "sync_adjust", 12, constantSamples(0, 0.0)),
                new DelayMath.SpeakerInput("bt_new", "Bedroom BT Speaker", DelayMath.DelayKind.SENDSPIN_STATIC_DELAY, "sendspin_static_delay", 0, constantSamples(30, 535.0))
        ), "sl_anchor");
        assertTrue(sol11.speakers.get(0).targetConfigMs == 12, "test11 anchor stays 12");
        assertTrue(sol11.speakers.get(1).targetConfigMs == 535, "test11 BT auto-unwrapped to 535, got " + sol11.speakers.get(1).targetConfigMs);
        assertTrue(sol11.speakers.get(1).autoPeriodUnwrapped && sol11.speakers.get(1).periodShiftPeriods == 1, "test11 autoPeriodUnwrapped flag");
        System.out.printf("PASS 11: >500ms BT Sendspin auto-unwrap: anchor=12ms -> BT=%dms (autoUnwrapped=%b)%n",
                sol11.speakers.get(1).targetConfigMs, sol11.speakers.get(1).autoPeriodUnwrapped);

        // 12. REVERSE >500ms REGRESSION: Bluetooth Sendspin speaker (saved=1535ms, zeroed during session!)
        //     is the ANCHOR, and Squeezelite (sync_adjust=0, true needed=+12ms) is the FOLLOWER!
        //     BT arrives at phase 535ms (1535 mod 1000), Squeezelite arrives at phase 12ms -> target must be +12ms!
        DelayMath.CalibrationSolution sol12 = DelayMath.solve(Arrays.asList(
                new DelayMath.SpeakerInput("bt_anchor", "Bedroom BT Speaker", DelayMath.DelayKind.SENDSPIN_STATIC_DELAY, "sendspin_static_delay", 1535, constantSamples(0, 535.0)),
                new DelayMath.SpeakerInput("sl_new", "Bedroom Squeezelite", DelayMath.DelayKind.SYNC_ADJUST, "sync_adjust", 0, constantSamples(30, 12.0))
        ), "bt_anchor");
        assertTrue(sol12.speakers.get(0).targetConfigMs == 1535, "test12 BT anchor stays 1535");
        assertTrue(sol12.speakers.get(1).targetConfigMs == 12, "test12 Squeezelite follower=+12, got " + sol12.speakers.get(1).targetConfigMs);
        System.out.printf("PASS 12: Reverse >1000ms BT Anchor (1535ms) -> Squeezelite follower=%+dms%n",
                sol12.speakers.get(1).targetConfigMs);

        // 13. Manual +1000ms period override in Full-Group 2-speaker mode (e.g. BT speaker >500ms)
        Map<String, Integer> manualShift = Collections.singletonMap("bt_new", 1);
        DelayMath.CalibrationSolution sol13 = DelayMath.solve(Arrays.asList(
                new DelayMath.SpeakerInput("sl_a", "Squeezelite", DelayMath.DelayKind.SYNC_ADJUST, "sync_adjust", 0, constantSamples(0, 0.0)),
                new DelayMath.SpeakerInput("bt_new", "BT Sendspin", DelayMath.DelayKind.SENDSPIN_STATIC_DELAY, "sendspin_static_delay", 0, constantSamples(30, 535.0))
        ), null, manualShift);
        assertTrue(sol13.speakers.get(0).targetConfigMs == 0, "test13 sl=0, got " + sol13.speakers.get(0).targetConfigMs);
        assertTrue(sol13.speakers.get(1).targetConfigMs == 535, "test13 bt=535, got " + sol13.speakers.get(1).targetConfigMs);
        System.out.printf("PASS 13: Manual +1000ms shift in Full-Group 2-speaker mode: SL=%dms, BT=%dms%n",
                sol13.speakers.get(0).targetConfigMs, sol13.speakers.get(1).targetConfigMs);

        System.out.println("ALL 13 SELF-TESTS PASSED!");
    }
}
