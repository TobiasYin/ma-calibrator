package io.github.tobiasyin.macalibrator;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Circular phase statistics, quartz crystal clock-drift compensation,
 * circular unwrapping, and unified Music Assistant delay solver.
 *
 * Supports two calibration modes:
 * 1. Full Group Mode (anchorPlayerId == null):
 *    Aligns all measured speakers together from scratch.
 * 2. Follow Anchor Mode (anchorPlayerId != null):
 *    Keeps the selected anchor speaker's existing delay UNCHANGED and computes
 *    exact target delays for the newly added / follower speaker(s) so their
 *    effective acoustic arrival matches the anchor speaker.
 *
 * Handles:
 * - Native Sendspin speakers (sendspin_static_delay in [0, 5000], zeroed during MA session)
 * - AirPlay & Squeezelite bridged speakers (sync_adjust in [-500, +500], active during session)
 * - Fixed / unwritable speakers
 *
 * Sign convention verified across Music Assistant 2.11+ source:
 * - Positive static_delay AND positive sync_adjust BOTH make the speaker play EARLIER
 *   (compensating for a speaker whose acoustic chirp arrived LATER).
 */
public final class DelayMath {
    public static final double PERIOD_MS = 1000.0;
    public static final double OUTLIER_THRESHOLD_MS = 12.0;
    public static final double HIGH_JITTER_THRESHOLD_MS = 3.0;
    public static final int MIN_SYNC_ADJUST = -500;
    public static final int MAX_SYNC_ADJUST = 500;
    public static final int MIN_STATIC_DELAY = 0;
    public static final int MAX_STATIC_DELAY = 5000;

    private DelayMath() {}

    public static final class ChirpSample {
        public final double captureTimeSec; // monotonic seconds since session start
        public final double phaseMs;        // [0, 1000) arrival phase mod 1000 ms
        public final double snr;

        public ChirpSample(double captureTimeSec, double phaseMs, double snr) {
            this.captureTimeSec = captureTimeSec;
            this.phaseMs = modPeriod(phaseMs);
            this.snr = snr;
        }
    }

    public static final class SpeakerStats {
        public final double meanPhaseMs;
        public final double rawMeanPhaseMs;
        public final double meanTimeSec;
        public final double stdDevMs;
        public final double medianSnr;
        public final int keptCount;
        public final int totalCount;
        public final double localSlopeMsPerSec;

        public SpeakerStats(double meanPhaseMs, double rawMeanPhaseMs, double meanTimeSec,
                            double stdDevMs, double medianSnr, int keptCount, int totalCount,
                            double localSlopeMsPerSec) {
            this.meanPhaseMs = modPeriod(meanPhaseMs);
            this.rawMeanPhaseMs = modPeriod(rawMeanPhaseMs);
            this.meanTimeSec = meanTimeSec;
            this.stdDevMs = stdDevMs;
            this.medianSnr = medianSnr;
            this.keptCount = keptCount;
            this.totalCount = totalCount;
            this.localSlopeMsPerSec = localSlopeMsPerSec;
        }
    }

    public enum DelayKind {
        SENDSPIN_STATIC_DELAY,
        SYNC_ADJUST,
        FIXED_MANUAL
    }

    public static final class SpeakerInput {
        public final String playerId;
        public final String name;
        public final DelayKind delayKind;
        public final String configKey;    // exact config key for sync_adjust OR sendspin_static_delay
        public final int currentConfigMs; // saved setting BEFORE session started
        public final List<ChirpSample> samples;

        public SpeakerInput(String playerId, String name, DelayKind delayKind,
                            String configKey, int currentConfigMs, List<ChirpSample> samples) {
            this.playerId = playerId;
            this.name = name;
            this.delayKind = delayKind;
            this.configKey = configKey;
            this.currentConfigMs = currentConfigMs;
            this.samples = samples;
        }
    }

    public static final class SpeakerSolution {
        public final String playerId;
        public final String name;
        public final DelayKind delayKind;
        public final String configKey;
        public final boolean isAnchor;
        public final int previousConfigMs;
        public final int rawTargetConfigMs;
        public final int targetConfigMs;
        public final double relativeArrivalMs;
        public final double intrinsicLatencyMs;
        public final double stdDevMs;
        public final double medianSnr;
        public final int keptCount;
        public final int totalCount;
        public final boolean clamped;
        public final boolean sendspinNegativeBlocked;
        public final boolean highJitter;

