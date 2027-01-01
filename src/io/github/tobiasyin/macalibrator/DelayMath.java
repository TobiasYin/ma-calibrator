package io.github.tobiasyin.macalibrator;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Circular phase statistics, quartz crystal clock-drift compensation,
 * circular unwrapping, half-period (>500 ms) alias resolution, and unified
 * Music Assistant delay solver.
 *
 * Supports two calibration modes:
 * 1. Full Group Mode (anchorPlayerId == null):
 *    Aligns all measured speakers together from scratch.
 * 2. Follow Anchor Mode (anchorPlayerId != null):
 *    Keeps the selected anchor speaker's existing delay UNCHANGED and computes
 *    exact target delays for follower speaker(s) so their effective acoustic
 *    arrival matches the anchor speaker — including speakers with >500 ms
 *    latency (e.g. Bluetooth A2DP) that wrap past MA's 1.000 s half-period!
 *
 * Sign convention verified across Music Assistant 2.11+ source:
 * - Positive static_delay AND positive sync_adjust BOTH make the speaker play EARLIER
 *   (compensating for a speaker whose acoustic chirp arrived LATER).
 */
public final class DelayMath {
    public static final double PERIOD_MS = 1000.0;
    public static final double OUTLIER_THRESHOLD_MS = 12.0;
    public static final double HIGH_JITTER_THRESHOLD_MS = 3.0;
    // Sendspin followers with shortest-arc target < -100 ms are physically wrapped past 500 ms
    public static final double SENDSPIN_AUTO_UNWRAP_THRESHOLD_MS = -100.0;
    public static final int MIN_SYNC_ADJUST = -500;
    public static final int MAX_SYNC_ADJUST = 500;
    public static final int MIN_STATIC_DELAY = 0;
    public static final int MAX_STATIC_DELAY = 5000;

    private DelayMath() {}

    public static final class ChirpSample {
        public final double captureTimeSec;
        public final double phaseMs;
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
        public final String configKey;
        public final int currentConfigMs;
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
        public final int periodShiftPeriods; // integer multiples of 1000 ms applied (+1 = +1000 ms)
        public final boolean autoPeriodUnwrapped;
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
                               int periodShiftPeriods, boolean autoPeriodUnwrapped,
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
            this.periodShiftPeriods = periodShiftPeriods;
            this.autoPeriodUnwrapped = autoPeriodUnwrapped;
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
        public final String anchorPlayerId;
        public final String anchorName;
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

    /** Signed shortest circular difference (a - b) in (-500, +500]. */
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

    public static CalibrationSolution solve(List<SpeakerInput> inputs) {
        return solve(inputs, null, null);
    }

    public static CalibrationSolution solve(List<SpeakerInput> inputs, String anchorPlayerId) {
        return solve(inputs, anchorPlayerId, null);
    }

    /**
     * Solves calibration delays with optional Follow-Anchor mode and optional manual
     * per-speaker +/-1000 ms period shift overrides (to resolve >500 ms latency speakers).
     *
     * @param inputs              measured speakers
     * @param anchorPlayerId      optional anchor playerId to keep unchanged (Follow-Anchor mode)
     * @param manualPeriodShifts  optional map of playerId -> integer period shift (-1, 0, +1, +2)
     */
    public static CalibrationSolution solve(List<SpeakerInput> inputs,
                                            String anchorPlayerId,
                                            Map<String, Integer> manualPeriodShifts) {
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

        if (anchorIdx >= 0) {
            return solveFollowAnchor(inputs, stats, phases, driftMsPerSec, anchorIdx, manualPeriodShifts);
        }
        return solveFullGroup(inputs, stats, phases, driftMsPerSec, manualPeriodShifts);
    }

