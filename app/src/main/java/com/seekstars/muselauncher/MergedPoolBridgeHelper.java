package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 合并虚拟账号池的网页原生深度融合脚本生成器（Android 纯 Java 实现，已按真机实测 muse.ai DOM 校准）。
 * 与 Windows 端 MergedPoolBridgeHelper 共用完全一致的 __musePool 事件协议。
 */
public final class MergedPoolBridgeHelper {

    public static final String BRIDGE_VERSION = "1.8.1-sidechat";
    public static final String NEW_THREAD_URL = "https://muse.ai/thread/new";
    public static final String VIRTUAL_HANDOFF_PREFIX = "/__muse_pool_handoff__/";
    public static final String DEFAULT_SUBSCRIPTION_ACTION_ID = "406cd44441421b58cea8309747129141947de9f499";

    public static final class HistoryEntry {
        public final String url;
        public final String title;

        public HistoryEntry(String url, String title) {
            this.url = url;
            this.title = title;
        }
    }

    public static final class ParsedPoolEvent {
        public String type = "";
        public String detail = "";
        public String token = "";
        public String title = "";
        public String threadId = "";
        public String acct = "";
        public long accountId;
        public String url = "";
        public String userDraft = "";
        public boolean videoUsedKeyframesOnly;
        public int streamedCount;
        public int weeklyPercentUsed = -1;
        public String weeklyQuotaStatus = "";
        public long weeklyResetAtMs;
        public long topupBalance = -1L;
        public long topupTotal = -1L;
        public String usageLabel = "";
        public String topupLabel = "";
        public final List<HistoryEntry> historyItems = new ArrayList<>();
        public final List<MergedPoolStore.HandoffTurn> turns = new ArrayList<>();
        public final List<MergedPoolStore.ExtractedMediaPayload> media = new ArrayList<>();
        public final List<String> stitchPreviews = new ArrayList<>();
    }

    private MergedPoolBridgeHelper() {}

    /**
     * 早期只读网络监听器（在 onPageStarted / DocumentCreated 注入，早于 Muse 建立 VM WebSocket）：
     * 零入侵监听 WebSocket 下行 out_of_credits / quota_exceeded 信号，不修改任何帧。
     */
    public static String buildEarlyNetworkSpyScript() {
        return "(function(){try{"
                + "if(window.__museEarlySpyInstalled)return;window.__museEarlySpyInstalled=true;"
                + "var RE_WS_OOC=/\"(?:out_of_credits|quota_exceeded|insufficient_credits|rate_limit_exceeded)\"/i;"
                + "var OrigWS=window.WebSocket;"
                + "if(typeof OrigWS==='function'&&!OrigWS.__musePoolWrapped){"
                + "  var WrappedWS=function(url,protocols){"
                + "    var ws=(arguments.length>1)?new OrigWS(url,protocols):new OrigWS(url);"
                + "    try{ws.addEventListener('message',function(ev){"
                + "      try{var d=ev&&ev.data;if(typeof d==='string'&&d.length<16000&&RE_WS_OOC.test(d)){"
                + "        var m=d.match(RE_WS_OOC);var sig='ws:'+(m?m[0].replace(/\"/g,''):'out_of_credits');"
                + "        if(window.__musePoolBridge&&typeof window.__musePoolBridge.onQuotaSignal==='function'){window.__musePoolBridge.onQuotaSignal(sig);}"
                + "        else{window.__musePendingQuotaSignal={sig:sig,at:Date.now()};}"
                + "      }}catch(x){}"
                + "    });}catch(x){}"
                + "    return ws;"
                + "  };"
                + "  WrappedWS.prototype=OrigWS.prototype;"
                + "  WrappedWS.CONNECTING=OrigWS.CONNECTING;WrappedWS.OPEN=OrigWS.OPEN;"
                + "  WrappedWS.CLOSING=OrigWS.CLOSING;WrappedWS.CLOSED=OrigWS.CLOSED;"
                + "  WrappedWS.__musePoolWrapped=true;"
                + "  window.WebSocket=WrappedWS;"
                + "}"
                + "}catch(e){}})();";
    }

    public static String buildSetQuotaGuardScript(String guardMode) {
        String jsMode = JSONObject.quote(guardMode == null || guardMode.isEmpty() ? "allow" : guardMode);
        return "(function(){try{if(window.__musePoolBridge&&window.__musePoolBridge.setQuotaGuard){window.__musePoolBridge.setQuotaGuard(" + jsMode + ");return '1';}return '0';}catch(e){return '0';}})();";
    }

    public static String buildProbeQuotaScript(boolean force) {
        return "(function(){try{if(window.__musePoolBridge&&window.__musePoolBridge.probeQuota){window.__musePoolBridge.probeQuota(" + (force ? "true" : "false") + ");return '1';}return '0';}catch(e){return '0';}})();";
    }

    public static String buildTriggerSendScript() {
        return "(function(){try{if(window.__musePoolBridge&&window.__musePoolBridge.triggerSendNow){return window.__musePoolBridge.triggerSendNow()?'1':'0';}return '0';}catch(e){return '0';}})();";
    }

    public static String buildStopScript() {
        return "(function(){try{if(window.__musePoolBridge&&window.__musePoolBridge.stop){window.__musePoolBridge.stop();}}catch(e){}})();";
    }

    public static String buildSetPausedScript(boolean paused) {
        return "(function(){try{if(window.__musePoolBridge&&window.__musePoolBridge.setPaused){window.__musePoolBridge.setPaused(" + (paused ? "true" : "false") + ");}}catch(e){}})();";
    }

