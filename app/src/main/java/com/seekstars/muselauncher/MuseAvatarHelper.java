package com.seekstars.muselauncher;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.util.Base64;
import java.util.Locale;

/**
 * 从 muse.ai 页面自动提取 Muse 形象/头像，并同步到左侧账号头像（用户未自定义上传头像时的默认形象）。
 */
public final class MuseAvatarHelper {

    private static final int MAX_AVATAR_BYTES = 2 * 1024 * 1024;

    private MuseAvatarHelper() {
    }

    public static final class AvatarPayload {
        public final String signature;
        public final String dataUrl;
        public final String url;

        public AvatarPayload(String signature, String dataUrl, String url) {
            this.signature = signature == null ? "" : signature;
            this.dataUrl = dataUrl == null ? "" : dataUrl;
            this.url = url == null ? "" : url;
        }
    }

    /**
     * 注入 muse.ai 页面的轻量脚本：
     * 1. 按启发式权重查找页面中的 Muse 形象/头像（支持 img / video / canvas，避开用户上传附件与极小图标）；
     * 2. 优先在页面内居中裁方为 256x256 PNG dataURL（零跨域网络请求）；
     * 3. 若图片跨域导致 canvas 污染，则回传图片 URL 由原生侧带代理与 Cookie 拉取；
     * 4. 通过 window.MuseAvatar.onMuseAvatar(json) 通知原生端。
     */
    public static String buildExtractScript() {
        return "(function(){"
                + "if(!window.MuseAvatar||!window.MuseAvatar.onMuseAvatar)return;"
                + "function scoreEl(el,rect,tag){"
                + "  if(!rect||rect.width<28||rect.height<28)return -1;"
                + "  if(rect.width>520||rect.height>520)return -1;"
                + "  var ratio=rect.width/rect.height;"
                + "  if(ratio<0.55||ratio>1.8)return -1;"
                + "  var s=10;"
                + "  var meta=((el.getAttribute('alt')||'')+' '+(el.getAttribute('aria-label')||'')+' '"
                + "    +(el.className&&typeof el.className==='string'?el.className:'')+' '"
                + "    +(el.src||el.currentSrc||'')).toLowerCase();"
                + "  if(/muse|persona|character|mascot|companion|assistant|bot|avatar/.test(meta))s+=50;"
                + "  if(/avatar|persona|character|muse/.test(el.src||el.currentSrc||''))s+=30;"
                + "  var st=window.getComputedStyle(el);"
                + "  if(st&&st.borderRadius&&st.borderRadius!=='0px')s+=15;"
                + "  if(rect.width>=40&&rect.width<=260&&Math.abs(ratio-1)<0.2)s+=20;"
                + "  if(rect.top>=0&&rect.top<window.innerHeight*0.75)s+=10;"
                + "  if(/upload|attachment|thumbnail|user-avatar|profile-menu|emoji|icon|logo-text/.test(meta))s-=40;"
                + "  if(tag==='IMG'&&(el.naturalWidth<32||el.naturalHeight<32))return -1;"
                + "  if(tag==='VIDEO'&&(el.videoWidth<32||el.videoHeight<32))return -1;"
                + "  if(tag==='CANVAS'&&(el.width<32||el.height<32))return -1;"
                + "  return s;"
                + "}"
                + "var best=null,bestScore=-1,bestTag='';"
                + "['IMG','VIDEO','CANVAS'].forEach(function(tag){"
                + "  var list=document.getElementsByTagName(tag);"
                + "  for(var i=0;i<list.length;i++){"
                + "    var el=list[i];"
                + "    try{"
                + "      var r=el.getBoundingClientRect();"
                + "      var sc=scoreEl(el,r,tag);"
                + "      if(sc>bestScore){bestScore=sc;best=el;bestTag=tag;}"
                + "    }catch(e){}"
                + "  }"
                + "});"
                + "if(!best||bestScore<40)return;"
                + "var srcUrl=(bestTag==='IMG'?(best.currentSrc||best.src||''):(bestTag==='VIDEO'?(best.poster||best.currentSrc||best.src||''):''));"
                + "var sig=bestTag+':'+(srcUrl||(best.width+'x'+best.height));"
                + "if(window.__museAvatarLastSig===sig)return;"
                + "var dataUrl='';"
                + "try{"
                + "  var sw=bestTag==='IMG'?best.naturalWidth:(bestTag==='VIDEO'?best.videoWidth:best.width);"
                + "  var sh=bestTag==='IMG'?best.naturalHeight:(bestTag==='VIDEO'?best.videoHeight:best.height);"
                + "  var side=Math.min(sw,sh);"
                + "  if(side>0){"
                + "    var sx=Math.floor((sw-side)/2),sy=Math.floor((sh-side)/2);"
                + "    var c=document.createElement('canvas');c.width=256;c.height=256;"
                + "    var ctx=c.getContext('2d');"
                + "    ctx.drawImage(best,sx,sy,side,side,0,0,256,256);"
                + "    dataUrl=c.toDataURL('image/png');"
                + "  }"
                + "}catch(e){dataUrl='';}"
                + "if(!dataUrl&&(!srcUrl||!/^https?:\\/\\//i.test(srcUrl)))return;"
                + "window.__museAvatarLastSig=sig;"
                + "window.MuseAvatar.onMuseAvatar(JSON.stringify({sig:sig,dataUrl:dataUrl,url:srcUrl}));"
                + "})();";
    }

