package com.seekstars.muselauncher;

import android.content.Context;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 账号元数据持久化。各账号的登录数据由 WebView Profile 负责持久化。
 *
 * 防损设计（M3）：
 * - 每次成功保存前，把上一次的 list 值滚动备份到 list_prev；
 * - list 解析失败时：原始值留底到 list_corrupt（可人工找回），并尝试从 list_prev 自愈；
 * - 单条账号数据损坏只跳过该条，不影响其余；
 * - loadNotice 通过 takeLoadNotice() 上抛给 UI 提示用户。
 */
public class AccountsStore {
    private static final String PREFS = "accounts";
    private static final String KEY_FULLSCREEN = "fullscreen";
    private static final String KEY_THEME = "theme_mode";
    private static final String KEY_DOWNLOAD_TREE_URI = "download_tree_uri";
    private static final String KEY_LAST_UPDATE_CHECK = "last_update_check_ms";
    private static final String KEY_SKIPPED_UPDATE_TAG = "skipped_update_tag";
    private static final String KEY_AUTO_APPROVE = "auto_approve";
    private static final String KEY_AUTO_APPROVE_LEVEL = "auto_approve_level";
    private static final String KEY_TASK_BOARD_ENABLED = "task_board_enabled";
    private static final String KEY_SHARED_SPACE_ENABLED = "shared_space_enabled_v2";
    private static final String KEY_SHARED_AUTO_ARCHIVE = "shared_space_auto_archive";
    private static final String KEY_LANGUAGE = "app_language";
    private static final String KEY_WEBVIEW_CAPACITY = "webview_capacity";
    private static final String KEY_BG_KEEP_ALIVE = "bg_keep_alive";
    private static final String KEY_FINGERPRINT_ISOLATION = "fingerprint_isolation";

    private final KeyValueStore prefs;
    private final ProxyCrypto proxyCrypto;
    private final List<Account> accounts = new ArrayList<>();
    private long nextId = 1;
    private long currentId = -1;
    private String loadNotice;
    private boolean proxyDecryptFailed = false;

    public AccountsStore(Context ctx) {
        this(new SharedPreferencesStore(ctx, PREFS), new ProxyCrypto());
    }

    /** 测试用：注入任意键值实现（代理加密走默认 Keystore，JVM 上不可用时降级明文） */
    public AccountsStore(KeyValueStore store) {
        this(store, new ProxyCrypto());
    }

    /** 测试用：注入键值实现 + 代理加密实现（可注入内存密钥测加解密）。 */
    public AccountsStore(KeyValueStore store, ProxyCrypto crypto) {
        prefs = store;
        proxyCrypto = crypto != null ? crypto : new ProxyCrypto();
        load();
    }

    public synchronized void reload() {
        load();
    }

    private void load() {
        loadNotice = null;
        proxyDecryptFailed = false;
        accounts.clear();
        boolean needsMigration = false;
        List<Account> parsed = AccountJsonCodec.fromJsonOrNull(prefs.getString("list", "[]"));
        if (parsed == null) {
            String raw = prefs.getString("list", "");
            if (raw != null && !raw.isEmpty() && !"[]".equals(raw)) {
                // 原始数据留底，避免被后续保存彻底覆盖，人工可找回
                prefs.putString("list_corrupt", raw);
                loadNotice = "corrupt";
            }
            // 尝试从上一次保存前的备份自愈
            List<Account> recovered = AccountJsonCodec.fromJsonOrNull(prefs.getString("list_prev", null));
            if (recovered != null && !recovered.isEmpty()) {
                needsMigration = decryptProxies(recovered);
                accounts.addAll(recovered);
                loadNotice = "recovered";
                // 只写回 list 主键。此时 nextId/currentId 还没从磁盘读入，
                // 绝不能走完整 save()（会用字段默认值 nextId=1 覆盖真实值，造成 id 冲突）
                String json = toPersistedJson(accounts);
                if (json != null) prefs.putString("list", json);
            }
        } else {
            needsMigration = decryptProxies(parsed);
            accounts.addAll(parsed);
        }
        nextId = prefs.getLong("nextId", 1);
        currentId = prefs.getLong("currentId", -1);
        if (accounts.isEmpty()) {
            currentId = -1;
        } else if (findById(currentId) == null) {
            currentId = accounts.get(0).id;
        }
        if (proxyDecryptFailed) loadNotice = "proxy-decrypt";
        if (needsMigration) saveMigrated();
    }