    public static String buildStartBridgeScript(String poolId, String poolName, long accountId) {
        String jsPoolId = JSONObject.quote(poolId == null ? "" : poolId);
        String jsPoolName = JSONObject.quote(poolName == null ? "" : poolName);
        return "(function(){"
                + "'use strict';"
                + "var VER='" + BRIDGE_VERSION + "';"
                + "var POOL_ID=" + jsPoolId + ";"
                + "var POOL_NAME=" + jsPoolName + ";"
                + "var ACCT_ID=" + accountId + ";"
                + "var prevItems=(window.__musePoolBridge&&window.__musePoolBridge._mergedItems)||[];"
                + "var prevHeader=(window.__musePoolBridge&&window.__musePoolBridge._mergedHeader)||'';"
                + "var prevGuard=(window.__musePoolBridge&&window.__musePoolBridge._quotaGuard)||'allow';"
                + "if(window.__musePoolBridge&&window.__musePoolBridge.stop){try{window.__musePoolBridge.stop();}catch(e){}}"
                + "var active=true,paused=false,lastQuotaAt=0,lastProbeAt=0,lastTurnProbeAt=0,probeInFlight=false,lastTitleSig='',lastHistorySig='',lastMissingPath='',pollTimer=null,quotaTimer=null,domObserver=null,origFetch=null,closeDrawerOnResume=false,autoOpenTimer=null;"
                + "var mergedItems=prevItems,mergedHeader=prevHeader,quotaGuard=prevGuard,bypassGuardOnce=false;"
                + "var DEFAULT_SUB_ACT='" + DEFAULT_SUBSCRIPTION_ACTION_ID + "';"
                + "var RE_NEW_CHAT=/(新旁聊|发起旁聊|new\\s*side\\s*chat|new\\s*chat|new\\s*thread|新建对话|新对话)/i;"
                + "var RE_QUOTA=/(已用完使用额度|使用额度已用完|你的使用额度已用完|out\\s*of\\s*usage|out_of_credits|quota\\s*exceeded|rate\\s*limit|limit\\s*reached|out\\s*of\\s*credits|insufficient\\s*credits|too\\s*many\\s*requests|usage\\s*limit|额度不足|额度已用完|次数已用完|次数用完|点数不足|积分不足|今日已达上限|达到上限|请求过于频繁)/i;"
                + "var RE_OOC_CHIP=/^(已用完使用额度|已用完。|Out of usage\\.?)$/i;"
                + "var RE_MISSING=/(找不到.*(对话|聊天|会话|页面)|对话不存在|会话不存在|无权访问|thread\\s*not\\s*found|chat\\s*not\\s*found|conversation\\s*not\\s*found)/i;"
                + "function emit(obj){"
                + "  if(!active||!obj||!obj.type)return;"
                + "  obj.__musePool=true;obj.poolId=POOL_ID;obj.accountId=obj.accountId||ACCT_ID;"
                + "  var raw=JSON.stringify(obj);"
                + "  try{if(window.__museNative&&typeof window.__museNative.postMessage==='function'){window.__museNative.postMessage(JSON.stringify({ch:'pool',fn:'event',payload:raw}));return;}}catch(e){}"
                + "  try{if(window.MusePool&&typeof window.MusePool.onPoolEvent==='function'){window.MusePool.onPoolEvent(raw);return;}}catch(e){}"
                + "  try{if(window.chrome&&window.chrome.webview&&typeof window.chrome.webview.postMessage==='function'){window.chrome.webview.postMessage(raw);}}catch(e){}"
                + "}"
                + "function emitQuota(detail){var now=Date.now();if(now-lastQuotaAt<10000)return;lastQuotaAt=now;emit({type:'QUOTA_DETECTED',detail:String(detail||'').slice(0,180)});setTimeout(function(){probeQuota(true);},350);}"
                + "function readComposerDraft(){try{var boxes=document.querySelectorAll('textarea,[contenteditable=\"true\"][role=\"textbox\"],[contenteditable=\"true\"]');for(var b=boxes.length-1;b>=0;b--){var r=boxes[b].getBoundingClientRect();if(r&&r.width>10&&r.height>10){return ((boxes[b].tagName==='TEXTAREA'?boxes[b].value:boxes[b].textContent)||'').trim();}}}catch(e){}return '';}"
                + "function isSendBtn(b){if(!b)return false;var aria=(b.getAttribute('aria-label')||'').trim();var sig=[aria,b.getAttribute('title'),b.getAttribute('data-testid'),b.innerText].join(' ').trim();if(/(语音|附加|返回|停止|voice|attach|back|upload|mic|stop)/i.test(sig))return false;return /^(发送|提交|send|submit)$/i.test(aria)||/(发送消息|发送提示|\\bsend\\b)/i.test(sig);}"
                + "function triggerSendNow(){try{var btns=Array.prototype.slice.call(document.querySelectorAll('button,[role=\"button\"],input[type=\"submit\"]'));for(var j=btns.length-1;j>=0;j--){var b=btns[j];var r=b.getBoundingClientRect();if(!r||r.width<10||r.height<10)continue;if(isSendBtn(b)&&!b.disabled&&b.getAttribute('aria-disabled')!=='true'){bypassGuardOnce=true;b.click();setTimeout(function(){bypassGuardOnce=false;},600);return true;}}}catch(e){}return false;}"
                + "function parseAndEmitSubscriptionText(txt){"
                + "  if(!active||!txt||txt.indexOf('\"subscription\"')===-1)return false;"
                + "  try{"
                + "    var lines=txt.split('\\n');var sub=null;"
                + "    for(var i=0;i<lines.length;i++){"
                + "      var ln=lines[i];var idx=ln.indexOf('{');if(idx<0||ln.indexOf('\"subscription\"')===-1)continue;"
                + "      try{var obj=JSON.parse(ln.slice(idx));if(obj&&obj.subscription){sub=obj.subscription;break;}}catch(e){}"
                + "    }"
                + "    if(!sub)return false;"
                + "    var u=sub.usage||{};"
                + "    var state=String(u.state||'');"
                + "    var pct=(state==='UNLIMITED')?0:(typeof u.percentUsed==='number'?Math.max(0,Math.min(100,Math.round(u.percentUsed))):-1);"
                + "    var qs=String(u.quotaStatus||'');"
                + "    var resetRaw=typeof u.resetsAt==='number'?u.resetsAt:0;"
                + "    var resetMs=resetRaw>0?(resetRaw<100000000000?Math.round(resetRaw*1000):Math.round(resetRaw)):0;"
                + "    var tb=(typeof sub.topupBalance==='number')?Math.max(0,Math.round(sub.topupBalance)):0;"
                + "    var tt=(typeof sub.topupTotal==='number')?Math.max(0,Math.round(sub.topupTotal)):0;"
                + "    emit({type:'QUOTA_STATUS',weeklyPercentUsed:pct,weeklyQuotaStatus:qs,weeklyResetAtMs:resetMs,topupBalance:tb,topupTotal:tt,usageLabel:String(sub.usageRowValueLabel||''),topupLabel:String(sub.topupRowValueLabel||'')});"
                + "    return true;"
                + "  }catch(e){return false;}"
                + "}"
                + "async function discoverSubActionId(){"
                + "  if(window.__museSubActionId)return window.__museSubActionId;"
                + "  try{"
                + "    var res=performance.getEntriesByType('resource');"
                + "    var re=/createServerReference\\([\"']([0-9a-f]{32,64})[\"'][^)]{0,140}fetchSubscriptionAction/;"
                + "    for(var i=0;i<res.length;i++){"
                + "      var u=res[i]&&res[i].name||'';if(u.indexOf('/_next/static/')===-1||u.indexOf('.js')===-1)continue;"
                + "      try{var r=await fetch(u,{cache:'force-cache'});if(!r.ok)continue;var t=await r.text();if(t.indexOf('fetchSubscriptionAction')===-1)continue;var m=t.match(re);if(m&&m[1]){window.__museSubActionId=m[1];return m[1];}}catch(e){}"
                + "    }"
                + "  }catch(e){}"
                + "  window.__museSubActionId=DEFAULT_SUB_ACT;return DEFAULT_SUB_ACT;"
                + "}"
                + "async function probeQuota(force){"
                + "  if(!active||probeInFlight)return;"
                + "  var now=Date.now();if(!force&&(paused||document.hidden||(now-lastProbeAt)<20000))return;"
                + "  probeInFlight=true;lastProbeAt=now;"
                + "  try{"
                + "    var actId=await discoverSubActionId();"
                + "    var f=origFetch||window.fetch;"
                + "    var resp=await f('/',{method:'POST',credentials:'include',headers:{'Accept':'text/x-component','Content-Type':'text/plain;charset=UTF-8','Next-Action':actId},body:'[{\"includeAgreement\":false}]'});"
                + "    if(resp&&resp.ok){var txt=await resp.text();parseAndEmitSubscriptionText(txt);}"
                + "  }catch(e){}finally{probeInFlight=false;}"
                + "}"
                + "function onKeyDownCapture(e){"
                + "  if(!active||bypassGuardOnce||quotaGuard==='allow'||!e)return;"
                + "  if(e.isComposing||e.key!=='Enter'||e.shiftKey||e.ctrlKey||e.metaKey||e.altKey)return;"
                + "  var t=e.target;if(!t||!(t.tagName==='TEXTAREA'||t.isContentEditable||(t.closest&&t.closest('[contenteditable=\"true\"]'))))return;"
                + "  var draft=readComposerDraft();"
                + "  if(!draft)return;"
                + "  e.preventDefault();e.stopImmediatePropagation();"
                + "  emit({type:'PRE_SEND_GUARD',detail:quotaGuard,userDraft:draft,url:location.href});"
                + "}"
                + "function closeNativeDrawerIfOpen(){"
                + "  try{"
                + "    var openDlg=document.querySelector('[role=\"dialog\"][data-state=\"open\"]');"
                + "    if(openDlg){"
                + "      closeDrawerOnResume=true;"
                + "      document.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape',code:'Escape',keyCode:27,which:27,bubbles:true,cancelable:true}));"
                + "      var trig=document.querySelector('[data-testid=\"hatch-chat-switcher-trigger\"][data-state=\"open\"]');"
                + "      if(trig)setTimeout(function(){if(document.querySelector('[role=\"dialog\"][data-state=\"open\"]'))try{trig.click();}catch(e){}},60);"
                + "    }"
                + "  }catch(e){}"
                + "}"
                + "function consumePendingAutoOpenDrawer(){"
                + "  try{"
                + "    var raw=sessionStorage.getItem('__muse_open_drawer_at')||'';"
                + "    var ts=parseInt(raw,10)||0;"
                + "    if(!ts||(Date.now()-ts)>4000){if(raw)sessionStorage.removeItem('__muse_open_drawer_at');return false;}"
                + "    if(document.querySelector('[role=\"dialog\"][data-state=\"open\"]')){sessionStorage.removeItem('__muse_open_drawer_at');return true;}"
                + "    var trig=document.querySelector('[data-testid=\"hatch-chat-switcher-trigger\"]');"
                + "    var tr=trig&&trig.getBoundingClientRect?trig.getBoundingClientRect():null;"
                + "    if(trig&&tr&&tr.width>=20&&tr.height>=20){"
                + "      sessionStorage.removeItem('__muse_open_drawer_at');"
                + "      trig.click();"
                + "      setTimeout(renderMergedHistoryInsideDrawer,140);"
                + "      setTimeout(renderMergedHistoryInsideDrawer,420);"
                + "      return true;"
                + "    }"
                + "  }catch(e){}"
                + "  return false;"
                + "}"
                + "function scheduleAutoOpenDrawer(){"
                + "  if(autoOpenTimer){clearInterval(autoOpenTimer);autoOpenTimer=null;}"
                + "  var tries=0;"
                + "  autoOpenTimer=setInterval(function(){"
                + "    if(!active||++tries>35||consumePendingAutoOpenDrawer()){clearInterval(autoOpenTimer);autoOpenTimer=null;}"
                + "  },60);"
                + "}"
                + "function ensureSideChatSwitcher(){"
                + "  if(!active)return;"
                + "  try{"
                + "    if(!document.getElementById('__muse_sidechat_fix_style__')){"
                + "      var st=document.createElement('style');st.id='__muse_sidechat_fix_style__';"
                + "      st.textContent='[data-testid=\"hatch-chat-leading-controls\"]{z-index:30 !important;}[data-testid=\"hatch-chat-switcher-trigger\"]{position:relative;z-index:31;}#__muse_draft_switcher__{position:relative;z-index:31;}';"
                + "      (document.head||document.documentElement).appendChild(st);"
                + "    }"
                + "    consumePendingAutoOpenDrawer();"
                + "    var lc=document.querySelector('[data-testid=\"hatch-chat-leading-controls\"]');"
                + "    var hasNativeTrig=!!document.querySelector('[data-testid=\"hatch-chat-switcher-trigger\"]');"
                + "    var existingBtn=document.getElementById('__muse_draft_switcher__');"
                + "    var isDraft=/^\\/thread\\/new\\/?$/i.test(location.pathname||'');"
                + "    if(!isDraft||hasNativeTrig||!lc){"
                + "      if(existingBtn&&existingBtn.parentNode)existingBtn.parentNode.removeChild(existingBtn);"
                + "      if(lc){var hid=lc.querySelectorAll('[data-muse-hidden-draft=\"1\"]');for(var h=0;h<hid.length;h++){hid[h].style.display='';hid[h].removeAttribute('data-muse-hidden-draft');}}"
                + "      return;"
                + "    }"
                + "    lc.style.maxWidth='none';"
                + "    var kids=lc.children;"
                + "    for(var i=0;i<kids.length;i++){"
                + "      var c=kids[i];"
                + "      if(c.id==='__muse_draft_switcher__')continue;"
                + "      if(c.tagName==='DIV'&&!c.querySelector('button')){"
                + "        c.style.display='none';c.setAttribute('data-muse-hidden-draft','1');"
                + "      }"
                + "    }"
                + "    if(!existingBtn){"
                + "      var btn=document.createElement('button');"
                + "      btn.id='__muse_draft_switcher__';"
                + "      btn.type='button';"
                + "      btn.setAttribute('aria-label','打开聊天和旁聊');"
                + "      btn.className='bg-fill-blur-thick shadow-blur-elevation-01 text-body-medium text-text-primary flex size-9 shrink-0 cursor-pointer items-center justify-center rounded-full p-0';"
                + "      btn.innerHTML='<svg viewBox=\"0 0 20 20\" width=\"20\" height=\"20\" fill=\"none\" aria-hidden=\"true\"><path d=\"M3.5 6h13M3.5 10h13M3.5 14h13\" stroke=\"currentColor\" stroke-width=\"1.7\" stroke-linecap=\"round\"/></svg>';"
                + "      btn.addEventListener('click',function(ev){"
                + "        ev.preventDefault();ev.stopPropagation();"
                + "        if(window.innerWidth>=768){window.dispatchEvent(new Event('hatch-toggle-side-chats'));setTimeout(renderMergedHistoryInsideDrawer,140);return;}"
                + "        try{sessionStorage.setItem('__muse_open_drawer_at',String(Date.now()));}catch(e){}"
                + "        var back=document.querySelector('[data-pel-click=\"chat_thread_back_click\"]');"
                + "        if(back){back.click();}else{try{history.back();}catch(e){location.href='/';}}"
                + "        scheduleAutoOpenDrawer();"
                + "      });"
                + "      lc.appendChild(btn);"
                + "    }"
                + "  }catch(e){}"
                + "}"
                + "function onClickCapture(e){"
                + "  if(!active||!e||!e.target)return;"
                + "  if(e.target.closest&&e.target.closest('#__muse_merged_history__,#__muse_stitched_history__,#__muse_draft_switcher__,nav[aria-label=\"主导航\"]'))return;"
                + "  var el=e.target.closest?e.target.closest('button,a,[role=\"button\"]'):null;if(!el)return;"
                + "  if(!bypassGuardOnce&&quotaGuard!=='allow'&&isSendBtn(el)){"
                + "    var draft=readComposerDraft();"
                + "    var hasAttach=!!document.querySelector('button[aria-label*=\"移除\"],button[aria-label*=\"Remove\"]');"
                + "    if(draft||hasAttach){e.preventDefault();e.stopImmediatePropagation();emit({type:'PRE_SEND_GUARD',detail:quotaGuard,userDraft:draft,url:location.href});return;}"
                + "  }"
                + "  var tid=el.getAttribute('data-testid')||'';"
                + "  var aria=el.getAttribute('aria-label')||'';"
                + "  var txt=(el.textContent||'').replace(/\\s+/g,' ').trim();"
                + "  if(tid==='hatch-chat-switcher-trigger'){setTimeout(renderMergedHistoryInsideDrawer,120);setTimeout(renderMergedHistoryInsideDrawer,380);return;}"
                + "  var isHatchCompose=(tid==='hatch-chat-compose');"
                + "  var isNewText=(txt.length>0&&txt.length<24&&RE_NEW_CHAT.test(txt)&&!!el.closest('[role=\"dialog\"],[data-testid=\"hatch-side-chats-panel-shell\"],aside'));"
                + "  var isNewAria=(aria.length>0&&aria.length<24&&RE_NEW_CHAT.test(aria));"
                + "  if(isHatchCompose||isNewText||isNewAria){"
                + "    e.preventDefault();e.stopImmediatePropagation();emit({type:'NEW_CHAT_REQUEST',url:location.href});"
                + "  }"
                + "}"
                + "function isVisibleEl(el){if(!el||!el.getBoundingClientRect)return false;var r=el.getBoundingClientRect();return r.width>40&&r.height>20;}"
                + "function findVisibleDrawerHost(){"
                + "  var rows=document.querySelectorAll('[data-testid=\"hatch-thread-row\"]');"
                + "  for(var r=rows.length-1;r>=0;r--){if(isVisibleEl(rows[r])&&rows[r].parentNode)return {host:rows[r].parentNode,toolbar:null,afterList:true};}"
                + "  var tbs=document.querySelectorAll('[data-testid=\"hatch-chat-search-toolbar\"]');"
                + "  for(var i=0;i<tbs.length;i++){if(isVisibleEl(tbs[i])&&tbs[i].parentNode)return {host:tbs[i].parentNode,toolbar:tbs[i],afterList:false};}"
                + "  var panels=document.querySelectorAll('[data-testid=\"hatch-side-chats-panel-shell\"],aside');"
                + "  for(var j=0;j<panels.length;j++){if(isVisibleEl(panels[j]))return {host:panels[j],toolbar:null,afterList:false};}"
                + "  return null;"
                + "}"
                + "function renderMergedHistoryInsideDrawer(){"
                + "  if(!active||!mergedItems||mergedItems.length===0)return false;"
                + "  var avail=[],unavail=[];"
                + "  for(var k=0;k<mergedItems.length;k++){"
                + "    var m=mergedItems[k];if(!m)continue;"
                + "    if(m.unavailable){unavail.push(m);}"
                + "    else if(m.accountId!==ACCT_ID){avail.push(m);}"
                + "  }"
                + "  var existingBox=document.getElementById('__muse_merged_history__');"
                + "  if(avail.length===0&&unavail.length===0){if(existingBox&&existingBox.parentNode)existingBox.parentNode.removeChild(existingBox);return false;}"
                + "  var found=findVisibleDrawerHost();if(!found||!found.host)return false;"
                + "  var host=found.host,toolbar=found.toolbar;"
                + "  if(!document.getElementById('__muse_merged_drawer_style__')){"
                + "    var ds=document.createElement('style');ds.id='__muse_merged_drawer_style__';"
                + "    ds.textContent='#__muse_merged_history__{display:flex;flex-direction:column;gap:1px;margin-top:1px;flex-shrink:0;}'+"
                + "'.muse-mh-row{display:flex;align-items:center;justify-content:space-between;gap:8px;width:100%;height:36px;text-align:left;border:none;border-radius:12px;padding:0 8px;cursor:pointer;font-size:15px;font-family:inherit;color:inherit;background:transparent;box-sizing:border-box;transition:background 0.12s;}'+"
                + "'.muse-mh-row:hover{background:rgba(128,128,128,0.14);}'+"
                + "'.muse-mh-row.muse-mh-active{background:rgba(128,128,128,0.18);font-weight:500;}'+"
                + "'.muse-mh-row.muse-mh-unavail{opacity:0.68;}'+"
                + "'.muse-mh-row.muse-mh-unavail:hover{background:rgba(239,68,68,0.10);}'+"
                + "'.muse-mh-title{flex:1;min-width:0;padding-left:4px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;}'+"
                + "'.muse-mh-row.muse-mh-unavail .muse-mh-title{text-decoration:line-through;opacity:0.78;}'+"
                + "'.muse-mh-age{font-size:12px;opacity:0.45;flex-shrink:0;white-space:nowrap;}'+"
                + "'.muse-mh-badge{font-size:10.5px;line-height:1.2;padding:2px 6px;border-radius:999px;background:rgba(239,68,68,0.16);color:#F87171;border:1px solid rgba(239,68,68,0.32);flex-shrink:0;white-space:nowrap;}'+"
                + "'.muse-mh-sep{height:1px;margin:6px 8px 4px 8px;background:rgba(128,128,128,0.14);}';"
                + "    (document.head||document.documentElement).appendChild(ds);"
                + "  }"
                + "  var box=existingBox;"
                + "  if(!box){box=document.createElement('div');box.id='__muse_merged_history__';}"
                + "  if(box.parentNode!==host){"
                + "    if(found.afterList)host.appendChild(box);"
                + "    else if(toolbar&&toolbar.nextSibling)host.insertBefore(box,toolbar.nextSibling);"
                + "    else if(toolbar)host.appendChild(box);"
                + "    else host.insertBefore(box,host.firstChild);"
                + "  }"
                + "  box.innerHTML='';"
                + "  function makeRow(it){"
                + "    var btn=document.createElement('button');btn.type='button';"
                + "    btn.className='muse-mh-row'+(it.unavailable?' muse-mh-unavail':(it.active?' muse-mh-active':''));"
                + "    btn.title=it.title+(it.acct?(' · '+it.acct):'')+(it.unavailable&&it.unavailableTag?(' ('+it.unavailableTag+')'):'');"
                + "    var spT=document.createElement('span');spT.className='muse-mh-title';spT.textContent=it.title;btn.appendChild(spT);"
                + "    if(it.unavailable){"
                + "      var spB=document.createElement('span');spB.className='muse-mh-badge';spB.textContent=it.unavailableTag||'不可用';btn.appendChild(spB);"
                + "      btn.addEventListener('click',function(ev){ev.preventDefault();ev.stopPropagation();closeNativeDrawerIfOpen();emit({type:'OPEN_UNAVAILABLE_THREAD',threadId:it.id||'',accountId:it.accountId,url:it.url,title:it.title,detail:it.unavailableReason||'',acct:it.acct||''});});"
                + "    }else{"
                + "      if(it.age){var spA=document.createElement('span');spA.className='muse-mh-age';spA.textContent=it.age;btn.appendChild(spA);}"
                + "      btn.addEventListener('click',function(ev){ev.preventDefault();ev.stopPropagation();if(it.accountId!==ACCT_ID)closeNativeDrawerIfOpen();emit({type:'OPEN_THREAD',accountId:it.accountId,url:it.url});});"
                + "    }"
                + "    return btn;"
                + "  }"
                + "  for(var i=0;i<avail.length;i++){box.appendChild(makeRow(avail[i]));}"
                + "  if(unavail.length>0){"
                + "    if(avail.length>0){var sep=document.createElement('div');sep.className='muse-mh-sep';box.appendChild(sep);}"
                + "    for(var u=0;u<unavail.length;u++){box.appendChild(makeRow(unavail[u]));}"
                + "  }"
                + "  return true;"
                + "}"
                + "function syncCurrentThreadTitle(){"
                + "  if(!active)return;"
                + "  var p=location.pathname||'';"
                + "  if(!/^\\/thread\\/[0-9a-f-]{8,}/i.test(p))return;"
                + "  var trig=document.querySelector('[data-testid=\"hatch-chat-switcher-trigger\"]');"
                + "  var raw='';"
                + "  if(trig){raw=(trig.innerText||trig.textContent||'').replace(/打开聊天和旁聊|努力工作中/g,'').replace(/\\s+/g,' ').trim();}"
                + "  if(!raw||raw==='聊天'||raw==='Muse'){"
                + "    var u0=document.querySelector('[data-message-item=\"true\"][data-message-role=\"user\"]');"
                + "    if(u0)raw=(u0.innerText||'').replace(/^(你|You)\\s*[:：]\\s*/,'').replace(/\\s+/g,' ').trim();"
                + "  }"
                + "  if(!raw||raw.length<2)return;"
                + "  raw=raw.slice(0,48);"
                + "  var sig=p+'|'+raw;"
                + "  if(sig!==lastTitleSig){lastTitleSig=sig;emit({type:'THREAD_TITLE',url:location.origin+p,title:raw});}"
                + "}"
                + "function scrapeHistory(){"
                + "  if(!active||paused||document.hidden)return;"
                + "  ensureSideChatSwitcher();"
                + "  syncCurrentThreadTitle();"
                + "  renderMergedHistoryInsideDrawer();"
                + "  try{"
                + "    var links=document.querySelectorAll('a[href*=\"/thread/\"],a[href*=\"/chat/\"],a[href*=\"/space\"]');"
                + "    var items=[],seen={};"
                + "    for(var i=0;i<links.length&&items.length<25;i++){"
                + "      var a=links[i];if(a.closest&&a.closest('#__muse_merged_history__,nav[aria-label=\"主导航\"]'))continue;"
                + "      var href=a.href||'';if(!href||seen[href])continue;"
                + "      var u;try{u=new URL(href);}catch(e){continue;}"
                + "      if(u.pathname==='/'||u.pathname==='/thread/new')continue;"
                + "      var title=(a.textContent||a.getAttribute('title')||'').replace(/\\s+/g,' ').trim();"
                + "      if(!title)continue;seen[href]=true;items.push({url:u.origin+u.pathname,title:title.slice(0,70)});"
                + "    }"
                + "    var sig=JSON.stringify(items);if(items.length>0&&sig!==lastHistorySig){lastHistorySig=sig;emit({type:'HISTORY_SYNC',items:items});}"
                + "  }catch(e){}"
                + "}"
                + "function checkNodeForQuota(node){"
                + "  if(!node||node.nodeType!==1)return;"
                + "  if(node.closest&&node.closest('#__muse_stitched_history__,#__muse_merged_history__'))return;"
                + "  var inMsg=!!(node.closest&&node.closest('[data-message-item=\"true\"]'));"
                + "  var text=(node.textContent||'').replace(/\\s+/g,' ').trim();"
                + "  if(text.length>=3&&text.length<=280){"
                + "    var role=(node.getAttribute('role')||'').toLowerCase();"
                + "    var cls=(node.className&&typeof node.className==='string')?node.className.toLowerCase():'';"
                + "    var isDestructive=(cls.indexOf('destructive')!==-1||cls.indexOf('status')!==-1);"
                + "    var isNotice=(role==='alert'||role==='status'||cls.indexOf('toast')!==-1||cls.indexOf('error')!==-1||cls.indexOf('banner')!==-1||cls.indexOf('modal')!==-1||cls.indexOf('dialog')!==-1||cls.indexOf('limit')!==-1||isDestructive);"
                + "    if(!inMsg&&(RE_OOC_CHIP.test(text)||(isNotice&&RE_QUOTA.test(text)))){emitQuota(text);return;}"
                + "    if(!inMsg&&isNotice&&RE_MISSING.test(text)&&/^\\/thread\\/[0-9a-f-]{8,}/i.test(location.pathname||'')&&location.pathname!==lastMissingPath){"
                + "      lastMissingPath=location.pathname;emit({type:'THREAD_UNAVAILABLE',url:location.origin+location.pathname,detail:'thread_missing'});return;"
                + "    }"
                + "  }"
                + "  try{"
                + "    var oocLinks=node.querySelectorAll?node.querySelectorAll('a[href*=\"subscriptions.topup\"],a[href*=\"subscriptions.upgrade\"],.text-text-destructive'):[];"
                + "    for(var k=0;k<oocLinks.length;k++){"
                + "      var el=oocLinks[k];if(el.closest&&el.closest('#__muse_stitched_history__,#__muse_merged_history__'))continue;"
                + "      var et=(el.textContent||'').replace(/\\s+/g,' ').trim();"
                + "      if(el.tagName==='A'||RE_OOC_CHIP.test(et)||RE_QUOTA.test(et)){emitQuota(et||'out_of_credits');return;}"
                + "    }"
                + "  }catch(e){}"
                + "}"
                + "function onVis(){if(active&&!paused&&!document.hidden){setTimeout(scrapeHistory,150);setTimeout(function(){probeQuota(false);},400);}}"
                + "document.addEventListener('click',onClickCapture,true);"
                + "document.addEventListener('keydown',onKeyDownCapture,true);"
                + "document.addEventListener('visibilitychange',onVis);"
                + "try{if(typeof window.fetch==='function'&&!window.fetch.__musePoolWrapped){origFetch=window.fetch;var wrapped=function(){var args=arguments;return origFetch.apply(this,args).then(function(resp){try{if(active&&resp){if(resp.status===429||resp.status===402){emitQuota('HTTP '+resp.status);}else if(resp.ok){var ct=(resp.headers&&resp.headers.get&&resp.headers.get('content-type'))||'';if(ct.indexOf('text/x-component')!==-1){resp.clone().text().then(function(tx){if(tx&&tx.indexOf('\"subscription\"')!==-1)parseAndEmitSubscriptionText(tx);}).catch(function(){});}}}}catch(e){}return resp;});};wrapped.__musePoolWrapped=true;window.fetch=wrapped;}}catch(e){}"
                + "try{domObserver=new MutationObserver(function(muts){if(!active||paused||document.hidden)return;var needDrawer=false,sawAsst=false,needHeader=false;for(var i=0;i<muts.length;i++){var added=muts[i].addedNodes;for(var j=0;j<added.length;j++){var n=added[j];checkNodeForQuota(n);if(n&&n.nodeType===1){if((n.getAttribute&&n.getAttribute('data-testid')==='hatch-chat-search-toolbar')||(n.querySelector&&n.querySelector('[data-testid=\"hatch-chat-search-toolbar\"]'))){needDrawer=true;}if((n.getAttribute&&(n.getAttribute('data-testid')==='hatch-chat-leading-controls'||n.getAttribute('data-testid')==='hatch-chat-switcher-trigger'))||(n.querySelector&&n.querySelector('[data-testid=\"hatch-chat-leading-controls\"],[data-testid=\"hatch-chat-switcher-trigger\"]'))){needHeader=true;}if((n.getAttribute&&n.getAttribute('data-message-role')==='assistant')||(n.querySelector&&n.querySelector('[data-message-role=\"assistant\"]'))){sawAsst=true;}}}}if(needHeader)setTimeout(ensureSideChatSwitcher,40);if(needDrawer)setTimeout(renderMergedHistoryInsideDrawer,60);if(sawAsst&&Date.now()-lastTurnProbeAt>12000){lastTurnProbeAt=Date.now();setTimeout(function(){probeQuota(true);},2600);}});if(document.body)domObserver.observe(document.body,{childList:true,subtree:true});}catch(e){}"
                + "pollTimer=setInterval(scrapeHistory,6000);quotaTimer=setInterval(function(){probeQuota(false);},90000);setTimeout(ensureSideChatSwitcher,180);setTimeout(scrapeHistory,900);setTimeout(function(){probeQuota(true);},1200);"
                + "window.__musePoolBridge={version:VER,poolId:POOL_ID,poolName:POOL_NAME,accountId:ACCT_ID,_mergedItems:mergedItems,_mergedHeader:mergedHeader,_quotaGuard:quotaGuard,emit:emit,scrapeHistory:scrapeHistory,probeQuota:probeQuota,triggerSendNow:triggerSendNow,"
                + "onQuotaSignal:function(sig){if(active)emitQuota(sig||'ws:out_of_credits');},"
                + "setQuotaGuard:function(mode){quotaGuard=(mode&&typeof mode==='string')?mode:'allow';this._quotaGuard=quotaGuard;},"
                + "setPaused:function(p){paused=!!p;if(paused){closeNativeDrawerIfOpen();}else if(!document.hidden){if(closeDrawerOnResume){closeDrawerOnResume=false;closeNativeDrawerIfOpen();}setTimeout(ensureSideChatSwitcher,80);setTimeout(scrapeHistory,120);setTimeout(function(){probeQuota(false);},350);}},"
                + "setMergedThreads:function(items,header){mergedItems=items||[];mergedHeader=header||'';this._mergedItems=mergedItems;this._mergedHeader=mergedHeader;renderMergedHistoryInsideDrawer();},"
                + "stop:function(){active=false;document.removeEventListener('click',onClickCapture,true);document.removeEventListener('keydown',onKeyDownCapture,true);document.removeEventListener('visibilitychange',onVis);if(pollTimer){clearInterval(pollTimer);pollTimer=null;}if(quotaTimer){clearInterval(quotaTimer);quotaTimer=null;}if(autoOpenTimer){clearInterval(autoOpenTimer);autoOpenTimer=null;}if(domObserver){try{domObserver.disconnect();}catch(e){}domObserver=null;}try{var mh=document.getElementById('__muse_merged_history__');if(mh&&mh.parentNode)mh.parentNode.removeChild(mh);var db=document.getElementById('__muse_draft_switcher__');if(db&&db.parentNode)db.parentNode.removeChild(db);}catch(e){}}};"
                + "if(window.__musePendingQuotaSignal&&(Date.now()-window.__musePendingQuotaSignal.at)<15000){var ps=window.__musePendingQuotaSignal.sig;window.__musePendingQuotaSignal=null;emitQuota(ps);}"
                + "})();";
    }

