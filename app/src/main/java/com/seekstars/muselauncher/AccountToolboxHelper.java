package com.seekstars.muselauncher;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 全账号共用工具箱（视觉与主应用日夜主题完全统一）：
 * 1. 内置浏览器 / 抓包 / 脚本库（懒加载独立 Profile + 指纹隔离 + 代理校验 + cURL 导出 + 共享脚本库）
 * 2. 加密记事本（全账号共用多篇笔记，AndroidKeyStore ProxyCrypto 硬件级 AES-GCM 加密）
 * 3. 提示词库（全账号共用，支持分类筛选、搜索、新建/编辑/删除、React 原生 setter 一键插入）
 * 4. 跨账号交接包（可视化提取、预览编辑、自定义续聊指令、选择目标账号并切换注入）
 */
public final class AccountToolboxHelper {

    public interface HostBridge {
        WebView getWebView(long accountId);
        List<Account> getAllAccounts();
        void switchToAccount(long accountId);
        /** 配置隔离 WebView；当系统不支持 DOCUMENT_START_SCRIPT 时返回兜底指纹注入脚本，否则返回空串。 */
        String configureIsolatedWebView(WebView webView, Account account);
        void ensureAccountProxy(Account account, ProxyHelper.ApplyCallback callback);
        default void openLocalFilesNode(Account account) {}
    }

    private static final String PREF_TOOLBOX = "account_toolbox_prefs";
    private static final String KEY_SHARED_NOTES_ENC = "ks_shared_notes_v3";
    private static final String KEY_LEGACY_NOTES_PREFIX = "ks_notes_v2_";
    private static final String KEY_SHARED_PROMPTS = "shared_prompts_v2";
    private static final String KEY_SHARED_SCRIPTS = "shared_scripts_v1";
    private static final String KEY_LAST_TAB = "last_active_tab_v1";

    private static final String[] PROMPT_CATEGORIES = {"全部", "总结", "代码", "翻译", "写作", "通用"};

