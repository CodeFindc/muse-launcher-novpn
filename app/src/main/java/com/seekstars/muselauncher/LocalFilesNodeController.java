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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 安卓端本地文件节点控制器与管理/审批界面（复刻 Muse_6.20.0.0-Windows 原生 files.* 协议，支持多账号同时在线）：
 * - 每个账号拥有独立的 MuseFilesNodeClient（独立 Noise XX 隧道、独立 OkHttp/SingBox 代理与独立 5 分钟任务放行），切号不断连；
 * - 支持单账号独立启停，以及「连接全部就绪账号」「全部断开」批量操作；
 * - 默认作用域为 App 专属隔离工作区 ~ (<filesDir>/muse_workspace/)，可额外挂载外部目录或配置屏蔽目录；
 * - 所有凭据解密与网络操作均在后台线程执行，零主线程阻塞。
 */
public final class LocalFilesNodeController {

    public interface AccountSupplier {
        Account findAccountById(long accountId);
        default List<Account> getAllAccounts() { return Collections.emptyList(); }
        default String resolveUserAgent(Account acct) { return JarvisFsClient.DEFAULT_USER_AGENT; }
        default String resolveDeviceModel(Account acct) { return ""; }
    }

    private interface PoolStateListener {
        void onAnyAccountStateChanged(long accountId, MuseFilesNodeClient.ConnectionState state, String message);
    }

    private static final class AccountSlot {
        long connectEpoch = 0L;
        boolean inFlight = false;
        long inFlightEpoch = 0L;
        String inFlightProxy = "";
        boolean manuallyDisconnected = false;
        long lastAutoConnectAttemptMs = 0L;
    }

    /** 原子封装审批弹窗的账号归属、取消状态与 Dialog 实例，闭合 mainHandler.post 排队前取消竞态与跨号误关。 */
    private static final class ActiveApproval {
        final long accountId;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        volatile AlertDialog dialog;

        ActiveApproval(long accountId) {
            this.accountId = accountId;
        }
    }

    private static final long AUTO_CONNECT_COOLDOWN_MS = 5_000L;
    private static final int MAX_AGGREGATED_AUDIT = 500;