        public SpeakerSolution(String playerId, String name, DelayKind delayKind,
                               String configKey, boolean isAnchor, int previousConfigMs,
                               int rawTargetConfigMs, int targetConfigMs,
                               double relativeArrivalMs, double intrinsicLatencyMs,
                               double stdDevMs, double medianSnr, int keptCount, int totalCount,
                               boolean clamped, boolean sendspinNegativeBlocked, boolean highJitter) {
            this.playerId = playerId;
            this.name = name;
            this.delayKind = delayKind;
            this.configKey = configKey;
            this.isAnchor = isAnchor;
            this.previousConfigMs = previousConfigMs;
            this.rawTargetConfigMs = rawTargetConfigMs;
            this.targetConfigMs = targetConfigMs;
            this.relativeArrivalMs = relativeArrivalMs;
            this.intrinsicLatencyMs = intrinsicLatencyMs;
            this.stdDevMs = stdDevMs;
            this.medianSnr = medianSnr;
            this.keptCount = keptCount;
            this.totalCount = totalCount;
            this.clamped = clamped;
            this.sendspinNegativeBlocked = sendspinNegativeBlocked;
            this.highJitter = highJitter;
        }
    }

    public static final class CalibrationSolution {
        public final String anchorPlayerId; // null for Full Group Mode
        public final String anchorName;     // null for Full Group Mode
        public final double estimatedClockDriftPpm;
        public final double spreadMs;
        public final List<SpeakerSolution> speakers;

        public CalibrationSolution(String anchorPlayerId, String anchorName,
                                   double estimatedClockDriftPpm, double spreadMs,
                                   List<SpeakerSolution> speakers) {
            this.anchorPlayerId = anchorPlayerId;
            this.anchorName = anchorName;
            this.estimatedClockDriftPpm = estimatedClockDriftPpm;
            this.spreadMs = spreadMs;
            this.speakers = speakers;
        }

        public boolean isFollowAnchorMode() {
            return anchorPlayerId != null && !anchorPlayerId.isEmpty();
        }
    }

    public static double modPeriod(double ms) {
        double r = ms % PERIOD_MS;
        return (r < 0.0) ? (r + PERIOD_MS) : r;
    }

    public static double circularDiffMs(double a, double b) {
        double d = modPeriod(a - b);
        if (d > PERIOD_MS / 2.0) d -= PERIOD_MS;
        return d;
    }

    public static double circularMeanMs(double[] phasesMs, int count) {
        double sinSum = 0.0;
        double cosSum = 0.0;
        for (int i = 0; i < count; i++) {
            double rad = 2.0 * Math.PI * phasesMs[i] / PERIOD_MS;
            sinSum += Math.sin(rad);
            cosSum += Math.cos(rad);
        }
        double angle = Math.atan2(sinSum, cosSum);
        return modPeriod(angle * PERIOD_MS / (2.0 * Math.PI));
    }

    public static SpeakerStats computeSpeakerStats(List<ChirpSample> samples, double globalDriftMsPerSec) {
        if (samples == null || samples.isEmpty()) {
            return new SpeakerStats(0, 0, 0, 999, 0, 0, 0, 0);
        }
        int n = samples.size();
        double[] rawPhases = new double[n];
        for (int i = 0; i < n; i++) {
            rawPhases[i] = samples.get(i).phaseMs;
        }
        double initMean = circularMeanMs(rawPhases, n);

        double[] diffs = new double[n];
        for (int i = 0; i < n; i++) {
            diffs[i] = circularDiffMs(rawPhases[i], initMean);
        }
        double[] sortedDiffs = diffs.clone();
        Arrays.sort(sortedDiffs);
        double medianDiff = sortedDiffs[n / 2];
        double center = modPeriod(initMean + medianDiff);

        List<ChirpSample> inliers = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            if (Math.abs(circularDiffMs(samples.get(i).phaseMs, center)) <= OUTLIER_THRESHOLD_MS) {
                inliers.add(samples.get(i));
            }
        }
        if (inliers.isEmpty()) {
            inliers.addAll(samples);
        }

