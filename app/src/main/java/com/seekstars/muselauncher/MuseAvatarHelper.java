package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * 从 muse.ai 页面顶部居中的 Muse 形象气泡精准抓取静态/动态多帧头像，
 * 同步到左侧栏图标联动播放（旁聊页面不显示顶部 Muse 形象时左侧依然动态展示）。
 */
public final class MuseAvatarHelper {

    private static final int MAX_AVATAR_BYTES = 2 * 1024 * 1024;
    static final int MAX_ANIM_FRAMES = 8;

    private MuseAvatarHelper() {
    }

    public static final class AvatarPayload {
        public final String signature;
        public final String dataUrl;
        public final String url;
        public final List<String> frames;

        public AvatarPayload(String signature, String dataUrl, String url, List<String> frames) {
            this.signature = signature == null ? "" : signature;
            this.dataUrl = dataUrl == null ? "" : dataUrl;
            this.url = url == null ? "" : url;
            this.frames = frames != null ? frames : new ArrayList<>();
        }
    }

    /**
     * 精准定位 muse.ai 页面顶部居中的 Muse 形象（排除聊天区消息图片）：
     * - 位置要求：顶部区域（top <= 180px）且水平居中（中心偏移 <= 屏幕宽 28%）；
     * - 尺寸要求：头像大小（32..145px，接近正方形 0.72..1.38），优先圆形或附近含 "Muse" 标签；
     * - 动态联动：对 <video> / <canvas> / 动态 <img> 连续采样 6 帧（间隔 240ms，128x128）并去重，
     *   若检测到动画帧则回传 frames 数组驱动左侧栏 AnimationDrawable 联动播放。
     */
    public static String buildExtractScript() {
        return "(function(){"
                + "if(!window.MuseAvatar||!window.MuseAvatar.onMuseAvatar)return;"
                + "if(window.__museAvatarCapturing)return;"
                + "var vw=window.innerWidth||360;"
                + "function hasMuseLabelNear(el){"
                + "  var p=el;"
                + "  for(var d=0;d<4&&p;d++){"
                + "    var t=(p.innerText||'').trim();"
                + "    if(t.length>0&&t.length<=24&&/muse/i.test(t))return true;"
                + "    p=p.parentElement;"
                + "  }"
                + "  return false;"
                + "}"
                + "function scoreTopMuse(el,r,tag){"
                + "  if(!r||r.width<30||r.height<30)return -1;"
                + "  if(r.width>155||r.height>155)return -1;"
                + "  if(r.top<-10||r.top>185)return -1;"
                + "  var cx=(r.left+r.right)/2;"
                + "  if(Math.abs(cx-vw/2)>vw*0.30)return -1;"
                + "  var ratio=r.width/r.height;"
                + "  if(ratio<0.70||ratio>1.42)return -1;"
                + "  if(tag==='IMG'&&(el.naturalWidth<28||el.naturalHeight<28))return -1;"
                + "  if(tag==='VIDEO'&&(el.videoWidth<28||el.videoHeight<28))return -1;"
                + "  if(tag==='CANVAS'&&(el.width<28||el.height<28))return -1;"
                + "  var s=30;"
                + "  if(hasMuseLabelNear(el))s+=80;"
                + "  if(Math.abs(cx-vw/2)<vw*0.14)s+=35;"
                + "  if(r.top>=0&&r.top<=120)s+=25;"
                + "  var st=window.getComputedStyle(el);"
                + "  if(st&&st.borderRadius&&st.borderRadius!=='0px')s+=20;"
                + "  if(tag==='VIDEO'||tag==='CANVAS')s+=25;"
                + "  var meta=((el.getAttribute('alt')||'')+' '+(el.getAttribute('aria-label')||'')+' '+(el.src||el.currentSrc||'')).toLowerCase();"
                + "  if(/muse|persona|character|avatar|mascot/.test(meta))s+=25;"
                + "  if(/icon|menu|gift|badge|close/.test(meta))s-=50;"
                + "  return s;"
                + "}"
                + "var best=null,bestScore=-1,bestTag='';"
                + "['VIDEO','CANVAS','IMG'].forEach(function(tag){"
                + "  var list=document.getElementsByTagName(tag);"
                + "  for(var i=0;i<list.length;i++){"
                + "    var el=list[i];"
                + "    try{"
                + "      var r=el.getBoundingClientRect();"
                + "      var sc=scoreTopMuse(el,r,tag);"
                + "      if(sc>bestScore){bestScore=sc;best=el;bestTag=tag;}"
                + "    }catch(e){}"
                + "  }"
                + "});"
                + "if(!best||bestScore<65)return;"
                + "var srcUrl=(bestTag==='IMG'?(best.currentSrc||best.src||''):(bestTag==='VIDEO'?(best.poster||best.currentSrc||best.src||''):''));"
                + "var sig=bestTag+':'+(srcUrl||(best.width+'x'+best.height));"
                + "if(window.__museAvatarLastSig===sig&&Date.now()-(window.__museAvatarLastTs||0)<15000)return;"
                + "function grabFrame(el,tag){"
                + "  try{"
                + "    var sw=tag==='IMG'?el.naturalWidth:(tag==='VIDEO'?el.videoWidth:el.width);"
                + "    var sh=tag==='IMG'?el.naturalHeight:(tag==='VIDEO'?el.videoHeight:el.height);"
                + "    var side=Math.min(sw,sh);"
                + "    if(side<=0)return '';"
                + "    var sx=Math.floor((sw-side)/2),sy=Math.floor((sh-side)/2);"
                + "    var c=document.createElement('canvas');c.width=128;c.height=128;"
                + "    var ctx=c.getContext('2d');"
                + "    ctx.drawImage(el,sx,sy,side,side,0,0,128,128);"
                + "    return c.toDataURL('image/png');"
                + "  }catch(e){return '';}"
                + "}"
                + "var first=grabFrame(best,bestTag);"
                + "if(!first){"
                + "  if(srcUrl&&/^https?:\\/\\//i.test(srcUrl)){"
                + "    window.__museAvatarLastSig=sig;window.__museAvatarLastTs=Date.now();"
                + "    window.MuseAvatar.onMuseAvatar(JSON.stringify({sig:sig,dataUrl:'',url:srcUrl,frames:[]}));"
                + "  }"
                + "  return;"
                + "}"
                + "if(bestTag==='IMG'){"
                + "  window.__museAvatarLastSig=sig;window.__museAvatarLastTs=Date.now();"
                + "  window.MuseAvatar.onMuseAvatar(JSON.stringify({sig:sig,dataUrl:first,url:srcUrl,frames:[first]}));"
                + "  return;"
                + "}"
                + "window.__museAvatarCapturing=true;"
                + "var frames=[first];"
                + "var count=1,maxFrames=6;"
                + "var timer=setInterval(function(){"
                + "  var f=grabFrame(best,bestTag);"
                + "  if(f&&f!==frames[frames.length-1])frames.push(f);"
                + "  count++;"
                + "  if(count>=maxFrames){"
                + "    clearInterval(timer);"
                + "    window.__museAvatarCapturing=false;"
                + "    window.__museAvatarLastSig=sig;window.__museAvatarLastTs=Date.now();"
                + "    window.MuseAvatar.onMuseAvatar(JSON.stringify({sig:sig,dataUrl:frames[0],url:srcUrl,frames:frames}));"
                + "  }"
                + "},240);"
                + "})();";
    }

    public static AvatarPayload parsePayload(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            JSONObject o = new JSONObject(json);
            String sig = o.optString("sig", "").trim();
            String dataUrl = o.optString("dataUrl", "").trim();
            String url = o.optString("url", "").trim();
            List<String> frames = new ArrayList<>();
            JSONArray arr = o.optJSONArray("frames");
            if (arr != null) {
                int limit = Math.min(arr.length(), MAX_ANIM_FRAMES);
                for (int i = 0; i < limit; i++) {
                    String f = arr.optString(i, "").trim();
                    if (!f.isEmpty()) frames.add(f);
                }
            }
            if (frames.isEmpty() && !dataUrl.isEmpty()) {
                frames.add(dataUrl);
            }
            if (frames.isEmpty() && url.isEmpty()) return null;
            return new AvatarPayload(sig, dataUrl, url, frames);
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
