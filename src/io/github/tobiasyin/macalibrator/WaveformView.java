package io.github.tobiasyin.macalibrator;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

/**
 * Real-time matched-filter Hilbert envelope oscilloscope (0..1000 ms window).
 * Displays the chirp correlation peak each second.
 */
public final class WaveformView extends View {
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint peakPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path linePath = new Path();
    private final Path fillPath = new Path();
    private final RectF bgRect = new RectF();

    private float[] envelope = null;
    private int peakBin = -1;
    private boolean peakValid = false;
    private String overlayText;

    public WaveformView(Context context) {
        super(context);
        float dp = context.getResources().getDisplayMetrics().density;
        this.overlayText = context.getString(R.string.waveform_waiting);

        bgPaint.setColor(Color.parseColor("#0B0F17"));
        gridPaint.setColor(Color.parseColor("#1E293B"));
        gridPaint.setStrokeWidth(1f * dp);

        linePaint.setStyle(Paint.Style.STROKE);
        linePaint.setStrokeWidth(2f * dp);
        linePaint.setColor(Color.parseColor("#38BDF8"));

        fillPaint.setStyle(Paint.Style.FILL);

        peakPaint.setStyle(Paint.Style.STROKE);
        peakPaint.setStrokeWidth(1.5f * dp);
        peakPaint.setColor(Color.parseColor("#22C55E"));

        textPaint.setColor(Color.parseColor("#94A3B8"));
        textPaint.setTextSize(11f * dp);
    }

    public void updateEnvelope(float[] env, int peakBin, boolean valid, String overlay) {
        this.envelope = env;
        this.peakBin = peakBin;
        this.peakValid = valid;
        this.overlayText = overlay;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) return;

        float dp = getResources().getDisplayMetrics().density;
        float r = 10f * dp;
        bgRect.set(0, 0, w, h);
        canvas.drawRoundRect(bgRect, r, r, bgPaint);

        float padL = 8f * dp;
        float padR = 8f * dp;
        float padT = 22f * dp;
        float padB = 10f * dp;
        float plotW = w - padL - padR;
        float plotH = h - padT - padB;

        for (int i = 1; i <= 3; i++) {
            float gx = padL + plotW * (i / 4f);
            canvas.drawLine(gx, padT, gx, h - padB, gridPaint);
        }
        canvas.drawLine(padL, h - padB, w - padR, h - padB, gridPaint);

        if (overlayText != null) {
            canvas.drawText(overlayText, padL + 2f * dp, 15f * dp, textPaint);
        }

        if (envelope == null || envelope.length < 2) {
            return;
        }

        int n = envelope.length;
        linePath.reset();
        fillPath.reset();
        fillPath.moveTo(padL, h - padB);

        for (int i = 0; i < n; i++) {
            float x = padL + plotW * ((float) i / (n - 1));
            float val = Math.max(0f, Math.min(1f, envelope[i]));
            float y = (h - padB) - val * plotH;
            if (i == 0) {
                linePath.moveTo(x, y);
            } else {
                linePath.lineTo(x, y);
            }
            fillPath.lineTo(x, y);
        }
        fillPath.lineTo(padL + plotW, h - padB);
        fillPath.close();

        int strokeColor = peakValid ? Color.parseColor("#22C55E") : Color.parseColor("#38BDF8");
        linePaint.setColor(strokeColor);
        fillPaint.setShader(new LinearGradient(
                0, padT, 0, h - padB,
                peakValid ? Color.parseColor("#4422C55E") : Color.parseColor("#3338BDF8"),
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP
        ));
        canvas.drawPath(fillPath, fillPaint);
        canvas.drawPath(linePath, linePaint);

        if (peakValid && peakBin >= 0 && peakBin < n) {
            float px = padL + plotW * ((float) peakBin / (n - 1));
            canvas.drawLine(px, padT, px, h - padB, peakPaint);
        }
    }
}