        int m = inliers.size();
        double sumT = 0.0;
        double sumD = 0.0;
        double[] snrs = new double[m];
        double[] ts = new double[m];
        double[] ds = new double[m];
        for (int i = 0; i < m; i++) {
            ChirpSample s = inliers.get(i);
            ts[i] = s.captureTimeSec;
            ds[i] = circularDiffMs(s.phaseMs, center);
            snrs[i] = s.snr;
            sumT += ts[i];
            sumD += ds[i];
        }
        double meanT = sumT / m;
        double meanD = sumD / m;

        double num = 0.0;
        double den = 0.0;
        for (int i = 0; i < m; i++) {
            double dt = ts[i] - meanT;
            num += dt * (ds[i] - meanD);
            den += dt * dt;
        }
        double localSlope = (den > 1.0 && m >= 5) ? (num / den) : 0.0;
        if (Math.abs(localSlope) > 0.2) {
            localSlope = 0.0;
        }

        double sumCorrD = 0.0;
        for (int i = 0; i < m; i++) {
            sumCorrD += (ds[i] - globalDriftMsPerSec * ts[i]);
        }
        double meanCorrD = sumCorrD / m;

        double varSum = 0.0;
        for (int i = 0; i < m; i++) {
            double resid = (ds[i] - globalDriftMsPerSec * ts[i]) - meanCorrD;
            varSum += resid * resid;
        }
        double stdDev = (m > 1) ? Math.sqrt(varSum / (m - 1)) : 0.0;

        Arrays.sort(snrs);
        double medianSnr = snrs[m / 2];

        double rawMeanPhase = modPeriod(center + meanD);
        double driftCorrectedPhase = modPeriod(center + meanCorrD);