    private static CalibrationSolution solveFollowAnchor(List<SpeakerInput> inputs,
                                                         SpeakerStats[] stats,
                                                         double[] phases,
                                                         double driftMsPerSec,
                                                         int anchorIdx,
                                                         Map<String, Integer> manualPeriodShifts) {
        int n = inputs.size();
        SpeakerInput anchorIn = inputs.get(anchorIdx);
        int anchorActive = (anchorIn.delayKind == DelayKind.SYNC_ADJUST) ? anchorIn.currentConfigMs : 0;
        int anchorSaved = (anchorIn.delayKind == DelayKind.FIXED_MANUAL) ? 0 : anchorIn.currentConfigMs;

        double[] rawTargets = new double[n];
        int[] appliedPeriods = new int[n];
        boolean[] autoUnwrapped = new boolean[n];
        double[] relFromAnchor = new double[n];

        double minTarget = Double.POSITIVE_INFINITY;
        double maxTarget = Double.NEGATIVE_INFINITY;

        for (int i = 0; i < n; i++) {
            SpeakerInput in = inputs.get(i);
            if (i == anchorIdx) {
                rawTargets[i] = in.currentConfigMs;
                appliedPeriods[i] = 0;
                autoUnwrapped[i] = false;
                relFromAnchor[i] = 0.0;
            } else {
                double rawDiff = circularDiffMs(phases[i], phases[anchorIdx]); // (-500, +500]
                int followerActive = (in.delayKind == DelayKind.SYNC_ADJUST) ? in.currentConfigMs : 0;
                // Base target assuming arrival difference is shortest circular arc rawDiff:
                double baseTarget = (anchorSaved - anchorActive + followerActive) + rawDiff;

                int autoK = 0;
                boolean wasAuto = false;

                if (in.delayKind == DelayKind.SYNC_ADJUST) {
                    // SYNC_ADJUST lives in [-500, +500] (width 1000 ms), so there is a UNIQUE
                    // alias in (-500, +500]! Automatically wrap baseTarget into (-500, +500]
                    // (critical when the anchor is a >500 ms Bluetooth/Sendspin speaker!).
                    double wrapped = circularDiffMs(baseTarget, 0.0);
                    autoK = (int) Math.round((wrapped - baseTarget) / PERIOD_MS);
                    wasAuto = (autoK != 0);
                } else if (in.delayKind == DelayKind.SENDSPIN_STATIC_DELAY) {
                    // Native Sendspin static_delay is in [0, 5000] and CANNOT be negative.
                    if (in.currentConfigMs >= 350) {
                        // Speaker already carried a high static_delay (e.g. 535 ms or 1200 ms):
                        // pick k >= 0 giving non-negative target closest to its prior delay.
                        int bestK = 0;
                        double bestDist = Double.POSITIVE_INFINITY;
                        for (int k = -1; k <= 5; k++) {
                            double cand = baseTarget + k * PERIOD_MS;
                            if (cand >= SENDSPIN_AUTO_UNWRAP_THRESHOLD_MS && cand <= MAX_STATIC_DELAY) {
                                double dist = Math.abs(cand - in.currentConfigMs);
                                if (dist < bestDist) {
                                    bestDist = dist;
                                    bestK = k;
                                }
                            }
                        }
                        autoK = bestK;
                        wasAuto = (autoK != 0);
                    } else if (baseTarget < SENDSPIN_AUTO_UNWRAP_THRESHOLD_MS) {
                        // Shortest arc says >100 ms faster than anchor — physically a >500 ms
                        // slow speaker (e.g. Bluetooth A2DP) folded across the 1 s half-period!
                        autoK = (int) Math.ceil((SENDSPIN_AUTO_UNWRAP_THRESHOLD_MS - baseTarget) / PERIOD_MS);
                        if (autoK < 1) autoK = 1;
                        wasAuto = true;
                    }
                }

                int extraManualK = 0;
                if (manualPeriodShifts != null && manualPeriodShifts.containsKey(in.playerId)) {
                    extraManualK = manualPeriodShifts.get(in.playerId);
                }
                int totalK = autoK + extraManualK;
                appliedPeriods[i] = totalK;
                autoUnwrapped[i] = wasAuto && (extraManualK == 0);
                rawTargets[i] = baseTarget + totalK * PERIOD_MS;
                relFromAnchor[i] = rawDiff + totalK * PERIOD_MS;
            }
            if (rawTargets[i] < minTarget) minTarget = rawTargets[i];
            if (rawTargets[i] > maxTarget) maxTarget = rawTargets[i];
        }

        List<SpeakerSolution> solutions = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            SpeakerInput in = inputs.get(i);
            boolean isAnchor = (i == anchorIdx);
            int rawTarget = (int) Math.round(rawTargets[i]);
            int target = rawTarget;
            boolean clamped = false;
            boolean sendspinNegBlocked = false;

            if (!isAnchor) {
                if (in.delayKind == DelayKind.SENDSPIN_STATIC_DELAY) {
                    if (target < MIN_STATIC_DELAY) {
                        target = MIN_STATIC_DELAY;
                        clamped = true;
                        sendspinNegBlocked = true;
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
                    appliedPeriods[i],
                    autoUnwrapped[i],
                    relFromAnchor[i],
                    rawTargets[i] - minTarget,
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
                anchorIn.playerId,
                anchorIn.name,
                driftMsPerSec * 1000.0,
                maxTarget - minTarget,
                solutions
        );
    }

    private static CalibrationSolution solveFullGroup(List<SpeakerInput> inputs,
                                                      SpeakerStats[] stats,
                                                      double[] phases,
                                                      double driftMsPerSec,
                                                      Map<String, Integer> manualPeriodShifts) {
        int n = inputs.size();
        double[] relMeasured = unwrapCircularPhases(phases);

        int[] appliedPeriods = new int[n];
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
            int kShift = (manualPeriodShifts != null && manualPeriodShifts.containsKey(in.playerId))
                    ? manualPeriodShifts.get(in.playerId) : 0;
            appliedPeriods[i] = kShift;
            int activeDelay = (in.delayKind == DelayKind.SYNC_ADJUST) ? in.currentConfigMs : 0;
            uncomp[i] = relMeasured[i] + activeDelay + kShift * PERIOD_MS;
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
        if (hasFixed) {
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
            int rawTarget = (int) Math.round(uncomp[i] - anchorR);
            int target = rawTarget;
            boolean clamped = false;
            if (in.delayKind == DelayKind.SENDSPIN_STATIC_DELAY) {
                if (target < MIN_STATIC_DELAY) { target = MIN_STATIC_DELAY; clamped = true; }
                if (target > MAX_STATIC_DELAY) { target = MAX_STATIC_DELAY; clamped = true; }
            } else if (in.delayKind == DelayKind.SYNC_ADJUST) {
                if (target < MIN_SYNC_ADJUST) { target = MIN_SYNC_ADJUST; clamped = true; }
                if (target > MAX_SYNC_ADJUST) { target = MAX_SYNC_ADJUST; clamped = true; }
            }

            boolean highJitter = stats[i].stdDevMs > HIGH_JITTER_THRESHOLD_MS;
            solutions.add(new SpeakerSolution(
                    in.playerId,
                    in.name,
                    in.delayKind,
                    in.configKey,
                    false,
                    in.currentConfigMs,
                    rawTarget,
                    target,
                    appliedPeriods[i],
                    false,
                    relMeasured[i] + appliedPeriods[i] * PERIOD_MS,
                    uncomp[i] - minUncomp,
                    stats[i].stdDevMs,
                    stats[i].medianSnr,
                    stats[i].keptCount,
                    stats[i].totalCount,
                    clamped,
                    false,
                    highJitter
            ));
        }

        return new CalibrationSolution(
                null,
                null,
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
