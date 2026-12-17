package com.couqie.daocheng;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

/**
 * 启动时的加载动画 —— 「超级雷霆企鹅」。
 *
 * <h3>为什么要有它</h3>
 * 原来 App 起来到固件出第一帧之间是**纯黑屏**：用户点开 App 只看到黑，
 * 分不清是"在加载"还是"卡死了"。加上这个动画至少能看出还在动。
 *
 * <h3>它画什么</h3>
 * 一张满屏小企鹅的底图（{@code assets/boot_penguins.png}）铺满，每次重绘时
 * 让其中若干只企鹅"跳一下"（按行画正弦波浪），右下角一行 {@code Please wait: booting}。
 * 不依赖任何动画框架 —— 就是 {@link #invalidate()} 自驱，固件画面一出来就停。
 *
 * <p>企鹅形象为 Linux 吉祥物 <b>Tux</b>（Larry Ewing 用 GIMP 创作），按作者授权可自由使用
 * （有人问起时署名 Larry Ewing 与 GIMP）。
 *
 * <h3>生命周期（很重要）</h3>
 * 由 {@code MainActivity} 在 {@code screenBox} 上叠一层，盖在 ScreenView 之上；
 * 固件真的画出东西之后调 {@link #fadeOut()}，它自己淡出并从父容器移除。
 * **不会**一直占着 CPU —— 淡出后停止 invalidate，并回收 bitmap。
 */
final class BootSplash extends View {

    private static final int FPS = 30;
    private static final long FRAME_MS = 1000L / FPS;

    /** 底图（assets/boot_penguins.png 解出来的）。null = 解失败，退化成纯色+文字。 */
    private Bitmap bg;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect src = new Rect();
    private final Rect dst = new Rect();

    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean running = true;
    /** 0 = 完全显示，255 = 完全透明。淡出用它。 */
    private int alpha = 255;
    private long startAt;

    /** 动画驱动：重绘自己，直到 {@link #stop()}。 */
    private final Runnable tick = new Runnable() {
        public void run() {
            if (!running) return;
            invalidate();
            ui.postDelayed(this, FRAME_MS);
        }
    };

    BootSplash(Context c) {
        super(c);
        setBackgroundColor(Color.BLACK);
        try {
            java.io.InputStream in = c.getAssets().open("boot_penguins.png");
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            bg = BitmapFactory.decodeStream(in, null, o);
            in.close();
        } catch (Throwable t) {
            android.util.Log.w("LzBoot", "加载启动图失败，退化成纯色", t);
            bg = null;
        }

        // 用 DOS 点阵字体（assets/boot_font.ttf = DOS16-Mixed-v8.ttf）。
        //   为什么不用系统字体：这张启动图是像素风的 DOS 小企鹅，配等宽点阵字最搭；
        //   系统 MONOSPACE 在 Android 9 上是比例字（且不是点阵），画出来和整屏风格不搭。
        //   字体加载失败就退回 MONOSPACE —— 绝不能因为少一个字体就崩在启动页。
        textPaint.setColor(Color.WHITE);
        textPaint.setTextSize(32f);
        Typeface tf = null;
        try {
            // 直接从 assets 建字体；它内部自己开流，这里不用再 open 一次
            tf = Typeface.createFromAsset(c.getAssets(), "boot_font.ttf");
        } catch (Throwable t) {
            android.util.Log.w("LzBoot", "加载 DOS 字体失败，退回等宽字体", t);
        }
        textPaint.setTypeface(tf != null ? tf : Typeface.MONOSPACE);
        textPaint.setShadowLayer(3f, 0f, 0f, Color.BLACK);
        startAt = System.currentTimeMillis();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        running = true;
        ui.removeCallbacks(tick);
        ui.post(tick);
    }

    @Override
    protected void onDetachedFromWindow() {
        stop();
        if (bg != null && !bg.isRecycled()) {
            bg.recycle();
            bg = null;
        }
        super.onDetachedFromWindow();
    }

    /** 停止动画（不再 invalidate）。重复调用无害。 */
    void stop() {
        running = false;
        ui.removeCallbacks(tick);
    }

    /**
     * 淡出并在结束时把自己从父容器摘掉。
     *
     * 为什么不用 View 动画：这里要保证"摘掉之后不再重绘、不再占 CPU"，
     * 手写 alpha 递减最直接，也不用管动画取消的时序。
     */
    void fadeOut() {
        if (!running && alpha <= 0) return;
        new Thread(new Runnable() {
            public void run() {
                for (int a = 255; a >= 0; a -= 25) {
                    final int fa = a;
                    ui.post(new Runnable() {
                        public void run() { alpha = fa; invalidate(); }
                    });
                    try { Thread.sleep(16); } catch (InterruptedException e) { break; }
                }
                ui.post(new Runnable() {
                    public void run() {
                        stop();
                        if (getParent() instanceof android.view.ViewGroup) {
                            ((android.view.ViewGroup) getParent()).removeView(BootSplash.this);
                        }
                    }
                });
            }
        }, "lz-splash-fade").start();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;

        paint.setAlpha(alpha);

        if (bg != null && !bg.isRecycled()) {
            // 等比铺满（cover）：宽高比不对就裁掉溢出的部分，不留黑边
            float sx = (float) w / bg.getWidth();
            float sy = (float) h / bg.getHeight();
            float s = Math.max(sx, sy);
            int drawW = Math.round(bg.getWidth() * s);
            int drawH = Math.round(bg.getHeight() * s);
            int left = (w - drawW) / 2;
            int top = (h - drawH) / 2;
            src.set(0, 0, bg.getWidth(), bg.getHeight());
            dst.set(left, top, left + drawW, top + drawH);
            canvas.drawBitmap(bg, src, dst, paint);
        } else {
            canvas.drawColor(Color.BLACK);
        }

        // 底部一行状态字（左对齐，和原图左下角的位置对应）
        textPaint.setAlpha(alpha);
        String msg = "Please wait:  booting";
        // 加几个点表示进度，避免"字不动 = 卡死"的错觉
        int dots = (int) ((System.currentTimeMillis() - startAt) / 400) % 4;
        for (int i = 0; i < dots; i++) msg += " .";
        canvas.drawText(msg, 24f, h - 28f, textPaint);
    }
}