    private final Context appCtx;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicInteger bgThreadSeq = new AtomicInteger(1);
    private final ExecutorService bgExec = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "muse-local-files-bg-" + bgThreadSeq.getAndIncrement());
        t.setDaemon(true);
        return t;
    });
    private final Semaphore approvalDialogLock = new Semaphore(1, true);
    private final Object configLock = new Object();
    private final Object connectGate = new Object();
    private final Object auditLock = new Object();

    private volatile LocalFilesPolicy.Config config;
    private final LocalFilesPolicy policy;
    private final LocalFilesCommandEngine engine;
    private final Map<Long, MuseFilesNodeClient> clients = new HashMap<>();
    private final Map<Long, AccountSlot> slots = new HashMap<>();
    private final List<LocalFilesPolicy.AuditEntry> aggregatedAudit = new ArrayList<>();
    private final CopyOnWriteArrayList<PoolStateListener> poolStateListeners = new CopyOnWriteArrayList<>();

    private volatile Activity hostActivity;
    private volatile AccountSupplier accountSupplier;
    private volatile long currentAccountId = -1L;
    private final AtomicLong globalEpoch = new AtomicLong(0L);
    private final AtomicReference<ActiveApproval> activeApprovalRef = new AtomicReference<>();

    public LocalFilesNodeController(Context ctx) {
        this.appCtx = ctx.getApplicationContext();
        this.config = LocalFilesPolicy.ConfigStore.load(appCtx);
        File ws = LocalFilesPolicy.ensureDefaultWorkspace(appCtx);
        File trash = LocalFilesPolicy.ensureDefaultTrash(appCtx);
        File appData = appCtx.getFilesDir().getParentFile();
        this.policy = new LocalFilesPolicy(() -> config, ws, appData, trash);
        this.engine = new LocalFilesCommandEngine(policy);
    }

    public void attachActivity(Activity act) {
        this.hostActivity = act;
    }

    public void setAccountSupplier(AccountSupplier supplier) {
        this.accountSupplier = supplier;
    }

    private AccountSlot getOrCreateSlotLocked(long accountId) {
        AccountSlot s = slots.get(accountId);
        if (s == null) {
            s = new AccountSlot();
            slots.put(accountId, s);
        }
        return s;
    }

    private MuseFilesNodeClient getOrCreateClientLocked(long accountId) {
        MuseFilesNodeClient c = clients.get(accountId);
        if (c != null) return c;
        c = new MuseFilesNodeClient(() -> config, engine);
        c.setApprovalHandler(this::handleApprovalBlocking);
        final long aid = accountId;
        c.addStateListener((st, msg) -> {
            for (PoolStateListener l : poolStateListeners) {
                try { l.onAnyAccountStateChanged(aid, st, msg); } catch (Throwable ignored) {}
            }
        });
        c.addAuditListener(entry -> {
            synchronized (auditLock) {
                if (aggregatedAudit.size() >= MAX_AGGREGATED_AUDIT) aggregatedAudit.remove(0);
                aggregatedAudit.add(entry);
            }
        });
        clients.put(accountId, c);
        return c;
    }

    private static boolean isActiveState(MuseFilesNodeClient.ConnectionState st) {
        return st == MuseFilesNodeClient.ConnectionState.REGISTERED
                || st == MuseFilesNodeClient.ConnectionState.CONNECTING
                || st == MuseFilesNodeClient.ConnectionState.RECONNECTING;
    }

    public MuseFilesNodeClient.ConnectionState getAccountState(long accountId) {
        synchronized (connectGate) {
            MuseFilesNodeClient c = clients.get(accountId);
            return c != null ? c.getState() : MuseFilesNodeClient.ConnectionState.STOPPED;
        }
    }

    public String getAccountStatusMessage(long accountId) {
        synchronized (connectGate) {
            MuseFilesNodeClient c = clients.get(accountId);
            return c != null ? c.getStatusMessage() : "未连接";
        }
    }

    public int getRegisteredCount() {
        synchronized (connectGate) {
            int n = 0;
            for (MuseFilesNodeClient c : clients.values()) {
                if (c.getState() == MuseFilesNodeClient.ConnectionState.REGISTERED) n++;
            }
            return n;
        }
    }

    public int getActiveCount() {
        synchronized (connectGate) {
            Set<Long> activeIds = new HashSet<>();
            for (Map.Entry<Long, MuseFilesNodeClient> e : clients.entrySet()) {
                if (isActiveState(e.getValue().getState())) activeIds.add(e.getKey());
            }
            for (Map.Entry<Long, AccountSlot> e : slots.entrySet()) {
                if (e.getValue().inFlight) activeIds.add(e.getKey());
            }
            return activeIds.size();
        }
    }

    public List<LocalFilesPolicy.AuditEntry> getAggregatedAuditLog() {
        synchronized (auditLock) {
            return new ArrayList<>(aggregatedAudit);
        }
    }

    public void clearAggregatedAuditLog() {
        synchronized (auditLock) {
            aggregatedAudit.clear();
        }
        synchronized (connectGate) {
            for (MuseFilesNodeClient c : clients.values()) c.clearAuditLog();
        }
    }

    public void revokeAllTaskGrants() {
        synchronized (connectGate) {
            for (MuseFilesNodeClient c : clients.values()) c.revokeTaskGrant();
        }
    }

    public void reregisterAllCapabilitiesAsync() {
        List<MuseFilesNodeClient> snapshot;
        synchronized (connectGate) {
            snapshot = new ArrayList<>(clients.values());
        }
        int idx = 0;
        for (MuseFilesNodeClient c : snapshot) {
            MuseFilesNodeClient.ConnectionState st = c.getState();
            if (isActiveState(st)) {
                // 多账号错峰 150~1200ms 重推，消除同毫秒齐射指纹关联
                long jitterMs = idx == 0 ? 0L : (150L + (idx * 230L + (System.nanoTime() & 0xFFL)) % 1050L);
                c.reregisterCapabilitiesAsync(jitterMs);
                idx++;
            }
        }
    }

    /** 兼容单号探查并扩展为全池校验：逐账号核对所有在线/在途节点代理是否变化，仅重建发生漂移或已删账号。 */
    public void syncAccountProxyIfChanged(Account currentAccount) {
        syncAllAccountProxiesIfChanged(currentAccount);
    }

    public void syncAllAccountProxiesIfChanged(Account fallbackCurrent) {
        AccountSupplier sup = accountSupplier;
        if (sup == null) return;
        List<Account> toRebuild = new ArrayList<>();
        List<Long> toDelete = new ArrayList<>();
        synchronized (connectGate) {
            Set<Long> tracked = new HashSet<>();
            tracked.addAll(clients.keySet());
            tracked.addAll(slots.keySet());
            for (Long aid : tracked) {
                if (aid == null || aid <= 0) continue;
                MuseFilesNodeClient client = clients.get(aid);
                AccountSlot slot = slots.get(aid);
                Account fresh = sup != null ? sup.findAccountById(aid) : null;
                if (fresh == null && fallbackCurrent != null && fallbackCurrent.id == aid) {
                    fresh = fallbackCurrent;
                }
                if (fresh == null) {
                    // 即使处于 STOPPED 状态的已删除账号也彻底回收其客户端槽位
                    toDelete.add(aid);
                    continue;
                }
                boolean active = client != null && isActiveState(client.getState());
                boolean inFlight = slot != null && slot.inFlight;
                if (!active && !inFlight) continue;

                String nextProxy = fresh.proxy == null ? "" : fresh.proxy.trim();
                boolean drifted = false;
                if (active) {
                    String curProxy = client.getActiveProxy() == null ? "" : client.getActiveProxy().trim();
                    if (!nextProxy.equals(curProxy)) drifted = true;
                }
                if (inFlight && !nextProxy.equals(slot.inFlightProxy)) {
                    drifted = true;
                }
                if (drifted) toRebuild.add(fresh);
            }
        }
        for (Long delId : toDelete) onAccountDeleted(delId);
        for (Account acct : toRebuild) onAccountProxyOrSubscriptionChanged(acct);
    }

    /** 多账号并行模式：切号绝不断开已在线的其他账号文件节点，仅更新当前焦点并按需自动拉起新切入账号。 */
    public void onAccountSwitched(Account account) {
        long nextId = account != null ? account.id : -1L;
        currentAccountId = nextId;
        if (account != null && config.autoConnect) {
            tryAutoConnectIfReady(account);
        }
    }

    /** 账号删除时彻底停机并回收该账号的文件节点客户端，绝不影响其他账号。 */
    public void onAccountDeleted(long accountId) {
        if (accountId <= 0) return;
        MuseFilesNodeClient removed;
        synchronized (connectGate) {
            AccountSlot slot = slots.remove(accountId);
            if (slot != null) {
                slot.connectEpoch++;
                slot.inFlight = false;
                slot.inFlightProxy = "";
            }
            removed = clients.remove(accountId);
        }
        dismissApprovalDialogForAccount(accountId);
        if (removed != null) {
            removed.shutdown();
        }
    }

    /** 账号代理或订阅节点变更后立即 Fail-Closed 仅重建/停止受影响账号（传 null 时停止全部连接）。 */
    public void onAccountProxyOrSubscriptionChanged(Account account) {
        if (account == null) {
            disconnectAllAccounts(false);
            return;
        }
        boolean shouldReconnect = false;
        synchronized (connectGate) {
            AccountSlot slot = getOrCreateSlotLocked(account.id);
            slot.connectEpoch++;
            boolean wasInFlight = slot.inFlight;
            slot.inFlight = false;
            slot.inFlightProxy = "";
            MuseFilesNodeClient client = clients.get(account.id);
            boolean wasActive = client != null && isActiveState(client.getState());
            if (client != null) {
                client.stop();
            }
            shouldReconnect = (wasActive || wasInFlight) && !slot.manuallyDisconnected;
        }
        dismissApprovalDialogForAccount(account.id);
        if (shouldReconnect) {
            connectForAccountAsync(account, true, false);
        }
    }

    public void onCredentialsCaptured(Account account) {
        if (account == null || !config.autoConnect) return;
        // 多账号并行模式：任意账号捕获到 VM 凭据均可自动建立独立节点连接（不限于前台焦点号）
        tryAutoConnectIfReady(account);
    }

    public void disconnectAccount(long accountId, boolean markManual) {
        if (accountId <= 0) return;
        synchronized (connectGate) {
            AccountSlot slot = getOrCreateSlotLocked(accountId);
            slot.connectEpoch++;
            slot.inFlight = false;
            slot.inFlightProxy = "";
            if (markManual) slot.manuallyDisconnected = true;
            MuseFilesNodeClient client = clients.get(accountId);
            if (client != null) client.stop();
        }
        dismissApprovalDialogForAccount(accountId);
    }

    public void disconnectAllAccounts(boolean markManual) {
        synchronized (connectGate) {
            globalEpoch.incrementAndGet();
            for (AccountSlot slot : slots.values()) {
                slot.connectEpoch++;
                slot.inFlight = false;
                slot.inFlightProxy = "";
                if (markManual) slot.manuallyDisconnected = true;
            }
            AccountSupplier sup = accountSupplier;
            if (markManual && sup != null) {
                for (Account a : sup.getAllAccounts()) {
                    if (a != null) getOrCreateSlotLocked(a.id).manuallyDisconnected = true;
                }
            }
            dismissActiveApprovalDialog();
            for (MuseFilesNodeClient client : clients.values()) {
                client.stop();
            }
        }
    }

    public void connectAllReadyAccountsAsync() {
        AccountSupplier sup = accountSupplier;
        List<Account> all = sup != null ? new ArrayList<>(sup.getAllAccounts()) : Collections.emptyList();
        if (all.isEmpty()) {
            toast("暂无可连接的账号");
            return;
        }
        final long batchGlobal = globalEpoch.get();
        try {
            bgExec.execute(() -> {
                int started = 0;
                int alreadyOnline = 0;
                int noCreds = 0;
                int capped = 0;
                for (Account a : all) {
                    if (a == null) continue;
                    // 若期间用户点击了「全部断开」或关闭页面，立即中止剩余批量建连
                    if (globalEpoch.get() != batchGlobal || Thread.currentThread().isInterrupted()) {
                        return;
                    }
                    Account fresh = sup.findAccountById(a.id);
                    if (fresh == null) continue;
                    String freshProxy = fresh.proxy == null ? "" : fresh.proxy.trim();
                    long myEpoch = -1L;
                    boolean skipActiveOrInFlight = false;
                    boolean hitCap = false;
                    // 在锁内原子预占 slot.inFlight 与 myEpoch，杜绝双击「全部连接」并发重复建连及覆盖期间单号「断开」
                    synchronized (connectGate) {
                        if (bgExec.isShutdown() || globalEpoch.get() != batchGlobal) return;
                        MuseFilesNodeClient existing = clients.get(fresh.id);
                        AccountSlot s = getOrCreateSlotLocked(fresh.id);
                        if ((existing != null && isActiveState(existing.getState())) || s.inFlight) {
                            skipActiveOrInFlight = true;
                        } else if (getActiveCount() >= SingBoxBridge.MAX_CONCURRENT_NODES) {
                            hitCap = true;
                        } else {
                            s.manuallyDisconnected = false;
                            myEpoch = ++s.connectEpoch;
                            s.inFlight = true;
                            s.inFlightEpoch = myEpoch;
                            s.inFlightProxy = freshProxy;
                        }
                    }
                    if (skipActiveOrInFlight) {
                        alreadyOnline++;
                        continue;
                    }
                    if (hitCap) {
                        capped++;
                        continue;
                    }
                    try {
                        MuseFilesNodeClient.EndpointConfig ep = buildEndpointBlocking(fresh);
                        if (globalEpoch.get() != batchGlobal || Thread.currentThread().isInterrupted()) {
                            return;
                        }
                        if (ep == null) {
                            noCreds++;
                            continue;
                        }
                        if (startPreparedEndpoint(fresh, ep, myEpoch, batchGlobal)) {
                            started++;
                        }
                    } finally {
                        synchronized (connectGate) {
                            AccountSlot s = slots.get(fresh.id);
                            if (s != null && s.inFlightEpoch == myEpoch) {
                                s.inFlight = false;
                                s.inFlightProxy = "";
                            }
                        }
                    }
                }
                if (globalEpoch.get() != batchGlobal) return;
                if (started > 0) {
                    toast("已并发连接 " + started + " 个账号"
                            + (alreadyOnline > 0 ? "（" + alreadyOnline + " 个已在线）" : "")
                            + (noCreds > 0 ? "，" + noCreds + " 个需先打开对话页捕获凭据" : "")
                            + (capped > 0 ? "，" + capped + " 个受并发上限(" + SingBoxBridge.MAX_CONCURRENT_NODES + ")限制" : ""));
                } else if (alreadyOnline > 0) {
                    toast("全部就绪账号均已在线（" + alreadyOnline + " 个）"
                            + (noCreds > 0 ? "，另有 " + noCreds + " 个尚未捕获凭据" : ""));
                } else {
                    toast("尚无已捕获 VM 凭据的账号，请先打开对应账号的 muse.ai 对话页");
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    private boolean startPreparedEndpoint(Account freshAcct, MuseFilesNodeClient.EndpointConfig ep,
                                          long expectedEpoch, long expectedGlobal) {
        final long targetId = freshAcct.id;
        synchronized (connectGate) {
            if (bgExec.isShutdown() || globalEpoch.get() != expectedGlobal) return false;
            AccountSlot slot = slots.get(targetId);
            if (slot == null || slot.connectEpoch != expectedEpoch || slot.manuallyDisconnected) return false;
            MuseFilesNodeClient existing = clients.get(targetId);
            if (existing != null && isActiveState(existing.getState())) return false;
            AccountSupplier sup = accountSupplier;
            Account latestCheck = sup != null ? sup.findAccountById(targetId) : freshAcct;
            if (latestCheck == null) return false;
            String latestProxy = latestCheck.proxy == null ? "" : latestCheck.proxy.trim();
            if (!latestProxy.equals(ep.rawProxy)) return false;

            MuseFilesNodeClient client = getOrCreateClientLocked(targetId);
            client.start(ep, () -> {
                if (!isSlotEpochCurrent(targetId, expectedEpoch, expectedGlobal)) {
                    return null;
                }
                AccountSupplier s2 = accountSupplier;
                Account latest = s2 != null ? s2.findAccountById(targetId) : latestCheck;
                if (latest == null) return null;
                return buildEndpointBlocking(latest);
            });
            return true;
        }
    }

    public void shutdown() {
        List<MuseFilesNodeClient> toShutdown;
        synchronized (connectGate) {
            globalEpoch.incrementAndGet();
            slots.clear();
            hostActivity = null;
            dismissActiveApprovalDialog();
            toShutdown = new ArrayList<>(clients.values());
            clients.clear();
            bgExec.shutdownNow();
        }
        for (MuseFilesNodeClient c : toShutdown) {
            c.shutdown();
        }
    }

    private void dismissActiveApprovalDialog() {
        dismissApprovalDialogForAccount(-1L);
    }

    private void dismissApprovalDialogForAccount(long accountId) {
        ActiveApproval cur = activeApprovalRef.get();
        if (cur == null) return;
        if (accountId > 0 && cur.accountId != accountId) return;
        cur.cancelled.set(true);
        activeApprovalRef.compareAndSet(cur, null);
        dismissApprovalInstance(cur);
    }

    private void dismissApprovalInstance(ActiveApproval ap) {
        if (ap == null) return;
        Runnable action = () -> {
            AlertDialog dlg = ap.dialog;
            if (dlg != null) {
                try { if (dlg.isShowing()) dlg.dismiss(); } catch (Throwable ignored) {}
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else {
            mainHandler.post(action);
        }
    }

    private void tryAutoConnectIfReady(Account account) {
        if (account == null || !config.autoConnect) return;
        synchronized (connectGate) {
            AccountSlot slot = getOrCreateSlotLocked(account.id);
            if (slot.manuallyDisconnected) return;
            MuseFilesNodeClient existing = clients.get(account.id);
            if (existing != null && existing.getState() != MuseFilesNodeClient.ConnectionState.STOPPED) {
                return;
            }
            if (slot.inFlight) return;
            long now = System.currentTimeMillis();
            if ((now - slot.lastAutoConnectAttemptMs) < AUTO_CONNECT_COOLDOWN_MS) return;
            slot.lastAutoConnectAttemptMs = now;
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
        String lang = account.fpLanguage == null ? "" : account.fpLanguage.trim();
        AccountSupplier sup = accountSupplier;
        String ua = sup != null ? sup.resolveUserAgent(account) : JarvisFsClient.DEFAULT_USER_AGENT;
        String model = sup != null ? sup.resolveDeviceModel(account) : "";
        return new MuseFilesNodeClient.EndpointConfig(
                account.id,
                account.name,
                clientId,
                edgeBase,
                vmId,
                effJwt,
                notary,
                ua,
                account.proxy,
                lang,
                model);
    }

    private void connectForAccountAsync(Account account, boolean silentIfMissingCreds, boolean isManual) {
        if (account == null) return;
        final long myEpoch;
        final long myGlobal;
        final long targetId = account.id;
        final Account fallbackAccount = account;
        synchronized (connectGate) {
            if (bgExec.isShutdown()) return;
            AccountSlot slot = getOrCreateSlotLocked(targetId);
            if (isManual) slot.manuallyDisconnected = false;
            myEpoch = ++slot.connectEpoch;
            myGlobal = globalEpoch.get();
            slot.inFlight = true;
            slot.inFlightEpoch = myEpoch;
            slot.inFlightProxy = account.proxy == null ? "" : account.proxy.trim();
        }
        try {
            bgExec.execute(() -> {
                try {
                    if (!isSlotEpochCurrent(targetId, myEpoch, myGlobal)) return;
                    AccountSupplier sup = accountSupplier;
                    Account freshAcct = sup != null ? sup.findAccountById(targetId) : fallbackAccount;
                    if (freshAcct == null || !isSlotEpochCurrent(targetId, myEpoch, myGlobal)) return;

                    MuseFilesNodeClient.EndpointConfig ep = buildEndpointBlocking(freshAcct);
                    if (!isSlotEpochCurrent(targetId, myEpoch, myGlobal)) return;
                    if (ep == null) {
                        if (!silentIfMissingCreds) {
                            toast("[" + freshAcct.name + "] 尚未捕获到 Muse VM 凭据，请先打开该账号对话页");
                        }
                        return;
                    }
                    synchronized (connectGate) {
                        AccountSlot slot = slots.get(targetId);
                        if (slot == null || globalEpoch.get() != myGlobal
                                || slot.connectEpoch != myEpoch || slot.manuallyDisconnected) {
                            return;
                        }
                        AccountSupplier sCheck = accountSupplier;
                        Account latestCheck = sCheck != null ? sCheck.findAccountById(targetId) : freshAcct;
                        if (latestCheck == null) return;
                        String latestProxy = latestCheck.proxy == null ? "" : latestCheck.proxy.trim();
                        if (!latestProxy.equals(ep.rawProxy)) {
                            return;
                        }
                        MuseFilesNodeClient client = getOrCreateClientLocked(targetId);
                        client.start(ep, () -> {
                            if (!isSlotEpochCurrent(targetId, myEpoch, myGlobal)) {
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
                        AccountSlot slot = slots.get(targetId);
                        if (slot != null && slot.inFlightEpoch == myEpoch) {
                            slot.inFlight = false;
                            slot.inFlightProxy = "";
                        }
                    }
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            synchronized (connectGate) {
                AccountSlot slot = slots.get(targetId);
                if (slot != null && slot.inFlightEpoch == myEpoch) {
                    slot.inFlight = false;
                    slot.inFlightProxy = "";
                }
            }
        }
    }

    private boolean isSlotEpochCurrent(long accountId, long expectedEpoch, long expectedGlobal) {
        synchronized (connectGate) {
            AccountSlot slot = slots.get(accountId);
            return globalEpoch.get() == expectedGlobal
                    && slot != null
                    && slot.connectEpoch == expectedEpoch
                    && !slot.manuallyDisconnected;
        }
    }

    /** 后台线程阻塞等待用户在主线程审批对话框做出决定（统一总超时预算 + 账号归属隔离 + 异常/断连必关弹窗）。 */
    private LocalFilesPolicy.ApprovalDecision handleApprovalBlocking(
            LocalFilesPolicy.ApprovalRequest req, long timeoutMs) {
        final long deadlineMs = System.currentTimeMillis() + Math.max(15_000L, timeoutMs);
        try {
            long acquireWait = Math.max(1L, deadlineMs - System.currentTimeMillis());
            if (!approvalDialogLock.tryAcquire(acquireWait, TimeUnit.MILLISECONDS)) {
                return LocalFilesPolicy.ApprovalDecision.DENY;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return LocalFilesPolicy.ApprovalDecision.DENY;
        }
        final ActiveApproval ap = new ActiveApproval(req.accountId);
        try {
            Activity act = hostActivity;
            if (!isAlive(act)) return LocalFilesPolicy.ApprovalDecision.DENY;
            long remainingMs = deadlineMs - System.currentTimeMillis();
            if (remainingMs <= 1_000L) return LocalFilesPolicy.ApprovalDecision.DENY;

            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<LocalFilesPolicy.ApprovalDecision> choice =
                    new AtomicReference<>(LocalFilesPolicy.ApprovalDecision.DENY);
            activeApprovalRef.set(ap);

            mainHandler.post(() -> {
                if (ap.cancelled.get() || !isAlive(act)) {
                    activeApprovalRef.compareAndSet(ap, null);
                    latch.countDown();
                    return;
                }
                String acctTag = (req.accountName != null && !req.accountName.isEmpty())
                        ? ("[" + req.accountName + "] ") : "";
                String title = req.destructive
                        ? "⚠ 永久删除审批 · " + acctTag + req.command
                        : "本地文件操作审批 · " + acctTag + req.command;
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
                    b.setNeutralButton("该账号本次任务放行(5分钟)", (d, w) -> {
                        choice.set(LocalFilesPolicy.ApprovalDecision.ALLOW_FOR_TASK);
                        latch.countDown();
                    });
                }
                AlertDialog dlg = b.create();
                dlg.setOnDismissListener(d -> {
                    activeApprovalRef.compareAndSet(ap, null);
                    latch.countDown();
                });
                ap.dialog = dlg;
                if (ap.cancelled.get()) {
                    activeApprovalRef.compareAndSet(ap, null);
                    latch.countDown();
                    return;
                }
                try {
                    dlg.show();
                } catch (Throwable ignored) {
                    activeApprovalRef.compareAndSet(ap, null);
                    latch.countDown();
                }
            });

            long waitNow = Math.max(1L, deadlineMs - System.currentTimeMillis());
            boolean answered = latch.await(waitNow, TimeUnit.MILLISECONDS);
            if (!answered) {
                ap.cancelled.set(true);
                activeApprovalRef.compareAndSet(ap, null);
                dismissApprovalInstance(ap);
                return LocalFilesPolicy.ApprovalDecision.DENY;
            }
            return choice.get();
        } catch (InterruptedException ie) {
            ap.cancelled.set(true);
            activeApprovalRef.compareAndSet(ap, null);
            dismissApprovalInstance(ap);
            Thread.currentThread().interrupt();
            return LocalFilesPolicy.ApprovalDecision.DENY;
        } finally {
            activeApprovalRef.compareAndSet(ap, null);
            approvalDialogLock.release();
        }
    }

    /** 弹出原生本地文件节点管理弹窗（支持多账号并行连接管理、范围/审批策略、目录管理、13项指令试运行、聚合审计日志）。 */
    public void showManagerDialog(Activity activity, Context themedCtx, Account triggerAccount) {
        if (!isAlive(activity) || triggerAccount == null) return;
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
        tvStatus.setTextSize(13.5f);
        tvStatus.setTypeface(null, Typeface.BOLD);
        tvStatus.setTextColor(textPrimary);
        root.addView(tvStatus);

        TextView tvHome = new TextView(tc);
        tvHome.setTextSize(11.5f);
        tvHome.setTextColor(textMuted);
        tvHome.setPadding(0, dp(tc, 4), 0, dp(tc, 8));
        tvHome.setText("默认隔离工作区 ~ = " + policy.getWorkspaceHome() + "\n支持多账号同时在线，每账号独立代理与隔离隧道，切号不断连。");
        root.addView(tvHome);

        // 批量连接 / 全部断开
        LinearLayout batchRow = new LinearLayout(tc);
        batchRow.setOrientation(LinearLayout.HORIZONTAL);
        Button btnConnectAll = new Button(tc);
        btnConnectAll.setText("⚡ 连接全部就绪");
        btnConnectAll.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        btnConnectAll.setOnClickListener(v -> connectAllReadyAccountsAsync());
        batchRow.addView(btnConnectAll);

        Button btnDisconnectAll = new Button(tc);
        btnDisconnectAll.setText("⏹ 全部断开");
        btnDisconnectAll.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        btnDisconnectAll.setOnClickListener(v -> disconnectAllAccounts(true));
        batchRow.addView(btnDisconnectAll);
        root.addView(batchRow);

        // 多账号独立连接列表
        TextView lblAccounts = new TextView(tc);
        lblAccounts.setText("多账号并行连接管理：");
        lblAccounts.setTypeface(null, Typeface.BOLD);
        lblAccounts.setTextColor(textPrimary);
        lblAccounts.setPadding(0, dp(tc, 10), 0, dp(tc, 4));
        root.addView(lblAccounts);

        LinearLayout accountListBox = new LinearLayout(tc);
        accountListBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(accountListBox);

        Runnable syncUi = () -> {
            AccountSupplier sup = accountSupplier;
            List<Account> all = (sup != null && !sup.getAllAccounts().isEmpty())
                    ? sup.getAllAccounts()
                    : Collections.singletonList(triggerAccount);
            int regCount = getRegisteredCount();
            int actCount = getActiveCount();
            tvStatus.setText("在线文件节点：" + regCount + " / " + all.size() + " 个账号"
                    + (actCount > regCount ? "（另有 " + (actCount - regCount) + " 个连接中）" : ""));
            btnDisconnectAll.setEnabled(actCount > 0);

            accountListBox.removeAllViews();
            for (Account a : all) {
                if (a == null) continue;
                MuseFilesNodeClient.ConnectionState st = getAccountState(a.id);
                String msg = getAccountStatusMessage(a.id);
                boolean active = isActiveState(st);

                LinearLayout row = new LinearLayout(tc);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, dp(tc, 4), 0, dp(tc, 4));

                LinearLayout left = new LinearLayout(tc);
                left.setOrientation(LinearLayout.VERTICAL);
                left.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView tvName = new TextView(tc);
                tvName.setTextSize(12.5f);
                tvName.setTypeface(null, Typeface.BOLD);
                tvName.setTextColor(textPrimary);
                long highlightId = currentAccountId > 0 ? currentAccountId : triggerAccount.id;
                String curTag = (a.id == highlightId) ? " [当前]" : "";
                tvName.setText(a.name + curTag + " · " + stateLabel(st));
                left.addView(tvName);

                TextView tvDetail = new TextView(tc);
                tvDetail.setTextSize(11f);
                tvDetail.setTextColor(textMuted);
                String proxyTag = (a.proxy == null || a.proxy.trim().isEmpty()) ? "直连" : "独立代理";
                tvDetail.setText(proxyTag + " · " + msg);
                left.addView(tvDetail);
                row.addView(left);

                Button btnAcc = new Button(tc);
                btnAcc.setText(active ? "断开" : "连接");
                btnAcc.setOnClickListener(v -> {
                    if (isActiveState(getAccountState(a.id))) {
                        disconnectAccount(a.id, true);
                    } else {
                        connectForAccountAsync(a, false, true);
                    }
                });
                row.addView(btnAcc);
                accountListBox.addView(row);
            }
        };
        syncUi.run();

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
        cbAuto.setText("各账号捕获到 VM 凭据后自动并行连接文件节点");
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
            if (shouldRevoke) revokeAllTaskGrants();
            reregisterAllCapabilitiesAsync();
            toast("已保存策略并同步至全部在线账号");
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
        btnAudit.setText("📋 审计日志 (" + getAggregatedAuditLog().size() + ")");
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

        PoolStateListener listener = (aid, st, msg) -> mainHandler.post(syncUi);
        AlertDialog dlg = new AlertDialog.Builder(activity)
                .setTitle("本地文件节点（支持多账号并行）")
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .create();
        dlg.setOnDismissListener(d -> poolStateListeners.remove(listener));
        try {
            dlg.show();
            poolStateListeners.add(listener);
        } catch (Throwable ignored) {
            poolStateListeners.remove(listener);
        }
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
                        reregisterAllCapabilitiesAsync();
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
                            if (isAllowList) reregisterAllCapabilitiesAsync();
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
                    if (isAllowList) reregisterAllCapabilitiesAsync();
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
        LocalFilesPolicy.Config testerCfg;
        synchronized (configLock) {
            testerCfg = config.copy();
        }
        String defaultTestPath = (testerCfg.scopeMode == LocalFilesPolicy.ScopeMode.ALLOWLIST_ONLY
                && !testerCfg.allowedFolders.isEmpty())
                ? testerCfg.allowedFolders.get(0) : "~";
        etArgs.setText("{\"path\":" + JSONObject.quote(defaultTestPath) + ",\"limit\":10}");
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
        List<LocalFilesPolicy.AuditEntry> entries = getAggregatedAuditLog();
        SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss", Locale.US);
        StringBuilder sb = new StringBuilder();
        if (entries.isEmpty()) {
            sb.append("暂无本地文件节点调用记录。");
        } else {
            for (int i = entries.size() - 1; i >= 0; i--) {
                LocalFilesPolicy.AuditEntry e = entries.get(i);
                String acctTag = (e.accountName != null && !e.accountName.isEmpty()) ? ("[" + e.accountName + "] ") : "";
                sb.append('[').append(fmt.format(new Date(e.timestampMs))).append("] ")
                        .append(e.ok ? "[OK] " : "[ERR] ")
                        .append(acctTag).append(e.command).append(" (").append(e.durationMs).append("ms)\n")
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
                    clearAggregatedAuditLog();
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
