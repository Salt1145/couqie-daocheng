package com.couqie.daocheng;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 「还没导入固件」时的欢迎界面。
 *
 * <p>本程序不内置固件和素材，第一次启动时盘上什么都没有。之前这里只有一个 Toast，
 * 然后是一片黑屏 ——用户看不出该干什么。这个 View 直接铺满屏幕，告诉用户：
 * 插一根线都别想，先导入官方更新包，并给一个按钮直接调起文件选择。
 *
 * <p>它同时提供「设置」入口：用户可能想先改双屏/语言/公司，或从设置里的导入；
 * 也提供「关于」入口，让用户能在这里看到协议/声明。
 */
final class WelcomeView extends LinearLayout {

    /**用户点了「导入更新包」。 */
    interface Callback {
        void onPickZip();
        void onOpenSettings();
    }

    private final Handler ui = new Handler(Looper.getMainLooper());

    WelcomeView(Context c, final Callback cb) {
        super(c);
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER);
        setBackgroundColor(0xFF0E1116);
        setPadding(dp(c, 28), dp(c, 28), dp(c, 28), dp(c, 28));

        // 企鹅图标（复用 res 里的 icon；加载失败就跳过）
        ImageView icon = new ImageView(c);
        try {
            icon.setImageResource(c.getApplicationInfo().icon);
        } catch (Throwable ignored) {}
        LayoutParams ip = new LayoutParams(dp(c, 96), dp(c, 96));
        ip.gravity = Gravity.CENTER_HORIZONTAL;
        addView(icon, ip);

        TextView title = new TextView(c);
        title.setText("凑企鹅导乘屏");
        title.setTextColor(Color.WHITE);
        title.setTextSize(26f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER_HORIZONTAL);
        LayoutParams tp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.topMargin = dp(c, 14);
        addView(title, tp);

        TextView sub = new TextView(c);
        sub.setText("兼容凯伦固件的安卓程序");
        sub.setTextColor(0xFF9FB3C8);
        sub.setTextSize(14f);
        sub.setGravity(Gravity.CENTER_HORIZONTAL);
        addView(sub, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView msg = new TextView(c);
        msg.setText("\n还没有导入固件。\n"
                + "请先导入官方更新包（.zip），再把固件和底图铺进去。\n"
                + "官方包原样是 rar，请先转成 zip。");
        msg.setTextColor(0xFFD7DEE8);
        msg.setTextSize(15f);
        msg.setGravity(Gravity.CENTER_HORIZONTAL);
        msg.setLineSpacing(6f, 1f);
        LayoutParams mp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        mp.topMargin = dp(c, 18);
        addView(msg, mp);

        Button pick = new Button(c);
        pick.setText("导入官方更新包（.zip）…");
        pick.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { cb.onPickZip(); }
        });
        LayoutParams bp = new LayoutParams(dp(c, 280), ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.topMargin = dp(c, 24);
        addView(pick, bp);

        Button settings = new Button(c);
        settings.setText("打开设置");
        settings.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) { cb.onOpenSettings(); }
        });
        LayoutParams sp = new LayoutParams(dp(c, 280), ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.topMargin = dp(c, 10);
        addView(settings, sp);
    }

    private static int dp(Context c, int v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }
}
