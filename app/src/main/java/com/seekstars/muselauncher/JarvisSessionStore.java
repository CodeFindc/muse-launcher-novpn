package com.seekstars.muselauncher;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 按账号管理并自动捕获 Jarvis FS 凭据（Base URL + VM_JWT）：
 * - 内存热缓存 0ms 读取，落盘复用 FileManagerActivity 相同的 SharedPreferences（VM_JWT 经 ProxyCrypto Keystore 加密）；
 * - 支持从 WebView 原生请求（shouldInterceptRequest）与 JS Hook（fetch / XHR / WebSocket）双通道自动捕获，
 *   免去用户手动抓包、复制粘贴 Base URL 与 VM_JWT。
 */
public final class JarvisSessionStore {

    public static final String PREF_NAME = "jarvis_fs_prefs";
    public static final String KEY_BASE_URL_PREFIX = "base_url_";
    public static final String KEY_JWT_ENC_PREFIX = "vm_jwt_enc_";

    public static final class Credentials {
        public final String baseUrl;
        public final String jwt;

        public Credentials(String baseUrl, String jwt) {
            this.baseUrl = baseUrl == null ? "" : baseUrl;
            this.jwt = jwt == null ? "" : jwt;
        }

        public boolean isReady() {
            return !baseUrl.isEmpty() && !jwt.isEmpty();
        }
    }

    private static final ConcurrentHashMap<Long, String> BASE_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, String> JWT_CACHE = new ConcurrentHashMap<>();
    private static final ExecutorService IO_EXEC = Executors.newSingleThreadExecutor();
    private static final ProxyCrypto CRYPTO = new ProxyCrypto();

    private JarvisSessionStore() {}

    /** 从内存或持久化存储加载账号凭据（含 Keystore 解密，建议在后台线程调用）。 */
    public static Credentials loadBlocking(Context ctx, long accountId) {
        if (ctx == null || accountId <= 0) return new Credentials("", "");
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
        return new Credentials(base == null ? "" : base, jwt == null ? "" : jwt);
    }

    /** 仅读取内存热缓存（主线程安全，0ms）。 */
    public static Credentials peekMemory(long accountId) {
        if (accountId <= 0) return new Credentials("", "");
        String base = BASE_CACHE.get(accountId);
        String jwt = JWT_CACHE.get(accountId);
        return new Credentials(base == null ? "" : base, jwt == null ? "" : jwt);
    }

    /** 同步保存（加密失败不覆盖旧密文，建议在后台线程调用）。 */
    public static boolean saveBlocking(Context ctx, long accountId, String rawBase, String jwt) {
        if (ctx == null || accountId <= 0) return false;
        String resolved = JarvisFsClient.jarvisHttpBaseUrl(rawBase);
        if (resolved == null || jwt == null || jwt.trim().isEmpty()) return false;
        String cleanJwt = jwt.trim();
        String enc = CRYPTO.encrypt(cleanJwt);
        if (enc == null || enc.isEmpty()) return false;

        BASE_CACHE.put(accountId, resolved);
        JWT_CACHE.put(accountId, cleanJwt);
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        sp.edit()
                .putString(KEY_BASE_URL_PREFIX + accountId, resolved)
                .putString(KEY_JWT_ENC_PREFIX + accountId, enc)
                .apply();
        return true;
    }

