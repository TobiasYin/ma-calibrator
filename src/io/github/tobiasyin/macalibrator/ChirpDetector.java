package io.github.tobiasyin.macalibrator;

/**
 * Exact matched-filter chirp detector for Music Assistant Sendspin Calibration.
 *
 * Mirrors music_assistant/providers/sendspin/calibration_chirp.py:
 * - SAMPLE_RATE = 48000 Hz
 * - PERIOD_FRAMES = 48000 (1.000 s)
 * - CHIRP_FRAMES = 2880 (60 ms)
 * - Hann-windowed logarithmic sine sweep from 500 Hz to 8000 Hz
 *
 * Uses a 65536-point Radix-2 FFT matched filter + frequency-domain Hilbert
 * envelope (phase/polarity invariant) + early direct-path peak picking +
 * parabolic subsample interpolation for <0.1 ms precision in reverberant rooms.
 */
public final class ChirpDetector {
    public static final int SAMPLE_RATE = 48000;
    public static final int PERIOD_FRAMES = 48000;
    public static final int CHIRP_FRAMES = 2880; // 60 ms
    public static final int WINDOW_FRAMES = PERIOD_FRAMES + CHIRP_FRAMES; // 50880 overlap window
    public static final int FFT_SIZE = 65536;
    public static final double CHIRP_START_HZ = 500.0;
    public static final double CHIRP_END_HZ = 8000.0;

    // Minimum SNR (peak / noise RMS outside guard band) to accept a chirp
    public static final double MIN_SNR = 6.5;

    private final double[] templateConjRe = new double[FFT_SIZE];
    private final double[] templateConjIm = new double[FFT_SIZE];

    private final double[] fftRe = new double[FFT_SIZE];
    private final double[] fftIm = new double[FFT_SIZE];
    private final float[] envelope = new float[PERIOD_FRAMES];

    private final int[] bitRev = new int[FFT_SIZE];
    private final double[] cosTable = new double[FFT_SIZE / 2];
    private final double[] sinTable = new double[FFT_SIZE / 2];

    public static final class DetectionResult {
        public final boolean valid;
        public final double offsetSamples;     // [0, 48000) subsample index within period
        public final double offsetMs;          // offsetSamples * 1000.0 / 48000.0
        public final double snr;               // Peak / robust noise floor
        public final double rmsDbfs;           // Input RMS in dBFS
        public final float[] previewEnvelope;  // Downsampled envelope (240 bins) for UI display
        public final int previewPeakBin;       // Peak bin index in previewEnvelope

        public DetectionResult(boolean valid, double offsetSamples, double snr,
                               double rmsDbfs, float[] previewEnvelope, int previewPeakBin) {
            this.valid = valid;
            this.offsetSamples = offsetSamples;
            this.offsetMs = offsetSamples * 1000.0 / SAMPLE_RATE;
            this.snr = snr;
            this.rmsDbfs = rmsDbfs;
            this.previewEnvelope = previewEnvelope;
            this.previewPeakBin = previewPeakBin;
        }
    }

    public ChirpDetector() {
        initFftTables();
        buildTemplateSpectrum();
    }

    private void initFftTables() {
        int bits = Integer.numberOfTrailingZeros(FFT_SIZE);
        for (int i = 0; i < FFT_SIZE; i++) {
            bitRev[i] = Integer.reverse(i) >>> (32 - bits);
        }
        for (int i = 0; i < FFT_SIZE / 2; i++) {
            double angle = -2.0 * Math.PI * i / FFT_SIZE;
            cosTable[i] = Math.cos(angle);
            sinTable[i] = Math.sin(angle);
        }
    }

