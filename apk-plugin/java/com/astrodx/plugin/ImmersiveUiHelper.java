package com.astrodx.plugin;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Insets;
import android.os.Build;
import android.util.TypedValue;
import android.view.DisplayCutout;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

/**
 * Keeps custom plugin Dialogs in sticky immersive fullscreen (matching UnityPlayerActivity so the
 * Android system status bar & navigation bar are never activated on open) AND applies safe-area
 * padding for display cutouts, rounded corners, and gesture/navigation bars (including Xiaomi
 * HyperOS / tablet taskbars).
 */
public final class ImmersiveUiHelper {

    private static final int LEGACY_IMMERSIVE_FLAGS =
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN;

    private static int dp(Context ctx, int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics()));
    }

    /**
     * Configures a Dialog window for edge-to-edge sticky immersive mode before showing.
     */
    public static void prepareImmersiveWindow(Dialog dlg) {
        Window win = dlg.getWindow();
        if (win == null) return;
        win.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        win.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams lp = win.getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            win.setAttributes(lp);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            win.setDecorFitsSystemWindows(false);
        }
    }

    /**
     * Applies sticky immersive fullscreen bars hiding on a Window without flashing system bars.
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
     * Shows a Dialog without waking/flashing the system navigation bar, then restores focusability
     * so touch/back/keyboard events work normally.
     */
    public static void showImmersive(final Dialog dlg, boolean needsSoftKeyboard) {
        Window win = dlg.getWindow();
        if (win == null) {
            dlg.show();
            return;
        }
        prepareImmersiveWindow(dlg);
        if (!needsSoftKeyboard) {
            // Setting NOT_FOCUSABLE during show() prevents WindowManager from revealing nav/status bars
            win.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        }
        hideSystemBars(win);
        dlg.show();
        hideSystemBars(win);
        if (!needsSoftKeyboard) {
            win.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
            // Re-sync window flags with WindowManager
            try {
                WindowManager wm = win.getWindowManager();
                if (wm != null) {
                    wm.updateViewLayout(win.getDecorView(), win.getAttributes());
                }
            } catch (Throwable ignored) {
            }
            hideSystemBars(win);
        }
        final Window finalWin = win;
        win.getDecorView().setOnSystemUiVisibilityChangeListener(new View.OnSystemUiVisibilityChangeListener() {
            @Override
            public void onSystemUiVisibilityChange(int visibility) {
                if ((visibility & View.SYSTEM_UI_FLAG_FULLSCREEN) == 0) {
                    hideSystemBars(finalWin);
                }
            }
        });
    }

    /**
     * Applies dynamic safe-area padding (display cutout + navigation/gesture bar insets + base margins)
     * to a container view so buttons are never clipped or covered by tablet taskbars/gesture pills.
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
        // Reserve minimum bottom safe margin (at least 22dp) even before WindowInsets arrive
        target.setPadding(bl, bt, br, Math.max(bb, dp(ctx, 22)));

        target.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int inL = 0, inT = 0, inR = 0, inB = 0;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Insets sys = insets.getInsetsIgnoringVisibility(
                            WindowInsets.Type.displayCutout()
                                    | WindowInsets.Type.navigationBars()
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
                v.setPadding(
                        bl + inL,
                        bt + inT,
                        br + inR,
                        Math.max(bb + inB, dp(ctx, 22) + inB));
                return insets;
            }
        });
        target.requestApplyInsets();
    }

    /**
     * Computes safe-area insets [left, top, right, bottom] in px from an Activity decor view.
     */
    public static int[] getSafeInsetsPx(View decor) {
        int[] out = new int[]{0, 0, 0, 0};
        if (decor == null) return out;
        WindowInsets wi = decor.getRootWindowInsets();
        if (wi == null) return out;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Insets sys = wi.getInsetsIgnoringVisibility(
                    WindowInsets.Type.displayCutout()
                            | WindowInsets.Type.navigationBars()
                            | WindowInsets.Type.mandatorySystemGestures());
            out[0] = sys.left;
            out[1] = sys.top;
            out[2] = sys.right;
            out[3] = sys.bottom;
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            out[0] = wi.getStableInsetLeft();
            out[1] = wi.getStableInsetTop();
            out[2] = wi.getStableInsetRight();
            out[3] = wi.getStableInsetBottom();
            DisplayCutout dc = wi.getDisplayCutout();
            if (dc != null) {
                out[0] = Math.max(out[0], dc.getSafeInsetLeft());
                out[1] = Math.max(out[1], dc.getSafeInsetTop());
                out[2] = Math.max(out[2], dc.getSafeInsetRight());
                out[3] = Math.max(out[3], dc.getSafeInsetBottom());
            }
        }
        return out;
    }
}
