package com.astrodx.plugin;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-Activity Batch Downloader & Random Chart Gacha Downloader for AstroDX Space.
 *
 * Zero-nav-bar-wakeup (mounted directly via ImmersiveUiHelper.showOverlay).
 * Supports:
 *  1. Batch Download from current page (select all uninstalled / select all / custom pick + live queue).
 *  2. Random Gacha Download by Source, Difficulty range, Cabinet (DX/STD), PV availability, and Count (1/3/5/10),
 *     with either Preview+Reroll or Instant 1-tap Random Download + Jump to Song when complete.
 */
public final class BatchDownloadDialog {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();

    private static final String[] SRC_KEYS = {"current", "majdata", "saop", "adxc", "all"};
    private static final String[] SRC_LABELS = {"当前源", "Majdata", "SAOP 官谱", "ADXC 社区", "全源混合"};

    private static final String[] DIFF_KEYS = {"all", "le11", "12", "13", "13p", "14", "14p", "15p", "utage"};
    private static final String[] DIFF_LABELS = {"全部定数", "≤11+", "12~12+", "13", "13+", "14", "14+", "15+", "宴会场"};

    private static final int[] COUNTS = {1, 3, 5, 10};

    private static volatile ImmersiveUiHelper.OverlayHandle sOverlay;