    // ---------- 代理凭据加密 ----------

    private String toPersistedProxy(String proxy) {
        if (proxy == null) return "";
        if (!ProxyCrypto.hasCredentials(proxy)) return proxy;
        String enc = proxyCrypto.encrypt(proxy);
        if (enc != null) return enc;
        return proxy;
    }

    private boolean decryptProxies(List<Account> list) {
        boolean needsMigration = false;
        for (Account a : list) {
            if (a.proxy == null) {
                a.proxy = "";
                continue;
            }
            if (ProxyCrypto.isEncrypted(a.proxy)) {
                String plain = proxyCrypto.decrypt(a.proxy);
                if (plain == null) {
                    proxyDecryptFailed = true;
                    a.proxy = "";
                } else {
                    a.proxy = plain;
                }
            } else if (ProxyCrypto.hasCredentials(a.proxy)) {
                needsMigration = true;
            }
        }
        return needsMigration;
    }

    private String toPersistedJson(List<Account> list) {
        List<Account> copies = new ArrayList<>();
        for (Account a : list) {
            Account c = new Account(a.id, a.name);
            c.avatar = a.avatar;
            c.hasImage = a.hasImage;
            c.shortcutToken = a.shortcutToken;
            c.proxy = toPersistedProxy(a.proxy);
            c.proxySubId = a.proxySubId == null ? "" : a.proxySubId;
            c.proxyNodeName = a.proxyNodeName == null ? "" : a.proxyNodeName;
            c.fpSeed = a.fpSeed == null ? "" : a.fpSeed;
            c.fpTimezone = a.fpTimezone == null ? "" : a.fpTimezone;
            c.fpLanguage = a.fpLanguage == null ? "" : a.fpLanguage;
            c.fpDeviceModel = a.fpDeviceModel == null ? "" : a.fpDeviceModel;
            c.tags = a.tags != null ? new ArrayList<>(a.tags) : new ArrayList<>();
            copies.add(c);
        }
        return AccountJsonCodec.toJson(copies);
    }

    private void saveMigrated() {
        String json = toPersistedJson(accounts);
        if (json == null) return;
        Map<String, Object> vals = new HashMap<>();
        vals.put("list", json);
        vals.put("list_prev", json);
        vals.put("nextId", nextId);
        vals.put("currentId", currentId);
        prefs.commitAll(vals);
    }

    public synchronized boolean save() {
        try {
            String json = toPersistedJson(accounts);
            if (json == null) return false;
            Map<String, Object> vals = new HashMap<>();
            String prevList = prefs.getString("list", null);
            if (prevList != null) vals.put("list_prev", prevList);
            vals.put("list", json);
            vals.put("nextId", nextId);
            vals.put("currentId", currentId);
            if (prefs.commitAll(vals)) return true;
        } catch (Exception ignored) {
        }
        load(); // 不发布未保存的账号配置或快捷方式令牌
        return false;
    }

    /**
     * 取走本次加载的结果提示：null=正常，"recovered"=已从备份自愈，"corrupt"=损坏已留底。
     * 取走后清空，避免重复提示。
     */
    public synchronized String takeLoadNotice() {
        String n = loadNotice;
        loadNotice = null;
        return n;
    }

    public synchronized List<Account> all() {
        return accounts;
    }

    public synchronized Account findById(long id) {
        for (Account a : accounts) {
            if (a.id == id) return a;
        }
        return null;
    }

    public synchronized long getCurrentId() {
        return currentId;
    }