    /** 自动捕获通道 A：从原生 WebResourceRequest 中提取 baseUrl / Bearer JWT。 */
    public static void captureFromNativeRequest(Context ctx, long accountId, String url, Map<String, String> headers) {
        if (ctx == null || accountId <= 0) return;
        String detectedBase = extractBaseUrl(url);
        String detectedJwt = null;
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey() != null && "authorization".equalsIgnoreCase(e.getKey())) {
                    detectedJwt = extractBearerJwt(e.getValue());
                    break;
                }
            }
        }
        if (detectedBase != null || detectedJwt != null) {
            updateCapturedAsync(ctx.getApplicationContext(), accountId, detectedBase, detectedJwt);
        }
    }

    /** 自动捕获通道 B：从 JS Hook（fetch / XHR / WebSocket）回传的 URL / Auth 中提取。 */
    public static void captureFromJsHook(Context ctx, long accountId, String url, String authHeader) {
        if (ctx == null || accountId <= 0) return;
        String detectedBase = extractBaseUrl(url);
        String detectedJwt = extractBearerJwt(authHeader);
        if (detectedJwt == null && url != null) {
            detectedJwt = extractQueryToken(url);
        }
        if (detectedBase != null || detectedJwt != null) {
            updateCapturedAsync(ctx.getApplicationContext(), accountId, detectedBase, detectedJwt);
        }
    }

    private static void updateCapturedAsync(Context appCtx, long accountId, String detectedBase, String detectedJwt) {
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

    static String extractBaseUrl(String rawUrl) {
        if (rawUrl == null) return null;
        String u = rawUrl.trim();
        if (u.startsWith("wss://")) {
            return JarvisFsClient.jarvisHttpBaseUrl(u);
        }
        if (u.startsWith("https://")) {
            int fsIdx = u.indexOf("/fs/");
            if (fsIdx > 8) {
                String candidate = u.substring(0, fsIdx + 1);
                return JarvisFsClient.jarvisHttpBaseUrl(candidate);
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

    private static String extractQueryToken(String url) {
        int q = url.indexOf('?');
        if (q < 0) return null;
        String query = url.substring(q + 1);
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = pair.substring(0, eq).toLowerCase(Locale.ROOT);
            if ("token".equals(k) || "jwt".equals(k) || "access_token".equals(k)) {
                String v = pair.substring(eq + 1).trim();
                if (v.length() >= 16 && v.startsWith("eyJ")) {
                    return v;
                }
            }
        }
        return null;
    }

    /**
     * 轻量 DocumentStart 脚本：监听 fetch / XHR / WebSocket，将 Jarvis 网关 URL 与 Bearer JWT 回传给原生。
     */
    public static String buildAutoCaptureScript() {
        return "(function(){"
                + "if(window.__museJarvisHooked)return;window.__museJarvisHooked=true;"
                + "var lastKey='';"
                + "function emit(u,a){"
                + "  try{"
                + "    if(!window.__museJarvisBridge||!window.__museJarvisBridge.onCaptured)return;"
                + "    var uu=String(u||'');var aa=String(a||'');"
                + "    if(!aa&&uu.indexOf('/fs/')<0&&uu.indexOf('/gateway')<0)return;"
                + "    var k=uu.slice(0,120)+'|'+aa.slice(0,40);"
                + "    if(k===lastKey)return;lastKey=k;"
                + "    window.__museJarvisBridge.onCaptured(uu,aa);"
                + "  }catch(e){}"
                + "}"
                + "try{"
                + "  var origFetch=window.fetch;"
                + "  if(typeof origFetch==='function'){"
                + "    window.fetch=function(input,init){"
                + "      try{"
                + "        var url=(typeof input==='string')?input:(input&&input.url?input.url:'');"
                + "        var auth='';"
                + "        var hdrs=(init&&init.headers)||(input&&input.headers);"
                + "        if(hdrs){"
                + "          if(typeof hdrs.get==='function'){auth=hdrs.get('Authorization')||hdrs.get('authorization')||'';}"
                + "          else if(Array.isArray(hdrs)){for(var i=0;i<hdrs.length;i++){if(String(hdrs[i][0]).toLowerCase()==='authorization')auth=hdrs[i][1];}}"
                + "          else{for(var p in hdrs){if(String(p).toLowerCase()==='authorization')auth=hdrs[p];}}"
                + "        }"
                + "        if(url||auth)emit(url,auth);"
                + "      }catch(e){}"
                + "      return origFetch.apply(this,arguments);"
                + "    };"
                + "  }"
                + "}catch(e){}"
                + "try{"
                + "  var origOpen=XMLHttpRequest.prototype.open;"
                + "  var origSetHdr=XMLHttpRequest.prototype.setRequestHeader;"
                + "  XMLHttpRequest.prototype.open=function(m,u){this.__mjUrl=u;return origOpen.apply(this,arguments);};"
                + "  XMLHttpRequest.prototype.setRequestHeader=function(k,v){"
                + "    try{if(String(k).toLowerCase()==='authorization')emit(this.__mjUrl||'',v);}catch(e){}"
                + "    return origSetHdr.apply(this,arguments);"
                + "  };"
                + "}catch(e){}"
                + "try{"
                + "  var OrigWS=window.WebSocket;"
                + "  if(typeof OrigWS==='function'){"
                + "    var PatchedWS=function(url,protocols){"
                + "      try{emit(url,'');}catch(e){}"
                + "      return protocols!==undefined?new OrigWS(url,protocols):new OrigWS(url);"
                + "    };"
                + "    PatchedWS.prototype=OrigWS.prototype;"
                + "    PatchedWS.CONNECTING=OrigWS.CONNECTING;PatchedWS.OPEN=OrigWS.OPEN;"
                + "    PatchedWS.CLOSING=OrigWS.CLOSING;PatchedWS.CLOSED=OrigWS.CLOSED;"
                + "    window.WebSocket=PatchedWS;"
                + "  }"
                + "}catch(e){}"
                + "})();";
    }
}