    private static int dp(Context ctx, int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics()));
    }

    private static GradientDrawable rounded(Context ctx, int fill, int stroke, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setCornerRadius(dp(ctx, radiusDp));
        if (stroke != 0) gd.setStroke(dp(ctx, 1), stroke);
        return gd;
    }

    private static Button makeBtn(Context ctx, String text, int fill, int stroke, View.OnClickListener l) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTypeface(null, Typeface.BOLD);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setPadding(dp(ctx, 12), dp(ctx, 5), dp(ctx, 12), dp(ctx, 5));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(dp(ctx, 34));
        b.setBackground(rounded(ctx, fill, stroke, 8));
        b.setOnClickListener(l);
        return b;
    }

    private static String summarizeLevels(LocalSpaceServer.ChartDetailInfo info) {
        StringBuilder sb = new StringBuilder();
        String[] names = {"Easy", "Basic", "Adv", "Exp", "Mas", "Re:M", "宴"};
        for (int i = 0; i < Math.min(7, info.levels.size()); i++) {
            String lv = info.levels.get(i);
            if (lv == null || lv.isEmpty()) continue;
            if (sb.length() > 0) sb.append(" / ");
            sb.append(names[i]).append(" ").append(lv);
        }
        return sb.length() > 0 ? sb.toString() : "未知难度";
    }

    private static void dismissCurrent() {
        if (sOverlay != null && sOverlay.isShowing()) {
            sOverlay.dismiss();
        }
    }

    private static LinearLayout buildShell(final Activity act, String title, final Runnable onClose) {
        dismissCurrent();
        LinearLayout backdrop = new LinearLayout(act);
        backdrop.setOrientation(LinearLayout.VERTICAL);
        backdrop.setGravity(Gravity.CENTER);
        backdrop.setBackgroundColor(Color.parseColor("#CC050810"));
        ImmersiveUiHelper.applySafeAreaPadding(backdrop, 26, 18, 26, 22);

        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(act, Color.parseColor("#131A2A"), Color.parseColor("#2B3D60"), 14));
        card.setPadding(dp(act, 18), dp(act, 14), dp(act, 18), dp(act, 14));
        card.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout top = new LinearLayout(act);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.bottomMargin = dp(act, 10);
        top.setLayoutParams(tlp);

        TextView tv = new TextView(act);
        tv.setText(title);
        tv.setTextColor(Color.WHITE);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        tv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
        top.addView(tv);

        top.addView(makeBtn(act, "✕ 关闭", Color.parseColor("#334155"), 0, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (onClose != null) onClose.run();
                dismissCurrent();
            }
        }));
        card.addView(top);

        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));
        card.addView(body);

        backdrop.addView(card);
        sOverlay = ImmersiveUiHelper.showOverlay(act, backdrop, true, onClose);
        return body;
    }

    // =========================================================================
    // 1. Batch Download from Current Space Page
    // =========================================================================
    public static void showBatchPageModal(final Activity act) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                final List<LocalSpaceServer.ChartDetailInfo> charts = LocalSpaceServer.getCurrentPageCharts();
                if (charts.isEmpty()) {
                    WebViewSessionEngine.showToast("当前页暂无可批量下载的谱面");
                    return;
                }

                LinearLayout body = buildShell(act, "📦 批量下载（当前页共 " + charts.size() + " 首）", null);

                final boolean[] selected = new boolean[charts.size()];
                final boolean[] installed = new boolean[charts.size()];
                final CheckBox[] rowChecks = new CheckBox[charts.size()];

                for (int i = 0; i < charts.size(); i++) {
                    File f = ChartDetailDialog.findInstalledFolder(act, charts.get(i));
                    installed[i] = (f != null);
                    selected[i] = !installed[i]; // default select all uninstalled!
                }

                final Button startBtn = makeBtn(act, "⬇ 开始批量下载", Color.parseColor("#2563EB"), 0, null);
                final Runnable updateStartLabel = new Runnable() {
                    @Override
                    public void run() {
                        int cnt = 0;
                        for (boolean b : selected) if (b) cnt++;
                        startBtn.setText("⬇ 开始批量下载 (已选 " + cnt + " 首)");
                        startBtn.setEnabled(cnt > 0);
                        startBtn.setAlpha(cnt > 0 ? 1.0f : 0.45f);
                    }
                };

                // Quick selection toolbar
                LinearLayout selBar = new LinearLayout(act);
                selBar.setOrientation(LinearLayout.HORIZONTAL);
                selBar.setGravity(Gravity.CENTER_VERTICAL);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                slp.bottomMargin = dp(act, 8);
                selBar.setLayoutParams(slp);

                Button btnUninst = makeBtn(act, "全选未安装", Color.parseColor("#0F766E"), 0, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        for (int i = 0; i < charts.size(); i++) {
                            selected[i] = !installed[i];
                            if (rowChecks[i] != null) rowChecks[i].setChecked(selected[i]);
                        }
                        updateStartLabel.run();
                    }
                });
                Button btnAll = makeBtn(act, "全选本页", Color.parseColor("#1E293B"), Color.parseColor("#475569"), new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        for (int i = 0; i < charts.size(); i++) {
                            selected[i] = true;
                            if (rowChecks[i] != null) rowChecks[i].setChecked(true);
                        }
                        updateStartLabel.run();
                    }
                });
                Button btnNone = makeBtn(act, "清空选择", Color.parseColor("#1E293B"), Color.parseColor("#475569"), new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        for (int i = 0; i < charts.size(); i++) {
                            selected[i] = false;
                            if (rowChecks[i] != null) rowChecks[i].setChecked(false);
                        }
                        updateStartLabel.run();
                    }
                });
                for (Button b : new Button[]{btnUninst, btnAll, btnNone}) {
                    LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, dp(act, 32));
                    blp.rightMargin = dp(act, 6);
                    b.setLayoutParams(blp);
                    selBar.addView(b);
                }

                final CheckBox pvCheck = new CheckBox(act);
                pvCheck.setText("包含 PV 视频");
                pvCheck.setTextColor(Color.parseColor("#CBD5E1"));
                pvCheck.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                pvCheck.setChecked(false);
                LinearLayout.LayoutParams pvlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                pvlp.leftMargin = dp(act, 10);
                pvCheck.setLayoutParams(pvlp);
                selBar.addView(pvCheck);

                final CheckBox overwriteCheck = new CheckBox(act);
                overwriteCheck.setText("覆盖已安装");
                overwriteCheck.setTextColor(Color.parseColor("#CBD5E1"));
                overwriteCheck.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                overwriteCheck.setChecked(false);
                LinearLayout.LayoutParams owlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                owlp.leftMargin = dp(act, 8);
                overwriteCheck.setLayoutParams(owlp);
                selBar.addView(overwriteCheck);

                body.addView(selBar);

                // Scrollable chart list
                ScrollView sv = new ScrollView(act);
                sv.setBackground(rounded(act, Color.parseColor("#0D1320"), Color.parseColor("#1E2C47"), 10));
                sv.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));
                LinearLayout.LayoutParams svlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
                svlp.bottomMargin = dp(act, 10);
                sv.setLayoutParams(svlp);

                LinearLayout listBox = new LinearLayout(act);
                listBox.setOrientation(LinearLayout.VERTICAL);

                for (int i = 0; i < charts.size(); i++) {
                    final int idx = i;
                    final LocalSpaceServer.ChartDetailInfo info = charts.get(i);
                    LinearLayout row = new LinearLayout(act);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(dp(act, 8), dp(act, 6), dp(act, 8), dp(act, 6));
                    row.setBackground(rounded(act, Color.parseColor("#151F33"), Color.parseColor("#243452"), 8));
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    rlp.bottomMargin = dp(act, 6);
                    row.setLayoutParams(rlp);

                    CheckBox cb = new CheckBox(act);
                    cb.setChecked(selected[idx]);
                    cb.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                        @Override
                        public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                            selected[idx] = isChecked;
                            updateStartLabel.run();
                        }
                    });
                    rowChecks[idx] = cb;
                    row.addView(cb);

                    TextView titleTv = new TextView(act);
                    titleTv.setText(info.title + "  —  " + info.artist);
                    titleTv.setTextColor(Color.WHITE);
                    titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                    titleTv.setSingleLine(true);
                    titleTv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
                    row.addView(titleTv);

                    TextView diffTv = new TextView(act);
                    diffTv.setText(summarizeLevels(info));
                    diffTv.setTextColor(Color.parseColor("#C084FC"));
                    diffTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                    diffTv.setPadding(dp(act, 8), 0, dp(act, 8), 0);
                    row.addView(diffTv);

                    TextView stTv = new TextView(act);
                    stTv.setText(installed[idx] ? "已安装" : "未安装");
                    stTv.setTextColor(Color.parseColor(installed[idx] ? "#4ADE80" : "#94A3B8"));
                    stTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                    row.addView(stTv);

                    row.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            cb.setChecked(!cb.isChecked());
                        }
                    });
                    listBox.addView(row);
                }
                sv.addView(listBox);
                body.addView(sv);

                startBtn.setLayoutParams(new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 42)));
                startBtn.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        List<LocalSpaceServer.ChartDetailInfo> chosen = new ArrayList<>();
                        for (int i = 0; i < charts.size(); i++) {
                            if (selected[i]) chosen.add(charts.get(i));
                        }
                        if (chosen.isEmpty()) return;
                        runBatchQueueModal(act, chosen, pvCheck.isChecked(), overwriteCheck.isChecked());
                    }
                });
                updateStartLabel.run();
                body.addView(startBtn);
            }
        });
    }

    // =========================================================================
    // 2. Random Chart Gacha & Downloader (by Source / Difficulty / Cabinet / Count)
    // =========================================================================
    public static void showRandomGachaModal(final Activity act) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                LinearLayout body = buildShell(act, "🎲 随机抽谱下载（按定数 / 来源 / 谱型随机抽取）", null);

                final String[] pickedSrc = {"current"};
                final String[] pickedDiff = {LocalSpaceServer.getFilterDiff()};
                final String[] pickedCab = {LocalSpaceServer.getFilterCabinet()};
                final int[] pickedCount = {3};
                final List<LocalSpaceServer.ChartDetailInfo> previewList = new ArrayList<>();

                // --- Source Row ---
                TextView l1 = new TextView(act);
                l1.setText("① 抽谱来源：");
                l1.setTextColor(Color.parseColor("#93C5FD"));
                l1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                body.addView(l1);

                final Button[] srcBtns = new Button[SRC_KEYS.length];
                LinearLayout srcRow = new LinearLayout(act);
                srcRow.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                srLp.topMargin = dp(act, 4);
                srLp.bottomMargin = dp(act, 8);
                srcRow.setLayoutParams(srLp);
                for (int i = 0; i < SRC_KEYS.length; i++) {
                    final int idx = i;
                    srcBtns[i] = makeBtn(act, SRC_LABELS[i], Color.parseColor("#1E293B"), Color.parseColor("#475569"),
                            new View.OnClickListener() {
                                @Override
                                public void onClick(View v) {
                                    pickedSrc[0] = SRC_KEYS[idx];
                                    for (int k = 0; k < srcBtns.length; k++) {
                                        boolean sel = (k == idx);
                                        srcBtns[k].setBackground(rounded(act,
                                                Color.parseColor(sel ? "#2563EB" : "#1E293B"),
                                                Color.parseColor(sel ? "#93C5FD" : "#475569"), 8));
                                    }
                                }
                            });
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(act, 34), 1.0f);
                    lp.rightMargin = dp(act, 5);
                    srcBtns[i].setLayoutParams(lp);
                    srcRow.addView(srcBtns[i]);
                }
                srcBtns[0].setBackground(rounded(act, Color.parseColor("#2563EB"), Color.parseColor("#93C5FD"), 8));
                body.addView(srcRow);

                // --- Difficulty Row ---
                TextView l2 = new TextView(act);
                l2.setText("② 定数范围：");
                l2.setTextColor(Color.parseColor("#C084FC"));
                l2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                body.addView(l2);

                final Button[] diffBtns = new Button[DIFF_KEYS.length];
                LinearLayout diffRow = new LinearLayout(act);
                diffRow.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams drLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                drLp.topMargin = dp(act, 4);
                drLp.bottomMargin = dp(act, 8);
                diffRow.setLayoutParams(drLp);
                for (int i = 0; i < DIFF_KEYS.length; i++) {
                    final int idx = i;
                    boolean initSel = DIFF_KEYS[i].equals(pickedDiff[0]);
                    diffBtns[i] = makeBtn(act, DIFF_LABELS[i],
                            Color.parseColor(initSel ? "#7C3AED" : "#1E293B"),
                            Color.parseColor(initSel ? "#C084FC" : "#475569"),
                            new View.OnClickListener() {
                                @Override
                                public void onClick(View v) {
                                    pickedDiff[0] = DIFF_KEYS[idx];
                                    for (int k = 0; k < diffBtns.length; k++) {
                                        boolean sel = (k == idx);
                                        diffBtns[k].setBackground(rounded(act,
                                                Color.parseColor(sel ? "#7C3AED" : "#1E293B"),
                                                Color.parseColor(sel ? "#C084FC" : "#475569"), 8));
                                    }
                                }
                            });
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(act, 34), 1.0f);
                    lp.rightMargin = dp(act, 4);
                    diffBtns[i].setLayoutParams(lp);
                    diffRow.addView(diffBtns[i]);
                }
                body.addView(diffRow);

                // --- Count & Options Row ---
                LinearLayout optRow = new LinearLayout(act);
                optRow.setOrientation(LinearLayout.HORIZONTAL);
                optRow.setGravity(Gravity.CENTER_VERTICAL);
                LinearLayout.LayoutParams orLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                orLp.bottomMargin = dp(act, 8);
                optRow.setLayoutParams(orLp);

                TextView l3 = new TextView(act);
                l3.setText("③ 数量：");
                l3.setTextColor(Color.parseColor("#CBD5E1"));
                l3.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                optRow.addView(l3);

                final Button[] cntBtns = new Button[COUNTS.length];
                for (int i = 0; i < COUNTS.length; i++) {
                    final int idx = i;
                    boolean sel = (COUNTS[i] == pickedCount[0]);
                    cntBtns[i] = makeBtn(act, COUNTS[i] + " 首",
                            Color.parseColor(sel ? "#059669" : "#1E293B"),
                            Color.parseColor(sel ? "#34D399" : "#475569"),
                            new View.OnClickListener() {
                                @Override
                                public void onClick(View v) {
                                    pickedCount[0] = COUNTS[idx];
                                    for (int k = 0; k < cntBtns.length; k++) {
                                        boolean s = (k == idx);
                                        cntBtns[k].setBackground(rounded(act,
                                                Color.parseColor(s ? "#059669" : "#1E293B"),
                                                Color.parseColor(s ? "#34D399" : "#475569"), 8));
                                    }
                                }
                            });
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, dp(act, 32));
                    lp.leftMargin = dp(act, 5);
                    cntBtns[i].setLayoutParams(lp);
                    optRow.addView(cntBtns[i]);
                }

                final CheckBox onlyUninstCb = new CheckBox(act);
                onlyUninstCb.setText("排除已安装");
                onlyUninstCb.setTextColor(Color.parseColor("#CBD5E1"));
                onlyUninstCb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                onlyUninstCb.setChecked(true);
                LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                ulp.leftMargin = dp(act, 14);
                onlyUninstCb.setLayoutParams(ulp);
                optRow.addView(onlyUninstCb);

                final CheckBox onlyPvCb = new CheckBox(act);
                onlyPvCb.setText("仅含PV(SAOP)");
                onlyPvCb.setTextColor(Color.parseColor("#CBD5E1"));
                onlyPvCb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                onlyPvCb.setChecked(false);
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                plp.leftMargin = dp(act, 8);
                onlyPvCb.setLayoutParams(plp);
                optRow.addView(onlyPvCb);

                final CheckBox dlPvCb = new CheckBox(act);
                dlPvCb.setText("下载时包含PV");
                dlPvCb.setTextColor(Color.parseColor("#CBD5E1"));
                dlPvCb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                dlPvCb.setChecked(false);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                dlp.leftMargin = dp(act, 8);
                dlPvCb.setLayoutParams(dlp);
                optRow.addView(dlPvCb);

                body.addView(optRow);

                // --- Preview Box ---
                ScrollView sv = new ScrollView(act);
                sv.setBackground(rounded(act, Color.parseColor("#0D1320"), Color.parseColor("#1E2C47"), 10));
                sv.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));
                LinearLayout.LayoutParams svlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
                svlp.bottomMargin = dp(act, 10);
                sv.setLayoutParams(svlp);

                final TextView previewTv = new TextView(act);
                previewTv.setTextColor(Color.parseColor("#CBD5E1"));
                previewTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                previewTv.setLineSpacing(dp(act, 4), 1.0f);
                previewTv.setText("点击下方「🎲 随机抽一轮预览」先看抽到哪些曲子，或直接点「⚡ 立即随机抽取并下载」！\n"
                        + "• 支持按定数（如 13+ / 14 / 14+ / 宴会场）精准盲盒抽歌\n"
                        + "• 自动归类到对应收藏夹，下载完成后可直接跳转到刚抽的曲目游玩！");
                sv.addView(previewTv);
                body.addView(sv);

                // --- Action Buttons ---
                LinearLayout actRow = new LinearLayout(act);
                actRow.setOrientation(LinearLayout.HORIZONTAL);

                final Button previewBtn = makeBtn(act, "🎲 随机抽一轮预览", Color.parseColor("#7C3AED"), 0, null);
                final Button dlPreviewBtn = makeBtn(act, "⬇ 下载本轮抽中曲目", Color.parseColor("#16A34A"), 0, null);
                dlPreviewBtn.setVisibility(View.GONE);
                final Button directBtn = makeBtn(act, "⚡ 直接随机抽取并下载", Color.parseColor("#2563EB"), 0, null);

                LinearLayout.LayoutParams b1lp = new LinearLayout.LayoutParams(0, dp(act, 42), 1.0f);
                b1lp.rightMargin = dp(act, 8);
                previewBtn.setLayoutParams(b1lp);
                LinearLayout.LayoutParams b2lp = new LinearLayout.LayoutParams(0, dp(act, 42), 1.0f);
                b2lp.rightMargin = dp(act, 8);
                dlPreviewBtn.setLayoutParams(b2lp);
                directBtn.setLayoutParams(new LinearLayout.LayoutParams(0, dp(act, 42), 1.0f));

                actRow.addView(previewBtn);
                actRow.addView(dlPreviewBtn);
                actRow.addView(directBtn);
                body.addView(actRow);

                previewBtn.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        previewBtn.setEnabled(false);
                        directBtn.setEnabled(false);
                        previewTv.setText("正在按条件随机抽取谱面池，请稍候...");
                        EXEC.execute(new Runnable() {
                            @Override
                            public void run() {
                                final List<LocalSpaceServer.ChartDetailInfo> drawn = LocalSpaceServer.drawRandomCharts(
                                        pickedSrc[0], pickedDiff[0], pickedCab[0],
                                        onlyPvCb.isChecked(), onlyUninstCb.isChecked(), pickedCount[0]);
                                MAIN.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        previewBtn.setEnabled(true);
                                        directBtn.setEnabled(true);
                                        previewList.clear();
                                        previewList.addAll(drawn);
                                        if (drawn.isEmpty()) {
                                            previewTv.setText("⚠ 未找到符合当前条件的谱面，请放宽定数或取消「仅含PV / 排除已安装」后再试。");
                                            dlPreviewBtn.setVisibility(View.GONE);
                                        } else {
                                            StringBuilder sb = new StringBuilder();
                                            sb.append("🎲 本轮共抽中 ").append(drawn.size()).append(" 首谱面：\n\n");
                                            for (int i = 0; i < drawn.size(); i++) {
                                                LocalSpaceServer.ChartDetailInfo c = drawn.get(i);
                                                sb.append(i + 1).append(". [").append(c.collectionName).append("] ")
                                                        .append(c.title).append(" — ").append(c.artist)
                                                        .append("  (").append(summarizeLevels(c)).append(")\n");
                                            }
                                            previewTv.setText(sb.toString());
                                            previewBtn.setText("🔄 换一批");
                                            dlPreviewBtn.setText("⬇ 下载这 " + drawn.size() + " 首");
                                            dlPreviewBtn.setVisibility(View.VISIBLE);
                                        }
                                    }
                                });
                            }
                        });
                    }
                });

                dlPreviewBtn.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (previewList.isEmpty()) return;
                        runBatchQueueModal(act, new ArrayList<>(previewList), dlPvCb.isChecked(), false);
                    }
                });

                directBtn.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        previewBtn.setEnabled(false);
                        directBtn.setEnabled(false);
                        previewTv.setText("正在随机抽取谱面并启动下载队列...");
                        EXEC.execute(new Runnable() {
                            @Override
                            public void run() {
                                final List<LocalSpaceServer.ChartDetailInfo> drawn = LocalSpaceServer.drawRandomCharts(
                                        pickedSrc[0], pickedDiff[0], pickedCab[0],
                                        onlyPvCb.isChecked(), onlyUninstCb.isChecked(), pickedCount[0]);
                                MAIN.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (drawn.isEmpty()) {
                                            previewBtn.setEnabled(true);
                                            directBtn.setEnabled(true);
                                            previewTv.setText("⚠ 未找到符合条件的谱面，请调整定数或来源后重试。");
                                        } else {
                                            runBatchQueueModal(act, drawn, dlPvCb.isChecked(), false);
                                        }
                                    }
                                });
                            }
                        });
                    }
                });
            }
        });
    }

    // =========================================================================
    // 3. Shared Live Batch Queue Progress Runner
    // =========================================================================
    private static void runBatchQueueModal(
            final Activity act,
            final List<LocalSpaceServer.ChartDetailInfo> queue,
            final boolean withVideo,
            final boolean overwrite) {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        LinearLayout body = buildShell(act, "⬇ 批量下载队列（共 " + queue.size() + " 首）", new Runnable() {
            @Override
            public void run() {
                cancelled.set(true);
            }
        });

        final TextView overallTv = new TextView(act);
        overallTv.setText("准备开始下载第 1 / " + queue.size() + " 首...");
        overallTv.setTextColor(Color.WHITE);
        overallTv.setTypeface(null, Typeface.BOLD);
        overallTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        body.addView(overallTv);

        final ProgressBar overallBar = new ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal);
        overallBar.setMax(queue.size() * 100);
        overallBar.setProgress(0);
        LinearLayout.LayoutParams oblp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 8));
        oblp.topMargin = dp(act, 6);
        oblp.bottomMargin = dp(act, 10);
        overallBar.setLayoutParams(oblp);
        body.addView(overallBar);

        final TextView itemTv = new TextView(act);
        itemTv.setTextColor(Color.parseColor("#93C5FD"));
        itemTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        itemTv.setText("初始化下载...");
        body.addView(itemTv);

        final ProgressBar itemBar = new ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal);
        itemBar.setMax(100);
        itemBar.setProgress(0);
        LinearLayout.LayoutParams iblp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 6));
        iblp.topMargin = dp(act, 4);
        iblp.bottomMargin = dp(act, 10);
        itemBar.setLayoutParams(iblp);
        body.addView(itemBar);

        ScrollView sv = new ScrollView(act);
        sv.setBackground(rounded(act, Color.parseColor("#0D1320"), Color.parseColor("#1E2C47"), 10));
        sv.setPadding(dp(act, 12), dp(act, 10), dp(act, 12), dp(act, 10));
        LinearLayout.LayoutParams svlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        svlp.bottomMargin = dp(act, 10);
        sv.setLayoutParams(svlp);

        final TextView logTv = new TextView(act);
        logTv.setTextColor(Color.parseColor("#CBD5E1"));
        logTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        logTv.setLineSpacing(dp(act, 3), 1.0f);
        sv.addView(logTv);
        body.addView(sv);

        LinearLayout footer = new LinearLayout(act);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        final Button stopBtn = makeBtn(act, "⏹ 停止剩余任务", Color.parseColor("#991B1B"), 0, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cancelled.set(true);
                overallTv.setText("正在等待当前曲目结束后停止...");
            }
        });
        final Button jumpBtn = makeBtn(act, "▶ 跳转到刚下的曲目", Color.parseColor("#16A34A"), 0, null);
        jumpBtn.setVisibility(View.GONE);

        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, dp(act, 40), 1.0f);
        slp.rightMargin = dp(act, 8);
        stopBtn.setLayoutParams(slp);
        jumpBtn.setLayoutParams(new LinearLayout.LayoutParams(0, dp(act, 40), 1.0f));
        footer.addView(stopBtn);
        footer.addView(jumpBtn);
        body.addView(footer);

        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                int okCnt = 0;
                int skipCnt = 0;
                int failCnt = 0;
                final StringBuilder logBuf = new StringBuilder();
                final LocalSpaceServer.ChartDetailInfo[] lastSuccess = {null};

                for (int i = 0; i < queue.size(); i++) {
                    if (cancelled.get()) {
                        logBuf.append("⏹ 已手动停止，剩余 ").append(queue.size() - i).append(" 首未下载。\n");
                        break;
                    }
                    final int idx = i;
                    final LocalSpaceServer.ChartDetailInfo info = queue.get(i);
                    final int okSnap = okCnt, skSnap = skipCnt, flSnap = failCnt;

                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            overallTv.setText(String.format(Locale.US,
                                    "正在处理第 %d / %d 首  (成功 %d · 跳过 %d · 失败 %d)",
                                    idx + 1, queue.size(), okSnap, skSnap, flSnap));
                            overallBar.setProgress(idx * 100);
                            itemBar.setProgress(5);
                            itemTv.setText("[" + info.collectionName + "] " + info.title);
                        }
                    });

                    File existing = ChartDetailDialog.findInstalledFolder(act, info);
                    if (existing != null && !overwrite && SpacePluginBridge.nativeIsLevelIndexed(existing.getName())) {
                        skipCnt++;
                        logBuf.append("↷ 跳过已安装：").append(info.title).append(" (").append(info.folderName).append(")\n");
                    } else {
                        String err = ChartDetailDialog.downloadExtractAndInstall(
                                act, info, withVideo, existing != null,
                                new LocalSpaceServer.ProgressCallback() {
                                    @Override
                                    public void onProgress(final int pct, final String msg) {
                                        MAIN.post(new Runnable() {
                                            @Override
                                            public void run() {
                                                itemBar.setProgress(pct);
                                                overallBar.setProgress(idx * 100 + pct);
                                                itemTv.setText(info.title + " — " + msg);
                                            }
                                        });
                                    }
                                });
                        if (err == null || err.isEmpty()) {
                            okCnt++;
                            lastSuccess[0] = info;
                            logBuf.append("✓ 成功：").append(info.title).append("  → [").append(info.collectionName).append("]\n");
                        } else {
                            failCnt++;
                            logBuf.append("✕ 失败：").append(info.title).append(" (").append(err).append(")\n");
                        }
                    }

                    final String curLog = logBuf.toString();
                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            logTv.setText(curLog);
                        }
                    });
                }

                final int fOk = okCnt, fSkip = skipCnt, fFail = failCnt;
                final String finalLog = logBuf.toString();
                MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        overallBar.setProgress(queue.size() * 100);
                        itemBar.setProgress(100);
                        overallTv.setText(String.format(Locale.US,
                                "✓ 队列结束：成功 %d 首 · 跳过 %d 首 · 失败 %d 首", fOk, fSkip, fFail));
                        itemTv.setText(fOk > 0 ? "所有成功曲目已入库并归类到对应收藏夹！" : "下载任务已结束");
                        logTv.setText(finalLog);
                        stopBtn.setText("✕ 完成并关闭");
                        stopBtn.setBackground(rounded(act, Color.parseColor("#334155"), 0, 8));
                        stopBtn.setOnClickListener(new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                dismissCurrent();
                            }
                        });
                        if (lastSuccess[0] != null) {
                            jumpBtn.setVisibility(View.VISIBLE);
                            jumpBtn.setText("▶ 跳转到「" + lastSuccess[0].title + "」");
                            jumpBtn.setOnClickListener(new View.OnClickListener() {
                                @Override
                                public void onClick(View v) {
                                    dismissCurrent();
                                    SpacePluginBridge.nativeJumpToLevel(
                                            lastSuccess[0].folderName, lastSuccess[0].collectionName);
                                }
                            });
                        }
                    }
                });
            }
        });
    }
}
