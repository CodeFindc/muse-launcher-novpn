package com.seekstars.muselauncher;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 代理订阅管理与节点匹配选择弹窗（供 MainActivity 全局设置与 AccountConfigActivity 共用）。
 */
public final class ProxySubscriptionDialogs {

    public interface NodePickCallback {
        void onNodePicked(ProxyNode node);
    }

    private ProxySubscriptionDialogs() {
    }

    /** 弹出订阅管理对话框：新增订阅（URL 或文本）、单条/全部刷新、删除、查看节点数。 */
    public static void showManageDialog(Activity activity,
                                        ProxySubscriptionStore subStore,
                                        AccountsStore accountsStore,
                                        String currentProxy,
                                        Runnable onChanged) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        subStore.reload();

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(activity, 16);
        root.setPadding(pad, dp(activity, 12), pad, dp(activity, 8));

        // 顶部操作栏：添加订阅 + 全部刷新
        LinearLayout topBar = new LinearLayout(activity);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);

        TextView btnAdd = makePillButton(activity, activity.getString(R.string.sub_btn_add), true);
        TextView btnRefreshAll = makePillButton(activity, activity.getString(R.string.sub_btn_refresh_all), false);
        TextView btnCrashLog = makePillButton(activity, "日志", false);
        LinearLayout.LayoutParams lpRefresh = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpRefresh.leftMargin = dp(activity, 8);
        btnRefreshAll.setLayoutParams(lpRefresh);
        LinearLayout.LayoutParams lpLog = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpLog.leftMargin = dp(activity, 8);
        btnCrashLog.setLayoutParams(lpLog);
        btnCrashLog.setOnClickListener(v -> {
            String report = CrashLogHelper.readCombinedReport(activity);
            if (report.isEmpty()) {
                Toast.makeText(activity, "暂无崩溃或内核错误日志", Toast.LENGTH_SHORT).show();
                return;
            }
            new AlertDialog.Builder(activity)
                    .setTitle("内核 / 崩溃诊断日志")
                    .setMessage(report)
                    .setPositiveButton("复制", (d, w) -> {
                        android.content.ClipboardManager cm =
                                (android.content.ClipboardManager) activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("muse-crash-log", report));
                            Toast.makeText(activity, "已复制到剪贴板", Toast.LENGTH_SHORT).show();
                        }
                    })
                    .setNeutralButton("清空", (d, w) -> CrashLogHelper.clear(activity))
                    .setNegativeButton(R.string.gs_done, null)
                    .show();
        });
        topBar.addView(btnAdd);
        topBar.addView(btnRefreshAll);
        topBar.addView(btnCrashLog);
        root.addView(topBar);

        // 内核状态提示
        TextView kernelHint = new TextView(activity);
        kernelHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        kernelHint.setPadding(0, dp(activity, 8), 0, dp(activity, 6));
        boolean kernelReady = SingBoxBridge.isKernelAvailable();
        kernelHint.setText(kernelReady
                ? activity.getString(R.string.sub_kernel_ready)
                : activity.getString(R.string.sub_kernel_missing));
        kernelHint.setTextColor(ContextCompat.getColor(activity,
                kernelReady ? R.color.green : R.color.text_muted));
        root.addView(kernelHint);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout listContainer = new LinearLayout(activity);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listContainer);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 320));
        root.addView(scroll, scrollLp);

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(R.string.sub_manage_title)
                .setView(root)
                .setNegativeButton(R.string.gs_done, null)
                .create();

        Runnable[] renderHolder = new Runnable[1];
        renderHolder[0] = () -> {
            listContainer.removeAllViews();
            List<ProxySubscription> subs = subStore.allSubscriptions();
            if (subs.isEmpty()) {
                TextView empty = new TextView(activity);
                empty.setText(R.string.sub_empty_hint);
                empty.setTextColor(ContextCompat.getColor(activity, R.color.text_muted));
                empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                empty.setPadding(0, dp(activity, 24), 0, dp(activity, 24));
                empty.setGravity(Gravity.CENTER);
                listContainer.addView(empty);
                btnRefreshAll.setEnabled(false);
                return;
            }
            btnRefreshAll.setEnabled(true);
            SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm", Locale.US);
            for (ProxySubscription sub : subs) {
                LinearLayout card = new LinearLayout(activity);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setBackground(ContextCompat.getDrawable(activity, R.drawable.bg_card));
                int cPad = dp(activity, 10);
                card.setPadding(cPad, cPad, cPad, cPad);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                clp.bottomMargin = dp(activity, 8);
                card.setLayoutParams(clp);

                LinearLayout row1 = new LinearLayout(activity);
                row1.setOrientation(LinearLayout.HORIZONTAL);
                row1.setGravity(Gravity.CENTER_VERTICAL);

                TextView title = new TextView(activity);
                title.setText(sub.name.isEmpty() ? sub.id : sub.name);
                title.setTextColor(ContextCompat.getColor(activity, R.color.text_primary));
                title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                title.setTypeface(null, Typeface.BOLD);
                title.setLayoutParams(new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                row1.addView(title);

                if (sub.isRemote()) {
                    TextView btnUpd = makePillButton(activity, activity.getString(R.string.sub_btn_refresh), false);
                    btnUpd.setOnClickListener(v -> refreshSingleSubscription(
                            activity, subStore, accountsStore, sub, currentProxy, () -> {
                                renderHolder[0].run();
                                if (onChanged != null) onChanged.run();
                            }));
                    row1.addView(btnUpd);
                }

                TextView btnDel = makePillButton(activity, activity.getString(R.string.sub_btn_delete), false);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                dlp.leftMargin = dp(activity, 6);
                btnDel.setLayoutParams(dlp);
                btnDel.setOnClickListener(v -> new AlertDialog.Builder(activity)
                        .setTitle(R.string.sub_delete_title)
                        .setMessage(activity.getString(R.string.sub_delete_confirm_fmt, sub.name))
                        .setNegativeButton(R.string.btn_cancel, null)
                        .setPositiveButton(R.string.sub_btn_delete, (d, w) -> {
                            subStore.removeSubscription(sub.id);
                            renderHolder[0].run();
                            if (onChanged != null) onChanged.run();
                        })
                        .show());
                row1.addView(btnDel);
                card.addView(row1);

                String meta = activity.getString(R.string.sub_item_meta_fmt,
                        sub.nodeCount,
                        sub.format.isEmpty() ? "-" : sub.format,
                        sub.updatedAtMs > 0 ? fmt.format(new Date(sub.updatedAtMs)) : "-");
                if (!sub.trafficInfo.isEmpty()) {
                    meta += " · " + sub.trafficInfo;
                }
                TextView subLine = new TextView(activity);
                subLine.setText(meta);
                subLine.setTextColor(ContextCompat.getColor(activity, R.color.text_muted));
                subLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                subLine.setPadding(0, dp(activity, 4), 0, 0);
                card.addView(subLine);

                listContainer.addView(card);
            }
        };

        btnAdd.setOnClickListener(v -> showAddSubscriptionDialog(
                activity, subStore, accountsStore, currentProxy, () -> {
                    renderHolder[0].run();
                    if (onChanged != null) onChanged.run();
                }));

        btnRefreshAll.setOnClickListener(v -> {
            List<ProxySubscription> all = subStore.allSubscriptions();
            btnRefreshAll.setEnabled(false);
            Toast.makeText(activity, R.string.sub_refreshing, Toast.LENGTH_SHORT).show();
            new Thread(() -> {
                int okSubs = 0;
                int totalNodes = 0;
                int syncedAccounts = 0;
                String lastErr = null;
                for (ProxySubscription s : all) {
                    if (!s.isRemote()) continue;
                    try {
                        SubscriptionFetcher.FetchResult res = SubscriptionFetcher.fetch(s.url, currentProxy);
                        SubscriptionParser.ParseResult parsed = SubscriptionParser.parse(res.body, s.id);
                        if (!parsed.nodes.isEmpty()) {
                            ProxySubscription updated = new ProxySubscription(
                                    s.id, s.name, s.url, System.currentTimeMillis(),
                                    parsed.nodes.size(), parsed.format, res.trafficInfo);
                            subStore.upsertSubscription(updated, parsed.nodes);
                            syncedAccounts += subStore.syncBoundAccounts(accountsStore, s.id);
                            okSubs++;
                            totalNodes += parsed.nodes.size();
                        }
                    } catch (Exception e) {
                        lastErr = e.getMessage();
                    }
                }
                final int fOk = okSubs;
                final int fNodes = totalNodes;
                final int fSynced = syncedAccounts;
                final String fErr = lastErr;
                activity.runOnUiThread(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    btnRefreshAll.setEnabled(true);
                    renderHolder[0].run();
                    if (onChanged != null) onChanged.run();
                    if (fOk > 0) {
                        String msg = activity.getString(R.string.sub_refresh_all_ok_fmt, fOk, fNodes);
                        if (fSynced > 0) {
                            msg += activity.getString(R.string.sub_synced_accounts_suffix_fmt, fSynced);
                        }
                        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(activity,
                                activity.getString(R.string.sub_fetch_failed_fmt, fErr != null ? fErr : "no nodes"),
                                Toast.LENGTH_LONG).show();
                    }
                });
            }, "sub-refresh-all").start();
        });

        renderHolder[0].run();
        dialog.show();
    }

    private static void showAddSubscriptionDialog(Activity activity,
                                                  ProxySubscriptionStore subStore,
                                                  AccountsStore accountsStore,
                                                  String currentProxy,
                                                  Runnable onSaved) {
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(activity, 16);
        form.setPadding(pad, dp(activity, 12), pad, dp(activity, 4));

        EditText nameInput = makeEditText(activity, activity.getString(R.string.sub_add_name_hint), false);
        EditText urlInput = makeEditText(activity, activity.getString(R.string.sub_add_url_hint), false);
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);

        TextView orHint = new TextView(activity);
        orHint.setText(R.string.sub_add_or_paste_hint);
        orHint.setTextColor(ContextCompat.getColor(activity, R.color.text_muted));
        orHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        orHint.setPadding(0, dp(activity, 8), 0, dp(activity, 4));

        EditText contentInput = makeEditText(activity, activity.getString(R.string.sub_add_content_hint), true);
        contentInput.setMinLines(4);
        contentInput.setMaxLines(7);

        LinearLayout.LayoutParams gapLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gapLp.topMargin = dp(activity, 8);

        form.addView(nameInput);
        form.addView(urlInput, gapLp);
        form.addView(orHint);
        form.addView(contentInput);

        AlertDialog addDialog = new AlertDialog.Builder(activity)
                .setTitle(R.string.sub_add_title)
                .setView(form)
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.sub_btn_import, null)
                .create();

        addDialog.setOnShowListener(di -> addDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String rawName = nameInput.getText().toString().trim();
            String url = urlInput.getText().toString().trim();
            String pasted = contentInput.getText().toString().trim();
            if (url.isEmpty() && pasted.isEmpty()) {
                Toast.makeText(activity, R.string.sub_add_empty_err, Toast.LENGTH_SHORT).show();
                return;
            }
            String subId = ProxySubscriptionStore.newSubscriptionId();
            String subName = rawName.isEmpty()
                    ? (url.isEmpty() ? activity.getString(R.string.sub_default_pasted_name) : deriveNameFromUrl(url))
                    : rawName;

            if (!pasted.isEmpty()) {
                SubscriptionParser.ParseResult parsed = SubscriptionParser.parse(pasted, subId);
                if (parsed.nodes.isEmpty()) {
                    Toast.makeText(activity, R.string.sub_parse_empty_err, Toast.LENGTH_LONG).show();
                    return;
                }
                ProxySubscription sub = new ProxySubscription(
                        subId, subName, "", System.currentTimeMillis(),
                        parsed.nodes.size(), parsed.format, "");
                subStore.upsertSubscription(sub, parsed.nodes);
                Toast.makeText(activity,
                        activity.getString(R.string.sub_import_ok_fmt, parsed.nodes.size(), parsed.format),
                        Toast.LENGTH_SHORT).show();
                addDialog.dismiss();
                if (onSaved != null) onSaved.run();
                return;
            }

            // 拉取远程订阅
            addDialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
            Toast.makeText(activity, R.string.sub_refreshing, Toast.LENGTH_SHORT).show();
            new Thread(() -> {
                try {
                    SubscriptionFetcher.FetchResult res = SubscriptionFetcher.fetch(url, currentProxy);
                    SubscriptionParser.ParseResult parsed = SubscriptionParser.parse(res.body, subId);
                    if (parsed.nodes.isEmpty()) {
                        throw new IllegalStateException(activity.getString(R.string.sub_parse_empty_err));
                    }
                    ProxySubscription sub = new ProxySubscription(
                            subId, subName, url, System.currentTimeMillis(),
                            parsed.nodes.size(), parsed.format, res.trafficInfo);
                    subStore.upsertSubscription(sub, parsed.nodes);
                    subStore.syncBoundAccounts(accountsStore, subId);
                    activity.runOnUiThread(() -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        Toast.makeText(activity,
                                activity.getString(R.string.sub_import_ok_fmt, parsed.nodes.size(), parsed.format),
                                Toast.LENGTH_SHORT).show();
                        addDialog.dismiss();
                        if (onSaved != null) onSaved.run();
                    });
                } catch (Exception e) {
                    final String err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    activity.runOnUiThread(() -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        addDialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
                        Toast.makeText(activity,
                                activity.getString(R.string.sub_fetch_failed_fmt, err),
                                Toast.LENGTH_LONG).show();
                    });
                }
            }, "sub-import-fetch").start();
        }));
        addDialog.show();
    }

    private static void refreshSingleSubscription(Activity activity,
                                                  ProxySubscriptionStore subStore,
                                                  AccountsStore accountsStore,
                                                  ProxySubscription sub,
                                                  String currentProxy,
                                                  Runnable onDone) {
        Toast.makeText(activity, R.string.sub_refreshing, Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                SubscriptionFetcher.FetchResult res = SubscriptionFetcher.fetch(sub.url, currentProxy);
                SubscriptionParser.ParseResult parsed = SubscriptionParser.parse(res.body, sub.id);
                if (parsed.nodes.isEmpty()) {
                    throw new IllegalStateException(activity.getString(R.string.sub_parse_empty_err));
                }
                ProxySubscription updated = new ProxySubscription(
                        sub.id, sub.name, sub.url, System.currentTimeMillis(),
                        parsed.nodes.size(), parsed.format, res.trafficInfo);
                subStore.upsertSubscription(updated, parsed.nodes);
                int synced = subStore.syncBoundAccounts(accountsStore, sub.id);
                activity.runOnUiThread(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    String msg = activity.getString(R.string.sub_import_ok_fmt, parsed.nodes.size(), parsed.format);
                    if (synced > 0) {
                        msg += activity.getString(R.string.sub_synced_accounts_suffix_fmt, synced);
                    }
                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
                    if (onDone != null) onDone.run();
                });
            } catch (Exception e) {
                final String err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                activity.runOnUiThread(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    Toast.makeText(activity,
                            activity.getString(R.string.sub_fetch_failed_fmt, err),
                            Toast.LENGTH_LONG).show();
                });
            }
        }, "sub-refresh-one").start();
    }

    /** 弹出节点匹配选择器：支持多关键词实时搜索 + 按订阅分组筛选 + 点选回调。 */
    public static void showNodePickerDialog(Activity activity,
                                            ProxySubscriptionStore subStore,
                                            AccountsStore accountsStore,
                                            String currentProxy,
                                            NodePickCallback callback) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        subStore.reload();

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(activity, 14);
        root.setPadding(pad, dp(activity, 10), pad, dp(activity, 6));

        // 搜索框
        EditText searchInput = makeEditText(activity, activity.getString(R.string.sub_picker_search_hint), false);
        root.addView(searchInput);

        // 订阅筛选标签栏
        HorizontalScrollView chipScroll = new HorizontalScrollView(activity);
        chipScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chipRow = new LinearLayout(activity);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        chipRow.setPadding(0, dp(activity, 8), 0, dp(activity, 6));
        chipScroll.addView(chipRow);
        root.addView(chipScroll);

        // 匹配计数
        TextView countLabel = new TextView(activity);
        countLabel.setTextColor(ContextCompat.getColor(activity, R.color.text_muted));
        countLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        countLabel.setPadding(0, 0, 0, dp(activity, 6));
        root.addView(countLabel);

        // 节点列表（ListView 视图复用，支持上千节点零卡顿）
        TextView emptyView = new TextView(activity);
        emptyView.setTextColor(ContextCompat.getColor(activity, R.color.text_muted));
        emptyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        emptyView.setPadding(0, dp(activity, 24), 0, dp(activity, 24));
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setVisibility(View.GONE);
        root.addView(emptyView);

        final List<ProxyNode> displayedNodes = new ArrayList<>();
        final Map<String, String> subNameMap = new HashMap<>();

        BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return displayedNodes.size(); }
            @Override public ProxyNode getItem(int position) { return displayedNodes.get(position); }
            @Override public long getItemId(int position) { return position; }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                LinearLayout item;
                TextView badge;
                TextView nameTv;
                TextView epTv;
                if (convertView instanceof LinearLayout && convertView.getTag() instanceof TextView[]) {
                    item = (LinearLayout) convertView;
                    TextView[] views = (TextView[]) convertView.getTag();
                    badge = views[0];
                    nameTv = views[1];
                    epTv = views[2];
                } else {
                    item = new LinearLayout(activity);
                    item.setOrientation(LinearLayout.HORIZONTAL);
                    item.setGravity(Gravity.CENTER_VERTICAL);
                    item.setBackground(ContextCompat.getDrawable(activity, R.drawable.bg_card));
                    int ip = dp(activity, 10);
                    item.setPadding(ip, dp(activity, 8), ip, dp(activity, 8));

                    badge = new TextView(activity);
                    badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                    badge.setTypeface(null, Typeface.BOLD);
                    badge.setTextColor(ContextCompat.getColor(activity, R.color.blue));
                    badge.setBackground(ContextCompat.getDrawable(activity, R.drawable.bg_editbtn));
                    badge.setPadding(dp(activity, 6), dp(activity, 3), dp(activity, 6), dp(activity, 3));
                    item.addView(badge);

                    LinearLayout textCol = new LinearLayout(activity);
                    textCol.setOrientation(LinearLayout.VERTICAL);
                    LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    tlp.leftMargin = dp(activity, 8);
                    textCol.setLayoutParams(tlp);

                    nameTv = new TextView(activity);
                    nameTv.setTextColor(ContextCompat.getColor(activity, R.color.text_primary));
                    nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                    nameTv.setTypeface(null, Typeface.BOLD);
                    nameTv.setMaxLines(1);
                    nameTv.setEllipsize(TextUtils.TruncateAt.END);
                    textCol.addView(nameTv);

                    epTv = new TextView(activity);
                    epTv.setTextColor(ContextCompat.getColor(activity, R.color.text_muted));
                    epTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
                    epTv.setMaxLines(1);
                    epTv.setEllipsize(TextUtils.TruncateAt.END);
                    textCol.addView(epTv);

                    item.addView(textCol);
                    item.setTag(new TextView[]{badge, nameTv, epTv});
                }

                ProxyNode node = displayedNodes.get(position);
                badge.setText(node.protocolDisplayLabel());
                nameTv.setText(node.displayName());
                String subName = subNameMap.get(node.subscriptionId);
                String ep = node.endpointSummary();
                String subText = subName != null && !subName.isEmpty()
                        ? (ep.isEmpty() ? subName : ep + " · " + subName)
                        : ep;
                if (subText.isEmpty()) {
                    epTv.setVisibility(View.GONE);
                } else {
                    epTv.setText(subText);
                    epTv.setVisibility(View.VISIBLE);
                }
                return item;
            }
        };

        ListView listView = new ListView(activity);
        listView.setAdapter(adapter);
        listView.setDivider(new ColorDrawable(0x00000000));
        listView.setDividerHeight(dp(activity, 6));
        listView.setSelector(android.R.color.transparent);
        root.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 320)));

        final String[] activeSubId = {""};
        final Handler debounceHandler = new Handler(Looper.getMainLooper());

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(R.string.sub_picker_title)
                .setView(root)
                .setNeutralButton(R.string.sub_manage_title, null)
                .setNegativeButton(R.string.btn_cancel, null)
                .create();

        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= displayedNodes.size()) return;
            ProxyNode picked = displayedNodes.get(position);
            dialog.dismiss();
            if (callback != null) callback.onNodePicked(picked);
        });

        Runnable refreshListOnly = () -> {
            String query = searchInput.getText().toString();
            List<ProxyNode> matched = subStore.searchNodes(query, activeSubId[0]);
            countLabel.setText(activity.getString(R.string.sub_picker_count_fmt,
                    matched.size(), subStore.totalNodeCount()));
            displayedNodes.clear();
            displayedNodes.addAll(matched);
            adapter.notifyDataSetChanged();
            if (matched.isEmpty()) {
                emptyView.setText(subStore.totalNodeCount() == 0
                        ? R.string.sub_picker_empty_no_subs
                        : R.string.sub_picker_empty_no_match);
                emptyView.setVisibility(View.VISIBLE);
                listView.setVisibility(View.GONE);
            } else {
                emptyView.setVisibility(View.GONE);
                listView.setVisibility(View.VISIBLE);
            }
        };

        Runnable[] refreshAll = new Runnable[1];
        refreshAll[0] = () -> {
            List<ProxySubscription> subs = subStore.allSubscriptions();
            subNameMap.clear();
            for (ProxySubscription s : subs) subNameMap.put(s.id, s.name);

            chipRow.removeAllViews();
            TextView allChip = makePillButton(activity, activity.getString(R.string.sub_filter_all),
                    activeSubId[0].isEmpty());
            allChip.setOnClickListener(v -> {
                activeSubId[0] = "";
                refreshAll[0].run();
            });
            chipRow.addView(allChip);
            for (ProxySubscription s : subs) {
                TextView c = makePillButton(activity, s.name + " (" + s.nodeCount + ")",
                        s.id.equals(activeSubId[0]));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.leftMargin = dp(activity, 6);
                c.setLayoutParams(lp);
                c.setOnClickListener(v -> {
                    activeSubId[0] = s.id;
                    refreshAll[0].run();
                });
                chipRow.addView(c);
            }
            refreshListOnly.run();
        };

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                debounceHandler.removeCallbacks(refreshListOnly);
                debounceHandler.postDelayed(refreshListOnly, 150L);
            }
        });

        dialog.setOnDismissListener(d -> debounceHandler.removeCallbacksAndMessages(null));
        dialog.setOnShowListener(di -> dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v ->
                showManageDialog(activity, subStore, accountsStore, currentProxy, () -> {
                    subStore.reload();
                    refreshAll[0].run();
                })));

        refreshAll[0].run();
        dialog.show();
    }

    private static String deriveNameFromUrl(String url) {
        try {
            java.net.URI u = java.net.URI.create(url);
            if (u.getHost() != null && !u.getHost().isEmpty()) return u.getHost();
        } catch (Exception ignored) {
        }
        return "Subscription";
    }

    private static EditText makeEditText(Activity a, String hint, boolean multiline) {
        EditText et = new EditText(a);
        et.setHint(hint);
        et.setBackground(ContextCompat.getDrawable(a, R.drawable.bg_input));
        et.setTextColor(ContextCompat.getColor(a, R.color.text_primary));
        et.setHintTextColor(ContextCompat.getColor(a, R.color.text_dim));
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        int p = dp(a, 10);
        et.setPadding(p, p, p, p);
        if (!multiline) {
            et.setSingleLine(true);
            et.setMaxLines(1);
        } else {
            et.setGravity(Gravity.TOP | Gravity.START);
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        }
        return et;
    }

    private static TextView makePillButton(Activity a, String text, boolean primary) {
        TextView tv = new TextView(a);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setBackground(ContextCompat.getDrawable(a,
                primary ? R.drawable.bg_blue_btn : R.drawable.bg_editbtn));
        tv.setTextColor(primary ? 0xFFFFFFFF : ContextCompat.getColor(a, R.color.btn_gray_text));
        tv.setPadding(dp(a, 11), dp(a, 6), dp(a, 11), dp(a, 6));
        return tv;
    }

    private static int dp(Activity a, int v) {
        return Math.round(v * a.getResources().getDisplayMetrics().density);
    }
}
