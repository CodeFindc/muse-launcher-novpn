package com.seekstars.muselauncher;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

public class FileManagerActivity extends AppCompatActivity {

    public static final String EXTRA_ACCOUNT_ID = "account_id";
    public static final String EXTRA_AUTO_PICK_UPLOAD = "auto_pick_upload";
    public static final String EXTRA_INITIAL_PATH = "initial_path";

    private static final long PROGRESS_THROTTLE_MS = 100L;

    private TextView tvTitle;
    private EditText etBaseUrl;
    private EditText etJwt;
    private EditText etPath;
    private LinearLayout layoutConfig;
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

    private final List<JarvisFsClient.FsEntry> entries = new ArrayList<>();
    private ArrayAdapter<JarvisFsClient.FsEntry> adapter;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicLong listRequestSeq = new AtomicLong(0);

    private ActivityResultLauncher<Intent> pickFilesLauncher;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_file_manager);

        tvTitle = findViewById(R.id.tvFmTitle);
        etBaseUrl = findViewById(R.id.etFmBaseUrl);
        etJwt = findViewById(R.id.etFmJwt);
        etPath = findViewById(R.id.etFmPath);
        layoutConfig = findViewById(R.id.layoutFmConfig);
        pbProgress = findViewById(R.id.pbFmProgress);
        tvStatus = findViewById(R.id.tvFmStatus);
        lvEntries = findViewById(R.id.lvFmEntries);

        Button btnBack = findViewById(R.id.btnFmBack);
        Button btnConfigToggle = findViewById(R.id.btnFmConfigToggle);
        Button btnDiag = findViewById(R.id.btnFmDiag);
        Button btnClearConfig = findViewById(R.id.btnFmClearConfig);
        Button btnSaveConfig = findViewById(R.id.btnFmSaveConfig);
        Button btnUp = findViewById(R.id.btnFmUp);
        Button btnRefresh = findViewById(R.id.btnFmRefresh);
        Button btnUpload = findViewById(R.id.btnFmUpload);

        accountsStore = new AccountsStore(this);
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
            tvTitle.setText("Jarvis 文件管理 · " + currentAccount.name);
        }

        autoPickUpload = getIntent().getBooleanExtra(EXTRA_AUTO_PICK_UPLOAD, false);
        String initialPath = getIntent().getStringExtra(EXTRA_INITIAL_PATH);
        if (initialPath != null && !initialPath.trim().isEmpty()) {
            initialPathExtra = initialPath.trim();
            etPath.setText(initialPathExtra);
        }

        // 启动时异步清理历史遗留的临时上传分片，并加载自动捕获/已保存的凭据（支持 Bearer JWT 或账号 Profile Cookie 鉴权）
        loadCredentialsAndConnectAsync(true);

        adapter = new ArrayAdapter<JarvisFsClient.FsEntry>(this, android.R.layout.simple_list_item_2, android.R.id.text1, entries) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View v = super.getView(position, convertView, parent);
                TextView t1 = v.findViewById(android.R.id.text1);
                TextView t2 = v.findViewById(android.R.id.text2);
                JarvisFsClient.FsEntry item = entries.get(position);
                t1.setText((item.isDir ? "[目录] " : "[文件] ") + item.name);
                t1.setTextColor(item.isDir ? 0xFF93C5FD : 0xFFF3F4F6);
                t2.setText(item.isDir ? item.path : (formatSize(item.size) + "  •  " + item.path));
                t2.setTextColor(0xFF9CA3AF);
                return v;
            }
        };
        lvEntries.setAdapter(adapter);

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
        btnClearConfig.setOnClickListener(v -> {
            executor.execute(() -> {
                JarvisSessionStore.clearBlocking(getApplicationContext(), accountId);
                runUiSafe(() -> {
                    credentialsConnected = false;
                    etBaseUrl.setText("");
                    etJwt.setText("");
                    entries.clear();
                    adapter.notifyDataSetChanged();
                    tvStatus.setText("已清空缓存凭据，请返回网页刷新或重新进入 System files 触发自动捕获");
                    Toast.makeText(this, "已清空凭据缓存", Toast.LENGTH_SHORT).show();
                });
            });
        });
        btnSaveConfig.setOnClickListener(v -> {
            String rawBase = etBaseUrl.getText().toString().trim();
            String jwt = etJwt.getText().toString().trim();
            String resolved = JarvisFsClient.jarvisHttpBaseUrl(rawBase);
            if (resolved == null || !JarvisFsClient.isValidFsBaseUrl(resolved)) {
                Toast.makeText(this, "Base URL 必须是 VM 网关地址（不能是 muse.ai / meta.ai），可填 wss://vm-.../gateway/.../ws", Toast.LENGTH_LONG).show();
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
                etPath.setText(cur.substring(0, idx));
                refreshDirectory();
            }
        });

        btnRefresh.setOnClickListener(v -> refreshDirectory());

        btnUpload.setOnClickListener(v -> {
            if (buildClient() == null) {
                layoutConfig.setVisibility(View.VISIBLE);
                Toast.makeText(this, "请先保存账号凭据或返回主页面自动捕获", Toast.LENGTH_SHORT).show();
                return;
            }
            launchFilePicker();
        });

        lvEntries.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= entries.size()) return;
            JarvisFsClient.FsEntry item = entries.get(position);
            if (item.isDir) {
                etPath.setText(item.path);
                refreshDirectory();
            } else {
                showFileActions(item);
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
                }
                if (canAutoConnect) {
                    credentialsConnected = true;
                    etBaseUrl.setText(creds.baseUrl);
                    etJwt.setText(creds.jwt);
                    layoutConfig.setVisibility(View.GONE);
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
                    StringBuilder status = new StringBuilder();
                    boolean baseInvalid = creds.hasBaseUrl() && !creds.hasValidBaseUrl();
                    status.append("未捕获完整凭据（Base URL: ")
                            .append(creds.hasValidBaseUrl() ? "已就绪"
                                    : (baseInvalid ? "无效(" + creds.baseUrl + ")" : "未捕获"))
                            .append(" | VM_JWT: ")
                            .append(!creds.jwt.isEmpty() ? "已捕获" : "未捕获")
                            .append(" | Cookie: ")
                            .append(!accountCookie.isEmpty() ? "已就绪" : "无")
                            .append("）");
                    if (diag != null && !diag.lastObservedUrl.isEmpty()) {
                        status.append(" · 最近观测: ").append(diag.lastSource);
                    }
                    if (baseInvalid) {
                        status.append("。muse.ai / meta.ai 是网页主机，没有 Jarvis /fs 接口，不能作为网关；");
                    }
                    status.append("请刷新对话页或 System files 重新捕获 VM 网关，也可在此填入 wss://vm-.../gateway/.../ws 与 VM_JWT");
                    tvStatus.setText(status.toString());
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
                    .append(creds.hasBaseUrl() && !creds.hasValidBaseUrl() ? "  [无效：muse.ai/meta.ai 不是 VM 文件网关]" : "").append('\n');
            report.append("Saved VM_JWT: ").append(creds.jwt.isEmpty()
                    ? "(空)" : ("已捕获(len=" + creds.jwt.length() + ", prefix=" + creds.jwt.substring(0, Math.min(8, creds.jwt.length())) + "…)")).append('\n');
            report.append("muse.ai Cookie 键名: ").append(JarvisSessionStore.describeCookieNames(museCookie)).append('\n');
            if (diag != null) {
                report.append("Last Capture: ").append(diag.lastSource).append(" -> ").append(diag.lastObservedUrl).append('\n');
            }
            report.append("\n--- 最近观测轨迹 (最新在上) ---\n").append(traces);
            final String text = report.toString();
            runUiSafe(() -> new AlertDialog.Builder(this)
                    .setTitle("Jarvis 抓包与凭据诊断（已脱敏）")
                    .setMessage(text)
                    .setPositiveButton("一键复制", (d, w) -> copyToClipboard(text))
                    .setNegativeButton("关闭", null)
                    .show());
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

    private JarvisFsClient buildClient() {
        String rawBase = etBaseUrl.getText().toString().trim();
        String jwt = etJwt.getText().toString().trim();
        String resolved = JarvisFsClient.jarvisHttpBaseUrl(rawBase);
        if (resolved == null || !JarvisFsClient.isValidFsBaseUrl(resolved)) return null;
        String cookie = JarvisSessionStore.getAccountCookie(accountId, resolved);
        if (jwt.isEmpty() && cookie.isEmpty()) return null;
        String rawProxy = currentAccount != null ? currentAccount.proxy : null;
        String ua = resolveAccountUserAgent();
        return new JarvisFsClient(resolved, jwt, rawProxy, cookie, ua, 600_000);
    }

    /** 原生第二通道（APK /fs/upload + VM_JWT，经 hatch 边缘 + VM Host）；未捕获 VM 主机时返回 null。 */
    private HatchNativeChannel buildNativeClient() {
        try {
            JarvisSessionStore.Credentials creds = JarvisSessionStore.loadBlocking(getApplicationContext(), accountId);
            String noiseAuth = JarvisSessionStore.getNoiseAuthToken(getApplicationContext(), accountId);
            if (noiseAuth == null || noiseAuth.isEmpty()) noiseAuth = creds.jwt;
            if (noiseAuth == null || noiseAuth.isEmpty() || creds.vmHost.isEmpty()) return null;
            String base = creds.hasValidBaseUrl() ? creds.baseUrl : "https://hatch.metaaivm.com/";
            String cookie = JarvisSessionStore.getAccountCookie(accountId, base);
            String rawProxy = (currentAccount != null && currentAccount.proxy != null) ? currentAccount.proxy.trim() : "";
            HatchNativeChannel nc = new HatchNativeChannel(
                    base, creds.vmHost, noiseAuth, cookie, resolveAccountUserAgent(),
                    JarvisSessionStore.getVmId(getApplicationContext(), accountId),
                    JarvisSessionStore.getNotaryToken(getApplicationContext(), accountId),
                    rawProxy);
            return nc.isConfigured() ? nc : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private String resolveAccountUserAgent() {
        try {
            if (currentAccount != null) {
                FingerprintProfile fp = FingerprintProfile.resolve(
                        currentAccount.id,
                        currentAccount.fpSeed,
                        "",
                        currentAccount.fpTimezone,
                        currentAccount.fpLanguage,
                        true,
                        "",
                        currentAccount.fpDeviceModel);
                if (fp != null && fp.userAgent != null && !fp.userAgent.isEmpty()) {
                    return fp.userAgent;
                }
            }
        } catch (Throwable ignored) {
        }
        return JarvisFsClient.DEFAULT_USER_AGENT;
    }

    private void refreshDirectory() {
        JarvisFsClient client = buildClient();
        HatchNativeChannel nativeClient = buildNativeClient();
        if (client == null && nativeClient == null) {
            tvStatus.setText("未配置有效凭据");
            return;
        }
        String path = etPath.getText().toString().trim();
        if (path.isEmpty()) path = JarvisFsClient.UPLOAD_PATH_PREFIX;
        final String targetPath = path;
        final long reqId = listRequestSeq.incrementAndGet();
        tvStatus.setText("正在加载: " + targetPath);

        executor.execute(() -> {
            JarvisFsClient.ListResult res = null;
            if (nativeClient != null) {
                res = nativeClient.listDirectory(targetPath, null);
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
                } else if (res != null) {
                    res = new JarvisFsClient.ListResult(false, targetPath, new ArrayList<>(),
                            res.message + "；网页HTTP: " + webRes.message);
                } else {
                    res = webRes;
                }
            }
            if (res == null) {
                res = new JarvisFsClient.ListResult(false, targetPath, new ArrayList<>(), "无可用通道");
            }
            final JarvisFsClient.ListResult finalRes = res;
            runUiSafe(() -> {
                if (reqId != listRequestSeq.get()) return;
                if (finalRes.ok) {
                    entries.clear();
                    entries.addAll(finalRes.entries);
                    adapter.notifyDataSetChanged();
                    tvStatus.setText("目录 " + targetPath + "（共 " + entries.size() + " 项）");
                } else {
                    String authTag = (!etJwt.getText().toString().trim().isEmpty() ? "JWT" : "仅Cookie");
                    String curBase = etBaseUrl.getText().toString().trim();
                    tvStatus.setText("加载失败 (" + authTag + " | " + curBase + "): " + finalRes.message);
                    if (finalRes.message != null && (finalRes.message.contains("HTTP 401") || finalRes.message.contains("HTTP 403"))) {
                        layoutConfig.setVisibility(View.VISIBLE);
                    }
                }
            });
        });
    }

    private void uploadUris(List<Uri> uris) {
        JarvisFsClient client = buildClient();
        HatchNativeChannel nativeClient = buildNativeClient();
        if (client == null && nativeClient == null) return;
        String currentDir = etPath.getText().toString().trim();
        if (currentDir.isEmpty()) currentDir = JarvisFsClient.UPLOAD_PATH_PREFIX;
        if (!currentDir.endsWith("/")) currentDir += "/";
        final String dirPrefix = currentDir;

        pbProgress.setVisibility(View.VISIBLE);
        pbProgress.setProgress(0);

        executor.execute(() -> {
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
                try {
                    if (meta.size > maxBytes) {
                        throw new IOException("文件超过上限 (" + formatSize(maxBytes) + ")");
                    }
                    if (meta.size == 0) {
                        throw new IOException("空文件跳过");
                    }
                    String remotePath = dirPrefix + safeName;
                    final long[] lastUpdateMs = {0L};
                    final int[] lastPct = {-1};
                    JarvisFsClient.ProgressCallback progressCb = (sent, all) -> {
                        int pct = all > 0 ? (int) ((sent * 100L) / all) : 0;
                        long now = SystemClock.uptimeMillis();
                        if (pct != lastPct[0] && (now - lastUpdateMs[0] >= PROGRESS_THROTTLE_MS || pct == 100)) {
                            lastUpdateMs[0] = now;
                            lastPct[0] = pct;
                            runUiSafe(() -> {
                                pbProgress.setProgress(pct);
                                tvStatus.setText(String.format(Locale.US, "上传中 (%d/%d): %s (%d%%)", idx, total, safeName, pct));
                            });
                        }
                    };
                    JarvisFsClient.WriteResult wr = null;
                    // 原生第二通道：按 APK 的 /fs/upload 直传；失败再走下面的网页/HTTP 通道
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
                    // 网页/HTTP 通道（保留）：仅当原生通道未启用或失败时回退
                    if ((wr == null || !wr.ok) && client != null && meta.size > 0) {
                        try (InputStream in = AttachmentStagingHelper.openUriInputStream(getContentResolver(), uri)) {
                            if (in == null) throw new IOException("无法读取文件");
                            wr = client.uploadStream(in, meta.size, safeName, remotePath, null, true, false, null, progressCb);
                        }
                    }
                    if ((wr == null || (!wr.ok && "transport".equals(wr.code))) && client != null) {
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

    private void showFileActions(JarvisFsClient.FsEntry entry) {
        if (isFinishing() || isDestroyed()) return;
        String[] actions = {"下载到系统下载目录", "生成 chat.stream 帧", "复制远程路径", "重命名", "删除"};
        new AlertDialog.Builder(this)
                .setTitle(entry.name)
                .setItems(actions, (dialog, which) -> {
                    if (which == 0) downloadEntry(entry);
                    else if (which == 1) promptChatStreamFrame(entry);
                    else if (which == 2) copyToClipboard(entry.path);
                    else if (which == 3) promptRename(entry);
                    else if (which == 4) confirmDelete(entry);
                })
                .show();
    }

    private void promptChatStreamFrame(JarvisFsClient.FsEntry entry) {
        if (isFinishing() || isDestroyed()) return;
        EditText input = new EditText(this);
        input.setHint("输入附带对话内容（可留空）");
        new AlertDialog.Builder(this)
                .setTitle("生成 chat.stream 帧")
                .setView(input)
                .setPositiveButton("生成", (d, w) -> {
                    String text = input.getText().toString().trim();
                    List<JarvisFsClient.AttachmentResult> list = new ArrayList<>();
                    list.add(new JarvisFsClient.AttachmentResult(entry.path, "application/octet-stream", entry.name, entry.size));
                    String acceptLang = currentAccount != null ? currentAccount.fpLanguage : null;
                    String frameJson = JarvisFsClient.buildChatStreamFrame(text, list, null, null, acceptLang);
                    if (isFinishing() || isDestroyed()) return;
                    new AlertDialog.Builder(this)
                            .setTitle("chat.stream 帧")
                            .setMessage(frameJson)
                            .setPositiveButton("复制", (dd, ww) -> copyToClipboard(frameJson))
                            .setNegativeButton("关闭", null)
                            .show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void downloadEntry(JarvisFsClient.FsEntry entry) {
        JarvisFsClient client = buildClient();
        if (client == null) return;
        String safeFileName = JarvisFsClient.sanitizeFilename(entry.name);
        String customTreeUri = accountsStore != null ? accountsStore.getDownloadTreeUri() : "";

        pbProgress.setVisibility(View.VISIBLE);
        pbProgress.setProgress(0);
        tvStatus.setText("准备下载: " + safeFileName);

        executor.execute(() -> {
            MediaDownloadHelper.PendingMedia pending = null;
            try {
                MediaDownloadHelper.Destination dest = MediaDownloadHelper.resolveDestination(
                        "https://jarvis.local/" + safeFileName, null, "application/octet-stream", safeFileName);
                pending = MediaDownloadHelper.openPendingDownload(getApplicationContext(), dest, customTreeUri);

                final long[] lastUpdateMs = {0L};
                final int[] lastPct = {-1};
                boolean ok = client.downloadToStream(entry.path, pending.out, (recv, total) -> {
                    int pct = total > 0 ? (int) ((recv * 100L) / total) : 0;
                    long now = SystemClock.uptimeMillis();
                    if (pct != lastPct[0] && (now - lastUpdateMs[0] >= PROGRESS_THROTTLE_MS || pct == 100)) {
                        lastUpdateMs[0] = now;
                        lastPct[0] = pct;
                        runUiSafe(() -> {
                            pbProgress.setProgress(pct);
                            tvStatus.setText("下载中: " + safeFileName + " (" + pct + "%)");
                        });
                    }
                });
                if (ok) {
                    MediaDownloadHelper.SavedMedia saved = pending.commit();
                    pending = null;
                    String savedDesc = saved.destination.relativePath + "/" + saved.destination.fileName;
                    runUiSafe(() -> {
                        pbProgress.setVisibility(View.GONE);
                        tvStatus.setText("已保存到: " + savedDesc);
                        Toast.makeText(this, "下载完成: " + saved.destination.fileName, Toast.LENGTH_SHORT).show();
                    });
                } else {
                    pending.abort();
                    pending = null;
                    runUiSafe(() -> {
                        pbProgress.setVisibility(View.GONE);
                        tvStatus.setText("下载失败");
                    });
                }
            } catch (Exception e) {
                if (pending != null) pending.abort();
                String errMsg = e.getMessage();
                runUiSafe(() -> {
                    pbProgress.setVisibility(View.GONE);
                    tvStatus.setText("下载异常: " + errMsg);
                });
            }
        });
    }

    private void promptRename(JarvisFsClient.FsEntry entry) {
        if (isFinishing() || isDestroyed()) return;
        EditText input = new EditText(this);
        input.setText(entry.name);
        new AlertDialog.Builder(this)
                .setTitle("重命名")
                .setView(input)
                .setPositiveButton("确定", (d, w) -> {
                    String newName = JarvisFsClient.sanitizeFilename(input.getText().toString().trim());
                    if (newName.isEmpty()) return;
                    int slash = entry.path.lastIndexOf('/');
                    String destPath = (slash >= 0 ? entry.path.substring(0, slash + 1) : "") + newName;
                    JarvisFsClient client = buildClient();
                    if (client == null) return;
                    executor.execute(() -> {
                        JarvisFsClient.WriteResult r = client.rename(entry.path, destPath, false);
                        runUiSafe(() -> {
                            tvStatus.setText(r.ok ? "重命名成功" : ("重命名失败: " + r.message));
                            if (r.ok) refreshDirectory();
                        });
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmDelete(JarvisFsClient.FsEntry entry) {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this)
                .setTitle("确认删除")
                .setMessage("确定删除 " + entry.path + " 吗？")
                .setPositiveButton("删除", (d, w) -> {
                    JarvisFsClient client = buildClient();
                    if (client == null) return;
                    executor.execute(() -> {
                        JarvisFsClient.WriteResult r = client.deleteFile(entry.path, false);
                        runUiSafe(() -> {
                            tvStatus.setText(r.ok ? "已删除" : ("删除失败: " + r.message));
                            if (r.ok) refreshDirectory();
                        });
                    });
                })
                .setNegativeButton("取消", null)
                .show();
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
        executor.shutdownNow();
    }
}
