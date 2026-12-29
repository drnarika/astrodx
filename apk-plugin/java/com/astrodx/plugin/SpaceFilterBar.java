package com.astrodx.plugin;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Compact, zero-nav-bar in-Activity bottom toolbar shown ONLY while AstroDX's
 * SpaceLevelDiscoveryScreen is active.
 *
 * Solves two major UX pain points at once:
 *  1. Replaces AstroDX's 0-based broken pagination ("◀ [0] ◀") with clean 1-based pagination
 *     ("第 1 / 197 页 · 1965 首"), First/Prev/Next buttons, and a quick page-jump modal.
 *  2. Adds live Source switching, Sort order, Difficulty range filter, and Uninstalled/PV/Cabinet
 *     filters without leaving the native 60fps Space card grid.
 */
public final class SpaceFilterBar {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static final String[] SOURCE_LABELS = {"Majdata", "SAOP", "ADXC", "ALL", "Official"};
    private static final String[] SORT_KEYS = {"default", "hot", "lv_desc", "lv_asc", "title"};
    private static final String[] SORT_LABELS = {"默认最新", "热度/点赞", "高定数 ↓", "低定数 ↑", "标题 A-Z"};

    private static final String[] DIFF_KEYS = {"all", "le11", "12", "13", "13p", "14", "14p", "15p", "utage"};
    private static final String[] DIFF_LABELS = {"全部定数", "≤11+", "12~12+", "13", "13+", "14", "14+", "15+", "宴会场"};

    private static volatile View sBarContainer;
    private static volatile Button sSourceBtn;
    private static volatile Button sSortBtn;
    private static volatile Button sDiffBtn;
    private static volatile Button sExtraBtn;
    private static volatile Button sPageBtn;
    private static volatile Button sPrevBtn;
    private static volatile Button sNextBtn;
    private static volatile Button sFirstBtn;
    private static volatile ImmersiveUiHelper.OverlayHandle sPickerOverlay;

    private static volatile int sCurPage1 = 1;
    private static volatile int sTotalPages = 1;
    private static volatile int sTotalCount = 0;
    private static volatile String sCurMode = "majdata";

    public static void setVisible(final boolean visible) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                Activity act = WebViewSessionEngine.getUnityActivity();
                if (act == null || act.isFinishing()) return;
                ViewGroup content = act.findViewById(android.R.id.content);
                if (content == null) content = (ViewGroup) act.getWindow().getDecorView();

