package com.seekstars.muselauncher;

import android.content.Context;
import android.content.SharedPreferences;
import android.webkit.CookieManager;

import androidx.webkit.Profile;
import androidx.webkit.ProfileStore;
import androidx.webkit.WebViewFeature;

import org.json.JSONObject;

import java.net.URI;
import java.net.URLDecoder;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 按账号管理并自动捕获 Jarvis FS 凭据与目录状态，并在网页「System files」页面自动注入上传按钮：
 * - 捕获通道 A：WebView shouldInterceptRequest 原生拦截（URL + Authorization/自定义 JWT 头 + Query Token）；
 * - 捕获通道 B：DocumentStart JS Hook 拦截 fetch / XHR（含相对路径、Next.js Server Action、text/x-component RSC、
 *   JSON 响应体）、WebSocket（握手 URL、protocols、WebSocket.prototype.send 及下行消息）、三段式 JWT 通用扫描与
 *   Payload 声明过滤、self.__next_f / __NEXT_DATA__ / document.cookie / performance resource / storage；
 * - 诊断追踪：按账号保留最近 40 条脱敏网络/JWT 观测轨迹，供 FileManagerActivity 一键诊断真实协议；
 * - 双向同步：受信任源页面可从原生回填已保存的凭据，避免页面刷新后丢失；
 * - 客户端侧上传：System files 上传按钮直接唤起原生 FileManagerActivity（JarvisFsClient /fs/upload），
 *   聊天页提供「📎 客户端上传」浮动按钮：原生按官方客户端协议上传后注入 file_ref，
 *   页面发送 chat.stream 时自动附带；已有对话也可「仅发附件」。
 */
public final class JarvisSessionStore {

    public static final String PREF_NAME = "jarvis_fs_prefs";
    public static final String KEY_BASE_URL_PREFIX = "base_url_";
    public static final String KEY_VM_HOST_PREFIX = "vm_host_";
    public static final String KEY_VM_ID_PREFIX = "vm_id_";
    public static final String KEY_NOTARY_PREFIX = "notary_";
    public static final String KEY_NOTARY_ENC_PREFIX = "notary_enc_";
    public static final String KEY_NOISE_TOKEN_PREFIX = "noise_token_";
    public static final String KEY_NOISE_TOKEN_ENC_PREFIX = "noise_token_enc_";
    public static final String KEY_JWT_ENC_PREFIX = "vm_jwt_enc_";
    public static final String VIRTUAL_WEB_UPLOAD_PREFIX = "/__muse_web_upload__/";
    private static final int MAX_TRACE_ENTRIES = 80;

    public static final class Credentials {
        public final String baseUrl;
        public final String jwt;
        public final String lastDir;
        public final String vmHost;

        public Credentials(String baseUrl, String jwt, String lastDir) {
            this(baseUrl, jwt, lastDir, "");
        }

        public Credentials(String baseUrl, String jwt, String lastDir, String vmHost) {
            this.baseUrl = baseUrl == null ? "" : baseUrl;
            this.jwt = jwt == null ? "" : jwt;
            this.lastDir = (lastDir == null || lastDir.trim().isEmpty())
                    ? "workspace/user/files" : lastDir.trim();
            this.vmHost = vmHost == null ? "" : vmHost.trim();
        }

        public boolean hasBaseUrl() {
            return !baseUrl.isEmpty();
        }

        /** 是否为可用的 VM 网关 baseUrl（排除 muse.ai / meta.ai 等 Web 主机）。 */
        public boolean hasValidBaseUrl() {
            return JarvisFsClient.isValidFsBaseUrl(baseUrl);
        }

        public boolean isReady() {
            return hasValidBaseUrl() && !jwt.isEmpty();
        }

        /** 裸 https://muse.ai/ 在无 JWT 时容易误触发 403，不应自动盲连。 */
        public boolean isBareMuseRootWithoutJwt() {
            return jwt.isEmpty() && ("https://muse.ai/".equalsIgnoreCase(baseUrl)
                    || "https://muse.ai".equalsIgnoreCase(baseUrl));
        }
    }

    public static final class CaptureDiag {
        public final String lastObservedUrl;
        public final String lastSource;
        public final long updatedAtMs;

        public CaptureDiag(String lastObservedUrl, String lastSource, long updatedAtMs) {
            this.lastObservedUrl = lastObservedUrl == null ? "" : lastObservedUrl;
            this.lastSource = lastSource == null ? "" : lastSource;
            this.updatedAtMs = updatedAtMs;
        }
    }

