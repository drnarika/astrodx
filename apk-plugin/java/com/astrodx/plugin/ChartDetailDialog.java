package com.astrodx.plugin;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native AstroDX-styled Chart Detail & Smart Collection/Overwrite Installer Dialog.
 *
 * Replaces blind 1-tap downloading on LevelBrowserGridItem.OnClick with:
 * - High-res cover, title, artist, charter, all difficulty chips, source badge, aliases, tags,
 *   Majdata summary stats (plays/likes/comments) or SAOP version/file sizes.
 * - Clean human-readable level folder name (no more "127.0.0.1.xxxxx") + automatic grouping
 *   into per-source AstroDX Collections ("Majdata.net", "SAOP 谱库", "ADXC 社区").
 * - Explicit "下载并安装" / "强制覆盖更新" / "删除本地谱面" with live step-by-step progress!
 */
public final class ChartDetailDialog {
    private static final String TAG = "AstroDXPlugin";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();

    private static final String[] DIFF_NAMES = {
            "", "Easy", "Basic", "Advanced", "Expert", "Master", "Re:Master", "Utage"
    };
    private static final String[] DIFF_COLORS = {
            "", "#1EA3DF", "#22BB5B", "#FB9C2D", "#F64861", "#9E45E2", "#BA67F8", "#FF529A"
    };

    private static volatile ImmersiveUiHelper.OverlayHandle sCurrentOverlay;

