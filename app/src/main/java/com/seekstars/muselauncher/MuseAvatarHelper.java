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
 * 对接 muse.ai 顶部居中的 Muse 状态机视频头像（MP4/WebM + WebP 静态兜底）：
 * - 实时监听页面顶部当前可见的 <video>（支持 src 切换与多 <video> 显隐切换），
 *   当状态在 idle / working / making_something 或日夜模式间切换时立刻同步最新视频 URL；
 * - 原生端按 URL 哈希缓存 MP4，在左侧栏用 TextureView + MediaPlayer 24fps 硬解循环播放，
 *   旁聊页面隐藏顶部 Muse 时左侧图标依然保持动态联动。
 */
public final class MuseAvatarHelper {

    private static final int MAX_AVATAR_BYTES = 2 * 1024 * 1024;
    static final int MAX_VIDEO_BYTES = 8 * 1024 * 1024;
    static final int MAX_ANIM_FRAMES = 8;

    private MuseAvatarHelper() {
    }

    public static final class AvatarPayload {
        public final String signature;
        public final String videoUrl;
        public final String dataUrl;
        public final String url;
        public final List<String> frames;

        public AvatarPayload(String signature, String videoUrl, String dataUrl, String url, List<String> frames) {
            this.signature = signature == null ? "" : signature;
            this.videoUrl = videoUrl == null ? "" : videoUrl;
            this.dataUrl = dataUrl == null ? "" : dataUrl;
            this.url = url == null ? "" : url;
            this.frames = frames != null ? frames : new ArrayList<>();
        }
    }

    /**
     * 注入 muse.ai 页面：
     * 1. 精准匹配顶部居中、当前可见的 Muse <video>（排除聊天消息图片与隐藏的预加载视频）；
     * 2. 同时提取同容器内的静态兜底 <img>（WebP）URL 或首帧 dataUrl；
     * 3. 安装轻量级状态监听器（每 1.2s 检查一次当前可见 <video> 的 src，页面隐藏时零消耗），
     *    一旦 Muse 切换状态视频（idle -> working -> making_something）或换装/换主题，立即回传最新 videoUrl。
     */
    public static String buildExtractScript() {
        return "(function(){"
                + "if(!window.MuseAvatar||!window.MuseAvatar.onMuseAvatar)return;"
                + "function isVisible(el,r){"
                + "  if(!r||r.width<28||r.height<28)return false;"
                + "  var st=window.getComputedStyle(el);"
                + "  if(!st||st.display==='none'||st.visibility==='hidden'||parseFloat(st.opacity||'1')<0.1)return false;"
                + "  return true;"
                + "}"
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
                + "  var vw=window.innerWidth||360;"
                + "  if(!isVisible(el,r))return -1;"
                + "  if(r.width>160||r.height>160)return -1;"
                + "  if(r.top<-10||r.top>185)return -1;"
                + "  var cx=(r.left+r.right)/2;"
                + "  if(Math.abs(cx-vw/2)>vw*0.30)return -1;"
                + "  var ratio=r.width/r.height;"
                + "  if(ratio<0.70||ratio>1.42)return -1;"
                + "  var s=30;"
                + "  if(hasMuseLabelNear(el))s+=80;"
                + "  if(Math.abs(cx-vw/2)<vw*0.14)s+=35;"
                + "  if(r.top>=0&&r.top<=120)s+=25;"
                + "  if(tag==='VIDEO'){"
                + "    var vsrc=el.currentSrc||el.src||(el.querySelector('source')&&el.querySelector('source').src)||'';"
                + "    if(!vsrc)return -1;"
                + "    s+=50;"
                + "    if(!el.paused)s+=20;"
                + "  }"
                + "  if(tag==='IMG'&&(el.naturalWidth<28||el.naturalHeight<28))return -1;"
                + "  var st=window.getComputedStyle(el);"
                + "  if(st&&st.borderRadius&&st.borderRadius!=='0px')s+=15;"
                + "  var meta=((el.getAttribute('alt')||'')+' '+(el.getAttribute('aria-label')||'')+' '+(el.src||el.currentSrc||'')).toLowerCase();"
                + "  if(/muse|persona|character|avatar|mascot/.test(meta))s+=20;"
                + "  if(/icon|menu|gift|badge|close/.test(meta))s-=60;"
                + "  return s;"
                + "}"
                + "function findSiblingStaticImg(el){"
                + "  var p=el.parentElement;"
                + "  for(var d=0;d<3&&p;d++){"
                + "    var imgs=p.getElementsByTagName('IMG');"
                + "    for(var i=0;i<imgs.length;i++){"
                + "      var im=imgs[i];"
                + "      var s=im.currentSrc||im.src||'';"
                + "      if(s&&/^https?:\\/\\//i.test(s)&&im.naturalWidth>=28)return s;"
                + "    }"
                + "    p=p.parentElement;"
                + "  }"
                + "  return '';"
                + "}"
                + "function grabPosterDataUrl(el,tag){"
                + "  try{"
                + "    var sw=tag==='IMG'?el.naturalWidth:el.videoWidth;"
                + "    var sh=tag==='IMG'?el.naturalHeight:el.videoHeight;"
                + "    var side=Math.min(sw,sh);"
                + "    if(side<=0)return '';"
                + "    var sx=Math.floor((sw-side)/2),sy=Math.floor((sh-side)/2);"
                + "    var c=document.createElement('canvas');c.width=128;c.height=128;"
                + "    c.getContext('2d').drawImage(el,sx,sy,side,side,0,0,128,128);"
                + "    return c.toDataURL('image/png');"
                + "  }catch(e){return '';}"
                + "}"
                + "function scanOnce(){"
                + "  if(document.hidden)return;"
                + "  var best=null,bestScore=-1,bestTag='';"
                + "  ['VIDEO','IMG'].forEach(function(tag){"
                + "    var list=document.getElementsByTagName(tag);"
                + "    for(var i=0;i<list.length;i++){"
                + "      var el=list[i];"
                + "      try{"
                + "        var r=el.getBoundingClientRect();"
                + "        var sc=scoreTopMuse(el,r,tag);"
                + "        if(sc>bestScore){bestScore=sc;best=el;bestTag=tag;}"
                + "      }catch(e){}"
                + "    }"
                + "  });"
                + "  if(!best||bestScore<65)return;"
                + "  var videoUrl='';"
                + "  var staticUrl='';"
                + "  if(bestTag==='VIDEO'){"
                + "    videoUrl=best.currentSrc||best.src||(best.querySelector('source')&&best.querySelector('source').src)||'';"
                + "    staticUrl=best.poster||findSiblingStaticImg(best);"
                + "  }else{"
                + "    staticUrl=best.currentSrc||best.src||'';"
                + "  }"
                + "  if(!/^https?:\\/\\//i.test(videoUrl))videoUrl='';"
                + "  if(!/^https?:\\/\\//i.test(staticUrl))staticUrl='';"
                + "  var sig=bestTag+'|'+videoUrl+'|'+staticUrl;"
                + "  if(sig===window.__museAvatarLastSig)return;"
                + "  var dataUrl=staticUrl?'':grabPosterDataUrl(best,bestTag);"
                + "  if(!videoUrl&&!staticUrl&&!dataUrl)return;"
                + "  window.__museAvatarLastSig=sig;"
                + "  window.MuseAvatar.onMuseAvatar(JSON.stringify({sig:sig,videoUrl:videoUrl,url:staticUrl,dataUrl:dataUrl}));"
                + "}"
                + "scanOnce();"
                + "if(!window.__museAvatarWatcherTimer){"
                + "  window.__museAvatarWatcherTimer=setInterval(scanOnce,1200);"
                + "}"
                + "})();";
    }