    /** 新建账号，默认名 "Muse N"（N 与账号 id 一致），同时生成持久化固定设备指纹种子。 */
    public synchronized Account addDefault() {
        Account a = new Account(nextId, "Muse " + nextId);
        a.fpSeed = FingerprintProfile.generateSeed();
        nextId++;
        accounts.add(a);
        currentId = a.id;
        save();
        return a;
    }

    /** 新建账号并继承指定代理（国内直连 muse.ai 不通，新环境沿用可用网络路径），返回新账号。 */
    public synchronized Account addDefault(String inheritProxy) {
        Account a = addDefault();
        if (inheritProxy != null && !inheritProxy.isEmpty()) {
            a.proxy = inheritProxy;
            save();
        }
        return a;
    }

    public synchronized boolean rename(long id, String name) {
        Account a = findById(id);
        if (a == null) return false;
        a.name = name;
        return save();
    }

    public synchronized boolean remove(long id) {
        Account a = findById(id);
        if (a != null) accounts.remove(a);
        if (currentId == id) {
            currentId = accounts.isEmpty() ? -1 : accounts.get(0).id;
        }
        return save();
    }

    private int indexOf(long id) {
        for (int i = 0; i < accounts.size(); i++) {
            if (accounts.get(i).id == id) return i;
        }
        return -1;
    }

    /**
     * 拖动排序：把账号移到目标位置。toIndex 越界时 clamp 到首/末位；
     * 账号不存在或目标就是原位置时返回 false（不写盘）。
     * 顺序随 list JSON 一起 save() 持久化，重启后仍在；
     * 只改顺序，不动账号的登录数据、代理、改名等字段。
     */
    public synchronized boolean move(long id, int toIndex) {
        int from = indexOf(id);
        if (from < 0) return false;
        int target = Math.max(0, Math.min(toIndex, accounts.size() - 1));
        if (target == from) return false;
        Account a = accounts.remove(from);
        accounts.add(target, a);
        return save();
    }

    /** 上移一位；已在首位时返回 false */
    public synchronized boolean moveUp(long id) {
        int i = indexOf(id);
        if (i <= 0) return false;
        return move(id, i - 1);
    }

    /** 下移一位；已在末位时返回 false */
    public synchronized boolean moveDown(long id) {
        int i = indexOf(id);
        if (i < 0 || i >= accounts.size() - 1) return false;
        return move(id, i + 1);
    }

    /**
     * 导入备份的账号列表（AccountBackup.parseImport 的结果）。
     * 按 id 去重合并（upsert）：id 已存在的账号原地更新名称、代理、标签、文字头像，不新建账号；
     * id 不存在时追加为新账号（保留原 id，非法 id 时分配新 id）。
     */
    public synchronized int importAccounts(List<Account> imported) {
        if (imported == null || imported.isEmpty()) return 0;
        int count = 0;
        for (Account src : imported) {
            if (src == null) continue;
            String name = src.name == null || src.name.isEmpty()
                    ? "Muse " + nextId : src.name;
            Account existing = src.id > 0 ? findById(src.id) : null;
            if (existing != null) {
                existing.name = name;
                existing.avatar = src.avatar == null || src.avatar.isEmpty() ? "m" : src.avatar;
                existing.hasImage = false;
                existing.shortcutToken = null;
                existing.proxy = src.proxy == null ? "" : src.proxy;
                existing.proxySubId = src.proxySubId == null ? "" : src.proxySubId;
                existing.proxyNodeName = src.proxyNodeName == null ? "" : src.proxyNodeName;
                if (src.fpSeed != null && !src.fpSeed.isEmpty()) existing.fpSeed = src.fpSeed;
                existing.fpTimezone = src.fpTimezone == null ? "" : src.fpTimezone;
                existing.fpLanguage = src.fpLanguage == null ? "" : src.fpLanguage;
                existing.fpDeviceModel = src.fpDeviceModel == null ? "" : src.fpDeviceModel;
                existing.tags = src.tags != null ? new ArrayList<>(src.tags) : new ArrayList<>();
                count++;
                continue;
            }
            long id = src.id;
            if (id <= 0) {
                id = nextId++;
            } else if (id >= nextId) {
                nextId = id + 1;
            }
            Account a = new Account(id, name);
            a.avatar = src.avatar == null || src.avatar.isEmpty() ? "m" : src.avatar;
            a.hasImage = false;
            a.shortcutToken = null;
            a.proxy = src.proxy == null ? "" : src.proxy;
            a.proxySubId = src.proxySubId == null ? "" : src.proxySubId;
            a.proxyNodeName = src.proxyNodeName == null ? "" : src.proxyNodeName;
            a.fpSeed = (src.fpSeed != null && !src.fpSeed.isEmpty()) ? src.fpSeed : FingerprintProfile.generateSeed();
            a.fpTimezone = src.fpTimezone == null ? "" : src.fpTimezone;
            a.fpLanguage = src.fpLanguage == null ? "" : src.fpLanguage;
            a.fpDeviceModel = src.fpDeviceModel == null ? "" : src.fpDeviceModel;
            a.tags = src.tags != null ? new ArrayList<>(src.tags) : new ArrayList<>();
            accounts.add(a);
            count++;
        }
        if (count == 0) return 0;
        if (currentId == -1 || findById(currentId) == null) {
            currentId = accounts.get(0).id;
        }
        save();
        return count;
    }