    private static final ConcurrentHashMap<Long, String> BASE_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, String> JWT_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, String> DIR_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, String> VM_HOST_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, String> VM_ID_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, String> NOTARY_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, String> NOISE_TOKEN_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, CaptureDiag> DIAG_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, ArrayDeque<String>> TRACE_CACHE = new ConcurrentHashMap<>();
    private static final ExecutorService IO_EXEC = new ThreadPoolExecutor(
            0, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    private static final ProxyCrypto CRYPTO = new ProxyCrypto();

    private JarvisSessionStore() {}

    /** 从内存或持久化存储加载账号凭据（含 Keystore 解密，建议在后台线程调用）。 */
    public static Credentials loadBlocking(Context ctx, long accountId) {
        if (ctx == null || accountId <= 0) return new Credentials("", "", null);
        String base = BASE_CACHE.get(accountId);
        String jwt = JWT_CACHE.get(accountId);
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        if (base == null) {
            base = sp.getString(KEY_BASE_URL_PREFIX + accountId, "");
            if (base != null && !base.isEmpty()) BASE_CACHE.put(accountId, base);
        }
        if (jwt == null) {
            String enc = sp.getString(KEY_JWT_ENC_PREFIX + accountId, "");
            if (enc != null && !enc.isEmpty()) {
                String dec = CRYPTO.decrypt(enc);
                if (dec != null && !dec.isEmpty()) {
                    jwt = dec;
                    JWT_CACHE.put(accountId, dec);
                }
            }
        }
        return new Credentials(base == null ? "" : base, jwt == null ? "" : jwt, DIR_CACHE.get(accountId),
                getVmHost(ctx, accountId));
    }

    /** 原生 /fs/* 通道使用的 VM 主机（<vm_id>.metaaivm.com）；从捕获的 vm_ws_url / /v1/noise?vm_id= 识别。 */
    public static String getVmHost(Context ctx, long accountId) {
        if (accountId <= 0) return "";
        String host = VM_HOST_CACHE.get(accountId);
        if ((host == null || host.isEmpty()) && ctx != null) {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            host = sp.getString(KEY_VM_HOST_PREFIX + accountId, "");
            if (host != null && !host.isEmpty()) VM_HOST_CACHE.put(accountId, host);
        }
        if (host == null || host.isEmpty()) {
            String vmId = getVmId(ctx, accountId);
            if (vmId != null && !vmId.isEmpty()) {
                host = vmId.toLowerCase(Locale.ROOT) + ".metaaivm.com";
                VM_HOST_CACHE.put(accountId, host);
            }
        }
        return host == null ? "" : host;
    }

    public static String getNoiseAuthToken(Context ctx, long accountId) {
        if (accountId <= 0) return "";
        String t = NOISE_TOKEN_CACHE.get(accountId);
        if ((t == null || t.isEmpty()) && ctx != null) {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            String enc = sp.getString(KEY_NOISE_TOKEN_ENC_PREFIX + accountId, "");
            if (enc != null && !enc.isEmpty()) {
                String dec = CRYPTO.decrypt(enc);
                if (dec != null && !dec.isEmpty()) {
                    t = dec;
                    NOISE_TOKEN_CACHE.put(accountId, dec);
                }
            }
            // 自动迁移旧版明文存储到 AndroidKeyStore 密文并删除明文键
            if (t == null || t.isEmpty()) {
                String legacy = sp.getString(KEY_NOISE_TOKEN_PREFIX + accountId, "");
                if (legacy != null && !legacy.isEmpty()) {
                    t = legacy;
                    NOISE_TOKEN_CACHE.put(accountId, legacy);
                    final String migrateVal = legacy;
                    IO_EXEC.execute(() -> {
                        String migrated = CRYPTO.encrypt(migrateVal);
                        if (migrated != null && !migrated.isEmpty()) {
                            sp.edit()
                                    .putString(KEY_NOISE_TOKEN_ENC_PREFIX + accountId, migrated)
                                    .remove(KEY_NOISE_TOKEN_PREFIX + accountId)
                                    .apply();
                        }
                    });
                }
            }
        }
        return t == null ? "" : t;
    }

    public static String getNotaryToken(Context ctx, long accountId) {
        if (accountId <= 0) return "";
        String t = NOTARY_CACHE.get(accountId);
        if ((t == null || t.isEmpty()) && ctx != null) {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            String enc = sp.getString(KEY_NOTARY_ENC_PREFIX + accountId, "");
            if (enc != null && !enc.isEmpty()) {
                String dec = CRYPTO.decrypt(enc);
                if (dec != null && !dec.isEmpty()) {
                    t = dec;
                    NOTARY_CACHE.put(accountId, dec);
                }
            }
            if (t == null || t.isEmpty()) {
                String legacy = sp.getString(KEY_NOTARY_PREFIX + accountId, "");
                if (legacy != null && !legacy.isEmpty()) {
                    t = legacy;
                    NOTARY_CACHE.put(accountId, legacy);
                    final String migrateVal = legacy;
                    IO_EXEC.execute(() -> {
                        String migrated = CRYPTO.encrypt(migrateVal);
                        if (migrated != null && !migrated.isEmpty()) {
                            sp.edit()
                                    .putString(KEY_NOTARY_ENC_PREFIX + accountId, migrated)
                                    .remove(KEY_NOTARY_PREFIX + accountId)
                                    .apply();
                        }
                    });
                }
            }
        }
        return t == null ? "" : t;
    }

    public static String getVmId(Context ctx, long accountId) {
        if (accountId <= 0) return "";
        String id = VM_ID_CACHE.get(accountId);
        if ((id == null || id.isEmpty()) && ctx != null) {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            id = sp.getString(KEY_VM_ID_PREFIX + accountId, "");
            if (id != null && !id.isEmpty()) VM_ID_CACHE.put(accountId, id);
        }
        return id == null ? "" : id;
    }

    private static final java.util.regex.Pattern DEV_VM_HOST = java.util.regex.Pattern.compile(
            "^(?:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}|[0-9a-fA-F]{32})\\.(?:test-only\\.)?metaaivm\\.com$");

    private static final java.util.regex.Pattern VALID_VM_ID =
            java.util.regex.Pattern.compile("^[0-9a-fA-F-]{8,64}$");

    /** 自动捕获允许的受信任主机白名单（防第三方域名投毒 baseUrl）。 */
    static boolean isAllowedAutoCaptureHost(String host) {
        if (host == null) return false;
        String h = host.trim().toLowerCase(Locale.ROOT);
        while (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        if (h.isEmpty()) return false;
        return h.equals("muse.ai") || h.endsWith(".muse.ai")
                || h.equals("meta.ai") || h.endsWith(".meta.ai")
                || h.equals("metaaivm.com") || h.endsWith(".metaaivm.com")
                || h.equals("metaaiusercontent.com") || h.endsWith(".metaaiusercontent.com")
                || h.equals("ecto1usercontent.com") || h.endsWith(".ecto1usercontent.com");
    }

    /** 允许写入 VM 身份（vm_id / auth_token / notary_token）的主机白名单（严格排除 *usercontent.com 预览沙箱域）。 */
    static boolean isAllowedVmIdentityHost(String host) {
        if (host == null) return false;
        String h = host.trim().toLowerCase(Locale.ROOT);
        while (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        if (h.isEmpty()) return false;
        return h.equals("muse.ai") || h.endsWith(".muse.ai")
                || h.equals("meta.ai") || h.endsWith(".meta.ai")
                || h.equals("metaaivm.com") || h.endsWith(".metaaivm.com");
    }

    /** 校验 vm_id 合法格式（8~64 位十六进制或 UUID 连字符，防恶意字符串注入）。 */
    static boolean isValidVmId(String vmId) {
        return vmId != null && VALID_VM_ID.matcher(vmId.trim()).matches();
    }

    private static boolean captureVmIdentity(Context ctx, long accountId, String url) {
        if (ctx == null || accountId <= 0 || url == null || url.isEmpty()) return false;
        String vmHost = null;
        String vmId = null;
        String notary = null;
        String noiseAuth = null;
        try {
            String clean = url.trim();
            int q = clean.indexOf('?');
            String query = q >= 0 ? clean.substring(q + 1) : "";
            int hash = query.indexOf('#');
            if (hash >= 0) query = query.substring(0, hash);
            String base = q >= 0 ? clean.substring(0, q) : clean;
            if (base.startsWith("wss://")) base = "https://" + base.substring(6);
            else if (base.startsWith("ws://")) base = "http://" + base.substring(5);
            URI u = URI.create(base);
            String host = u.getHost();
            if (host == null || !isAllowedVmIdentityHost(host)) {
                return false;
            }
            host = host.toLowerCase(Locale.ROOT);
            if (DEV_VM_HOST.matcher(host).matches()) {
                vmHost = host;
                int dot = host.indexOf('.');
                if (dot > 0) {
                    String cand = host.substring(0, dot);
                    if (isValidVmId(cand)) vmId = cand;
                }
            }
            if (query != null && !query.isEmpty()) {
                for (String part : query.split("&")) {
                    int eq = part.indexOf('=');
                    if (eq <= 0) continue;
                    String k = part.substring(0, eq);
                    if ("vm_id".equals(k)) {
                        String v = URLDecoder.decode(part.substring(eq + 1), "UTF-8");
                        if (isValidVmId(v)) vmId = v.trim();
                    } else if ("notary_token".equals(k)) {
                        String v = URLDecoder.decode(part.substring(eq + 1), "UTF-8");
                        if (v != null && !v.trim().isEmpty()) notary = v.trim();
                    } else if ("auth_token".equals(k)) {
                        String v = URLDecoder.decode(part.substring(eq + 1), "UTF-8");
                        if (v != null && !v.trim().isEmpty()) noiseAuth = v.trim();
                    }
                }
            }
        } catch (Exception ignored) {
            return false;
        }
        final String fVmHost = (vmHost != null && !vmHost.isEmpty() && !vmHost.equals(VM_HOST_CACHE.get(accountId))) ? vmHost : null;
        final String fVmId = (vmId != null && !vmId.isEmpty() && !vmId.equals(VM_ID_CACHE.get(accountId))) ? vmId : null;
        final String fDerivedHost = (fVmId != null && (vmHost == null || vmHost.isEmpty()))
                ? (fVmId.toLowerCase(Locale.ROOT) + ".metaaivm.com") : null;
        final String fNotary = (notary != null && !notary.isEmpty() && !notary.equals(NOTARY_CACHE.get(accountId))) ? notary : null;
        final String fNoiseAuth = (noiseAuth != null && !noiseAuth.isEmpty() && !noiseAuth.equals(NOISE_TOKEN_CACHE.get(accountId))) ? noiseAuth : null;

        if (fVmHost == null && fVmId == null && fNotary == null && fNoiseAuth == null) return false;

        if (fVmHost != null) VM_HOST_CACHE.put(accountId, fVmHost);
        if (fVmId != null) {
            VM_ID_CACHE.put(accountId, fVmId);
            if (fDerivedHost != null) VM_HOST_CACHE.put(accountId, fDerivedHost);
        }
        if (fNotary != null) NOTARY_CACHE.put(accountId, fNotary);
        if (fNoiseAuth != null) NOISE_TOKEN_CACHE.put(accountId, fNoiseAuth);

        final Context appCtx = ctx.getApplicationContext();
        IO_EXEC.execute(() -> {
            SharedPreferences sp = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            SharedPreferences.Editor ed = sp.edit();
            boolean any = false;
            if (fVmHost != null) {
                ed.putString(KEY_VM_HOST_PREFIX + accountId, fVmHost);
                any = true;
            }
            if (fVmId != null) {
                ed.putString(KEY_VM_ID_PREFIX + accountId, fVmId);
                any = true;
                if (fDerivedHost != null) {
                    ed.putString(KEY_VM_HOST_PREFIX + accountId, fDerivedHost);
                }
            }
            if (fNotary != null) {
                String enc = CRYPTO.encrypt(fNotary);
                if (enc != null && !enc.isEmpty()) {
                    ed.putString(KEY_NOTARY_ENC_PREFIX + accountId, enc);
                    ed.remove(KEY_NOTARY_PREFIX + accountId);
                    any = true;
                }
            }
            if (fNoiseAuth != null) {
                String enc = CRYPTO.encrypt(fNoiseAuth);
                if (enc != null && !enc.isEmpty()) {
                    ed.putString(KEY_NOISE_TOKEN_ENC_PREFIX + accountId, enc);
                    ed.remove(KEY_NOISE_TOKEN_PREFIX + accountId);
                    any = true;
                }
            }
            if (any) ed.apply();
        });
        recordTrace(accountId, "VM_ID", "vmHost=" + (fVmHost != null ? fVmHost : (fDerivedHost != null ? fDerivedHost : VM_HOST_CACHE.getOrDefault(accountId, "")))
                + " vmId=" + (fVmId != null ? fVmId : VM_ID_CACHE.getOrDefault(accountId, "")));
        return true;
    }

    /** 清除指定账号的缓存与持久化凭据（用于重置旧的错误配置）。 */
    public static void clearBlocking(Context ctx, long accountId) {
        if (accountId <= 0) return;
        BASE_CACHE.remove(accountId);
        JWT_CACHE.remove(accountId);
        DIAG_CACHE.remove(accountId);
        VM_HOST_CACHE.remove(accountId);
        VM_ID_CACHE.remove(accountId);
        NOTARY_CACHE.remove(accountId);
        NOISE_TOKEN_CACHE.remove(accountId);
        if (ctx != null) {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            sp.edit()
                    .remove(KEY_BASE_URL_PREFIX + accountId)
                    .remove(KEY_VM_HOST_PREFIX + accountId)
                    .remove(KEY_VM_ID_PREFIX + accountId)
                    .remove(KEY_NOTARY_PREFIX + accountId)
                    .remove(KEY_NOTARY_ENC_PREFIX + accountId)
                    .remove(KEY_NOISE_TOKEN_PREFIX + accountId)
                    .remove(KEY_NOISE_TOKEN_ENC_PREFIX + accountId)
                    .remove(KEY_JWT_ENC_PREFIX + accountId)
                    .apply();
        }
    }

    /** 构建供受信任页面 JS Bridge 回填的 JSON 状态（调用方必须先校验页面 origin）。 */
    public static String buildSavedStateJson(Context ctx, long accountId) {
        try {
            Credentials c = loadBlocking(ctx, accountId);
            JSONObject obj = new JSONObject();
            obj.put("baseUrl", c.hasValidBaseUrl() ? c.baseUrl : "");
            obj.put("jwt", c.jwt);
            obj.put("lastDir", c.lastDir);
            return obj.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    public static CaptureDiag getDiagnostics(long accountId) {
        if (accountId <= 0) return null;
        return DIAG_CACHE.get(accountId);
    }

    /** 记录脱敏抓包/捕获轨迹（仅记录 URL、Header 名称、脱敏 JWT 声明键，绝不落盘明文密钥）。 */
    public static void recordTrace(long accountId, String tag, String detail) {
        if (accountId <= 0 || detail == null) return;
        String cleanTag = (tag == null || tag.trim().isEmpty()) ? "INFO" : tag.trim();
        String cleanDetail = detail.replace('\n', ' ').replace('\r', ' ').trim();
        if (cleanDetail.isEmpty()) return;
        if (cleanDetail.length() > 260) {
            cleanDetail = cleanDetail.substring(0, 260) + "...";
        }
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        String line = ts + " [" + cleanTag + "] " + cleanDetail;
        ArrayDeque<String> q = TRACE_CACHE.computeIfAbsent(accountId, k -> new ArrayDeque<>());
        synchronized (q) {
            if (!q.isEmpty() && line.substring(9).equals(q.peekLast().substring(Math.min(9, q.peekLast().length())))) {
                return;
            }
            q.addLast(line);
            while (q.size() > MAX_TRACE_ENTRIES) {
                q.removeFirst();
            }
        }
    }

    public static String getTraceSummary(long accountId) {
        if (accountId <= 0) return "(无账号轨迹)";
        ArrayDeque<String> q = TRACE_CACHE.get(accountId);
        if (q == null) return "(尚未采集到网络/WS 轨迹，请先返回网页打开 System files)";
        List<String> snapshot;
        synchronized (q) {
            snapshot = new ArrayList<>(q);
        }
        if (snapshot.isEmpty()) return "(尚未采集到网络/WS 轨迹，请先返回网页打开 System files)";
        StringBuilder sb = new StringBuilder();
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            sb.append(snapshot.get(i)).append('\n');
        }
        return sb.toString().trim();
    }

    /** 获取账号独立 WebView Profile 对应 URL 的 Cookie（支持 MULTI_PROFILE 时绝不回退全局 CookieManager，防串号）。 */
    public static String getAccountCookie(long accountId, String targetUrl) {
        if (targetUrl == null || targetUrl.isEmpty()) return "";
        try {
            if (accountId > 0 && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                Profile p = ProfileStore.getInstance().getProfile("acct_" + accountId);
                if (p != null && p.getCookieManager() != null) {
                    String c = p.getCookieManager().getCookie(targetUrl);
                    return c != null ? c : "";
                }
                return "";
            }
            String fallback = CookieManager.getInstance().getCookie(targetUrl);
            return fallback != null ? fallback : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** 提取 Cookie 键名列表（脱敏，用于诊断展示，不暴露 Cookie 值）。 */
    public static String describeCookieNames(String cookieHeader) {
        if (cookieHeader == null || cookieHeader.trim().isEmpty()) return "(无)";
        StringBuilder sb = new StringBuilder();
        for (String part : cookieHeader.split(";")) {
            int eq = part.indexOf('=');
            String name = (eq > 0 ? part.substring(0, eq) : part).trim();
            if (name.isEmpty()) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(name);
        }
        return sb.length() > 0 ? sb.toString() : "(无)";
    }

    /** 同步保存（加密失败不覆盖旧密文，允许仅保存 baseUrl 或同时保存 baseUrl+jwt）。 */
    public static boolean saveBlocking(Context ctx, long accountId, String rawBase, String jwt) {
        if (ctx == null || accountId <= 0) return false;
        String resolved = JarvisFsClient.jarvisHttpBaseUrl(rawBase);
        if (resolved == null || !JarvisFsClient.isValidFsBaseUrl(resolved)) return false;
        String cleanJwt = jwt == null ? "" : jwt.trim();
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        SharedPreferences.Editor ed = sp.edit().putString(KEY_BASE_URL_PREFIX + accountId, resolved);
        BASE_CACHE.put(accountId, resolved);

        if (!cleanJwt.isEmpty()) {
            String enc = CRYPTO.encrypt(cleanJwt);
            if (enc == null || enc.isEmpty()) return false;
            JWT_CACHE.put(accountId, cleanJwt);
            ed.putString(KEY_JWT_ENC_PREFIX + accountId, enc);
        }
        ed.apply();
        DIAG_CACHE.put(accountId, new CaptureDiag(resolved, "manual", System.currentTimeMillis()));
        return true;
    }

    /** 自动捕获通道 A：从原生 WebResourceRequest 中提取 baseUrl / Bearer JWT（仅允许受信任域名，防第三方投毒）；仅在确实捕获到凭据/身份时返回 true。 */
    public static boolean captureFromNativeRequest(Context ctx, long accountId, String url, Map<String, String> headers) {
        if (ctx == null || accountId <= 0 || url == null || url.isEmpty()) return false;
        String reqHost = extractHost(url);
        if (!isAllowedAutoCaptureHost(reqHost)) return false;
        boolean vmUpdated = captureVmIdentity(ctx, accountId, url);
        String detectedBase = extractAutoCaptureBaseUrl(url);
        String detectedJwt = null;
        StringBuilder hdrNames = null;
        if (headers != null && !headers.isEmpty()) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey() == null) continue;
                String key = e.getKey().toLowerCase(Locale.ROOT);
                if (isInterestingTraceUrl(url)) {
                    if (hdrNames == null) hdrNames = new StringBuilder();
                    else hdrNames.append(',');
                    hdrNames.append(key);
                }
                if ("authorization".equals(key)) {
                    detectedJwt = extractBearerJwt(e.getValue());
                } else if (detectedJwt == null && ("x-vm-jwt".equals(key) || "x-jarvis-token".equals(key)
                        || "x-auth-token".equals(key) || "x-access-token".equals(key)
                        || "x-token".equals(key))) {
                    String raw = e.getValue() == null ? "" : e.getValue().trim();
                    if (raw.length() >= 16 && !raw.contains(" ")) {
                        detectedJwt = raw;
                    }
                }
            }
        }
        if (isInterestingTraceUrl(url)) {
            String sanitizedUrl = redactUrlQuery(url);
            recordTrace(accountId, "NATIVE", sanitizedUrl
                    + (hdrNames != null ? (" hdrs=[" + hdrNames + "]") : ""));
        }
        if (detectedJwt == null && url != null) {
            detectedJwt = extractQueryToken(url);
        }
        if (detectedJwt != null && detectedBase == null && !isJarvisLikeUrl(url) && !detectedJwt.startsWith("eyJ")) {
            detectedJwt = null;
        }
        if (detectedBase != null || detectedJwt != null) {
            String diagUrl = detectedBase;
            if (diagUrl == null) {
                String cached = BASE_CACHE.get(accountId);
                if (cached != null && JarvisFsClient.isValidFsBaseUrl(cached)) diagUrl = cached;
            }
            if (diagUrl == null) diagUrl = redactUrlQuery(url);
            DIAG_CACHE.put(accountId, new CaptureDiag(diagUrl, "native_request", System.currentTimeMillis()));
            updateCapturedAsync(ctx.getApplicationContext(), accountId, detectedBase, detectedJwt, null);
            return true;
        }
        return vmUpdated;
    }

    /** 自动捕获通道 B：从受信任 muse.ai 主框架 JS Hook 回传的 URL / Auth / 当前目录中提取（强制校验目标 URL 白名单）。 */
    public static void captureFromJsHook(Context ctx, long accountId, String url, String authHeader, String dirPath) {
        if (ctx == null || accountId <= 0) return;
        if (url != null && !url.trim().isEmpty() && !isAllowedAutoCaptureHost(extractHost(url))) {
            return;
        }
        captureVmIdentity(ctx, accountId, url);
        String detectedBase = extractAutoCaptureBaseUrl(url);
        String detectedJwt = extractBearerJwt(authHeader);
        if (detectedJwt == null && authHeader != null) {
            String raw = authHeader.trim();
            if (raw.length() >= 16 && !raw.contains(" ")
                    && (raw.startsWith("eyJ") || detectedBase != null || isJarvisLikeUrl(url))) {
                detectedJwt = raw;
            }
        }
        if (detectedJwt == null && url != null) {
            detectedJwt = extractQueryToken(url);
        }
        if (detectedJwt != null && detectedBase == null && !isJarvisLikeUrl(url) && !detectedJwt.startsWith("eyJ")) {
            detectedJwt = null;
        }
        String cleanDir = (dirPath != null && !dirPath.trim().isEmpty()) ? dirPath.trim() : null;
        if (detectedBase != null || detectedJwt != null || cleanDir != null) {
            if (detectedBase != null || detectedJwt != null) {
                String diagUrl = detectedBase;
                if (diagUrl == null) {
                    String cached = BASE_CACHE.get(accountId);
                    if (cached != null && JarvisFsClient.isValidFsBaseUrl(cached)) diagUrl = cached;
                }
                if (diagUrl == null) diagUrl = redactUrlQuery(url);
                DIAG_CACHE.put(accountId, new CaptureDiag(diagUrl, "js_hook", System.currentTimeMillis()));
                recordTrace(accountId, "CAPTURED",
                        (detectedBase != null ? ("base=" + detectedBase + " ") : "")
                                + (detectedJwt != null ? ("jwt=len:" + detectedJwt.length() + " ") : "")
                                + (cleanDir != null ? ("dir=" + cleanDir) : ""));
            }
            updateCapturedAsync(ctx.getApplicationContext(), accountId, detectedBase, detectedJwt, cleanDir);
        }
    }

    private static void updateCapturedAsync(Context appCtx, long accountId, String detectedBase,
                                            String detectedJwt, String cleanDir) {
        if (cleanDir != null) {
            DIR_CACHE.put(accountId, cleanDir);
        }
        boolean baseChanged = detectedBase != null && !detectedBase.equals(BASE_CACHE.get(accountId));
        boolean jwtChanged = detectedJwt != null && !detectedJwt.equals(JWT_CACHE.get(accountId));
        if (!baseChanged && !jwtChanged) return;

        if (baseChanged) BASE_CACHE.put(accountId, detectedBase);
        if (jwtChanged) JWT_CACHE.put(accountId, detectedJwt);

        IO_EXEC.execute(() -> {
            SharedPreferences sp = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            SharedPreferences.Editor ed = sp.edit();
            boolean dirty = false;
            if (baseChanged) {
                ed.putString(KEY_BASE_URL_PREFIX + accountId, detectedBase);
                dirty = true;
            }
            if (jwtChanged) {
                String enc = CRYPTO.encrypt(detectedJwt);
                if (enc != null && !enc.isEmpty()) {
                    ed.putString(KEY_JWT_ENC_PREFIX + accountId, enc);
                    dirty = true;
                }
            }
            if (dirty) ed.apply();
        });
    }

    static boolean isInterestingTraceUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return false;
        String lower = rawUrl.trim().toLowerCase(Locale.ROOT);
        if (!isJarvisLikeUrl(rawUrl)) return false;
        int q = lower.indexOf('?');
        String pathPart = q >= 0 ? lower.substring(0, q) : lower;
        if (pathPart.endsWith(".js") || pathPart.endsWith(".css") || pathPart.endsWith(".png")
                || pathPart.endsWith(".jpg") || pathPart.endsWith(".jpeg") || pathPart.endsWith(".webp")
                || pathPart.endsWith(".svg") || pathPart.endsWith(".woff") || pathPart.endsWith(".woff2")
                || pathPart.endsWith(".ico") || pathPart.endsWith(".mp4") || pathPart.endsWith(".webm")
                || pathPart.endsWith(".gif") || pathPart.endsWith(".map") || pathPart.contains("/_next/static/")) {
            return false;
        }
        return lower.contains("/fs/") || lower.contains("/gateway") || lower.contains("/file")
                || lower.contains("/workspace") || lower.contains("/vm") || lower.contains("/jarvis")
                || lower.contains("/sandbox") || lower.contains("/api/") || lower.contains("/upload")
                || lower.contains("ecto1usercontent.com") || lower.contains("metaaiusercontent.com")
                || lower.endsWith("/ws");
    }

    static String redactUrlQuery(String rawUrl) {
        if (rawUrl == null) return "";
        int q = rawUrl.indexOf('?');
        if (q < 0) return rawUrl;
        String base = rawUrl.substring(0, q);
        String query = rawUrl.substring(q + 1);
        StringBuilder sb = new StringBuilder(base).append('?');
        String[] pairs = query.split("&");
        for (int i = 0; i < pairs.length; i++) {
            if (i > 0) sb.append('&');
            int eq = pairs[i].indexOf('=');
            if (eq > 0) {
                String k = pairs[i].substring(0, eq);
                String lk = k.toLowerCase(Locale.ROOT);
                if (lk.contains("token") || lk.contains("jwt") || lk.contains("auth")
                        || lk.contains("key") || lk.contains("sig") || lk.contains("secret")) {
                    sb.append(k).append("=<redacted>");
                } else {
                    String val = pairs[i].substring(eq + 1);
                    sb.append(k).append('=').append(val.length() > 32 ? val.substring(0, 32) + "…" : val);
                }
            } else {
                sb.append(pairs[i]);
            }
        }
        return sb.toString();
    }

    static boolean isJarvisLikeUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return false;
        String lower = rawUrl.trim().toLowerCase(Locale.ROOT);
        if (lower.contains("/fs/") || lower.contains("/gateway") || lower.endsWith("/ws")) return true;
        try {
            URI u = URI.create(rawUrl.trim());
            String host = u.getHost();
            if (host == null) return false;
            String h = host.toLowerCase(Locale.ROOT);
            return h.equals("muse.ai") || h.endsWith(".muse.ai")
                    || h.equals("meta.ai") || h.endsWith(".meta.ai")
                    || h.equals("ecto1usercontent.com") || h.endsWith(".ecto1usercontent.com")
                    || h.equals("metaaiusercontent.com") || h.endsWith(".metaaiusercontent.com");
        } catch (Exception e) {
            return false;
        }
    }

    static String extractHost(String rawUrl) {
        if (rawUrl == null) return null;
        try {
            String u = rawUrl.trim();
            if (u.startsWith("wss://")) u = "https://" + u.substring(6);
            else if (u.startsWith("ws://")) u = "http://" + u.substring(5);
            URI uri = URI.create(u);
            String h = uri.getHost();
            return h == null ? null : h.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
    }

    static String extractAutoCaptureBaseUrl(String rawUrl) {
        String base = extractBaseUrl(rawUrl);
        if (base == null) return null;
        return isAllowedAutoCaptureHost(extractHost(base)) ? base : null;
    }

    static String extractBaseUrl(String rawUrl) {
        if (rawUrl == null) return null;
        String u = rawUrl.trim();
        if (u.startsWith("wss://")) {
            String base = JarvisFsClient.jarvisHttpBaseUrl(u);
            return JarvisFsClient.isValidFsBaseUrl(base) ? base : null;
        }
        if (u.startsWith("https://")) {
            int fsIdx = u.indexOf("/fs/");
            if (fsIdx > 8) {
                String candidate = u.substring(0, fsIdx + 1);
                String base = JarvisFsClient.jarvisHttpBaseUrl(candidate);
                return JarvisFsClient.isValidFsBaseUrl(base) ? base : null;
            }
        }
        return null;
    }

    static String extractBearerJwt(String authHeader) {
        if (authHeader == null) return null;
        String s = authHeader.trim();
        if (s.length() > 7 && s.substring(0, 7).toLowerCase(Locale.ROOT).equals("bearer ")) {
            String token = s.substring(7).trim();
            if (token.length() >= 16 && !token.contains(" ")) {
                return token;
            }
        }
        return null;
    }

    static String extractQueryToken(String url) {
        if (url == null) return null;
        int q = url.indexOf('?');
        if (q < 0) return null;
        String query = url.substring(q + 1);
        int hash = query.indexOf('#');
        if (hash >= 0) query = query.substring(0, hash);
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = pair.substring(0, eq).toLowerCase(Locale.ROOT);
            if ("token".equals(k) || "jwt".equals(k) || "access_token".equals(k)
                    || "auth".equals(k) || "vm_jwt".equals(k)
                    || "auth_token".equals(k) || "vm_auth_token".equals(k)) {
                String v = pair.substring(eq + 1).trim();
                try {
                    v = java.net.URLDecoder.decode(v, "UTF-8");
                } catch (Exception ignored) {
                }
                if (v.length() >= 16 && v.startsWith("eyJ")) {
                    return v;
                }
            }
        }
        return null;
    }

    /**
     * DocumentStart 注入脚本：
     * 1. 全通道捕获 baseUrl / VM_JWT / 当前目录（fetch、XHR、Next.js RSC/Server Action、WebSocket 握手/子协议/send/message、
     *    三段式 JWT 通用扫描 + Payload 过滤、document.cookie、performance resource、storage，并记录脱敏诊断轨迹）；
     * 2. 当页面处于「System files」视图时，注入原生「⬆ 上传文件」按钮（直接调用原生客户端上传）；
     *    聊天页注入「📎 客户端上传」按钮，并拦截 WebSocket 出站 chat.stream 帧附带 file_ref 附件。
     */
    public static String buildAutoCaptureScript() {
        return "(function(){"
                + "try{"
                + "  var h=(location.hostname||'').toLowerCase();"
                + "  if(h!=='muse.ai'&&!h.endsWith('.muse.ai'))return;"
                + "  if(window.self!==window.top)return;"
                + "}catch(e){return;}"
                + "if(window.__museJarvisHooked){if(window.__museJarvisRescan)window.__museJarvisRescan();return;}"
                + "window.__museJarvisHooked=true;"
                + "var state={base:'',jwt:'',jwtScore:0,dir:'workspace/user/files',lastFsAt:0,barOpen:false,barOpenedAt:0,dismissedPendingCount:0,lastPath:(location.pathname||'')};"
                + "var pendingChatAttachments=[];"
                + "var vmProbeAt=0;"
                + "var lastKey='';var scannedResCount=0;var scannedScriptCount=0;var scannedNextFCount=0;var seenTraces={};"
                + "var hydratedFromNative=false;"
                + "function postNative(fn,extra){"
                + "  try{"
                + "    if(!window.__museNative||typeof window.__museNative.postMessage!=='function')return false;"
                + "    var msg=extra||{};msg.ch='jarvis';msg.fn=fn;"
                + "    window.__museNative.postMessage(JSON.stringify(msg));"
                + "    return true;"
                + "  }catch(e){return false;}"
                + "}"
                + "function applySavedState(raw){"
                + "  try{"
                + "    if(!raw||raw==='{}')return;"
                + "    var o=(typeof raw==='string')?JSON.parse(raw):raw;"
                + "    if(o&&o.baseUrl&&!state.base&&!isDisallowedBaseHost(o.baseUrl))state.base=o.baseUrl;"
                + "    if(o&&o.jwt&&!state.jwt){state.jwt=o.jwt;state.jwtScore=Math.max(state.jwtScore,3);}"
                + "    if(o&&o.lastDir&&(!state.dir||state.dir==='workspace/user/files'))state.dir=o.lastDir;"
                + "    hydratedFromNative=true;"
                + "  }catch(e){}"
                + "}"
                + "try{"
                + "  if(window.__museNative&&typeof window.__museNative.addEventListener==='function'){"
                + "    window.__museNative.addEventListener('message',function(ev){"
                + "      try{"
                + "        var d=ev&&typeof ev.data==='string'?ev.data:'';"
                + "        if(d.indexOf('jarvis_state:')===0)applySavedState(d.slice(13));"
                + "      }catch(e){}"
                + "    });"
                + "  }"
                + "}catch(e){}"
                + "function trace(tag,msg){"
                + "  try{"
                + "    var s=String(msg||'').slice(0,240);var tk=tag+'|'+s;"
                + "    if(seenTraces[tk])return;seenTraces[tk]=1;"
                + "    postNative('trace',{tag:String(tag||'JS'),detail:s});"
                + "  }catch(e){}"
                + "}"
                + "function redactUrl(u){"
                + "  try{"
                + "    var q=u.indexOf('?');if(q<0)return u;"
                + "    return u.slice(0,q)+'?'+u.slice(q+1).split('&').map(function(p){"
                + "      var kv=p.split('=');var k=(kv[0]||'').toLowerCase();"
                + "      if(/token|jwt|auth|key|sig|secret/.test(k))return kv[0]+'=<redacted>';"
                + "      return p.slice(0,48);"
                + "    }).join('&');"
                + "  }catch(e){return String(u||'').slice(0,180);}"
                + "}"
                + "function resolveUrl(u){"
                + "  if(!u)return '';"
                + "  try{"
                + "    var s=String(u).trim();"
                + "    if(!s)return '';"
                + "    if(/^wss?:\\/\\//i.test(s)||/^https?:\\/\\//i.test(s))return s;"
                + "    return new URL(s,location.href).href;"
                + "  }catch(e){return String(u||'').trim();}"
                + "}"
                + "function extractQToken(u){"
                + "  try{"
                + "    var q=u.indexOf('?');if(q<0)return '';"
                + "    var qs=u.slice(q+1).split('#')[0].split('&');"
                + "    for(var i=0;i<qs.length;i++){"
                + "      var kv=qs[i].split('=');if(kv.length<2)continue;"
                + "      var k=kv[0].toLowerCase();"
                + "      if(k==='token'||k==='jwt'||k==='access_token'||k==='auth'||k==='vm_jwt'||k==='auth_token'||k==='vm_auth_token'){"
                + "        var v=decodeURIComponent(kv.slice(1).join('=')).trim();"
                + "        if(v.length>=16&&v.indexOf('eyJ')===0)return v;"
                + "      }"
                + "    }"
                + "  }catch(e){}"
                + "  return '';"
                + "}"
                + "function isDisallowedBaseHost(b){"
                + "  try{"
                + "    var h=(new URL(b)).hostname.toLowerCase();"
                + "    if(h==='muse.ai'||h==='www.muse.ai'||h==='api.muse.ai'||h==='meta.ai'||h==='www.meta.ai'||h==='api.meta.ai')return true;"
                + "    if(/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.(?:test-only\\.)?metaaivm\\.com$/.test(h))return true;"
                + "    if(/^[0-9a-f]{32}\\.(?:test-only\\.)?metaaivm\\.com$/.test(h))return true;"
                + "    return false;"
                + "  }catch(e){return true;}"
                + "}"
                + "function noiseVmBase(u){"
                + "  try{"
                + "    var q=u.indexOf('?');var clean=q>0?u.slice(0,q):u;"
                + "    var query=q>0?u.slice(q+1):'';"
                + "    var vmId='';"
                + "    var pairs=query.split('&');"
                + "    for(var i=0;i<pairs.length;i++){"
                + "      var kv=pairs[i].split('=');"
                + "      if(kv[0]==='vm_id'&&kv.length>1){vmId=decodeURIComponent(kv.slice(1).join('='));break;}"
                + "    }"
                + "    var h=(new URL(clean)).hostname.toLowerCase();"
                + "    var p=(new URL(clean)).pathname||'';"
                + "    var idx=p.indexOf('/v1/noise');"
                + "    var pref=idx>=0?p.slice(0,idx):'';"
                + "    if(!pref||pref==='/')return 'https://'+h+'/';"
                + "    if(!pref.endsWith('/'))pref+='/';"
                + "    return 'https://'+h+pref;"
                + "  }catch(e){return '';}"
                + "}"
                + "function toHttpBase(u){"
                + "  if(!u)return '';"
                + "  u=resolveUrl(u);"
                + "  if(u.indexOf('wss://')===0){"
                + "    var q=u.indexOf('?');var clean=q>0?u.slice(0,q):u;"
                + "    if(clean.indexOf('/v1/noise')>0){"
                + "      var bn=noiseVmBase(u);"
                + "      return (bn&&!isDisallowedBaseHost(bn))?bn:'';"
                + "    }"
                + "    if(clean.indexOf('/gateway')>0){"
                + "      var b='https://'+clean.slice(6).replace('/gateway','');"
                + "      if(b.endsWith('/ws'))b=b.slice(0,-3);"
                + "      b=b.endsWith('/')?b:(b+'/');"
                + "      return isDisallowedBaseHost(b)?'':b;"
                + "    }"
                + "    if(clean.endsWith('/ws')){"
                + "      var b2='https://'+clean.slice(6,-3);"
                + "      b2=b2.endsWith('/')?b2:(b2+'/');"
                + "      return isDisallowedBaseHost(b2)?'':b2;"
                + "    }"
                + "    try{"
                + "      var np=(new URL(clean)).pathname||'';"
                + "      if(np===''||np==='/'){"
                + "        var b4='https://'+(new URL(clean)).host+'/';"
                + "        return isDisallowedBaseHost(b4)?'':b4;"
                + "      }"
                + "    }catch(e){}"
                + "  }"
                + "  if(u.indexOf('https://')===0){"
                + "    var idx=u.indexOf('/fs/');"
                + "    if(idx>8){var b3=u.slice(0,idx+1);return isDisallowedBaseHost(b3)?'':b3;}"
                + "  }"
                + "  return '';"
                + "}"
                + "function isTrustedAuthUrl(u){"
                + "  if(!u)return true;"
                + "  var l=u.toLowerCase();"
                + "  return l.indexOf('/fs/')>=0||l.indexOf('/gateway')>=0||l.indexOf('muse.ai')>=0||l.indexOf('meta.ai')>=0||l.indexOf('ecto1usercontent.com')>=0||l.indexOf('metaaiusercontent.com')>=0;"
                + "}"
                + "function scoreJwt(tok,explicitBoost){"
                + "  if(!tok||tok.length<20)return 0;"
                + "  var score=explicitBoost||1;"
                + "  var parts=tok.split('.');"
                + "  if(parts.length===3&&parts[0].indexOf('eyJ')===0&&parts[1].indexOf('eyJ')===0){"
                + "    try{"
                + "      var b64=parts[1].replace(/-/g,'+').replace(/_/g,'/');"
                + "      while(b64.length%4)b64+='=';"
                + "      var payload=JSON.parse(atob(b64));"
                + "      var s=JSON.stringify(payload).toLowerCase();"
                + "      if(/(google|stripe|cloudflare|turnstile|recaptcha|sentry|datadog|intercom|segment)/.test(s))return 0;"
                + "      if(payload.exp&&typeof payload.exp==='number'&&payload.exp<Math.floor(Date.now()/1000)-300)return 0;"
                + "      if(/(jarvis|vm|sandbox|gateway|ecto1|hatch|muse|workspace|container|fs)/.test(s))score=Math.max(score,4);"
                + "      else score=Math.max(score,2);"
                + "      trace('JWT','score='+score+' len='+tok.length+' keys=['+Object.keys(payload).slice(0,8).join(',')+']');"
                + "      return score;"
                + "    }catch(e){return explicitBoost||0;}"
                + "  }"
                + "  return explicitBoost>=3?explicitBoost:0;"
                + "}"
                + "function emit(u,a,d,boost){"
                + "  try{"
                + "    var ru=u?resolveUrl(u):'';"
                + "    var b=toHttpBase(ru);if(b){state.base=b;state.lastFsAt=Date.now();}"
                + "    var tok='';"
                + "    if(a){"
                + "      var t=String(a).trim();"
                + "      if(/^bearer\\s+/i.test(t))t=t.replace(/^bearer\\s+/i,'').trim();"
                + "      if(t.length>=16&&(t.indexOf('eyJ')===0||isTrustedAuthUrl(ru)))tok=t;"
                + "    }"
                + "    if(!tok&&ru)tok=extractQToken(ru);"
                + "    if(tok){"
                + "      var sc=scoreJwt(tok,boost||(b?5:2));"
                + "      if(sc>0&&sc>=state.jwtScore){state.jwt=tok;state.jwtScore=sc;}else if(sc===0){tok='';}"
                + "    }"
                + "    if(d&&typeof d==='string'&&d.trim())state.dir=d.trim();"
                + "    var uu=String(ru||'');var aa=tok?('Bearer '+tok):'';var dd=String(d||'');"
                + "    if(!aa&&!dd&&!b&&uu.indexOf('/fs/')<0&&uu.indexOf('/gateway')<0)return;"
                + "    var k=uu+'|'+aa+'|'+dd;"
                + "    if(k===lastKey)return;lastKey=k;"
                + "    postNative('captured',{url:uu,auth:aa,dir:dd});"
                + "  }catch(e){}"
                + "}"
                + "function hydrateFromNative(){"
                + "  try{"
                + "    if(hydratedFromNative&&(state.base||state.jwt))return;"
                + "    postNative('getSavedStateJson',{});"
                + "  }catch(e){}"
                + "}"
                + "function scanText(txt,srcTag){"
                + "  if(!txt||typeof txt!=='string'||txt.length>1200000)return;"
                + "  if(txt.indexOf('gateway')<0&&txt.indexOf('/fs/')<0&&txt.indexOf('eyJ')<0&&txt.indexOf('ecto1usercontent')<0&&txt.indexOf('metaaiusercontent')<0&&txt.indexOf('metaaivm')<0&&txt.indexOf('vm_jwt')<0&&txt.indexOf('vmJwt')<0&&txt.indexOf('jarvis_jwt')<0&&txt.indexOf('vm_auth_token')<0&&txt.indexOf('vm_ws_url')<0)return;"
                + "  try{"
                + "    var norm=(txt.indexOf('\\\\/')>=0||txt.indexOf('\\\\\"')>=0)?txt.replace(/\\\\\\//g,'/').replace(/\\\\\"/g,'\"'):txt;"
                + "    var pairUrl='';"
                + "    var mGw=norm.match(/wss:\\/\\/[^\"'\\s<>\\\\]+/g);"
                + "    if(mGw){for(var g=0;g<mGw.length&&g<5;g++){var gu=mGw[g].replace(/[\"'\\s,;)\\]]+$/,'');trace('WSS_TEXT',redactUrl(gu));emit(gu,'','',4);if(!pairUrl)pairUrl=gu;}}"
                + "    var mFs=norm.match(/https:\\/\\/[^\"'\\s<>\\\\]+\\/fs\\/[a-zA-Z0-9_\\-\\/]*/);"
                + "    if(mFs){trace('FS_TEXT',redactUrl(mFs[0]));emit(mFs[0],'','',4);if(!pairUrl)pairUrl=mFs[0];}"
                + "    var mNamed=norm.match(/\"(?:vm_jwt|vmJwt|vm_auth_token|vmAuthToken|jarvis_jwt|jarvisJwt|gateway_token|gatewayToken|gateway_jwt|gatewayJwt|sandbox_jwt|sandboxToken|vm_token|vmToken|fs_token|fsToken|ws_token|wsToken)\"\\s*:\\s*\"([A-Za-z0-9_\\-.]{20,})\"/);"
                + "    if(mNamed){emit(pairUrl,mNamed[1],'',pairUrl?6:5);return;}"
                + "    var mAny=norm.match(/eyJ[A-Za-z0-9_-]{8,}\\.eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{16,}/g);"
                + "    if(mAny){"
                + "      for(var i=0;i<mAny.length&&i<6;i++){"
                + "        emit(pairUrl,mAny[i],'',srcTag==='WS'?4:2);"
                + "      }"
                + "    }"
                + "  }catch(e){}"
                + "}"
                + "function absorbVmList(text){"
                + "  try{"
                + "    var o=JSON.parse(text);"
                + "    var arr=(o&&o.vm_list);"
                + "    if(!Array.isArray(arr))return;"
                + "    for(var i=0;i<arr.length;i++){"
                + "      var vm=arr[i];"
                + "      if(!vm||typeof vm.vm_ws_url!=='string'||!vm.vm_ws_url)continue;"
                + "      var tok=(typeof vm.vm_auth_token==='string')?vm.vm_auth_token:'';"
                + "      var wsUrl=vm.vm_ws_url;"
                + "      var nt=(typeof vm.notary_token==='string'&&vm.notary_token)?vm.notary_token:((typeof vm.noise_notary_token==='string'&&vm.noise_notary_token)?vm.noise_notary_token:'');"
                + "      if(nt&&wsUrl.indexOf('notary_token=')<0){wsUrl+=(wsUrl.indexOf('?')>=0?'&':'?')+'notary_token='+encodeURIComponent(nt);}"
                + "      emit(wsUrl, tok?('Bearer '+tok):'', '', 8);"
                + "    }"
                + "  }catch(e){}"
                + "}"
                + "function probeVmList(force){"
                + "  try{"
                + "    if(state.base&&!force)return;"
                + "    var now=Date.now();"
                + "    if(!force&&now-vmProbeAt<60000)return;"
                + "    if(typeof origFetch!=='function')return;"
                + "    vmProbeAt=now;"
                + "    var urls=['/hatch/fetch_vms?notary_token=true','/hatch/fetch_vms'];"
                + "    for(var i=0;i<urls.length;i++){"
                + "      (function(u){"
                + "        try{"
                + "          origFetch.call(window,u,{method:'GET',credentials:'include',headers:{'Accept':'application/json','X-API-Version':'1.0.0'}})"
                + "            .then(function(r){if(!r||typeof r.text!=='function')return '';return r.text();})"
                + "            .then(function(t){if(!t)return;absorbVmList(t);scanText(t,'VM_LIST');})"
                + "            .catch(function(){});"
                + "        }catch(e){}"
                + "      })(urls[i]);"
                + "    }"
                + "  }catch(e){}"
                + "}"
                + "window.__museJarvisProbeVm=function(){probeVmList(true);};"
                + "function scanBodyForPath(url,body){"
                + "  try{"
                + "    if(!url||String(url).indexOf('/fs/list')<0||typeof body!=='string')return;"
                + "    var o=JSON.parse(body);if(o&&typeof o.path==='string'&&o.path.trim())emit(url,'',o.path.trim(),4);"
                + "  }catch(e){}"
                + "}"
                + "function readHeaderNames(hdrs){"
                + "  var names=[];"
                + "  try{"
                + "    if(!hdrs)return names;"
                + "    if(typeof hdrs.forEach==='function'){hdrs.forEach(function(v,k){names.push(String(k).toLowerCase());});}"
                + "    else if(Array.isArray(hdrs)){for(var i=0;i<hdrs.length;i++)names.push(String(hdrs[i][0]||'').toLowerCase());}"
                + "    else{for(var p in hdrs)names.push(String(p).toLowerCase());}"
                + "  }catch(e){}"
                + "  return names;"
                + "}"
                + "function readAuthHeader(hdrs){"
                + "  if(!hdrs)return '';"
                + "  try{"
                + "    if(typeof hdrs.get==='function'){"
                + "      return hdrs.get('Authorization')||hdrs.get('authorization')||hdrs.get('x-vm-jwt')||hdrs.get('x-jarvis-token')||hdrs.get('x-auth-token')||hdrs.get('x-access-token')||hdrs.get('x-token')||'';"
                + "    }"
                + "    if(Array.isArray(hdrs)){"
                + "      for(var i=0;i<hdrs.length;i++){"
                + "        var k=String(hdrs[i][0]||'').toLowerCase();"
                + "        if(k==='authorization'||k==='x-vm-jwt'||k==='x-jarvis-token'||k==='x-auth-token'||k==='x-access-token'||k==='x-token')return hdrs[i][1]||'';"
                + "      }"
                + "    }else{"
                + "      for(var p in hdrs){"
                + "        var k2=String(p).toLowerCase();"
                + "        if(k2==='authorization'||k2==='x-vm-jwt'||k2==='x-jarvis-token'||k2==='x-auth-token'||k2==='x-access-token'||k2==='x-token')return hdrs[p]||'';"
                + "      }"
                + "    }"
                + "  }catch(e){}"
                + "  return '';"
                + "}"
                + "function isTraceFetchUrl(u,hNames){"
                + "  var l=String(u||'').toLowerCase();"
                + "  if(/\\/(?:fs|file|work|vm|gate|jarvis|sand|api|upload|token|session|auth|hatch|space)/.test(l))return true;"
                + "  if(l.indexOf('ecto1usercontent')>=0||l.indexOf('metaaiusercontent')>=0)return true;"
                + "  if(hNames&&hNames.indexOf('next-action')>=0)return true;"
                + "  return false;"
                + "}"
                + "try{"
                + "  var origFetch=window.fetch;"
                + "  if(typeof origFetch==='function'){"
                + "    window.fetch=function(input,init){"
                + "      var url=(typeof input==='string')?input:((input&&input.url)?input.url:((input&&input.href)?input.href:''));"
                + "      var rurl=resolveUrl(url);"
                + "      try{"
                + "        var hNames=readHeaderNames(init&&init.headers).concat(readHeaderNames(input&&input.headers));"
                + "        var auth=readAuthHeader(init&&init.headers)||readAuthHeader(input&&input.headers);"
                + "        if(isTraceFetchUrl(rurl,hNames)){"
                + "          var method=((init&&init.method)||(input&&input.method)||'GET').toUpperCase();"
                + "          trace('FETCH',method+' '+redactUrl(rurl)+(hNames.length?(' hdrs=['+hNames.slice(0,8).join(',')+']'):''));"
                + "        }"
                + "        if(rurl||auth)emit(rurl,auth,'',auth?5:3);"
                + "        if(init&&init.body)scanBodyForPath(rurl,init.body);"
                + "      }catch(e){}"
                + "      var prom=origFetch.apply(this,arguments);"
                + "      if(prom&&typeof prom.then==='function'){"
                + "        prom.then(function(resp){"
                + "          try{"
                + "            var effUrl=(resp&&resp.url)||rurl;"
                + "            if(resp&&resp.url)emit(resp.url,'','',3);"
                + "            if(!isTrustedAuthUrl(effUrl))return;"
                + "            var ct=(resp&&resp.headers&&resp.headers.get)?(resp.headers.get('content-type')||'').toLowerCase():'';"
                + "            if(ct.indexOf('event-stream')>=0)return;"
                + "            var cl=parseInt((resp&&resp.headers&&resp.headers.get)?(resp.headers.get('content-length')||'0'):'0',10)||0;"
                + "            if(cl>1048576)return;"
                + "            if(resp&&resp.clone&&(ct.indexOf('json')>=0||ct.indexOf('text/')>=0||ct.indexOf('javascript')>=0||ct==='')){"
                + "              resp.clone().text().then(function(t){scanText(t,'FETCH');}).catch(function(){});"
                + "            }"
                + "          }catch(e){}"
                + "        }).catch(function(){});"
                + "      }"
                + "      return prom;"
                + "    };"
                + "  }"
                + "}catch(e){}"
                + "try{"
                + "  var origOpen=XMLHttpRequest.prototype.open;"
                + "  var origSetHdr=XMLHttpRequest.prototype.setRequestHeader;"
                + "  var origSend=XMLHttpRequest.prototype.send;"
                + "  XMLHttpRequest.prototype.open=function(m,u){this.__mjMethod=m;this.__mjUrl=resolveUrl(u);this.__mjHdrs=[];return origOpen.apply(this,arguments);};"
                + "  XMLHttpRequest.prototype.setRequestHeader=function(k,v){"
                + "    try{"
                + "      var lk=String(k||'').toLowerCase();"
                + "      if(this.__mjHdrs)this.__mjHdrs.push(lk);"
                + "      if(lk==='authorization'||lk==='x-vm-jwt'||lk==='x-jarvis-token'||lk==='x-auth-token'||lk==='x-access-token'||lk==='x-token')emit(this.__mjUrl||'',v,'',5);"
                + "    }catch(e){}"
                + "    return origSetHdr.apply(this,arguments);"
                + "  };"
                + "  XMLHttpRequest.prototype.send=function(body){"
                + "    try{"
                + "      var su=this.__mjUrl||'';"
                + "      if(isTraceFetchUrl(su,this.__mjHdrs))trace('XHR',(this.__mjMethod||'GET')+' '+redactUrl(su)+(this.__mjHdrs&&this.__mjHdrs.length?(' hdrs=['+this.__mjHdrs.slice(0,8).join(',')+']'):''));"
                + "      if(su)emit(su,'','',3);"
                + "      scanBodyForPath(su,body);"
                + "    }catch(e){}"
                + "    try{var selfUrl=this.__mjUrl||'';this.addEventListener('load',function(){if(typeof this.responseText==='string'&&isTrustedAuthUrl(selfUrl))scanText(this.responseText,'XHR');});}catch(e){}"
                + "    return origSend.apply(this,arguments);"
                + "  };"
                + "}catch(e){}"
                + "function findWebFileInput(){"
                + "  try{"
                + "    var inputs=document.querySelectorAll('input[type=\"file\"]');"
                + "    var first=null,pick=null;"
                + "    for(var i=0;i<inputs.length;i++){"
                + "      var inp=inputs[i];"
                + "      if(!inp||inp.disabled)continue;"
                + "      var inDlg=false;"
                + "      try{inDlg=!!(inp.closest&&inp.closest('[role=\"dialog\"],[aria-modal=\"true\"]'));}catch(e){}"
                + "      if(inDlg)continue;"
                + "      if(!first)first=inp;"
                + "      var m=inp.getAttribute&&inp.getAttribute('multiple');"
                + "      if(m!==null&&m!==undefined)pick=inp;"
                + "    }"
                + "    return pick||first;"
                + "  }catch(e){return null;}"
                + "}"
                + "function rememberWebFileInput(){"
                + "  try{"
                + "    var all=document.querySelectorAll('input[type=\"file\"]');"
                + "    var ds=[];"
                + "    for(var i=0;i<all.length;i++){"
                + "      var x=all[i];"
                + "      var md=(x.getAttribute&&x.getAttribute('multiple')!==null)?'m':'s';"
                + "      var ac=String((x.getAttribute&&x.getAttribute('accept'))||'').slice(0,12);"
                + "      ds.push(i+':'+(x.disabled?'d':'e')+':'+md+':'+ac);"
                + "    }"
                + "    var inp=findWebFileInput();"
                + "    window.__museJarvisPreparedInput=inp||null;"
                + "    trace('WEB_PREP',(inp?'found':'none')+' n='+all.length+' '+ds.join('|'));"
                + "    return !!inp;"
                + "  }catch(e){return false;}"
                + "}"
                + "function clickWebFileInput(){"
                + "  try{"
                + "    var inputs=document.querySelectorAll('input[type=\\\"file\\\"]');"
                + "    trace('WEB_PICK','inputs='+inputs.length);"
                + "    var pick=findWebFileInput();"
                + "    if(!pick){trace('WEB_PICK','no enabled file input');return false;}"
                + "    pick.click();"
                + "    trace('WEB_PICK','clicked input');"
                + "    return true;"
                + "  }catch(e){trace('WEB_PICK','error '+String(e));return false;}"
                + "}"
                + "window.__museJarvisInjectVirtualFiles=function(token,metaArr){"
                + "  var done=false;"
                + "  var fin=function(res){if(done)return;done=true;postNative('webUploadDone',{token:String(token||''),result:String(res||'')});};"
                + "  try{"
                + "    var info=Array.isArray(metaArr)?metaArr:JSON.parse(String(metaArr||'[]'));"
                + "    if(!token||!info||!info.length){return 'no_files';}"
                + "    var inp=window.__museJarvisPreparedInput;"
                + "    if(!inp||inp.isConnected===false)inp=findWebFileInput();"
                + "    if(!inp){return 'no_input';}"
                + "    var dt=new DataTransfer();"
                + "    var idx=0;"
                + "    function nextFile(){"
                + "      if(idx>=info.length){"
                + "        try{inp.files=dt.files;}catch(e){fin('set_files_fail:'+String(e));return;}"
                + "        inp.dispatchEvent(new Event('change',{bubbles:true}));"
                + "        trace('WEB_INJECT','injected '+info.length+' files');"
                + "        fin('ok:'+info.length);"
                + "        return;"
                + "      }"
                + "      var meta=info[idx];var cur=idx++;"
                + "      var url='" + VIRTUAL_WEB_UPLOAD_PREFIX + "'+encodeURIComponent(token)+'/'+cur;"
                + "      (typeof origFetch==='function'?origFetch:window.fetch).call(window,url,{credentials:'omit',cache:'no-store'})"
                + "        .then(function(r){if(!r||!r.ok)throw new Error('http_'+(r?r.status:0));return r.blob();})"
                + "        .then(function(blob){"
                + "          var file=new File([blob], meta.name||('file-'+cur), {type:meta.mime||blob.type||'application/octet-stream'});"
                + "          dt.items.add(file);"
                + "          nextFile();"
                + "        })"
                + "        .catch(function(err){trace('WEB_INJECT','error '+String(err));fin('error:'+String(err));});"
                + "    }"
                + "    nextFile();"
                + "    return 'started';"
                + "  }catch(e){trace('WEB_INJECT','error '+String(e));return 'error:'+String(e);}"
                + "};"
                + "window.__museJarvisRememberWebFileInput=rememberWebFileInput;"
                + "function isChatUploadPage(){"
                + "  try{"
                + "    var p=(location.pathname||'').toLowerCase();"
                + "    if(p==='/thread/new')return true;"
                + "    if(/^\\/thread\\/[a-z0-9_-]{6,}/.test(p))return true;"
                + "    if(/^\\/chat(\\/|$)/.test(p))return true;"
                + "  }catch(e){}"
                + "  return false;"
                + "}"
                + "function currentChatThreadId(){"
                + "  try{"
                + "    var m=(location.pathname||'').match(/^\\/thread\\/([a-z0-9_-]{6,})/i);"
                + "    if(m&&m[1].toLowerCase()!=='new')return m[1];"
                + "  }catch(e){}"
                + "  return '';"
                + "}"
                + "function updateChatUploadButton(){"
                + "  try{"
                + "    var b=document.getElementById('__muse_chat_upload_btn');if(!b)return;"
                + "    b.textContent=pendingChatAttachments.length?('📎 已附带 '+pendingChatAttachments.length+' 个附件'):'📎 添加附件';"
                + "    var sb=document.getElementById('__muse_chat_send_btn');if(!sb)return;"
                + "    sb.style.display=(pendingChatAttachments.length&&currentChatThreadId())?'inline-block':'none';"
                + "  }catch(e){}"
                + "}"
                + "function sendPendingChatNow(){"
                + "  try{"
                + "    var tid=currentChatThreadId();"
                + "    var ws=window.__museJarvisGatewayWS;"
                + "    if(!tid||!ws||ws.readyState!==1||!pendingChatAttachments.length)return false;"
                + "    var items=pendingChatAttachments.slice();"
                + "    items.push({type:'text',text:''});"
                + "    var frame={type:'req',id:tid,method:'chat.stream',accept_language:(navigator.language||'zh-CN'),params:{message:'',metadata:{mobile_app_session_id:'web-'+Date.now()},items:items}};"
                + "    pendingChatAttachments=[];state.barOpen=false;state.dismissedPendingCount=0;ensureChatUploadUi();"
                + "    ws.send(JSON.stringify(frame));"
                + "    trace('CHAT_ATTACH','sent attachment-only frame for '+tid);"
                + "    return true;"
                + "  }catch(e){return false;}"
                + "}"
                + "function mergePendingIntoChatFrame(data){"
                + "  try{"
                + "    if(typeof data!=='string'||!pendingChatAttachments.length||data.indexOf('chat.stream')<0)return data;"
                + "    var obj=JSON.parse(data);"
                + "    if(!obj||obj.method!=='chat.stream'||!obj.params)return data;"
                + "    var items=Array.isArray(obj.params.items)?obj.params.items.slice():[];"
                + "    var hasText=false;"
                + "    for(var i=0;i<items.length;i++){if(items[i]&&items[i].type==='text'){hasText=true;break;}}"
                + "    if(!hasText){items.push({type:'text',text:String(obj.params.message||'')});}"
                + "    var merged=pendingChatAttachments.concat(items);"
                + "    obj.params.items=merged;"
                + "    pendingChatAttachments=[];state.barOpen=false;state.dismissedPendingCount=0;ensureChatUploadUi();"
                + "    trace('CHAT_ATTACH','injected '+merged.length+' items');"
                + "    return JSON.stringify(obj);"
                + "  }catch(e){return data;}"
                + "}"
                + "window.__museJarvisAddPendingAttachments=function(items){"
                + "  try{"
                + "    var arr=(typeof items==='string')?JSON.parse(items):items;"
                + "    if(!arr||!arr.length)return 0;"
                + "    var added=0;"
                + "    for(var i=0;i<arr.length;i++){var it=arr[i];if(it&&it.path){pendingChatAttachments.push(it);added++;}}"
                + "    if(added>0){state.dismissedPendingCount=0;ensureChatUploadUi();}else{updateChatUploadButton();}return added;"
                + "  }catch(e){return 0;}"
                + "};"
                + "window.__museJarvisPendingAttachmentCount=function(){try{return pendingChatAttachments.length;}catch(e){return 0;}};"
                + "try{"
                + "function noiseHead(buf,off,len,tag){"
                + "  if(!window.__museJarvisDebugNoise)return;"
                + "  try{"
                + "    var n=Math.min(len||0,128);"
                + "    var u=new Uint8Array(buf,off||0,n);"
                + "    var s='';"
                + "    for(var i=0;i<n;i++)s+=String.fromCharCode(u[i]);"
                + "    trace('NOISE_FRAME',tag+' len='+(len||0)+' head='+btoa(s));"
                + "  }catch(e){}"
                + "}"
                + "function noiseHeadData(data,tag,ws){"
                + "  if(!window.__museJarvisDebugNoise)return;"
                + "  try{"
                + "    if(!ws||!ws.__mjNoise)return;"
                + "    if((ws.__mjNoiseFrames||0)>=10)return;"
                + "    ws.__mjNoiseFrames=(ws.__mjNoiseFrames||0)+1;"
                + "    if(typeof data==='string'){trace('NOISE_FRAME',tag+' str len='+data.length+' head='+data.slice(0,64));return;}"
                + "    if(data instanceof ArrayBuffer){noiseHead(data,0,data.byteLength,tag);return;}"
                + "    if(data&&typeof data.arrayBuffer==='function'){data.arrayBuffer().then(function(b){noiseHead(b,0,b.byteLength,tag);}).catch(function(){});return;}"
                + "    if(data&&typeof data.byteLength==='number'&&data.buffer){noiseHead(data.buffer,data.byteOffset||0,data.byteLength,tag);}"
                + "  }catch(e){}"
                + "}"
                + "  var OrigWS=window.WebSocket;"
                + "  if(typeof OrigWS==='function'){"
                + "    if(OrigWS.prototype&&typeof OrigWS.prototype.send==='function'&&!OrigWS.prototype.send.__mjWrapped){"
                + "      var origProtoSend=OrigWS.prototype.send;"
                + "      var wrappedProtoSend=function(data){"
                + "        try{"
                + "          this.__mjSent=(this.__mjSent||0)+1;"
                + "          noiseHeadData(data,'out',this);"
                + "          if(typeof data==='string'){"
                + "            var mergedFrame=mergePendingIntoChatFrame(data);"
                + "            if(mergedFrame!==data){data=mergedFrame;}"
                + "            else if(this.__mjSent<=12){scanText(data,'WS');}"
                + "          }"
                + "        }catch(e){}"
                + "        return origProtoSend.call(this,data);"
                + "      };"
                + "      wrappedProtoSend.__mjWrapped=true;"
                + "      OrigWS.prototype.send=wrappedProtoSend;"
                + "    }"
                + "    var PatchedWS=function(url,protocols){"
                + "      try{"
                + "        var protoTok='';"
                + "        var plist=Array.isArray(protocols)?protocols:(typeof protocols==='string'?[protocols]:[]);"
                + "        for(var i=0;i<plist.length;i++){"
                + "          var pv=String(plist[i]||'').trim();"
                + "          var m=pv.match(/(eyJ[A-Za-z0-9_\\-.]{16,})/);"
                + "          if(m){protoTok=m[1];break;}"
                + "        }"
                + "        trace('WS_OPEN',redactUrl(String(url||''))+(plist.length?(' protos='+plist.length):''));"
                + "        emit(url,protoTok,'',5);"
                + "      }catch(e){}"
                + "      var ws=protocols!==undefined?new OrigWS(url,protocols):new OrigWS(url);"
                + "      try{var wu=String(url||'');if(/\\/gateway|\\/ws(\\?|$)/i.test(wu)){window.__museJarvisGatewayWS=ws;}ws.__mjNoise=/\\/v1\\/noise/i.test(wu);if(ws.__mjNoise&&window.__museJarvisDebugNoise){trace('NOISE_STACK',String((new Error()).stack||'').replace(/\\s+/g,' ').slice(0,240));}}catch(e){}"
                + "      try{"
                + "        var recvCnt=0;"
                + "        ws.addEventListener('message',function(ev){"
                + "          try{if(recvCnt<12&&ev&&typeof ev.data==='string'){recvCnt++;scanText(ev.data,'WS');}}catch(e){}"
                + "          try{noiseHeadData(ev&&ev.data,'in',ws);}catch(e){}"
                + "        });"
                + "      }catch(e){}"
                + "      return ws;"
                + "    };"
                + "    PatchedWS.prototype=OrigWS.prototype;"
                + "    PatchedWS.CONNECTING=OrigWS.CONNECTING;PatchedWS.OPEN=OrigWS.OPEN;"
                + "    PatchedWS.CLOSING=OrigWS.CLOSING;PatchedWS.CLOSED=OrigWS.CLOSED;"
                + "    window.WebSocket=PatchedWS;"
                + "  }"
                + "}catch(e){}"
                + "function scanStorage(){"
                + "  try{"
                + "    [window.localStorage,window.sessionStorage].forEach(function(st){"
                + "      if(!st)return;"
                + "      for(var i=0;i<st.length;i++){"
                + "        var k=st.key(i)||'';var v=st.getItem(k);"
                + "        if(!v||v.length>100000)continue;"
                + "        if(v.indexOf('eyJ')===0&&v.length>=20&&v.indexOf('.')>0){emit('',v,'',/(jwt|token|jarvis|vm|sandbox|gateway)/i.test(k)?4:2);continue;}"
                + "        if(v.indexOf('/gateway')>=0||v.indexOf('/fs/')>=0||v.indexOf('vm_jwt')>=0||v.indexOf('vmJwt')>=0||v.indexOf('eyJ')>=0)scanText(v,'STORAGE');"
                + "      }"
                + "    });"
                + "  }catch(e){}"
                + "  try{"
                + "    if(document.cookie&&document.cookie.indexOf('eyJ')>=0){scanText(document.cookie,'COOKIE');}"
                + "  }catch(e){}"
                + "}"
                + "function scanDomAndResources(){"
                + "  try{"
                + "    if(window.performance&&performance.getEntriesByType){"
                + "      var entries=performance.getEntriesByType('resource')||[];"
                + "      for(var i=scannedResCount;i<entries.length;i++){"
                + "        var nm=entries[i]&&entries[i].name;"
                + "        if(nm&&(nm.indexOf('/fs/')>=0||nm.indexOf('/gateway')>=0||nm.indexOf('ecto1usercontent')>=0||nm.indexOf('metaaiusercontent')>=0)){"
                + "          trace('PERF',redactUrl(nm));emit(nm,'','',3);"
                + "        }"
                + "      }"
                + "      scannedResCount=entries.length;"
                + "    }"
                + "  }catch(e){}"
                + "  try{"
                + "    if(Array.isArray(window.__next_f)){"
                + "      for(var j=scannedNextFCount;j<window.__next_f.length;j++){"
                + "        var chunk=window.__next_f[j];"
                + "        if(Array.isArray(chunk)&&typeof chunk[1]==='string')scanText(chunk[1],'NEXT_F');"
                + "      }"
                + "      scannedNextFCount=window.__next_f.length;"
                + "    }"
                + "  }catch(e){}"
                + "  try{"
                + "    if(window.__NEXT_DATA__&&!window.__museNextDataScanned){"
                + "      window.__museNextDataScanned=true;"
                + "      scanText(JSON.stringify(window.__NEXT_DATA__),'NEXT_DATA');"
                + "    }"
                + "  }catch(e){}"
                + "  try{"
                + "    if(document.scripts&&document.scripts.length>scannedScriptCount){"
                + "      for(var s=scannedScriptCount;s<document.scripts.length;s++){"
                + "        var sc=document.scripts[s];"
                + "        if(sc&&!sc.src&&sc.textContent&&sc.textContent.length<500000)scanText(sc.textContent,'SCRIPT');"
                + "      }"
                + "      scannedScriptCount=document.scripts.length;"
                + "    }"
                + "  }catch(e){}"
                + "}"
                + "function sanitizeUploadName(raw){"
                + "  var n=String(raw||'').trim();"
                + "  var sl=Math.max(n.lastIndexOf('/'),n.lastIndexOf('\\\\'));"
                + "  if(sl>=0)n=n.slice(sl+1).trim();"
                + "  if(!n)return 'upload';"
                + "  var dot=n.lastIndexOf('.');"
                + "  var base=dot>0?n.slice(0,dot):n;"
                + "  var ext=dot>0?n.slice(dot):'';"
                + "  base=base.replace(/[^a-zA-Z0-9._-]/g,'_').replace(/^\\.+|\\.+$/g,'');"
                + "  if(!base||!base.replace(/_/g,''))base='upload';"
                + "  if(base.length>64)base=base.slice(0,64);"
                + "  var cleanExt='';"
                + "  if(ext){var f=ext.replace(/[^a-zA-Z0-9.]/g,'');if(f.indexOf('.')===0&&f.length>1&&f.indexOf('..')<0)cleanExt=f.slice(0,16);}"
                + "  return base+cleanExt;"
                + "}"
                + "function isDarkPage(){"
                + "  try{"
                + "    var de=document.documentElement;"
                + "    if(de&&(de.classList.contains('dark')||de.getAttribute('data-theme')==='dark'))return true;"
                + "    if(de&&(de.classList.contains('light')||de.getAttribute('data-theme')==='light'))return false;"
                + "    var bg=document.body?getComputedStyle(document.body).backgroundColor:'';"
                + "    var m=bg&&bg.match(/\\d+/g);"
                + "    if(m&&m.length>=3){return ((+m[0])*299+(+m[1])*587+(+m[2])*114)/1000<128;}"
                + "  }catch(e){}"
                + "  return true;"
                + "}"
                + "var cachedFabBottom=null;var lastGlassDark=null;"
                + "function getSavedFabBottom(defaultBottom){"
                + "  if(cachedFabBottom!==null)return cachedFabBottom;"
                + "  var savedB=defaultBottom;"
                + "  try{var v=parseInt(localStorage.getItem('__muse_fab_bottom')||'',10);if(!isNaN(v)&&v>=36&&v<=window.innerHeight-90)savedB=v;}catch(e){}"
                + "  cachedFabBottom=savedB;"
                + "  return savedB;"
                + "}"
                + "function applyGlassBarStyle(bar,defaultBottom,force){"
                + "  if(!bar)return;"
                + "  var dark=isDarkPage();"
                + "  if(!force&&bar.__mjStyledDark===dark)return;"
                + "  bar.__mjStyledDark=dark;"
                + "  bar.style.bottom=getSavedFabBottom(defaultBottom)+'px';"
                + "  bar.style.background=dark?'rgba(24,28,38,0.86)':'rgba(255,255,255,0.92)';"
                + "  bar.style.color=dark?'#F1F5F9':'#17191E';"
                + "  bar.style.border=dark?'1px solid rgba(255,255,255,0.14)':'1px solid rgba(15,23,42,0.12)';"
                + "  bar.style.boxShadow=dark?'0 8px 24px rgba(0,0,0,0.45)':'0 8px 24px rgba(15,23,42,0.14)';"
                + "  bar.style.backdropFilter='blur(12px)';"
                + "  bar.style.webkitBackdropFilter='blur(12px)';"
                + "}"
                + "function attachVerticalDrag(bar){"
                + "  if(!bar||bar.__mjDragBound)return;bar.__mjDragBound=true;"
                + "  var startY=0,startBottom=0,moved=false;"
                + "  bar.addEventListener('touchstart',function(ev){"
                + "    if(!ev.touches||!ev.touches.length)return;"
                + "    startY=ev.touches[0].clientY;startBottom=parseInt(bar.style.bottom||'84',10)||84;moved=false;"
                + "  },{passive:true});"
                + "  bar.addEventListener('touchmove',function(ev){"
                + "    if(!ev.touches||!ev.touches.length)return;"
                + "    var dy=startY-ev.touches[0].clientY;"
                + "    if(Math.abs(dy)>8){"
                + "      moved=true;"
                + "      var nb=Math.max(36,Math.min(window.innerHeight-90,Math.round(startBottom+dy)));"
                + "      bar.style.bottom=nb+'px';"
                + "      ev.preventDefault();"
                + "    }"
                + "  },{passive:false});"
                + "  bar.addEventListener('touchend',function(){"
                + "    if(moved){bar.__mjDraggedAt=Date.now();var b=parseInt(bar.style.bottom||'84',10)||84;cachedFabBottom=b;try{localStorage.setItem('__muse_fab_bottom',String(b));}catch(e){}}"
                + "  },{passive:true});"
                + "}"
                + "function isSystemFilesView(){"
                + "  try{"
                + "    var href=(location.href||'').toLowerCase();"
                + "    if(href.indexOf('file')>=0||href.indexOf('workspace')>=0||href.indexOf('library')>=0||href.indexOf('system')>=0)return true;"
                + "    var hs=document.querySelectorAll('h1,h2,h3,[role=\"heading\"],[aria-current=\"page\"]');"
                + "    for(var i=0;i<hs.length&&i<16;i++){"
                + "      var t=(hs[i].textContent||'').trim().toLowerCase();"
                + "      if(t.indexOf('system files')>=0||t==='系统文件'||t.indexOf('workspace/user')>=0)return true;"
                + "    }"
                + "    if(state.lastFsAt&&(Date.now()-state.lastFsAt)<120000&&!isChatUploadPage())return true;"
                + "  }catch(e){}"
                + "  return false;"
                + "}"
                + "function syncUploadBarPath(){"
                + "  try{"
                + "    var cur=location.pathname||'';"
                + "    if(cur!==state.lastPath){state.lastPath=cur;state.barOpen=false;}"
                + "  }catch(e){}"
                + "}"
                + "function isUploadBarVisible(){"
                + "  try{"
                + "    var b1=document.getElementById('__muse_sysfiles_upload_bar');"
                + "    if(b1&&b1.style.display&&b1.style.display!=='none')return true;"
                + "    var b2=document.getElementById('__muse_chat_upload_bar');"
                + "    if(b2&&b2.style.display&&b2.style.display!=='none')return true;"
                + "  }catch(e){}"
                + "  return false;"
                + "}"
                + "function closeUploadBar(dismissPending){"
                + "  state.barOpen=false;"
                + "  if(dismissPending)state.dismissedPendingCount=pendingChatAttachments.length;"
                + "  var b1=document.getElementById('__muse_sysfiles_upload_bar');if(b1)b1.style.display='none';"
                + "  var b2=document.getElementById('__muse_chat_upload_bar');if(b2)b2.style.display='none';"
                + "}"
                + "function ensureSystemFilesUploadUi(){"
                + "  try{"
                + "    if(!document.body)return;"
                + "    syncUploadBarPath();"
                + "    var bar=document.getElementById('__muse_sysfiles_upload_bar');"
                + "    var visible=isSystemFilesView()&&state.barOpen;"
                + "    if(!visible){if(bar)bar.style.display='none';return;}"
                + "    if(!bar){"
                + "      bar=document.createElement('div');"
                + "      bar.id='__muse_sysfiles_upload_bar';"
                + "      bar.style.cssText='position:fixed;right:12px;bottom:84px;z-index:2147483647;display:flex;align-items:center;gap:6px;padding:6px 10px;border-radius:999px;font-size:12.5px;font-weight:600;font-family:system-ui,sans-serif;user-select:none;transition:background .2s,color .2s;';"
                + "      var btnUp=document.createElement('span');"
                + "      btnUp.id='__muse_sysfiles_up_btn';"
                + "      btnUp.textContent='⬆ 上传';"
                + "      btnUp.style.cssText='cursor:pointer;padding:3px 9px;border-radius:999px;background:#2F7CF6;color:#fff;';"
                + "      var btnNative=document.createElement('span');"
                + "      btnNative.id='__muse_sysfiles_native_btn';"
                + "      btnNative.textContent='⚡ 原生';"
                + "      btnNative.style.cssText='cursor:pointer;padding:3px 8px;border-radius:999px;background:rgba(47,124,246,0.16);color:#2F7CF6;font-size:11.5px;';"
                + "      btnNative.onclick=function(){"
                + "        if(Date.now()-(bar.__mjDraggedAt||0)<250)return;"
                + "        closeUploadBar(false);"
                + "        rescanNow();rememberWebFileInput();"
                + "        if(postNative('openNativeFilesUpload',{dir:state.dir}))return;"
                + "        trace('NATIVE','no openNativeFilesUpload bridge');"
                + "      };"
                + "      var btnHide=document.createElement('span');"
                + "      btnHide.textContent='✕';"
                + "      btnHide.style.cssText='cursor:pointer;padding:2px 4px;opacity:0.65;font-size:12px;';"
                + "      btnHide.onclick=function(){closeUploadBar(true);};"
                + "      btnUp.onclick=function(){"
                + "        if(Date.now()-(bar.__mjDraggedAt||0)<250)return;"
                + "        closeUploadBar(false);"
                + "        rescanNow();rememberWebFileInput();"
                + "        if(postNative('openSystemFilesUpload',{dir:state.dir}))return;"
                + "        if(clickWebFileInput())return;"
                + "      };"
                + "      bar.appendChild(btnUp);bar.appendChild(btnNative);bar.appendChild(btnHide);"
                + "      attachVerticalDrag(bar);"
                + "      document.body.appendChild(bar);"
                + "      applyGlassBarStyle(bar,84,true);"
                + "    }else{bar.style.display='flex';applyGlassBarStyle(bar,84,false);}"
                + "  }catch(e){}"
                + "}"
                + "function ensureChatUploadUi(){"
                + "  try{"
                + "    if(!document.body)return;"
                + "    syncUploadBarPath();"
                + "    var bar=document.getElementById('__muse_chat_upload_bar');"
                + "    var sysVisible=isSystemFilesView();"
                + "    var hasActivePending=pendingChatAttachments.length>0&&pendingChatAttachments.length>state.dismissedPendingCount;"
                + "    var canChat=isChatUploadPage()||!!findWebFileInput();"
                + "    var visible=!sysVisible&&canChat&&(state.barOpen||hasActivePending);"
                + "    if(!visible){if(bar)bar.style.display='none';return;}"
                + "    if(!bar){"
                + "      bar=document.createElement('div');"
                + "      bar.id='__muse_chat_upload_bar';"
                + "      bar.style.cssText='position:fixed;right:12px;bottom:84px;z-index:2147483646;display:flex;align-items:center;gap:6px;padding:6px 10px;border-radius:999px;font-size:12.5px;font-weight:600;font-family:system-ui,sans-serif;user-select:none;transition:background .2s,color .2s;';"
                + "      var btn=document.createElement('span');"
                + "      btn.id='__muse_chat_upload_btn';"
                + "      btn.textContent='📎 添加附件';"
                + "      btn.style.cssText='cursor:pointer;padding:3px 9px;border-radius:999px;background:#2F7CF6;color:#fff;';"
                + "      var sendBtn=document.createElement('span');"
                + "      sendBtn.id='__muse_chat_send_btn';"
                + "      sendBtn.textContent='仅发';"
                + "      sendBtn.style.cssText='cursor:pointer;padding:3px 8px;border-radius:999px;background:rgba(40,180,77,0.18);color:#28B44D;display:none;font-size:11.5px;';"
                + "      sendBtn.onclick=function(){if(Date.now()-(bar.__mjDraggedAt||0)<250)return;if(!sendPendingChatNow())trace('CHAT_ATTACH','send attachment-only skipped');};"
                + "      var btnNative=document.createElement('span');"
                + "      btnNative.id='__muse_chat_native_btn';"
                + "      btnNative.textContent='⚡ 原生';"
                + "      btnNative.style.cssText='cursor:pointer;padding:3px 8px;border-radius:999px;background:rgba(47,124,246,0.16);color:#2F7CF6;font-size:11.5px;';"
                + "      btnNative.onclick=function(){"
                + "        if(Date.now()-(bar.__mjDraggedAt||0)<250)return;"
                + "        closeUploadBar(false);"
                + "        rescanNow();rememberWebFileInput();"
                + "        if(postNative('openNativeChatUpload',{}))return;"
                + "        trace('NATIVE','no openNativeChatUpload bridge');"
                + "      };"
                + "      var hide=document.createElement('span');"
                + "      hide.textContent='✕';"
                + "      hide.style.cssText='cursor:pointer;padding:2px 4px;opacity:0.65;font-size:12px;';"
                + "      hide.onclick=function(){closeUploadBar(true);};"
                + "      btn.onclick=function(){"
                + "        if(Date.now()-(bar.__mjDraggedAt||0)<250)return;"
                + "        closeUploadBar(false);"
                + "        rescanNow();rememberWebFileInput();"
                + "        if(postNative('openClientChatUpload',{}))return;"
                + "        if(clickWebFileInput())return;"
                + "      };"
                + "      bar.appendChild(btn);bar.appendChild(btnNative);bar.appendChild(sendBtn);bar.appendChild(hide);"
                + "      attachVerticalDrag(bar);"
                + "      document.body.appendChild(bar);"
                + "      applyGlassBarStyle(bar,84,true);"
                + "    }else{bar.style.display='flex';applyGlassBarStyle(bar,84,false);}"
                + "    updateChatUploadButton();"
                + "  }catch(e){}"
                + "}"
                + "window.__museJarvisSetUploadBarOpen=function(open){"
                + "  try{"
                + "    syncUploadBarPath();"
                + "    if(!open){closeUploadBar(true);return 'hidden';}"
                + "    var canShow=isSystemFilesView()||isChatUploadPage()||!!findWebFileInput();"
                + "    if(!canShow)return 'not_upload_page';"
                + "    state.barOpen=true;state.barOpenedAt=Date.now();state.dismissedPendingCount=0;"
                + "    ensureSystemFilesUploadUi();ensureChatUploadUi();"
                + "    return isUploadBarVisible()?'shown':'not_upload_page';"
                + "  }catch(e){return 'err';}"
                + "};"
                + "window.__museJarvisToggleUploadBar=function(){"
                + "  return window.__museJarvisSetUploadBarOpen(!isUploadBarVisible());"
                + "};"
                + "try{"
                + "  document.addEventListener('pointerdown',function(ev){"
                + "    try{"
                + "      if(!state.barOpen||pendingChatAttachments.length>0)return;"
                + "      if(Date.now()-(state.barOpenedAt||0)<250)return;"
                + "      var t=ev&&ev.target;"
                + "      var b1=document.getElementById('__muse_sysfiles_upload_bar');"
                + "      var b2=document.getElementById('__muse_chat_upload_bar');"
                + "      if((b1&&b1.contains(t))||(b2&&b2.contains(t)))return;"
                + "      if((b1&&Date.now()-(b1.__mjDraggedAt||0)<250)||(b2&&Date.now()-(b2.__mjDraggedAt||0)<250))return;"
                + "      closeUploadBar(false);"
                + "    }catch(e){}"
                + "  },true);"
                + "  document.addEventListener('keydown',function(ev){"
                + "    try{if(ev&&ev.key==='Escape'&&state.barOpen&&pendingChatAttachments.length===0)closeUploadBar(false);}catch(e){}"
                + "  });"
                + "  window.addEventListener('dragenter',function(ev){"
                + "    try{"
                + "      if(state.barOpen)return;"
                + "      var ts=ev&&ev.dataTransfer&&ev.dataTransfer.types;"
                + "      if(ts&&Array.prototype.indexOf.call(ts,'Files')>=0){window.__museJarvisSetUploadBarOpen(true);}"
                + "    }catch(e){}"
                + "  });"
                + "  window.addEventListener('drop',function(){"
                + "    try{if(state.barOpen&&pendingChatAttachments.length===0)setTimeout(function(){if(state.barOpen&&pendingChatAttachments.length===0)closeUploadBar(false);},400);}catch(e){}"
                + "  },true);"
                + "}catch(e){}"
                + "var lastPollAt=0;"
                + "function rescanNow(force){"
                + "  if(!force&&document.hidden)return !!state.base;"
                + "  hydrateFromNative();"
                + "  probeVmList(false);"
                + "  if(!state.base||!state.jwt||force){scanStorage();scanDomAndResources();}"
                + "  ensureSystemFilesUploadUi();ensureChatUploadUi();"
                + "  return !!state.base;"
                + "}"
                + "function adaptiveTick(){"
                + "  if(document.hidden)return;"
                + "  var now=Date.now();"
                + "  var interval=(state.base&&state.jwt)?5000:2500;"
                + "  if(now-lastPollAt<interval)return;"
                + "  lastPollAt=now;"
                + "  rescanNow(false);"
                + "}"
                + "var navDebounce=null;"
                + "function scheduleUiRefresh(){"
                + "  if(navDebounce)clearTimeout(navDebounce);"
                + "  navDebounce=setTimeout(function(){ensureSystemFilesUploadUi();ensureChatUploadUi();},180);"
                + "}"
                + "try{"
                + "  var origPush=history.pushState;var origReplace=history.replaceState;"
                + "  if(typeof origPush==='function'){history.pushState=function(){var r=origPush.apply(this,arguments);scheduleUiRefresh();return r;};}"
                + "  if(typeof origReplace==='function'){history.replaceState=function(){var r=origReplace.apply(this,arguments);scheduleUiRefresh();return r;};}"
                + "  window.addEventListener('popstate',scheduleUiRefresh);"
                + "  document.addEventListener('visibilitychange',function(){if(!document.hidden)rescanNow(false);});"
                + "}catch(e){}"
                + "var scriptSeen={},scriptMatchCount=0;"
                + "function scanScriptText(u,txt){"
                + "  try{"
                + "    if(!txt)return;"
                + "    var pats=['async uploadFile','uploadFile:','fs/upload','fs/list','fs/download','fs/delete','/api/session/','presign','noise_message_2'];"
                + "    var found=0;"
                + "    for(var i=0;i<pats.length;i++){"
                + "      if(scriptMatchCount>=60)return;"
                + "      var idx=txt.indexOf(pats[i]);"
                + "      if(idx<0)continue;"
                + "      var sn=txt.slice(Math.max(0,idx-100),idx+170).replace(/\\s+/g,' ');"
                + "      trace('SCRIPT_API',String(u).split('/').pop().split('?')[0]+' ['+pats[i]+'] '+sn);"
                + "      scriptMatchCount++;found++;"
                + "      if(found>=3)break;"
                + "    }"
                + "  }catch(e){}"
                + "}"
                + "function scanScriptsForApis(){"
                + "  try{"
                + "    if(typeof origFetch!=='function')return;"
                + "    var urls={};"
                + "    var scripts=document.scripts||[];"
                + "    for(var i=0;i<scripts.length;i++){var src=scripts[i].src;if(src&&/\\.js(\\?|$)/i.test(src))urls[src]=1;}"
                + "    var todo=[];"
                + "    for(var u in urls){if(scriptSeen[u])continue;scriptSeen[u]=1;todo.push(u);}"
                + "    if(!todo.length)return;"
                + "    trace('SCRIPT_SCAN','new='+todo.length);"
                + "    var active=0,idx=0;"
                + "    function next(){"
                + "      if(idx>=todo.length||scriptMatchCount>=60||active>=3)return;"
                + "      var u=todo[idx++];active++;"
                + "      try{"
                + "        origFetch.call(window,u,{credentials:'omit',cache:'force-cache'}).then(function(r){"
                + "          return (r&&r.ok)?r.text():'';"
                + "        }).then(function(txt){"
                + "          active--;scanScriptText(u,txt);next();"
                + "        }).catch(function(){active--;next();});"
                + "      }catch(e){active--;next();}"
                + "    }"
                + "    for(var k=0;k<3;k++)next();"
                + "  }catch(e){}"
                + "}"
                + "window.__museJarvisScanScripts=function(){window.__museJarvisDebugNoise=true;scriptSeen={};scriptMatchCount=0;scanScriptsForApis();};"
                + "window.__museJarvisRescan=function(){return rescanNow(true);};"
                + "setInterval(adaptiveTick,2500);"
                + "setTimeout(function(){rescanNow(true);},350);"
                + "window.addEventListener('DOMContentLoaded',function(){rescanNow(true);});"
                + "})();";
    }
}
