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
 * 对接 muse.ai 的 Muse 状态机视频头像（MP4/WebM + WebP 静态兜底）：
 * - 通过 onPageStarted 早期注入 buildEarlyBlobHookScript() 拦截 URL.createObjectURL(blob)，
 *   直接从内存拿到页面生成的原始视频 Blob（完全绕开页面严格 CSP connect-src 对 fetch(blob:) 的限制）；
 * - 精准匹配 Hatch 头像 DOM（data-hatch-media-owner="avatar-layer" / data-hatch-avatar-slot="current"
 *   / data-hatch-status-sidebar-avatar="true"）；
 * - 使用 64KB 分片通过 @JavascriptInterface 回传原生层，彻底避免 Android Binder/IPC 大字符串静默丢包；
 * - MutationObserver 实时监听状态切换（idle / working / making_something），同步播放相位与 500ms 过渡时长。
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
        public final String videoDataUrl;
        public final String videoTxId;
        public final String videoMime;
        public final int currentTimeMs;
        public final int transitionMs;
        public final String dataUrl;
        public final String url;
        public final List<String> frames;

        public AvatarPayload(String signature, String videoUrl, String videoDataUrl, String videoTxId,
                             String videoMime, int currentTimeMs, int transitionMs,
                             String dataUrl, String url, List<String> frames) {
            this.signature = signature == null ? "" : signature;
            this.videoUrl = videoUrl == null ? "" : videoUrl;
            this.videoDataUrl = videoDataUrl == null ? "" : videoDataUrl;
            this.videoTxId = videoTxId == null ? "" : videoTxId;
            this.videoMime = videoMime == null ? "" : videoMime;
            this.currentTimeMs = Math.max(0, currentTimeMs);
            this.transitionMs = transitionMs > 0 ? Math.min(transitionMs, 1500) : 500;
            this.dataUrl = dataUrl == null ? "" : dataUrl;
            this.url = url == null ? "" : url;
            this.frames = frames != null ? frames : new ArrayList<>();
        }
    }

    /**
     * 在 muse.ai 页面内触发弹出状态面板（可选直接切到 Approvals 审批标签）：
     * 1. 若页面中已直接可见 Approvals 按钮且需要审批页，立刻点击；
     * 2. 若页面中存在 Muse 头像/状态按钮，点击打开状态面板（需要时自动切到 Approvals）；
     * 3. 若当前处于旁聊页且页面卸载了顶部 Muse 头像，自动点导航回主聊并立即弹出状态面板。
     */
    public static String buildOpenStatusPanelScript(boolean openApprovalsTab) {
        return "(function(){"
                + "var wantApprovals=" + (openApprovalsTab ? "true" : "false") + ";"
                + "function isShown(el){"
                + "  if(!el)return false;"
                + "  var r=el.getBoundingClientRect();"
                + "  if(!r||r.width<6||r.height<6)return false;"
                + "  var st=window.getComputedStyle(el);"
                + "  return st&&st.display!=='none'&&st.visibility!=='hidden'&&parseFloat(st.opacity||'1')>0.05;"
                + "}"
                + "function findApprovalsBtn(){"
                + "  var b=document.querySelector('button[aria-label=\"Approvals\"], button[aria-label=\"审批\"]');"
                + "  if(isShown(b))return b;"
                + "  var btns=document.querySelectorAll('button,[role=\"tab\"],[role=\"button\"]');"
                + "  for(var i=0;i<btns.length;i++){"
                + "    var el=btns[i];"
                + "    var al=(el.getAttribute('aria-label')||'').trim();"
                + "    var tx=(el.innerText||'').trim();"
                + "    if((/^approvals$/i.test(al)||/^approvals$/i.test(tx)||al==='审批'||tx==='审批')&&isShown(el))return el;"
                + "  }"
                + "  return null;"
                + "}"
                + "function findStatusTrigger(){"
                + "  var sels=['[data-hatch-avatar-interaction=\"true\"][role=\"button\"]','[aria-label=\"Muse\"][role=\"button\"]','[data-hatch-avatar-interaction=\"true\"]','button[aria-label*=\"Status\" i]','[data-testid*=\"status-panel-open\"]'];"
                + "  for(var i=0;i<sels.length;i++){"
                + "    var el=document.querySelector(sels[i]);"
                + "    if(el)return el;"
                + "  }"
                + "  return null;"
                + "}"
                + "function waitAndClickApprovals(){"
                + "  if(!wantApprovals)return;"
                + "  var tries=0;"
                + "  var timer=setInterval(function(){"
                + "    tries++;"
                + "    var btn=findApprovalsBtn();"
                + "    if(btn){clearInterval(timer);btn.click();return;}"
                + "    if(tries>=18){clearInterval(timer);}"
                + "  },80);"
                + "}"
                + "if(wantApprovals){"
                + "  var direct=findApprovalsBtn();"
                + "  if(direct){direct.click();return 'clicked_direct';}"
                + "}"
                + "var trigger=findStatusTrigger();"
                + "if(trigger){"
                + "  trigger.click();"
                + "  waitAndClickApprovals();"
                + "  return 'clicked_trigger';"
                + "}"
                + "var navChat=document.querySelector('a[data-testid=\"hatch-nav-chat\"], a[href=\"/\"]');"
                + "if(navChat){"
                + "  navChat.click();"
                + "  var navTries=0;"
                + "  var navTimer=setInterval(function(){"
                + "    navTries++;"
                + "    var t=findStatusTrigger();"
                + "    if(t){clearInterval(navTimer);t.click();waitAndClickApprovals();return;}"
                + "    if(navTries>=25){clearInterval(navTimer);}"
                + "  },100);"
                + "  return 'navigated_to_chat';"
                + "}"
                + "return 'not_found';"
                + "})();";
    }

    public static String buildOpenApprovalsScript() {
        return buildOpenStatusPanelScript(true);
    }

    /**
     * 在 onPageStarted 早期注入：拦截 URL.createObjectURL(blob)，把页面生成的视频 Blob 缓存在
     * window.__museBlobMap 中。即使页面有严格 CSP 禁止 fetch('blob:...') 或随后 revokeObjectURL，
     * 依然能直接通过 FileReader 读取原始 MP4/WebM 二进制。
     */
    public static String buildEarlyBlobHookScript() {
        return "(function(){"
                + "if(window.__museBlobHookInstalled)return;"
                + "window.__museBlobHookInstalled=true;"
                + "window.__museBlobMap=new Map();"
                + "if(typeof URL==='undefined'||typeof URL.createObjectURL!=='function')return;"
                + "var origCreate=URL.createObjectURL.bind(URL);"
                + "URL.createObjectURL=function(obj){"
                + "  var u=origCreate(obj);"
                + "  try{"
                + "    if(obj&&typeof obj.size==='number'&&obj.size>=256&&obj.size<=8*1024*1024){"
                + "      var t=(obj.type||'').toLowerCase();"
                + "      if(!t||t.indexOf('video')>=0||t.indexOf('mp4')>=0||t.indexOf('webm')>=0||t==='application/octet-stream'){"
                + "        window.__museBlobMap.set(u,obj);"
                + "        if(window.__museBlobMap.size>24){"
                + "          var fk=window.__museBlobMap.keys().next().value;"
                + "          window.__museBlobMap.delete(fk);"
                + "        }"
                + "      }"
                + "    }"
                + "  }catch(e){}"
                + "  return u;"
                + "};"
                + "})();";
    }

    /**
     * 注入 muse.ai 页面：
     * 1. 确保 URL.createObjectURL 钩子已安装；
     * 2. 精准匹配 Hatch 头像当前活跃 <video>（含顶部头像与状态侧边栏头像）；
     * 3. 优先从 window.__museBlobMap 直接读取 Blob（0 CSP 拦截），回退 fetch/XHR，
     *    再以 64KB 分片调用 onMuseVideoChunk + onMuseAvatar 回传原生，彻底杜绝大视频 IPC 丢包。
     */
    public static String buildExtractScript() {
        return buildEarlyBlobHookScript()
                + "(function(){"
                + "var __nb=(window.__museNative&&typeof window.__museNative.postMessage==='function')?window.__museNative:null;"
                + "var __leg=(window.MuseAvatar&&typeof window.MuseAvatar.onMuseAvatar==='function')?window.MuseAvatar:null;"
                + "if(!__nb&&!__leg)return;"
                + "function sendAvatarJson(raw){if(__nb){__nb.postMessage(JSON.stringify({ch:'avatar',fn:'avatar',payload:raw}));}else if(__leg){window.MuseAvatar.onMuseAvatar(raw);}}"
                + "function sendVideoChunk(txId,idx,tot,dat){if(__nb){__nb.postMessage(JSON.stringify({ch:'avatar',fn:'chunk',txId:txId,i:idx,t:tot,d:dat}));return true;}if(__leg&&window.MuseAvatar.onMuseVideoChunk){window.MuseAvatar.onMuseVideoChunk(txId,idx,tot,dat);return true;}return false;}"
                + "function sendPageVis(vis){if(__nb){__nb.postMessage(JSON.stringify({ch:'avatar',fn:'vis',v:!!vis}));}else if(__leg&&window.MuseAvatar.onPageAvatarVisibility){window.MuseAvatar.onPageAvatarVisibility(!!vis);}}"
                + "var HATCH_ROOT_SEL='[data-hatch-avatar-interaction=\"true\"], [data-hatch-status-sidebar-avatar=\"true\"], .hatch-muse-charm-view, .hatch-muse-charm-media, [aria-label=\"Muse\"], [aria-label=\"Muse avatar\"]';"
                + "function isVisible(el,r){"
                + "  if(!r||r.width<24||r.height<24)return false;"
                + "  var st=window.getComputedStyle(el);"
                + "  if(!st||st.display==='none'||st.visibility==='hidden'||parseFloat(st.opacity||'1')<0.05)return false;"
                + "  return true;"
                + "}"
                + "function isInsideChatMessage(el){"
                + "  if(!el||!el.closest)return false;"
                + "  if(el.closest(HATCH_ROOT_SEL))return false;"
                + "  return !!el.closest('[data-testid*=\"message\" i], [data-message-id], [data-testid*=\"attachment\" i], [data-testid*=\"media-card\" i], [data-testid*=\"chat-image\" i], article, [role=\"article\"], [role=\"listitem\"], figure, [class*=\"message-bubble\" i], [class*=\"chat-message\" i], [class*=\"prose\" i]');"
                + "}"
                + "function isCircularEl(el,r){"
                + "  var minSide=Math.min(r.width||0,r.height||0);"
                + "  if(minSide<=0)return false;"
                + "  var p=el;"
                + "  for(var d=0;d<3&&p;d++){"
                + "    var st=window.getComputedStyle(p);"
                + "    if(st){"
                + "      var br=(st.borderTopLeftRadius||st.borderRadius||'').trim();"
                + "      if(br.indexOf('%')>=0&&parseFloat(br)>=40)return true;"
                + "      var px=parseFloat(br);"
                + "      if(!isNaN(px)&&px>=minSide*0.42)return true;"
                + "    }"
                + "    p=p.parentElement;"
                + "  }"
                + "  return false;"
                + "}"
                + "function videoSrcOf(el){"
                + "  return el.currentSrc||el.src||(el.querySelector('source')&&el.querySelector('source').src)||'';"
                + "}"
                + "function findHatchAvatarVideo(){"
                + "  var list=document.querySelectorAll('video[data-hatch-media-owner=\"avatar-layer\"], [data-hatch-avatar-interaction=\"true\"] video, [data-hatch-status-sidebar-avatar=\"true\"] video, .hatch-muse-charm-media video, [aria-label=\"Muse\"] video, [aria-label=\"Muse avatar\"] video');"
                + "  var best=null,bestScore=-1;"
                + "  for(var i=0;i<list.length;i++){"
                + "    var el=list[i];"
                + "    try{"
                + "      var vsrc=videoSrcOf(el);"
                + "      if(!vsrc)continue;"
                + "      var r=el.getBoundingClientRect();"
                + "      if(!isVisible(el,r))continue;"
                + "      var st=window.getComputedStyle(el);"
                + "      var op=parseFloat(st.opacity||'1');"
                + "      var sc=50;"
                + "      if(el.getAttribute('data-hatch-avatar-slot')==='current')sc+=120;"
                + "      if(el.getAttribute('data-hatch-avatar-layer')==='ready')sc+=50;"
                + "      if(op>=0.5)sc+=40; else sc-=30;"
                + "      if(!el.paused&&el.readyState>=2)sc+=25;"
                + "      if(sc>bestScore){bestScore=sc;best=el;}"
                + "    }catch(e){}"
                + "  }"
                + "  return best;"
                + "}"
                + "function findHatchAvatarImg(){"
                + "  var list=document.querySelectorAll('img[data-hatch-media-owner=\"avatar-layer\"], [data-hatch-avatar-interaction=\"true\"] img, [data-hatch-status-sidebar-avatar=\"true\"] img, .hatch-muse-charm-media img, .hatch-muse-charm-view img, [aria-label=\"Muse\"] img, [aria-label=\"Muse avatar\"] img');"
                + "  var best=null,bestScore=-1;"
                + "  for(var i=0;i<list.length;i++){"
                + "    var el=list[i];"
                + "    try{"
                + "      var isrc=el.currentSrc||el.src||'';"
                + "      if(!isrc||el.naturalWidth<28||el.naturalHeight<28)continue;"
                + "      var r=el.getBoundingClientRect();"
                + "      if(!isVisible(el,r)||r.width>180||r.height>180)continue;"
                + "      var sc=60;"
                + "      if(el.getAttribute('data-hatch-avatar-slot')==='current')sc+=80;"
                + "      if(el.getAttribute('data-hatch-avatar-layer')==='ready')sc+=40;"
                + "      if(sc>bestScore){bestScore=sc;best=el;}"
                + "    }catch(e){}"
                + "  }"
                + "  return best;"
                + "}"
                + "function hasMuseLabelNear(el){"
                + "  var p=el;"
                + "  for(var d=0;d<3&&p;d++){"
                + "    var al=(p.getAttribute&&p.getAttribute('aria-label')||'').trim();"
                + "    if(/^muse(\\s+avatar)?$/i.test(al))return true;"
                + "    var t=(p.innerText||'').trim();"
                + "    if(t.length>0&&t.length<=16&&/^muse$/i.test(t))return true;"
                + "    p=p.parentElement;"
                + "  }"
                + "  return false;"
                + "}"
                + "function scoreTopMuse(el,r,tag){"
                + "  var vw=window.innerWidth||360;"
                + "  if(!isVisible(el,r))return -1;"
                + "  if(isInsideChatMessage(el))return -1;"
                + "  if(r.width>120||r.height>120)return -1;"
                + "  if(r.top<-10||r.top>160)return -1;"
                + "  var cx=(r.left+r.right)/2;"
                + "  if(Math.abs(cx-vw/2)>vw*0.25)return -1;"
                + "  var ratio=r.width/r.height;"
                + "  if(ratio<0.80||ratio>1.25)return -1;"
                + "  if(!isCircularEl(el,r))return -1;"
                + "  var nearMuse=hasMuseLabelNear(el);"
                + "  var meta=((el.getAttribute('alt')||'')+' '+(el.getAttribute('aria-label')||'')+' '+(el.src||el.currentSrc||'')).toLowerCase();"
                + "  var hasMuseMeta=/muse|hatch.*avatar|charm/.test(meta);"
                + "  if(!nearMuse&&!hasMuseMeta)return -1;"
                + "  if(/icon|menu|gift|badge|close/.test(meta))return -1;"
                + "  var s=30;"
                + "  if(nearMuse)s+=80;"
                + "  if(hasMuseMeta)s+=35;"
                + "  if(Math.abs(cx-vw/2)<vw*0.14)s+=30;"
                + "  if(r.top>=0&&r.top<=120)s+=20;"
                + "  if(tag==='VIDEO'){"
                + "    if(!videoSrcOf(el))return -1;"
                + "    s+=50;"
                + "    if(!el.paused)s+=20;"
                + "  }"
                + "  if(tag==='IMG'&&(el.naturalWidth<28||el.naturalHeight<28))return -1;"
                + "  return s;"
                + "}"
                + "function findSiblingStaticImg(el){"
                + "  var root=(el&&el.closest)?el.closest(HATCH_ROOT_SEL):null;"
                + "  if(root){"
                + "    var imgs=root.getElementsByTagName('IMG');"
                + "    for(var i=0;i<imgs.length;i++){"
                + "      var im=imgs[i];"
                + "      var s=im.currentSrc||im.src||'';"
                + "      if(s&&/^https?:\\/\\//i.test(s)&&im.naturalWidth>=28)return s;"
                + "    }"
                + "    return '';"
                + "  }"
                + "  var p=el?el.parentElement:null;"
                + "  if(!p)return '';"
                + "  var er=el.getBoundingClientRect();"
                + "  var kids=p.children||[];"
                + "  for(var j=0;j<kids.length;j++){"
                + "    var k=kids[j];"
                + "    if(k.tagName!=='IMG'||isInsideChatMessage(k))continue;"
                + "    var ks=k.currentSrc||k.src||'';"
                + "    if(!ks||!/^https?:\\/\\//i.test(ks)||k.naturalWidth<28)continue;"
                + "    var kr=k.getBoundingClientRect();"
                + "    if(kr.width<=140&&kr.height<=140&&Math.abs(kr.left-er.left)<40&&Math.abs(kr.top-er.top)<40)return ks;"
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
                + "function emitPayload(sig,videoUrl,videoTxId,videoMime,curMs,transMs,staticUrl,dataUrl){"
                + "  window.__museAvatarLastSig=sig;"
                + "  window.__museAvatarPendingSig='';"
                + "  sendAvatarJson(JSON.stringify({"
                + "    sig:sig,videoUrl:videoUrl,videoTxId:videoTxId,videoMime:videoMime,"
                + "    currentTimeMs:curMs,transitionMs:transMs,url:staticUrl,dataUrl:dataUrl"
                + "  }));"
                + "}"
                + "function sendBlobToNative(blob,best,sig,transMs,staticUrl,dataUrl){"
                + "  if(!blob||blob.size<256||blob.size>8*1024*1024){"
                + "    window.__museAvatarPendingSig='';"
                + "    var fbPoster=dataUrl||grabPosterDataUrl(best,'VIDEO');"
                + "    if(staticUrl||fbPoster)emitPayload('STATIC_FALLBACK|'+sig,'','','',0,transMs,staticUrl,fbPoster);"
                + "    return;"
                + "  }"
                + "  var fr=new FileReader();"
                + "  fr.onloadend=function(){"
                + "    try{"
                + "      var res=typeof fr.result==='string'?fr.result:'';"
                + "      var comma=res.indexOf(',');"
                + "      var b64=comma>=0?res.slice(comma+1):'';"
                + "      var liveCurMs=Math.round((best.currentTime||0)*1000);"
                + "      var livePoster=dataUrl||(staticUrl?'':grabPosterDataUrl(best,'VIDEO'));"
                + "      if(b64&&(__nb||(__leg&&window.MuseAvatar.onMuseVideoChunk))){"
                + "        var chunkSize=65536;"
                + "        var total=Math.ceil(b64.length/chunkSize);"
                + "        var txId='v_'+Date.now()+'_'+Math.floor(Math.random()*100000);"
                + "        for(var i=0;i<total;i++){"
                + "          sendVideoChunk(txId,i,total,b64.slice(i*chunkSize,(i+1)*chunkSize));"
                + "        }"
                + "        emitPayload(sig,'',txId,blob.type||'video/mp4',liveCurMs,transMs,staticUrl,livePoster);"
                + "      }else if(res){"
                + "        window.__museAvatarLastSig=sig;"
                + "        window.__museAvatarPendingSig='';"
                + "        sendAvatarJson(JSON.stringify({sig:sig,videoDataUrl:res,videoMime:blob.type||'video/mp4',currentTimeMs:liveCurMs,transitionMs:transMs,url:staticUrl,dataUrl:livePoster}));"
                + "      }else{"
                + "        window.__museAvatarPendingSig='';"
                + "      }"
                + "    }catch(e){window.__museAvatarPendingSig='';}"
                + "  };"
                + "  fr.onerror=function(){window.__museAvatarPendingSig='';};"
                + "  fr.readAsDataURL(blob);"
                + "}"
                + "function readBlobFallback(blobUrl){"
                + "  return fetch(blobUrl).then(function(r){return r.blob();}).catch(function(){"
                + "    return new Promise(function(resolve,reject){"
                + "      try{"
                + "        var xhr=new XMLHttpRequest();"
                + "        xhr.open('GET',blobUrl,true);"
                + "        xhr.responseType='blob';"
                + "        xhr.onload=function(){if(xhr.response)resolve(xhr.response);else reject(new Error('empty'));};"
                + "        xhr.onerror=function(){reject(new Error('xhr'));};"
                + "        xhr.send();"
                + "      }catch(e){reject(e);}"
                + "    });"
                + "  });"
                + "}"
                + "function reportPageAvatarVisible(vis){"
                + "  if(window.__musePageAvatarVis!==vis){"
                + "    window.__musePageAvatarVis=vis;"
                + "    sendPageVis(!!vis);"
                + "  }"
                + "}"
                + "function scanOnce(){"
                + "  if(document.hidden)return;"
                + "  var best=findHatchAvatarVideo();"
                + "  var bestTag=best?'VIDEO':'';"
                + "  if(!best){"
                + "    best=findHatchAvatarImg();"
                + "    if(best)bestTag='IMG';"
                + "  }"
                + "  if(!best){"
                + "    var bestScore=-1;"
                + "    ['VIDEO','IMG'].forEach(function(tag){"
                + "      var list=document.getElementsByTagName(tag);"
                + "      for(var i=0;i<list.length;i++){"
                + "        var el=list[i];"
                + "        try{"
                + "          var r=el.getBoundingClientRect();"
                + "          var sc=scoreTopMuse(el,r,tag);"
                + "          if(sc>bestScore){bestScore=sc;best=el;bestTag=tag;}"
                + "        }catch(e){}"
                + "      }"
                + "    });"
                + "    if(!best||bestScore<85){"
                + "      reportPageAvatarVisible(false);"
                + "      return;"
                + "    }"
                + "  }"
                + "  reportPageAvatarVisible(true);"
                + "  var rawVideoSrc='';"
                + "  var staticUrl='';"
                + "  var curMs=0;"
                + "  var transMs=500;"
                + "  if(bestTag==='VIDEO'){"
                + "    rawVideoSrc=videoSrcOf(best);"
                + "    staticUrl=best.poster||findSiblingStaticImg(best);"
                + "    curMs=Math.round((best.currentTime||0)*1000);"
                + "    transMs=parseInt(best.getAttribute('data-hatch-avatar-transition-duration-ms')||'500',10)||500;"
                + "  }else{"
                + "    staticUrl=best.currentSrc||best.src||'';"
                + "  }"
                + "  if(!/^https?:\\/\\//i.test(staticUrl))staticUrl='';"
                + "  var sig=bestTag+'|'+rawVideoSrc+'|'+staticUrl;"
                + "  if(sig===window.__museAvatarLastSig||sig===window.__museAvatarPendingSig)return;"
                + "  var dataUrl=staticUrl?'':grabPosterDataUrl(best,bestTag);"
                + "  if(rawVideoSrc&&/^blob:/i.test(rawVideoSrc)){"
                + "    window.__museAvatarPendingSig=sig;"
                + "    var cachedBlob=window.__museBlobMap&&window.__museBlobMap.get(rawVideoSrc);"
                + "    if(cachedBlob){"
                + "      sendBlobToNative(cachedBlob,best,sig,transMs,staticUrl,dataUrl);"
                + "      return;"
                + "    }"
                + "    readBlobFallback(rawVideoSrc).then(function(blob){"
                + "      sendBlobToNative(blob,best,sig,transMs,staticUrl,dataUrl);"
                + "    }).catch(function(){"
                + "      window.__museAvatarPendingSig='';"
                + "      var fbSig='STATIC_FALLBACK|'+sig;"
                + "      if(fbSig===window.__museAvatarLastSig)return;"
                + "      var fbPoster=dataUrl||grabPosterDataUrl(best,'VIDEO');"
                + "      if(staticUrl||fbPoster)emitPayload(fbSig,'','','',curMs,transMs,staticUrl,fbPoster);"
                + "    });"
                + "    return;"
                + "  }"
                + "  var httpVideoUrl=/^https?:\\/\\//i.test(rawVideoSrc)?rawVideoSrc:'';"
                + "  if(!httpVideoUrl&&!staticUrl&&!dataUrl)return;"
                + "  emitPayload(sig,httpVideoUrl,'','',curMs,transMs,staticUrl,dataUrl);"
                + "}"
                + "var debounceTimer=null;"
                + "function scheduleScan(){"
                + "  if(debounceTimer)clearTimeout(debounceTimer);"
                + "  debounceTimer=setTimeout(scanOnce,120);"
                + "}"
                + "scanOnce();"
                + "if(!window.__museAvatarObserver&&typeof MutationObserver!=='undefined'&&document.body){"
                + "  try{"
                + "    window.__museAvatarObserver=new MutationObserver(function(muts){"
                + "      for(var i=0;i<muts.length;i++){"
                + "        var t=muts[i].target;"
                + "        if(t&&t.nodeType===1&&("
                + "          t.tagName==='VIDEO'||"
                + "          t.hasAttribute('data-hatch-avatar-slot')||"
                + "          t.hasAttribute('data-hatch-media-owner')||"
                + "          t.hasAttribute('data-hatch-avatar-media-loading')||"
                + "          (t.closest&&t.closest('.hatch-muse-charm-media,[data-hatch-avatar-interaction],[data-hatch-status-sidebar-avatar]'))"
                + "        )){scheduleScan();return;}"
                + "      }"
                + "    });"
                + "    window.__museAvatarObserver.observe(document.body,{"
                + "      subtree:true,childList:true,attributes:true,"
                + "      attributeFilter:['src','data-hatch-avatar-slot','data-hatch-avatar-layer','data-hatch-avatar-media-loading','style']"
                + "    });"
                + "  }catch(e){}"
                + "}"
                + "if(!window.__museAvatarWatcherTimer){"
                + "  window.__museAvatarWatcherTimer=setInterval(scanOnce,1500);"
                + "}"
                + "})();";
    }

    public static AvatarPayload parsePayload(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            JSONObject o = new JSONObject(json);
            String sig = o.optString("sig", "").trim();
            String videoUrl = o.optString("videoUrl", "").trim();
            String videoDataUrl = o.optString("videoDataUrl", "").trim();
            String videoTxId = o.optString("videoTxId", "").trim();
            String videoMime = o.optString("videoMime", "").trim();
            int currentTimeMs = o.optInt("currentTimeMs", 0);
            int transitionMs = o.optInt("transitionMs", 500);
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
            if (videoUrl.isEmpty() && videoDataUrl.isEmpty() && videoTxId.isEmpty()
                    && frames.isEmpty() && url.isEmpty()) {
                return null;
            }
            return new AvatarPayload(sig, videoUrl, videoDataUrl, videoTxId, videoMime,
                    currentTimeMs, transitionMs, dataUrl, url, frames);
        } catch (Exception e) {
            return null;
        }
    }

    public static byte[] decodeDataUrlPng(String dataUrl) {
        if (dataUrl == null || !dataUrl.startsWith("data:image/")) return null;
        return decodeBase64DataUrl(dataUrl, MAX_AVATAR_BYTES);
    }

    /** 解码从页面 blob: 视频转换来的 data:video/...;base64,... 数据。 */
    public static byte[] decodeDataUrlVideo(String dataUrl) {
        if (dataUrl == null || !dataUrl.startsWith("data:")) return null;
        int comma = dataUrl.indexOf(',');
        if (comma < 0) return null;
        String meta = dataUrl.substring(0, comma).toLowerCase(Locale.ROOT);
        if (!meta.contains(";base64")) return null;
        if (!meta.startsWith("data:video/") && !meta.startsWith("data:application/octet-stream")) {
            return null;
        }
        return decodeBase64DataUrl(dataUrl, MAX_VIDEO_BYTES);
    }

    /** 解码分片拼装后的纯 Base64 视频数据。 */
    public static byte[] decodeRawBase64Video(String rawB64) {
        if (rawB64 == null || rawB64.isEmpty() || rawB64.length() > MAX_VIDEO_BYTES * 2) return null;
        try {
            byte[] decoded = Base64.getDecoder().decode(rawB64);
            return decoded.length >= 256 && decoded.length <= MAX_VIDEO_BYTES ? decoded : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] decodeBase64DataUrl(String dataUrl, int maxBytes) {
        int comma = dataUrl.indexOf(',');
        if (comma < 0) return null;
        String meta = dataUrl.substring(0, comma).toLowerCase(Locale.ROOT);
        if (!meta.contains(";base64")) return null;
        String b64 = dataUrl.substring(comma + 1).trim();
        if (b64.isEmpty() || b64.length() > maxBytes * 2) return null;
        try {
            byte[] decoded = Base64.getDecoder().decode(b64);
            return decoded.length > 0 && decoded.length <= maxBytes ? decoded : null;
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
