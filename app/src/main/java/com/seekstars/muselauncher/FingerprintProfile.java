package com.seekstars.muselauncher;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 每账号自洽浏览器/设备指纹引擎（纯 Java，100% 可 JVM 单元测试）：
 * - 基于每号持久化固定种子（fpSeed），从 16 台真实 Android 旗舰机型画像池中确定性映射出
 *   完全自洽的 UA + Client Hints (userAgentData) + GPU + 内存 + CPU 核心数；
 * - 生成在 DOCUMENT_START（字节 0）执行的防检测注入脚本：覆盖 Canvas 2D / WebAudio / WebGL /
 *   ClientRects 确定性微噪点、时区（Intl + Date.getTimezoneOffset 含夏令时）、语言（navigator.language(s)）、
 *   以及代理场景下的 WebRTC 内网 IP 防泄露；
 * - 同一账号重启前后指纹 100% 稳定，不同账号各自呈现独立真实设备特征。
 */
public final class FingerprintProfile {

    private static final Pattern CHROME_VER_PATTERN = Pattern.compile("Chrome/(\\d+)(?:\\.(\\d+\\.\\d+\\.\\d+))?");
    private static final SecureRandom RNG = new SecureRandom();

    public static final String[][] TIMEZONE_OPTIONS = new String[][]{
            {"", "跟随系统"},
            {"America/Los_Angeles", "美国西部 (Los Angeles)"},
            {"America/New_York", "美国东部 (New York)"},
            {"America/Chicago", "美国中部 (Chicago)"},
            {"Asia/Tokyo", "日本 (Tokyo)"},
            {"Asia/Singapore", "新加坡 (Singapore)"},
            {"Asia/Hong_Kong", "中国香港 (Hong Kong)"},
            {"Asia/Shanghai", "中国标准时间 (Shanghai)"},
            {"Europe/London", "英国 (London)"},
            {"Europe/Berlin", "德国 (Berlin)"},
            {"Australia/Sydney", "澳大利亚 (Sydney)"},
    };

    public static final String[][] LANGUAGE_OPTIONS = new String[][]{
            {"", "跟随系统"},
            {"en-US", "English (United States)"},
            {"en-GB", "English (United Kingdom)"},
            {"ja-JP", "日本語 (Japan)"},
            {"zh-CN", "简体中文 (China)"},
            {"zh-TW", "繁體中文 (Taiwan)"},
            {"ko-KR", "한국어 (Korea)"},
            {"de-DE", "Deutsch (Germany)"},
            {"fr-FR", "Français (France)"},
    };

    private static final class DeviceSpec {
        final String label;
        final String model;
        final String androidVersion;
        final String gpuVendor;
        final String gpuRenderer;
        final int deviceMemoryGb;
        final int hardwareConcurrency;

        DeviceSpec(String label, String model, String androidVersion,
                   String gpuVendor, String gpuRenderer, int deviceMemoryGb, int hardwareConcurrency) {
            this.label = label;
            this.model = model;
            this.androidVersion = androidVersion;
            this.gpuVendor = gpuVendor;
            this.gpuRenderer = gpuRenderer;
            this.deviceMemoryGb = deviceMemoryGb;
            this.hardwareConcurrency = hardwareConcurrency;
        }
    }

    private static final DeviceSpec[] DEVICE_POOL = new DeviceSpec[]{
            new DeviceSpec("Pixel 9 Pro", "Pixel 9 Pro", "15", "ARM", "Mali-G715", 8, 8),
            new DeviceSpec("Pixel 8 Pro", "Pixel 8 Pro", "14", "ARM", "Mali-G715", 8, 9),
            new DeviceSpec("Pixel 8a", "Pixel 8a", "14", "ARM", "Mali-G715", 8, 9),
            new DeviceSpec("Galaxy S24 Ultra", "SM-S928B", "14", "Qualcomm", "Adreno (TM) 750", 8, 8),
            new DeviceSpec("Galaxy S24", "SM-S921B", "14", "Qualcomm", "Adreno (TM) 750", 8, 8),
            new DeviceSpec("Galaxy S23 Ultra", "SM-S918B", "14", "Qualcomm", "Adreno (TM) 740", 8, 8),
            new DeviceSpec("OnePlus 12", "CPH2581", "14", "Qualcomm", "Adreno (TM) 750", 8, 8),
            new DeviceSpec("OnePlus 13", "CPH2653", "15", "Qualcomm", "Adreno (TM) 830", 8, 8),
            new DeviceSpec("Xiaomi 14", "23127PN0CG", "14", "Qualcomm", "Adreno (TM) 750", 8, 8),
            new DeviceSpec("Xiaomi 14 Ultra", "24030PN60G", "14", "Qualcomm", "Adreno (TM) 750", 8, 8),
            new DeviceSpec("Nothing Phone (2)", "A065", "14", "Qualcomm", "Adreno (TM) 730", 8, 8),
            new DeviceSpec("Sony Xperia 1 V", "XQ-DQ72", "14", "Qualcomm", "Adreno (TM) 740", 8, 8),
            new DeviceSpec("OPPO Find X7", "PHZ110", "14", "ARM", "Immortalis-G720 MC12", 8, 8),
            new DeviceSpec("vivo X100 Pro", "V2324A", "14", "ARM", "Immortalis-G720 MC12", 8, 8),
            new DeviceSpec("HONOR Magic6 Pro", "BVL-N49", "14", "Qualcomm", "Adreno (TM) 750", 8, 8),
            new DeviceSpec("ASUS Zenfone 11", "ASUS_AI2401_H", "14", "Qualcomm", "Adreno (TM) 750", 8, 8),
    };