                if (visible) {
                    if (sBarContainer == null || sBarContainer.getParent() == null) {
                        buildBar(act, content);
                    }
                    refreshLabels();
                    sBarContainer.setVisibility(View.VISIBLE);
                    sBarContainer.bringToFront();
                } else {
                    if (sBarContainer != null) {
                        sBarContainer.setVisibility(View.GONE);
                    }
                    if (sPickerOverlay != null && sPickerOverlay.isShowing()) {
                        sPickerOverlay.dismiss();
                    }
                }
            }
        });
    }

    public static void updatePageInfo(final String mode, final int page1Based, final int totalPages, final int totalCount) {
        sCurMode = mode != null ? mode : "majdata";
        sCurPage1 = Math.max(1, page1Based);
        sTotalPages = Math.max(1, totalPages);
        sTotalCount = Math.max(0, totalCount);
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                refreshLabels();
            }
        });
    }

    private static int dp(Context ctx, int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics()));
    }

    private static GradientDrawable pill(Context ctx, int fill, int stroke, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setCornerRadius(dp(ctx, radiusDp));
        if (stroke != 0) gd.setStroke(dp(ctx, 1), stroke);
        return gd;
    }

    private static Button makeChip(Context ctx, String text, int fill, int stroke, View.OnClickListener l) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTypeface(null, Typeface.BOLD);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        b.setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(dp(ctx, 32));
        b.setBackground(pill(ctx, fill, stroke, 16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(ctx, 32));
        lp.leftMargin = dp(ctx, 4);
        lp.rightMargin = dp(ctx, 4);
        b.setLayoutParams(lp);
        b.setOnClickListener(l);
        return b;
    }

    private static void buildBar(final Activity act, ViewGroup content) {
        HorizontalScrollView scroll = new HorizontalScrollView(act);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setElevation(500f);

        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(act, 8), dp(act, 5), dp(act, 8), dp(act, 5));
        row.setBackground(pill(act, Color.parseColor("#E8101829"), Color.parseColor("#334B78"), 22));

        // 1. Source quick-switch chip
        sSourceBtn = makeChip(act, "🌐 Majdata", Color.parseColor("#1D4ED8"), Color.parseColor("#60A5FA"),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openSourcePicker(act);
                    }
                });
        row.addView(sSourceBtn);

        // 2. Difficulty range filter chip
        sDiffBtn = makeChip(act, "🎯 全部定数", Color.parseColor("#1E293B"), Color.parseColor("#475569"),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openDiffPicker(act);
                    }
                });
        row.addView(sDiffBtn);

        // 3. Sort chip
        sSortBtn = makeChip(act, "↕ 默认最新", Color.parseColor("#1E293B"), Color.parseColor("#475569"),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openSortPicker(act);
                    }
                });
        row.addView(sSortBtn);

        // 4. Extra filters chip (onlyUninstalled / hasPV / DX / STD)
        sExtraBtn = makeChip(act, "⚙ 筛选", Color.parseColor("#1E293B"), Color.parseColor("#475569"),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openExtraFilterPicker(act);
                    }
                });
        row.addView(sExtraBtn);

        // 4b. Batch Download & Random Gacha chips
        Button batchBtn = makeChip(act, "📦 批量", Color.parseColor("#0F766E"), Color.parseColor("#2DD4BF"),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        BatchDownloadDialog.showBatchPageModal(act);
                    }
                });
        Button randomBtn = makeChip(act, "🎲 随机", Color.parseColor("#7C3AED"), Color.parseColor("#C084FC"),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        BatchDownloadDialog.showRandomGachaModal(act);
                    }
                });
        row.addView(batchBtn);
        row.addView(randomBtn);

        // Visual divider
        View div = new View(act);
        div.setBackgroundColor(Color.parseColor("#334155"));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(act, 1), dp(act, 20));
        dlp.leftMargin = dp(act, 6);
        dlp.rightMargin = dp(act, 6);
        div.setLayoutParams(dlp);
        row.addView(div);

        // 5. Clean 1-based pagination controls
        sFirstBtn = makeChip(act, "⏮", Color.parseColor("#1E293B"), Color.parseColor("#334155"),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        jumpToPage1Based(1);
                    }
                });
        sPrevBtn = makeChip(act, "◀ 上页", Color.parseColor("#1E293B"), Color.parseColor("#334155"),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        jumpToPage1Based(Math.max(1, sCurPage1 - 1));
                    }
                });
        sPageBtn = makeChip(act, "第 1 / 1 页", Color.parseColor("#0F294A"), Color.parseColor("#38BDF8"),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openPageJumpModal(act);
                    }
                });
        sNextBtn = makeChip(act, "下页 ▶", Color.parseColor("#1E293B"), Color.parseColor("#334155"),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        jumpToPage1Based(Math.min(sTotalPages, sCurPage1 + 1));
                    }
                });

        row.addView(sFirstBtn);
        row.addView(sPrevBtn);
        row.addView(sPageBtn);
        row.addView(sNextBtn);

        scroll.addView(row);

        int[] safe = ImmersiveUiHelper.getSafeInsetsPx(act.getWindow().getDecorView());
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.bottomMargin = dp(act, 14) + safe[3];
        lp.leftMargin = dp(act, 12) + safe[0];
        lp.rightMargin = dp(act, 12) + safe[2];
        content.addView(scroll, lp);
        sBarContainer = scroll;
    }

    private static void jumpToPage1Based(int p1) {
        int clamped = Math.max(1, Math.min(Math.max(1, sTotalPages), p1));
        SpacePluginBridge.nativeSetDiscoveryPage(clamped - 1);
    }

    private static void triggerReloadResetPage() {
        refreshLabels();
        SpacePluginBridge.nativeReloadDiscovery();
    }

    private static void refreshLabels() {
        if (sBarContainer == null) return;
        Context ctx = sBarContainer.getContext();

        // Source chip
        String srcDisp = "Majdata";
        if ("saop".equals(sCurMode)) srcDisp = "SAOP";
        else if ("adxc".equals(sCurMode)) srcDisp = "ADXC";
        else if ("all".equals(sCurMode)) srcDisp = "ALL";
        else if ("official".equals(sCurMode)) srcDisp = "Official";
        if (sSourceBtn != null) sSourceBtn.setText("🌐 " + srcDisp);

        // Diff chip
        String dk = LocalSpaceServer.getFilterDiff();
        String dLabel = "全部定数";
        for (int i = 0; i < DIFF_KEYS.length; i++) {
            if (DIFF_KEYS[i].equals(dk)) {
                dLabel = DIFF_LABELS[i];
                break;
            }
        }
        if (sDiffBtn != null) {
            boolean active = !"all".equals(dk);
            sDiffBtn.setText("🎯 " + dLabel);
            sDiffBtn.setBackground(pill(ctx,
                    Color.parseColor(active ? "#7C3AED" : "#1E293B"),
                    Color.parseColor(active ? "#C084FC" : "#475569"), 16));
        }

        // Sort chip
        String sk = LocalSpaceServer.getFilterSort();
        String sLabel = "默认最新";
        for (int i = 0; i < SORT_KEYS.length; i++) {
            if (SORT_KEYS[i].equals(sk)) {
                sLabel = SORT_LABELS[i];
                break;
            }
        }
        if (sSortBtn != null) {
            boolean active = !"default".equals(sk);
            sSortBtn.setText("↕ " + sLabel);
            sSortBtn.setBackground(pill(ctx,
                    Color.parseColor(active ? "#0369A1" : "#1E293B"),
                    Color.parseColor(active ? "#38BDF8" : "#475569"), 16));
        }

        // Extra chip
        int extraCnt = LocalSpaceServer.getActiveExtraFilterCount();
        if (sExtraBtn != null) {
            sExtraBtn.setText(extraCnt > 0 ? ("⚙ 筛选(" + extraCnt + ")") : "⚙ 筛选");
            sExtraBtn.setBackground(pill(ctx,
                    Color.parseColor(extraCnt > 0 ? "#0F766E" : "#1E293B"),
                    Color.parseColor(extraCnt > 0 ? "#2DD4BF" : "#475569"), 16));
        }

        // Page info button
        if (sPageBtn != null) {
            String countTxt = sTotalCount > 0 ? (" · " + sTotalCount + "首") : "";
            sPageBtn.setText("第 " + sCurPage1 + " / " + sTotalPages + " 页" + countTxt);
        }
        if (sPrevBtn != null) sPrevBtn.setAlpha(sCurPage1 <= 1 ? 0.45f : 1.0f);
        if (sFirstBtn != null) sFirstBtn.setAlpha(sCurPage1 <= 1 ? 0.45f : 1.0f);
        if (sNextBtn != null) sNextBtn.setAlpha(sCurPage1 >= sTotalPages ? 0.45f : 1.0f);
    }

    private static void showModalCard(Activity act, String title, LinearLayout body) {
        if (sPickerOverlay != null && sPickerOverlay.isShowing()) {
            sPickerOverlay.dismiss();
        }
        final ImmersiveUiHelper.OverlayHandle[] ref = new ImmersiveUiHelper.OverlayHandle[1];

        LinearLayout backdrop = new LinearLayout(act);
        backdrop.setOrientation(LinearLayout.VERTICAL);
        backdrop.setGravity(Gravity.CENTER);
        backdrop.setBackgroundColor(Color.parseColor("#B0050810"));
        ImmersiveUiHelper.applySafeAreaPadding(backdrop, 32, 24, 32, 24);
        backdrop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (ref[0] != null) ref[0].dismiss();
            }
        });

        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(pill(act, Color.parseColor("#131C2E"), Color.parseColor("#334B78"), 14));
        card.setPadding(dp(act, 18), dp(act, 14), dp(act, 18), dp(act, 16));
        card.setClickable(true);
        card.setLayoutParams(new LinearLayout.LayoutParams(dp(act, 480), ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout head = new LinearLayout(act);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView tv = new TextView(act);
        tv.setText(title);
        tv.setTextColor(Color.WHITE);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
        head.addView(tv);
        head.addView(makeChip(act, "✕", Color.parseColor("#334155"), 0, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (ref[0] != null) ref[0].dismiss();
            }
        }));
        card.addView(head);

        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(act, 12);
        body.setLayoutParams(blp);
        card.addView(body);

        backdrop.addView(card);
        ref[0] = ImmersiveUiHelper.showOverlay(act, backdrop, true, null);
        sPickerOverlay = ref[0];
    }

    private static void dismissModal() {
        if (sPickerOverlay != null) sPickerOverlay.dismiss();
    }

    private static void openSourcePicker(Activity act) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        for (int i = 0; i < SOURCE_LABELS.length; i++) {
            final int idx = i;
            boolean sel = (idx == 0 && "majdata".equals(sCurMode))
                    || (idx == 1 && "saop".equals(sCurMode))
                    || (idx == 2 && "adxc".equals(sCurMode))
                    || (idx == 3 && "all".equals(sCurMode))
                    || (idx == 4 && "official".equals(sCurMode));
            Button b = makeChip(act, SOURCE_LABELS[i],
                    Color.parseColor(sel ? "#2563EB" : "#1E293B"),
                    Color.parseColor(sel ? "#93C5FD" : "#475569"),
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            dismissModal();
                            SpacePluginBridge.nativeSwitchSource(idx);
                        }
                    });
            row.addView(b);
        }
        box.addView(row);
        showModalCard(act, "🌐 切换谱面源（即时刷新列表）", box);
    }

    private static void openDiffPicker(Activity act) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        String cur = LocalSpaceServer.getFilterDiff();
        for (int r = 0; r < DIFF_KEYS.length; r += 3) {
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = dp(act, 8);
            row.setLayoutParams(rlp);
            for (int c = r; c < Math.min(r + 3, DIFF_KEYS.length); c++) {
                final String key = DIFF_KEYS[c];
                boolean sel = key.equals(cur);
                Button b = makeChip(act, DIFF_LABELS[c],
                        Color.parseColor(sel ? "#7C3AED" : "#1E293B"),
                        Color.parseColor(sel ? "#C084FC" : "#475569"),
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                LocalSpaceServer.setFilterDiff(key);
                                dismissModal();
                                triggerReloadResetPage();
                            }
                        });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(act, 36), 1.0f);
                lp.leftMargin = dp(act, 4);
                lp.rightMargin = dp(act, 4);
                b.setLayoutParams(lp);
                row.addView(b);
            }
            box.addView(row);
        }
        showModalCard(act, "🎯 按定数/难度筛选", box);
    }

    private static void openSortPicker(Activity act) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        String cur = LocalSpaceServer.getFilterSort();
        for (int i = 0; i < SORT_KEYS.length; i++) {
            final String key = SORT_KEYS[i];
            boolean sel = key.equals(cur);
            Button b = makeChip(act, (sel ? "✓ " : "") + SORT_LABELS[i],
                    Color.parseColor(sel ? "#0369A1" : "#1E293B"),
                    Color.parseColor(sel ? "#38BDF8" : "#475569"),
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            LocalSpaceServer.setFilterSort(key);
                            dismissModal();
                            triggerReloadResetPage();
                        }
                    });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 36));
            lp.bottomMargin = dp(act, 6);
            b.setLayoutParams(lp);
            box.addView(b);
        }
        showModalCard(act, "↕ 排序方式", box);
    }

    private static void openExtraFilterPicker(final Activity act) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);

        final boolean onlyUninst = LocalSpaceServer.isFilterOnlyUninstalled();
        final boolean onlyPv = LocalSpaceServer.isFilterOnlyWithPv();
        final String cab = LocalSpaceServer.getFilterCabinet();

        Button b1 = makeChip(act, (onlyUninst ? "✓ " : "○ ") + "仅显示本地未安装的谱面",
                Color.parseColor(onlyUninst ? "#0F766E" : "#1E293B"),
                Color.parseColor(onlyUninst ? "#2DD4BF" : "#475569"),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        LocalSpaceServer.setFilterOnlyUninstalled(!onlyUninst);
                        dismissModal();
                        triggerReloadResetPage();
                    }
                });
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 36));
        lp1.bottomMargin = dp(act, 8);
        b1.setLayoutParams(lp1);
        box.addView(b1);

        Button b2 = makeChip(act, (onlyPv ? "✓ " : "○ ") + "仅显示包含 PV/BGA 视频 (SAOP)",
                Color.parseColor(onlyPv ? "#0F766E" : "#1E293B"),
                Color.parseColor(onlyPv ? "#2DD4BF" : "#475569"),
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        LocalSpaceServer.setFilterOnlyWithPv(!onlyPv);
                        dismissModal();
                        triggerReloadResetPage();
                    }
                });
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 36));
        lp2.bottomMargin = dp(act, 8);
        b2.setLayoutParams(lp2);
        box.addView(b2);

        // Cabinet row (ALL / DX / STD)
        LinearLayout cabRow = new LinearLayout(act);
        cabRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = dp(act, 10);
        cabRow.setLayoutParams(clp);
        String[] cKeys = {"all", "dx", "std"};
        String[] cLabels = {"全部谱型", "仅 DX 谱", "仅 STD 标准谱"};
        for (int i = 0; i < cKeys.length; i++) {
            final String ck = cKeys[i];
            boolean sel = ck.equals(cab);
            Button cb = makeChip(act, cLabels[i],
                    Color.parseColor(sel ? "#2563EB" : "#1E293B"),
                    Color.parseColor(sel ? "#60A5FA" : "#475569"),
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            LocalSpaceServer.setFilterCabinet(ck);
                            dismissModal();
                            triggerReloadResetPage();
                        }
                    });
            LinearLayout.LayoutParams cblp = new LinearLayout.LayoutParams(0, dp(act, 34), 1.0f);
            cblp.leftMargin = dp(act, 3);
            cblp.rightMargin = dp(act, 3);
            cb.setLayoutParams(cblp);
            cabRow.addView(cb);
        }
        box.addView(cabRow);

        Button resetBtn = makeChip(act, "↺ 重置全部筛选条件", Color.parseColor("#991B1B"), 0,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        LocalSpaceServer.resetAllFilters();
                        dismissModal();
                        triggerReloadResetPage();
                    }
                });
        resetBtn.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 36)));
        box.addView(resetBtn);

        showModalCard(act, "⚙ 高级筛选条件", box);
    }

    private static void openPageJumpModal(final Activity act) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);

        // Quick jump buttons row
        LinearLayout quick = new LinearLayout(act);
        quick.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qlp.bottomMargin = dp(act, 10);
        quick.setLayoutParams(qlp);

        int[] targets = {1, Math.max(1, sCurPage1 - 5), Math.min(sTotalPages, sCurPage1 + 5), Math.min(sTotalPages, sCurPage1 + 10), sTotalPages};
        String[] qLabels = {"第 1 页", "-5 页", "+5 页", "+10 页", "末页(" + sTotalPages + ")"};
        for (int i = 0; i < targets.length; i++) {
            final int tgt = targets[i];
            Button b = makeChip(act, qLabels[i], Color.parseColor("#1E293B"), Color.parseColor("#475569"),
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            dismissModal();
                            jumpToPage1Based(tgt);
                        }
                    });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(act, 34), 1.0f);
            lp.leftMargin = dp(act, 3);
            lp.rightMargin = dp(act, 3);
            b.setLayoutParams(lp);
            quick.addView(b);
        }
        box.addView(quick);

        // Exact page number input row
        LinearLayout inpRow = new LinearLayout(act);
        inpRow.setOrientation(LinearLayout.HORIZONTAL);
        inpRow.setGravity(Gravity.CENTER_VERTICAL);

        final EditText et = new EditText(act);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setHint("输入页码 (1 ~ " + sTotalPages + ")");
        et.setText(String.valueOf(sCurPage1));
        et.setSelection(et.getText().length());
        et.setTextColor(Color.WHITE);
        et.setHintTextColor(Color.parseColor("#64748B"));
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        et.setPadding(dp(act, 12), dp(act, 6), dp(act, 12), dp(act, 6));
        et.setBackground(pill(act, Color.parseColor("#0B1120"), Color.parseColor("#3B82F6"), 8));
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(0, dp(act, 40), 1.0f);
        elp.rightMargin = dp(act, 8);
        et.setLayoutParams(elp);
        inpRow.addView(et);

        Button goBtn = makeChip(act, "立即跳转", Color.parseColor("#2563EB"), 0, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int p = sCurPage1;
                try {
                    p = Integer.parseInt(et.getText().toString().trim());
                } catch (NumberFormatException ignored) {
                }
                dismissModal();
                jumpToPage1Based(p);
            }
        });
        goBtn.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(act, 40)));
        inpRow.addView(goBtn);

        box.addView(inpRow);
        showModalCard(act, "📄 快速跳页（当前第 " + sCurPage1 + " / " + sTotalPages + " 页）", box);
    }
}