    public static AvatarPayload parsePayload(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            JSONObject o = new JSONObject(json);
            String sig = o.optString("sig", "").trim();
            String videoUrl = o.optString("videoUrl", "").trim();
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
            if (videoUrl.isEmpty() && frames.isEmpty() && url.isEmpty()) return null;
            return new AvatarPayload(sig, videoUrl, dataUrl, url, frames);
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

    /** 拉取静态兜底图（WebP/PNG）。 */
    public static byte[] fetchAvatarUrl(String urlStr, String cookieHeader, String rawProxy) {
        return fetchBytes(urlStr, cookieHeader, rawProxy, "image/*", MAX_AVATAR_BYTES);
    }

    /** 拉取 Muse 动态视频（480x480 H.264 MP4 / VP9 WebM，上限 8MB）。 */
    public static byte[] fetchVideoUrl(String urlStr, String cookieHeader, String rawProxy) {
        return fetchBytes(urlStr, cookieHeader, rawProxy, "video/*,*/*", MAX_VIDEO_BYTES);
    }

    private static byte[] fetchBytes(String urlStr, String cookieHeader, String rawProxy,
                                     String accept, int maxBytes) {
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
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setInstanceFollowRedirects(true);
            if (cookieHeader != null && !cookieHeader.isEmpty()) {
                conn.setRequestProperty("Cookie", cookieHeader);
            }
            conn.setRequestProperty("Accept", accept);
            if (conn.getResponseCode() < 200 || conn.getResponseCode() >= 300) return null;
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream(32768);
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (out.size() + n > maxBytes) return null;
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
