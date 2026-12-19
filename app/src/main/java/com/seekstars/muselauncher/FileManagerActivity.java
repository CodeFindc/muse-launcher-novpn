package com.seekstars.muselauncher;

import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.content.ContextCompat;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public class FileManagerActivity extends AppCompatActivity {

    public static final String EXTRA_ACCOUNT_ID = "account_id";
    public static final String EXTRA_AUTO_PICK_UPLOAD = "auto_pick_upload";
    public static final String EXTRA_INITIAL_PATH = "initial_path";

    private static final long PROGRESS_THROTTLE_MS = 100L;
    private static final int SORT_NAME_ASC = 0;
    private static final int SORT_SIZE_DESC = 1;
    private static final int SORT_TYPE_ASC = 2;

    private TextView tvTitle;
    private TextView tvChannelBadge;
    private EditText etBaseUrl;
    private EditText etJwt;
    private EditText etPath;
    private EditText etFilter;
    private TextView btnSort;
    private LinearLayout layoutConfig;
    private LinearLayout layoutPathEdit;
    private LinearLayout layoutBreadcrumbs;
    private HorizontalScrollView hsvBreadcrumbs;
    private LinearLayout layoutEmpty;
    private TextView tvEmptyTitle;
    private TextView tvEmptySub;
    private ProgressBar pbProgress;
    private TextView tvStatus;
    private ListView lvEntries;

    private AccountsStore accountsStore;
    private Account currentAccount;
    private long accountId = -1L;
    private boolean autoPickUpload = false;
    private boolean gatewayRetryScheduled = false;
    private int gatewayRetryCount = 0;
    private boolean credentialsConnected = false;
    private String initialPathExtra = "";
    private int sortMode = SORT_NAME_ASC;

    private final List<JarvisFsClient.FsEntry> allEntries = new ArrayList<>();
    private final List<JarvisFsClient.FsEntry> visibleEntries = new ArrayList<>();
    private EntryAdapter adapter;
    /** 闲置 30 秒自动回收单线程池，退出或空闲时不常驻线程 */
    private final ExecutorService executor = new ThreadPoolExecutor(
            0, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable filterDebounceRunnable = this::applyFilterAndSort;
    private final AtomicLong listRequestSeq = new AtomicLong(0);

    private ActivityResultLauncher<Intent> pickFilesLauncher;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        accountsStore = new AccountsStore(this);
        boolean darkTheme = accountsStore.isDarkTheme();
        AppCompatDelegate.setDefaultNightMode(
                darkTheme ? AppCompatDelegate.MODE_NIGHT_YES : AppCompatDelegate.MODE_NIGHT_NO);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_file_manager);

        tvTitle = findViewById(R.id.tvFmTitle);
        tvChannelBadge = findViewById(R.id.tvFmChannelBadge);
        etBaseUrl = findViewById(R.id.etFmBaseUrl);
        etJwt = findViewById(R.id.etFmJwt);
        etPath = findViewById(R.id.etFmPath);
        etFilter = findViewById(R.id.etFmFilter);
        btnSort = findViewById(R.id.btnFmSort);
        layoutConfig = findViewById(R.id.layoutFmConfig);
        layoutPathEdit = findViewById(R.id.layoutFmPathEdit);
        layoutBreadcrumbs = findViewById(R.id.layoutFmBreadcrumbs);
        hsvBreadcrumbs = findViewById(R.id.hsvFmBreadcrumbs);
        layoutEmpty = findViewById(R.id.layoutFmEmpty);
        tvEmptyTitle = findViewById(R.id.tvFmEmptyTitle);
        tvEmptySub = findViewById(R.id.tvFmEmptySub);
        pbProgress = findViewById(R.id.pbFmProgress);
        tvStatus = findViewById(R.id.tvFmStatus);
        lvEntries = findViewById(R.id.lvFmEntries);

        ImageButton btnBack = findViewById(R.id.btnFmBack);
        TextView btnConfigToggle = findViewById(R.id.btnFmConfigToggle);
        TextView btnDiag = findViewById(R.id.btnFmDiag);
        TextView btnClearConfig = findViewById(R.id.btnFmClearConfig);
        TextView btnSaveConfig = findViewById(R.id.btnFmSaveConfig);
        TextView btnUp = findViewById(R.id.btnFmUp);
        TextView btnEditPath = findViewById(R.id.btnFmEditPath);
        TextView btnGoPath = findViewById(R.id.btnFmGoPath);
        TextView btnRefresh = findViewById(R.id.btnFmRefresh);
        TextView btnUpload = findViewById(R.id.btnFmUpload);

        long passedId = getIntent().getLongExtra(EXTRA_ACCOUNT_ID, -1L);
        if (passedId <= 0) {
            passedId = accountsStore.getCurrentId();
        }
        accountId = passedId;
        for (Account a : accountsStore.all()) {
            if (a.id == accountId) {
                currentAccount = a;
                break;
            }
        }
        if (currentAccount != null) {
            tvTitle.setText("文件管理 · " + currentAccount.name);
        }

        autoPickUpload = getIntent().getBooleanExtra(EXTRA_AUTO_PICK_UPLOAD, false);
        String initialPath = getIntent().getStringExtra(EXTRA_INITIAL_PATH);
        if (initialPath != null && !initialPath.trim().isEmpty()) {
            initialPathExtra = initialPath.trim();
            etPath.setText(initialPathExtra);
        }
        renderBreadcrumbs(etPath.getText().toString().trim());

        adapter = new EntryAdapter();
        lvEntries.setAdapter(adapter);

        loadCredentialsAndConnectAsync(true);

        pickFilesLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() != RESULT_OK || result.getData() == null) return;
                    List<Uri> uris = new ArrayList<>();
                    Intent data = result.getData();
                    if (data.getClipData() != null) {
                        ClipData clip = data.getClipData();
                        for (int i = 0; i < clip.getItemCount(); i++) {
                            uris.add(clip.getItemAt(i).getUri());
                        }
                    } else if (data.getData() != null) {
                        uris.add(data.getData());
                    }
                    if (!uris.isEmpty()) {
                        uploadUris(uris);
                    }
                }
        );

        btnBack.setOnClickListener(v -> finish());
        btnConfigToggle.setOnClickListener(v ->
                layoutConfig.setVisibility(layoutConfig.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
        btnDiag.setOnClickListener(v -> showCaptureDiagnosticsDialog());
        btnClearConfig.setOnClickListener(v -> executor.execute(() -> {
            JarvisSessionStore.clearBlocking(getApplicationContext(), accountId);
            runUiSafe(() -> {
                credentialsConnected = false;
                etBaseUrl.setText("");
                etJwt.setText("");
                allEntries.clear();
                applyFilterAndSort();
                tvChannelBadge.setText("凭据已清空");
                tvStatus.setText("已清空缓存凭据，请返回网页刷新或重新进入 System files 触发自动捕获");
                Toast.makeText(this, "已清空凭据缓存", Toast.LENGTH_SHORT).show();
            });
        }));
        btnSaveConfig.setOnClickListener(v -> {
            String rawBase = etBaseUrl.getText().toString().trim();
            String jwt = etJwt.getText().toString().trim();
            String resolved = JarvisFsClient.jarvisHttpBaseUrl(rawBase);
            if (resolved == null || !JarvisFsClient.isValidFsBaseUrl(resolved)) {
                Toast.makeText(this, "Base URL 必须是 VM 网关地址（不能是 muse.ai / meta.ai）", Toast.LENGTH_LONG).show();
                return;
            }
            String cookie = JarvisSessionStore.getAccountCookie(accountId, resolved);
            if (jwt.isEmpty() && cookie.isEmpty()) {
                Toast.makeText(this, "请填写有效的 https:// 或 wss:// 网关地址及 VM_JWT", Toast.LENGTH_SHORT).show();
                return;
            }
            executor.execute(() -> {
                boolean saved = JarvisSessionStore.saveBlocking(getApplicationContext(), accountId, resolved, jwt);
                if (!saved) {
                    runUiSafe(() -> Toast.makeText(this, "Keystore 加密失败，未保存明文凭据", Toast.LENGTH_LONG).show());
                    return;
                }
                runUiSafe(() -> {
                    etBaseUrl.setText(resolved);
                    credentialsConnected = true;
                    layoutConfig.setVisibility(View.GONE);
                    refreshDirectory();
                });
            });
        });

        btnUp.setOnClickListener(v -> {
            String cur = etPath.getText().toString().trim();
            while (cur.endsWith("/") && cur.length() > 1) cur = cur.substring(0, cur.length() - 1);
            int idx = cur.lastIndexOf('/');
            if (idx > 0) {
                navigateToPath(cur.substring(0, idx));
            }
        });

        btnEditPath.setOnClickListener(v -> {
            boolean show = layoutPathEdit.getVisibility() != View.VISIBLE;
            layoutPathEdit.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) {
                etPath.requestFocus();
                etPath.setSelection(etPath.getText().length());
            }
        });
        btnGoPath.setOnClickListener(v -> {
            layoutPathEdit.setVisibility(View.GONE);
            navigateToPath(etPath.getText().toString().trim());
        });
        etPath.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                layoutPathEdit.setVisibility(View.GONE);
                navigateToPath(etPath.getText().toString().trim());
                return true;
            }
            return false;
        });

        btnRefresh.setOnClickListener(v -> refreshDirectory());

        etFilter.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                mainHandler.removeCallbacks(filterDebounceRunnable);
                mainHandler.postDelayed(filterDebounceRunnable, 120L);
            }
        });

        btnSort.setOnClickListener(v -> {
            sortMode = (sortMode + 1) % 3;
            btnSort.setText(sortMode == SORT_NAME_ASC ? "名称" : sortMode == SORT_SIZE_DESC ? "大小" : "类型");
            applyFilterAndSort();
        });

        btnUpload.setOnClickListener(v -> {
            if (!credentialsConnected && buildClient(etBaseUrl.getText().toString().trim(), etJwt.getText().toString().trim()) == null) {
                layoutConfig.setVisibility(View.VISIBLE);
                Toast.makeText(this, "请先保存账号凭据或返回主页面自动捕获", Toast.LENGTH_SHORT).show();
                return;
            }
            launchFilePicker();
        });

        lvEntries.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= visibleEntries.size()) return;
            JarvisFsClient.FsEntry item = visibleEntries.get(position);
            if (item.isDir) {
                navigateToPath(item.path);
            } else {
                showFileActionsSheet(item);
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!credentialsConnected) {
            loadCredentialsAndConnectAsync(false);
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void navigateToPath(String rawPath) {
        String p = (rawPath == null || rawPath.trim().isEmpty()) ? "workspace/user/files" : rawPath.trim();
        while (p.endsWith("/") && p.length() > 1) p = p.substring(0, p.length() - 1);
        etPath.setText(p);
        renderBreadcrumbs(p);
        refreshDirectory();
    }

    private void renderBreadcrumbs(String path) {
        if (layoutBreadcrumbs == null) return;
        layoutBreadcrumbs.removeAllViews();
        String clean = (path == null || path.trim().isEmpty()) ? "workspace/user/files" : path.trim();
        while (clean.startsWith("/")) clean = clean.substring(1);
        while (clean.endsWith("/") && clean.length() > 1) clean = clean.substring(0, clean.length() - 1);
        String[] segs = clean.split("/");
        StringBuilder acc = new StringBuilder();
        int colorMuted = ContextCompat.getColor(this, R.color.text_muted);
        int colorPrimary = ContextCompat.getColor(this, R.color.text_primary);
        int colorBlue = ContextCompat.getColor(this, R.color.blue);
        for (int i = 0; i < segs.length; i++) {
            String seg = segs[i];
            if (seg.isEmpty()) continue;
            if (acc.length() > 0) acc.append('/');
            acc.append(seg);
            final String target = acc.toString();
            boolean isLast = (i == segs.length - 1);
            if (i > 0) {
                TextView sep = new TextView(this);
                sep.setText("›");
                sep.setTextColor(colorMuted);
                sep.setTextSize(13f);
                sep.setPadding(dp(4), 0, dp(4), 0);
                layoutBreadcrumbs.addView(sep);
            }
            TextView chip = new TextView(this);
            chip.setText(seg);
            chip.setTextSize(12.5f);
            chip.setPadding(dp(8), dp(4), dp(8), dp(4));
            if (isLast) {
                chip.setTextColor(colorBlue);
                chip.setTypeface(null, android.graphics.Typeface.BOLD);
                chip.setBackground(ContextCompat.getDrawable(this, R.drawable.bg_pill_btn_muted));
            } else {
                chip.setTextColor(colorPrimary);
            }
            chip.setOnClickListener(v -> {
                if (!isLast) navigateToPath(target);
            });
            layoutBreadcrumbs.addView(chip);
        }
        if (hsvBreadcrumbs != null) {
            hsvBreadcrumbs.post(() -> hsvBreadcrumbs.fullScroll(View.FOCUS_RIGHT));
        }
    }

    private void applyFilterAndSort() {
        String q = etFilter != null ? etFilter.getText().toString().trim().toLowerCase(Locale.ROOT) : "";
        visibleEntries.clear();
        for (JarvisFsClient.FsEntry e : allEntries) {
            if (!q.isEmpty() && !e.name.toLowerCase(Locale.ROOT).contains(q)) continue;
            visibleEntries.add(e);
        }
        Collections.sort(visibleEntries, (a, b) -> {
            if (a.isDir != b.isDir) return a.isDir ? -1 : 1;
            if (sortMode == SORT_SIZE_DESC) {
                int cmp = Long.compare(b.size, a.size);
                if (cmp != 0) return cmp;
            } else if (sortMode == SORT_TYPE_ASC) {
                int cmp = extensionOf(a.name).compareToIgnoreCase(extensionOf(b.name));
                if (cmp != 0) return cmp;
            }
            return a.name.compareToIgnoreCase(b.name);
        });
        adapter.notifyDataSetChanged();
        if (layoutEmpty != null) {
            boolean empty = visibleEntries.isEmpty();
            layoutEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
            if (empty) {
                if (!q.isEmpty()) {
                    tvEmptyTitle.setText("未找到匹配文件");
                    tvEmptySub.setText("尝试清空上方搜索关键词");
                } else if (!credentialsConnected) {
                    tvEmptyTitle.setText("尚未连接 VM 文件通道");
                    tvEmptySub.setText("请在网页打开对话或 System files 自动捕获，或点右上角「账号凭据」配置");
                } else {
                    tvEmptyTitle.setText("当前目录为空");
                    tvEmptySub.setText("点击上方「⬆ 上传」按钮添加文件到此目录");
                }
            }
        }
    }

    private void loadCredentialsAndConnectAsync(boolean cleanupTemp) {
        executor.execute(() -> {
            if (cleanupTemp) {
                cleanupStaleTempUploads();
            }
            JarvisSessionStore.Credentials creds = JarvisSessionStore.loadBlocking(getApplicationContext(), accountId);
            String effectiveBase = creds.hasValidBaseUrl() ? creds.baseUrl : "https://muse.ai/";
            String accountCookie = JarvisSessionStore.getAccountCookie(accountId, effectiveBase);
            boolean canAutoConnect = creds.isReady()
                    || (creds.hasValidBaseUrl() && !accountCookie.isEmpty());
            if (canAutoConnect) gatewayRetryCount = 0;
            JarvisSessionStore.CaptureDiag diag = JarvisSessionStore.getDiagnostics(accountId);
            runUiSafe(() -> {
                if (initialPathExtra.isEmpty() && !creds.lastDir.isEmpty()) {
                    etPath.setText(creds.lastDir);
                    renderBreadcrumbs(creds.lastDir);
                }
                if (canAutoConnect) {
                    credentialsConnected = true;
                    etBaseUrl.setText(creds.baseUrl);
                    etJwt.setText(creds.jwt);
                    layoutConfig.setVisibility(View.GONE);
                    tvChannelBadge.setText(!creds.vmHost.isEmpty() ? "原生 Noise 优先 · 已就绪" : "HTTP 通道 · 已就绪");
                    refreshDirectory();
                    if (autoPickUpload) {
                        autoPickUpload = false;
                        launchFilePicker();
                    }
                } else {
                    credentialsConnected = false;
                    etBaseUrl.setText(creds.hasValidBaseUrl() ? creds.baseUrl : "");
                    if (!creds.jwt.isEmpty()) etJwt.setText(creds.jwt);
                    layoutConfig.setVisibility(View.VISIBLE);
                    tvChannelBadge.setText("等待捕获凭据");
                    StringBuilder status = new StringBuilder();
                    boolean baseInvalid = creds.hasBaseUrl() && !creds.hasValidBaseUrl();
                    status.append("未捕获完整凭据（网关: ")
                            .append(creds.hasValidBaseUrl() ? "已就绪"
                                    : (baseInvalid ? "无效" : "未捕获"))
                            .append(" · JWT: ")
                            .append(!creds.jwt.isEmpty() ? "已捕获" : "未捕获")
                            .append(" · Cookie: ")
                            .append(!accountCookie.isEmpty() ? "已就绪" : "无")
                            .append("）");
                    if (diag != null && !diag.lastObservedUrl.isEmpty()) {
                        status.append(" · 最近: ").append(diag.lastSource);
                    }
                    tvStatus.setText(status.toString());
                    applyFilterAndSort();
                    if (!canAutoConnect && !gatewayRetryScheduled && gatewayRetryCount < 3) {
                        gatewayRetryScheduled = true;
                        gatewayRetryCount++;
                        tvStatus.postDelayed(() -> {
                            gatewayRetryScheduled = false;
                            if (!credentialsConnected && !isFinishing() && !isDestroyed()) {
                                loadCredentialsAndConnectAsync(false);
                            }
                        }, 2000L);
                    }
                }
            });
        });
    }

    private void showCaptureDiagnosticsDialog() {
        if (isFinishing() || isDestroyed()) return;
        executor.execute(() -> {
            JarvisSessionStore.Credentials creds = JarvisSessionStore.loadBlocking(getApplicationContext(), accountId);
            String museCookie = JarvisSessionStore.getAccountCookie(accountId, "https://muse.ai/");
            JarvisSessionStore.CaptureDiag diag = JarvisSessionStore.getDiagnostics(accountId);
            String traces = JarvisSessionStore.getTraceSummary(accountId);
            StringBuilder report = new StringBuilder();
            report.append("AccountId: ").append(accountId).append('\n');
            report.append("Saved Base URL: ").append(creds.baseUrl.isEmpty() ? "(空)" : creds.baseUrl)
                    .append(creds.hasBaseUrl() && !creds.hasValidBaseUrl() ? " [无效]" : "").append('\n');
            report.append("Saved VM_JWT: ").append(creds.jwt.isEmpty()
                    ? "(空)" : ("已捕获(len=" + creds.jwt.length() + ", prefix=" + creds.jwt.substring(0, Math.min(8, creds.jwt.length())) + "…)")).append('\n');
            report.append("muse.ai Cookie 键名: ").append(JarvisSessionStore.describeCookieNames(museCookie)).append('\n');
            if (diag != null) {
                report.append("Last Capture: ").append(diag.lastSource).append(" -> ").append(diag.lastObservedUrl).append('\n');
            }
            report.append("\n--- 最近观测轨迹 (最新在上) ---\n").append(traces);
            final String text = report.toString();
            runUiSafe(() -> showThemedTextSheet("Jarvis 抓包与凭据诊断", text, "一键复制"));
        });
    }

    private void runUiSafe(Runnable r) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            r.run();
        });
    }

    private void cleanupStaleTempUploads() {
        File cacheDir = getCacheDir();
        if (cacheDir == null || !cacheDir.isDirectory()) return;
        File[] files = cacheDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f != null && f.isFile() && f.getName().startsWith("fm_up_")) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    private JarvisFsClient buildClient(String rawBase, String jwt) {
        String resolved = JarvisFsClient.jarvisHttpBaseUrl(rawBase);
        if (resolved == null || !JarvisFsClient.isValidFsBaseUrl(resolved)) return null;
        String cookie = JarvisSessionStore.getAccountCookie(accountId, resolved);
        if ((jwt == null || jwt.isEmpty()) && cookie.isEmpty()) return null;
        String rawProxy = currentAccount != null ? currentAccount.proxy : null;
        String ua = resolveAccountUserAgent();
        String lang = currentAccount != null ? currentAccount.fpLanguage : "";
        return new JarvisFsClient(resolved, jwt == null ? "" : jwt, rawProxy, cookie, ua, lang, 600_000);
    }

    /** 必须在后台线程调用（含 SharedPreferences + Keystore 解密）。 */
    private HatchNativeChannel buildNativeClientBg() {
        try {
            JarvisSessionStore.Credentials creds = JarvisSessionStore.loadBlocking(getApplicationContext(), accountId);
            String noiseAuth = JarvisSessionStore.getNoiseAuthToken(getApplicationContext(), accountId);
            if (noiseAuth == null || noiseAuth.isEmpty()) noiseAuth = creds.jwt;
            if (noiseAuth == null || noiseAuth.isEmpty() || creds.vmHost.isEmpty()) return null;
            String base = creds.hasValidBaseUrl() ? creds.baseUrl : "https://hatch.metaaivm.com/";
            String cookie = JarvisSessionStore.getAccountCookie(accountId, base);
            String rawProxy = (currentAccount != null && currentAccount.proxy != null) ? currentAccount.proxy.trim() : "";
            String lang = currentAccount != null ? currentAccount.fpLanguage : "";
            HatchNativeChannel nc = new HatchNativeChannel(
                    base, creds.vmHost, noiseAuth, cookie, resolveAccountUserAgent(),
                    JarvisSessionStore.getVmId(getApplicationContext(), accountId),
                    JarvisSessionStore.getNotaryToken(getApplicationContext(), accountId),
                    rawProxy, lang);
            return nc.isConfigured() ? nc : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private String resolveAccountUserAgent() {
        try {
            String baseUa = android.webkit.WebSettings.getDefaultUserAgent(this);
            if (baseUa != null) {
                baseUa = baseUa.replace("; wv", "").replaceAll("\\s*Version/[\\d.]+", "");
            }
            boolean fpOn = accountsStore != null && accountsStore.isFingerprintIsolationEnabled();
            if (currentAccount != null && fpOn) {
                String hostGpu = FingerprintProfile.detectHostGpuFamily(
                        android.os.Build.HARDWARE + " " + android.os.Build.BOARD);
                FingerprintProfile fp = FingerprintProfile.resolve(
                        currentAccount.id,
                        currentAccount.fpSeed,
                        baseUa,
                        currentAccount.fpTimezone,
                        currentAccount.fpLanguage,
                        true,
                        hostGpu,
                        currentAccount.fpDeviceModel);
                if (fp != null && fp.userAgent != null && !fp.userAgent.isEmpty()) {
                    return fp.userAgent;
                }
            }
            if (baseUa != null && !baseUa.trim().isEmpty()) {
                return baseUa.trim();
            }
        } catch (Throwable ignored) {
        }
        return JarvisFsClient.DEFAULT_USER_AGENT;
    }

    /** 允许中文等 Unicode 重命名，拒绝路径分隔符、路径穿越、控制字符与非法名称。 */
    static String sanitizeRenameFilename(String rawName) {
        if (rawName == null) return "";
        String trimmed = rawName.trim();
        if (trimmed.contains("/") || trimmed.contains("\\")) return "";
        String s = trimmed.replaceAll("[\\p{Cntrl}]", "");
        if (s.isEmpty() || ".".equals(s) || "..".equals(s) || s.contains("..")) return "";
        if (s.length() > 160) s = s.substring(0, 160);
        return s;
    }

    private void refreshDirectory() {
        final String rawBase = etBaseUrl.getText().toString().trim();
        final String jwt = etJwt.getText().toString().trim();
        String path = etPath.getText().toString().trim();
        if (path.isEmpty()) path = JarvisFsClient.UPLOAD_PATH_PREFIX;
        final String targetPath = path;
        renderBreadcrumbs(targetPath);
        final long reqId = listRequestSeq.incrementAndGet();
        tvStatus.setText("正在加载: " + targetPath);

        executor.execute(() -> {
            JarvisFsClient client = buildClient(rawBase, jwt);
            HatchNativeChannel nativeClient = buildNativeClientBg();
            if (client == null && nativeClient == null) {
                runUiSafe(() -> tvStatus.setText("未配置有效凭据"));
                return;
            }
            JarvisFsClient.ListResult res = null;
            String usedChannel = "";
            if (nativeClient != null) {
                res = nativeClient.listDirectory(targetPath, null);
                if (res.ok) usedChannel = "Noise 隧道";
                JarvisSessionStore.recordTrace(accountId, res.ok ? "NATIVE_FS_LIST_OK" : "NATIVE_FS_LIST_ERR",
                        (res.ok ? "ok " : "fail ") + (res.message == null ? "" : res.message)
                                + " vmHost=" + nativeClient.vmHost() + " path=" + targetPath);
            }
            if ((res == null || !res.ok) && client != null) {
                JarvisFsClient.ListResult webRes = client.listDirectory(targetPath, null);
                JarvisSessionStore.recordTrace(accountId, webRes.ok ? "FS_LIST_OK" : "FS_LIST_ERR",
                        (webRes.ok ? "ok " : "fail ") + (webRes.message == null ? "" : webRes.message)
                                + " path=" + targetPath);
                if (webRes.ok) {
                    res = webRes;
                    usedChannel = "HTTP 直连";
                } else if (res != null) {
                    res = new JarvisFsClient.ListResult(false, targetPath, new ArrayList<>(),
                            res.message + "；HTTP: " + webRes.message);
                } else {
                    res = webRes;
                }
            }
            if (res == null) {
                res = new JarvisFsClient.ListResult(false, targetPath, new ArrayList<>(), "无可用通道");
            }
            final JarvisFsClient.ListResult finalRes = res;
            final String finalChannel = usedChannel;
            runUiSafe(() -> {
                if (reqId != listRequestSeq.get()) return;
                if (finalRes.ok) {
                    allEntries.clear();
                    allEntries.addAll(finalRes.entries);
                    applyFilterAndSort();
                    if (!finalChannel.isEmpty()) {
                        tvChannelBadge.setText(finalChannel + " · 已连接");
                    }
                    tvStatus.setText("共 " + allEntries.size() + " 项");
                } else {
                    String authTag = (!etJwt.getText().toString().trim().isEmpty() ? "JWT" : "仅Cookie");
                    tvChannelBadge.setText("连接异常 (" + authTag + ")");
                    tvStatus.setText("加载失败: " + finalRes.message);
                    if (finalRes.message != null && (finalRes.message.contains("HTTP 401") || finalRes.message.contains("HTTP 403"))) {
                        layoutConfig.setVisibility(View.VISIBLE);
                    }
                }
            });
        });
    }

    private void uploadUris(List<Uri> uris) {
        final String rawBase = etBaseUrl.getText().toString().trim();
        final String jwt = etJwt.getText().toString().trim();
        String currentDir = etPath.getText().toString().trim();
        if (currentDir.isEmpty()) currentDir = JarvisFsClient.UPLOAD_PATH_PREFIX;
        if (!currentDir.endsWith("/")) currentDir += "/";
        final String dirPrefix = currentDir;

        pbProgress.setVisibility(View.VISIBLE);
        pbProgress.setIndeterminate(false);
        pbProgress.setProgress(0);

        executor.execute(() -> {
            JarvisFsClient client = buildClient(rawBase, jwt);
            HatchNativeChannel nativeClient = buildNativeClientBg();
            if (client == null && nativeClient == null) {
                runUiSafe(() -> {
                    pbProgress.setVisibility(View.GONE);
                    tvStatus.setText("未配置有效凭据");
                });
                return;
            }
            int okCount = 0;
            int total = uris.size();
            long maxBytes = AttachmentStagingHelper.DEFAULT_MAX_FILE_BYTES;
            String lastUploadedPath = null;
            for (int i = 0; i < total; i++) {
                if (isFinishing() || isDestroyed()) break;
                Uri uri = uris.get(i);
                FileMeta meta = queryFileMeta(uri);
                String safeName = JarvisFsClient.sanitizeFilename(meta.name);
                final int idx = i + 1;
                final long startMs = SystemClock.uptimeMillis();
                try {
                    if (meta.size > maxBytes) {
                        throw new AttachmentStagingHelper.AttachmentTooLargeException(maxBytes);
                    }
                    if (meta.size == 0) {
                        throw new AttachmentStagingHelper.EmptyAttachmentException();
                    }
                    String remotePath = dirPrefix + safeName;
                    final long[] lastUpdateMs = {0L};
                    final int[] lastPct = {-1};
                    final String[] activeChannel = {nativeClient != null ? "Noise" : "HTTP"};
                    JarvisFsClient.ProgressCallback progressCb = (sent, all) -> {
                        int pct = all > 0 ? (int) ((sent * 100L) / all) : 0;
                        long now = SystemClock.uptimeMillis();
                        if (pct != lastPct[0] && (now - lastUpdateMs[0] >= PROGRESS_THROTTLE_MS || pct == 100)) {
                            lastUpdateMs[0] = now;
                            lastPct[0] = pct;
                            long elapsedMs = Math.max(1L, now - startMs);
                            String speed = formatSize((sent * 1000L) / elapsedMs) + "/s";
                            String ch = activeChannel[0];
                            runUiSafe(() -> {
                                pbProgress.setProgress(pct);
                                tvStatus.setText(String.format(Locale.US,
                                        "[%s] 上传 (%d/%d): %s · %d%% (%s)", ch, idx, total, safeName, pct, speed));
                            });
                        }
                    };
                    JarvisFsClient.WriteResult wr = null;
                    if (nativeClient != null) {
                        File stagedNative = null;
                        try {
                            File uploadDir = new File(getCacheDir(), AttachmentStagingHelper.UPLOAD_DIR);
                            try (InputStream nin = AttachmentStagingHelper.openUriInputStream(getContentResolver(), uri)) {
                                if (nin == null) throw new IOException("无法读取文件");
                                stagedNative = AttachmentStagingHelper.stageStream(nin, uploadDir, meta.name, maxBytes, null);
                            }
                            wr = nativeClient.uploadFile(stagedNative, remotePath, true, false, null, progressCb);
                            JarvisSessionStore.recordTrace(accountId, wr.ok ? "NATIVE_UP_OK" : "NATIVE_UP_ERR",
                                    (wr.ok ? "ok " : "fail ") + remotePath + " "
                                            + (wr.message == null ? "" : wr.message));
                        } catch (AttachmentStagingHelper.AttachmentTooLargeException | AttachmentStagingHelper.EmptyAttachmentException fatal) {
                            // 超限/空文件直接抛出，绝不吞异常回退 HTTP 重复暂存
                            throw fatal;
                        } catch (Exception ne) {
                            JarvisSessionStore.recordTrace(accountId, "NATIVE_UP_ERR",
                                    "exception " + (ne.getMessage() == null ? ne.toString() : ne.getMessage()));
                        } finally {
                            if (stagedNative != null && stagedNative.exists()) {
                                //noinspection ResultOfMethodCallIgnored
                                stagedNative.delete();
                            }
                        }
                    }
                    if ((wr == null || !wr.ok) && client != null && meta.size > 0) {
                        activeChannel[0] = "HTTP";
                        try (InputStream in = AttachmentStagingHelper.openUriInputStream(getContentResolver(), uri)) {
                            if (in == null) throw new IOException("无法读取文件");
                            wr = client.uploadStream(in, meta.size, safeName, remotePath, null, true, false, null, progressCb);
                        }
                    }
                    if ((wr == null || (!wr.ok && "transport".equals(wr.code))) && client != null) {
                        activeChannel[0] = "HTTP";
                        File stagedFile = null;
                        try {
                            File uploadDir = new File(getCacheDir(), AttachmentStagingHelper.UPLOAD_DIR);
                            try (InputStream in = AttachmentStagingHelper.openUriInputStream(getContentResolver(), uri)) {
                                if (in == null) throw new IOException("无法读取文件");
                                stagedFile = AttachmentStagingHelper.stageStream(in, uploadDir, meta.name, maxBytes, null);
                            }
                            lastPct[0] = -1;
                            wr = client.uploadFile(stagedFile, remotePath, null, true, false, null, progressCb);
                        } finally {
                            if (stagedFile != null && stagedFile.exists()) {
                                //noinspection ResultOfMethodCallIgnored
                                stagedFile.delete();
                            }
                        }
                    }
                    if (wr != null && wr.ok) {
                        okCount++;
                        lastUploadedPath = wr.path;
                    } else {
                        String errMsg = wr != null ? wr.message : "上传失败";
                        runUiSafe(() -> Toast.makeText(this, "上传失败: " + errMsg, Toast.LENGTH_SHORT).show());
                    }
                } catch (AttachmentStagingHelper.AttachmentTooLargeException e) {
                    runUiSafe(() -> Toast.makeText(this, "文件超过上限 (" + formatSize(maxBytes) + ")，已跳过", Toast.LENGTH_SHORT).show());
                } catch (AttachmentStagingHelper.EmptyAttachmentException e) {
                    runUiSafe(() -> Toast.makeText(this, "空文件已跳过", Toast.LENGTH_SHORT).show());
                } catch (Exception e) {
                    String errMsg = e.getMessage();
                    runUiSafe(() -> Toast.makeText(this, "上传异常: " + errMsg, Toast.LENGTH_SHORT).show());
                }
            }
            final int finalOk = okCount;
            final String finalLastPath = lastUploadedPath;
            runUiSafe(() -> {
                pbProgress.setVisibility(View.GONE);
                tvStatus.setText(String.format(Locale.US, "上传完成: %d/%d 成功", finalOk, total));
                if (finalLastPath != null) {
                    copyToClipboard(finalLastPath);
                }
                refreshDirectory();
            });
        });
    }

    // ---------------- 应用风格底部圆角 Sheet 弹窗 ---------------- //

    private void showFileActionsSheet(JarvisFsClient.FsEntry entry) {
        if (isFinishing() || isDestroyed()) return;
        LinearLayout sheet = buildBottomSheetContainer(entry.name, formatSize(entry.size) + "  •  " + entry.path);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(ContextCompat.getDrawable(this, R.drawable.bg_card));
        card.setPadding(0, dp(4), 0, dp(4));

        Dialog dlg = createBottomSheetDialog(sheet);
        addSheetAction(card, "下载到系统下载目录", false, () -> { dlg.dismiss(); downloadEntry(entry); });
        addSheetAction(card, "生成 chat.stream 帧", false, () -> { dlg.dismiss(); promptChatStreamFrame(entry); });
        addSheetAction(card, "复制远程路径", false, () -> { dlg.dismiss(); copyToClipboard(entry.path); });
        addSheetAction(card, "重命名", false, () -> { dlg.dismiss(); promptRename(entry); });
        addSheetAction(card, "删除文件", true, () -> { dlg.dismiss(); confirmDelete(entry); });

        sheet.addView(card);
        sheet.addView(buildSheetCancelBtn(dlg));
        dlg.show();
    }

    private void promptChatStreamFrame(JarvisFsClient.FsEntry entry) {
        if (isFinishing() || isDestroyed()) return;
        LinearLayout sheet = buildBottomSheetContainer("生成 chat.stream 帧", entry.name);
        EditText input = buildThemedInput("输入附带对话内容（可留空）");
        sheet.addView(input);

        Dialog dlg = createBottomSheetDialog(sheet);
        sheet.addView(buildSheetFooter(dlg, "生成", true, () -> {
            String text = input.getText().toString().trim();
            List<JarvisFsClient.AttachmentResult> list = new ArrayList<>();
            list.add(new JarvisFsClient.AttachmentResult(entry.path, "application/octet-stream", entry.name, entry.size));
            String acceptLang = currentAccount != null ? currentAccount.fpLanguage : null;
            String frameJson = JarvisFsClient.buildChatStreamFrame(text, list, null, null, acceptLang);
            dlg.dismiss();
            showThemedTextSheet("chat.stream 帧 JSON", frameJson, "复制 JSON");
        }));
        dlg.show();
    }

    private void promptRename(JarvisFsClient.FsEntry entry) {
        if (isFinishing() || isDestroyed()) return;
        LinearLayout sheet = buildBottomSheetContainer("重命名文件", entry.path);
        EditText input = buildThemedInput("输入新文件名");
        input.setText(entry.name);
        input.setSelection(entry.name.length());
        sheet.addView(input);

        Dialog dlg = createBottomSheetDialog(sheet);
        sheet.addView(buildSheetFooter(dlg, "确认重命名", true, () -> {
            String newName = sanitizeRenameFilename(input.getText().toString());
            if (newName.isEmpty()) {
                Toast.makeText(this, "文件名无效，不能包含路径分隔符或 ..", Toast.LENGTH_SHORT).show();
                return;
            }
            int slash = entry.path.lastIndexOf('/');
            String destPath = (slash >= 0 ? entry.path.substring(0, slash + 1) : "") + newName;
            final String rawBase = etBaseUrl.getText().toString().trim();
            final String jwt = etJwt.getText().toString().trim();
            dlg.dismiss();
            executor.execute(() -> {
                HatchNativeChannel nativeClient = buildNativeClientBg();
                JarvisFsClient client = buildClient(rawBase, jwt);
                JarvisFsClient.WriteResult r = null;
                if (nativeClient != null) {
                    r = nativeClient.rename(entry.path, destPath, false);
                }
                if ((r == null || !r.ok) && client != null) {
                    r = client.rename(entry.path, destPath, false);
                }
                final JarvisFsClient.WriteResult finalR = r != null ? r
                        : new JarvisFsClient.WriteResult(false, null, 0, "无可用通道", "no_channel", 0);
                runUiSafe(() -> {
                    tvStatus.setText(finalR.ok ? "重命名成功" : ("重命名失败: " + finalR.message));
                    if (finalR.ok) refreshDirectory();
                });
            });
        }));
        dlg.show();
    }

    private void confirmDelete(JarvisFsClient.FsEntry entry) {
        if (isFinishing() || isDestroyed()) return;
        LinearLayout sheet = buildBottomSheetContainer("确认删除", "删除后不可恢复：" + entry.path);
        Dialog dlg = createBottomSheetDialog(sheet);
        sheet.addView(buildSheetFooter(dlg, "确认删除", false, () -> {
            final String rawBase = etBaseUrl.getText().toString().trim();
            final String jwt = etJwt.getText().toString().trim();
            dlg.dismiss();
            executor.execute(() -> {
                HatchNativeChannel nativeClient = buildNativeClientBg();
                JarvisFsClient client = buildClient(rawBase, jwt);
                JarvisFsClient.WriteResult r = null;
                if (nativeClient != null) {
                    r = nativeClient.deleteFile(entry.path, false);
                }
                if ((r == null || !r.ok) && client != null) {
                    r = client.deleteFile(entry.path, false);
                }
                final JarvisFsClient.WriteResult finalR = r != null ? r
                        : new JarvisFsClient.WriteResult(false, null, 0, "无可用通道", "no_channel", 0);
                runUiSafe(() -> {
                    tvStatus.setText(finalR.ok ? "已删除" : ("删除失败: " + finalR.message));
                    if (finalR.ok) refreshDirectory();
                });
            });
        }));
        dlg.show();
    }

    private void showThemedTextSheet(String title, String body, String copyLabel) {
        if (isFinishing() || isDestroyed()) return;
        LinearLayout sheet = buildBottomSheetContainer(title, null);
        ScrollView sv = new ScrollView(this);
        sv.setBackground(ContextCompat.getDrawable(this, R.drawable.bg_card));
        TextView tv = new TextView(this);
        tv.setText(body);
        tv.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        tv.setTextSize(12f);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(12), dp(10), dp(12), dp(10));
        sv.addView(tv);
        sheet.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320)));

        Dialog dlg = createBottomSheetDialog(sheet);
        sheet.addView(buildSheetFooter(dlg, copyLabel, true, () -> {
            copyToClipboard(body);
            dlg.dismiss();
        }));
        dlg.show();
    }

    private LinearLayout buildBottomSheetContainer(String title, String subtitle) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(ContextCompat.getDrawable(this, R.drawable.bg_sheet_surface));
        root.setPadding(dp(16), dp(10), dp(16), dp(18));

        View handle = new View(this);
        handle.setBackground(ContextCompat.getDrawable(this, R.drawable.bg_sheet_handle));
        handle.setAlpha(0.65f);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(dp(36), dp(4));
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = dp(12);
        root.addView(handle, hlp);

        TextView tvT = new TextView(this);
        tvT.setText(title);
        tvT.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        tvT.setTextSize(15.5f);
        tvT.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(tvT);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView tvS = new TextView(this);
            tvS.setText(subtitle);
            tvS.setTextColor(ContextCompat.getColor(this, R.color.text_muted));
            tvS.setTextSize(12f);
            tvS.setPadding(0, dp(3), 0, dp(10));
            root.addView(tvS);
        } else {
            tvT.setPadding(0, 0, 0, dp(10));
        }
        return root;
    }

    private void addSheetAction(LinearLayout card, String label, boolean destructive, Runnable onClick) {
        if (card.getChildCount() > 0) {
            View div = new View(this);
            div.setBackgroundColor(ContextCompat.getColor(this, R.color.line));
            card.addView(div, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        }
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(14.5f);
        tv.setTextColor(ContextCompat.getColor(this, destructive ? R.color.del_btn_bg : R.color.text_primary));
        tv.setPadding(dp(14), dp(13), dp(14), dp(13));
        tv.setOnClickListener(v -> onClick.run());
        card.addView(tv);
    }

    private TextView buildSheetCancelBtn(Dialog dlg) {
        TextView cancel = new TextView(this);
        cancel.setText(R.string.btn_cancel);
        cancel.setGravity(Gravity.CENTER);
        cancel.setTextSize(14.5f);
        cancel.setTypeface(null, android.graphics.Typeface.BOLD);
        cancel.setTextColor(ContextCompat.getColor(this, R.color.text_muted));
        cancel.setBackground(ContextCompat.getDrawable(this, R.drawable.bg_card));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        lp.topMargin = dp(10);
        cancel.setLayoutParams(lp);
        cancel.setOnClickListener(v -> dlg.dismiss());
        return cancel;
    }

    private LinearLayout buildSheetFooter(Dialog dlg, String okText, boolean primary, Runnable onOk) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(12), 0, 0);

        TextView cancel = new TextView(this);
        cancel.setText(R.string.btn_cancel);
        cancel.setGravity(Gravity.CENTER);
        cancel.setTextSize(13.5f);
        cancel.setTypeface(null, android.graphics.Typeface.BOLD);
        cancel.setTextColor(ContextCompat.getColor(this, R.color.btn_gray_text));
        cancel.setBackground(ContextCompat.getDrawable(this, R.drawable.bg_pill_btn_muted));
        cancel.setOnClickListener(v -> dlg.dismiss());
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, dp(42), 1f);
        clp.rightMargin = dp(8);
        row.addView(cancel, clp);

        TextView ok = new TextView(this);
        ok.setText(okText);
        ok.setGravity(Gravity.CENTER);
        ok.setTextSize(13.5f);
        ok.setTypeface(null, android.graphics.Typeface.BOLD);
        ok.setTextColor(Color.WHITE);
        ok.setBackground(ContextCompat.getDrawable(this,
                primary ? R.drawable.bg_pill_btn_primary : R.drawable.bg_delbtn_ok));
        ok.setOnClickListener(v -> onOk.run());
        row.addView(ok, new LinearLayout.LayoutParams(0, dp(42), 1f));
        return row;
    }

    private EditText buildThemedInput(String hint) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setSingleLine(true);
        et.setBackground(ContextCompat.getDrawable(this, R.drawable.bg_input));
        et.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        et.setHintTextColor(ContextCompat.getColor(this, R.color.text_dim));
        et.setTextSize(13.5f);
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        return et;
    }

    private Dialog createBottomSheetDialog(View content) {
        Dialog dlg = new Dialog(this);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dlg.setContentView(content);
        dlg.setCancelable(true);
        dlg.setCanceledOnTouchOutside(true);
        Window win = dlg.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            win.setGravity(Gravity.BOTTOM);
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        return dlg;
    }

    private void downloadEntry(JarvisFsClient.FsEntry entry) {
        final String rawBase = etBaseUrl.getText().toString().trim();
        final String jwt = etJwt.getText().toString().trim();
        String safeFileName = sanitizeRenameFilename(entry.name);
        if (safeFileName.isEmpty()) safeFileName = JarvisFsClient.sanitizeFilename(entry.name);
        final String finalFileName = safeFileName;
        String customTreeUri = accountsStore != null ? accountsStore.getDownloadTreeUri() : "";

        pbProgress.setVisibility(View.VISIBLE);
        pbProgress.setIndeterminate(false);
        pbProgress.setProgress(0);
        tvStatus.setText("准备下载: " + finalFileName);

        executor.execute(() -> {
            HatchNativeChannel nativeClient = buildNativeClientBg();
            JarvisFsClient client = buildClient(rawBase, jwt);
            if (nativeClient == null && client == null) {
                runUiSafe(() -> {
                    pbProgress.setVisibility(View.GONE);
                    Toast.makeText(this, "当前未配置可用的下载通道", Toast.LENGTH_SHORT).show();
                });
                return;
            }
            MediaDownloadHelper.PendingMedia pending = null;
            try {
                MediaDownloadHelper.Destination dest = MediaDownloadHelper.resolveDestination(
                        "https://jarvis.local/" + finalFileName, null, "application/octet-stream", finalFileName);
                pending = MediaDownloadHelper.openPendingDownload(getApplicationContext(), dest, customTreeUri);

                final long[] lastUpdateMs = {0L};
                final int[] lastPct = {-1};
                JarvisFsClient.ProgressCallback dlProgress = (recv, total) -> {
                    long now = SystemClock.uptimeMillis();
                    if (total > 0) {
                        int pct = (int) ((recv * 100L) / total);
                        if (pct != lastPct[0] && (now - lastUpdateMs[0] >= PROGRESS_THROTTLE_MS || pct == 100)) {
                            lastUpdateMs[0] = now;
                            lastPct[0] = pct;
                            runUiSafe(() -> {
                                pbProgress.setIndeterminate(false);
                                pbProgress.setProgress(pct);
                                tvStatus.setText("下载中: " + finalFileName + " (" + pct + "%)");
                            });
                        }
                    } else if (now - lastUpdateMs[0] >= PROGRESS_THROTTLE_MS) {
                        // 无 Content-Length 时展示不确定进度条与已接收字节数
                        lastUpdateMs[0] = now;
                        runUiSafe(() -> {
                            pbProgress.setIndeterminate(true);
                            tvStatus.setText("下载中: " + finalFileName + " (" + formatSize(recv) + ")");
                        });
                    }
                };

                boolean ok = false;
                if (nativeClient != null) {
                    try {
                        ok = nativeClient.downloadToStream(entry.path, pending.out, entry.size, dlProgress);
                    } catch (Exception ignored) {
                        ok = false;
                    }
                }
                if (!ok && client != null) {
                    // Noise 失败时放弃旧 pending 再重新创建 MediaStore 条目走 HTTP，防止半截脏数据
                    pending.abort();
                    pending = MediaDownloadHelper.openPendingDownload(getApplicationContext(), dest, customTreeUri);
                    lastPct[0] = -1;
                    ok = client.downloadToStream(entry.path, pending.out, dlProgress);
                }
                if (ok) {
                    MediaDownloadHelper.SavedMedia saved = pending.commit();
                    pending = null;
                    String savedDesc = saved.destination.relativePath + "/" + saved.destination.fileName;
                    runUiSafe(() -> {
                        pbProgress.setIndeterminate(false);
                        pbProgress.setVisibility(View.GONE);
                        tvStatus.setText("已保存到: " + savedDesc);
                        Toast.makeText(this, "下载完成: " + saved.destination.fileName, Toast.LENGTH_SHORT).show();
                    });
                } else {
                    pending.abort();
                    pending = null;
                    runUiSafe(() -> {
                        pbProgress.setIndeterminate(false);
                        pbProgress.setVisibility(View.GONE);
                        tvStatus.setText("下载失败");
                    });
                }
            } catch (Exception e) {
                if (pending != null) pending.abort();
                String errMsg = e.getMessage();
                runUiSafe(() -> {
                    pbProgress.setIndeterminate(false);
                    pbProgress.setVisibility(View.GONE);
                    tvStatus.setText("下载异常: " + errMsg);
                });
            }
        });
    }

    private void copyToClipboard(String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("path", text));
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
        }
    }

    private void launchFilePicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        pickFilesLauncher.launch(intent);
    }

    // ---------------- ViewHolder 列表适配器 ---------------- //

    private final class EntryAdapter extends BaseAdapter {
        @Override public int getCount() { return visibleEntries.size(); }
        @Override public Object getItem(int position) { return visibleEntries.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Holder h;
            if (convertView == null) {
                convertView = LayoutInflater.from(FileManagerActivity.this)
                        .inflate(R.layout.item_file_manager_entry, parent, false);
                h = new Holder(convertView);
                convertView.setTag(h);
            } else {
                h = (Holder) convertView.getTag();
            }
            JarvisFsClient.FsEntry item = visibleEntries.get(position);
            h.name.setText(item.name);
            if (item.isDir) {
                h.badge.setText("DIR");
                h.badge.setTextColor(ContextCompat.getColor(FileManagerActivity.this, R.color.blue));
                h.meta.setText("文件夹  •  " + item.path);
                h.arrow.setText("›");
            } else {
                String tag = fileBadgeOf(item.name);
                h.badge.setText(tag);
                h.badge.setTextColor(badgeColorOf(tag));
                h.meta.setText(formatSize(item.size) + "  •  " + item.path);
                h.arrow.setText("⋯");
            }
            return convertView;
        }
    }

    private static final class Holder {
        final TextView badge;
        final TextView name;
        final TextView meta;
        final TextView arrow;

        Holder(View v) {
            badge = v.findViewById(R.id.itemFmBadge);
            name = v.findViewById(R.id.itemFmName);
            meta = v.findViewById(R.id.itemFmMeta);
            arrow = v.findViewById(R.id.itemFmArrow);
        }
    }

    private static String extensionOf(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return (dot > 0 && dot < name.length() - 1) ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    private static String fileBadgeOf(String name) {
        String ext = extensionOf(name);
        switch (ext) {
            case "png": case "jpg": case "jpeg": case "webp": case "gif": case "svg": case "heic":
                return "IMG";
            case "mp4": case "mov": case "webm": case "mkv": case "avi":
                return "VID";
            case "mp3": case "wav": case "m4a": case "ogg": case "flac":
                return "AUD";
            case "pdf":
                return "PDF";
            case "zip": case "rar": case "7z": case "tar": case "gz":
                return "ZIP";
            case "java": case "kt": case "py": case "js": case "ts": case "json": case "xml": case "md": case "txt":
                return ext.toUpperCase(Locale.ROOT);
            default:
                return ext.isEmpty() ? "FILE" : (ext.length() <= 4 ? ext.toUpperCase(Locale.ROOT) : "FILE");
        }
    }

    private int badgeColorOf(String tag) {
        if ("IMG".equals(tag) || "AUD".equals(tag)) return ContextCompat.getColor(this, R.color.green);
        if ("PDF".equals(tag) || "ZIP".equals(tag)) return ContextCompat.getColor(this, R.color.del_btn_bg);
        if ("VID".equals(tag)) return ContextCompat.getColor(this, R.color.blue);
        return ContextCompat.getColor(this, R.color.text_muted);
    }

    private static final class FileMeta {
        final String name;
        final long size;

        FileMeta(String name, long size) {
            this.name = name;
            this.size = size;
        }
    }

    private FileMeta queryFileMeta(Uri uri) {
        String name = "upload_" + System.currentTimeMillis();
        long size = -1L;
        try (Cursor c = getContentResolver().query(
                uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idxName = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idxName >= 0 && c.getString(idxName) != null) {
                    name = c.getString(idxName);
                }
                int idxSize = c.getColumnIndex(OpenableColumns.SIZE);
                if (idxSize >= 0 && !c.isNull(idxSize)) {
                    size = c.getLong(idxSize);
                }
            }
        } catch (Exception ignored) {
        }
        if (size <= 0) {
            try (AssetFileDescriptor afd = getContentResolver().openAssetFileDescriptor(uri, "r")) {
                if (afd != null && afd.getLength() > 0) {
                    size = afd.getLength();
                }
            } catch (Exception ignored) {
            }
        }
        return new FileMeta(name, size);
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024 * 1024 * 1024) return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mainHandler.removeCallbacksAndMessages(null);
        executor.shutdownNow();
    }
}