    public synchronized void setCurrent(long id) {
        if (currentId == id) return; // 无变化不写盘
        currentId = id;
        // M4: 只写 currentId 独立键，不再全量序列化账号列表（账号多时切换零开销）
        prefs.putLong("currentId", id);
    }

    public boolean isFullscreen() {
        return prefs.getBoolean(KEY_FULLSCREEN, false);
    }

    public void setFullscreen(boolean v) {
        prefs.putBoolean(KEY_FULLSCREEN, v);
    }

    /** 默认夜间模式，切到日间存 "light"，切回夜间存 "dark" */
    public boolean isDarkTheme() {
        return !"light".equals(prefs.getString(KEY_THEME, "dark"));
    }

    public void setDarkTheme(boolean dark) {
        prefs.putString(KEY_THEME, dark ? "dark" : "light");
    }

    /** 自定义下载目录（SAF Tree URI）；空串表示使用默认目录（相册 / Download/Muse） */
    public String getDownloadTreeUri() {
        String v = prefs.getString(KEY_DOWNLOAD_TREE_URI, "");
        return v == null ? "" : v;
    }

    public void setDownloadTreeUri(String treeUri) {
        prefs.putString(KEY_DOWNLOAD_TREE_URI, treeUri == null ? "" : treeUri.trim());
    }

    public long getLastUpdateCheckAt() {
        return prefs.getLong(KEY_LAST_UPDATE_CHECK, 0L);
    }

    public void setLastUpdateCheckAt(long timestampMs) {
        prefs.putLong(KEY_LAST_UPDATE_CHECK, Math.max(0L, timestampMs));
    }

    public String getSkippedUpdateTag() {
        String v = prefs.getString(KEY_SKIPPED_UPDATE_TAG, "");
        return v == null ? "" : v;
    }

    public void setSkippedUpdateTag(String tag) {
        prefs.putString(KEY_SKIPPED_UPDATE_TAG, tag == null ? "" : tag.trim());
    }

    /** 自动审批助手等级（0=关闭，1=仅当前页，2=多账号同步，3=全后台保活；默认 0） */
    public int getAutoApproveLevel() {
        long stored = prefs.getLong(KEY_AUTO_APPROVE_LEVEL, -1L);
        if (stored >= 0L) return AutoApproveHelper.clampLevel((int) stored);
        return prefs.getBoolean(KEY_AUTO_APPROVE, false)
                ? AutoApproveHelper.LEVEL_FOREGROUND
                : AutoApproveHelper.LEVEL_OFF;
    }

