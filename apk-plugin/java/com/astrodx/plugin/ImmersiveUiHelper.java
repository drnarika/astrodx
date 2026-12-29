package com.astrodx.plugin;

import android.app.Activity;
import android.content.Context;
import android.graphics.Insets;
import android.os.Build;
import android.util.TypedValue;
import android.view.DisplayCutout;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;

/**
 * Zero-nav-bar-wakeup in-Activity overlay host & safe-area inset helper for AstroDX plugins.
 *
 * Why in-Activity overlay (attached to UnityPlayerActivity's android.R.id.content) instead of
 * android.app.Dialog?
 * On Android 14-17 / Xiaomi HyperOS, creating a new top-level Dialog window triggers a WindowManager
 * focus transition that wakes up the system navigation bar / tablet taskbar and pauses Unity's
 * EventSystem. Mounting directly inside the Activity's own content FrameLayout keeps the exact same
 * immersive window (0% nav-bar wakeup, 0% Unity pause) while cleanly intercepting touches & Back key.
 */
public final class ImmersiveUiHelper {

    @SuppressWarnings("deprecation")
    private static final int LEGACY_IMMERSIVE_FLAGS =
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN;

    public static final class OverlayHandle {
        private final Activity activity;
        private final FrameLayout host;
        private final Runnable onDismiss;
        private boolean dismissed = false;

        OverlayHandle(Activity activity, FrameLayout host, Runnable onDismiss) {
            this.activity = activity;
            this.host = host;
            this.onDismiss = onDismiss;
        }

        public boolean isShowing() {
            return !dismissed && host.getParent() != null;
        }

        public ViewGroup getHost() {
            return host;
        }

        public void dismiss() {
            if (dismissed) return;
            dismissed = true;
            try {
                if (host.getParent() instanceof ViewGroup) {
                    ((ViewGroup) host.getParent()).removeView(host);
                }
            } catch (Throwable ignored) {
            }
            if (onDismiss != null) {
                try {
                    onDismiss.run();
                } catch (Throwable ignored) {
                }
            }
            hideSystemBars(activity.getWindow());
        }
    }

    private static int dp(Context ctx, int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics()));
    }

    /**
     * Re-asserts sticky immersive fullscreen on the Activity window without creating any new window.
     */
    @SuppressWarnings("deprecation")
    public static void hideSystemBars(Window win) {
        if (win == null) return;
        View decor = win.getDecorView();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController ctrl = win.getInsetsController();
            if (ctrl != null) {
                ctrl.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                ctrl.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
            }
        }
        decor.setSystemUiVisibility(LEGACY_IMMERSIVE_FLAGS);
    }

    /**
     * Mounts contentView as a fullscreen overlay directly inside UnityPlayerActivity's content view.
     * Never creates a Dialog window -> never wakes the Android/HyperOS navigation bar or taskbar.
     */
    public static OverlayHandle showOverlay(
            final Activity act,
            final View contentView,
            final boolean cancelableOnBack,
            final Runnable onDismiss) {
        ViewGroup parent = act.findViewById(android.R.id.content);
        if (parent == null) {
            parent = (ViewGroup) act.getWindow().getDecorView();
        }

        final OverlayHandle[] holder = new OverlayHandle[1];
        final FrameLayout host = new FrameLayout(act) {
            @Override
            public boolean dispatchKeyEvent(KeyEvent event) {
                if (cancelableOnBack
                        && event.getKeyCode() == KeyEvent.KEYCODE_BACK
                        && event.getAction() == KeyEvent.ACTION_UP) {
                    if (holder[0] != null) holder[0].dismiss();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }

            @Override
            public boolean onTouchEvent(MotionEvent event) {
                // Consume all touches so taps on dimmed backdrop never leak to Unity below
                return true;
            }
        };
        host.setClickable(true);
        host.setFocusable(true);
        host.setFocusableInTouchMode(true);
        host.setElevation(1000f);
        host.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        if (contentView.getParent() instanceof ViewGroup) {
            ((ViewGroup) contentView.getParent()).removeView(contentView);
        }
        host.addView(contentView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        OverlayHandle handle = new OverlayHandle(act, host, onDismiss);
        holder[0] = handle;

        parent.addView(host);
        host.bringToFront();
        host.requestFocus();
        hideSystemBars(act.getWindow());
        return handle;
    }

    /**
     * Applies dynamic safe-area padding (display cutout + navigation/gesture bar + status bar stable
     * insets + base margins) so tablet rounded corners, cutouts, and HyperOS gesture bars never clip UI.
     */
    public static void applySafeAreaPadding(
            final View target,
            final int baseLeftDp,
            final int baseTopDp,
            final int baseRightDp,
            final int baseBottomDp) {
        final Context ctx = target.getContext();
        final int bl = dp(ctx, baseLeftDp);
        final int bt = dp(ctx, baseTopDp);
        final int br = dp(ctx, baseRightDp);
        final int bb = dp(ctx, baseBottomDp);

        int[] initSafe = new int[]{0, 0, 0, 0};
        if (ctx instanceof Activity) {
            initSafe = getSafeInsetsPx(((Activity) ctx).getWindow().getDecorView());
        }
        target.setPadding(
                bl + initSafe[0],
                bt + initSafe[1],
                br + initSafe[2],
                Math.max(bb, dp(ctx, 24)) + initSafe[3]);

        target.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int[] s = extractSafeInsets(insets);
                v.setPadding(
                        bl + s[0],
                        bt + s[1],
                        br + s[2],
                        Math.max(bb, dp(ctx, 24)) + s[3]);
                return insets;
            }
        });
        target.requestApplyInsets();
    }

    /**
     * Computes safe-area insets [left, top, right, bottom] in px from an Activity decor view.
     */
    public static int[] getSafeInsetsPx(View decor) {
        if (decor == null) return new int[]{0, 0, 0, 0};
        WindowInsets wi = decor.getRootWindowInsets();
        if (wi == null) return new int[]{0, 0, 0, 0};
        return extractSafeInsets(wi);
    }

    @SuppressWarnings("deprecation")
    private static int[] extractSafeInsets(WindowInsets insets) {
        int inL = 0, inT = 0, inR = 0, inB = 0;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Insets sys = insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.displayCutout()
                            | WindowInsets.Type.navigationBars()
                            | WindowInsets.Type.statusBars()
                            | WindowInsets.Type.mandatorySystemGestures());
            inL = sys.left;
            inT = sys.top;
            inR = sys.right;
            inB = sys.bottom;
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            inL = insets.getStableInsetLeft();
            inT = insets.getStableInsetTop();
            inR = insets.getStableInsetRight();
            inB = insets.getStableInsetBottom();
            DisplayCutout dc = insets.getDisplayCutout();
            if (dc != null) {
                inL = Math.max(inL, dc.getSafeInsetLeft());
                inT = Math.max(inT, dc.getSafeInsetTop());
                inR = Math.max(inR, dc.getSafeInsetRight());
                inB = Math.max(inB, dc.getSafeInsetBottom());
            }
        } else {
            inL = insets.getSystemWindowInsetLeft();
            inT = insets.getSystemWindowInsetTop();
            inR = insets.getSystemWindowInsetRight();
            inB = insets.getSystemWindowInsetBottom();
        }
        return new int[]{inL, inT, inR, inB};
    }
}
