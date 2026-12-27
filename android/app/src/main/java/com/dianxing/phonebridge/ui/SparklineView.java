package com.dianxing.phonebridge.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

/** CPU 使用率实时趋势迷你折线图（数据来自电脑端 pc_stats 真实采样）。 */
public class SparklineView extends View {
    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float[] data = new float[0];

    public SparklineView(Context context) {
        super(context);
        init();
    }

    public SparklineView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public SparklineView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        linePaint.setColor(0xFFC9F36A);
        linePaint.setStyle(Paint.Style.STROKE);
        linePaint.setStrokeWidth(dp(2f));
        linePaint.setStrokeJoin(Paint.Join.ROUND);
        linePaint.setStrokeCap(Paint.Cap.ROUND);
        fillPaint.setStyle(Paint.Style.FILL);
        gridPaint.setColor(0x22FFFFFF);
        gridPaint.setStrokeWidth(dp(1f));
    }

    public void setData(float[] values) {
        data = values == null ? new float[0] : values;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float pad = dp(4f);

        // 三条参考网格线
        for (int i = 1; i <= 3; i++) {
            float y = pad + (h - pad * 2) * i / 4f;
            canvas.drawLine(pad, y, w - pad, y, gridPaint);
        }

        if (data.length < 2) {
            return;
        }

        int n = data.length;
        float stepX = (w - pad * 2) / (float) (n - 1);
        Path line = new Path();
        Path area = new Path();
        float baseY = h - pad;
        area.moveTo(pad, baseY);
        for (int i = 0; i < n; i++) {
            float v = Math.max(0f, Math.min(100f, data[i])) / 100f;
            float x = pad + stepX * i;
            float y = pad + (h - pad * 2) * (1f - v);
            if (i == 0) {
                line.moveTo(x, y);
            } else {
                line.lineTo(x, y);
            }
            area.lineTo(x, y);
        }
        area.lineTo(pad + stepX * (n - 1), baseY);
        area.close();

        fillPaint.setShader(new LinearGradient(0, pad, 0, h, new int[] { 0x55C9F36A, 0x00C9F36A }, null, Shader.TileMode.CLAMP));
        canvas.drawPath(area, fillPaint);
        canvas.drawPath(line, linePaint);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
