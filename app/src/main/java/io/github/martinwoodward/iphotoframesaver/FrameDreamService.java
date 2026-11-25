package io.github.martinwoodward.iphotoframesaver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.service.dreams.DreamService;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * Shows photos by day. Inside the configured overnight window it stops playback and downloads
 * and switches the panel backlight off through root; touch still wakes the device, and the
 * original backlight level is restored when the dream stops or the morning boundary passes.
 */
public final class FrameDreamService extends DreamService {
    private SlideshowController slideshow;
    private Settings settings;
    private Backlight backlight;
    private TextView sleepMessage;
    private boolean dreaming;
    private Boolean night;
    private boolean registered;
    private final BroadcastReceiver clock = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { evaluate(); }
    };

    @Override public void onAttachedToWindow() {
        super.onAttachedToWindow();
        setInteractive(false);
        setFullscreen(true);
        // Keeps the display in its normal awake state so touch remains active while the backlight is off.
        setScreenBright(true);
        settings = new Settings(this);
        backlight = Backlight.get(this);
        slideshow = new SlideshowController(this, "dream");
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.addView(slideshow.view(), new FrameLayout.LayoutParams(-1, -1));
        sleepMessage = new TextView(this);
        sleepMessage.setTextColor(0xffd2e8e4);
        sleepMessage.setTextSize(20);
        sleepMessage.setGravity(Gravity.CENTER);
        sleepMessage.setPadding(64, 48, 64, 48);
        sleepMessage.setVisibility(View.GONE);
        root.addView(sleepMessage, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
    }

    @Override public void onDreamingStarted() {
        super.onDreamingStarted();
        dreaming = true;
        night = null;
        DreamStateProvider.setDreaming(this, true);
        IntentFilter filter = new IntentFilter(Intent.ACTION_TIME_TICK);
        filter.addAction(Intent.ACTION_TIME_CHANGED);
        filter.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        registerReceiver(clock, filter);
        registered = true;
        evaluate();
    }

    private void evaluate() {
        if (!dreaming || slideshow == null) return;
        boolean asleep = settings.asleepNow();
        if (night != null && night == asleep) return;
        night = asleep;
        if (asleep) {
            slideshow.stop();
            slideshow.view().setVisibility(View.GONE);
            sleepMessage.setVisibility(View.GONE);
            backlight.request(true, this::backlightResult);
        } else {
            sleepMessage.setVisibility(View.GONE);
            slideshow.view().setVisibility(View.VISIBLE);
            if (settings.backlightRestore() != io.github.martinwoodward.iphotoframesaver.core.BacklightController.NONE
                    || backlight.wantsOff()) {
                backlight.request(false, this::backlightResult);
            }
            slideshow.start();
        }
    }

    private void backlightResult(boolean off, String error) {
        if (!dreaming || night == null || night != off) return;
        if (error == null) { sleepMessage.setVisibility(View.GONE); return; }
        // Never present a dimmed or black-but-lit panel as "screen off"; say what failed.
        sleepMessage.setText(off
                ? error + "\n\nThe screen could not be switched off. Touch to exit."
                : error);
        sleepMessage.setVisibility(View.VISIBLE);
    }

    private void leave() {
        if (registered) { unregisterReceiver(clock); registered = false; }
        dreaming = false;
        night = null;
        if (backlight != null) backlight.request(false, null);
        DreamStateProvider.setDreaming(this, false);
    }

    @Override public void onDreamingStopped() {
        leave();
        if (slideshow != null) slideshow.stop();
        super.onDreamingStopped();
    }

    @Override public void onDetachedFromWindow() {
        leave();
        if (slideshow != null) slideshow.close();
        slideshow = null;
        super.onDetachedFromWindow();
    }
}
