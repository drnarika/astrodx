package com.astrodx.plugin;

import android.util.Log;

/**
 * Slim JNI entry bridge between libmain.so and the in-APK Space Protocol Server + WebView Session Engine.
 */
public final class SpacePluginBridge {
    private static final String TAG = "AstroDXPlugin";

    public static void startLocalAdapter() {
        Log.i(TAG, "Starting embedded LocalSpaceServer (127.0.0.1:8787)...");
        LocalSpaceServer.startOnce();
    }

    public static void prewarmSource(String sourceKey) {
        if ("majdata".equals(sourceKey) || "all".equals(sourceKey)) {
            WebViewSessionEngine.prewarmOrigin(WebViewSessionEngine.ORIGIN_MAJDATA);
        }
        if ("saop".equals(sourceKey)) {
            WebViewSessionEngine.prewarmOrigin(WebViewSessionEngine.ORIGIN_SAOP);
        }
        if ("adxc".equals(sourceKey)) {
            WebViewSessionEngine.prewarmOrigin(WebViewSessionEngine.ORIGIN_ADXC);
        }
    }

    public static void openVerifyWebView(String sourceKey) {
        String origin;
        String url;
        if ("saop".equals(sourceKey)) {
            origin = WebViewSessionEngine.ORIGIN_SAOP;
            url = "https://adxdls.saop.cc/";
        } else if ("adxc".equals(sourceKey)) {
            origin = WebViewSessionEngine.ORIGIN_ADXC;
            url = "https://adxc.saop.cc/";
        } else {
            origin = WebViewSessionEngine.ORIGIN_MAJDATA;
            url = "https://majdata.net/";
        }
        WebViewSessionEngine.openVerifyDialog(origin, url, false);
    }

    public static void showToast(String msg) {
        WebViewSessionEngine.showToast(msg);
    }

    public static void openChartDetail(int levelId) {
        ChartDetailDialog.showForLevelId(levelId);
    }

    public static void setSettingsOverlayVisible(boolean visible) {
        OffsetCalibrationDialog.setSettingsOverlayVisible(visible);
    }

    public static void setSpaceDiscoveryOverlayVisible(boolean visible) {
        SpaceFilterBar.setVisible(visible);
    }

    // Native callbacks registered by libmain.so on JNI_OnLoad
    public static native String nativeGetLevelsDirectory();

    public static native String nativeInstallChartToCollection(
            String finalLevelDirPath, String targetFolderName, String collectionName, boolean forceOverwrite);

    public static native void nativeDeleteLevel(String folderName);

    public static native boolean nativeIsLevelIndexed(String folderName);

    public static native void nativeJumpToLevel(String folderName, String collectionName);

    public static native void nativeSetDiscoveryPage(int page0Based);

    public static native void nativeReloadDiscovery();

    public static native void nativeSwitchSource(int sourceIndex);

    public static native float[] nativeGetCurrentOffsets();

    public static native void nativeApplyOffsets(float musicOffsetSec, float judgementOffsetSec);
}
