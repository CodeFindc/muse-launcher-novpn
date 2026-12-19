package com.seekstars.muselauncher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 安卓端本地文件节点控制器与管理/审批界面（复刻 Muse_6.20.0.0-Windows 原生 files.* 协议）：
 * - 管理当前账号与 Muse VM 的 Noise XX 原生文件节点连接；
 * - 默认作用域为 App 专属隔离工作区 ~ (<filesDir>/muse_workspace/)，可额外挂载外部目录或配置屏蔽目录；
 * - 默认审批策略：读/列/搜索自动放行，写/改/删弹窗确认（支持允许本次 / 本次任务放行 5 分钟 / 拒绝）；
 * - 所有凭据解密与网络操作均在后台线程执行，零主线程阻塞。
 */
public final class LocalFilesNodeController {

    public interface AccountSupplier {
        Account findAccountById(long accountId);
    }

    private static final long AUTO_CONNECT_COOLDOWN_MS = 5_000L;

    private final Context appCtx;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "muse-local-files-ui-bg");
        t.setDaemon(true);
        return t;
    });
    private final Semaphore approvalDialogLock = new Semaphore(1, true);
    private final Object configLock = new Object();
    private final Object connectGate = new Object();

    private volatile LocalFilesPolicy.Config config;
    private final LocalFilesPolicy policy;
    private final LocalFilesCommandEngine engine;
    private final MuseFilesNodeClient nodeClient;
    private volatile Activity hostActivity;
    private volatile AccountSupplier accountSupplier;
    private volatile long currentAccountId = -1L;
    private volatile long manuallyDisconnectedAccountId = -1L;
    private long lastAutoConnectAccountId = -1L;
    private long lastAutoConnectAttemptMs = 0L;
    private long inFlightAccountId = -1L;
    private String inFlightProxy = "";
    private long inFlightEpoch = 0L;
    private final java.util.concurrent.atomic.AtomicLong connectEpoch = new java.util.concurrent.atomic.AtomicLong(0L);
    private final AtomicReference<AlertDialog> activeApprovalDialog = new AtomicReference<>();

    public LocalFilesNodeController(Context ctx) {
        this.appCtx = ctx.getApplicationContext();
        this.config = LocalFilesPolicy.ConfigStore.load(appCtx);
        File ws = LocalFilesPolicy.ensureDefaultWorkspace(appCtx);
        File trash = LocalFilesPolicy.ensureDefaultTrash(appCtx);
        File appData = appCtx.getFilesDir().getParentFile();
        this.policy = new LocalFilesPolicy(() -> config, ws, appData, trash);
        this.engine = new LocalFilesCommandEngine(policy);
        this.nodeClient = new MuseFilesNodeClient(() -> config, engine);
        this.nodeClient.setApprovalHandler(this::handleApprovalBlocking);
    }

    public void attachActivity(Activity act) {
        this.hostActivity = act;
    }

    public void setAccountSupplier(AccountSupplier supplier) {
        this.accountSupplier = supplier;
    }

    /** 仅当活跃节点或在途建连的代理/账号实际发生变化时才触发 Fail-Closed 重建（适用于 onResume / 导入备份）。 */
    public void syncAccountProxyIfChanged(Account account) {
        if (account == null) {
            onAccountProxyOrSubscriptionChanged(null);
            return;
        }
        String nextProxy = account.proxy == null ? "" : account.proxy.trim();
        boolean needsRebuild = false;
        synchronized (connectGate) {
            long activeId = nodeClient.getActiveAccountId();
            if (activeId > 0) {
                String curProxy = nodeClient.getActiveProxy() == null ? "" : nodeClient.getActiveProxy().trim();
                if (account.id != activeId || !nextProxy.equals(curProxy)) {
                    needsRebuild = true;
                }
            } else if (inFlightAccountId > 0) {
                // bgExec 仍在读取凭据尚未 nodeClient.start 时，比对在途账号与代理快照防旧代理溜进连接
                if (account.id != inFlightAccountId || !nextProxy.equals(inFlightProxy)) {
                    needsRebuild = true;
                }
            }
        }
        if (needsRebuild) {
            onAccountProxyOrSubscriptionChanged(account);
        }
    }

    public MuseFilesNodeClient getNodeClient() {
        return nodeClient;
    }

    public void onAccountSwitched(Account account) {
        long nextId = account != null ? account.id : -1L;
        synchronized (connectGate) {
            long prevId = currentAccountId;
            currentAccountId = nextId;
            long activeId = nodeClient.getActiveAccountId();
            boolean accountActuallyChanged = (nextId != prevId) || (activeId > 0 && activeId != nextId);
            if (manuallyDisconnectedAccountId > 0 && manuallyDisconnectedAccountId != nextId) {
                manuallyDisconnectedAccountId = -1L;
            }
            if (accountActuallyChanged) {
                // 仅在真正切换账号时递增 connectEpoch 与停旧节点；同号重复回调绝不破坏当前活跃会话的 EndpointRefresher
                connectEpoch.incrementAndGet();
                inFlightAccountId = -1L;
                inFlightProxy = "";
                if (lastAutoConnectAccountId != nextId) {
                    lastAutoConnectAttemptMs = 0L;
                }
                if (activeId > 0 && activeId != nextId) {
                    dismissActiveApprovalDialog();
                    nodeClient.stop();
                }
            }
        }
        if (account != null && config.autoConnect) {
            tryAutoConnectIfReady(account);
        }
    }

    /** 账号代理或订阅节点变更后立即 Fail-Closed 重建/停止本地文件节点，绝不继续沿用旧代理或直连。 */
    public void onAccountProxyOrSubscriptionChanged(Account account) {
        boolean shouldReconnect = false;
        synchronized (connectGate) {
            // 与 nodeClient.stop() 同锁原子递增 connectEpoch，彻底闭合到 nodeClient.start() 的 TOCTOU 窗口
            connectEpoch.incrementAndGet();
            boolean wasConnectingInFlight = inFlightAccountId > 0
                    && account != null
                    && (inFlightAccountId == account.id || account.id == currentAccountId);
            inFlightAccountId = -1L;
            inFlightProxy = "";
            if (account == null) {
                dismissActiveApprovalDialog();
                nodeClient.stop();
                return;
            }
            long activeId = nodeClient.getActiveAccountId();
            boolean wasActive = activeId > 0
                    && (account.id == activeId || account.id == currentAccountId)
                    && (nodeClient.getState() == MuseFilesNodeClient.ConnectionState.REGISTERED
                    || nodeClient.getState() == MuseFilesNodeClient.ConnectionState.CONNECTING
                    || nodeClient.getState() == MuseFilesNodeClient.ConnectionState.RECONNECTING);
            if (activeId > 0 && (account.id == activeId || account.id == currentAccountId)) {
                dismissActiveApprovalDialog();
                nodeClient.stop();
            }
            shouldReconnect = (wasActive || wasConnectingInFlight) && manuallyDisconnectedAccountId != account.id;
        }
        if (shouldReconnect) {
            connectForAccountAsync(account, true, false);
        }
    }

    public void onCredentialsCaptured(Account account) {
        if (account == null || !config.autoConnect) return;
        if (account.id != currentAccountId) return;
        tryAutoConnectIfReady(account);
    }

    public void shutdown() {
        synchronized (connectGate) {
            connectEpoch.incrementAndGet();
            inFlightAccountId = -1L;
            inFlightProxy = "";
            hostActivity = null;
            dismissActiveApprovalDialog();
            nodeClient.shutdown();
            bgExec.shutdownNow();
        }
    }

    private void dismissActiveApprovalDialog() {
        AlertDialog dlg = activeApprovalDialog.getAndSet(null);
        if (dlg != null) {
            Runnable action = () -> {
                try { if (dlg.isShowing()) dlg.dismiss(); } catch (Throwable ignored) {}
            };
            // 在主线程（如 Activity.onDestroy）时同步 dismiss，彻底避免 WindowLeaked
            if (Looper.myLooper() == Looper.getMainLooper()) {
                action.run();
            } else {
                mainHandler.post(action);
            }
        }
    }

    private void tryAutoConnectIfReady(Account account) {
        if (account == null || !config.autoConnect) return;
        synchronized (connectGate) {
            if (manuallyDisconnectedAccountId == account.id) return;
            MuseFilesNodeClient.ConnectionState st = nodeClient.getState();
            // 仅在 STOPPED 且无同号在途建连时允许自动拉起，绝不打断 RECONNECTING/FAILED 退避或重复投递
            if (st != MuseFilesNodeClient.ConnectionState.STOPPED) {
                return;
            }
            if (inFlightAccountId == account.id) {
                return;
            }
            long now = System.currentTimeMillis();
            if (lastAutoConnectAccountId == account.id && (now - lastAutoConnectAttemptMs) < AUTO_CONNECT_COOLDOWN_MS) {
                return;
            }
            lastAutoConnectAccountId = account.id;
            lastAutoConnectAttemptMs = now;
        }
        connectForAccountAsync(account, true, false);
    }

    public void connectForAccountAsync(Account account, boolean silentIfMissingCreds) {
        connectForAccountAsync(account, silentIfMissingCreds, true);
    }

    private MuseFilesNodeClient.EndpointConfig buildEndpointBlocking(Account account) {
        if (account == null) return null;
        JarvisSessionStore.Credentials creds = JarvisSessionStore.loadBlocking(appCtx, account.id);
        String vmId = JarvisSessionStore.getVmId(appCtx, account.id);
        if ((vmId == null || vmId.isEmpty()) && creds.vmHost != null && creds.vmHost.contains(".")) {
            vmId = creds.vmHost.substring(0, creds.vmHost.indexOf('.'));
        }
        String noiseJwt = JarvisSessionStore.getNoiseAuthToken(appCtx, account.id);
        String effJwt = (noiseJwt != null && !noiseJwt.isEmpty()) ? noiseJwt : creds.jwt;
        String notary = JarvisSessionStore.getNotaryToken(appCtx, account.id);
        if (vmId == null || vmId.isEmpty() || effJwt == null || effJwt.isEmpty()) {
            return null;
        }
        String edgeBase = creds.hasValidBaseUrl() ? creds.baseUrl : "https://hatch.metaaivm.com/";
        String clientId;
        synchronized (configLock) {
            LocalFilesPolicy.Config snap = config.copy();
            clientId = LocalFilesPolicy.ConfigStore.getOrCreateClientId(appCtx, snap, account.id);
            config = snap;
        }
        String lang = FingerprintProfile.formatAcceptLanguage(account.fpLanguage);
        return new MuseFilesNodeClient.EndpointConfig(
                account.id,
                account.name,
                clientId,
                edgeBase,
                vmId,
                effJwt,
                notary,
                JarvisFsClient.DEFAULT_USER_AGENT,
                account.proxy,
                lang);
    }

    private void connectForAccountAsync(Account account, boolean silentIfMissingCreds, boolean isManual) {
        if (account == null) return;
        final long myEpoch;
        final long targetId = account.id;
        final Account fallbackAccount = account;
        synchronized (connectGate) {
            if (bgExec.isShutdown()) return;
            if (isManual) manuallyDisconnectedAccountId = -1L;
            myEpoch = connectEpoch.incrementAndGet();
            inFlightAccountId = targetId;
            inFlightProxy = account.proxy == null ? "" : account.proxy.trim();
            inFlightEpoch = myEpoch;
        }
        try {
            bgExec.execute(() -> {
                try {
                    if (connectEpoch.get() != myEpoch) return;
                    // 实时从 AccountSupplier 刷新最新账号对象，杜绝建连在途沿用旧代理快照
                    AccountSupplier sup = accountSupplier;
                    Account freshAcct = sup != null ? sup.findAccountById(targetId) : fallbackAccount;
                    if (freshAcct == null || connectEpoch.get() != myEpoch) return;

                    MuseFilesNodeClient.EndpointConfig ep = buildEndpointBlocking(freshAcct);
                    if (connectEpoch.get() != myEpoch) return;
                    if (ep == null) {
                        if (!silentIfMissingCreds) {
                            toast("当前账号尚未捕获到 Muse VM 凭据，请先打开 muse.ai 对话页");
                        }
                        return;
                    }
                    // 在 connectGate 锁内完成 epoch 复验与 nodeClient.start，彻底杜绝停机/切代理 Fail-Closed 竞态
                    synchronized (connectGate) {
                        if (connectEpoch.get() != myEpoch) return;
                        if (manuallyDisconnectedAccountId == targetId
                                || (currentAccountId > 0 && targetId != currentAccountId)) {
                            return;
                        }
                        AccountSupplier sCheck = accountSupplier;
                        Account latestCheck = sCheck != null ? sCheck.findAccountById(targetId) : freshAcct;
                        if (latestCheck == null) return;
                        String latestProxy = latestCheck.proxy == null ? "" : latestCheck.proxy.trim();
                        if (!latestProxy.equals(ep.rawProxy)) {
                            return;
                        }
                        nodeClient.start(ep, () -> {
                            if (connectEpoch.get() != myEpoch
                                    || (currentAccountId > 0 && currentAccountId != targetId)
                                    || manuallyDisconnectedAccountId == targetId) {
                                return null;
                            }
                            AccountSupplier s2 = accountSupplier;
                            Account latest = s2 != null ? s2.findAccountById(targetId) : latestCheck;
                            if (latest == null) return null;
                            return buildEndpointBlocking(latest);
                        });
                    }
                } finally {
                    synchronized (connectGate) {
                        if (inFlightEpoch == myEpoch) {
                            inFlightAccountId = -1L;
                            inFlightProxy = "";
                        }
                    }
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            synchronized (connectGate) {
                if (inFlightEpoch == myEpoch) {
                    inFlightAccountId = -1L;
                    inFlightProxy = "";
                }
            }
        }
    }

    /** 后台线程阻塞等待用户在主线程审批对话框做出决定（带 FIFO 串行保护与 Activity 存活检查）。 */
    private LocalFilesPolicy.ApprovalDecision handleApprovalBlocking(
            LocalFilesPolicy.ApprovalRequest req, long timeoutMs) {
        try {
            if (!approvalDialogLock.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)) {
                return LocalFilesPolicy.ApprovalDecision.DENY;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return LocalFilesPolicy.ApprovalDecision.DENY;
        }
        try {
            Activity act = hostActivity;
            if (!isAlive(act)) return LocalFilesPolicy.ApprovalDecision.DENY;

            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<LocalFilesPolicy.ApprovalDecision> choice =
                    new AtomicReference<>(LocalFilesPolicy.ApprovalDecision.DENY);
            AtomicReference<AlertDialog> dlgRef = new AtomicReference<>();

            mainHandler.post(() -> {
                if (!isAlive(act)) {
                    latch.countDown();
                    return;
                }
                String title = req.destructive
                        ? "⚠ 永久删除审批：" + req.command
                        : "本地文件操作审批：" + req.command;
                String detail = req.actionSummary + "\n\n参数：\n"
                        + (req.detail.length() > 400 ? req.detail.substring(0, 400) + "…" : req.detail);

                AlertDialog.Builder b = new AlertDialog.Builder(act)
                        .setTitle(title)
                        .setMessage(detail)
                        .setCancelable(true)
                        .setPositiveButton("允许本次", (d, w) -> {
                            choice.set(LocalFilesPolicy.ApprovalDecision.ALLOW_ONCE);
                            latch.countDown();
                        })
                        .setNegativeButton("拒绝", (d, w) -> {
                            choice.set(LocalFilesPolicy.ApprovalDecision.DENY);
                            latch.countDown();
                        })
                        .setOnCancelListener(d -> {
                            choice.set(LocalFilesPolicy.ApprovalDecision.DENY);
                            latch.countDown();
                        });
                if (!req.destructive) {
                    b.setNeutralButton("本次任务放行(5分钟)", (d, w) -> {
                        choice.set(LocalFilesPolicy.ApprovalDecision.ALLOW_FOR_TASK);
                        latch.countDown();
                    });
                }
                AlertDialog dlg = b.create();
                dlg.setOnDismissListener(d -> {
                    activeApprovalDialog.compareAndSet(dlg, null);
                    latch.countDown();
                });
                dlgRef.set(dlg);
                activeApprovalDialog.set(dlg);
                try {
                    dlg.show();
                } catch (Throwable ignored) {
                    activeApprovalDialog.compareAndSet(dlg, null);
                    latch.countDown();
                }
            });

            boolean answered = latch.await(Math.max(15_000L, timeoutMs), TimeUnit.MILLISECONDS);
            if (!answered) {
                mainHandler.post(() -> {
                    AlertDialog d = dlgRef.get();
                    if (d != null) {
                        activeApprovalDialog.compareAndSet(d, null);
                        if (d.isShowing()) {
                            try { d.dismiss(); } catch (Throwable ignored) {}
                        }
                    }
                });
                return LocalFilesPolicy.ApprovalDecision.DENY;
            }
            return choice.get();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return LocalFilesPolicy.ApprovalDecision.DENY;
        } finally {
            approvalDialogLock.release();
        }
    }

    /** 弹出原生本地文件节点管理弹窗（连接控制、范围/审批策略、目录管理、13项指令试运行、审计日志）。 */
    public void showManagerDialog(Activity activity, Context themedCtx, Account account) {
        if (!isAlive(activity) || account == null) return;
        this.hostActivity = activity;
        Context tc = themedCtx != null ? themedCtx : activity;
        int pad = dp(tc, 14);
        int textPrimary = ContextCompat.getColor(tc, R.color.text_primary);
        int textMuted = ContextCompat.getColor(tc, R.color.text_muted);

        ScrollView scroll = new ScrollView(tc);
        LinearLayout root = new LinearLayout(tc);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);

        TextView tvStatus = new TextView(tc);
        tvStatus.setTextSize(13f);
        tvStatus.setTypeface(null, Typeface.BOLD);
        tvStatus.setTextColor(textPrimary);
        root.addView(tvStatus);

        TextView tvHome = new TextView(tc);
        tvHome.setTextSize(11.5f);
        tvHome.setTextColor(textMuted);
        tvHome.setPadding(0, dp(tc, 4), 0, dp(tc, 10));
        tvHome.setText("当前账号：" + account.name + "\n默认隔离工作区 ~ = " + policy.getWorkspaceHome());
        root.addView(tvHome);

        Button btnToggle = new Button(tc);
        root.addView(btnToggle);

        Runnable syncHeader = () -> {
            MuseFilesNodeClient.ConnectionState st = nodeClient.getState();
            tvStatus.setText("节点状态：" + stateLabel(st) + " — " + nodeClient.getStatusMessage());
            boolean active = st == MuseFilesNodeClient.ConnectionState.REGISTERED
                    || st == MuseFilesNodeClient.ConnectionState.CONNECTING
                    || st == MuseFilesNodeClient.ConnectionState.RECONNECTING;
            btnToggle.setText(active ? "⏹ 断开本地文件节点" : "▶ 连接并注册 13 项 files.* 工具");
        };
        syncHeader.run();

        btnToggle.setOnClickListener(v -> {
            MuseFilesNodeClient.ConnectionState st = nodeClient.getState();
            if (st == MuseFilesNodeClient.ConnectionState.REGISTERED
                    || st == MuseFilesNodeClient.ConnectionState.CONNECTING
                    || st == MuseFilesNodeClient.ConnectionState.RECONNECTING) {
                synchronized (connectGate) {
                    manuallyDisconnectedAccountId = account.id;
                    connectEpoch.incrementAndGet();
                    inFlightAccountId = -1L;
                    inFlightProxy = "";
                    dismissActiveApprovalDialog();
                    nodeClient.stop();
                }
            } else {
                connectForAccountAsync(account, false, true);
            }
            syncHeader.run();
        });

        // 范围模式
        TextView lblScope = new TextView(tc);
        lblScope.setText("访问目录范围：");
        lblScope.setTextColor(textPrimary);
        lblScope.setPadding(0, dp(tc, 12), 0, dp(tc, 4));
        root.addView(lblScope);

        Spinner spScope = new Spinner(tc);
        spScope.setAdapter(new ArrayAdapter<>(tc, android.R.layout.simple_spinner_dropdown_item, new String[]{
                "App 隔离工作区 ~ + 官方黑名单（默认）",
                "严格白名单（仅允许下方添加的目录）"
        }));
        spScope.setSelection(config.scopeMode == LocalFilesPolicy.ScopeMode.ALLOWLIST_ONLY ? 1 : 0);
        root.addView(spScope);

        // 审批模式
        TextView lblApprove = new TextView(tc);
        lblApprove.setText("操作审批策略：");
        lblApprove.setTextColor(textPrimary);
        lblApprove.setPadding(0, dp(tc, 10), 0, dp(tc, 4));
        root.addView(lblApprove);

        Spinner spApprove = new Spinner(tc);
        spApprove.setAdapter(new ArrayAdapter<>(tc, android.R.layout.simple_spinner_dropdown_item, new String[]{
                "读/列/搜索自动放行 · 写/改/删弹窗确认（默认）",
                "授权范围内全自动执行",
                "每次文件操作均弹窗确认"
        }));
        spApprove.setSelection(config.approvalMode == LocalFilesPolicy.ApprovalMode.AUTO_ALL ? 1
                : (config.approvalMode == LocalFilesPolicy.ApprovalMode.CONFIRM_ALL ? 2 : 0));
        root.addView(spApprove);

        CheckBox cbAuto = new CheckBox(tc);
        cbAuto.setText("捕获到 VM 凭据后自动连接文件节点");
        cbAuto.setTextColor(textPrimary);
        cbAuto.setChecked(config.autoConnect);
        root.addView(cbAuto);

        CheckBox cbDelConfirm = new CheckBox(tc);
        cbDelConfirm.setText("全自动模式下，永久删除 (files.delete) 仍弹窗确认");
        cbDelConfirm.setTextColor(textPrimary);
        cbDelConfirm.setChecked(config.confirmPermanentDeleteEvenInAuto);
        root.addView(cbDelConfirm);

        Button btnSavePolicy = new Button(tc);
        btnSavePolicy.setText("💾 保存权限与审批策略");
        btnSavePolicy.setOnClickListener(v -> {
            LocalFilesPolicy.Config next;
            boolean shouldRevoke;
            synchronized (configLock) {
                LocalFilesPolicy.Config prev = config;
                next = prev.copy();
                next.scopeMode = spScope.getSelectedItemPosition() == 1
                        ? LocalFilesPolicy.ScopeMode.ALLOWLIST_ONLY
                        : LocalFilesPolicy.ScopeMode.WORKSPACE_WITH_DENYLIST;
                int ap = spApprove.getSelectedItemPosition();
                LocalFilesPolicy.ApprovalMode nextApproval = ap == 1 ? LocalFilesPolicy.ApprovalMode.AUTO_ALL
                        : (ap == 2 ? LocalFilesPolicy.ApprovalMode.CONFIRM_ALL : LocalFilesPolicy.ApprovalMode.CONFIRM_WRITES);
                shouldRevoke = (nextApproval != prev.approvalMode && nextApproval != LocalFilesPolicy.ApprovalMode.AUTO_ALL);
                next.approvalMode = nextApproval;
                next.autoConnect = cbAuto.isChecked();
                next.confirmPermanentDeleteEvenInAuto = cbDelConfirm.isChecked();
                config = next;
                LocalFilesPolicy.ConfigStore.save(appCtx, next);
            }
            if (shouldRevoke) nodeClient.revokeTaskGrant();
            toast("已保存本地文件节点策略");
        });
        root.addView(btnSavePolicy);

        // 目录与工具操作行
        LinearLayout row1 = new LinearLayout(tc);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setPadding(0, dp(tc, 10), 0, 0);

        Button btnAllow = new Button(tc);
        btnAllow.setText("📂 额外挂载目录 (" + config.allowedFolders.size() + ")");
        btnAllow.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        btnAllow.setOnClickListener(v -> showFolderListDialog(activity, tc, true, () ->
                btnAllow.setText("📂 额外挂载目录 (" + config.allowedFolders.size() + ")")));
        row1.addView(btnAllow);

        Button btnBlock = new Button(tc);
        btnBlock.setText("🚫 屏蔽目录 (" + config.blockedFolders.size() + ")");
        btnBlock.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        btnBlock.setOnClickListener(v -> showFolderListDialog(activity, tc, false, () ->
                btnBlock.setText("🚫 屏蔽目录 (" + config.blockedFolders.size() + ")")));
        row1.addView(btnBlock);
        root.addView(row1);

        LinearLayout row2 = new LinearLayout(tc);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setPadding(0, dp(tc, 6), 0, 0);

        Button btnTest = new Button(tc);
        btnTest.setText("🧪 本地试运行");
        btnTest.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        btnTest.setOnClickListener(v -> showLocalTesterDialog(activity, tc));
        row2.addView(btnTest);

        Button btnAudit = new Button(tc);
        btnAudit.setText("📋 审计日志 (" + nodeClient.getAuditLog().size() + ")");
        btnAudit.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        btnAudit.setOnClickListener(v -> showAuditLogDialog(activity, tc));
        row2.addView(btnAudit);
        root.addView(row2);

        TextView tvNote = new TextView(tc);
        tvNote.setTextSize(11f);
        tvNote.setTextColor(textMuted);
        tvNote.setPadding(0, dp(tc, 10), 0, 0);
        tvNote.setText("内置强制黑名单：自动隔离 App 私有数据（WebView Cookie/账号库/Keystore）、系统目录（/proc /sys /system）、凭证与 .env 文件，并拒绝从 VM 下载 APK/脚本。");
        root.addView(tvNote);

        MuseFilesNodeClient.StateListener listener = (st, msg) -> mainHandler.post(syncHeader);
        nodeClient.addStateListener(listener);

        AlertDialog dlg = new AlertDialog.Builder(activity)
                .setTitle("本地文件节点（Muse 6.20 原生协议）")
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .create();
        dlg.setOnDismissListener(d -> nodeClient.removeStateListener(listener));
        dlg.show();
    }

    private void showFolderListDialog(Activity act, Context tc, boolean isAllowList, Runnable onChanged) {
        if (!isAlive(act)) return;
        String title = isAllowList ? "额外挂载目录（允许 AI 访问）" : "禁止访问目录（最高优先级拒绝）";

        LinearLayout box = new LinearLayout(tc);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(tc, 14);
        box.setPadding(p, p, p, p);

        TextView tvList = new TextView(tc);
        tvList.setTextSize(12f);
        tvList.setTextColor(ContextCompat.getColor(tc, R.color.text_primary));
        Runnable refresh = () -> {
            List<String> curList = isAllowList ? config.allowedFolders : config.blockedFolders;
            if (curList.isEmpty()) {
                tvList.setText(isAllowList
                        ? "当前无额外目录（默认已开放隔离工作区 ~）。\n可点下方快捷挂载外部工作目录或 Downloads/MuseFiles。"
                        : "当前无自定义屏蔽目录（系统目录、App 私有数据与凭证文件已内置拦截）。");
            } else {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < curList.size(); i++) {
                    sb.append(i + 1).append(". ").append(curList.get(i)).append('\n');
                }
                tvList.setText(sb.toString().trim());
            }
        };
        refresh.run();
        box.addView(tvList);

        EditText etPath = new EditText(tc);
        etPath.setHint(isAllowList
                ? "输入目录路径（支持 ~ 或 /storage/emulated/0/...）"
                : "输入屏蔽目录路径（支持 ~/Private 或绝对路径）");
        etPath.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        box.addView(etPath);

        if (isAllowList) {
            File extBase = appCtx.getExternalFilesDir(null);
            if (extBase != null) {
                Button btnQuickExt = new Button(tc);
                File extWs = new File(extBase, "MuseWorkspace");
                btnQuickExt.setText("+ 快捷挂载 App 外部共享目录");
                btnQuickExt.setOnClickListener(v -> {
                    if (!extWs.exists()) extWs.mkdirs();
                    String cp = LocalFilesPolicy.normalizeCanonical(extWs);
                    boolean added = false;
                    synchronized (configLock) {
                        LocalFilesPolicy.Config next = config.copy();
                        if (!next.allowedFolders.contains(cp)) {
                            next.allowedFolders.add(cp);
                            config = next;
                            LocalFilesPolicy.ConfigStore.save(appCtx, next);
                            added = true;
                        }
                    }
                    if (added) {
                        refresh.run();
                        onChanged.run();
                    }
                    toast("已挂载：" + cp);
                });
                box.addView(btnQuickExt);
            }

            Button btnQuickDl = new Button(tc);
            File dlDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "MuseFiles");
            btnQuickDl.setText("+ 填入 Downloads/MuseFiles");
            btnQuickDl.setOnClickListener(v -> etPath.setText(dlDir.getAbsolutePath()));
            box.addView(btnQuickDl);
        }

        new AlertDialog.Builder(act)
                .setTitle(title)
                .setView(box)
                .setPositiveButton("添加", (d, w) -> {
                    String raw = etPath.getText().toString().trim();
                    if (!raw.isEmpty()) {
                        String expanded = policy.expandHomeIfNeeded(raw);
                        String norm = LocalFilesPolicy.normalizeCanonicalString(expanded);
                        boolean added = false;
                        synchronized (configLock) {
                            LocalFilesPolicy.Config next = config.copy();
                            List<String> targetList = isAllowList ? next.allowedFolders : next.blockedFolders;
                            if (!norm.isEmpty() && !targetList.contains(norm)) {
                                targetList.add(norm);
                                config = next;
                                LocalFilesPolicy.ConfigStore.save(appCtx, next);
                                added = true;
                            }
                        }
                        if (added) {
                            onChanged.run();
                            toast("已添加：" + norm);
                        }
                    }
                })
                .setNeutralButton("清空列表", (d, w) -> {
                    synchronized (configLock) {
                        LocalFilesPolicy.Config next = config.copy();
                        (isAllowList ? next.allowedFolders : next.blockedFolders).clear();
                        config = next;
                        LocalFilesPolicy.ConfigStore.save(appCtx, next);
                    }
                    onChanged.run();
                    toast("已清空");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showLocalTesterDialog(Activity act, Context tc) {
        if (!isAlive(act)) return;
        LinearLayout box = new LinearLayout(tc);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(tc, 14);
        box.setPadding(p, p, p, p);

        Spinner spCmd = new Spinner(tc);
        spCmd.setAdapter(new ArrayAdapter<>(tc, android.R.layout.simple_spinner_dropdown_item, LocalFilesCommandEngine.ALL_COMMANDS));
        box.addView(spCmd);

        EditText etArgs = new EditText(tc);
        etArgs.setText("{\"path\":\"~\",\"limit\":10}");
        etArgs.setTypeface(Typeface.MONOSPACE);
        etArgs.setTextSize(12f);
        box.addView(etArgs);

        TextView tvOut = new TextView(tc);
        tvOut.setTypeface(Typeface.MONOSPACE);
        tvOut.setTextSize(11f);
        tvOut.setTextColor(ContextCompat.getColor(tc, R.color.text_primary));
        tvOut.setPadding(0, dp(tc, 8), 0, 0);
        tvOut.setText("点击「运行」测试本地 13 项 files.* 指令与安全边界。");
        ScrollView outScroll = new ScrollView(tc);
        outScroll.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(tc, 220)));
        outScroll.addView(tvOut);
        box.addView(outScroll);

        AlertDialog dlg = new AlertDialog.Builder(act)
                .setTitle("13 项 files.* 指令本地试运行")
                .setView(box)
                .setPositiveButton("运行", null)
                .setNegativeButton("关闭", null)
                .create();
        dlg.setOnShowListener(di -> dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String cmd = String.valueOf(spCmd.getSelectedItem());
            String rawArgs = etArgs.getText().toString().trim();
            bgExec.execute(() -> {
                String formatted;
                try {
                    JSONObject args = rawArgs.isEmpty() ? new JSONObject() : new JSONObject(rawArgs);
                    LocalFilesCommandEngine.CommandResult res = engine.execute(cmd, args, null);
                    JSONObject env = MuseFilesNodeClient.Protocol.buildInvokeResultPayload("local-test", "test-1", cmd, res);
                    formatted = env.toString(2);
                } catch (Exception e) {
                    formatted = "错误：" + e.getMessage();
                }
                final String out = formatted;
                mainHandler.post(() -> tvOut.setText(out));
            });
        }));
        dlg.show();
    }

    private void showAuditLogDialog(Activity act, Context tc) {
        if (!isAlive(act)) return;
        List<LocalFilesPolicy.AuditEntry> entries = nodeClient.getAuditLog();
        SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss", Locale.US);
        StringBuilder sb = new StringBuilder();
        if (entries.isEmpty()) {
            sb.append("暂无本地文件节点调用记录。");
        } else {
            for (int i = entries.size() - 1; i >= 0; i--) {
                LocalFilesPolicy.AuditEntry e = entries.get(i);
                sb.append('[').append(fmt.format(new Date(e.timestampMs))).append("] ")
                        .append(e.ok ? "[OK] " : "[ERR] ")
                        .append(e.command).append(" (").append(e.durationMs).append("ms)\n")
                        .append("  ").append(e.targetPath).append(" — ").append(e.summary).append("\n\n");
            }
        }
        String text = sb.toString().trim();
        new AlertDialog.Builder(act)
                .setTitle("本地文件节点审计日志 (" + entries.size() + ")")
                .setMessage(text)
                .setPositiveButton("复制", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) appCtx.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("muse_files_audit", text));
                    toast("已复制审计日志");
                })
                .setNeutralButton("清空", (d, w) -> {
                    nodeClient.clearAuditLog();
                    toast("已清空审计日志");
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private static String stateLabel(MuseFilesNodeClient.ConnectionState st) {
        switch (st) {
            case REGISTERED: return "已注册在线";
            case CONNECTING: return "连接中";
            case RECONNECTING: return "重连中";
            case UNPAIRED: return "已移除配对";
            case FAILED: return "失败";
            default: return "未连接";
        }
    }

    private void toast(String msg) {
        mainHandler.post(() -> Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show());
    }

    private static boolean isAlive(Activity act) {
        return act != null && !act.isFinishing() && !act.isDestroyed();
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