    public final String seed;
    public final String deviceLabel;
    public final String model;
    public final String androidVersion;
    public final String chromeMajor;
    public final String chromeFull;
    public final String userAgent;
    public final String gpuVendor;
    public final String gpuRenderer;
    public final int deviceMemoryGb;
    public final int hardwareConcurrency;
    public final int canvasNoiseSeed;
    public final double audioNoiseBias;
    public final double rectJitterPx;
    public final String timezone;
    public final String language;
    public final boolean spoofDevice;

    private FingerprintProfile(String seed, DeviceSpec spec, String chromeMajor, String chromeFull,
                               int canvasNoiseSeed, double audioNoiseBias, double rectJitterPx,
                               String timezone, String language, boolean spoofDevice) {
        this.seed = seed;
        this.deviceLabel = spec.label;
        this.model = spec.model;
        this.androidVersion = spec.androidVersion;
        this.chromeMajor = chromeMajor;
        this.chromeFull = chromeFull;
        this.userAgent = "Mozilla/5.0 (Linux; Android " + spec.androidVersion + "; " + spec.model
                + ") AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + chromeFull + " Mobile Safari/537.36";
        this.gpuVendor = spec.gpuVendor;
        this.gpuRenderer = spec.gpuRenderer;
        this.deviceMemoryGb = spec.deviceMemoryGb;
        this.hardwareConcurrency = spec.hardwareConcurrency;
        this.canvasNoiseSeed = canvasNoiseSeed;
        this.audioNoiseBias = audioNoiseBias;
        this.rectJitterPx = rectJitterPx;
        this.timezone = timezone == null ? "" : timezone.trim();
        this.language = language == null ? "" : language.trim();
        this.spoofDevice = spoofDevice;
    }

    /** 生成新的 12 位随机十六进制设备种子。 */
    public static String generateSeed() {
        byte[] b = new byte[6];
        RNG.nextBytes(b);
        StringBuilder sb = new StringBuilder(12);
        for (byte v : b) {
            sb.append(String.format(Locale.ROOT, "%02x", v & 0xFF));
        }
        return sb.toString();
    }

    /** 从真实 WebView UA 中提取 Chrome 主版本号（确保伪装 UA 与底层 Chromium 版本一致）。 */
    public static String extractChromeMajor(String realUa) {
        if (realUa != null) {
            Matcher m = CHROME_VER_PATTERN.matcher(realUa);
            if (m.find()) {
                return m.group(1);
            }
        }
        return "131";
    }

    public static String extractChromeFull(String realUa) {
        if (realUa != null) {
            Matcher m = CHROME_VER_PATTERN.matcher(realUa);
            if (m.find()) {
                String maj = m.group(1);
                String rest = m.group(2);
                return rest != null ? (maj + "." + rest) : (maj + ".0.0.0");
            }
        }
        return "131.0.6778.200";
    }