    public static String buildInjectMergedHistoryScript(String poolName, List<MergedPoolStore.MergedPoolThread> threads,
                                                        String activeChatUrl, boolean chinese) {
        return buildInjectMergedHistoryScript(poolName, threads, activeChatUrl, null, null, null, chinese);
    }

    public static String buildInjectMergedHistoryScript(String poolName, List<MergedPoolStore.MergedPoolThread> threads,
                                                        String activeChatUrl, Map<Long, String> accountNames, boolean chinese) {
        return buildInjectMergedHistoryScript(poolName, threads, activeChatUrl, accountNames, null, null, chinese);
    }

    public static String buildInjectMergedHistoryScript(String poolName, List<MergedPoolStore.MergedPoolThread> threads,
                                                        String activeChatUrl, Map<Long, String> accountNames,
                                                        java.util.Set<Long> activeMemberIds, Map<Long, Boolean> memberLoggedMap,
                                                        boolean chinese) {
        JSONArray arr = new JSONArray();
        boolean hasReal = false;
        if (threads != null) {
            for (MergedPoolStore.MergedPoolThread t : threads) {
                if (t != null && t.chatUrl != null && !t.chatUrl.toLowerCase(Locale.ROOT).endsWith("/thread/new")) {
                    hasReal = true;
                    break;
                }
            }
        }
        long nowMs = System.currentTimeMillis();
        int limit = Math.min(30, threads != null ? threads.size() : 0);
        for (int i = 0; i < limit; i++) {
            MergedPoolStore.MergedPoolThread t = threads.get(i);
            if (hasReal && t.chatUrl != null && t.chatUrl.toLowerCase(Locale.ROOT).endsWith("/thread/new")) {
                continue;
            }
            String effReason = resolveEffectiveUnavailableReason(t, activeMemberIds, memberLoggedMap);
            boolean unavail = !effReason.isEmpty();
            String acctLabel = accountNames != null ? accountNames.get(t.accountId) : null;
            if ((acctLabel == null || acctLabel.isEmpty()) && t.accountNameSnapshot != null) {
                acctLabel = t.accountNameSnapshot;
            }
            try {
                JSONObject o = new JSONObject();
                o.put("id", t.id);
                o.put("title", t.title);
                o.put("url", t.chatUrl);
                o.put("accountId", t.accountId);
                o.put("acct", acctLabel != null ? acctLabel : "");
                o.put("age", formatRelativeAge(t.updatedAtMs, nowMs));
                o.put("active", !unavail && activeChatUrl != null && activeChatUrl.equalsIgnoreCase(t.chatUrl));
                o.put("unavailable", unavail);
                o.put("unavailableReason", effReason);
                o.put("unavailableTag", unavailableBadgeLabel(effReason, chinese));
                arr.put(o);
            } catch (JSONException ignored) {
            }
        }
        String header = JSONObject.quote(poolName == null ? "" : poolName);
        return "(function(){try{if(window.__musePoolBridge&&window.__musePoolBridge.setMergedThreads){"
                + "window.__musePoolBridge.setMergedThreads(" + arr + "," + header + ");return '1';}"
                + "return '0';}catch(e){return '0';}})();";
    }