    /**
     * Generates the exact Music Assistant chirp waveform (unit-energy normalized).
     */
    public static double[] generateChirpTemplate() {
        double[] t = new double[CHIRP_FRAMES];
        double sweepRatioLog = Math.log(CHIRP_END_HZ / CHIRP_START_HZ);
        double duration = (double) CHIRP_FRAMES / SAMPLE_RATE;
        double scale = 2.0 * Math.PI * CHIRP_START_HZ * duration / sweepRatioLog;
        double energy = 0.0;
        for (int frame = 0; frame < CHIRP_FRAMES; frame++) {
            double window = 0.5 * (1.0 - Math.cos(2.0 * Math.PI * frame / CHIRP_FRAMES));
            double progress = (double) frame / CHIRP_FRAMES;
            double phase = scale * (Math.exp(progress * sweepRatioLog) - 1.0);
            double v = window * Math.sin(phase);
            t[frame] = v;
            energy += v * v;
        }
        double norm = Math.sqrt(energy);
        for (int frame = 0; frame < CHIRP_FRAMES; frame++) {
            t[frame] /= norm;
        }
        return t;
    }

    private void buildTemplateSpectrum() {
        double[] tmpl = generateChirpTemplate();
        for (int i = 0; i < FFT_SIZE; i++) {
            templateConjRe[i] = (i < CHIRP_FRAMES) ? tmpl[i] : 0.0;
            templateConjIm[i] = 0.0;
        }
        fft(templateConjRe, templateConjIm, false);
        for (int i = 0; i < FFT_SIZE; i++) {
            templateConjIm[i] = -templateConjIm[i];
        }
    }