    /** 闲置 30 秒自动回收加密工作线程，避免后台常驻 */
    private static final ExecutorService CRYPTO_EXECUTOR = new ThreadPoolExecutor(
            0, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    private static volatile Handler mainHandlerInstance;
    private static final ProxyCrypto PROXY_CRYPTO = new ProxyCrypto();

    private static Handler mainHandler() {
        Handler h = mainHandlerInstance;
        if (h == null) {
            h = new Handler(Looper.getMainLooper());
            mainHandlerInstance = h;
        }
        return h;
    }

    private AccountToolboxHelper() {}

    // ---------------- 数据模型 ---------------- //

    private static final class NoteItem {
        String id;
        String title;
        String content;
        long updatedAt;

        NoteItem(String id, String title, String content, long updatedAt) {
            this.id = id;
            this.title = title;
            this.content = content;
            this.updatedAt = updatedAt;
        }
    }

    private static final class PromptItem {
        String id;
        String title;
        String category;
        String content;

        PromptItem(String id, String title, String category, String content) {
            this.id = id;
            this.title = title;
            this.category = category;
            this.content = content;
        }
    }

    private static final class ScriptItem {
        String id;
        String name;
        String code;

        ScriptItem(String id, String name, String code) {
            this.id = id;
            this.name = name;
            this.code = code;
        }
    }

    private static final class CaptureItem {
        final String method;
        final String url;
        final Map<String, String> headers;
        final String time;

        CaptureItem(String method, String url, Map<String, String> headers, String time) {
            this.method = method;
            this.url = url;
            this.headers = headers;
            this.time = time;
        }
    }

    private static boolean isAlive(Context ctx) {
        if (ctx instanceof Activity) {
            Activity act = (Activity) ctx;
            return !act.isFinishing() && !act.isDestroyed();
        }
        return ctx != null;
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    public static void showToolboxMenu(Context ctx, Account account, HostBridge bridge) {
        showToolboxMenu(ctx, ctx, account, bridge);
    }

    public static void showToolboxMenu(Context activityCtx, Context themedCtx, Account account, HostBridge bridge) {
        if (!isAlive(activityCtx) || account == null) return;
        Context tc = themedCtx != null ? themedCtx : activityCtx;

        View root = LayoutInflater.from(tc).inflate(R.layout.dialog_account_toolbox, null);
        Dialog dialog = new Dialog(activityCtx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(root);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(true);

        // 标题与顶栏
        TextView tvSub = root.findViewById(R.id.tbAccountSubtitle);
        tvSub.setText("当前触发账号：" + account.name + "（数据区全账号共享）");
        root.findViewById(R.id.tbBtnClose).setOnClickListener(v -> dialog.dismiss());
        View btnLocalNode = root.findViewById(R.id.tbBtnLocalFilesNode);
        if (btnLocalNode != null) {
            btnLocalNode.setOnClickListener(v -> {
                dialog.dismiss();
                if (bridge != null) bridge.openLocalFilesNode(account);
            });
        }
        root.findViewById(R.id.tbBtnFiles).setOnClickListener(v -> {
            dialog.dismiss();
            Intent intent = new Intent(activityCtx, FileManagerActivity.class);
            intent.putExtra(FileManagerActivity.EXTRA_ACCOUNT_ID, account.id);
            activityCtx.startActivity(intent);
        });

        // Tab & Pane
        TextView tabBrowser = root.findViewById(R.id.tbTabBrowser);
        TextView tabNotes = root.findViewById(R.id.tbTabNotes);
        TextView tabPrompts = root.findViewById(R.id.tbTabPrompts);
        TextView tabHandoff = root.findViewById(R.id.tbTabHandoff);
        View paneBrowser = root.findViewById(R.id.tbPaneBrowser);
        View paneNotes = root.findViewById(R.id.tbPaneNotes);
        View panePrompts = root.findViewById(R.id.tbPanePrompts);
        View paneHandoff = root.findViewById(R.id.tbPaneHandoff);

        TextView[] tabs = {tabBrowser, tabNotes, tabPrompts, tabHandoff};
        View[] panes = {paneBrowser, paneNotes, panePrompts, paneHandoff};

        // 浏览器状态（懒加载，仅在点击前往时切换代理并创建，不打扰纯记事本/提示词使用）
        final WebView[] miniWebHolder = {null};
        final List<CaptureItem> captureLogs = new ArrayList<>();
        final boolean[] captureEnabled = {true};
        final boolean[] handoffAutoLoaded = {false};
        final boolean[] dialogDismissed = {false};

        // 初始化各子面板
        setupBrowserPane(activityCtx, tc, root, account, bridge, miniWebHolder, captureLogs, captureEnabled, dialogDismissed);
        setupNotesPane(activityCtx, tc, root, account, bridge, dialog);
        setupPromptsPane(activityCtx, tc, root, account, bridge, dialog);
        Runnable triggerInitialHandoff = setupHandoffPane(activityCtx, tc, root, account, bridge, dialog);

        SharedPreferences tbPrefs = activityCtx.getSharedPreferences(PREF_TOOLBOX, Context.MODE_PRIVATE);
        int colorMuted = ContextCompat.getColor(tc, R.color.text_muted);
        int savedTab = tbPrefs.getInt(KEY_LAST_TAB, 1);
        if (savedTab < 0 || savedTab >= tabs.length) savedTab = 1;
        final int[] activeIdx = {savedTab};

        java.util.function.IntConsumer selectTab = idx -> {
            activeIdx[0] = idx;
            tbPrefs.edit().putInt(KEY_LAST_TAB, idx).apply();
            for (int i = 0; i < tabs.length; i++) {
                boolean selected = (i == idx);
                panes[i].setVisibility(selected ? View.VISIBLE : View.GONE);
                tabs[i].setBackground(selected
                        ? ContextCompat.getDrawable(tc, R.drawable.bg_pill_btn_primary) : null);
                tabs[i].setTextColor(selected ? Color.WHITE : colorMuted);
            }
            if (idx == 3 && !handoffAutoLoaded[0]) {
                handoffAutoLoaded[0] = true;
                triggerInitialHandoff.run();
            }
        };
        tabBrowser.setOnClickListener(v -> selectTab.accept(0));
        tabNotes.setOnClickListener(v -> selectTab.accept(1));
        tabPrompts.setOnClickListener(v -> selectTab.accept(2));
        tabHandoff.setOnClickListener(v -> selectTab.accept(3));
        selectTab.accept(savedTab);

        dialog.setOnDismissListener(d -> {
            dialogDismissed[0] = true;
            WebView wv = miniWebHolder[0];
            if (wv != null) {
                miniWebHolder[0] = null;
                try {
                    wv.stopLoading();
                    wv.setWebChromeClient(null);
                    wv.setWebViewClient(new WebViewClient());
                    wv.loadUrl("about:blank");
                    if (wv.getParent() instanceof ViewGroup) {
                        ((ViewGroup) wv.getParent()).removeView(wv);
                    }
                    wv.removeAllViews();
                    wv.destroy();
                } catch (Throwable ignored) {
                }
            }
        });

        dialog.show();
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            win.setGravity(Gravity.BOTTOM);
            int screenH = activityCtx.getResources().getDisplayMetrics().heightPixels;
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, Math.round(screenH * 0.86f));
            win.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
    }

    // ----------------------------------------------------------------------- //
    // 1. 内置浏览器 / 抓包 / 共享脚本库
    // ----------------------------------------------------------------------- //
    private static void setupBrowserPane(Context activityCtx, Context tc, View root, Account account,
                                         HostBridge bridge, WebView[] miniWebHolder,
                                         List<CaptureItem> captureLogs, boolean[] captureEnabled,
                                         boolean[] dialogDismissed) {
        EditText etUrl = root.findViewById(R.id.tbEtUrl);
        TextView btnGo = root.findViewById(R.id.tbBtnGo);
        TextView btnBack = root.findViewById(R.id.tbBtnBack);
        TextView btnForward = root.findViewById(R.id.tbBtnForward);
        TextView btnReload = root.findViewById(R.id.tbBtnReload);
        TextView btnSniff = root.findViewById(R.id.tbBtnSniff);
        TextView btnScripts = root.findViewById(R.id.tbBtnScripts);
        ProgressBar webProgress = root.findViewById(R.id.tbWebProgress);
        FrameLayout webContainer = root.findViewById(R.id.tbWebContainer);

        TextView placeholder = new TextView(tc);
        placeholder.setText("输入网址并点击「前往」启动隔离内置浏览器\n（自动复用账号 Profile、指纹与代理规则）");
        placeholder.setTextColor(ContextCompat.getColor(tc, R.color.text_dim));
        placeholder.setTextSize(12.5f);
        placeholder.setGravity(Gravity.CENTER);
        placeholder.setPadding(dp(tc, 16), dp(tc, 16), dp(tc, 16), dp(tc, 16));
        webContainer.addView(placeholder, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 仅在 synchronized(captureLogs) 锁内访问，避免 WebView 多线程并发调用 SimpleDateFormat 崩坏
        final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);
        final AtomicBoolean sniffUiPending = new AtomicBoolean(false);

        Runnable ensureMiniWeb = () -> {
            if (miniWebHolder[0] != null) return;
            WebView wv = new WebView(activityCtx);
            WebSettings ws = wv.getSettings();
            ws.setJavaScriptEnabled(true);
            ws.setDomStorageEnabled(true);
            ws.setAllowFileAccess(false);
            ws.setAllowContentAccess(false);
            String fpFallback = bridge.configureIsolatedWebView(wv, account);
            final String fallbackFpScript = fpFallback == null ? "" : fpFallback;
            wv.setWebChromeClient(new WebChromeClient() {
                @Override
                public void onProgressChanged(WebView view, int newProgress) {
                    if (!isAlive(activityCtx) || dialogDismissed[0]) return;
                    webProgress.setVisibility(newProgress < 100 ? View.VISIBLE : View.GONE);
                    webProgress.setProgress(newProgress);
                }
            });
            wv.setWebViewClient(new WebViewClient() {
                @Override
                public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    Uri u = request != null ? request.getUrl() : null;
                    if (u == null) return true;
                    String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
                    if ("http".equals(scheme) || "https".equals(scheme)) {
                        return false;
                    }
                    if ("about".equals(scheme) && "about:blank".equalsIgnoreCase(u.toString())) {
                        return false;
                    }
                    // 拦截 file://、content://、intent://、javascript: 等非 http(s) 跳转
                    return true;
                }

                @Override
                public void onPageStarted(WebView view, String url, Bitmap favicon) {
                    super.onPageStarted(view, url, favicon);
                    if (!fallbackFpScript.isEmpty() && url != null
                            && (url.startsWith("http://") || url.startsWith("https://"))) {
                        try {
                            view.evaluateJavascript(fallbackFpScript, null);
                        } catch (Throwable ignored) {
                        }
                    }
                }

                @Override
                public void onPageFinished(WebView view, String url) {
                    if (isAlive(activityCtx) && !dialogDismissed[0]
                            && url != null && !url.equals("about:blank")) {
                        etUrl.setText(url);
                    }
                }

                @Override
                public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                    if (captureEnabled[0] && !dialogDismissed[0]
                            && request != null && request.getUrl() != null) {
                        Map<String, String> hdrs = request.getRequestHeaders() != null
                                ? new HashMap<>(request.getRequestHeaders()) : new HashMap<>();
                        String method = request.getMethod() == null ? "GET" : request.getMethod();
                        String urlStr = request.getUrl().toString();
                        synchronized (captureLogs) {
                            String ts = timeFmt.format(new Date());
                            CaptureItem item = new CaptureItem(method, urlStr, hdrs, ts);
                            if (captureLogs.size() >= 300) captureLogs.remove(0);
                            captureLogs.add(item);
                        }
                        if (sniffUiPending.compareAndSet(false, true)) {
                            mainHandler().postDelayed(() -> {
                                sniffUiPending.set(false);
                                if (!isAlive(activityCtx) || dialogDismissed[0]) return;
                                int latest;
                                synchronized (captureLogs) {
                                    latest = captureLogs.size();
                                }
                                btnSniff.setText("抓包 (" + latest + ")");
                            }, 150L);
                        }
                    }
                    return super.shouldInterceptRequest(view, request);
                }
            });
            webContainer.removeAllViews();
            webContainer.addView(wv, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            miniWebHolder[0] = wv;
        };

        Runnable loadCurrentUrl = () -> {
            String raw = etUrl.getText().toString().trim();
            if (raw.isEmpty()) return;
            String lower = raw.toLowerCase(Locale.ROOT);
            final String targetUrl;
            if (lower.startsWith("http://") || lower.startsWith("https://")) {
                targetUrl = raw;
            } else if (raw.contains("://") || lower.startsWith("javascript:")
                    || lower.startsWith("file:") || lower.startsWith("content:")
                    || lower.startsWith("data:") || lower.startsWith("intent:")) {
                Toast.makeText(activityCtx, "内置浏览器仅支持 http(s) 网址", Toast.LENGTH_SHORT).show();
                return;
            } else {
                targetUrl = "https://" + raw;
            }
            // 严格防串 IP：复用 MainActivity.switchTo 的跨代理暂停纪律
            bridge.switchToAccount(account.id);
            ensureMiniWeb.run();
            bridge.ensureAccountProxy(account, (ok, err) -> {
                if (!isAlive(activityCtx) || dialogDismissed[0] || miniWebHolder[0] == null) return;
                if (!ok) {
                    Toast.makeText(activityCtx, "代理未就绪，已阻止加载: " + err, Toast.LENGTH_LONG).show();
                    return;
                }
                Map<String, String> headers = new HashMap<>();
                String acceptLang = FingerprintProfile.formatAcceptLanguage(account.fpLanguage);
                if (acceptLang != null && !acceptLang.isEmpty()) {
                    headers.put("Accept-Language", acceptLang);
                }
                miniWebHolder[0].loadUrl(targetUrl, headers);
            });
        };

        btnGo.setOnClickListener(v -> loadCurrentUrl.run());
        etUrl.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                loadCurrentUrl.run();
                return true;
            }
            return false;
        });
        btnBack.setOnClickListener(v -> {
            if (miniWebHolder[0] != null && miniWebHolder[0].canGoBack()) miniWebHolder[0].goBack();
        });
        btnForward.setOnClickListener(v -> {
            if (miniWebHolder[0] != null && miniWebHolder[0].canGoForward()) miniWebHolder[0].goForward();
        });
        btnReload.setOnClickListener(v -> {
            if (miniWebHolder[0] != null) miniWebHolder[0].reload();
        });

        btnSniff.setOnClickListener(v -> showSnifferDialog(activityCtx, tc, captureLogs, captureEnabled, btnSniff));
        btnScripts.setOnClickListener(v -> showScriptLibraryDialog(activityCtx, tc, account, bridge, miniWebHolder));
    }

    private static void showSnifferDialog(Context activityCtx, Context tc, List<CaptureItem> captureLogs,
                                          boolean[] captureEnabled, TextView btnSniff) {
        if (!isAlive(activityCtx)) return;
        LinearLayout root = buildThemedDialogRoot(tc, "抓包记录（点击条目可复制 cURL）");

        LinearLayout bar = new LinearLayout(tc);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        EditText etFilter = buildThemedInput(tc, "按关键字/域名过滤...", true);
        etFilter.setLayoutParams(new LinearLayout.LayoutParams(0, dp(tc, 38), 1f));
        TextView btnToggle = buildPillBtn(tc, captureEnabled[0] ? "拦截中" : "已暂停", captureEnabled[0]);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(tc, 36));
        tlp.leftMargin = dp(tc, 6);
        bar.addView(etFilter);
        bar.addView(btnToggle, tlp);
        root.addView(bar);

        ScrollView sv = new ScrollView(tc);
        LinearLayout listBox = new LinearLayout(tc);
        listBox.setOrientation(LinearLayout.VERTICAL);
        listBox.setPadding(0, dp(tc, 8), 0, dp(tc, 8));
        sv.addView(listBox);
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(tc, 340)));

        Runnable render = () -> {
            listBox.removeAllViews();
            String q = etFilter.getText().toString().trim().toLowerCase(Locale.ROOT);
            List<CaptureItem> snapshot;
            synchronized (captureLogs) {
                snapshot = new ArrayList<>(captureLogs);
            }
            int shown = 0;
            for (int i = snapshot.size() - 1; i >= 0; i--) {
                CaptureItem c = snapshot.get(i);
                if (!q.isEmpty() && !c.url.toLowerCase(Locale.ROOT).contains(q)
                        && !c.method.toLowerCase(Locale.ROOT).contains(q)) {
                    continue;
                }
                shown++;
                LinearLayout card = buildCardBox(tc);
                TextView t1 = new TextView(tc);
                t1.setText("[" + c.time + "] " + c.method + "  " + c.url);
                t1.setTextColor(ContextCompat.getColor(tc, R.color.text_primary));
                t1.setTextSize(12f);
                t1.setMaxLines(2);
                t1.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
                card.addView(t1);
                card.setOnClickListener(vv -> showCaptureDetail(activityCtx, tc, c));
                listBox.addView(card);
            }
            if (shown == 0) {
                listBox.addView(buildEmptyHint(tc, "暂无匹配的抓包记录"));
            }
        };

        btnToggle.setOnClickListener(v -> {
            captureEnabled[0] = !captureEnabled[0];
            btnToggle.setText(captureEnabled[0] ? "拦截中" : "已暂停");
            btnToggle.setBackground(ContextCompat.getDrawable(tc,
                    captureEnabled[0] ? R.drawable.bg_pill_btn_primary : R.drawable.bg_pill_btn_muted));
            btnToggle.setTextColor(captureEnabled[0] ? Color.WHITE : ContextCompat.getColor(tc, R.color.btn_gray_text));
        });
        etFilter.addTextChangedListener(simpleWatcher(render));
        render.run();

        LinearLayout footer = new LinearLayout(tc);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.END);
        TextView btnClear = buildPillBtn(tc, "清空", false);
        TextView btnClose = buildPillBtn(tc, "关闭", true);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(tc, 36));
        flp.leftMargin = dp(tc, 8);
        footer.addView(btnClear);
        footer.addView(btnClose, flp);
        root.addView(footer);

        Dialog dlg = showStyledDialog(activityCtx, root);
        btnClear.setOnClickListener(v -> {
            synchronized (captureLogs) { captureLogs.clear(); }
            btnSniff.setText("抓包 (0)");
            render.run();
        });
        btnClose.setOnClickListener(v -> dlg.dismiss());
    }

    /** POSIX 单引号安全转义：将内部单引号替换为 '\'' 并用单引号包裹。 */
    static String shellSingleQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static void showCaptureDetail(Context activityCtx, Context tc, CaptureItem item) {
        if (!isAlive(activityCtx)) return;
        String safeMethod = (item.method != null && item.method.matches("[A-Za-z]+"))
                ? item.method : shellSingleQuote(item.method);
        StringBuilder curl = new StringBuilder("curl -X ").append(safeMethod)
                .append(" ").append(shellSingleQuote(item.url));
        StringBuilder detail = new StringBuilder(item.method).append(" ").append(item.url).append("\n\nHeaders:\n");
        for (Map.Entry<String, String> e : item.headers.entrySet()) {
            String k = e.getKey() == null ? "" : e.getKey();
            String v = e.getValue() == null ? "" : e.getValue();
            detail.append(k).append(": ").append(v).append("\n");
            curl.append(" -H ").append(shellSingleQuote(k + ": " + v));
        }
        LinearLayout root = buildThemedDialogRoot(tc, "请求详情");
        ScrollView sv = new ScrollView(tc);
        sv.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_card));
        TextView tv = new TextView(tc);
        tv.setText(detail.toString());
        tv.setTextColor(ContextCompat.getColor(tc, R.color.text_primary));
        tv.setTextSize(12f);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(tc, 12), dp(tc, 10), dp(tc, 12), dp(tc, 10));
        sv.addView(tv);
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(tc, 280)));

        LinearLayout footer = new LinearLayout(tc);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.END);
        footer.setPadding(0, dp(tc, 10), 0, 0);
        TextView btnCopyUrl = buildPillBtn(tc, "复制 URL", false);
        TextView btnCopyCurl = buildPillBtn(tc, "复制 cURL", true);
        TextView btnClose = buildPillBtn(tc, "关闭", false);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(tc, 34));
        flp.leftMargin = dp(tc, 6);
        footer.addView(btnCopyUrl, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(tc, 34)));
        footer.addView(btnCopyCurl, flp);
        footer.addView(btnClose, flp);
        root.addView(footer);

        Dialog dlg = showStyledDialog(activityCtx, root);
        btnCopyUrl.setOnClickListener(v -> {
            copyText(activityCtx, item.url);
            Toast.makeText(activityCtx, "已复制 URL", Toast.LENGTH_SHORT).show();
        });
        btnCopyCurl.setOnClickListener(v -> {
            copyText(activityCtx, curl.toString());
            Toast.makeText(activityCtx, "已复制 cURL", Toast.LENGTH_SHORT).show();
        });
        btnClose.setOnClickListener(v -> dlg.dismiss());
    }

    private static void showScriptLibraryDialog(Context activityCtx, Context tc, Account account,
                                                HostBridge bridge, WebView[] miniWebHolder) {
        if (!isAlive(activityCtx)) return;
        SharedPreferences sp = activityCtx.getSharedPreferences(PREF_TOOLBOX, Context.MODE_PRIVATE);
        List<ScriptItem> scripts = loadScripts(sp);

        LinearLayout root = buildThemedDialogRoot(tc, "共享脚本库（全账号共用）");
        ScrollView sv = new ScrollView(tc);
        LinearLayout listBox = new LinearLayout(tc);
        listBox.setOrientation(LinearLayout.VERTICAL);
        sv.addView(listBox);
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(tc, 340)));

        Runnable[] renderRef = new Runnable[1];
        renderRef[0] = () -> {
            listBox.removeAllViews();
            for (ScriptItem s : scripts) {
                LinearLayout card = buildCardBox(tc);
                TextView title = new TextView(tc);
                title.setText(s.name);
                title.setTextColor(ContextCompat.getColor(tc, R.color.text_primary));
                title.setTextSize(13.5f);
                title.setTypeface(null, android.graphics.Typeface.BOLD);
                card.addView(title);

                TextView codePrev = new TextView(tc);
                codePrev.setText(s.code);
                codePrev.setTextColor(ContextCompat.getColor(tc, R.color.text_muted));
                codePrev.setTextSize(11.5f);
                codePrev.setMaxLines(2);
                codePrev.setEllipsize(android.text.TextUtils.TruncateAt.END);
                codePrev.setPadding(0, dp(tc, 4), 0, dp(tc, 8));
                card.addView(codePrev);

                LinearLayout row = new LinearLayout(tc);
                row.setOrientation(LinearLayout.HORIZONTAL);
                TextView runAccount = buildMiniAction(tc, "账号页执行", true);
                TextView runMini = buildMiniAction(tc, "内置页执行", false);
                TextView editBtn = buildMiniAction(tc, "编辑", false);
                TextView delBtn = buildMiniAction(tc, "删除", false);
                row.addView(runAccount);
                row.addView(runMini);
                row.addView(editBtn);
                row.addView(delBtn);
                card.addView(row);

                runAccount.setOnClickListener(v -> {
                    WebView target = bridge.getWebView(account.id);
                    if (target == null) {
                        Toast.makeText(activityCtx, "当前账号尚未加载 WebView", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    target.evaluateJavascript(s.code, res -> showScriptResult(activityCtx, tc, s.name, res));
                });
                runMini.setOnClickListener(v -> {
                    if (miniWebHolder[0] == null) {
                        Toast.makeText(activityCtx, "请先在内置浏览器打开网页", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    miniWebHolder[0].evaluateJavascript(s.code, res -> showScriptResult(activityCtx, tc, s.name, res));
                });
                editBtn.setOnClickListener(v -> showScriptEditor(activityCtx, tc, s, () -> {
                    saveScripts(sp, scripts);
                    renderRef[0].run();
                }));
                delBtn.setOnClickListener(v -> showConfirmDeleteDialog(activityCtx, tc, "删除脚本",
                        "确定删除脚本「" + s.name + "」吗？", () -> {
                            scripts.remove(s);
                            saveScripts(sp, scripts);
                            renderRef[0].run();
                        }));
                listBox.addView(card);
            }
        };
        renderRef[0].run();

        LinearLayout footer = new LinearLayout(tc);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.END);
        footer.setPadding(0, dp(tc, 8), 0, 0);
        TextView btnNew = buildPillBtn(tc, "+ 新建脚本", true);
        TextView btnClose = buildPillBtn(tc, "关闭", false);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(tc, 36));
        flp.leftMargin = dp(tc, 8);
        footer.addView(btnNew);
        footer.addView(btnClose, flp);
        root.addView(footer);

        Dialog dlg = showStyledDialog(activityCtx, root);
        btnNew.setOnClickListener(v -> {
            ScriptItem fresh = new ScriptItem(UUID.randomUUID().toString(), "", "");
            showScriptEditor(activityCtx, tc, fresh, () -> {
                scripts.add(0, fresh);
                saveScripts(sp, scripts);
                renderRef[0].run();
            });
        });
        btnClose.setOnClickListener(v -> dlg.dismiss());
    }

    private static void showScriptEditor(Context activityCtx, Context tc, ScriptItem item, Runnable onSaved) {
        LinearLayout root = buildThemedDialogRoot(tc, item.name.isEmpty() ? "新建 JS 脚本" : "编辑 JS 脚本");
        EditText etName = buildThemedInput(tc, "脚本名称（如：提取页面链接）", true);
        etName.setText(item.name);
        EditText etCode = buildThemedInput(tc, "输入 JavaScript 代码...", false);
        etCode.setMinLines(5);
        etCode.setGravity(Gravity.TOP | Gravity.START);
        etCode.setText(item.code);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(tc, 140));
        clp.topMargin = dp(tc, 8);
        root.addView(etName);
        root.addView(etCode, clp);

        LinearLayout footer = new LinearLayout(tc);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.END);
        footer.setPadding(0, dp(tc, 10), 0, 0);
        TextView btnCancel = buildPillBtn(tc, "取消", false);
        TextView btnSave = buildPillBtn(tc, "保存", true);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(tc, 36));
        flp.leftMargin = dp(tc, 8);
        footer.addView(btnCancel);
        footer.addView(btnSave, flp);
        root.addView(footer);

        Dialog dlg = showStyledDialog(activityCtx, root);
        btnCancel.setOnClickListener(v -> dlg.dismiss());
        btnSave.setOnClickListener(v -> {
            String n = etName.getText().toString().trim();
            String c = etCode.getText().toString().trim();
            if (n.isEmpty() || c.isEmpty()) {
                Toast.makeText(activityCtx, "请填写脚本名称和代码", Toast.LENGTH_SHORT).show();
                return;
            }
            item.name = n;
            item.code = c;
            onSaved.run();
            dlg.dismiss();
        });
    }

    private static void showScriptResult(Context activityCtx, Context tc, String name, String raw) {
        if (!isAlive(activityCtx)) return;
        String val = unescapeJsString(raw);
        LinearLayout root = buildThemedDialogRoot(tc, "脚本返回值 · " + name);
        ScrollView sv = new ScrollView(tc);
        sv.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_card));
        TextView tv = new TextView(tc);
        tv.setText(val.isEmpty() ? "(无返回值)" : val);
        tv.setTextColor(ContextCompat.getColor(tc, R.color.text_primary));
        tv.setTextSize(12f);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(tc, 12), dp(tc, 10), dp(tc, 12), dp(tc, 10));
        sv.addView(tv);
        root.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(tc, 240)));

        LinearLayout footer = new LinearLayout(tc);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.END);
        footer.setPadding(0, dp(tc, 10), 0, 0);
        TextView btnCopy = buildPillBtn(tc, "复制结果", true);
        TextView btnClose = buildPillBtn(tc, "关闭", false);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(tc, 34));
        flp.leftMargin = dp(tc, 8);
        footer.addView(btnCopy, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(tc, 34)));
        footer.addView(btnClose, flp);
        root.addView(footer);

        Dialog dlg = showStyledDialog(activityCtx, root);
        btnCopy.setOnClickListener(v -> {
            copyText(activityCtx, val);
            Toast.makeText(activityCtx, "已复制结果", Toast.LENGTH_SHORT).show();
        });
        btnClose.setOnClickListener(v -> dlg.dismiss());
    }

    // ----------------------------------------------------------------------- //
    // 2. 加密记事本（全账号共用多篇笔记，AndroidKeyStore ProxyCrypto 加密）
    // ----------------------------------------------------------------------- //
    private static void setupNotesPane(Context activityCtx, Context tc, View root, Account account,
                                       HostBridge bridge, Dialog parentDialog) {
        EditText etSearch = root.findViewById(R.id.tbEtNoteSearch);
        TextView btnAdd = root.findViewById(R.id.tbBtnAddNote);
        TextView tvHint = root.findViewById(R.id.tbTvNoteHint);
        LinearLayout container = root.findViewById(R.id.tbNotesContainer);

        SharedPreferences sp = activityCtx.getSharedPreferences(PREF_TOOLBOX, Context.MODE_PRIVATE);
        List<NoteItem> notes = new ArrayList<>();
        final boolean[] decryptBlocked = {false};
        SimpleDateFormat dateFmt = new SimpleDateFormat("MM-dd HH:mm", Locale.US);

        Runnable[] renderRef = new Runnable[1];
        java.util.function.Consumer<String> saveAllNotes = successToast -> {
            if (decryptBlocked[0]) {
                Toast.makeText(activityCtx, "旧密文解密异常，为防数据丢失已阻止覆盖", Toast.LENGTH_LONG).show();
                return;
            }
            String serialized = serializeNotes(notes);
            CRYPTO_EXECUTOR.execute(() -> {
                String enc = PROXY_CRYPTO.encrypt(serialized);
                if (enc == null || enc.isEmpty()) {
                    mainHandler().post(() -> {
                        if (isAlive(activityCtx)) {
                            Toast.makeText(activityCtx, "Keystore 加密失败，已保留原笔记", Toast.LENGTH_LONG).show();
                        }
                    });
                    return;
                }
                boolean committed = sp.edit().putString(KEY_SHARED_NOTES_ENC, enc).commit();
                mainHandler().post(() -> {
                    if (!isAlive(activityCtx)) return;
                    if (!committed) {
                        Toast.makeText(activityCtx, "加密笔记写入磁盘失败", Toast.LENGTH_LONG).show();
                    } else if (successToast != null && !successToast.isEmpty()) {
                        Toast.makeText(activityCtx, successToast, Toast.LENGTH_SHORT).show();
                    }
                });
            });
        };

        renderRef[0] = () -> {
            container.removeAllViews();
            String q = etSearch.getText().toString().trim().toLowerCase(Locale.ROOT);
            int shown = 0;
            for (NoteItem n : notes) {
                if (!q.isEmpty() && !n.title.toLowerCase(Locale.ROOT).contains(q)
                        && !n.content.toLowerCase(Locale.ROOT).contains(q)) {
                    continue;
                }
                shown++;
                LinearLayout card = buildCardBox(tc);

                LinearLayout header = new LinearLayout(tc);
                header.setOrientation(LinearLayout.HORIZONTAL);
                header.setGravity(Gravity.CENTER_VERTICAL);
                TextView title = new TextView(tc);
                title.setText(n.title.isEmpty() ? "未命名笔记" : n.title);
                title.setTextColor(ContextCompat.getColor(tc, R.color.text_primary));
                title.setTextSize(14f);
                title.setTypeface(null, android.graphics.Typeface.BOLD);
                title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                TextView time = new TextView(tc);
                time.setText(dateFmt.format(new Date(n.updatedAt)));
                time.setTextColor(ContextCompat.getColor(tc, R.color.text_dim));
                time.setTextSize(11f);
                header.addView(title);
                header.addView(time);
                card.addView(header);

                TextView body = new TextView(tc);
                body.setText(n.content);
                body.setTextColor(ContextCompat.getColor(tc, R.color.text_muted));
                body.setTextSize(12.5f);
                body.setMaxLines(3);
                body.setEllipsize(android.text.TextUtils.TruncateAt.END);
                body.setPadding(0, dp(tc, 4), 0, dp(tc, 8));
                card.addView(body);

                LinearLayout actions = new LinearLayout(tc);
                actions.setOrientation(LinearLayout.HORIZONTAL);
                TextView btnInsert = buildMiniAction(tc, "插入对话", true);
                TextView btnEdit = buildMiniAction(tc, "编辑", false);
                TextView btnCopy = buildMiniAction(tc, "复制", false);
                TextView btnDel = buildMiniAction(tc, "删除", false);
                actions.addView(btnInsert);
                actions.addView(btnEdit);
                actions.addView(btnCopy);
                actions.addView(btnDel);
                card.addView(actions);

                btnInsert.setOnClickListener(v -> {
                    parentDialog.dismiss();
                    insertTextIntoAccountWebView(activityCtx, bridge.getWebView(account.id), n.content, 1, true);
                });
                btnEdit.setOnClickListener(v -> showNoteEditor(activityCtx, tc, n, () -> {
                    n.updatedAt = System.currentTimeMillis();
                    saveAllNotes.accept("已加密保存（全账号共享）");
                    renderRef[0].run();
                }));
                btnCopy.setOnClickListener(v -> {
                    copyText(activityCtx, n.content);
                    Toast.makeText(activityCtx, "已复制笔记内容", Toast.LENGTH_SHORT).show();
                });
                btnDel.setOnClickListener(v -> showConfirmDeleteDialog(activityCtx, tc, "删除加密笔记",
                        "确定删除笔记「" + (n.title.isEmpty() ? "未命名笔记" : n.title) + "」吗？", () -> {
                            notes.remove(n);
                            saveAllNotes.accept(null);
                            renderRef[0].run();
                        }));
                card.setOnClickListener(v -> btnEdit.performClick());
                container.addView(card);
            }
            if (shown == 0) {
                container.addView(buildEmptyHint(tc, "暂无加密笔记，点击右上角「+ 新建」随手记"));
            }
        };

        etSearch.addTextChangedListener(simpleWatcher(() -> renderRef[0].run()));
        btnAdd.setOnClickListener(v -> {
            if (decryptBlocked[0]) {
                Toast.makeText(activityCtx, "旧密文解密异常，为防覆盖已暂禁写入", Toast.LENGTH_LONG).show();
                return;
            }
            NoteItem fresh = new NoteItem(UUID.randomUUID().toString(), "", "", System.currentTimeMillis());
            showNoteEditor(activityCtx, tc, fresh, () -> {
                notes.add(0, fresh);
                saveAllNotes.accept("已加密保存（全账号共享）");
                renderRef[0].run();
            });
        });

        // 后台解密加载（同时自动兼容迁移旧版单账号笔记到全局共享库）
        CRYPTO_EXECUTOR.execute(() -> {
            String enc = sp.getString(KEY_SHARED_NOTES_ENC, "");
            List<NoteItem> loaded = new ArrayList<>();
            boolean err = false;
            if (enc != null && !enc.isEmpty()) {
                String dec = PROXY_CRYPTO.decrypt(enc);
                if (dec == null) {
                    err = true;
                } else {
                    loaded.addAll(parseNotes(dec));
                }
            } else {
                // 自动迁移旧版单账号加密笔记
                Map<String, ?> allPrefs = sp.getAll();
                for (Map.Entry<String, ?> e : allPrefs.entrySet()) {
                    if (e.getKey() != null && e.getKey().startsWith(KEY_LEGACY_NOTES_PREFIX)
                            && e.getValue() instanceof String) {
                        String dec = PROXY_CRYPTO.decrypt((String) e.getValue());
                        if (dec != null && !dec.trim().isEmpty()) {
                            loaded.add(new NoteItem(UUID.randomUUID().toString(),
                                    "迁移的旧笔记", dec, System.currentTimeMillis()));
                        }
                    }
                }
            }
            final boolean fErr = err;
            mainHandler().post(() -> {
                if (!isAlive(activityCtx)) return;
                decryptBlocked[0] = fErr;
                if (fErr) {
                    tvHint.setText("旧笔记解密失败，已保护原密文不被覆盖");
                }
                notes.clear();
                notes.addAll(loaded);
                renderRef[0].run();
            });
        });
    }

    private static void showNoteEditor(Context activityCtx, Context tc, NoteItem note, Runnable onSaved) {
        LinearLayout root = buildThemedDialogRoot(tc, note.title.isEmpty() && note.content.isEmpty() ? "新建加密笔记" : "编辑加密笔记");
        EditText etTitle = buildThemedInput(tc, "标题（可选）", true);
        etTitle.setText(note.title);
        EditText etBody = buildThemedInput(tc, "输入随手记内容（AndroidKeyStore AES-GCM 加密）...", false);
        etBody.setMinLines(7);
        etBody.setGravity(Gravity.TOP | Gravity.START);
        etBody.setText(note.content);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(tc, 200));
        blp.topMargin = dp(tc, 8);
        root.addView(etTitle);
        root.addView(etBody, blp);

        LinearLayout footer = new LinearLayout(tc);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.END);
        footer.setPadding(0, dp(tc, 10), 0, 0);
        TextView btnCancel = buildPillBtn(tc, "取消", false);
        TextView btnSave = buildPillBtn(tc, "加密保存", true);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(tc, 36));
        flp.leftMargin = dp(tc, 8);
        footer.addView(btnCancel);
        footer.addView(btnSave, flp);
        root.addView(footer);

        Dialog dlg = showStyledDialog(activityCtx, root);
        btnCancel.setOnClickListener(v -> dlg.dismiss());
        btnSave.setOnClickListener(v -> {
            String t = etTitle.getText().toString().trim();
            String c = etBody.getText().toString().trim();
            if (t.isEmpty() && c.isEmpty()) {
                Toast.makeText(activityCtx, "内容不能为空", Toast.LENGTH_SHORT).show();
                return;
            }
            note.title = t.isEmpty() ? (c.length() > 16 ? c.substring(0, 16) + "…" : c) : t;
            note.content = c;
            onSaved.run();
            dlg.dismiss();
        });
    }

    // ----------------------------------------------------------------------- //
    // 3. 提示词库（全账号共用，分类筛选 + 搜索 + 一键插入）
    // ----------------------------------------------------------------------- //
    private static void setupPromptsPane(Context activityCtx, Context tc, View root, Account account,
                                         HostBridge bridge, Dialog parentDialog) {
        EditText etSearch = root.findViewById(R.id.tbEtPromptSearch);
        TextView btnAdd = root.findViewById(R.id.tbBtnAddPrompt);
        LinearLayout catBar = root.findViewById(R.id.tbPromptCategories);
        LinearLayout container = root.findViewById(R.id.tbPromptsContainer);

        SharedPreferences sp = activityCtx.getSharedPreferences(PREF_TOOLBOX, Context.MODE_PRIVATE);
        List<PromptItem> prompts = loadPrompts(sp);
        final String[] activeCat = {"全部"};

        Runnable[] renderRef = new Runnable[1];
        Runnable[] renderCatsRef = new Runnable[1];

        renderCatsRef[0] = () -> {
            catBar.removeAllViews();
            for (String cat : PROMPT_CATEGORIES) {
                boolean selected = cat.equals(activeCat[0]);
                TextView pill = buildPillBtn(tc, cat, selected);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, dp(tc, 30));
                lp.rightMargin = dp(tc, 6);
                pill.setOnClickListener(v -> {
                    activeCat[0] = cat;
                    renderCatsRef[0].run();
                    renderRef[0].run();
                });
                catBar.addView(pill, lp);
            }
        };

        renderRef[0] = () -> {
            container.removeAllViews();
            String q = etSearch.getText().toString().trim().toLowerCase(Locale.ROOT);
            int shown = 0;
            for (PromptItem p : prompts) {
                if (!"全部".equals(activeCat[0]) && !activeCat[0].equals(p.category)) continue;
                if (!q.isEmpty() && !p.title.toLowerCase(Locale.ROOT).contains(q)
                        && !p.content.toLowerCase(Locale.ROOT).contains(q)) {
                    continue;
                }
                shown++;
                LinearLayout card = buildCardBox(tc);

                LinearLayout top = new LinearLayout(tc);
                top.setOrientation(LinearLayout.HORIZONTAL);
                top.setGravity(Gravity.CENTER_VERTICAL);
                TextView title = new TextView(tc);
                title.setText(p.title);
                title.setTextColor(ContextCompat.getColor(tc, R.color.text_primary));
                title.setTextSize(14f);
                title.setTypeface(null, android.graphics.Typeface.BOLD);
                title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView badge = new TextView(tc);
                badge.setText(p.category);
                badge.setTextColor(ContextCompat.getColor(tc, R.color.blue));
                badge.setTextSize(10.5f);
                badge.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_pill_btn_muted));
                badge.setPadding(dp(tc, 8), dp(tc, 2), dp(tc, 8), dp(tc, 2));
                top.addView(title);
                top.addView(badge);
                card.addView(top);

                TextView body = new TextView(tc);
                body.setText(p.content);
                body.setTextColor(ContextCompat.getColor(tc, R.color.text_muted));
                body.setTextSize(12.5f);
                body.setMaxLines(3);
                body.setEllipsize(android.text.TextUtils.TruncateAt.END);
                body.setPadding(0, dp(tc, 5), 0, dp(tc, 8));
                card.addView(body);

                LinearLayout actions = new LinearLayout(tc);
                actions.setOrientation(LinearLayout.HORIZONTAL);
                TextView btnInsert = buildMiniAction(tc, "一键插入", true);
                TextView btnCopy = buildMiniAction(tc, "复制", false);
                TextView btnEdit = buildMiniAction(tc, "编辑", false);
                TextView btnDel = buildMiniAction(tc, "删除", false);
                actions.addView(btnInsert);
                actions.addView(btnCopy);
                actions.addView(btnEdit);
                actions.addView(btnDel);
                card.addView(actions);

                btnInsert.setOnClickListener(v -> {
                    parentDialog.dismiss();
                    insertTextIntoAccountWebView(activityCtx, bridge.getWebView(account.id), p.content, 1, true);
                });
                btnCopy.setOnClickListener(v -> {
                    copyText(activityCtx, p.content);
                    Toast.makeText(activityCtx, "已复制提示词", Toast.LENGTH_SHORT).show();
                });
                btnEdit.setOnClickListener(v -> showPromptEditor(activityCtx, tc, p, () -> {
                    savePrompts(sp, prompts);
                    renderRef[0].run();
                }));
                btnDel.setOnClickListener(v -> showConfirmDeleteDialog(activityCtx, tc, "删除提示词模板",
                        "确定删除模板「" + p.title + "」吗？", () -> {
                            prompts.remove(p);
                            savePrompts(sp, prompts);
                            renderRef[0].run();
                        }));
                container.addView(card);
            }
            if (shown == 0) {
                container.addView(buildEmptyHint(tc, "当前分类暂无提示词模板"));
            }
        };

        etSearch.addTextChangedListener(simpleWatcher(() -> renderRef[0].run()));
        btnAdd.setOnClickListener(v -> {
            String initCat = "全部".equals(activeCat[0]) ? "通用" : activeCat[0];
            PromptItem fresh = new PromptItem(UUID.randomUUID().toString(), "", initCat, "");
            showPromptEditor(activityCtx, tc, fresh, () -> {
                prompts.add(0, fresh);
                savePrompts(sp, prompts);
                renderRef[0].run();
            });
        });

        renderCatsRef[0].run();
        renderRef[0].run();
    }

    private static void showPromptEditor(Context activityCtx, Context tc, PromptItem item, Runnable onSaved) {
        LinearLayout root = buildThemedDialogRoot(tc, item.title.isEmpty() ? "新增提示词模板" : "编辑提示词模板");
        EditText etTitle = buildThemedInput(tc, "模板标题（如：深度代码审查）", true);
        etTitle.setText(item.title);
        EditText etCat = buildThemedInput(tc, "分类（总结 / 代码 / 翻译 / 写作 / 通用）", true);
        etCat.setText(item.category);
        EditText etContent = buildThemedInput(tc, "输入提示词正文...", false);
        etContent.setMinLines(5);
        etContent.setGravity(Gravity.TOP | Gravity.START);
        etContent.setText(item.content);

        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(tc, 38));
        lp2.topMargin = dp(tc, 8);
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(tc, 150));
        lp3.topMargin = dp(tc, 8);
        root.addView(etTitle);
        root.addView(etCat, lp2);
        root.addView(etContent, lp3);

        LinearLayout footer = new LinearLayout(tc);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.END);
        footer.setPadding(0, dp(tc, 10), 0, 0);
        TextView btnCancel = buildPillBtn(tc, "取消", false);
        TextView btnSave = buildPillBtn(tc, "保存模板", true);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(tc, 36));
        flp.leftMargin = dp(tc, 8);
        footer.addView(btnCancel);
        footer.addView(btnSave, flp);
        root.addView(footer);

        Dialog dlg = showStyledDialog(activityCtx, root);
        btnCancel.setOnClickListener(v -> dlg.dismiss());
        btnSave.setOnClickListener(v -> {
            String t = etTitle.getText().toString().trim();
            String c = etContent.getText().toString().trim();
            String cat = etCat.getText().toString().trim();
            if (t.isEmpty() || c.isEmpty()) {
                Toast.makeText(activityCtx, "请填写标题和正文", Toast.LENGTH_SHORT).show();
                return;
            }
            item.title = t;
            item.category = cat.isEmpty() ? "通用" : cat;
            item.content = c;
            onSaved.run();
            dlg.dismiss();
        });
    }

    // ----------------------------------------------------------------------- //
    // 4. 跨账号交接包（可视化提取、编辑、选目标账号切换注入）
    // ----------------------------------------------------------------------- //
    private static Runnable setupHandoffPane(Context activityCtx, Context tc, View root, Account sourceAccount,
                                             HostBridge bridge, Dialog parentDialog) {
        TextView btn5 = root.findViewById(R.id.tbHandoff5);
        TextView btn10 = root.findViewById(R.id.tbHandoff10);
        TextView btnAll = root.findViewById(R.id.tbHandoffAll);
        EditText etPreview = root.findViewById(R.id.tbEtHandoffPreview);
        EditText etInstruction = root.findViewById(R.id.tbEtHandoffInstruction);
        LinearLayout targetsBox = root.findViewById(R.id.tbHandoffTargets);
        TextView btnSend = root.findViewById(R.id.tbBtnSendHandoff);

        List<Account> others = new ArrayList<>();
        for (Account a : bridge.getAllAccounts()) {
            if (a.id != sourceAccount.id) others.add(a);
        }
        final Account[] selectedTarget = {others.isEmpty() ? null : others.get(0)};

        Runnable[] renderTargetsRef = new Runnable[1];
        renderTargetsRef[0] = () -> {
            targetsBox.removeAllViews();
            if (others.isEmpty()) {
                targetsBox.addView(buildEmptyHint(tc, "暂无其他账号，发送时将复制交接包到剪贴板"));
                return;
            }
            for (Account a : others) {
                boolean selected = selectedTarget[0] != null && selectedTarget[0].id == a.id;
                TextView pill = buildPillBtn(tc, a.name, selected);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, dp(tc, 34));
                lp.rightMargin = dp(tc, 8);
                pill.setOnClickListener(v -> {
                    selectedTarget[0] = a;
                    renderTargetsRef[0].run();
                });
                targetsBox.addView(pill, lp);
            }
        };
        renderTargetsRef[0].run();

        java.util.function.IntConsumer extractRange = maxMessages -> {
            WebView srcWv = bridge.getWebView(sourceAccount.id);
            if (srcWv == null) {
                etPreview.setHint("源账号尚未加载页面，可直接在此粘贴交接上下文");
                return;
            }
            etPreview.setHint("正在提取对话...");
            String js = "(function(){var els=document.querySelectorAll('article, [data-message-author-role], .message, p');"
                    + "var out=[];for(var i=Math.max(0,els.length-" + maxMessages + ");i<els.length;i++){"
                    + "var t=(els[i].innerText||'').trim();if(t)out.push(t);}return out.join('\\n---\\n');})();";
            srcWv.evaluateJavascript(js, raw -> {
                if (!isAlive(activityCtx)) return;
                String extracted = unescapeJsString(raw);
                etPreview.setText(extracted);
                if (extracted.isEmpty()) {
                    Toast.makeText(activityCtx, "未自动提取到对话文本，可手动粘贴", Toast.LENGTH_SHORT).show();
                }
            });
        };

        btn5.setOnClickListener(v -> extractRange.accept(5));
        btn10.setOnClickListener(v -> extractRange.accept(10));
        btnAll.setOnClickListener(v -> extractRange.accept(999));

        btnSend.setOnClickListener(v -> {
            String body = etPreview.getText().toString().trim();
            String inst = etInstruction.getText().toString().trim();
            if (body.isEmpty()) {
                Toast.makeText(activityCtx, "交接内容不能为空", Toast.LENGTH_SHORT).show();
                return;
            }
            String handoffText = "【跨账号交接包 · 来自 " + sourceAccount.name + "】\n" + body
                    + "\n\n" + (inst.isEmpty() ? "请基于以上上下文继续处理：" : inst);
            copyText(activityCtx, handoffText);
            parentDialog.dismiss();

            Account target = selectedTarget[0];
            if (target == null) {
                Toast.makeText(activityCtx, "已复制交接包到剪贴板", Toast.LENGTH_SHORT).show();
                return;
            }
            bridge.switchToAccount(target.id);
            mainHandler().postDelayed(() -> {
                if (!isAlive(activityCtx)) return;
                insertTextIntoAccountWebView(activityCtx, bridge.getWebView(target.id), handoffText, 5, false);
            }, 600);
        });

        return () -> extractRange.accept(5);
    }

    // ----------------------------------------------------------------------- //
    // 持久化编解码（全账号共用）
    // ----------------------------------------------------------------------- //
    private static String serializeNotes(List<NoteItem> notes) {
        JSONArray arr = new JSONArray();
        for (NoteItem n : notes) {
            try {
                JSONObject o = new JSONObject();
                o.put("id", n.id);
                o.put("title", n.title);
                o.put("content", n.content);
                o.put("updatedAt", n.updatedAt);
                arr.put(o);
            } catch (Exception ignored) {
            }
        }
        return arr.toString();
    }

    private static List<NoteItem> parseNotes(String json) {
        List<NoteItem> list = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                list.add(new NoteItem(
                        o.optString("id", UUID.randomUUID().toString()),
                        o.optString("title", "未命名笔记"),
                        o.optString("content", ""),
                        o.optLong("updatedAt", System.currentTimeMillis())));
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    private static List<PromptItem> loadPrompts(SharedPreferences sp) {
        List<PromptItem> list = new ArrayList<>();
        String raw = sp.getString(KEY_SHARED_PROMPTS, null);
        if (raw != null) {
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    list.add(new PromptItem(
                            o.optString("id", UUID.randomUUID().toString()),
                            o.optString("title", "提示词"),
                            o.optString("category", "通用"),
                            o.optString("content", "")));
                }
                if (!list.isEmpty()) return list;
            } catch (Exception ignored) {
            }
        }
        list.add(new PromptItem(UUID.randomUUID().toString(), "结构化分点总结", "总结",
                "请用中文分点总结以上内容的核心结论、关键数据，并给出可执行的下一步清单。"));
        list.add(new PromptItem(UUID.randomUUID().toString(), "深度代码审查", "代码",
                "请逐行检查这段代码中的潜在 Bug、并发安全、边界条件与性能瓶颈，并直接给出修复补丁。"));
        list.add(new PromptItem(UUID.randomUUID().toString(), "专业中英互译", "翻译",
                "请将以下内容翻译为自然、地道的英文，保留原有技术术语与排版结构。"));
        list.add(new PromptItem(UUID.randomUUID().toString(), "润色与精简表达", "写作",
                "请在不改变原意的前提下，润色以下文字，使其逻辑更清晰、措辞更简洁专业。"));
        return list;
    }

    private static void savePrompts(SharedPreferences sp, List<PromptItem> list) {
        JSONArray arr = new JSONArray();
        for (PromptItem p : list) {
            try {
                JSONObject o = new JSONObject();
                o.put("id", p.id);
                o.put("title", p.title);
                o.put("category", p.category);
                o.put("content", p.content);
                arr.put(o);
            } catch (Exception ignored) {
            }
        }
        sp.edit().putString(KEY_SHARED_PROMPTS, arr.toString()).apply();
    }

    private static List<ScriptItem> loadScripts(SharedPreferences sp) {
        List<ScriptItem> list = new ArrayList<>();
        String raw = sp.getString(KEY_SHARED_SCRIPTS, null);
        if (raw != null) {
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    list.add(new ScriptItem(
                            o.optString("id", UUID.randomUUID().toString()),
                            o.optString("name", "脚本"),
                            o.optString("code", "")));
                }
                if (!list.isEmpty()) return list;
            } catch (Exception ignored) {
            }
        }
        list.add(new ScriptItem(UUID.randomUUID().toString(), "查看页面基础信息",
                "(function(){return JSON.stringify({title:document.title,url:location.href,ua:navigator.userAgent},null,2);})();"));
        list.add(new ScriptItem(UUID.randomUUID().toString(), "提取页面所有链接",
                "(function(){return Array.from(document.querySelectorAll('a[href]')).map(a=>a.href).slice(0,50).join('\\n');})();"));
        list.add(new ScriptItem(UUID.randomUUID().toString(), "滚动到页面底部",
                "(function(){window.scrollTo(0,document.body.scrollHeight);return 'scrolled';})();"));
        return list;
    }

    private static void saveScripts(SharedPreferences sp, List<ScriptItem> list) {
        JSONArray arr = new JSONArray();
        for (ScriptItem s : list) {
            try {
                JSONObject o = new JSONObject();
                o.put("id", s.id);
                o.put("name", s.name);
                o.put("code", s.code);
                arr.put(o);
            } catch (Exception ignored) {
            }
        }
        sp.edit().putString(KEY_SHARED_SCRIPTS, arr.toString()).apply();
    }

    // ----------------------------------------------------------------------- //
    // 统一主题控件构建辅助
    // ----------------------------------------------------------------------- //
    private static LinearLayout buildThemedDialogRoot(Context tc, String titleText) {
        LinearLayout root = new LinearLayout(tc);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_sheet_surface));
        int p = dp(tc, 16);
        root.setPadding(p, dp(tc, 14), p, p);

        TextView title = new TextView(tc);
        title.setText(titleText);
        title.setTextColor(ContextCompat.getColor(tc, R.color.text_primary));
        title.setTextSize(15.5f);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setPadding(0, 0, 0, dp(tc, 10));
        root.addView(title);
        return root;
    }

    private static EditText buildThemedInput(Context tc, String hint, boolean singleLine) {
        EditText et = new EditText(tc);
        et.setHint(hint);
        et.setSingleLine(singleLine);
        et.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_input));
        et.setTextColor(ContextCompat.getColor(tc, R.color.text_primary));
        et.setHintTextColor(ContextCompat.getColor(tc, R.color.text_dim));
        et.setTextSize(13f);
        et.setPadding(dp(tc, 12), dp(tc, 8), dp(tc, 12), dp(tc, 8));
        return et;
    }

    private static TextView buildPillBtn(Context tc, String label, boolean primary) {
        TextView tv = new TextView(tc);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(12f);
        tv.setTypeface(null, android.graphics.Typeface.BOLD);
        tv.setPadding(dp(tc, 12), 0, dp(tc, 12), 0);
        tv.setBackground(ContextCompat.getDrawable(tc,
                primary ? R.drawable.bg_pill_btn_primary : R.drawable.bg_pill_btn_muted));
        tv.setTextColor(primary ? Color.WHITE : ContextCompat.getColor(tc, R.color.btn_gray_text));
        return tv;
    }

    private static TextView buildMiniAction(Context tc, String label, boolean primary) {
        TextView tv = buildPillBtn(tc, label, primary);
        tv.setTextSize(11.5f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(tc, 28));
        lp.rightMargin = dp(tc, 6);
        tv.setLayoutParams(lp);
        return tv;
    }

    private static LinearLayout buildCardBox(Context tc) {
        LinearLayout card = new LinearLayout(tc);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_card));
        int p = dp(tc, 12);
        card.setPadding(p, dp(tc, 10), p, dp(tc, 10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(tc, 8);
        card.setLayoutParams(lp);
        return card;
    }

    private static TextView buildEmptyHint(Context tc, String msg) {
        TextView tv = new TextView(tc);
        tv.setText(msg);
        tv.setTextColor(ContextCompat.getColor(tc, R.color.text_dim));
        tv.setTextSize(12.5f);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(tc, 16), dp(tc, 28), dp(tc, 16), dp(tc, 28));
        return tv;
    }

    private static Dialog showStyledDialog(Context activityCtx, View root) {
        Dialog dlg = new Dialog(activityCtx);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dlg.setContentView(root);
        dlg.setCancelable(true);
        dlg.setCanceledOnTouchOutside(true);
        dlg.show();
        Window win = dlg.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            win.setGravity(Gravity.CENTER);
            int screenW = activityCtx.getResources().getDisplayMetrics().widthPixels;
            win.setLayout(Math.round(screenW * 0.92f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        return dlg;
    }

    private static void showConfirmDeleteDialog(Context activityCtx, Context tc, String title,
                                                String message, Runnable onConfirm) {
        if (!isAlive(activityCtx)) return;
        LinearLayout root = buildThemedDialogRoot(tc, title);
        TextView msg = new TextView(tc);
        msg.setText(message);
        msg.setTextColor(ContextCompat.getColor(tc, R.color.text_muted));
        msg.setTextSize(13f);
        msg.setPadding(0, 0, 0, dp(tc, 14));
        root.addView(msg);

        LinearLayout footer = new LinearLayout(tc);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.END);
        TextView btnCancel = buildPillBtn(tc, "取消", false);
        TextView btnOk = new TextView(tc);
        btnOk.setText("确认删除");
        btnOk.setGravity(Gravity.CENTER);
        btnOk.setTextSize(12f);
        btnOk.setTypeface(null, android.graphics.Typeface.BOLD);
        btnOk.setTextColor(Color.WHITE);
        btnOk.setPadding(dp(tc, 14), 0, dp(tc, 14), 0);
        btnOk.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_delbtn_ok));

        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(tc, 36));
        flp.leftMargin = dp(tc, 8);
        footer.addView(btnCancel, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(tc, 36)));
        footer.addView(btnOk, flp);
        root.addView(footer);

        Dialog dlg = showStyledDialog(activityCtx, root);
        btnCancel.setOnClickListener(v -> dlg.dismiss());
        btnOk.setOnClickListener(v -> {
            onConfirm.run();
            dlg.dismiss();
        });
    }

    private static TextWatcher simpleWatcher(Runnable onChange) {
        final Runnable debounced = onChange;
        return new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                mainHandler().removeCallbacks(debounced);
                mainHandler().postDelayed(debounced, 120L);
            }
        };
    }

    // ----------------------------------------------------------------------- //
    // React 受控输入框原生 setter 注入 + 剪贴板工具
    // ----------------------------------------------------------------------- //
    private static void insertTextIntoAccountWebView(Context ctx, WebView wv, String text,
                                                     int remainingAttempts, boolean copyToClipboard) {
        if (copyToClipboard) {
            copyText(ctx, text);
        }
        if (!isAlive(ctx)) return;
        if (wv == null) {
            Toast.makeText(ctx, "页面尚未加载，内容已复制到剪贴板，请手动粘贴", Toast.LENGTH_LONG).show();
            return;
        }
        String quoted = JSONObject.quote(text);
        String js = "(function(){"
                + "var el=document.querySelector('textarea, [contenteditable=\"true\"], input[type=\"text\"]');"
                + "if(!el)return 'no_input';"
                + "el.focus();"
                + "var nextText;"
                + "if(el.tagName==='TEXTAREA'){"
                + "  nextText=(el.value?el.value+'\\n':'')+" + quoted + ";"
                + "  var desc=Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype,'value');"
                + "  if(desc&&desc.set){desc.set.call(el,nextText);}else{el.value=nextText;}"
                + "}else if(el.tagName==='INPUT'){"
                + "  nextText=(el.value?el.value+'\\n':'')+" + quoted + ";"
                + "  var descI=Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype,'value');"
                + "  if(descI&&descI.set){descI.set.call(el,nextText);}else{el.value=nextText;}"
                + "}else{"
                + "  el.innerText=(el.innerText?el.innerText+'\\n':'')+" + quoted + ";"
                + "}"
                + "el.dispatchEvent(new Event('input',{bubbles:true}));"
                + "el.dispatchEvent(new Event('change',{bubbles:true}));"
                + "return 'ok';"
                + "})();";

        wv.evaluateJavascript(js, res -> {
            if (!isAlive(ctx)) return;
            String val = unescapeJsString(res);
            if ("ok".equals(val)) {
                Toast.makeText(ctx, "已插入输入框（并已复制到剪贴板）", Toast.LENGTH_SHORT).show();
            } else if (remainingAttempts > 1) {
                mainHandler().postDelayed(() ->
                        insertTextIntoAccountWebView(ctx, wv, text, remainingAttempts - 1, false), 600);
            } else {
                Toast.makeText(ctx, "目标页输入框尚未就绪，内容已复制到剪贴板，请手动粘贴", Toast.LENGTH_LONG).show();
            }
        });
    }

    private static String unescapeJsString(String raw) {
        if (raw == null || "null".equals(raw)) return "";
        try {
            return new JSONArray("[" + raw + "]").getString(0);
        } catch (Exception e) {
            return raw;
        }
    }

    private static void copyText(Context ctx, String text) {
        ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("muse", text));
    }
}