    public static String resolveEffectiveUnavailableReason(MergedPoolStore.MergedPoolThread t,
                                                         java.util.Set<Long> activeMemberIds,
                                                         Map<Long, Boolean> memberLoggedMap) {
        if (t == null) return "";
        if (t.isUnavailable()) return t.unavailableReason;
        if (activeMemberIds != null && !activeMemberIds.contains(t.accountId)) {
            return MergedPoolStore.REASON_MEMBER_REMOVED;
        }
        if (memberLoggedMap != null && Boolean.FALSE.equals(memberLoggedMap.get(t.accountId))) {
            return MergedPoolStore.REASON_ACCOUNT_LOGGED_OUT;
        }
        return "";
    }

    public static String unavailableBadgeLabel(String reason, boolean chinese) {
        if (reason == null || reason.isEmpty()) return "";
        if (MergedPoolStore.REASON_ACCOUNT_DELETED.equals(reason)) {
            return chinese ? "已删除·不可用" : "Deleted";
        }
        if (MergedPoolStore.REASON_MEMBER_REMOVED.equals(reason)) {
            return chinese ? "已移出·不可用" : "Removed";
        }
        if (MergedPoolStore.REASON_ACCOUNT_LOGGED_OUT.equals(reason)) {
            return chinese ? "未登录·不可用" : "Signed out";
        }
        if (MergedPoolStore.REASON_ACCOUNT_CHANGED.equals(reason)) {
            return chinese ? "账号变更·不可用" : "Changed";
        }
        return chinese ? "已失效·不可用" : "Unavailable";
    }