    /**
     * Analyzes one overlapping audio block of length >= WINDOW_FRAMES (50880 samples).
     * Finds the chirp onset lag in [0, 48000) samples relative to samples[0].
     */
    public DetectionResult detect(short[] samples, int offset, int length) {
        if (length < WINDOW_FRAMES) {
            throw new IllegalArgumentException("Need at least " + WINDOW_FRAMES + " samples");
        }

        double sum = 0.0;
        for (int i = 0; i < WINDOW_FRAMES; i++) {
            sum += samples[offset + i];
        }
        double mean = sum / WINDOW_FRAMES;

        double sumSq = 0.0;
        for (int i = 0; i < WINDOW_FRAMES; i++) {
            double v = (samples[offset + i] - mean) / 32768.0;
            fftRe[i] = v;
            fftIm[i] = 0.0;
            if (i < PERIOD_FRAMES) {
                sumSq += v * v;
            }
        }
        for (int i = WINDOW_FRAMES; i < FFT_SIZE; i++) {
            fftRe[i] = 0.0;
            fftIm[i] = 0.0;
        }

        double rms = Math.sqrt(sumSq / PERIOD_FRAMES);
        double rmsDbfs = 20.0 * Math.log10(Math.max(rms, 1e-6));

        fft(fftRe, fftIm, false);

        // Matched filter + frequency-domain Hilbert analytic signal
        int half = FFT_SIZE / 2;
        for (int i = 0; i < FFT_SIZE; i++) {
            if (i > half) {
                fftRe[i] = 0.0;
                fftIm[i] = 0.0;
                continue;
            }
            double xr = fftRe[i];
            double xi = fftIm[i];
            double hr = templateConjRe[i];
            double hi = templateConjIm[i];
            double pr = xr * hr - xi * hi;
            double pi = xr * hi + xi * hr;
            if (i > 0 && i < half) {
                pr *= 2.0;
                pi *= 2.0;
            }
            fftRe[i] = pr;
            fftIm[i] = pi;
        }

        fft(fftRe, fftIm, true);

        int globalPeakIdx = 0;
        float globalPeakVal = 0.0f;
        for (int i = 0; i < PERIOD_FRAMES; i++) {
            float mag = (float) Math.hypot(fftRe[i], fftIm[i]);
            envelope[i] = mag;
            if (mag > globalPeakVal) {
                globalPeakVal = mag;
                globalPeakIdx = i;
            }
        }

        int guard = 3840; // +/- 80 ms guard band
        double noiseSumSq = 0.0;
        int noiseCount = 0;
        for (int i = 0; i < PERIOD_FRAMES; i++) {
            int dist = Math.abs(i - globalPeakIdx);
            if (dist > PERIOD_FRAMES / 2) {
                dist = PERIOD_FRAMES - dist;
            }
            if (dist > guard) {
                double e = envelope[i];
                noiseSumSq += e * e;
                noiseCount++;
            }
        }
        double noiseRms = (noiseCount > 0) ? Math.sqrt(noiseSumSq / noiseCount) : 1e-9;
        double snr = (noiseRms > 1e-12) ? (globalPeakVal / noiseRms) : 0.0;

        // Direct-path early-peak selection (within 20 ms ahead of global peak)
        int peakIdx = globalPeakIdx;
        double earlyThreshold = Math.max(globalPeakVal * 0.55, noiseRms * MIN_SNR);
        int lookback = 960; // 20 ms
        int earliestStrong = -1;
        for (int back = lookback; back >= 1; back--) {
            int idx = globalPeakIdx - back;
            if (idx < 0) idx += PERIOD_FRAMES;
            float val = envelope[idx];
            if (val >= earlyThreshold) {
                int prev = (idx == 0) ? PERIOD_FRAMES - 1 : idx - 1;
                int next = (idx == PERIOD_FRAMES - 1) ? 0 : idx + 1;
                if (val >= envelope[prev] && val >= envelope[next]) {
                    earliestStrong = idx;
                    break;
                }
            }
        }
        if (earliestStrong >= 0) {
            peakIdx = earliestStrong;
        }

        // Parabolic subsample interpolation
        int prev = (peakIdx == 0) ? PERIOD_FRAMES - 1 : peakIdx - 1;
        int next = (peakIdx == PERIOD_FRAMES - 1) ? 0 : peakIdx + 1;
        double y0 = envelope[prev];
        double y1 = envelope[peakIdx];
        double y2 = envelope[next];
        double denom = (y0 - 2.0 * y1 + y2);
        double delta = 0.0;
        if (Math.abs(denom) > 1e-12) {
            delta = 0.5 * (y0 - y2) / denom;
            if (delta < -0.5) delta = -0.5;
            if (delta > 0.5) delta = 0.5;
        }
        double refinedSample = peakIdx + delta;
        if (refinedSample < 0.0) refinedSample += PERIOD_FRAMES;
        if (refinedSample >= PERIOD_FRAMES) refinedSample -= PERIOD_FRAMES;

        int bins = 240;
        float[] preview = new float[bins];
        int step = PERIOD_FRAMES / bins;
        float maxBinVal = 1e-9f;
        for (int b = 0; b < bins; b++) {
            float m = 0f;
            int start = b * step;
            for (int j = 0; j < step; j++) {
                float v = envelope[start + j];
                if (v > m) m = v;
            }
            preview[b] = m;
            if (m > maxBinVal) maxBinVal = m;
        }
        for (int b = 0; b < bins; b++) {
            preview[b] /= maxBinVal;
        }
        int previewPeakBin = Math.min(bins - 1, Math.max(0, (int) (refinedSample / step)));

        boolean valid = (snr >= MIN_SNR) && (globalPeakVal > 1e-4f);
        return new DetectionResult(valid, refinedSample, snr, rmsDbfs, preview, previewPeakBin);
    }

    private void fft(double[] re, double[] im, boolean inverse) {
        int n = FFT_SIZE;
        for (int i = 0; i < n; i++) {
            int j = bitRev[i];
            if (j > i) {
                double tr = re[i]; re[i] = re[j]; re[j] = tr;
                double ti = im[i]; im[i] = im[j]; im[j] = ti;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            int halfLen = len >>> 1;
            int step = n / len;
            for (int i = 0; i < n; i += len) {
                int twIdx = 0;
                for (int j = 0; j < halfLen; j++) {
                    double wr = cosTable[twIdx];
                    double wi = inverse ? -sinTable[twIdx] : sinTable[twIdx];
                    twIdx += step;

                    int u = i + j;
                    int v = u + halfLen;
                    double vr = re[v] * wr - im[v] * wi;
                    double vi = re[v] * wi + im[v] * wr;

                    re[v] = re[u] - vr;
                    im[v] = im[u] - vi;
                    re[u] += vr;
                    im[u] += vi;
                }
            }
        }
        if (inverse) {
            double invN = 1.0 / n;
            for (int i = 0; i < n; i++) {
                re[i] *= invN;
                im[i] *= invN;
            }
        }
    }
}
