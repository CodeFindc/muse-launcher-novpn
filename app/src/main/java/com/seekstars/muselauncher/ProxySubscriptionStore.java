package com.seekstars.muselauncher;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 代理订阅与节点库持久化存储（纯 Java 逻辑，复用 KeyValueStore + ProxyCrypto 加密）。
 *
 * - 订阅 URL 与节点 rawUri 在落盘前通过 ProxyCrypto（Android Keystore AES/GCM）加密，
 *   内存中保持明文供节点匹配、配置生成与桥接使用；
 * - 支持多关键词/订阅分组筛选节点；
 * - 支持订阅刷新后按 (subId + nodeName) 自动同步更新已绑定账号的节点 URI。
 */
public class ProxySubscriptionStore {

    private static final String PREFS = "proxy_subscriptions";
    private static final String KEY_SUBS = "subscriptions";
    private static final String KEY_NODES = "nodes";
    private static volatile ProxySubscriptionStore INSTANCE;

    private final KeyValueStore prefs;
    private final ProxyCrypto crypto;
    private final List<ProxySubscription> subscriptions = new ArrayList<>();
    private final List<ProxyNode> nodes = new ArrayList<>();
    private boolean legacyNeedsMigration = false;

    /** 进程级缓存单例：避免每次打开全局设置/账号配置重复反序列化与解密。 */
    public static ProxySubscriptionStore getInstance(Context ctx) {
        ProxySubscriptionStore hit = INSTANCE;
        if (hit != null) return hit;
        synchronized (ProxySubscriptionStore.class) {
            if (INSTANCE == null) {
                INSTANCE = new ProxySubscriptionStore(ctx.getApplicationContext());
            }
            return INSTANCE;
        }
    }

    /** 应用启动后在后台预热单例（含旧版逐条加密自动迁移），确保点开全局设置 0ms 响应。 */
    public static void warmUpAsync(Context ctx) {
        if (ctx == null) return;
        final Context app = ctx.getApplicationContext();
        new Thread(() -> getInstance(app), "sub-store-warmup").start();
    }

    public ProxySubscriptionStore(Context ctx) {
        this(new SharedPreferencesStore(ctx, PREFS), new ProxyCrypto());
    }

    public ProxySubscriptionStore(KeyValueStore store) {
        this(store, new ProxyCrypto());
    }

    public ProxySubscriptionStore(KeyValueStore store, ProxyCrypto crypto) {
        this.prefs = store;
        this.crypto = crypto != null ? crypto : new ProxyCrypto();
        load();
    }

    public synchronized void reload() {
        load();
    }