    public static String formatRelativeAge(long updatedAtMs, long nowMs) {
        if (updatedAtMs <= 0L || nowMs <= updatedAtMs) return "1m";
        long mins = Math.max(1L, (nowMs - updatedAtMs) / 60_000L);
        if (mins < 60L) return mins + "m";
        long hours = mins / 60L;
        if (hours < 24L) return hours + "h";
        long days = hours / 24L;
        if (days < 30L) return days + "d";
        return (days / 30L) + "mo";
    }

    public static String buildExtractHandoffSnapshotScript(String token, long maxVideoBytes, long maxImageBytes) {
        String jsToken = JSONObject.quote(token == null ? "" : token);
        return "(function(){"
                + "var TOKEN=" + jsToken + ",MAX_VIDEO=" + maxVideoBytes + ",MAX_IMAGE=" + maxImageBytes + ";"
                + "var NB=(window.__museNative&&typeof window.__museNative.postMessage==='function')?window.__museNative:null;"
                + "var CAN_STREAM=!!(NB||(window.MusePool&&typeof window.MusePool.onMediaBegin==='function'&&typeof window.MusePool.onMediaChunk==='function'&&typeof window.MusePool.onMediaEnd==='function'));"
                + "function send(payload){payload.__musePool=true;payload.type='HANDOFF_SNAPSHOT';payload.token=TOKEN;var raw=JSON.stringify(payload);"
                + "try{if(NB){NB.postMessage(JSON.stringify({ch:'pool',fn:'event',payload:raw}));return;}}catch(e){}"
                + "try{if(window.MusePool&&typeof window.MusePool.onPoolEvent==='function'){window.MusePool.onPoolEvent(raw);return;}}catch(e){}"
                + "try{if(window.chrome&&window.chrome.webview&&typeof window.chrome.webview.postMessage==='function'){window.chrome.webview.postMessage(raw);}}catch(e){}}"
                + "function blobToBase64(blob){return new Promise(function(res,rej){var r=new FileReader();r.onloadend=function(){res(String(r.result||''));};r.onerror=rej;r.readAsDataURL(blob);});}"
                + "function u8ToB64(u8){var parts=[];for(var i=0;i<u8.length;i+=8192){parts.push(String.fromCharCode.apply(null,u8.subarray(i,Math.min(i+8192,u8.length))));}return btoa(parts.join(''));}"
                + "async function streamBlobToNative(kind,fileName,mimeType,blob){"
                + "  var CHUNK=262144;"
                + "  try{"
                + "    if(NB)NB.postMessage(JSON.stringify({ch:'pool',fn:'mediaBegin',token:TOKEN,kind:kind,fileName:fileName,mimeType:mimeType}));else window.MusePool.onMediaBegin(TOKEN,kind,fileName,mimeType);"
                + "    for(var off=0;off<blob.size;off+=CHUNK){"
                + "      var ab=await blob.slice(off,Math.min(off+CHUNK,blob.size)).arrayBuffer();"
                + "      var b64=u8ToB64(new Uint8Array(ab));"
                + "      if(NB)NB.postMessage(JSON.stringify({ch:'pool',fn:'mediaChunk',token:TOKEN,d:b64}));else window.MusePool.onMediaChunk(TOKEN,b64);"
                + "    }"
                + "    if(NB)NB.postMessage(JSON.stringify({ch:'pool',fn:'mediaEnd',token:TOKEN,ok:true}));else window.MusePool.onMediaEnd(TOKEN,true);"
                + "    return true;"
                + "  }catch(e){try{if(NB)NB.postMessage(JSON.stringify({ch:'pool',fn:'mediaEnd',token:TOKEN,ok:false}));else window.MusePool.onMediaEnd(TOKEN,false);}catch(x){}return false;}"
                + "}"
                + "function isCanvasNearlyBlack(c){try{var ctx=c.getContext('2d');var d=ctx.getImageData(0,0,c.width,c.height).data;var sum=0,cnt=0;var step=Math.max(4,Math.floor(d.length/400))*4;for(var i=0;i<d.length;i+=step){sum+=(d[i]+d[i+1]+d[i+2])/3;cnt++;}return cnt>0&&(sum/cnt)<10;}catch(e){return false;}}"
                + "function captureThumb(el,maxSide){try{var w=el.videoWidth||el.naturalWidth||el.clientWidth||0,h=el.videoHeight||el.naturalHeight||el.clientHeight||0;if(w<48||h<48)return '';var sc=Math.min(1,(maxSide||320)/Math.max(w,h));var c=document.createElement('canvas');c.width=Math.max(48,Math.round(w*sc));c.height=Math.max(48,Math.round(h*sc));c.getContext('2d').drawImage(el,0,0,c.width,c.height);return {url:c.toDataURL('image/jpeg',0.72),dark:isCanvasNearlyBlack(c)};}catch(e){return '';}}"
                + "function captureVideoThumbSmart(vid,vSrc){return new Promise(function(resolve){"
                + "  var r0=captureThumb(vid,320);"
                + "  if(r0&&!r0.dark){resolve(r0.url);return;}"
                + "  try{var box=vid.closest&&vid.closest('[data-message-item=\"true\"]');if(box){var sibImgs=box.querySelectorAll('img');for(var i=0;i<sibImgs.length;i++){var si=sibImgs[i];if((si.naturalWidth||0)>=120){var rs=captureThumb(si,320);if(rs&&!rs.dark){resolve(rs.url);return;}}}}}catch(e){}"
                + "  if(!vSrc){resolve(r0?r0.url:'');return;}"
                + "  var done=false;function fin(u){if(done)return;done=true;try{pv.removeAttribute('src');pv.load();}catch(e){}resolve(u||(r0?r0.url:''));}"
                + "  var pv=document.createElement('video');pv.muted=true;pv.playsInline=true;pv.preload='auto';"
                + "  var tm=setTimeout(function(){fin('');},750);"
                + "  pv.onloadeddata=function(){try{var d=isFinite(pv.duration)&&pv.duration>0.5?pv.duration:2;pv.currentTime=Math.min(1.0,d*0.25);}catch(e){clearTimeout(tm);fin('');}};"
                + "  pv.onseeked=function(){clearTimeout(tm);var rs=captureThumb(pv,320);fin(rs?rs.url:'');};"
                + "  pv.onerror=function(){clearTimeout(tm);fin('');};"
                + "  try{pv.src=vSrc;}catch(e){clearTimeout(tm);fin('');}"
                + "});}"
                + "function captureVideoFrame(v){try{var w=v.videoWidth||v.clientWidth||0,h=v.videoHeight||v.clientHeight||0;if(w<64||h<64)return '';var sc=Math.min(1,1280/Math.max(w,h));var c=document.createElement('canvas');c.width=Math.max(64,Math.round(w*sc));c.height=Math.max(64,Math.round(h*sc));c.getContext('2d').drawImage(v,0,0,c.width,c.height);return c.toDataURL('image/png');}catch(e){return '';}}"
                + "function captureImgCanvas(im){try{var w=im.naturalWidth||im.width||0,h=im.naturalHeight||im.height||0;if(w<64||h<64)return '';var c=document.createElement('canvas');c.width=w;c.height=h;c.getContext('2d').drawImage(im,0,0,w,h);return c.toDataURL('image/png');}catch(e){return '';}}"
                + "(async function(){var turns=[],media=[],stitchPreviews=[],streamedCount=0,videoKeyframesOnly=false,userDraft='',hasVideo=false;"
                + "try{"
                + "var boxes=document.querySelectorAll('textarea,[contenteditable=\"true\"][role=\"textbox\"],[contenteditable=\"true\"]');"
                + "for(var b=boxes.length-1;b>=0;b--){var r=boxes[b].getBoundingClientRect();if(r&&r.width>10&&r.height>10){userDraft=((boxes[b].tagName==='TEXTAREA'?boxes[b].value:boxes[b].textContent)||'').trim();break;}}"
                + "var sn=document.querySelectorAll('#__muse_stitched_history__ .muse-stitch-turn');"
                + "for(var s=0;s<sn.length;s++){var isU=sn[s].classList.contains('muse-stitch-user');var tb=sn[s].querySelector('.muse-stitch-body');var st=tb?(tb.textContent||'').trim():'';if(st)turns.push({role:isU?'user':'assistant',text:st});}"
                + "var logRoot=document.querySelector('[role=\"log\"]')||document.querySelector('.hatch-chat-scrollbar')||document.querySelector('main,[role=\"main\"]')||document.body;"
                + "var hatchMsgs=logRoot?logRoot.querySelectorAll('[data-message-item=\"true\"]'):[];"
                + "if(hatchMsgs&&hatchMsgs.length>0){"
                + "  for(var hi=0;hi<hatchMsgs.length;hi++){"
                + "    var hel=hatchMsgs[hi];if(hel.getAttribute('data-testid')==='hatch-chat-typing-indicator')continue;"
                + "    var hrole=(hel.getAttribute('data-message-role')||hel.getAttribute('data-message-side')||'assistant').toLowerCase();"
                + "    var htxt=(hel.innerText||hel.textContent||'').trim();"
                + "    if(hrole==='user')htxt=htxt.replace(/^(你|You)\\s*[:：]\\s*/,'').trim();"
                + "    if(htxt.length>=1)turns.push({role:(hrole==='user'?'user':'assistant'),text:htxt.slice(0,2200)});"
                + "  }"
                + "}else{"
                + "  var msgEls=logRoot?logRoot.querySelectorAll('[data-message-author-role],article,[class*=\"message\"]'):[];var seenText={};"
                + "  for(var i=0;i<msgEls.length;i++){var el=msgEls[i];if(el.closest&&el.closest('#__muse_stitched_history__,#__muse_merged_history__,aside,nav,header,footer'))continue;var txt=(el.innerText||el.textContent||'').trim();if(txt.length<2||seenText[txt])continue;seenText[txt]=true;var ar=(el.getAttribute('data-message-author-role')||'').toLowerCase();var cls=(el.className&&typeof el.className==='string')?el.className.toLowerCase():'';turns.push({role:(ar==='user'||cls.indexOf('user')!==-1)?'user':'assistant',text:txt.slice(0,2000)});}"
                + "}"
                + "if(turns.length>10)turns=turns.slice(turns.length-10);"
                + "while(turns.length>0&&turns[turns.length-1].role==='assistant'&&/^(已用完使用额度|已用完。|Out of usage\\.?)$/i.test(turns[turns.length-1].text)){turns.pop();}"
                + "if(!userDraft&&turns.length>0&&turns[turns.length-1].role==='user'){userDraft=turns.pop().text.replace(/仍在发送中|发送失败/g,'').trim();}"
                + "var videos=logRoot?Array.prototype.slice.call(logRoot.querySelectorAll('video')):[];"
                + "for(var v=videos.length-1;v>=0&&!hasVideo;v--){var vid=videos[v];if(vid.closest&&vid.closest('#__muse_stitched_history__'))continue;var vSrc=vid.currentSrc||vid.src||(vid.querySelector('source')?vid.querySelector('source').src:'');var fetched=false;"
                + "var vThumb=await captureVideoThumbSmart(vid,vSrc);if(vThumb)stitchPreviews.push(vThumb);"
                + "if(vSrc&&(vSrc.indexOf('http')===0||vSrc.indexOf('blob:')===0)){try{var vr=await fetch(vSrc,{credentials:'include'});if(vr.ok){var vb=await vr.blob();if(vb.size>0&&vb.size<=MAX_VIDEO){var vm=vb.type||'video/mp4';if(CAN_STREAM){if(await streamBlobToNative('video','prior_video.mp4',vm,vb)){streamedCount++;fetched=true;}}else{var v64=await blobToBase64(vb);media.push({kind:'video',fileName:'prior_video.mp4',mimeType:vm,base64Data:v64});fetched=true;}}}}catch(e){}}"
                + "if(!fetched){var kf=captureVideoFrame(vid);if(kf){videoKeyframesOnly=true;media.push({kind:'video_keyframe',fileName:'prior_video_frame.png',mimeType:'image/png',base64Data:kf});fetched=true;}}"
                + "if(fetched)hasVideo=true;}"
                + "if(!hasVideo){"
                + "  var imgs=logRoot?Array.prototype.slice.call(logRoot.querySelectorAll('img')):[];var imgCount=0;"
                + "  for(var k=imgs.length-1;k>=0&&imgCount<2;k--){var im=imgs[k];if(im.closest&&im.closest('#__muse_stitched_history__,aside,nav,header'))continue;var nw=im.naturalWidth||im.width||0,nh=im.naturalHeight||im.height||0;if(nw<128||nh<128)continue;var iSrc=im.currentSrc||im.src||'';if(!iSrc||iSrc.indexOf('/images/hatch/')!==-1)continue;var got=false;"
                + "  var it=captureThumb(im,320);if(it&&it.url&&stitchPreviews.length<2)stitchPreviews.push(it.url);"
                + "  try{if(iSrc.indexOf('data:image/')===0){media.push({kind:'image',fileName:'prior_image_'+(imgCount+1)+'.png',mimeType:'image/png',base64Data:iSrc});got=true;}else{var ir=await fetch(iSrc,{credentials:'include'});if(ir.ok){var ib=await ir.blob();if(ib.size>0&&ib.size<=MAX_IMAGE){var imMime=ib.type||'image/png';if(CAN_STREAM){if(await streamBlobToNative('image','prior_image_'+(imgCount+1)+'.png',imMime,ib)){streamedCount++;got=true;}}else{var i64=await blobToBase64(ib);media.push({kind:'image',fileName:'prior_image_'+(imgCount+1)+'.png',mimeType:imMime,base64Data:i64});got=true;}}}}}catch(e){}"
                + "  if(!got){var fb=captureImgCanvas(im);if(fb){media.push({kind:'image',fileName:'prior_image_'+(imgCount+1)+'.png',mimeType:'image/png',base64Data:fb});got=true;}}if(got)imgCount++;}"
                + "}"
                + "}catch(e){}"
                + "send({url:location.href,userDraft:userDraft,videoUsedKeyframesOnly:videoKeyframesOnly,streamedCount:streamedCount,turns:turns,media:media,stitchPreviews:stitchPreviews});})();})();";
    }

