package com.seekstars.muselauncher;

import android.content.Context;
import android.content.SharedPreferences;
import android.webkit.CookieManager;

import androidx.webkit.Profile;
import androidx.webkit.ProfileStore;
import androidx.webkit.WebViewFeature;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 按账号管理并自动捕获 Jarvis FS 凭据与目录状态，并在网页「System files」页面自动注入上传按钮：
 * - 捕获通道 A：WebView shouldInterceptRequest 原生拦截（URL + Authorization Header）；
 * - 捕获通道 B：DocumentStart JS Hook 拦截 fetch / XHR（请求头、/fs/list 当前目录、JSON 响应体中的 vm_jwt/gateway_url）、
 *   WebSocket 握手 URL 以及 localStorage/sessionStorage；
 * - Cookie 鉴权兜底：支持读取账号独立 Profile（acct_<id>）的 CookieManager，即使接口走同源 Cookie 也可免配置直传；
 * - System files 页面内上传按钮：检测到网页处于 System files 视图时自动展示「+ 上传文件」胶囊按钮，
 *   支持直接在网页上下文中带进度上传到当前目录，或一键唤起原生 FileManagerActivity。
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

    private static final ConcurrentHashMap<Long, String> BASE_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, String> JWT_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, String> DIR_CACHE = new ConcurrentHashMap<>();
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
            updateCapturedAsync(ctx.getApplicationContext(), accountId, detectedBase, detectedJwt, null);
        }
    }

    /** 自动捕获通道 B：从 JS Hook 回传的 URL / Auth / 当前目录中提取。 */
    public static void captureFromJsHook(Context ctx, long accountId, String url, String authHeader, String dirPath) {
        if (ctx == null || accountId <= 0) return;
        String detectedBase = extractBaseUrl(url);
        String detectedJwt = extractBearerJwt(authHeader);
        if (detectedJwt == null && authHeader != null && authHeader.trim().startsWith("eyJ") && authHeader.trim().length() >= 16) {
            detectedJwt = authHeader.trim();
        }
        if (detectedJwt == null && url != null) {
            detectedJwt = extractQueryToken(url);
        }
        String cleanDir = (dirPath != null && !dirPath.trim().isEmpty()) ? dirPath.trim() : null;
        if (detectedBase != null || detectedJwt != null || cleanDir != null) {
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
     * DocumentStart 注入脚本：
     * 1. 全通道捕获 baseUrl / VM_JWT / 当前目录（fetch、XHR、WebSocket、响应 JSON、localStorage）；
     * 2. 当页面处于「System files」视图时，自动在页面内注入原生风格的「+ 上传到 System files」浮动按钮，
     *    支持直接在页面上下文中流式多选上传（自动带 Cookie + Bearer JWT + 实时进度条）并刷新列表，
     *    同时支持一键打开原生 FileManagerActivity。
     */
    public static String buildAutoCaptureScript() {
        return "(function(){"
                + "if(window.__museJarvisHooked)return;window.__museJarvisHooked=true;"
                + "var state={base:'',jwt:'',dir:'workspace/user/files',lastFsAt:0,hiddenByUser:false};"
                + "var lastKey='';"
                + "function toHttpBase(u){"
                + "  if(!u)return '';"
                + "  u=String(u).trim();"
                + "  if(u.indexOf('wss://')===0&&u.indexOf('/gateway')>0){"
                + "    var b='https://'+u.slice(6).replace('/gateway','');"
                + "    var q=b.indexOf('?');if(q>0)b=b.slice(0,q);"
                + "    if(b.endsWith('/ws'))b=b.slice(0,-3);"
                + "    return b.endsWith('/')?b:(b+'/');"
                + "  }"
                + "  if(u.indexOf('https://')===0){"
                + "    var idx=u.indexOf('/fs/');"
                + "    if(idx>8)return u.slice(0,idx+1);"
                + "  }"
                + "  return '';"
                + "}"
                + "function emit(u,a,d){"
                + "  try{"
                + "    var b=toHttpBase(u);if(b){state.base=b;state.lastFsAt=Date.now();}"
                + "    if(a){var t=String(a).trim();if(/^bearer\\s+/i.test(t))t=t.replace(/^bearer\\s+/i,'').trim();if(t.length>=16)state.jwt=t;}"
                + "    if(d&&typeof d==='string'&&d.trim())state.dir=d.trim();"
                + "    if(!window.__museJarvisBridge||!window.__museJarvisBridge.onCaptured)return;"
                + "    var uu=String(u||'');var aa=String(a||'');var dd=String(d||'');"
                + "    if(!aa&&!dd&&uu.indexOf('/fs/')<0&&uu.indexOf('/gateway')<0)return;"
                + "    var k=uu.slice(0,120)+'|'+aa.slice(0,32)+'|'+dd;"
                + "    if(k===lastKey)return;lastKey=k;"
                + "    window.__museJarvisBridge.onCaptured(uu,aa,dd);"
                + "  }catch(e){}"
                + "}"
                + "function scanJsonText(txt){"
                + "  if(!txt||txt.length>200000)return;"
                + "  try{"
                + "    var mGw=txt.match(/wss:\\/\\/[^\"'\\s\\\\]+\\/gateway[^\"'\\s\\\\]*/);"
                + "    if(mGw)emit(mGw[0],'','');"
                + "    var mJwt=txt.match(/\"(?:vm_jwt|vmJwt|jarvis_jwt|gateway_token|access_token)\"\\s*:\\s*\"(eyJ[A-Za-z0-9_\\-.]+)\"/);"
                + "    if(mJwt)emit('',mJwt[1],'');"
                + "  }catch(e){}"
                + "}"
                + "function scanBodyForPath(url,body){"
                + "  try{"
                + "    if(!url||String(url).indexOf('/fs/list')<0||typeof body!=='string')return;"
                + "    var o=JSON.parse(body);if(o&&typeof o.path==='string'&&o.path.trim())emit(url,'',o.path.trim());"
                + "  }catch(e){}"
                + "}"
                + "try{"
                + "  var origFetch=window.fetch;"
                + "  if(typeof origFetch==='function'){"
                + "    window.fetch=function(input,init){"
                + "      var url=(typeof input==='string')?input:(input&&input.url?input.url:'');"
                + "      try{"
                + "        var auth='';"
                + "        var hdrs=(init&&init.headers)||(input&&input.headers);"
                + "        if(hdrs){"
                + "          if(typeof hdrs.get==='function'){auth=hdrs.get('Authorization')||hdrs.get('authorization')||'';}"
                + "          else if(Array.isArray(hdrs)){for(var i=0;i<hdrs.length;i++){if(String(hdrs[i][0]).toLowerCase()==='authorization')auth=hdrs[i][1];}}"
                + "          else{for(var p in hdrs){if(String(p).toLowerCase()==='authorization')auth=hdrs[p];}}"
                + "        }"
                + "        if(url||auth)emit(url,auth,'');"
                + "        if(init&&init.body)scanBodyForPath(url,init.body);"
                + "      }catch(e){}"
                + "      var prom=origFetch.apply(this,arguments);"
                + "      if(prom&&typeof prom.then==='function'){"
                + "        prom.then(function(resp){"
                + "          try{"
                + "            var ct=(resp&&resp.headers&&resp.headers.get)?(resp.headers.get('content-type')||''):'';"
                + "            if(ct.indexOf('json')>=0&&resp.clone){resp.clone().text().then(scanJsonText).catch(function(){});}"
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
                + "  XMLHttpRequest.prototype.open=function(m,u){this.__mjUrl=u;return origOpen.apply(this,arguments);};"
                + "  XMLHttpRequest.prototype.setRequestHeader=function(k,v){"
                + "    try{if(String(k).toLowerCase()==='authorization')emit(this.__mjUrl||'',v,'');}catch(e){}"
                + "    return origSetHdr.apply(this,arguments);"
                + "  };"
                + "  XMLHttpRequest.prototype.send=function(body){"
                + "    try{scanBodyForPath(this.__mjUrl||'',body);}catch(e){}"
                + "    try{this.addEventListener('load',function(){if(typeof this.responseText==='string')scanJsonText(this.responseText);});}catch(e){}"
                + "    return origSend.apply(this,arguments);"
                + "  };"
                + "}catch(e){}"
                + "try{"
                + "  var OrigWS=window.WebSocket;"
                + "  if(typeof OrigWS==='function'){"
                + "    var PatchedWS=function(url,protocols){"
                + "      try{emit(url,'','');}catch(e){}"
                + "      return protocols!==undefined?new OrigWS(url,protocols):new OrigWS(url);"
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
                + "        var v=st.getItem(st.key(i));"
                + "        if(v&&v.length<50000&&(v.indexOf('/gateway')>=0||v.indexOf('vm_jwt')>=0||v.indexOf('vmJwt')>=0))scanJsonText(v);"
                + "      }"
                + "    });"
                + "  }catch(e){}"
                + "}"
                // System files 页面内上传按钮注入（不限标签名，兼容 React div/span/抽屉/iframe 及 /fs/list 活跃态）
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
                + "        var targetBase=state.base||(location.origin+'/');"
                + "        var dir=state.dir||'workspace/user/files';"
                + "        if(!dir.endsWith('/'))dir+='/';"
                + "        var idx=0,ok=0;"
                + "        function next(){"
                + "          if(idx>=files.length){"
                + "            btnUp.textContent='✅ 已上传 '+ok+'/'+files.length;"
                + "            setTimeout(function(){btnUp.textContent='⬆ 上传文件';if(ok>0)location.reload();},1200);"
                + "            return;"
                + "          }"
                + "          var f=files[idx++];"
                + "          var cleanName=f.name.replace(/[^a-zA-Z0-9._-]/g,'_');"
                + "          var fd=new FormData();"
                + "          fd.append('path',dir+cleanName);"
                + "          fd.append('create_parent','true');"
                + "          fd.append('overwrite','true');"
                + "          fd.append('file',f,cleanName);"
                + "          var xhr=new XMLHttpRequest();"
                + "          xhr.open('POST',targetBase+'fs/upload',true);"
                + "          xhr.withCredentials=true;"
                + "          if(state.jwt)xhr.setRequestHeader('Authorization','Bearer '+state.jwt);"
                + "          xhr.upload.onprogress=function(ev){if(ev.lengthComputable){var pct=Math.round(ev.loaded*100/ev.total);btnUp.textContent='上传中 '+idx+'/'+files.length+' ('+pct+'%)';}};"
                + "          xhr.onload=function(){if(xhr.status===200){ok++;next();}else{btnUp.textContent='失败 HTTP '+xhr.status;setTimeout(function(){if(window.__museJarvisBridge&&window.__museJarvisBridge.openSystemFilesUpload){window.__museJarvisBridge.openSystemFilesUpload(state.dir);}btnUp.textContent='⬆ 上传文件';},900);}};"
                + "          xhr.onerror=function(){btnUp.textContent='转原生上传...';setTimeout(function(){if(window.__museJarvisBridge&&window.__museJarvisBridge.openSystemFilesUpload){window.__museJarvisBridge.openSystemFilesUpload(state.dir);}btnUp.textContent='⬆ 上传文件';},600);};"
                + "          xhr.send(fd);"
                + "        }"
                + "        next();"
                + "      };"
                + "      btnUp.onclick=function(){"
                + "        if(state.base){fileInput.click();}"
                + "        else if(window.__museJarvisBridge&&window.__museJarvisBridge.openSystemFilesUpload){window.__museJarvisBridge.openSystemFilesUpload(state.dir);}"
                + "        else{fileInput.click();}"
                + "      };"
                + "      btnMgr.onclick=function(){"
                + "        if(window.__museJarvisBridge&&window.__museJarvisBridge.openSystemFilesManager){window.__museJarvisBridge.openSystemFilesManager(state.dir);}"
                + "      };"
                + "      bar.appendChild(btnUp);bar.appendChild(btnMgr);bar.appendChild(btnHide);bar.appendChild(fileInput);"
                + "      document.body.appendChild(bar);"
                + "    }else{bar.style.display='flex';}"
                + "  }catch(e){}"
                + "}"
                + "setInterval(function(){scanStorage();ensureSystemFilesUploadUi();},1000);"
                + "setTimeout(function(){scanStorage();ensureSystemFilesUploadUi();},400);"
                + "window.addEventListener('DOMContentLoaded',function(){scanStorage();ensureSystemFilesUploadUi();});"
                + "})();";
    }
}