    public void setAutoApproveLevel(int level) {
        int clamped = AutoApproveHelper.clampLevel(level);
        prefs.putLong(KEY_AUTO_APPROVE_LEVEL, clamped);
        prefs.putBoolean(KEY_AUTO_APPROVE, clamped > AutoApproveHelper.LEVEL_OFF);
    }

    public boolean isAutoApproveEnabled() {
        return getAutoApproveLevel() > AutoApproveHelper.LEVEL_OFF;
    }

    public void setAutoApproveEnabled(boolean enabled) {
        setAutoApproveLevel(enabled ? AutoApproveHelper.LEVEL_FOREGROUND : AutoApproveHelper.LEVEL_OFF);
    }

    /** 主任务面板是否开启（默认关闭，仅在全局设置主动开启后启用任务探针与面板入口） */
    public synchronized boolean isTaskBoardEnabled() {
        return prefs.getBoolean(KEY_TASK_BOARD_ENABLED, false);
    }

    public synchronized void setTaskBoardEnabled(boolean enabled) {
        prefs.putBoolean(KEY_TASK_BOARD_ENABLED, enabled);
    }

    /** 本地共享区面板是否开启（联合工作组已覆盖绝大多数跨号接力场景，默认关闭以精简侧栏，可按需在全局设置开启） */
    public synchronized boolean isSharedSpaceEnabled() {
        return prefs.getBoolean(KEY_SHARED_SPACE_ENABLED, false);
    }

    public synchronized void setSharedSpaceEnabled(boolean enabled) {
        prefs.putBoolean(KEY_SHARED_SPACE_ENABLED, enabled);
    }

    /** 是否自动将各账号下载的文件收录一份到当前共享工作区（默认关闭，一键切换） */
    public synchronized boolean isSharedSpaceAutoArchive() {
        return prefs.getBoolean(KEY_SHARED_AUTO_ARCHIVE, false);
    }

    public synchronized void setSharedSpaceAutoArchive(boolean enabled) {
        prefs.putBoolean(KEY_SHARED_AUTO_ARCHIVE, enabled);
    }

    /** 界面语言偏好：system（跟随系统，默认）/ zh（简体中文）/ en（English） */
    public synchronized String getLanguage() {
        return LocaleHelper.normalize(prefs.getString(KEY_LANGUAGE, LocaleHelper.LANG_SYSTEM));
    }

    public synchronized void setLanguage(String language) {
        prefs.putString(KEY_LANGUAGE, LocaleHelper.normalize(language));
    }

    /** 多号常驻 WebView 上限：0=自动（按内存），其他正整数为手动档位（6 / 10 / 16 / 99=不限） */
    public synchronized int getWebViewCapacity() {
        long v = prefs.getLong(KEY_WEBVIEW_CAPACITY, 0L);
        return v <= 0L ? 0 : (int) Math.min(v, 99L);
    }

    public synchronized void setWebViewCapacity(int cap) {
        prefs.putLong(KEY_WEBVIEW_CAPACITY, cap <= 0 ? 0L : Math.min(cap, 99));
    }

    /** 是否开启后台持续保活服务（挂轻量前台通知，退到后台/锁屏不暂停 WebView 与定时器） */
    public synchronized boolean isBgKeepAliveEnabled() {
        return prefs.getBoolean(KEY_BG_KEEP_ALIVE, false);
    }

    public synchronized void setBgKeepAliveEnabled(boolean enabled) {
        prefs.putBoolean(KEY_BG_KEEP_ALIVE, enabled);
    }

    /** 是否开启多号独立设备指纹隔离（每号持久化固定机型/UA/WebGL/Canvas/Audio/WebRTC） */
    public synchronized boolean isFingerprintIsolationEnabled() {
        return prefs.getBoolean(KEY_FINGERPRINT_ISOLATION, false);
    }

    public synchronized void setFingerprintIsolationEnabled(boolean enabled) {
        prefs.putBoolean(KEY_FINGERPRINT_ISOLATION, enabled);
    }
}