    public static void showForLevelId(final int levelId) {
        final LocalSpaceServer.ChartDetailInfo info = LocalSpaceServer.getChartDetailInfo(levelId);
        if (info == null) {
            WebViewSessionEngine.showToast("未找到谱面详情 (#" + levelId + ")");
            return;
        }
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                Activity act = WebViewSessionEngine.getUnityActivity();
                if (act == null || act.isFinishing()) return;
                if (sCurrentOverlay != null && sCurrentOverlay.isShowing()) {
                    sCurrentOverlay.dismiss();
                }
                buildAndShow(act, info);
            }
        });
    }

    private static int dp(Context ctx, int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics()));
    }

    private static GradientDrawable roundedBg(int color, int radiusDp, int strokeColor, int strokeWidthDp, Context ctx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(ctx, radiusDp));
        if (strokeWidthDp > 0) {
            gd.setStroke(dp(ctx, strokeWidthDp), strokeColor);
        }
        return gd;
    }

    private static Button makeButton(Context ctx, String text, int bgColor, View.OnClickListener l) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTypeface(null, Typeface.BOLD);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setPadding(dp(ctx, 14), dp(ctx, 6), dp(ctx, 14), dp(ctx, 6));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(dp(ctx, 38));
        b.setBackground(roundedBg(bgColor, 8, 0, 0, ctx));
        b.setOnClickListener(l);
        return b;
    }

    private static File getLevelsRoot(Activity act) {
        try {
            String nativeDir = SpacePluginBridge.nativeGetLevelsDirectory();
            if (nativeDir != null && !nativeDir.trim().isEmpty()) {
                File f = new File(nativeDir.trim());
                if (!f.exists()) f.mkdirs();
                return f;
            }
        } catch (Throwable t) {
            Log.w(TAG, "nativeGetLevelsDirectory fallback: " + t.getMessage());
        }
        File ext = act.getExternalFilesDir(null);
        if (ext == null) ext = act.getFilesDir();
        File f = new File(ext, "levels");
        if (!f.exists()) f.mkdirs();
        return f;
    }

    private static File findInstalledFolder(Activity act, LocalSpaceServer.ChartDetailInfo info) {
        File levels = getLevelsRoot(act);
        File clean = new File(levels, info.folderName);
        if (clean.isDirectory()) return clean;
        File legacy = new File(levels, "127.0.0.1." + info.levelId);
        if (legacy.isDirectory()) return legacy;
        return null;
    }

    private static void buildAndShow(final Activity act, final LocalSpaceServer.ChartDetailInfo info) {
        final ImmersiveUiHelper.OverlayHandle[] overlayRef = new ImmersiveUiHelper.OverlayHandle[1];

        // Dimmed backdrop with safe-area padding for cutouts & navigation/gesture bars (in-Activity, zero nav bar wakeup!)
        LinearLayout backdrop = new LinearLayout(act);
        backdrop.setOrientation(LinearLayout.VERTICAL);
        backdrop.setGravity(Gravity.CENTER);
        backdrop.setBackgroundColor(Color.parseColor("#CC050810"));
        ImmersiveUiHelper.applySafeAreaPadding(backdrop, 26, 18, 26, 22);

        // Main card
        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setBackground(roundedBg(Color.parseColor("#131A2A"), 14, Color.parseColor("#2B3D60"), 1, act));
        card.setPadding(dp(act, 18), dp(act, 16), dp(act, 18), dp(act, 16));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        card.setLayoutParams(cardLp);

        // --- LEFT COLUMN: Cover + Badges ---
        LinearLayout left = new LinearLayout(act);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(dp(act, 220), ViewGroup.LayoutParams.MATCH_PARENT);
        leftLp.rightMargin = dp(act, 16);
        left.setLayoutParams(leftLp);

        final ImageView coverView = new ImageView(act);
        coverView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        coverView.setBackground(roundedBg(Color.parseColor("#1D2740"), 10, Color.parseColor("#334770"), 1, act));
        LinearLayout.LayoutParams covLp = new LinearLayout.LayoutParams(dp(act, 200), dp(act, 200));
        covLp.bottomMargin = dp(act, 10);
        coverView.setLayoutParams(covLp);
        left.addView(coverView);

        TextView srcBadge = new TextView(act);
        srcBadge.setText("来源：" + info.sourceDisplay + "  #" + info.upstreamId);
        srcBadge.setTextColor(Color.parseColor("#93C5FD"));
        srcBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        srcBadge.setPadding(dp(act, 8), dp(act, 4), dp(act, 8), dp(act, 4));
        srcBadge.setBackground(roundedBg(Color.parseColor("#1E2F4F"), 6, 0, 0, act));
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.bottomMargin = dp(act, 6);
        srcBadge.setLayoutParams(sbLp);
        left.addView(srcBadge);

        TextView colBadge = new TextView(act);
        colBadge.setText("归属收藏夹：" + info.collectionName + "\n目录名：" + info.folderName);
        colBadge.setTextColor(Color.parseColor("#CBD5E1"));
        colBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        colBadge.setPadding(dp(act, 8), dp(act, 5), dp(act, 8), dp(act, 5));
        colBadge.setBackground(roundedBg(Color.parseColor("#192236"), 6, 0, 0, act));
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cbLp.bottomMargin = dp(act, 6);
        colBadge.setLayoutParams(cbLp);
        left.addView(colBadge);

        final TextView installBadge = new TextView(act);
        installBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        installBadge.setTypeface(null, Typeface.BOLD);
        installBadge.setGravity(Gravity.CENTER);
        installBadge.setPadding(dp(act, 8), dp(act, 6), dp(act, 8), dp(act, 6));
        installBadge.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        left.addView(installBadge);

        card.addView(left);

        // --- RIGHT COLUMN: Metadata + Difficulties + Actions ---
        LinearLayout right = new LinearLayout(act);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f));

        // Title + Close row
        LinearLayout titleRow = new LinearLayout(act);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleTv = new TextView(act);
        titleTv.setText(info.title);
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTypeface(null, Typeface.BOLD);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        titleTv.setMaxLines(2);
        titleTv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
        titleRow.addView(titleTv);

        Button closeBtn = makeButton(act, "✕ 关闭", Color.parseColor("#334155"), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (overlayRef[0] != null) overlayRef[0].dismiss();
            }
        });
        titleRow.addView(closeBtn);
        right.addView(titleRow);

        TextView artistTv = new TextView(act);
        artistTv.setText("曲师：" + info.artist + "    |    谱师/上传者：" + info.designer
                + (info.uploader != null && !info.uploader.equals(info.designer) ? " (" + info.uploader + ")" : ""));
        artistTv.setTextColor(Color.parseColor("#94A3B8"));
        artistTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams artLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        artLp.topMargin = dp(act, 4);
        artLp.bottomMargin = dp(act, 8);
        artistTv.setLayoutParams(artLp);
        right.addView(artistTv);

        // Difficulty chips row
        LinearLayout diffRow = new LinearLayout(act);
        diffRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams drLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        drLp.bottomMargin = dp(act, 10);
        diffRow.setLayoutParams(drLp);
        for (int i = 0; i < Math.min(7, info.levels.size()); i++) {
            String lv = info.levels.get(i);
            if (lv == null || lv.isEmpty()) continue;
            int slot = i + 1;
            TextView chip = new TextView(act);
            chip.setText(DIFF_NAMES[slot] + " " + lv);
            chip.setTextColor(Color.WHITE);
            chip.setTypeface(null, Typeface.BOLD);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            chip.setPadding(dp(act, 8), dp(act, 4), dp(act, 8), dp(act, 4));
            chip.setBackground(roundedBg(Color.parseColor(DIFF_COLORS[slot]), 6, 0, 0, act));
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cp.rightMargin = dp(act, 6);
            chip.setLayoutParams(cp);
            diffRow.addView(chip);
        }
        right.addView(diffRow);

        // Scrollable extra metadata area (populated async with Majdata summary / SAOP specs & aliases)
        ScrollView scroll = new ScrollView(act);
        scroll.setBackground(roundedBg(Color.parseColor("#0D1320"), 8, Color.parseColor("#1E2C47"), 1, act));
        scroll.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        scLp.bottomMargin = dp(act, 10);
        scroll.setLayoutParams(scLp);

        final TextView detailBody = new TextView(act);
        detailBody.setTextColor(Color.parseColor("#CBD5E1"));
        detailBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        detailBody.setLineSpacing(dp(act, 3), 1.0f);
        detailBody.setText(buildInitialMetaText(info) + "\n正在加载远端详细数据（文件体积/简介/统计）...");
        scroll.addView(detailBody);
        right.addView(scroll);

        // Progress + Status bar
        final TextView progressText = new TextView(act);
        progressText.setTextColor(Color.parseColor("#93C5FD"));
        progressText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        progressText.setText("准备就绪");
        right.addView(progressText);

        final ProgressBar progressBar = new ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 6));
        pbLp.topMargin = dp(act, 4);
        pbLp.bottomMargin = dp(act, 10);
        progressBar.setLayoutParams(pbLp);
        right.addView(progressBar);

        // Bottom controls row
        LinearLayout btnRow = new LinearLayout(act);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER_VERTICAL);

        final CheckBox pvCheck = new CheckBox(act);
        pvCheck.setText("包含 PV/BGA 视频");
        pvCheck.setTextColor(Color.parseColor("#CBD5E1"));
        pvCheck.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        pvCheck.setChecked(false);
        LinearLayout.LayoutParams pvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pvLp.rightMargin = dp(act, 12);
        pvCheck.setLayoutParams(pvLp);
        btnRow.addView(pvCheck);

        final Button jumpBtn = makeButton(act, "▶ 跳转到该曲目", Color.parseColor("#16A34A"), null);
        LinearLayout.LayoutParams jpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(act, 40));
        jpLp.rightMargin = dp(act, 8);
        jumpBtn.setLayoutParams(jpLp);
        jumpBtn.setVisibility(View.GONE);
        btnRow.addView(jumpBtn);

        final Button primaryBtn = makeButton(act, "⬇ 下载并安装", Color.parseColor("#2563EB"), null);
        LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(0, dp(act, 40), 1.0f);
        prLp.rightMargin = dp(act, 8);
        primaryBtn.setLayoutParams(prLp);
        btnRow.addView(primaryBtn);

        final Button deleteBtn = makeButton(act, "🗑 删除本地", Color.parseColor("#991B1B"), null);
        LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(act, 40));
        deleteBtn.setLayoutParams(delLp);
        btnRow.addView(deleteBtn);

        right.addView(btnRow);
        card.addView(right);
        backdrop.addView(card);
        overlayRef[0] = ImmersiveUiHelper.showOverlay(act, backdrop, true, null);
        sCurrentOverlay = overlayRef[0];

        final Runnable refreshInstallState = new Runnable() {
            @Override
            public void run() {
                final File inst = findInstalledFolder(act, info);
                if (inst == null) {
                    installBadge.setText("尚未安装到本地曲库");
                    installBadge.setTextColor(Color.parseColor("#94A3B8"));
                    installBadge.setBackground(roundedBg(Color.parseColor("#1E293B"), 6, 0, 0, act));
                    primaryBtn.setText("⬇ 下载并安装到 [" + info.collectionName + "]");
                    primaryBtn.setBackground(roundedBg(Color.parseColor("#2563EB"), 8, 0, 0, act));
                    jumpBtn.setVisibility(View.GONE);
                    deleteBtn.setVisibility(View.GONE);
                    return;
                }
                // Check asynchronously whether DataLibrary actually indexed this folder with >=1 difficulty
                EXEC.execute(new Runnable() {
                    @Override
                    public void run() {
                        boolean indexed = false;
                        try {
                            indexed = SpacePluginBridge.nativeIsLevelIndexed(inst.getName());
                        } catch (Throwable ignored) {
                        }
                        final boolean isOk = indexed;
                        MAIN.post(new Runnable() {
                            @Override
                            public void run() {
                                if (isOk) {
                                    installBadge.setText("✓ 已安装并入库 (" + inst.getName() + ")");
                                    installBadge.setTextColor(Color.parseColor("#4ADE80"));
                                    installBadge.setBackground(roundedBg(Color.parseColor("#133325"), 6, 0, 0, act));
                                    primaryBtn.setText("↻ 强制覆盖更新");
                                    primaryBtn.setBackground(roundedBg(Color.parseColor("#D97706"), 8, 0, 0, act));
                                    jumpBtn.setVisibility(View.VISIBLE);
                                    deleteBtn.setVisibility(View.VISIBLE);
                                } else {
                                    installBadge.setText("⚠ 文件存在但未入库（点击覆盖修复）");
                                    installBadge.setTextColor(Color.parseColor("#FBBF24"));
                                    installBadge.setBackground(roundedBg(Color.parseColor("#3B280D"), 6, 0, 0, act));
                                    primaryBtn.setText("↻ 重新下载并修复入库");
                                    primaryBtn.setBackground(roundedBg(Color.parseColor("#D97706"), 8, 0, 0, act));
                                    jumpBtn.setVisibility(View.GONE);
                                    deleteBtn.setVisibility(View.VISIBLE);
                                }
                            }
                        });
                    }
                });
            }
        };
        refreshInstallState.run();

        jumpBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                File inst = findInstalledFolder(act, info);
                if (inst == null) return;
                if (overlayRef[0] != null) overlayRef[0].dismiss();
                SpacePluginBridge.nativeJumpToLevel(inst.getName(), info.collectionName);
            }
        });

        primaryBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final boolean withVideo = pvCheck.isChecked();
                final boolean overwrite = findInstalledFolder(act, info) != null;
                primaryBtn.setEnabled(false);
                deleteBtn.setEnabled(false);
                progressBar.setProgress(5);
                progressText.setText(overwrite ? "正在强制覆盖下载..." : "正在开始下载...");

                EXEC.execute(new Runnable() {
                    @Override
                    public void run() {
                        final String err = downloadExtractAndInstall(act, info, withVideo, overwrite,
                                new LocalSpaceServer.ProgressCallback() {
                                    @Override
                                    public void onProgress(final int pct, final String msg) {
                                        MAIN.post(new Runnable() {
                                            @Override
                                            public void run() {
                                                progressBar.setProgress(pct);
                                                progressText.setText(msg);
                                            }
                                        });
                                    }
                                });
                        MAIN.post(new Runnable() {
                            @Override
                            public void run() {
                                primaryBtn.setEnabled(true);
                                deleteBtn.setEnabled(true);
                                if (err == null || err.isEmpty()) {
                                    progressBar.setProgress(100);
                                    progressText.setText("✓ 已安装并归类到 [" + info.collectionName + "]，可点击左侧「▶ 跳转到该曲目」立即游玩！");
                                    refreshInstallState.run();
                                } else {
                                    progressText.setText("✕ " + err);
                                }
                            }
                        });
                    }
                });
            }
        });

        deleteBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final File inst = findInstalledFolder(act, info);
                if (inst != null) {
                    primaryBtn.setEnabled(false);
                    deleteBtn.setEnabled(false);
                    progressText.setText("正在删除本地谱面：" + inst.getName() + "...");
                    EXEC.execute(new Runnable() {
                        @Override
                        public void run() {
                            SpacePluginBridge.nativeDeleteLevel(inst.getName());
                            deleteRecursive(inst);
                            MAIN.post(new Runnable() {
                                @Override
                                public void run() {
                                    primaryBtn.setEnabled(true);
                                    deleteBtn.setEnabled(true);
                                    progressBar.setProgress(0);
                                    progressText.setText("已删除本地谱面：" + inst.getName());
                                    refreshInstallState.run();
                                }
                            });
                        }
                    });
                }
            }
        });

        // Async load cover art + extended remote metadata
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                final byte[] cov = LocalSpaceServer.fetchCoverForLevel(info.levelId, true);
                if (cov != null && cov.length > 64) {
                    final Bitmap bmp = BitmapFactory.decodeByteArray(cov, 0, cov.length);
                    if (bmp != null) {
                        MAIN.post(new Runnable() {
                            @Override
                            public void run() {
                                coverView.setImageBitmap(bmp);
                            }
                        });
                    }
                }
                final String richMeta = LocalSpaceServer.fetchExtendedMetadataText(info.levelId);
                MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        detailBody.setText(buildInitialMetaText(info)
                                + (richMeta != null && !richMeta.isEmpty() ? "\n\n" + richMeta : ""));
                    }
                });
            }
        });
    }

    private static String buildInitialMetaText(LocalSpaceServer.ChartDetailInfo info) {
        StringBuilder sb = new StringBuilder();
        if (info.description != null && !info.description.isEmpty()) {
            sb.append("简介 / 信息：").append(info.description);
        }
        if (info.tags != null && !info.tags.isEmpty()) {
            if (sb.length() > 0) sb.append("\n");
            sb.append("标签：");
            for (int i = 0; i < info.tags.size(); i++) {
                if (i > 0) sb.append(" · ");
                sb.append("#").append(info.tags.get(i));
            }
        }
        if (info.aliases != null && !info.aliases.isEmpty()) {
            if (sb.length() > 0) sb.append("\n");
            sb.append("社区别名：").append(info.aliases);
        }
        return sb.toString();
    }

    /**
     * Downloads into a sibling temp dir inside DataLibrary.LevelsDirectory, atomically moves/copies
     * into the exact final folder DataLibrary.LevelsDirectory/<folderName> (avoiding cross-dir FUSE
     * Directory.Move failures on Android 13-15 / HyperOS when SimaiFile holds maidata.txt open),
     * then registers into AstroDX's DataLibrary & per-source Collection.
     *
     * @return "" on success, or human-readable error message on failure.
     */
    private static String downloadExtractAndInstall(
            Activity act,
            LocalSpaceServer.ChartDetailInfo info,
            boolean withVideo,
            boolean overwrite,
            LocalSpaceServer.ProgressCallback cb) {
        try {
            File levelsRoot = getLevelsRoot(act);
            if (!levelsRoot.exists() && !levelsRoot.mkdirs()) {
                return "无法创建曲库目录: " + levelsRoot.getAbsolutePath();
            }

            File tmpDir = new File(levelsRoot, ".dl_" + info.folderName);
            deleteRecursive(tmpDir);
            if (!tmpDir.mkdirs()) {
                return "无法创建临时下载目录: " + tmpDir.getAbsolutePath();
            }

            boolean fetched = LocalSpaceServer.downloadChartFilesToDir(info.levelId, tmpDir, withVideo, cb);
            if (!fetched) {
                deleteRecursive(tmpDir);
                return "下载失败，请确认网络或点击源胶囊重新过人机验证";
            }

            // Clean legacy "127.0.0.1.<id>" folder if present on overwrite
            if (overwrite) {
                File legacy = new File(levelsRoot, "127.0.0.1." + info.levelId);
                if (legacy.isDirectory()) {
                    SpacePluginBridge.nativeDeleteLevel(legacy.getName());
                    deleteRecursive(legacy);
                }
            }

            cb.onProgress(88, "正在落盘到曲库目录 " + info.folderName + "...");
            File finalDir = new File(levelsRoot, info.folderName);
            if (finalDir.exists()) {
                deleteRecursive(finalDir);
            }
            if (!moveOrCopyDir(tmpDir, finalDir)) {
                deleteRecursive(tmpDir);
                return "写入曲库目录失败: " + finalDir.getAbsolutePath();
            }

            File maiCheck = new File(finalDir, "maidata.txt");
            if (!maiCheck.isFile() || maiCheck.length() == 0) {
                return "谱面文件 maidata.txt 缺失，请重试";
            }

            cb.onProgress(94, "正在注册到 AstroDX 曲库与收藏夹 [" + info.collectionName + "]...");
            String nativeErr = SpacePluginBridge.nativeInstallChartToCollection(
                    finalDir.getAbsolutePath(),
                    info.folderName,
                    info.collectionName,
                    overwrite);
            return nativeErr != null ? nativeErr : "";
        } catch (Throwable t) {
            Log.e(TAG, "downloadExtractAndInstall error", t);
            return "安装异常: " + t.getMessage();
        }
    }

    private static boolean moveOrCopyDir(File src, File dst) {
        if (src.renameTo(dst)) {
            return true;
        }
        // Fallback: explicit file-by-file copy (100% immune to FUSE rename restrictions on HyperOS/Android 14+)
        try {
            if (!dst.exists() && !dst.mkdirs()) return false;
            File[] kids = src.listFiles();
            if (kids == null) return false;
            byte[] buf = new byte[32768];
            for (File k : kids) {
                File target = new File(dst, k.getName());
                if (k.isDirectory()) {
                    if (!moveOrCopyDir(k, target)) return false;
                } else {
                    try (FileInputStream fis = new FileInputStream(k);
                         FileOutputStream fos = new FileOutputStream(target)) {
                        int n;
                        while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
                    }
                }
            }
            deleteRecursive(src);
            return true;
        } catch (IOException e) {
            Log.e(TAG, "moveOrCopyDir fallback failed", e);
            return false;
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRecursive(k);
            }
        }
        f.delete();
    }
}
