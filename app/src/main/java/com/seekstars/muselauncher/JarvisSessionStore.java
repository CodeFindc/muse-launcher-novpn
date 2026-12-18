package com.seekstars.muselauncher;

import android.content.Context;
import android.content.SharedPreferences;
import android.webkit.CookieManager;

import androidx.webkit.Profile;
import androidx.webkit.ProfileStore;
import androidx.webkit.WebViewFeature;

import org.json.JSONObject;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 按账号管理并自动捕获 Jarvis FS 凭据与目录状态，并在网页「System files」页面自动注入上传按钮：
 * - 捕获通道 A：WebView shouldInterceptRequest 原生拦截（URL + Authorization/自定义 JWT 头 + Query Token）；
 * - 捕获通道 B：DocumentStart JS Hook 拦截 fetch / XHR（含相对路径、Next.js text/x-component RSC、JSON 响应体）、
 *   WebSocket（握手 URL、protocols、首帧鉴权消息）、self.__next_f / __NEXT_DATA__、performance resource 与 storage；
 * - 双向同步：受信任源页面可从原生回填已保存的凭据，避免页面刷新后丢失；
 * - Cookie 鉴权兜底：支持读取账号独立 Profile（acct_<id>）的 CookieManager，即使接口走同源 Cookie 也可免配置直传；
 * - System files 页面内上传按钮：检测到网页处于 System files 视图时自动展示「⬆ 上传文件」胶囊按钮，
 *   智能控制跨域 withCredentials 规避 CORS 失败，异常自动平滑转原生 FileManagerActivity。
 */
public final class JarvisSessionStore {

    public static final String PREF_NAME = "jarvis_fs_prefs";
    public static final String KEY_BASE_URL_PREFIX = "base_url_";
    public static final String KEY_JWT_ENC_PREFIX = "vm_jwt_enc_";

    public static final class Credentials {
        public final String baseUrl;
        public final String jwt;
        public final String lastDir;

        public Credentials(String baseUrl, String jwt, String lastDir) {
            this.baseUrl = baseUrl == null ? "" : baseUrl;
            this.jwt = jwt == null ? "" : jwt;
            this.lastDir = (lastDir == null || lastDir.trim().isEmpty())
                    ? "workspace/user/files" : lastDir.trim();
        }

        public boolean hasBaseUrl() {
            return !baseUrl.isEmpty();
        }

        public boolean isReady() {
            return !baseUrl.isEmpty() && !jwt.isEmpty();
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
    private static final ConcurrentHashMap<Long, CaptureDiag> DIAG_CACHE = new ConcurrentHashMap<>();
    private static final ExecutorService IO_EXEC = Executors.newSingleThreadExecutor();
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
        return new Credentials(base == null ? "" : base, jwt == null ? "" : jwt, DIR_CACHE.get(accountId));
    }