    /** 按账号 ID + 持久化种子确定性生成自洽指纹画像。 */
    public static FingerprintProfile resolve(long accountId, String fpSeed, String realWebViewUa,
                                             String timezone, String language, boolean spoofDevice) {
        String effectiveSeed = (fpSeed != null && !fpSeed.trim().isEmpty())
                ? fpSeed.trim()
                : ("acct_" + accountId);
        byte[] hash = sha256("muse-fp-v1|" + effectiveSeed);
        int idx = (hash[0] & 0xFF) % DEVICE_POOL.length;
        DeviceSpec spec = DEVICE_POOL[idx];
        int canvasSeed = ((hash[1] & 0xFF) << 16) | ((hash[2] & 0xFF) << 8) | (hash[3] & 0xFF);
        int audioStep = 1 + ((hash[4] & 0xFF) % 9); // 1..9
        double audioBias = ((hash[5] & 1) == 0 ? 1.0 : -1.0) * audioStep * 1e-7;
        int rectStep = 1 + ((hash[6] & 0xFF) % 4); // 1..4
        double rectJitter = ((hash[7] & 1) == 0 ? 1.0 : -1.0) * rectStep * 0.0001;

        String major = extractChromeMajor(realWebViewUa);
        String full = extractChromeFull(realWebViewUa);
        return new FingerprintProfile(effectiveSeed, spec, major, full,
                canvasSeed, audioBias, rectJitter, timezone, language, spoofDevice);
    }

    public String summaryText() {
        String shortSeed = seed.length() > 8 ? seed.substring(0, 8) : seed;
        return deviceLabel + " · Android " + androidVersion + " · " + gpuRenderer + " · #" + shortSeed;
    }

    public static String labelForTimezone(String tz) {
        if (tz == null || tz.trim().isEmpty()) return "跟随系统";
        for (String[] opt : TIMEZONE_OPTIONS) {
            if (opt[0].equals(tz.trim())) return opt[1];
        }
        return tz.trim();
    }

    public static String labelForLanguage(String lang) {
        if (lang == null || lang.trim().isEmpty()) return "跟随系统";
        for (String[] opt : LANGUAGE_OPTIONS) {
            if (opt[0].equalsIgnoreCase(lang.trim())) return opt[1];
        }
        return lang.trim();
    }

    public String acceptLanguageHeader() {
        if (language.isEmpty()) return "";
        int dash = language.indexOf('-');
        if (dash > 0) {
            String base = language.substring(0, dash);
            return language + "," + base + ";q=0.9";
        }
        return language;
    }