    public static AvatarPayload parsePayload(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            JSONObject o = new JSONObject(json);
            String sig = o.optString("sig", "").trim();
            String dataUrl = o.optString("dataUrl", "").trim();
            String url = o.optString("url", "").trim();
            if (dataUrl.isEmpty() && url.isEmpty()) return null;
            return new AvatarPayload(sig, dataUrl, url);
        } catch (Exception e) {
            return null;
        }
    }

    public static byte[] decodeDataUrlPng(String dataUrl) {
        if (dataUrl == null || !dataUrl.startsWith("data:image/")) return null;
        int comma = dataUrl.indexOf(',');
        if (comma < 0) return null;
        String meta = dataUrl.substring(0, comma).toLowerCase(Locale.ROOT);
        if (!meta.contains(";base64")) return null;
        String b64 = dataUrl.substring(comma + 1).trim();
        if (b64.isEmpty() || b64.length() > MAX_AVATAR_BYTES * 2) return null;
        try {
            byte[] decoded = Base64.getDecoder().decode(b64);
            return decoded.length > 0 && decoded.length <= MAX_AVATAR_BYTES ? decoded : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 兜底：当页面 img 跨域污染 canvas 时，由原生侧带代理与 Cookie 拉取头像字节。 */
    public static byte[] fetchAvatarUrl(String urlStr, String cookieHeader, String rawProxy) {
        if (urlStr == null || (!urlStr.startsWith("https://") && !urlStr.startsWith("http://"))) {
            return null;
        }
        String effectiveProxy = ProxyHelper.resolveEffectiveProxy(rawProxy);
        Proxy javaProxy = buildJavaProxy(effectiveProxy);
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = javaProxy != null
                    ? (HttpURLConnection) url.openConnection(javaProxy)
                    : (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(10000);
            conn.setInstanceFollowRedirects(true);
            if (cookieHeader != null && !cookieHeader.isEmpty()) {
                conn.setRequestProperty("Cookie", cookieHeader);
            }
            conn.setRequestProperty("Accept", "image/*");
            if (conn.getResponseCode() < 200 || conn.getResponseCode() >= 300) return null;
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (out.size() + n > MAX_AVATAR_BYTES) return null;
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        } catch (IOException e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static Proxy buildJavaProxy(String proxyUrl) {
        if (proxyUrl == null || proxyUrl.trim().isEmpty()) return null;
        try {
            String p = ProxyHelper.normalize(proxyUrl.trim());
            String lower = p.toLowerCase(Locale.ROOT);
            Proxy.Type type = (lower.startsWith("socks5://") || lower.startsWith("socks4://"))
                    ? Proxy.Type.SOCKS : Proxy.Type.HTTP;
            String rest = p.substring(p.indexOf("://") + 3);
            int at = rest.lastIndexOf('@');
            if (at >= 0) rest = rest.substring(at + 1);
            int slash = rest.indexOf('/');
            if (slash >= 0) rest = rest.substring(0, slash);
            ProxyUriParser.HostPort hp = ProxyUriParser.parseHostPort(rest);
            if (hp == null) return null;
            return new Proxy(type, new InetSocketAddress(hp.host, hp.port));
        } catch (Exception e) {
            return null;
        }
    }
}