    public static String buildStitchHistoryScript(String stitchedInnerHtml, boolean isDark) {
        String jsHtml = JSONObject.quote(stitchedInnerHtml == null ? "" : stitchedInnerHtml);
        String asstBg = isDark ? "rgb(31, 31, 32)" : "rgb(242, 243, 245)";
        String asstColor = isDark ? "rgb(255, 255, 255)" : "rgb(24, 24, 27)";
        String mutedColor = isDark ? "rgba(255, 255, 255, 0.45)" : "rgba(0, 0, 0, 0.45)";
        String lineColor = isDark ? "rgba(255, 255, 255, 0.12)" : "rgba(0, 0, 0, 0.10)";

        return "(function(){try{"
                + "var INNER=" + jsHtml + ";if(!INNER)return '0';"
                + "if(!document.getElementById('__muse_stitch_style__')){var st=document.createElement('style');st.id='__muse_stitch_style__';"
                + "st.textContent='#__muse_stitched_history__{margin:68px auto 12px auto;width:100%;max-width:740px;padding:0 16px;display:flex;flex-direction:column;gap:10px;box-sizing:border-box;font-family:inherit;}'+"
                + "'[role=\"log\"] #__muse_stitched_history__{padding:0;}'+"
                + "'@media(max-width:767px){#__muse_stitched_history__{margin-top:114px;}}'+"
                + "'.muse-stitch-turn{font-size:16px;line-height:1.5;word-break:break-word;box-sizing:border-box;}'+"
                + "'.muse-stitch-user{align-self:flex-end;max-width:78%;padding:11px 15px;border-radius:22px 6px 22px 22px;background:rgb(0,116,232);color:#FFFFFF;}'+"
                + "'.muse-stitch-assistant{align-self:flex-start;max-width:86%;padding:11px 15px;border-radius:22px 22px 22px 6px;background:" + asstBg + ";color:" + asstColor + ";}'+"
                + "'.muse-stitch-body{word-break:break-word;white-space:normal;}'+"
                + "'.muse-stitch-media{align-self:flex-start;display:flex;gap:8px;flex-wrap:wrap;margin:2px 0;}'+"
                + "'.muse-stitch-thumb{max-height:160px;max-width:240px;border-radius:16px;object-fit:cover;display:block;}'+"
                + "'.muse-stitch-divider{display:flex;align-items:center;gap:10px;margin:8px 0 4px 0;font-size:11.5px;color:" + mutedColor + ";}'+"
                + "'.muse-stitch-divider::before,.muse-stitch-divider::after{content:\"\";flex:1;height:1px;background:" + lineColor + ";}';"
                + "(document.head||document.documentElement).appendChild(st);}"
                + "function mount(){"
                + "  var target=document.querySelector('[role=\"log\"]');"
                + "  if(!target){var sc=document.querySelector('.hatch-chat-scrollbar');target=sc?(sc.firstElementChild||sc):null;}"
                + "  if(!target)target=document.querySelector('main,[role=\"main\"]')||document.body;"
                + "  if(!target)return false;"
                + "  var b=document.getElementById('__muse_stitched_history__');"
                + "  if(!b){b=document.createElement('div');b.id='__muse_stitched_history__';}"
                + "  b.innerHTML=INNER;"
                + "  if(b.parentNode!==target)target.insertBefore(b,target.firstChild);"
                + "  return true;"
                + "}"
                + "mount();var obs=new MutationObserver(function(){if(!document.getElementById('__muse_stitched_history__'))mount();});"
                + "if(document.body)obs.observe(document.body,{childList:true,subtree:true});"
                + "setTimeout(function(){try{obs.disconnect();}catch(e){}},20000);return '1';"
                + "}catch(e){return '0';}})();";
    }

