package com.dianxing.phonebridge.ui;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.FrameLayout;

/** 固定 16:9 宽高比的容器，用于相机预览区域。 */
public class AspectFrameLayout extends FrameLayout {
    private static final float RATIO = 16f / 9f;

    public AspectFrameLayout(Context context) {
        super(context);
    }

    public AspectFrameLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public AspectFrameLayout(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int maxWidth = MeasureSpec.getSize(widthMeasureSpec);
        int maxHeight = MeasureSpec.getSize(heightMeasureSpec);
        int heightMode = MeasureSpec.getMode(heightMeasureSpec);
        int width;
        int height;
        if (heightMode == MeasureSpec.UNSPECIFIED) {
            width = maxWidth;
            height = (int) (width / RATIO + 0.5f);
        } else {
            // Fill the height offered by the weighted parent (the preview page does),
            // then trim the width if the column is narrower, keeping 16:9.
            height = maxHeight;
            width = (int) (height * RATIO + 0.5f);
            if (width > maxWidth) {
                width = maxWidth;
                height = (int) (width / RATIO + 0.5f);
            }
        }
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
    }
}