        return new SpeakerStats(driftCorrectedPhase, rawMeanPhase, meanT, stdDev, medianSnr, m, n, localSlope);
    }

    public static double estimateSharedClockDriftMsPerSec(List<SpeakerInput> inputs) {
        double totalNum = 0.0;
        double totalDen = 0.0;
        for (SpeakerInput in : inputs) {
            if (in.samples == null || in.samples.size() < 6) continue;
            SpeakerStats initial = computeSpeakerStats(in.samples, 0.0);
            double center = initial.rawMeanPhaseMs;
            List<ChirpSample> inliers = new ArrayList<>();
            for (ChirpSample s : in.samples) {
                if (Math.abs(circularDiffMs(s.phaseMs, center)) <= OUTLIER_THRESHOLD_MS) {
                    inliers.add(s);
                }
            }
            if (inliers.size() < 6) continue;
            double sumT = 0.0, sumD = 0.0;
            int m = inliers.size();
            double[] ts = new double[m];
            double[] ds = new double[m];
            for (int i = 0; i < m; i++) {
                ts[i] = inliers.get(i).captureTimeSec;
                ds[i] = circularDiffMs(inliers.get(i).phaseMs, center);
                sumT += ts[i];
                sumD += ds[i];
            }
            double meanT = sumT / m;
            double meanD = sumD / m;
            for (int i = 0; i < m; i++) {
                double dt = ts[i] - meanT;
                totalNum += dt * (ds[i] - meanD);
                totalDen += dt * dt;
            }
        }
        if (totalDen < 50.0) {
            return 0.0;
        }
        double slope = totalNum / totalDen;
        if (Math.abs(slope) > 0.15) {
            return 0.0;
        }
        return slope;
    }

    public static double[] unwrapCircularPhases(double[] phasesMs) {
        int n = phasesMs.length;
        if (n == 0) return new double[0];
        if (n == 1) return new double[]{0.0};

        double[] sorted = new double[n];
        for (int i = 0; i < n; i++) {
            sorted[i] = modPeriod(phasesMs[i]);
        }
        Arrays.sort(sorted);

        double maxGap = -1.0;
        double cutAngle = 0.0;
        for (int i = 0; i < n; i++) {
            double a = sorted[i];
            double b = (i + 1 < n) ? sorted[i + 1] : (sorted[0] + PERIOD_MS);
            double gap = b - a;
            if (gap > maxGap) {
                maxGap = gap;
                cutAngle = modPeriod(a + gap * 0.5);
            }
        }

        double[] unwrapped = new double[n];
        double minVal = Double.POSITIVE_INFINITY;
        for (int i = 0; i < n; i++) {
            double v = modPeriod(phasesMs[i] - cutAngle);
            unwrapped[i] = v;
            if (v < minVal) minVal = v;
        }
        for (int i = 0; i < n; i++) {
            unwrapped[i] -= minVal;
        }
        return unwrapped;
    }

    /** Full-group calibration (no locked anchor). */
    public static CalibrationSolution solve(List<SpeakerInput> inputs) {
        return solve(inputs, null);
    }

    /**
     * Solves calibration delays.
     *
     * @param inputs         measured speakers
     * @param anchorPlayerId optional playerId to keep UNCHANGED as reference (Follow-Anchor mode),
     *                       or null for Full-Group mode.
     */
    public static CalibrationSolution solve(List<SpeakerInput> inputs, String anchorPlayerId) {
        if (inputs == null || inputs.isEmpty()) {
            return new CalibrationSolution(null, null, 0, 0, Collections.emptyList());
        }
        int n = inputs.size();
        double driftMsPerSec = estimateSharedClockDriftMsPerSec(inputs);
        SpeakerStats[] stats = new SpeakerStats[n];
        double[] phases = new double[n];
        int anchorIdx = -1;
        for (int i = 0; i < n; i++) {
            stats[i] = computeSpeakerStats(inputs.get(i).samples, driftMsPerSec);
            phases[i] = stats[i].meanPhaseMs;
            if (anchorPlayerId != null && anchorPlayerId.equals(inputs.get(i).playerId)) {
                anchorIdx = i;
            }
        }

        double[] relMeasured = unwrapCircularPhases(phases);

        double[] uncomp = new double[n];
        double minUncomp = Double.POSITIVE_INFINITY;
        double maxUncomp = Double.NEGATIVE_INFINITY;
        boolean hasSendspin = false;
        boolean hasSyncAdjust = false;
        boolean hasFixed = false;
        double minSendspinUncomp = Double.POSITIVE_INFINITY;
        double maxSyncUncomp = Double.NEGATIVE_INFINITY;
        double minSyncUncomp = Double.POSITIVE_INFINITY;
        double sumFixedUncomp = 0.0;
        int fixedCount = 0;

        for (int i = 0; i < n; i++) {
            SpeakerInput in = inputs.get(i);
            // Only SYNC_ADJUST remains active during the MA calibration session;
            // SENDSPIN_STATIC_DELAY was zeroed by start_session.
            int activeDelay = (in.delayKind == DelayKind.SYNC_ADJUST) ? in.currentConfigMs : 0;
            uncomp[i] = relMeasured[i] + activeDelay;
            if (uncomp[i] < minUncomp) minUncomp = uncomp[i];
            if (uncomp[i] > maxUncomp) maxUncomp = uncomp[i];
            switch (in.delayKind) {
                case SENDSPIN_STATIC_DELAY:
                    hasSendspin = true;
                    if (uncomp[i] < minSendspinUncomp) minSendspinUncomp = uncomp[i];
                    break;
                case SYNC_ADJUST:
                    hasSyncAdjust = true;
                    if (uncomp[i] > maxSyncUncomp) maxSyncUncomp = uncomp[i];
                    if (uncomp[i] < minSyncUncomp) minSyncUncomp = uncomp[i];
                    break;
                case FIXED_MANUAL:
                    hasFixed = true;
                    sumFixedUncomp += uncomp[i];
                    fixedCount++;
                    break;
            }
        }

        double anchorR;
        String resolvedAnchorId = null;
        String resolvedAnchorName = null;

        if (anchorIdx >= 0) {
            // Follow-Anchor mode:
            // Anchor's effective playback arrival is (uncomp[A] - D_A).
            // Setting anchorR = uncomp[A] - D_A ensures every follower N satisfies:
            //   uncomp[N] - target[N] == uncomp[A] - D_A
            //   => target[N] = round(uncomp[N] - anchorR) = round(D_A + uncomp[N] - uncomp[A])
            // while target[A] stays identically D_A (untouched).
            SpeakerInput anchorIn = inputs.get(anchorIdx);
            int anchorSavedDelay = (anchorIn.delayKind == DelayKind.FIXED_MANUAL) ? 0 : anchorIn.currentConfigMs;
            anchorR = uncomp[anchorIdx] - anchorSavedDelay;
            resolvedAnchorId = anchorIn.playerId;
            resolvedAnchorName = anchorIn.name;
        } else if (hasFixed) {
            anchorR = sumFixedUncomp / fixedCount;
            if (hasSendspin && anchorR > minSendspinUncomp) {
                anchorR = minSendspinUncomp;
            }
        } else if (hasSendspin && hasSyncAdjust) {
            anchorR = minUncomp;
            if (maxSyncUncomp - anchorR > MAX_SYNC_ADJUST) {
                double neededR = maxSyncUncomp - MAX_SYNC_ADJUST;
                double maxAllowedR = Math.min(minSendspinUncomp, minSyncUncomp - MIN_SYNC_ADJUST);
                anchorR = Math.min(neededR, maxAllowedR);
            }
        } else if (hasSyncAdjust) {
            if (maxUncomp - minUncomp <= MAX_SYNC_ADJUST) {
                anchorR = minUncomp;
            } else {
                anchorR = 0.5 * (minUncomp + maxUncomp);
            }
        } else {
            anchorR = minUncomp;
        }

        List<SpeakerSolution> solutions = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            SpeakerInput in = inputs.get(i);
            boolean isAnchor = (i == anchorIdx);
            int rawTarget;
            int target;
            boolean clamped = false;
            boolean sendspinNegBlocked = false;

            if (isAnchor) {
                rawTarget = in.currentConfigMs;
                target = in.currentConfigMs;
            } else {
                rawTarget = (int) Math.round(uncomp[i] - anchorR);
                target = rawTarget;
                if (in.delayKind == DelayKind.SENDSPIN_STATIC_DELAY) {
                    if (target < MIN_STATIC_DELAY) {
                        target = MIN_STATIC_DELAY;
                        clamped = true;
                        sendspinNegBlocked = (anchorIdx >= 0);
                    }
                    if (target > MAX_STATIC_DELAY) {
                        target = MAX_STATIC_DELAY;
                        clamped = true;
                    }
                } else if (in.delayKind == DelayKind.SYNC_ADJUST) {
                    if (target < MIN_SYNC_ADJUST) { target = MIN_SYNC_ADJUST; clamped = true; }
                    if (target > MAX_SYNC_ADJUST) { target = MAX_SYNC_ADJUST; clamped = true; }
                }
            }

            boolean highJitter = stats[i].stdDevMs > HIGH_JITTER_THRESHOLD_MS;
            solutions.add(new SpeakerSolution(
                    in.playerId,
                    in.name,
                    in.delayKind,
                    in.configKey,
                    isAnchor,
                    in.currentConfigMs,
                    rawTarget,
                    target,
                    relMeasured[i],
                    uncomp[i] - minUncomp,
                    stats[i].stdDevMs,
                    stats[i].medianSnr,
                    stats[i].keptCount,
                    stats[i].totalCount,
                    clamped,
                    sendspinNegBlocked,
                    highJitter
            ));
        }

        return new CalibrationSolution(
                resolvedAnchorId,
                resolvedAnchorName,
                driftMsPerSec * 1000.0,
                maxUncomp - minUncomp,
                solutions
        );
    }

    public static Map<String, Double> buildSendspinApplyOffsets(CalibrationSolution solution) {
        Map<String, Double> offsets = new LinkedHashMap<>();
        int minSendspin = Integer.MAX_VALUE;
        boolean hasNonSendspin = false;
        for (SpeakerSolution s : solution.speakers) {
            if (s.delayKind == DelayKind.SENDSPIN_STATIC_DELAY) {
                if (s.targetConfigMs < minSendspin) minSendspin = s.targetConfigMs;
            } else {
                hasNonSendspin = true;
            }
        }
        for (SpeakerSolution s : solution.speakers) {
            if (s.delayKind == DelayKind.SENDSPIN_STATIC_DELAY) {
                offsets.put(s.playerId, (double) s.targetConfigMs);
            } else {
                offsets.put(s.playerId, 0.0);
            }
        }
        if (!hasNonSendspin && minSendspin > 0 && minSendspin < Integer.MAX_VALUE) {
            for (SpeakerSolution s : solution.speakers) {
                offsets.put(s.playerId, (double) (s.targetConfigMs - minSendspin));
            }
        }
        return offsets;
    }
}