    /**
     * 通过浏览器原生 DataTransfer + File 直接向 input[type=file] 注入前序媒体文件，
     * 无需用户手势激活（避免 Android WebView 报 "File chooser dialog can only be shown with a user activation"）。
     */
    public static String buildAttachFilesViaDataTransferScript(List<File> files, long maxTotalBytes) {
        if (files == null || files.isEmpty()) return null;
        JSONArray payload = new JSONArray();
        long total = 0L;
        for (File f : files) {
            if (f == null || !f.isFile()) continue;
            long len = f.length();
            if (len <= 0L || total + len > maxTotalBytes) continue;
            try {
                byte[] bytes = readFileBytes(f);
                if (bytes.length == 0) continue;
                total += bytes.length;
                JSONObject item = new JSONObject();
                item.put("name", f.getName());
                item.put("mime", guessMimeFromName(f.getName()));
                item.put("b64", Base64.getEncoder().encodeToString(bytes));
                payload.put(item);
            } catch (Exception ignored) {
            }
        }
        if (payload.length() == 0) return null;
        return "(function(){"
                + "var ITEMS=" + payload + ";"
                + "var tries=0;"
                + "function run(){"
                + "  try{"
                + "    var inputs=document.querySelectorAll('input[type=\"file\"]');"
                + "    if(!inputs||!inputs.length){if(++tries<14)setTimeout(run,350);return;}"
                + "    var fi=inputs[inputs.length-1];"
                + "    var dt=new DataTransfer();"
                + "    for(var i=0;i<ITEMS.length;i++){"
                + "      var it=ITEMS[i];var bin=atob(it.b64);var u8=new Uint8Array(bin.length);"
                + "      for(var k=0;k<bin.length;k++)u8[k]=bin.charCodeAt(k);"
                + "      dt.items.add(new File([u8],it.name,{type:it.mime||'application/octet-stream'}));"
                + "    }"
                + "    fi.files=dt.files;"
                + "    fi.dispatchEvent(new Event('input',{bubbles:true}));"
                + "    fi.dispatchEvent(new Event('change',{bubbles:true}));"
                + "  }catch(e){}"
                + "}"
                + "run();return '1';"
                + "})();";
    }