    /** 构建供受信任页面 JS Bridge 回填的 JSON 状态（调用方必须先校验页面 origin）。 */
    public static String buildSavedStateJson(Context ctx, long accountId) {
        try {
            Credentials c = loadBlocking(ctx, accountId);
            JSONObject obj = new JSONObject();
            obj.put("baseUrl", c.baseUrl);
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

    /** 获取账号独立 WebView Profile 对应 URL 的 Cookie（用于无 JWT 但走 Cookie 鉴权的接口）。 */
    public static String getAccountCookie(long accountId, String targetUrl) {
        if (targetUrl == null || targetUrl.isEmpty()) return "";
        try {
            if (accountId > 0 && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                Profile p = ProfileStore.getInstance().getProfile("acct_" + accountId);
                if (p != null && p.getCookieManager() != null) {
                    String c = p.getCookieManager().getCookie(targetUrl);
                    if (c != null && !c.isEmpty()) return c;
                }
            }
            String fallback = CookieManager.getInstance().getCookie(targetUrl);
            return fallback != null ? fallback : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** 同步保存（加密失败不覆盖旧密文，允许仅保存 baseUrl 或同时保存 baseUrl+jwt）。 */
    public static boolean saveBlocking(Context ctx, long accountId, String rawBase, String jwt) {
        if (ctx == null || accountId <= 0) return false;
        String resolved = JarvisFsClient.jarvisHttpBaseUrl(rawBase);
        if (resolved == null) return false;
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

    /** 自动捕获通道 A：从原生 WebResourceRequest 中提取 baseUrl / Bearer JWT / 自定义头 / Query Token。 */
    public static void captureFromNativeRequest(Context ctx, long accountId, String url, Map<String, String> headers) {
        if (ctx == null || accountId <= 0) return;
        String detectedBase = extractBaseUrl(url);
        String detectedJwt = null;
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey() == null) continue;
                String key = e.getKey().toLowerCase(Locale.ROOT);
                if ("authorization".equals(key)) {
                    detectedJwt = extractBearerJwt(e.getValue());
                    if (detectedJwt != null) break;
                } else if ("x-vm-jwt".equals(key) || "x-jarvis-token".equals(key)
                        || "x-auth-token".equals(key) || "x-access-token".equals(key)
                        || "x-token".equals(key)) {
                    String raw = e.getValue() == null ? "" : e.getValue().trim();
                    if (raw.length() >= 16 && !raw.contains(" ")) {
                        detectedJwt = raw;
                        break;
                    }
                }
            }
        }
        if (detectedJwt == null && url != null) {
            detectedJwt = extractQueryToken(url);
        }
        if (detectedJwt != null && detectedBase == null && !isJarvisLikeUrl(url) && !detectedJwt.startsWith("eyJ")) {
            detectedJwt = null;
        }
        if (detectedBase != null || detectedJwt != null) {
            DIAG_CACHE.put(accountId, new CaptureDiag(
                    detectedBase != null ? detectedBase : url, "native_request", System.currentTimeMillis()));
            updateCapturedAsync(ctx.getApplicationContext(), accountId, detectedBase, detectedJwt, null);
        }
    }

    /** 自动捕获通道 B：从 JS Hook 回传的 URL / Auth / 当前目录中提取。 */
    public static void captureFromJsHook(Context ctx, long accountId, String url, String authHeader, String dirPath) {
        if (ctx == null || accountId <= 0) return;
        String detectedBase = extractBaseUrl(url);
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
                DIAG_CACHE.put(accountId, new CaptureDiag(
                        detectedBase != null ? detectedBase : (url == null ? "" : url), "js_hook", System.currentTimeMillis()));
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
                    || "auth".equals(k) || "vm_jwt".equals(k)) {
                String v = pair.substring(eq + 1).trim();
                if (v.length() >= 16 && v.startsWith("eyJ")) {
                    return v;
                }
            }
        }
        return null;
    }

