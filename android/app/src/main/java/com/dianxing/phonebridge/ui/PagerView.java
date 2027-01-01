package com.dianxing.phonebridge.ui;

import android.content.Context;
import android.graphics.Rect;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;

/**
 * 横屏横向翻页容器：内部是一个横向 LinearLayout，每个子页面宽度 = 视口宽度。
 * 支持左右拖动、快速滑动（fling）翻页、松手自动吸附到最近页面；与页面内竖直滚动互不干扰。
 */
public class PagerView extends HorizontalScrollView {

    public interface OnPageChangedListener {
        void onPageChanged(int index);
    }

    private final GestureDetector detector;
    private LinearLayout strip;
    private OnPageChangedListener listener;
    private int pageCount = 0;
    private int pageIndex = 0;
    private int dragPage = 0;
    private int pageWidth = 0;
    private boolean flingHandled = false;

    public PagerView(Context context) {
        super(context);
        detector = buildDetector(context);
        init();
    }

    public PagerView(Context context, AttributeSet attrs) {
        super(context, attrs);
        detector = buildDetector(context);
        init();
    }

    public PagerView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        detector = buildDetector(context);
        init();
    }

    private void init() {
        setHorizontalScrollBarEnabled(false);
        setVerticalScrollBarEnabled(false);
        setOverScrollMode(OVER_SCROLL_NEVER);
        setFillViewport(true);
        setSmoothScrollingEnabled(true);
    }

    private GestureDetector buildDetector(Context context) {
        return new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float velocityX, float velocityY) {
                if (e1 == null || e2 == null) {
                    return false;
                }
                if (Math.abs(velocityX) > Math.abs(velocityY) && Math.abs(velocityX) > 320f) {
                    int target = pageIndex + (velocityX < 0 ? 1 : -1);
                    flingHandled = true;
                    snapToPage(target, true);
                    return true;
                }
                return false;
            }
        });
    }

    public void setOnPageChangedListener(OnPageChangedListener l) {
        listener = l;
    }

    @Override
    protected void onFinishInflate() {
        super.onFinishInflate();
        if (getChildCount() > 0 && getChildAt(0) instanceof LinearLayout) {
            strip = (LinearLayout) getChildAt(0);
            pageCount = strip.getChildCount();
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (strip == null || w <= 0) {
            return;
        }
        pageWidth = w;
        for (int i = 0; i < strip.getChildCount(); i++) {
            ViewGroup.LayoutParams lp = strip.getChildAt(i).getLayoutParams();
            lp.width = w;
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT;
            strip.getChildAt(i).setLayoutParams(lp);
        }
        ViewGroup.LayoutParams slp = strip.getLayoutParams();
        slp.width = w * Math.max(1, strip.getChildCount());
        slp.height = ViewGroup.LayoutParams.MATCH_PARENT;
        strip.setLayoutParams(slp);
        final int x = pageIndex * pageWidth;
        post(new Runnable() {
            @Override
            public void run() {
                scrollTo(x, 0);
            }
        });
    }

    /**
     * 页面切换只通过右侧导航点击完成，不响应横向滑动（模块内部的横向滑动由卡片自身处理）。
     */
    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        return false;
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        return false;
    }

    /**
     * 页面切换只由右侧导航控制。禁止 HorizontalScrollView 因页面里的输入框/按钮获得焦点
     * 或布局变化而自动“把焦点控件滚回可见区域”——否则会把已切到新页的 PagerView
     * 又拉回旧页（本机曾出现停在两页中间、导航高亮与内容不一致）。
     */
    @Override
    public boolean requestChildRectangleOnScreen(View child, Rect rectangle, boolean immediate) {
        return false;
    }

    @Override
    protected void onScrollChanged(int l, int t, int oldl, int oldt) {
        super.onScrollChanged(l, t, oldl, oldt);
        if (pageWidth > 0 && strip != null) {
            // 拖动过程中只记录吸附目标，不改变逻辑页索引，避免导航高亮闪烁
            dragPage = clamp(Math.round(l / (float) pageWidth));
        }
    }

    /** 松手后没有触发 fling 时，按当前滚动位置吸附到最近页。 */
    private int nearestPage() {
        if (pageWidth <= 0) {
            return pageIndex;
        }
        return clamp(Math.round(getScrollX() / (float) pageWidth));
    }

    /**
     * 切换到指定页（右侧导航点击时使用，瞬时定位并通知监听者）。
     * 不用平滑滚动动画：在系统负载高/动画被打断时，smoothScrollTo 可能停在两页之间，
     * 表现为导航高亮变了但内容仍停在旧页（本机日志曾复现 scrollX 卡在 935 不再前进）。
     */
    public void setCurrentPage(int index) {
        if (pageCount <= 0) {
            return;
        }
        int target = clamp(index);
        boolean changed = target != pageIndex;
        pageIndex = target;
        if (pageWidth > 0) {
            // 直接定位到目标页；下一帧再校正一次，防止布局变化导致偏移。
            scrollTo(target * pageWidth, 0);
            final int want = target * pageWidth;
            post(new Runnable() {
                @Override
                public void run() {
                    if (pageIndex == target && getScrollX() != want) {
                        scrollTo(want, 0);
                    }
                }
            });
        }
        if (changed && listener != null) {
            listener.onPageChanged(target);
        }
    }

    private void snapToPage(int idx, boolean notify) {
        if (pageCount <= 0) {
            return;
        }
        int target = clamp(idx);
        boolean changed = target != pageIndex;
        pageIndex = target;
        if (pageWidth > 0) {
            smoothScrollTo(target * pageWidth, 0);
        }
        final int report = target;
        // 滑动结束后强制对齐一次，避免惯性滑动停留偏移
        postDelayed(new Runnable() {
            @Override
            public void run() {
                if (pageIndex == report && pageWidth > 0) {
                    int want = report * pageWidth;
                    if (getScrollX() != want) {
                        smoothScrollTo(want, 0);
                    }
                }
            }
        }, 280);
        if (notify && changed && listener != null) {
            listener.onPageChanged(target);
        }
    }

    private int clamp(int idx) {
        if (idx < 0) {
            return 0;
        }
        if (idx >= pageCount) {
            return Math.max(0, pageCount - 1);
        }
        return idx;
    }

    public int getCurrentPage() {
        return pageIndex;
    }

    public int getPageCount() {
        return pageCount;
    }
}