    private static byte[] readFileBytes(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }

    /**
     * 通过同源虚拟路径 + WebViewClient.shouldInterceptRequest 流式直传媒体文件到 input[type=file]：
     * 零 Base64 编码、零大字符串 evaluateJavascript、零 Java 堆拷贝、无需 user activation，支持 32MB+ 视频直传。
     */
    public static String buildAttachFilesViaVirtualUrlScript(String streamToken, List<File> files) {
        return buildAttachFilesViaVirtualUrlScript(streamToken, files, "", false);
    }

    public static String buildAttachFilesViaVirtualUrlScript(String streamToken, List<File> files,
                                                             String revealToken, boolean autoSend) {
        if (streamToken == null || streamToken.isEmpty() || files == null || files.isEmpty()) return null;
        JSONArray meta = new JSONArray();
        for (int i = 0; i < files.size(); i++) {
            File f = files.get(i);
            if (f == null || !f.isFile() || f.length() <= 0L) continue;
            try {
                JSONObject o = new JSONObject();
                o.put("idx", i);
                o.put("name", f.getName());
                o.put("mime", guessMimeFromName(f.getName()));
                meta.put(o);
            } catch (JSONException ignored) {
            }
        }
        if (meta.length() == 0) return null;
        String jsToken = JSONObject.quote(streamToken);
        String jsReveal = JSONObject.quote(revealToken == null ? "" : revealToken);
        return "(function(){"
                + "var TOKEN=" + jsToken + ",REVEAL=" + jsReveal + ",AUTO=" + (autoSend ? "true" : "false") + ",ITEMS=" + meta + ",tries=0;"
                + "function notifyReveal(){if(REVEAL){try{if(window.__museNative&&typeof window.__museNative.postMessage==='function'){window.__museNative.postMessage(JSON.stringify({ch:'pool',fn:'reveal',token:REVEAL}));return;}if(window.MusePool&&typeof window.MusePool.onHandoffRevealReady==='function')window.MusePool.onHandoffRevealReady(REVEAL);}catch(x){}}}"
                + "function isHydrated(el){try{return Object.keys(el).some(function(k){return k.indexOf('__reactProps')===0||k.indexOf('__reactFiber')===0;});}catch(e){return true;}}"
                + "function isSendBtn(b){var aria=(b.getAttribute('aria-label')||'').trim();var sig=[aria,b.getAttribute('title'),b.getAttribute('data-testid'),b.innerText].join(' ').trim();if(/(语音|附加|返回|voice|attach|back|upload|mic)/i.test(sig))return false;return /^(发送|提交|send|submit)$/i.test(aria)||/(发送消息|发送提示|\\bsend\\b)/i.test(sig);}"
                + "function tryAutoSend(attempt){if(!AUTO)return;try{var btns=Array.prototype.slice.call(document.querySelectorAll('button,[role=\"button\"],input[type=\"submit\"]'));var sb=null;for(var j=btns.length-1;j>=0;j--){var b=btns[j];var r=b.getBoundingClientRect();if(!r||r.width<10||r.height<10)continue;if(isSendBtn(b)){sb=b;break;}}if(sb&&!sb.disabled&&sb.getAttribute('aria-disabled')!=='true'){sb.click();return;}if((attempt||0)<16)setTimeout(function(){tryAutoSend((attempt||0)+1);},350);}catch(e){}}"
                + "async function run(){"
                + "  try{"
                + "    var inputs=document.querySelectorAll('input[type=\"file\"]');"
                + "    var fi=inputs&&inputs.length?inputs[inputs.length-1]:null;"
                + "    if(!fi||(!isHydrated(fi)&&tries<20)){if(++tries<24){setTimeout(run,250);return;}if(!fi){notifyReveal();return;}}"
                + "    var dt=new DataTransfer();"
                + "    for(var i=0;i<ITEMS.length;i++){"
                + "      var it=ITEMS[i];"
                + "      var resp=await fetch('" + VIRTUAL_HANDOFF_PREFIX + "'+TOKEN+'/'+it.idx,{cache:'no-store'});"
                + "      if(!resp.ok)continue;"
                + "      var blob=await resp.blob();"
                + "      if(blob.size>0)dt.items.add(new File([blob],it.name,{type:it.mime||blob.type||'application/octet-stream'}));"
                + "    }"
                + "    if(dt.files&&dt.files.length>0){"
                + "      fi.files=dt.files;"
                + "      fi.dispatchEvent(new Event('input',{bubbles:true}));"
                + "      fi.dispatchEvent(new Event('change',{bubbles:true}));"
                + "      setTimeout(function(){try{if(!document.querySelector('button[aria-label*=\"移除\"],button[aria-label*=\"Remove\"]')){fi.dispatchEvent(new Event('change',{bubbles:true}));}}catch(e){}},280);"
                + "    }"
                + "    setTimeout(function(){notifyReveal();if(AUTO)setTimeout(function(){tryAutoSend(0);},420);},520);"
                + "  }catch(e){notifyReveal();}finally{"
                + "    try{if(window.__museNative&&typeof window.__museNative.postMessage==='function'){window.__museNative.postMessage(JSON.stringify({ch:'pool',fn:'consumed',token:TOKEN}));}else if(window.MusePool&&typeof window.MusePool.onHandoffStreamConsumed==='function')window.MusePool.onHandoffStreamConsumed(TOKEN);}catch(x){}"
                + "  }"
                + "}"
                + "run();return '1';"
                + "})();";
    }

    public static String guessMimeFromName(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".mov")) return "video/quicktime";
        if (n.endsWith(".md")) return "text/markdown";
        return "application/octet-stream";
    }

    public static ParsedPoolEvent parsePoolEvent(String rawJson) {
        if (rawJson == null || !rawJson.contains("__musePool")) return null;
        try {
            JSONObject root = new JSONObject(rawJson);
            if (!root.optBoolean("__musePool", false)) return null;
            String type = root.optString("type", "");
            if (type.isEmpty()) return null;

            ParsedPoolEvent ev = new ParsedPoolEvent();
            ev.type = type;
            ev.detail = root.optString("detail", "");
            ev.token = root.optString("token", "");
            ev.title = root.optString("title", "");
            ev.threadId = root.optString("threadId", "");
            ev.acct = root.optString("acct", "");
            ev.accountId = root.optLong("accountId", 0L);
            ev.url = root.optString("url", "");
            ev.userDraft = root.optString("userDraft", "");
            ev.videoUsedKeyframesOnly = root.optBoolean("videoUsedKeyframesOnly", false);
            ev.streamedCount = root.optInt("streamedCount", 0);
            ev.weeklyPercentUsed = root.optInt("weeklyPercentUsed", -1);
            ev.weeklyQuotaStatus = root.optString("weeklyQuotaStatus", "");
            ev.weeklyResetAtMs = root.optLong("weeklyResetAtMs", 0L);
            ev.topupBalance = root.optLong("topupBalance", -1L);
            ev.topupTotal = root.optLong("topupTotal", -1L);
            ev.usageLabel = root.optString("usageLabel", "");
            ev.topupLabel = root.optString("topupLabel", "");

            JSONArray previews = root.optJSONArray("stitchPreviews");
            if (previews != null) {
                for (int i = 0; i < previews.length() && i < 3; i++) {
                    String s = previews.optString(i, "");
                    if (!s.isEmpty()) ev.stitchPreviews.add(s);
                }
            }

            JSONArray items = root.optJSONArray("items");
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject it = items.optJSONObject(i);
                    if (it == null) continue;
                    String u = it.optString("url", "");
                    String t = it.optString("title", "");
                    if (!u.isEmpty() && !t.isEmpty()) ev.historyItems.add(new HistoryEntry(u, t));
                }
            }
            JSONArray turns = root.optJSONArray("turns");
            if (turns != null) {
                for (int i = 0; i < turns.length(); i++) {
                    JSONObject it = turns.optJSONObject(i);
                    if (it == null) continue;
                    String txt = it.optString("text", "");
                    if (!txt.isEmpty()) ev.turns.add(new MergedPoolStore.HandoffTurn(it.optString("role", "assistant"), txt));
                }
            }
            JSONArray media = root.optJSONArray("media");
            if (media != null) {
                for (int i = 0; i < media.length(); i++) {
                    JSONObject it = media.optJSONObject(i);
                    if (it == null) continue;
                    String b64 = it.optString("base64Data", "");
                    if (!b64.isEmpty()) {
                        ev.media.add(new MergedPoolStore.ExtractedMediaPayload(
                                it.optString("kind", "image"),
                                it.optString("fileName", ""),
                                it.optString("mimeType", ""),
                                b64));
                    }
                }
            }
            return ev;
        } catch (JSONException ignored) {
            return null;
        }
    }
}