    private void load() {
        subscriptions.clear();
        nodes.clear();
        legacyNeedsMigration = false;
        String rawSubsStored = prefs.getString(KEY_SUBS, "[]");
        String rawNodesStored = prefs.getString(KEY_NODES, "[]");
        boolean subsBulkEnc = ProxyCrypto.isEncrypted(rawSubsStored);
        boolean nodesBulkEnc = ProxyCrypto.isEncrypted(rawNodesStored);
        // 支持整块加密（新格式：1次 AES/GCM）并向下兼容旧版逐条加密格式
        String subsJson = decryptIfNeeded(rawSubsStored);
        String nodesJson = decryptIfNeeded(rawNodesStored);
        if (subsJson.isEmpty()) subsJson = "[]";
        if (nodesJson.isEmpty()) nodesJson = "[]";
        try {
            JSONArray arr = new JSONArray(subsJson);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "").trim();
                if (id.isEmpty()) continue;
                String storedUrl = o.optString("url", "");
                if (!subsBulkEnc && ProxyCrypto.isEncrypted(storedUrl)) legacyNeedsMigration = true;
                String url = decryptIfNeeded(storedUrl);
                subscriptions.add(new ProxySubscription(
                        id,
                        o.optString("name", ""),
                        url,
                        o.optLong("updatedAtMs", 0L),
                        o.optInt("nodeCount", 0),
                        o.optString("format", ""),
                        o.optString("trafficInfo", "")
                ));
            }
        } catch (Exception ignored) {
        }
        try {
            JSONArray arr = new JSONArray(nodesJson);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String storedUri = o.optString("rawUri", "");
                if (!nodesBulkEnc && ProxyCrypto.isEncrypted(storedUri)) legacyNeedsMigration = true;
                String rawUri = decryptIfNeeded(storedUri);
                if (rawUri.isEmpty()) continue;
                nodes.add(new ProxyNode(
                        o.optString("id", ""),
                        o.optString("subscriptionId", ""),
                        o.optString("name", ""),
                        o.optString("protocol", ""),
                        o.optString("server", ""),
                        o.optInt("port", 0),
                        rawUri
                ));
            }
        } catch (Exception ignored) {
        }
        // 自动将旧版逐条加密迁移为整块加密，彻底消除后续读取卡顿
        if (legacyNeedsMigration && (!subscriptions.isEmpty() || !nodes.isEmpty())) {
            legacyNeedsMigration = false;
            persist();
        }
    }

    private boolean persist() {
        try {
            JSONArray subArr = new JSONArray();
            for (ProxySubscription s : subscriptions) {
                JSONObject o = new JSONObject();
                o.put("id", s.id);
                o.put("name", s.name);
                o.put("url", s.url);
                o.put("updatedAtMs", s.updatedAtMs);
                o.put("nodeCount", s.nodeCount);
                o.put("format", s.format);
                o.put("trafficInfo", s.trafficInfo);
                subArr.put(o);
            }
            JSONArray nodeArr = new JSONArray();
            for (ProxyNode n : nodes) {
                JSONObject o = new JSONObject();
                o.put("id", n.id);
                o.put("subscriptionId", n.subscriptionId);
                o.put("name", n.name);
                o.put("protocol", n.protocol);
                o.put("server", n.server);
                o.put("port", n.port);
                o.put("rawUri", n.rawUri);
                nodeArr.put(o);
            }
            // 整块 AES/GCM 加密（仅 2 次加解密，避免 200+ 节点逐条走硬件 Keystore 造成主线程卡死）
            Map<String, Object> vals = new HashMap<>();
            vals.put(KEY_SUBS, encryptSensitive(subArr.toString()));
            vals.put(KEY_NODES, encryptSensitive(nodeArr.toString()));
            return prefs.commitAll(vals);
        } catch (Exception e) {
            return false;
        }
    }

    private String encryptSensitive(String plain) {
        if (plain == null || plain.isEmpty()) return "";
        String enc = crypto.encrypt(plain);
        return enc != null ? enc : plain;
    }

    private String decryptIfNeeded(String stored) {
        if (stored == null || stored.isEmpty()) return "";
        if (!ProxyCrypto.isEncrypted(stored)) return stored;
        String plain = crypto.decrypt(stored);
        return plain != null ? plain : "";
    }

    public synchronized List<ProxySubscription> allSubscriptions() {
        return new ArrayList<>(subscriptions);
    }

    public synchronized ProxySubscription findSubscription(String subId) {
        if (subId == null) return null;
        for (ProxySubscription s : subscriptions) {
            if (subId.equals(s.id)) return s;
        }
        return null;
    }

    public synchronized List<ProxyNode> allNodes() {
        return new ArrayList<>(nodes);
    }

    public synchronized int totalNodeCount() {
        return nodes.size();
    }

    public synchronized List<ProxyNode> nodesForSubscription(String subId) {
        List<ProxyNode> out = new ArrayList<>();
        if (subId == null || subId.isEmpty()) return allNodes();
        for (ProxyNode n : nodes) {
            if (subId.equals(n.subscriptionId)) out.add(n);
        }
        return out;
    }

    /** 按关键词与可选订阅 ID 过滤节点列表。 */
    public synchronized List<ProxyNode> searchNodes(String query, String subIdFilter) {
        Map<String, String> subNames = new HashMap<>();
        for (ProxySubscription s : subscriptions) {
            subNames.put(s.id, s.name);
        }
        List<ProxyNode> out = new ArrayList<>();
        for (ProxyNode n : nodes) {
            if (subIdFilter != null && !subIdFilter.isEmpty()
                    && !subIdFilter.equals(n.subscriptionId)) {
                continue;
            }
            if (n.matchesQuery(query, subNames.get(n.subscriptionId))) {
                out.add(n);
            }
        }
        return out;
    }

    /** 按原始 URI 反查节点（用于配置页展示友好节点名）。 */
    public synchronized ProxyNode findNodeByRawUri(String rawUri) {
        if (rawUri == null || rawUri.trim().isEmpty()) return null;
        String target = rawUri.trim();
        for (ProxyNode n : nodes) {
            if (target.equals(n.rawUri)) return n;
        }
        return null;
    }

    public static String newSubscriptionId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    /** 新增或覆盖更新一个订阅及其全部节点。 */
    public synchronized boolean upsertSubscription(ProxySubscription sub, List<ProxyNode> parsedNodes) {
        if (sub == null || sub.id.isEmpty()) return false;
        List<ProxyNode> normalizedNodes = new ArrayList<>();
        if (parsedNodes != null) {
            for (ProxyNode n : parsedNodes) {
                if (n == null || n.rawUri.isEmpty()) continue;
                normalizedNodes.add(n.withSubscriptionId(sub.id));
            }
        }
        sub.nodeCount = normalizedNodes.size();

        int idx = -1;
        for (int i = 0; i < subscriptions.size(); i++) {
            if (sub.id.equals(subscriptions.get(i).id)) {
                idx = i;
                break;
            }
        }
        if (idx >= 0) subscriptions.set(idx, sub);
        else subscriptions.add(sub);

        nodes.removeIf(n -> sub.id.equals(n.subscriptionId));
        nodes.addAll(normalizedNodes);
        return persist();
    }

    /** 删除订阅及其全部节点。 */
    public synchronized boolean removeSubscription(String subId) {
        if (subId == null || subId.isEmpty()) return false;
        boolean removed = subscriptions.removeIf(s -> subId.equals(s.id));
        nodes.removeIf(n -> subId.equals(n.subscriptionId));
        return removed && persist();
    }

    /**
     * 订阅刷新后，自动同步已绑定该订阅同名节点的账号代理 URI。
     * 返回实际更新的账号数。
     */
    public synchronized int syncBoundAccounts(AccountsStore accountsStore, String subId) {
        if (accountsStore == null || subId == null || subId.isEmpty()) return 0;
        Map<String, ProxyNode> byName = new HashMap<>();
        for (ProxyNode n : nodes) {
            if (subId.equals(n.subscriptionId)) {
                byName.putIfAbsent(n.displayName(), n);
            }
        }
        if (byName.isEmpty()) return 0;

        int updated = 0;
        for (Account a : accountsStore.all()) {
            if (a == null || !subId.equals(a.proxySubId)) continue;
            if (a.proxyNodeName == null || a.proxyNodeName.isEmpty()) continue;
            ProxyNode fresh = byName.get(a.proxyNodeName);
            if (fresh != null && !fresh.rawUri.equals(a.proxy)) {
                a.proxy = fresh.rawUri;
                updated++;
            }
        }
        if (updated > 0) {
            accountsStore.save();
        }
        return updated;
    }
}