    /**
     * DocumentStart 注入脚本：
     * 1. 全通道捕获 baseUrl / VM_JWT / 当前目录（fetch、XHR、Next.js RSC/SSR、WebSocket 握手/子协议/鉴权帧、
     *    performance resource、localStorage/sessionStorage，并支持从原生已保存凭据回填）；
     * 2. 当页面处于「System files」视图时，自动在页面内注入原生风格的「⬆ 上传文件」浮动按钮，
     *    智能控制跨域 withCredentials 避免 CORS 拦截，失败自动平滑转原生 FileManagerActivity。
     */
    public static String buildAutoCaptureScript() {
        return "(function(){"
                + "if(window.__museJarvisHooked){if(window.__museJarvisRescan)window.__museJarvisRescan();return;}"
                + "window.__museJarvisHooked=true;"
                + "var state={base:'',jwt:'',dir:'workspace/user/files',lastFsAt:0,hiddenByUser:false};"
                + "var lastKey='';var scannedResCount=0;var scannedScriptCount=0;var scannedNextFCount=0;"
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
                + "      if(k==='token'||k==='jwt'||k==='access_token'||k==='auth'||k==='vm_jwt'){"
                + "        var v=decodeURIComponent(kv.slice(1).join('=')).trim();"
                + "        if(v.length>=16&&v.indexOf('eyJ')===0)return v;"
                + "      }"
                + "    }"
                + "  }catch(e){}"
                + "  return '';"
                + "}"
                + "function toHttpBase(u){"
                + "  if(!u)return '';"
                + "  u=resolveUrl(u);"
                + "  if(u.indexOf('wss://')===0){"
                + "    var q=u.indexOf('?');var clean=q>0?u.slice(0,q):u;"
                + "    if(clean.indexOf('/gateway')>0){"
                + "      var b='https://'+clean.slice(6).replace('/gateway','');"
                + "      if(b.endsWith('/ws'))b=b.slice(0,-3);"
                + "      return b.endsWith('/')?b:(b+'/');"
                + "    }"
                + "    if(clean.endsWith('/ws')){"
                + "      var b2='https://'+clean.slice(6,-3);"
                + "      return b2.endsWith('/')?b2:(b2+'/');"
                + "    }"
                + "  }"
                + "  if(u.indexOf('https://')===0){"
                + "    var idx=u.indexOf('/fs/');"
                + "    if(idx>8)return u.slice(0,idx+1);"
                + "  }"
                + "  return '';"
                + "}"
                + "function isTrustedAuthUrl(u){"
                + "  if(!u)return true;"
                + "  var l=u.toLowerCase();"
                + "  return l.indexOf('/fs/')>=0||l.indexOf('/gateway')>=0||l.indexOf('muse.ai')>=0||l.indexOf('meta.ai')>=0||l.indexOf('ecto1usercontent.com')>=0||l.indexOf('metaaiusercontent.com')>=0;"
                + "}"
                + "function emit(u,a,d){"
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
                + "    if(tok)state.jwt=tok;"
                + "    if(d&&typeof d==='string'&&d.trim())state.dir=d.trim();"
                + "    if(!window.__museJarvisBridge||!window.__museJarvisBridge.onCaptured)return;"
                + "    var uu=String(ru||'');var aa=tok?('Bearer '+tok):String(a||'');var dd=String(d||'');"
                + "    if(!aa&&!dd&&!b&&uu.indexOf('/fs/')<0&&uu.indexOf('/gateway')<0)return;"
                + "    var k=uu.slice(0,120)+'|'+aa.slice(0,32)+'|'+dd;"
                + "    if(k===lastKey)return;lastKey=k;"
                + "    window.__museJarvisBridge.onCaptured(uu,aa,dd);"
                + "  }catch(e){}"
                + "}"
                + "function hydrateFromNative(){"
                + "  try{"
                + "    if(!window.__museJarvisBridge||!window.__museJarvisBridge.getSavedStateJson)return;"
                + "    var raw=window.__museJarvisBridge.getSavedStateJson();"
                + "    if(!raw||raw==='{}')return;"
                + "    var o=JSON.parse(raw);"
                + "    if(o&&o.baseUrl&&!state.base)state.base=o.baseUrl;"
                + "    if(o&&o.jwt&&!state.jwt)state.jwt=o.jwt;"
                + "    if(o&&o.lastDir&&(!state.dir||state.dir==='workspace/user/files'))state.dir=o.lastDir;"
                + "  }catch(e){}"
                + "}"
                + "function isTokenBearingUrl(u){"
                + "  if(!u)return false;"
                + "  var l=String(u).toLowerCase();"
                + "  if(!isTrustedAuthUrl(l))return false;"
                + "  return l.indexOf('/fs/')>=0||l.indexOf('/gateway')>=0||l.indexOf('/vm')>=0||l.indexOf('/jarvis')>=0"
                + "    ||l.indexOf('/sandbox')>=0||l.indexOf('/hatch')>=0||l.indexOf('/session')>=0||l.indexOf('/token')>=0"
                + "    ||l.indexOf('/workspace')>=0||l.indexOf('/files')>=0||l.indexOf('/thread')>=0||l.indexOf('/api/')>=0;"
                + "}"
                + "function scanText(txt,allowGenericToken){"
                + "  if(!txt||typeof txt!=='string'||txt.length>1000000)return;"
                + "  if(txt.indexOf('gateway')<0&&txt.indexOf('/fs/')<0&&txt.indexOf('eyJ')<0&&txt.indexOf('ecto1usercontent')<0&&txt.indexOf('metaaiusercontent')<0&&txt.indexOf('vm_jwt')<0&&txt.indexOf('vmJwt')<0&&txt.indexOf('jarvis_jwt')<0)return;"
                + "  try{"
                + "    var norm=(txt.indexOf('\\\\/')>=0||txt.indexOf('\\\\\"')>=0)?txt.replace(/\\\\\\//g,'/').replace(/\\\\\"/g,'\"'):txt;"
                + "    var mGw=norm.match(/wss:\\/\\/[^\"'\\s<>\\\\]+(?:\\/gateway[^\"'\\s<>\\\\]*|\\/(?:ws)(?:[?\"'\\s]|$))/);"
                + "    if(mGw)emit(mGw[0].replace(/[\"'\\s]+$/,''),'','');"
                + "    var mFs=norm.match(/https:\\/\\/[^\"'\\s<>\\\\]+\\/fs\\/[a-zA-Z0-9_\\-\\/]*/);"
                + "    if(mFs)emit(mFs[0],'','');"
                + "    var mJwt=norm.match(/\"(?:vm_jwt|vmJwt|jarvis_jwt|jarvisJwt|gateway_token|gatewayToken|gateway_jwt|sandbox_jwt|sandboxToken|vm_token|vmToken|fs_token|fsToken)\"\\s*:\\s*\"([A-Za-z0-9_\\-.]{20,})\"/);"
                + "    if(!mJwt&&allowGenericToken){"
                + "      mJwt=norm.match(/\"(?:access_token|auth_token|token|jwt)\"\\s*:\\s*\"(eyJ[A-Za-z0-9_\\-.]{16,})\"/);"
                + "    }"
                + "    if(mJwt)emit('',mJwt[1],'');"
                + "  }catch(e){}"
                + "}"
                + "function scanBodyForPath(url,body){"
                + "  try{"
                + "    if(!url||String(url).indexOf('/fs/list')<0||typeof body!=='string')return;"
                + "    var o=JSON.parse(body);if(o&&typeof o.path==='string'&&o.path.trim())emit(url,'',o.path.trim());"
                + "  }catch(e){}"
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
                + "try{"
                + "  var origFetch=window.fetch;"
                + "  if(typeof origFetch==='function'){"
                + "    window.fetch=function(input,init){"
                + "      var url=(typeof input==='string')?input:((input&&input.url)?input.url:((input&&input.href)?input.href:''));"
                + "      try{"
                + "        var auth=readAuthHeader(init&&init.headers)||readAuthHeader(input&&input.headers);"
                + "        if(url||auth)emit(url,auth,'');"
                + "        if(init&&init.body)scanBodyForPath(url,init.body);"
                + "      }catch(e){}"
                + "      var prom=origFetch.apply(this,arguments);"
                + "      if(prom&&typeof prom.then==='function'){"
                + "        prom.then(function(resp){"
                + "          try{"
                + "            if(resp&&resp.url)emit(resp.url,'','');"
                + "            var ct=(resp&&resp.headers&&resp.headers.get)?(resp.headers.get('content-type')||'').toLowerCase():'';"
                + "            if(resp&&resp.clone&&(ct.indexOf('json')>=0||ct.indexOf('text/x-component')>=0||ct.indexOf('text/plain')>=0||ct==='')){"
                + "              var allowGen=isTokenBearingUrl((resp&&resp.url)||url);"
                + "              resp.clone().text().then(function(t){scanText(t,allowGen);}).catch(function(){});"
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
                + "  XMLHttpRequest.prototype.open=function(m,u){this.__mjUrl=resolveUrl(u);return origOpen.apply(this,arguments);};"
                + "  XMLHttpRequest.prototype.setRequestHeader=function(k,v){"
                + "    try{var lk=String(k||'').toLowerCase();if(lk==='authorization'||lk==='x-vm-jwt'||lk==='x-jarvis-token'||lk==='x-auth-token'||lk==='x-access-token'||lk==='x-token')emit(this.__mjUrl||'',v,'');}catch(e){}"
                + "    return origSetHdr.apply(this,arguments);"
                + "  };"
                + "  XMLHttpRequest.prototype.send=function(body){"
                + "    try{if(this.__mjUrl)emit(this.__mjUrl,'','');scanBodyForPath(this.__mjUrl||'',body);}catch(e){}"
                + "    try{var selfUrl=this.__mjUrl||'';this.addEventListener('load',function(){if(typeof this.responseText==='string')scanText(this.responseText,isTokenBearingUrl(selfUrl));});}catch(e){}"
                + "    return origSend.apply(this,arguments);"
                + "  };"
                + "}catch(e){}"
                + "try{"
                + "  var OrigWS=window.WebSocket;"
                + "  if(typeof OrigWS==='function'){"
                + "    var PatchedWS=function(url,protocols){"
                + "      try{"
                + "        var protoTok='';"
                + "        var plist=Array.isArray(protocols)?protocols:(typeof protocols==='string'?[protocols]:[]);"
                + "        for(var i=0;i<plist.length;i++){"
                + "          var pv=String(plist[i]||'').trim();"
                + "          var m=pv.match(/(eyJ[A-Za-z0-9_\\-.]{16,})/);"
                + "          if(m){protoTok=m[1];break;}"
                + "        }"
                + "        emit(url,protoTok,'');"
                + "      }catch(e){}"
                + "      var ws=protocols!==undefined?new OrigWS(url,protocols):new OrigWS(url);"
                + "      try{"
                + "        var origWsSend=ws.send;var sentCnt=0;var recvCnt=0;"
                + "        ws.send=function(data){"
                + "          try{if(sentCnt<12&&typeof data==='string'){sentCnt++;scanText(data,true);}}catch(e){}"
                + "          return origWsSend.apply(this,arguments);"
                + "        };"
                + "        ws.addEventListener('message',function(ev){"
                + "          try{if(recvCnt<12&&ev&&typeof ev.data==='string'){recvCnt++;scanText(ev.data,true);}}catch(e){}"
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
                + "        if(v.indexOf('eyJ')===0&&v.length>=20&&v.indexOf('.')>0&&/(jwt|token|jarvis|vm|sandbox|gateway)/i.test(k)){emit('',v,'');continue;}"
                + "        if(v.indexOf('/gateway')>=0||v.indexOf('/fs/')>=0||v.indexOf('vm_jwt')>=0||v.indexOf('vmJwt')>=0||v.indexOf('eyJ')>=0)scanText(v);"
                + "      }"
                + "    });"
                + "  }catch(e){}"
                + "}"
                + "function scanDomAndResources(){"
                + "  try{"
                + "    if(window.performance&&performance.getEntriesByType){"
                + "      var entries=performance.getEntriesByType('resource')||[];"
                + "      for(var i=scannedResCount;i<entries.length;i++){"
                + "        var nm=entries[i]&&entries[i].name;"
                + "        if(nm&&(nm.indexOf('/fs/')>=0||nm.indexOf('/gateway')>=0))emit(nm,'','');"
                + "      }"
                + "      scannedResCount=entries.length;"
                + "    }"
                + "  }catch(e){}"
                + "  try{"
                + "    if(Array.isArray(window.__next_f)){"
                + "      for(var j=scannedNextFCount;j<window.__next_f.length;j++){"
                + "        var chunk=window.__next_f[j];"
                + "        if(Array.isArray(chunk)&&typeof chunk[1]==='string')scanText(chunk[1]);"
                + "      }"
                + "      scannedNextFCount=window.__next_f.length;"
                + "    }"
                + "  }catch(e){}"
                + "  try{"
                + "    if(window.__NEXT_DATA__&&!window.__museNextDataScanned){"
                + "      window.__museNextDataScanned=true;"
                + "      scanText(JSON.stringify(window.__NEXT_DATA__));"
                + "    }"
                + "  }catch(e){}"
                + "  try{"
                + "    if(document.scripts&&document.scripts.length>scannedScriptCount){"
                + "      for(var s=scannedScriptCount;s<document.scripts.length;s++){"
                + "        var sc=document.scripts[s];"
                + "        if(sc&&!sc.src&&sc.textContent&&sc.textContent.length<500000)scanText(sc.textContent);"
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
                + "function isSystemFilesView(){"
                + "  try{"
                + "    if(state.hiddenByUser)return false;"
                + "    var href=(location.href||'').toLowerCase();"
                + "    if(href.indexOf('file')>=0||href.indexOf('workspace')>=0||href.indexOf('library')>=0||href.indexOf('system')>=0)return true;"
                + "    if(state.lastFsAt&&(Date.now()-state.lastFsAt)<120000)return true;"
                + "    var bodyTxt=(document.body&&document.body.innerText)?document.body.innerText.slice(0,6000).toLowerCase():'';"
                + "    if(bodyTxt.indexOf('system files')>=0||bodyTxt.indexOf('系统文件')>=0||bodyTxt.indexOf('workspace/user')>=0||bodyTxt.indexOf('user/files')>=0)return true;"
                + "  }catch(e){}"
                + "  return false;"
                + "}"
                + "function ensureSystemFilesUploadUi(){"
                + "  try{"
                + "    if(!document.body)return;"
                + "    var bar=document.getElementById('__muse_sysfiles_upload_bar');"
                + "    var visible=isSystemFilesView();"
                + "    if(!visible){if(bar)bar.style.display='none';return;}"
                + "    if(!bar){"
                + "      bar=document.createElement('div');"
                + "      bar.id='__muse_sysfiles_upload_bar';"
                + "      bar.style.cssText='position:fixed;right:14px;bottom:84px;z-index:2147483647;display:flex;align-items:center;gap:6px;padding:8px 12px;border-radius:999px;background:#2F7CF6;color:#fff;font-size:13px;font-weight:600;box-shadow:0 6px 20px rgba(47,124,246,0.45);font-family:system-ui,sans-serif;user-select:none;';"
                + "      var btnUp=document.createElement('span');"
                + "      btnUp.id='__muse_sysfiles_up_btn';"
                + "      btnUp.textContent='⬆ 上传文件';"
                + "      btnUp.style.cssText='cursor:pointer;padding:2px 4px;';"
                + "      var btnMgr=document.createElement('span');"
                + "      btnMgr.textContent='管理';"
                + "      btnMgr.style.cssText='cursor:pointer;padding:2px 8px;border-radius:999px;background:rgba(255,255,255,0.22);font-size:11.5px;';"
                + "      var btnHide=document.createElement('span');"
                + "      btnHide.textContent='✕';"
                + "      btnHide.style.cssText='cursor:pointer;padding:2px 4px;opacity:0.8;font-size:12px;';"
                + "      btnHide.onclick=function(){state.hiddenByUser=true;bar.style.display='none';};"
                + "      var fileInput=document.createElement('input');"
                + "      fileInput.type='file';fileInput.multiple=true;fileInput.style.display='none';"
                + "      fileInput.onchange=function(){"
                + "        var files=Array.from(fileInput.files||[]);fileInput.value='';"
                + "        if(!files.length)return;"
                + "        hydrateFromNative();"
                + "        var targetBase=state.base||(location.origin+'/');"
                + "        var isSameOrigin=true;"
                + "        try{isSameOrigin=(new URL(targetBase).origin===location.origin);}catch(e){}"
                + "        var dir=state.dir||'workspace/user/files';"
                + "        if(!dir.endsWith('/'))dir+='/';"
                + "        var idx=0,ok=0;"
                + "        function fallbackNative(){"
                + "          if(window.__museJarvisBridge&&window.__museJarvisBridge.openSystemFilesUpload){window.__museJarvisBridge.openSystemFilesUpload(state.dir);}"
                + "          btnUp.textContent='⬆ 上传文件';"
                + "        }"
                + "        function next(){"
                + "          if(idx>=files.length){"
                + "            btnUp.textContent='✅ 已上传 '+ok+'/'+files.length;"
                + "            setTimeout(function(){btnUp.textContent='⬆ 上传文件';if(ok>0)location.reload();},1200);"
                + "            return;"
                + "          }"
                + "          var f=files[idx++];"
                + "          var cleanName=sanitizeUploadName(f.name);"
                + "          var fd=new FormData();"
                + "          fd.append('path',dir+cleanName);"
                + "          fd.append('create_parent','true');"
                + "          fd.append('overwrite','true');"
                + "          fd.append('file',f,cleanName);"
                + "          var xhr=new XMLHttpRequest();"
                + "          xhr.open('POST',targetBase+'fs/upload',true);"
                + "          xhr.withCredentials=(isSameOrigin||!state.jwt);"
                + "          if(state.jwt)xhr.setRequestHeader('Authorization','Bearer '+state.jwt);"
                + "          xhr.upload.onprogress=function(ev){if(ev.lengthComputable){var pct=Math.round(ev.loaded*100/ev.total);btnUp.textContent='上传中 '+idx+'/'+files.length+' ('+pct+'%)';}};"
                + "          xhr.onload=function(){"
                + "            var is2xx=xhr.status>=200&&xhr.status<300;"
                + "            var bodyOk=is2xx;"
                + "            if(is2xx&&xhr.responseText){try{var j=JSON.parse(xhr.responseText);if(j&&((j.ok===false)||j.error))bodyOk=false;}catch(e){}}"
                + "            if(bodyOk){ok++;next();}"
                + "            else{btnUp.textContent='失败 HTTP '+xhr.status;setTimeout(fallbackNative,900);}"
                + "          };"
                + "          xhr.onerror=function(){btnUp.textContent='转原生上传...';setTimeout(fallbackNative,600);};"
                + "          xhr.send(fd);"
                + "        }"
                + "        next();"
                + "      };"
                + "      btnUp.onclick=function(){"
                + "        rescanNow();"
                + "        if(state.base){fileInput.click();}"
                + "        else if(window.__museJarvisBridge&&window.__museJarvisBridge.openSystemFilesUpload){window.__museJarvisBridge.openSystemFilesUpload(state.dir);}"
                + "        else{fileInput.click();}"
                + "      };"
                + "      btnMgr.onclick=function(){"
                + "        rescanNow();"
                + "        if(window.__museJarvisBridge&&window.__museJarvisBridge.openSystemFilesManager){window.__museJarvisBridge.openSystemFilesManager(state.dir);}"
                + "      };"
                + "      bar.appendChild(btnUp);bar.appendChild(btnMgr);bar.appendChild(btnHide);bar.appendChild(fileInput);"
                + "      document.body.appendChild(bar);"
                + "    }else{bar.style.display='flex';}"
                + "  }catch(e){}"
                + "}"
                + "function rescanNow(){hydrateFromNative();scanStorage();scanDomAndResources();ensureSystemFilesUploadUi();return !!state.base;}"
                + "window.__museJarvisRescan=rescanNow;"
                + "setInterval(rescanNow,1500);"
                + "setTimeout(rescanNow,300);"
                + "window.addEventListener('DOMContentLoaded',rescanNow);"
                + "})();";
    }
}