    /**
     * 生成 DOCUMENT_START 早期注入脚本（在页面首个脚本运行前生效）：
     * - spoofDevice=true：注入自洽的 userAgentData / 硬件 / WebGL / Canvas / Audio / ClientRects / WebRTC 防泄露；
     * - timezone 非空：覆盖 Intl.DateTimeFormat().resolvedOptions().timeZone 与 Date.prototype.getTimezoneOffset（含 DST）；
     * - language 非空：覆盖 navigator.language 与 navigator.languages。
     */
    public static String buildDocumentStartScript(FingerprintProfile p, boolean blockWebRtcLeak) {
        if (p == null) return "";
        if (!p.spoofDevice && p.timezone.isEmpty() && p.language.isEmpty() && !blockWebRtcLeak) {
            return "";
        }
        StringBuilder js = new StringBuilder(4096);
        js.append("(function(){'use strict';")
                .append("if(window.__museFpApplied)return;window.__museFpApplied=true;")
                .append("var origToString=Function.prototype.toString;")
                .append("var nativeMap=new WeakMap();")
                .append("function markNative(fn,name){try{if(name)Object.defineProperty(fn,'name',{value:name,configurable:true});nativeMap.set(fn,'function '+(name||fn.name||'')+'() { [native code] }');}catch(e){}return fn;}")
                .append("try{var patchedTS=function toString(){return nativeMap.has(this)?nativeMap.get(this):origToString.call(this);};markNative(patchedTS,'toString');Function.prototype.toString=patchedTS;}catch(e){}")
                .append("function defProp(obj,prop,val){try{var g=markNative(function(){return val;},'get '+prop);Object.defineProperty(obj,prop,{get:g,configurable:true,enumerable:true});}catch(e){}}");

        if (p.spoofDevice) {
            js.append("defProp(navigator,'hardwareConcurrency',").append(p.hardwareConcurrency).append(");")
                    .append("defProp(navigator,'deviceMemory',").append(p.deviceMemoryGb).append(");")
                    .append("defProp(navigator,'maxTouchPoints',5);")
                    // userAgentData 与真实 Chromium 主版本 & UA 100% 自洽
                    .append("try{")
                    .append("var brands=[{brand:'Chromium',version:").append(jsStr(p.chromeMajor))
                    .append("},{brand:'Google Chrome',version:").append(jsStr(p.chromeMajor))
                    .append("},{brand:'Not?A_Brand',version:'99'}];")
                    .append("var fullList=[{brand:'Chromium',version:").append(jsStr(p.chromeFull))
                    .append("},{brand:'Google Chrome',version:").append(jsStr(p.chromeFull))
                    .append("},{brand:'Not?A_Brand',version:'99.0.0.0'}];")
                    .append("var uad={brands:brands,mobile:true,platform:'Android',")
                    .append("getHighEntropyValues:markNative(function(hints){return Promise.resolve({")
                    .append("brands:brands,mobile:true,platform:'Android',")
                    .append("platformVersion:").append(jsStr(p.androidVersion + ".0.0")).append(",")
                    .append("architecture:'arm',bitness:'64',")
                    .append("model:").append(jsStr(p.model)).append(",")
                    .append("uaFullVersion:").append(jsStr(p.chromeFull)).append(",")
                    .append("fullVersionList:fullList,wow64:false")
                    .append("});},'getHighEntropyValues'),")
                    .append("toJSON:markNative(function(){return {brands:brands,mobile:true,platform:'Android'};},'toJSON')};")
                    .append("defProp(navigator,'userAgentData',uad);")
                    .append("}catch(e){}")
                    // WebGL GPU 一致性覆盖
                    .append("try{")
                    .append("var gpuV=").append(jsStr(p.gpuVendor)).append(",gpuR=").append(jsStr(p.gpuRenderer)).append(";")
                    .append("function patchGl(proto){if(!proto||!proto.getParameter)return;")
                    .append("var orig=proto.getParameter;")
                    .append("proto.getParameter=markNative(function(param){")
                    .append("if(param===37445)return gpuV;if(param===37446)return gpuR;")
                    .append("return orig.apply(this,arguments);},'getParameter');}")
                    .append("if(typeof WebGLRenderingContext!=='undefined')patchGl(WebGLRenderingContext.prototype);")
                    .append("if(typeof WebGL2RenderingContext!=='undefined')patchGl(WebGL2RenderingContext.prototype);")
                    .append("}catch(e){}")
                    // Canvas 2D 确定性 1-LSB 微扰（人眼无感、哈希每号唯一且稳定）
                    .append("try{")
                    .append("var cSeed=").append(p.canvasNoiseSeed).append(";")
                    .append("function nudgeCanvas(c){try{if(!c||c.width<16||c.height<16)return;var ctx=c.getContext('2d');if(!ctx)return;")
                    .append("var px=(cSeed%Math.max(1,c.width-4))+2,py=((cSeed>>4)%Math.max(1,c.height-4))+2;")
                    .append("var img=ctx.getImageData(px,py,1,1);if(img&&img.data&&img.data[3]>0){")
                    .append("var ch=cSeed%3;img.data[ch]=img.data[ch]^1;ctx.putImageData(img,px,py);}}catch(e){}}")
                    .append("var origToDataURL=HTMLCanvasElement.prototype.toDataURL;")
                    .append("HTMLCanvasElement.prototype.toDataURL=markNative(function(){nudgeCanvas(this);return origToDataURL.apply(this,arguments);},'toDataURL');")
                    .append("var origToBlob=HTMLCanvasElement.prototype.toBlob;")
                    .append("if(origToBlob){HTMLCanvasElement.prototype.toBlob=markNative(function(){nudgeCanvas(this);return origToBlob.apply(this,arguments);},'toBlob');}")
                    .append("}catch(e){}")
                    // WebAudio 确定性微偏置
                    .append("try{")
                    .append("var aBias=").append(p.audioNoiseBias).append(";")
                    .append("if(typeof AudioBuffer!=='undefined'&&AudioBuffer.prototype.getChannelData){")
                    .append("var origGCD=AudioBuffer.prototype.getChannelData;")
                    .append("AudioBuffer.prototype.getChannelData=markNative(function(){")
                    .append("var arr=origGCD.apply(this,arguments);")
                    .append("if(arr&&arr.length>32&&!arr.__museN){try{arr.__museN=1;arr[17]+=aBias;arr[31]-=aBias;}catch(e){}}")
                    .append("return arr;},'getChannelData');}")
                    .append("}catch(e){}")
                    // ClientRects 亚像素确定性微偏移
                    .append("try{")
                    .append("var rJit=").append(p.rectJitterPx).append(";")
                    .append("var origRect=Element.prototype.getBoundingClientRect;")
                    .append("Element.prototype.getBoundingClientRect=markNative(function(){")
                    .append("var r=origRect.apply(this,arguments);")
                    .append("if(!r||r.width===0&&r.height===0)return r;")
                    .append("return new DOMRect(r.x,r.y,r.width+rJit,r.height);},'getBoundingClientRect');")
                    .append("}catch(e){}");
        }

        // 语言覆盖（navigator.language + navigator.languages）
        if (!p.language.isEmpty()) {
            int dash = p.language.indexOf('-');
            String base = dash > 0 ? p.language.substring(0, dash) : "";
            js.append("try{")
                    .append("var lang=").append(jsStr(p.language)).append(";")
                    .append("var langs=").append(base.isEmpty()
                            ? ("Object.freeze([" + jsStr(p.language) + "])")
                            : ("Object.freeze([" + jsStr(p.language) + "," + jsStr(base) + "])")).append(";")
                    .append("defProp(navigator,'language',lang);")
                    .append("defProp(navigator,'languages',langs);")
                    .append("}catch(e){}");
        }

        // 时区覆盖（Intl.DateTimeFormat + Date.prototype.getTimezoneOffset，基于目标 IANA 时区精确计算含夏令时）
        if (!p.timezone.isEmpty()) {
            js.append("try{")
                    .append("var targetTz=").append(jsStr(p.timezone)).append(";")
                    .append("var OrigDTF=Intl.DateTimeFormat;")
                    .append("function tzOffsetMinutes(d){try{")
                    .append("var fmt=new OrigDTF('en-US',{timeZone:targetTz,hour12:false,year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit'});")
                    .append("var parts=fmt.formatToParts(d);var m={};for(var i=0;i<parts.length;i++)m[parts[i].type]=parts[i].value;")
                    .append("var asUtc=Date.UTC(+m.year,+m.month-1,+m.day,+(m.hour==='24'?0:m.hour),+m.minute,+m.second);")
                    .append("return Math.round((d.getTime()-asUtc)/60000);")
                    .append("}catch(e){return 0;}}")
                    .append("var origResolved=OrigDTF.prototype.resolvedOptions;")
                    .append("OrigDTF.prototype.resolvedOptions=markNative(function(){")
                    .append("var o=origResolved.apply(this,arguments);")
                    .append("try{if(o&&!this.__explicitTz)o.timeZone=targetTz;}catch(e){}")
                    .append("return o;},'resolvedOptions');")
                    .append("var WrappedDTF=markNative(function DateTimeFormat(locales,options){")
                    .append("var opts=options?Object.assign({},options):{};")
                    .append("var hadTz=!!opts.timeZone;")
                    .append("if(!hadTz)opts.timeZone=targetTz;")
                    .append("var inst=new OrigDTF(locales,opts);")
                    .append("try{inst.__explicitTz=hadTz;}catch(e){}")
                    .append("return inst;},'DateTimeFormat');")
                    .append("WrappedDTF.prototype=OrigDTF.prototype;")
                    .append("WrappedDTF.supportedLocalesOf=OrigDTF.supportedLocalesOf;")
                    .append("Intl.DateTimeFormat=WrappedDTF;")
                    .append("Date.prototype.getTimezoneOffset=markNative(function(){return tzOffsetMinutes(this);},'getTimezoneOffset');")
                    .append("}catch(e){}");
        }

        // 代理模式下 WebRTC 防本地 IP 泄露
        if (blockWebRtcLeak) {
            js.append("try{")
                    .append("var OrigPC=window.RTCPeerConnection||window.webkitRTCPeerConnection;")
                    .append("if(OrigPC){")
                    .append("var PatchedPC=markNative(function RTCPeerConnection(cfg,constraints){")
                    .append("var c=cfg?Object.assign({},cfg):{};c.iceTransportPolicy='relay';")
                    .append("return new OrigPC(c,constraints);},'RTCPeerConnection');")
                    .append("PatchedPC.prototype=OrigPC.prototype;")
                    .append("window.RTCPeerConnection=PatchedPC;")
                    .append("if(window.webkitRTCPeerConnection)window.webkitRTCPeerConnection=PatchedPC;")
                    .append("}}catch(e){}");
        }

        js.append("})();");
        return js.toString();
    }

    private static byte[] sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            byte[] out = new byte[16];
            int h = input.hashCode();
            for (int i = 0; i < out.length; i++) {
                out[i] = (byte) ((h >> (i % 4) * 8) ^ (i * 31));
            }
            return out;
        }
    }

    private static String jsStr(String s) {
        if (s == null) return "''";
        StringBuilder sb = new StringBuilder(s.length() + 4);
        sb.append('\'');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == '\'') sb.append('\\');
            sb.append(c);
        }
        sb.append('\'');
        return sb.toString();
    }
}
