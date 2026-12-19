package com.seekstars.muselauncher;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 每账号自洽浏览器/设备指纹引擎（纯 Java，100% 可 JVM 单元测试）：
 * - 遵循 Chrome 110+ UA-Reduction（Android 10; K + MAJOR.0.0.0），并用真实 Chromium 11 字符表 +
 *   6 种排列顺序算法动态生成 GREASE Brand 与排序；
 * - Android 端 architecture / bitness 按真实移动 Chrome 规范置空（""），HTTP Sec-CH-UA* 与 JS
 *   NavigatorUAData 原型完全一致，不往实例挂自有属性；
 * - 按真机 GPU 芯片系（Qualcomm / ARM）过滤同系常规直板旗舰机型池（无折叠屏），杜绝型号与 GPU 冲突；
 * - Date 全链条时区一致（含多参构造器、本地 ISO 字符串、全部 get* / set* / getYear / toString / Invalid Date NaN）；
 * - Intl 全链条语言一致（DateTimeFormat / NumberFormat / Collator / PluralRules / RelativeTimeFormat /
 *   ListFormat / DisplayNames / Segmenter / Number.toLocaleString / String.localeCompare，含空数组 [] 处理）；
 * - Canvas 2D 仅对非纯色边缘像素做离屏非破坏微扰，杜绝纯色测假与 alpha premultiply 偏差；
 * - WebAudio 仅在非零样本实际修改后标记、copyFromChannel 保留原生异常堆栈、同步覆盖 AnalyserNode；
 * - BatteryManager 保持真实实例并在原型上覆盖确定性变化电量；
 * - 同步覆盖同源动态 about:blank/srcdoc iframe 与 Blob Classic Worker；
 * - 零 window 可枚举属性、零 window Symbol 泄露。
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

    public static final class BrandEntry {
        public final String brand;
        public final String majorVersion;
        public final String fullVersion;

        public BrandEntry(String brand, String majorVersion, String fullVersion) {
            this.brand = brand;
            this.majorVersion = majorVersion;
            this.fullVersion = fullVersion;
        }
    }

    public static final class DeviceSpec {
        public final String brand;
        public final String label;
        public final String model;
        public final String androidVersion;
        public final String gpuFamily; // "qualcomm" or "arm"

        public DeviceSpec(String brand, String label, String model, String androidVersion, String gpuFamily) {
            this.brand = brand;
            this.label = label;
            this.model = model;
            this.androidVersion = androidVersion;
            this.gpuFamily = gpuFamily;
        }
    }

    /** 72 台真实常规直板 Android 机型池（覆盖 OPPO / realme / vivo / iQOO / 一加 / 小米 / 三星 / Pixel 等，不含折叠屏） */
    private static final DeviceSpec[] DEVICE_POOL = new DeviceSpec[]{
            // OPPO（11 台：高通 + 天玑/ARM）
            new DeviceSpec("OPPO", "OPPO Find X8 Ultra", "PKJ110", "15", "qualcomm"),
            new DeviceSpec("OPPO", "OPPO Find X8 Pro", "PKC110", "15", "arm"),
            new DeviceSpec("OPPO", "OPPO Find X8", "PKB110", "15", "arm"),
            new DeviceSpec("OPPO", "OPPO Find X7 Ultra", "PHY110", "14", "qualcomm"),
            new DeviceSpec("OPPO", "OPPO Find X7", "PHZ110", "14", "arm"),
            new DeviceSpec("OPPO", "OPPO Find X6 Pro", "PGEM10", "14", "qualcomm"),
            new DeviceSpec("OPPO", "OPPO Find X6", "PGFM10", "14", "arm"),
            new DeviceSpec("OPPO", "OPPO Reno13 Pro", "PKK110", "15", "arm"),
            new DeviceSpec("OPPO", "OPPO Reno12 Pro", "PJV110", "14", "arm"),
            new DeviceSpec("OPPO", "OPPO Reno11 Pro", "PJJ110", "14", "qualcomm"),
            new DeviceSpec("OPPO", "OPPO K12", "PJR110", "14", "qualcomm"),
            // realme（10 台：高通 + 天玑/ARM）
            new DeviceSpec("realme", "realme GT7 Pro", "RMX5010", "15", "qualcomm"),
            new DeviceSpec("realme", "realme GT6", "RMX3800", "14", "qualcomm"),
            new DeviceSpec("realme", "realme GT5 Pro", "RMX3888", "14", "qualcomm"),
            new DeviceSpec("realme", "realme GT5", "RMX3708", "14", "qualcomm"),
            new DeviceSpec("realme", "realme GT Neo6", "RMX3852", "14", "qualcomm"),
            new DeviceSpec("realme", "realme GT Neo6 SE", "RMX3850", "14", "qualcomm"),
            new DeviceSpec("realme", "realme GT Neo5", "RMX3706", "14", "qualcomm"),
            new DeviceSpec("realme", "realme Neo7", "RMX5060", "15", "arm"),
            new DeviceSpec("realme", "realme 13 Pro+", "RMX3921", "14", "qualcomm"),
            new DeviceSpec("realme", "realme 12 Pro+", "RMX3840", "14", "qualcomm"),
            // vivo（11 台：高通 + 天玑/ARM）
            new DeviceSpec("vivo", "vivo X200 Pro", "V2405A", "15", "arm"),
            new DeviceSpec("vivo", "vivo X200", "V2415A", "15", "arm"),
            new DeviceSpec("vivo", "vivo X200 Pro mini", "V2419A", "15", "arm"),
            new DeviceSpec("vivo", "vivo X100 Ultra", "V2366GA", "14", "qualcomm"),
            new DeviceSpec("vivo", "vivo X100 Pro", "V2324A", "14", "arm"),
            new DeviceSpec("vivo", "vivo X100", "V2309A", "14", "arm"),
            new DeviceSpec("vivo", "vivo X100s", "V2359A", "14", "arm"),
            new DeviceSpec("vivo", "vivo X90 Pro+", "V2227A", "14", "qualcomm"),
            new DeviceSpec("vivo", "vivo X90", "V2241A", "14", "arm"),
            new DeviceSpec("vivo", "vivo S19 Pro", "V2362A", "14", "arm"),
            new DeviceSpec("vivo", "vivo S18", "V2323A", "14", "qualcomm"),
            // iQOO（7 台：高通 + 天玑/ARM）
            new DeviceSpec("iQOO", "iQOO 13", "V2408A", "15", "qualcomm"),
            new DeviceSpec("iQOO", "iQOO 12 Pro", "V2329A", "14", "qualcomm"),
            new DeviceSpec("iQOO", "iQOO 12", "V2307A", "14", "qualcomm"),
            new DeviceSpec("iQOO", "iQOO Neo9S Pro+", "V2403A", "14", "qualcomm"),
            new DeviceSpec("iQOO", "iQOO Neo9S Pro", "V2339FA", "14", "arm"),
            new DeviceSpec("iQOO", "iQOO Neo9", "V2338A", "14", "qualcomm"),
            new DeviceSpec("iQOO", "iQOO Z9 Turbo", "V2352A", "14", "qualcomm"),
            // OnePlus（5 台）
            new DeviceSpec("OnePlus", "OnePlus 13", "CPH2653", "15", "qualcomm"),
            new DeviceSpec("OnePlus", "OnePlus 12", "CPH2581", "14", "qualcomm"),
            new DeviceSpec("OnePlus", "OnePlus 12R", "CPH2609", "14", "qualcomm"),
            new DeviceSpec("OnePlus", "OnePlus Ace 3 Pro", "PJX110", "14", "qualcomm"),
            new DeviceSpec("OnePlus", "OnePlus Ace 3V", "PJF110", "14", "qualcomm"),
            // Xiaomi / Redmi（9 台）
            new DeviceSpec("Xiaomi", "Xiaomi 15 Pro", "24101PNB7C", "15", "qualcomm"),
            new DeviceSpec("Xiaomi", "Xiaomi 15", "24129PN74C", "15", "qualcomm"),
            new DeviceSpec("Xiaomi", "Xiaomi 14 Ultra", "24030PN60G", "14", "qualcomm"),
            new DeviceSpec("Xiaomi", "Xiaomi 14", "23127PN0CG", "14", "qualcomm"),
            new DeviceSpec("Xiaomi", "Xiaomi 14T Pro", "2407FPN8EG", "14", "arm"),
            new DeviceSpec("Xiaomi", "Xiaomi 13 Pro", "2210132G", "14", "qualcomm"),
            new DeviceSpec("Redmi", "Redmi K80 Pro", "24122RKC7C", "15", "qualcomm"),
            new DeviceSpec("Redmi", "Redmi K70 Pro", "23117RK66C", "14", "qualcomm"),
            new DeviceSpec("Redmi", "Redmi Turbo 3", "24069RA21C", "14", "qualcomm"),
            // Samsung（5 台）
            new DeviceSpec("Samsung", "Galaxy S24 Ultra", "SM-S928U", "14", "qualcomm"),
            new DeviceSpec("Samsung", "Galaxy S24+", "SM-S926U", "14", "qualcomm"),
            new DeviceSpec("Samsung", "Galaxy S24", "SM-S921U", "14", "qualcomm"),
            new DeviceSpec("Samsung", "Galaxy S23 Ultra", "SM-S918U", "14", "qualcomm"),
            new DeviceSpec("Samsung", "Galaxy S23", "SM-S911U", "14", "qualcomm"),
            // Google Pixel（8 台）
            new DeviceSpec("Google", "Pixel 9 Pro XL", "Pixel 9 Pro XL", "15", "arm"),
            new DeviceSpec("Google", "Pixel 9 Pro", "Pixel 9 Pro", "15", "arm"),
            new DeviceSpec("Google", "Pixel 9", "Pixel 9", "15", "arm"),
            new DeviceSpec("Google", "Pixel 8 Pro", "Pixel 8 Pro", "14", "arm"),
            new DeviceSpec("Google", "Pixel 8", "Pixel 8", "14", "arm"),
            new DeviceSpec("Google", "Pixel 8a", "Pixel 8a", "14", "arm"),
            new DeviceSpec("Google", "Pixel 7 Pro", "Pixel 7 Pro", "14", "arm"),
            new DeviceSpec("Google", "Pixel 7", "Pixel 7", "14", "arm"),
            // HONOR / Sony / Nothing / ASUS / Motorola / Meizu（6 台）
            new DeviceSpec("HONOR", "HONOR Magic6 Pro", "BVL-N49", "14", "qualcomm"),
            new DeviceSpec("Sony", "Sony Xperia 1 VI", "XQ-EC72", "14", "qualcomm"),
            new DeviceSpec("Nothing", "Nothing Phone (2)", "A065", "14", "qualcomm"),
            new DeviceSpec("ASUS", "ASUS Zenfone 11 Ultra", "ASUS_AI2401_H", "14", "qualcomm"),
            new DeviceSpec("Motorola", "Motorola Edge 50 Ultra", "XT2401-1", "14", "qualcomm"),
            new DeviceSpec("Meizu", "Meizu 21 Pro", "M481Q", "14", "qualcomm"),
    };

    public static List<DeviceSpec> allDeviceSpecs() {
        List<DeviceSpec> out = new ArrayList<>(DEVICE_POOL.length);
        for (DeviceSpec d : DEVICE_POOL) out.add(d);
        return out;
    }

    public static DeviceSpec findDeviceSpec(String modelOrLabel) {
        if (modelOrLabel == null) return null;
        String key = modelOrLabel.trim();
        if (key.isEmpty()) return null;
        for (DeviceSpec d : DEVICE_POOL) {
            if (d.model.equalsIgnoreCase(key)) return d;
        }
        for (DeviceSpec d : DEVICE_POOL) {
            if (d.label.equalsIgnoreCase(key)) return d;
        }
        return null;
    }

    public static String labelForDeviceModel(String model) {
        if (model == null || model.trim().isEmpty()) return "自动按种子分配";
        DeviceSpec spec = findDeviceSpec(model);
        if (spec != null) {
            return spec.label.equals(spec.model)
                    ? spec.label
                    : (spec.label + " (" + spec.model + ")");
        }
        return model.trim();
    }

    /** Chromium 官方 user_agent_utils.cc GREASE 11 字符表、3 版本表、6 排列顺序表 */
    private static final String[] GREASE_CHARS = new String[]{
            " ", "(", ":", "-", ".", "/", ")", ";", "=", "?", "_"
    };
    private static final String[] GREASE_VERSIONS = new String[]{"8", "99", "24"};
    private static final int[][] GREASE_ORDERS = new int[][]{
            {0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}
    };

    public final String seed;
    public final String deviceLabel;
    public final String model;
    public final String androidVersion;
    public final String chromeMajor;
    public final String chromeFull;
    public final String greaseBrand;
    public final String greaseVersion;
    /** 严格按 Chromium GREASE 排列顺序生成的 3 个 BrandEntry（供 HTTP Sec-CH-UA 与 JS 共用） */
    public final List<BrandEntry> orderedBrands;
    /** 遵循 Chrome 110+ UA-Reduction 规范的缩减版 UA */
    public final String userAgent;
    public final int canvasNoiseSeed;
    public final double audioNoiseBias;
    public final double batteryLevel;
    public final boolean batteryCharging;
    public final int batteryDurationSec;
    public final String timezone;
    public final String language;
    public final boolean spoofDevice;

    private FingerprintProfile(String seed, DeviceSpec spec, String chromeMajor, String chromeFull,
                               String greaseBrand, String greaseVersion, List<BrandEntry> orderedBrands,
                               int canvasNoiseSeed, double audioNoiseBias,
                               double batteryLevel, boolean batteryCharging, int batteryDurationSec,
                               String timezone, String language, boolean spoofDevice) {
        this.seed = seed;
        this.deviceLabel = spec.label;
        this.model = spec.model;
        this.androidVersion = spec.androidVersion;
        this.chromeMajor = chromeMajor;
        this.chromeFull = chromeFull;
        this.greaseBrand = greaseBrand;
        this.greaseVersion = greaseVersion;
        this.orderedBrands = orderedBrands;
        this.userAgent = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/"
                + chromeMajor + ".0.0.0 Mobile Safari/537.36";
        this.canvasNoiseSeed = canvasNoiseSeed;
        this.audioNoiseBias = audioNoiseBias;
        this.batteryLevel = batteryLevel;
        this.batteryCharging = batteryCharging;
        this.batteryDurationSec = batteryDurationSec;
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

    /** 推断当前 Android 真机 GPU 芯片系（"qualcomm" / "arm" / ""），用于从同芯片系池选型。 */
    public static String detectHostGpuFamily(String hardwareHint) {
        if (hardwareHint == null || hardwareHint.trim().isEmpty()) return "";
        String lower = hardwareHint.toLowerCase(Locale.ROOT);
        if (lower.contains("qcom") || lower.contains("qualcomm") || lower.contains("snapdragon")
                || lower.contains("adreno") || lower.contains("taro") || lower.contains("kalama")
                || lower.contains("pineapple") || lower.contains("sun") || lower.contains("lahaina")) {
            return "qualcomm";
        }
        if (lower.contains("mt") || lower.contains("mediatek") || lower.contains("dimensity")
                || lower.contains("exynos") || lower.contains("tensor") || lower.contains("mali")
                || lower.contains("kirin") || lower.contains("gs201") || lower.contains("zuma")
                || lower.contains("shiba") || lower.contains("husky") || lower.contains("akita")
                || lower.contains("tokay") || lower.contains("caiman") || lower.contains("komodo")
                || lower.contains("comet") || lower.contains("ripcurrent") || lower.contains("pantah")
                || lower.contains("cheetah") || lower.contains("panther") || lower.contains("lynx")
                || lower.contains("oriole") || lower.contains("raven") || lower.contains("bluejay")
                || lower.contains("slider")) {
            return "arm";
        }
        return "";
    }

    /** 按真实 Chromium user_agent_utils.cc 算法计算 GREASE Brand 与 3 项排列顺序。 */
    public static List<BrandEntry> buildChromiumBrands(String chromeMajor, String chromeFull) {
        int seed = 131;
        try {
            seed = Math.abs(Integer.parseInt(chromeMajor));
        } catch (NumberFormatException ignored) {
        }
        String gBrand = "Not" + GREASE_CHARS[seed % GREASE_CHARS.length]
                + "A" + GREASE_CHARS[(seed + 1) % GREASE_CHARS.length] + "Brand";
        String gVer = GREASE_VERSIONS[seed % GREASE_VERSIONS.length];

        BrandEntry[] base = new BrandEntry[]{
                new BrandEntry(gBrand, gVer, gVer + ".0.0.0"),
                new BrandEntry("Chromium", chromeMajor, chromeFull),
                new BrandEntry("Google Chrome", chromeMajor, chromeFull),
        };
        int[] order = GREASE_ORDERS[seed % GREASE_ORDERS.length];
        List<BrandEntry> out = new ArrayList<>(3);
        for (int pos : order) {
            out.add(base[pos]);
        }
        return out;
    }

    public static FingerprintProfile resolve(long accountId, String fpSeed, String realWebViewUa,
                                             String timezone, String language, boolean spoofDevice) {
        return resolve(accountId, fpSeed, realWebViewUa, timezone, language, spoofDevice, "", "");
    }

    public static FingerprintProfile resolve(long accountId, String fpSeed, String realWebViewUa,
                                             String timezone, String language, boolean spoofDevice,
                                             String hostGpuFamily) {
        return resolve(accountId, fpSeed, realWebViewUa, timezone, language, spoofDevice, hostGpuFamily, "");
    }

    /**
     * 按账号 ID + 持久化种子 + 真机芯片系 + 可选手动指定机型生成自洽指纹画像：
     * - 若账号已手动选定 preferredDeviceModel，优先按 model 精确锁定（版本升级/覆盖安装扩容机型池时永不漂移）；
     * - 若未指定，则按 fpSeed 在同 GPU 芯片系池中确定性分配。
     */
    public static FingerprintProfile resolve(long accountId, String fpSeed, String realWebViewUa,
                                             String timezone, String language, boolean spoofDevice,
                                             String hostGpuFamily, String preferredDeviceModel) {
        String effectiveSeed = (fpSeed != null && !fpSeed.trim().isEmpty())
                ? fpSeed.trim()
                : ("acct_" + accountId);
        byte[] hash = sha256("muse-fp-v3|" + effectiveSeed);

        DeviceSpec spec = null;
        String trimmedModel = preferredDeviceModel == null ? "" : preferredDeviceModel.trim();
        if (!trimmedModel.isEmpty()) {
            spec = findDeviceSpec(trimmedModel);
            if (spec == null) {
                spec = new DeviceSpec("Custom", trimmedModel, trimmedModel, "14",
                        hostGpuFamily == null ? "" : hostGpuFamily);
            }
        }
        if (spec == null) {
            List<DeviceSpec> pool = new ArrayList<>();
            if (hostGpuFamily != null && !hostGpuFamily.isEmpty()) {
                for (DeviceSpec d : DEVICE_POOL) {
                    if (hostGpuFamily.equals(d.gpuFamily)) pool.add(d);
                }
            }
            if (pool.isEmpty()) {
                for (DeviceSpec d : DEVICE_POOL) pool.add(d);
            }
            spec = pool.get((hash[0] & 0xFF) % pool.size());
        }

        int canvasSeed = ((hash[1] & 0xFF) << 16) | ((hash[2] & 0xFF) << 8) | (hash[3] & 0xFF);
        int audioStep = 1 + ((hash[4] & 0xFF) % 9); // 1..9
        double audioBias = ((hash[5] & 1) == 0 ? 1.0 : -1.0) * audioStep * 1e-6;
        double battery = (38 + ((hash[6] & 0xFF) % 59)) / 100.0; // 0.38..0.96
        boolean charging = (hash[7] & 3) == 0; // ~25% 处于充电态
        int durationSec = charging
                ? (900 + ((hash[8] & 0xFF) * 19))   // 15m..1.5h 充满
                : (5400 + ((hash[8] & 0xFF) * 73)); // 1.5h..6.6h 续航

        String major = extractChromeMajor(realWebViewUa);
        String full = extractChromeFull(realWebViewUa);
        List<BrandEntry> brands = buildChromiumBrands(major, full);
        String gBrand = brands.get(0).brand;
        String gVer = brands.get(0).majorVersion;
        for (BrandEntry be : brands) {
            if (!"Chromium".equals(be.brand) && !"Google Chrome".equals(be.brand)) {
                gBrand = be.brand;
                gVer = be.majorVersion;
                break;
            }
        }
        return new FingerprintProfile(effectiveSeed, spec, major, full, gBrand, gVer, brands,
                canvasSeed, audioBias, battery, charging, durationSec, timezone, language, spoofDevice);
    }

    public String summaryText() {
        String shortSeed = seed.length() > 8 ? seed.substring(0, 8) : seed;
        return deviceLabel + " · Android " + androidVersion + " · #" + shortSeed;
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

    public static String formatAcceptLanguage(String lang) {
        if (lang == null) return "";
        String trimmed = lang.trim();
        if (trimmed.isEmpty()) return "";
        // 幂等保护：若已格式化（含逗号或分号权重），直接原样返回防止二次调用产生重复 q=0.9
        if (trimmed.indexOf(',') >= 0 || trimmed.indexOf(';') >= 0) {
            return trimmed;
        }
        int dash = trimmed.indexOf('-');
        if (dash > 0) {
            return trimmed + "," + trimmed.substring(0, dash) + ";q=0.9";
        }
        return trimmed;
    }

    public String acceptLanguageHeader() {
        return formatAcceptLanguage(language);
    }

    public static String buildDocumentStartScript(FingerprintProfile p, boolean blockWebRtcLeak) {
        return buildDocumentStartScript(p, blockWebRtcLeak, 0, "", "", false);
    }

    public static String buildDocumentStartScript(FingerprintProfile p, boolean blockWebRtcLeak,
                                                  int localTurnPort, String localTurnUser, String localTurnPass) {
        return buildDocumentStartScript(p, blockWebRtcLeak, localTurnPort, localTurnUser, localTurnPass, false);
    }

    /**
     * 生成 DOCUMENT_START 早期注入脚本：
     * - 封装为可复用的 applyToWindow(win)，同时自动同步覆盖动态创建的同源 about:blank/srcdoc iframe
     *   以及 Blob Classic/Module Worker；
     * - 当 localTurnPort > 0 时，为 muse.ai 语音电话注入本地 127.0.0.1 TCP TURN（经 sing-box 真 UDP 转发），
     *   并同步在 getConfiguration() 与 getStats() 中脱敏隐藏 127.0.0.1 凭证；
     * - 当 hasPlainHttpProxy 为 true（纯 HTTP/HTTPS 代理无 SOCKS5 UDP）时，muse.ai 同步 fail-closed 置空外部 iceServers，
     *   防止 turns:?transport=udp 或直连 TCP 绕过 HTTP 代理泄露真实 IP；
     * - 零 window 私有属性、零 window Symbol 泄露（全闭包 WeakSet 跟踪）。
     */
    public static String buildDocumentStartScript(FingerprintProfile p, boolean blockWebRtcLeak,
                                                  int localTurnPort, String localTurnUser, String localTurnPass,
                                                  boolean hasPlainHttpProxy) {
        if (p == null) return "";
        if (!p.spoofDevice && p.timezone.isEmpty() && p.language.isEmpty()
                && !blockWebRtcLeak && localTurnPort <= 0 && !hasPlainHttpProxy) {
            return "";
        }
        String brandsJson = buildBrandsArrayJs(p.orderedBrands, false);
        String fullBrandsJson = buildBrandsArrayJs(p.orderedBrands, true);

        StringBuilder js = new StringBuilder(10240);
        js.append("(function(){'use strict';")
                .append("var PATCHED_WINS=new WeakSet();")
                .append("var NATIVE_MAP=new WeakMap();")
                .append("var CFG={")
                .append("spoof:").append(p.spoofDevice).append(",")
                .append("brands:").append(brandsJson).append(",")
                .append("fullList:").append(fullBrandsJson).append(",")
                .append("model:").append(jsStr(p.model)).append(",")
                .append("pv:").append(jsStr(p.androidVersion + ".0.0")).append(",")
                .append("uaFull:").append(jsStr(p.chromeFull)).append(",")
                .append("cSeed:").append(p.canvasNoiseSeed).append(",")
                .append("aBias:").append(p.audioNoiseBias).append(",")
                .append("batL:").append(p.batteryLevel).append(",")
                .append("batC:").append(p.batteryCharging).append(",")
                .append("batD:").append(p.batteryDurationSec).append(",")
                .append("tz:").append(jsStr(p.timezone)).append(",")
                .append("lang:").append(jsStr(p.language)).append(",")
                .append("rtc:").append(blockWebRtcLeak).append(",")
                .append("httpProxy:").append(hasPlainHttpProxy).append(",")
                .append("turnPort:").append(Math.max(0, localTurnPort)).append(",")
                .append("turnUser:").append(jsStr(localTurnUser == null ? "" : localTurnUser)).append(",")
                .append("turnPass:").append(jsStr(localTurnPass == null ? "" : localTurnPass))
                .append("};")
                // 可复用的核心作用域补丁（Window 与 Worker 通用部分 + Window 专属部分）
                .append("function applyToScope(G,isWorker){")
                .append("if(!G||PATCHED_WINS.has(G))return;PATCHED_WINS.add(G);")
                .append("function markNative(fn,name,len){try{")
                .append("if(typeof name==='string')Object.defineProperty(fn,'name',{value:name,configurable:true});")
                .append("if(typeof len==='number')Object.defineProperty(fn,'length',{value:len,configurable:true});")
                .append("NATIVE_MAP.set(fn,'function '+(name||'')+'() { [native code] }');")
                .append("}catch(e){}return fn;}")
                .append("function makeMethod(name,len,impl){var o={[name](...a){return impl.apply(this,a);}};return markNative(o[name],name,len);}")
                .append("function patchFuncProto(FP){try{if(!FP||PATCHED_WINS.has(FP))return;PATCHED_WINS.add(FP);var oTS=FP.toString;FP.toString=makeMethod('toString',0,function(){return NATIVE_MAP.has(this)?NATIVE_MAP.get(this):oTS.call(this);});}catch(e){}}")
                .append("patchFuncProto(G.Function&&G.Function.prototype);")
                .append("patchFuncProto(Object.getPrototypeOf(markNative));")
                .append("function defProtoGetter(proto,prop,impl){try{if(!proto)return;var g=makeMethod('get '+prop,0,impl);Object.defineProperty(proto,prop,{get:g,set:undefined,configurable:true,enumerable:true});}catch(e){}}")
                .append("var navCtor=G.Navigator||G.WorkerNavigator;")
                .append("var navProto=(navCtor&&navCtor.prototype)||(G.navigator&&Object.getPrototypeOf(G.navigator));")
                .append("function checkNav(self){if(navCtor&&!(self instanceof navCtor))throw new G.TypeError('Illegal invocation');}")

                // 1. NavigatorUAData：直接劫持 NavigatorUAData.prototype，绝不替换假对象、实例零自有属性，Android 架构/位数按规范置空
                .append("if(CFG.spoof){")
                .append("try{")
                .append("var frozenBrands=Object.freeze(CFG.brands.map(function(b){return Object.freeze({brand:b.brand,version:b.version});}));")
                .append("var frozenFull=Object.freeze(CFG.fullList.map(function(b){return Object.freeze({brand:b.brand,version:b.version});}));")
                .append("var highAll={architecture:'',bitness:'',model:CFG.model,platformVersion:CFG.pv,uaFullVersion:CFG.uaFull,fullVersionList:frozenFull,wow64:false,formFactors:['Mobile']};")
                .append("var uadCtor=G.NavigatorUAData;")
                .append("var uadProto=uadCtor&&uadCtor.prototype;")
                .append("if(uadProto){")
                .append("function checkUad(self){if(uadCtor&&!(self instanceof uadCtor))throw new G.TypeError('Illegal invocation');}")
                .append("defProtoGetter(uadProto,'brands',function(){checkUad(this);return frozenBrands;});")
                .append("defProtoGetter(uadProto,'mobile',function(){checkUad(this);return true;});")
                .append("defProtoGetter(uadProto,'platform',function(){checkUad(this);return 'Android';});")
                .append("Object.defineProperty(uadProto,'getHighEntropyValues',{value:makeMethod('getHighEntropyValues',1,function(hints){checkUad(this);var out={brands:frozenBrands,mobile:true,platform:'Android'};if(Array.isArray(hints)){for(var i=0;i<hints.length;i++){var k=hints[i];if(Object.prototype.hasOwnProperty.call(highAll,k))out[k]=highAll[k];}}return G.Promise.resolve(out);}),configurable:true,enumerable:true,writable:true});")
                .append("Object.defineProperty(uadProto,'toJSON',{value:makeMethod('toJSON',0,function(){checkUad(this);return {brands:frozenBrands,mobile:true,platform:'Android'};}),configurable:true,enumerable:true,writable:true});")
                .append("}}catch(e){}")

                // 2. Canvas 2D + OffscreenCanvas（Window 与 Worker 通用）：固定 24 候选点无 hits 状态依赖，裁剪与全图 100% 比特一致，纯色画布 0 改动；上限收紧至 512 避免大图回读掉帧
                .append("var cSeed=CFG.cSeed;")
                .append("function applyEdgeNoise(img,ox,oy,fullW,fullH){")
                .append("if(!img||!img.data||fullW<16||fullH<16||fullW>512||fullH>512)return;")
                .append("var d=img.data,w=img.width,h=img.height,ch=cSeed%3,seen=Object.create(null),mods=[];")
                .append("for(var k=0;k<24;k++){")
                .append("var gx=(((cSeed+k*7919)>>>0)%Math.max(1,fullW-2))+1;")
                .append("var gy=(((cSeed*31+k*6271)>>>0)%Math.max(1,fullH-2))+1;")
                .append("var key=gx+','+gy;if(seen[key])continue;seen[key]=1;")
                .append("var lx=gx-ox,ly=gy-oy;")
                .append("if(lx<1||lx>=w||ly<0||ly>=h)continue;")
                .append("var idx=(ly*w+lx)*4,a=d[idx+3];")
                .append("if(a<=16)continue;")
                .append("var nIdx=(ly*w+lx-1)*4;")
                .append("var isEdge=(a<248)||(d[idx]!==d[nIdx]||d[idx+1]!==d[nIdx+1]||d[idx+2]!==d[nIdx+2]||d[idx+3]!==d[nIdx+3]);")
                .append("if(isEdge)mods.push(idx+ch);}")
                .append("for(var m=0;m<mods.length;m++)d[mods[m]]=d[mods[m]]^1;}")
                // OffscreenCanvas（Window 与 Worker 均生效）
                .append("try{")
                .append("var off2d=new WeakSet();")
                .append("var origOffCtx=G.OffscreenCanvas&&G.OffscreenCanvas.prototype.getContext;")
                .append("var origOffImg=G.OffscreenCanvasRenderingContext2D&&G.OffscreenCanvasRenderingContext2D.prototype.getImageData;")
                .append("if(origOffCtx&&origOffImg){")
                .append("G.OffscreenCanvas.prototype.getContext=makeMethod('getContext',1,function(type){var ctx=origOffCtx.apply(this,arguments);if(ctx&&type==='2d')off2d.add(this);return ctx;});")
                .append("G.OffscreenCanvasRenderingContext2D.prototype.getImageData=makeMethod('getImageData',4,function(sx,sy,sw,sh){")
                .append("var img=origOffImg.apply(this,arguments);")
                .append("try{var cv=this&&this.canvas;if(cv&&off2d.has(cv)&&cv.width<=512&&cv.height<=512){applyEdgeNoise(img,Math.floor(sx||0),Math.floor(sy||0),cv.width,cv.height);}}catch(e){}")
                .append("return img;});")
                .append("var origCTB=G.OffscreenCanvas.prototype.convertToBlob;")
                .append("if(origCTB){G.OffscreenCanvas.prototype.convertToBlob=makeMethod('convertToBlob',0,function(){try{if(off2d.has(this)&&this.width>=16&&this.height>=16&&this.width<=512&&this.height<=512){var sctx=origOffCtx.call(this,'2d');if(sctx){var img=origOffImg.call(sctx,0,0,this.width,this.height);applyEdgeNoise(img,0,0,this.width,this.height);var tmp=new G.OffscreenCanvas(this.width,this.height);var tctx=origOffCtx.call(tmp,'2d');if(tctx){tctx.putImageData(img,0,0);return origCTB.apply(tmp,arguments);}}}}catch(e){}return origCTB.apply(this,arguments);});}")
                .append("}}catch(e){}")

                // Window 专属：HTMLCanvasElement（复用单一离屏 scratchCanvas）/ WebAudio / BatteryManager
                .append("if(!isWorker){")
                .append("try{")
                .append("var canvases2d=new WeakSet(),scratchCv=null,scratchCtx=null;")
                .append("var origGetCtx=G.HTMLCanvasElement&&G.HTMLCanvasElement.prototype.getContext;")
                .append("var origGetImgData=G.CanvasRenderingContext2D&&G.CanvasRenderingContext2D.prototype.getImageData;")
                .append("if(origGetCtx&&origGetImgData){")
                .append("G.HTMLCanvasElement.prototype.getContext=makeMethod('getContext',1,function(type){var ctx=origGetCtx.apply(this,arguments);if(ctx&&type==='2d')canvases2d.add(this);return ctx;});")
                .append("function cloneAndNudge(src){try{")
                .append("if(!src||!canvases2d.has(src)||src.width<16||src.height<16||src.width>512||src.height>512)return null;")
                .append("var sctx=origGetCtx.call(src,'2d');if(!sctx)return null;")
                .append("var img=origGetImgData.call(sctx,0,0,src.width,src.height);")
                .append("applyEdgeNoise(img,0,0,src.width,src.height);")
                .append("if(!scratchCv){scratchCv=G.document.createElement('canvas');scratchCtx=origGetCtx.call(scratchCv,'2d');}")
                .append("if(!scratchCtx)return null;")
                .append("if(scratchCv.width!==src.width)scratchCv.width=src.width;")
                .append("if(scratchCv.height!==src.height)scratchCv.height=src.height;")
                .append("scratchCtx.putImageData(img,0,0);return scratchCv;}catch(e){return null;}}")
                .append("var origToDataURL=G.HTMLCanvasElement.prototype.toDataURL;")
                .append("G.HTMLCanvasElement.prototype.toDataURL=makeMethod('toDataURL',0,function(){var cl=cloneAndNudge(this);return origToDataURL.apply(cl||this,arguments);});")
                .append("var origToBlob=G.HTMLCanvasElement.prototype.toBlob;")
                .append("if(origToBlob){G.HTMLCanvasElement.prototype.toBlob=makeMethod('toBlob',1,function(){var cl=cloneAndNudge(this);return origToBlob.apply(cl||this,arguments);});}")
                .append("G.CanvasRenderingContext2D.prototype.getImageData=makeMethod('getImageData',4,function(sx,sy,sw,sh){")
                .append("var img=origGetImgData.apply(this,arguments);")
                .append("try{var cv=this&&this.canvas;if(cv&&canvases2d.has(cv)&&cv.width<=512&&cv.height<=512){applyEdgeNoise(img,Math.floor(sx||0),Math.floor(sy||0),cv.width,cv.height);}}catch(e){}")
                .append("return img;});}}catch(e){}")

                // 3. WebAudio（按 AudioBuffer 实例+通道号跟踪，杜绝先 getChannelData 再 copyFromChannel 双重加噪与相位错位；同步覆盖 AnalyserNode）
                .append("try{")
                .append("var aBias=CFG.aBias,nudgedChannels=new WeakMap();")
                .append("function isChNudged(buf,ch){var s=nudgedChannels.get(buf);return !!(s&&s.has(ch));}")
                .append("function markChNudged(buf,ch){var s=nudgedChannels.get(buf);if(!s){s=new Set();nudgedChannels.set(buf,s);}s.add(ch);}")
                .append("if(G.AudioBuffer&&G.AudioBuffer.prototype.getChannelData){")
                .append("var origGCD=G.AudioBuffer.prototype.getChannelData;")
                .append("G.AudioBuffer.prototype.getChannelData=makeMethod('getChannelData',1,function(ch){")
                .append("var arr=origGCD.apply(this,arguments);")
                .append("try{var c=ch|0;if(arr&&!isChNudged(this,c)){var len=arr.length,bs=len>4600?4500:0,be=Math.min(len,bs+500),mod=false;")
                .append("for(var g=bs;g<be;g+=17){if(Math.abs(arr[g])>1e-6){arr[g]+=aBias;mod=true;}}")
                .append("if(mod)markChNudged(this,c);}}catch(e){}")
                .append("return arr;});")
                .append("var origCFC=G.AudioBuffer.prototype.copyFromChannel;")
                .append("if(origCFC){G.AudioBuffer.prototype.copyFromChannel=makeMethod('copyFromChannel',2,function(dest,ch,startIn){")
                .append("origCFC.apply(this,arguments);")
                .append("try{var c=ch|0;if(dest&&!isChNudged(this,c)){var bufLen=this.length||dest.length,off=startIn?(startIn>>>0):0,bs=bufLen>4600?4500:0,be=Math.min(bufLen,bs+500);")
                .append("for(var g=bs;g<be;g+=17){var li=g-off;if(li>=0&&li<dest.length&&Math.abs(dest[li])>1e-6)dest[li]+=aBias;}}}catch(e){}});}}")
                .append("if(G.AnalyserNode&&G.AnalyserNode.prototype){")
                .append("['getFloatFrequencyData','getFloatTimeDomainData'].forEach(function(fn){")
                .append("var orig=G.AnalyserNode.prototype[fn];if(typeof orig!=='function')return;")
                .append("G.AnalyserNode.prototype[fn]=makeMethod(fn,1,function(arr){orig.apply(this,arguments);try{if(arr&&arr.length>16){for(var i=3;i<arr.length;i+=29){if(Number.isFinite(arr[i])&&Math.abs(arr[i])>1e-5)arr[i]+=aBias;}}}catch(e){}});});}")
                .append("}catch(e){}")

                // 4. BatteryManager：保留真实实例，原型 getter 强制校验 instanceof（防 Illegal invocation 探测），满电时 chargingTime===0
                .append("try{")
                .append("var batCtor=G.BatteryManager;")
                .append("var batProto=batCtor&&batCtor.prototype;")
                .append("if(batProto){")
                .append("var bootMs=Date.now();")
                .append("function checkBat(self){if(batCtor&&!(self instanceof batCtor))throw new G.TypeError('Illegal invocation');}")
                .append("function curBatLevel(){var elapsedMin=(Date.now()-bootMs)/60000;var delta=CFG.batC?(elapsedMin*0.004):(-elapsedMin*0.002);return Math.round(Math.max(0.15,Math.min(1.0,CFG.batL+delta))*100)/100;}")
                .append("defProtoGetter(batProto,'charging',function(){checkBat(this);return CFG.batC;});")
                .append("defProtoGetter(batProto,'level',function(){checkBat(this);return curBatLevel();});")
                .append("defProtoGetter(batProto,'chargingTime',function(){checkBat(this);if(!CFG.batC)return Infinity;if(curBatLevel()>=1.0)return 0;return Math.max(60,CFG.batD-Math.floor((Date.now()-bootMs)/1000));});")
                .append("defProtoGetter(batProto,'dischargingTime',function(){checkBat(this);return CFG.batC?Infinity:Math.max(300,CFG.batD-Math.floor((Date.now()-bootMs)/1000));});")
                .append("}}catch(e){}")
                .append("}") // end if(!isWorker)
                .append("}") // end if(CFG.spoof)

                // 5. 语言全链条自洽（Navigator.prototype + 全部 Intl 构造器 + 空数组 [] + DisplayNames/Segmenter + Number/String）
                .append("if(CFG.lang){")
                .append("try{")
                .append("var targetLang=CFG.lang,dash=targetLang.indexOf('-'),baseLang=dash>0?targetLang.slice(0,dash):'';")
                .append("var targetLangs=Object.freeze(baseLang?[targetLang,baseLang]:[targetLang]);")
                .append("function normLoc(loc){return (loc===undefined||(Array.isArray(loc)&&loc.length===0))?targetLang:loc;}")
                .append("defProtoGetter(navProto,'language',function(){checkNav(this);return targetLang;});")
                .append("defProtoGetter(navProto,'languages',function(){checkNav(this);return targetLangs;});")
                .append("['NumberFormat','Collator','PluralRules','RelativeTimeFormat','ListFormat','DisplayNames','Segmenter'].forEach(function(cn){")
                .append("var OrigC=G.Intl&&G.Intl[cn];if(typeof OrigC!=='function')return;")
                .append("var Wrapped=markNative(function(loc,opt){return new OrigC(normLoc(loc),opt);},cn,0);")
                .append("Wrapped.prototype=OrigC.prototype;if(OrigC.supportedLocalesOf)Wrapped.supportedLocalesOf=OrigC.supportedLocalesOf;")
                .append("try{Object.defineProperty(Wrapped.prototype,'constructor',{value:Wrapped,configurable:true,writable:true});}catch(e){}")
                .append("G.Intl[cn]=Wrapped;});")
                .append("var origNumLoc=G.Number.prototype.toLocaleString;")
                .append("if(origNumLoc){G.Number.prototype.toLocaleString=makeMethod('toLocaleString',0,function(loc,opt){return origNumLoc.call(this,normLoc(loc),opt);});}")
                .append("var origStrCmp=G.String.prototype.localeCompare;")
                .append("if(origStrCmp){G.String.prototype.localeCompare=makeMethod('localeCompare',1,function(that,loc,opt){return origStrCmp.call(this,that,normLoc(loc),opt);});}")
                // 同步过滤 speechSynthesis.getVoices()，避免真机系统语言 TTS 列表与伪造 fpLanguage 矛盾
                .append("try{var ssProto=(G.SpeechSynthesis&&G.SpeechSynthesis.prototype)||(G.speechSynthesis&&Object.getPrototypeOf(G.speechSynthesis));")
                .append("if(ssProto&&typeof ssProto.getVoices==='function'){var origGV=ssProto.getVoices;var matchPrefix=(baseLang||targetLang).toLowerCase();")
                .append("ssProto.getVoices=makeMethod('getVoices',0,function(){var list=origGV.apply(this,arguments);if(!Array.isArray(list))return list;return list.filter(function(v){var vl=String(v&&v.lang||'').toLowerCase();return vl===matchPrefix||vl.indexOf(matchPrefix+'-')===0||vl.indexOf(matchPrefix+'_')===0;});});}}catch(e){}")
                .append("}catch(e){}}")

                // 6. 时区 + 默认语言全链条自洽（保存 origDateParse 防递归、setUTCFullYear 支持 0..99 年、NATIVE_MAP 注册 PatchedDate）
                .append("if(CFG.tz||CFG.lang){")
                .append("try{")
                .append("var targetTz=CFG.tz,targetLoc=CFG.lang;")
                .append("function normDateLoc(loc){return (targetLoc&&(loc===undefined||(Array.isArray(loc)&&loc.length===0)))?targetLoc:loc;}")
                .append("var OrigDTF=G.Intl.DateTimeFormat,explicitTzSet=new WeakSet();")
                .append("var origResolved=OrigDTF.prototype.resolvedOptions;")
                .append("OrigDTF.prototype.resolvedOptions=makeMethod('resolvedOptions',0,function(){var o=origResolved.apply(this,arguments);try{if(o&&targetTz&&!explicitTzSet.has(this))o.timeZone=targetTz;}catch(e){}return o;});")
                .append("var WrappedDTF=markNative(function(locales,options){var loc=normDateLoc(locales);var opts=options?Object.assign({},options):{};var hadTz=!!opts.timeZone;if(targetTz&&!hadTz)opts.timeZone=targetTz;var inst=new OrigDTF(loc,opts);if(hadTz)explicitTzSet.add(inst);return inst;},'DateTimeFormat',0);")
                .append("WrappedDTF.prototype=OrigDTF.prototype;WrappedDTF.supportedLocalesOf=OrigDTF.supportedLocalesOf;")
                .append("try{Object.defineProperty(WrappedDTF.prototype,'constructor',{value:WrappedDTF,configurable:true,writable:true});}catch(e){}")
                .append("G.Intl.DateTimeFormat=WrappedDTF;")
                .append("if(targetTz){")
                .append("var OrigDate=G.Date;")
                .append("var origDateParse=OrigDate.parse;")
                .append("var MON_MAP={Jan:0,Feb:1,Mar:2,Apr:3,May:4,Jun:5,Jul:6,Aug:7,Sep:8,Oct:9,Nov:10,Dec:11};")
                .append("var DAY_MAP={Sun:0,Mon:1,Tue:2,Wed:3,Thu:4,Fri:5,Sat:6};")
                .append("var LOCAL_ISO_RE=/^(\\d{4})-(\\d{2})-(\\d{2})[T ](\\d{2}):(\\d{2})(?::(\\d{2})(?:\\.(\\d{1,3}))?)?$/;")
                // 单例复用 Intl.DateTimeFormat + 1 槽秒级缓存，消除 700x Date 热路径劣化
                .append("var tzFmt=new OrigDTF('en-US',{timeZone:targetTz,hour12:false,weekday:'short',month:'short',day:'2-digit',year:'numeric',hour:'2-digit',minute:'2-digit',second:'2-digit',timeZoneName:'long'});")
                .append("var lastTzSec=NaN,lastTzParts=null;")
                .append("function utcFromParts(yr,mo,da,h,mi,s,ms){var tmp=new OrigDate(0);tmp.setUTCFullYear(yr,mo,da);tmp.setUTCHours(h,mi,s,ms||0);return tmp.getTime();}")
                .append("function tzParts(d){var t=d.getTime();var sec=Math.floor(t/1000);if(sec===lastTzSec&&lastTzParts)return lastTzParts;var parts=tzFmt.formatToParts(d);var m={};for(var i=0;i<parts.length;i++)m[parts[i].type]=parts[i].value;lastTzSec=sec;lastTzParts=m;return m;}")
                .append("function tzOffsetMin(d){var t=d.getTime();if(isNaN(t))return NaN;var m=tzParts(d);var h=m.hour==='24'?0:+m.hour;var asUtc=utcFromParts(+m.year,MON_MAP[m.month]||0,+m.day,h,+m.minute,+m.second,d.getUTCMilliseconds());return Math.round((t-asUtc)/60000);}")
                .append("function wallToUtcMs(y,mo,da,h,mi,s,ms,mapTwoDigit){var yr=(mapTwoDigit&&y>=0&&y<=99)?(1900+y):y;var guess=utcFromParts(yr,mo,da,h,mi,s,ms);if(isNaN(guess))return NaN;var o1=tzOffsetMin(new OrigDate(guess));if(isNaN(o1))return NaN;var u1=guess+o1*60000;var o2=tzOffsetMin(new OrigDate(u1));return isNaN(o2)?u1:(guess+o2*60000);}")
                .append("function wallNums(d){var m=tzParts(d);return [+m.year,MON_MAP[m.month]||0,+m.day,m.hour==='24'?0:+m.hour,+m.minute,+m.second,d.getUTCMilliseconds()];}")
                .append("function pad2(n){return n<10?'0'+n:''+n;}")
                .append("function padYear(y){var a=Math.abs(y),s=String(a);while(s.length<4)s='0'+s;return y<0?'-'+s:s;}")
                .append("function fmtGmt(offMin){var sign=offMin<=0?'+':'-';var a=Math.abs(offMin);return 'GMT'+sign+pad2(Math.floor(a/60))+pad2(a%60);}")
                .append("var dp=OrigDate.prototype;")
                .append("dp.getTimezoneOffset=makeMethod('getTimezoneOffset',0,function(){return tzOffsetMin(this);});")
                .append("dp.getFullYear=makeMethod('getFullYear',0,function(){return isNaN(this.getTime())?NaN:+tzParts(this).year;});")
                .append("dp.getYear=makeMethod('getYear',0,function(){return isNaN(this.getTime())?NaN:(+tzParts(this).year-1900);});")
                .append("dp.getMonth=makeMethod('getMonth',0,function(){return isNaN(this.getTime())?NaN:(MON_MAP[tzParts(this).month]||0);});")
                .append("dp.getDate=makeMethod('getDate',0,function(){return isNaN(this.getTime())?NaN:+tzParts(this).day;});")
                .append("dp.getDay=makeMethod('getDay',0,function(){return isNaN(this.getTime())?NaN:(DAY_MAP[tzParts(this).weekday]||0);});")
                .append("dp.getHours=makeMethod('getHours',0,function(){if(isNaN(this.getTime()))return NaN;var h=tzParts(this).hour;return h==='24'?0:+h;});")
                .append("dp.getMinutes=makeMethod('getMinutes',0,function(){return isNaN(this.getTime())?NaN:+tzParts(this).minute;});")
                .append("dp.getSeconds=makeMethod('getSeconds',0,function(){return isNaN(this.getTime())?NaN:+tzParts(this).second;});")
                // 全部本地 setter，确保 setFullYear(50) 保留公元 50 年，new Date(50,0,1) / setYear(50) 映射 1950 年
                .append("function applySet(d,fn){if(isNaN(d.getTime()))return NaN;var w=wallNums(d);fn(w);var u=wallToUtcMs(w[0],w[1],w[2],w[3],w[4],w[5],w[6],false);return d.setTime(u);}")
                .append("dp.setFullYear=makeMethod('setFullYear',3,function(y,m,da){var al=arguments.length;if(isNaN(this.getTime())){return this.setTime(wallToUtcMs(+y,al>=2?+m:0,al>=3?+da:1,0,0,0,0,false));}return applySet(this,function(w){w[0]=+y;if(al>=2)w[1]=+m;if(al>=3)w[2]=+da;});});")
                .append("dp.setYear=makeMethod('setYear',1,function(y){var ny=+y;if(isNaN(ny))return this.setTime(NaN);var fy=(ny>=0&&ny<=99)?(1900+ny):ny;return dp.setFullYear.call(this,fy);});")
                .append("dp.setMonth=makeMethod('setMonth',2,function(m,da){var al=arguments.length;return applySet(this,function(w){w[1]=+m;if(al>=2)w[2]=+da;});});")
                .append("dp.setDate=makeMethod('setDate',1,function(da){return applySet(this,function(w){w[2]=+da;});});")
                .append("dp.setHours=makeMethod('setHours',4,function(h,mi,s,ms){var al=arguments.length;return applySet(this,function(w){w[3]=+h;if(al>=2)w[4]=+mi;if(al>=3)w[5]=+s;if(al>=4)w[6]=+ms;});});")
                .append("dp.setMinutes=makeMethod('setMinutes',3,function(mi,s,ms){var al=arguments.length;return applySet(this,function(w){w[4]=+mi;if(al>=2)w[5]=+s;if(al>=3)w[6]=+ms;});});")
                .append("dp.setSeconds=makeMethod('setSeconds',2,function(s,ms){var al=arguments.length;return applySet(this,function(w){w[5]=+s;if(al>=2)w[6]=+ms;});});")
                .append("dp.setMilliseconds=makeMethod('setMilliseconds',1,function(ms){return applySet(this,function(w){w[6]=+ms;});});")
                .append("var origDateStr=dp.toDateString,origTimeStr=dp.toTimeString,origFullStr=dp.toString;")
                .append("dp.toDateString=makeMethod('toDateString',0,function(){if(isNaN(this.getTime()))return origDateStr.call(this);var m=tzParts(this);return m.weekday+' '+m.month+' '+m.day+' '+padYear(+m.year);});")
                .append("dp.toTimeString=makeMethod('toTimeString',0,function(){if(isNaN(this.getTime()))return origTimeStr.call(this);var m=tzParts(this);var h=m.hour==='24'?'00':m.hour;return h+':'+m.minute+':'+m.second+' '+fmtGmt(tzOffsetMin(this))+' ('+(m.timeZoneName||targetTz)+')';});")
                .append("dp.toString=makeMethod('toString',0,function(){if(isNaN(this.getTime()))return origFullStr.call(this);return this.toDateString()+' '+this.toTimeString();});")
                // 包装 Date 构造器与 Date.parse（严格调用 origDateParse 杜绝递归，注册 NATIVE_MAP 确保 Function.prototype.toString.call(Date) 为原生字符串）
                .append("function parseInTz(str){if(typeof str==='string'){var mt=LOCAL_ISO_RE.exec(str.trim());if(mt){var msStr=(mt[7]||'0').padEnd(3,'0');return wallToUtcMs(+mt[1],+mt[2]-1,+mt[3],+mt[4],+mt[5],+(mt[6]||0),+msStr,false);}}return origDateParse.call(OrigDate,str);}")
                .append("Object.defineProperty(OrigDate,'parse',{value:makeMethod('parse',1,parseInTz),writable:true,enumerable:false,configurable:true});")
                .append("var PatchedDate=new Proxy(OrigDate,{")
                .append("apply:function(t,thisArg,args){return new OrigDate().toString();},")
                .append("construct:function(t,args,newTarget){")
                .append("if(args.length>=2){var u=wallToUtcMs(+args[0],+args[1],args.length>=3?+args[2]:1,args.length>=4?+args[3]:0,args.length>=5?+args[4]:0,args.length>=6?+args[5]:0,args.length>=7?+args[6]:0,true);return Reflect.construct(OrigDate,[u],newTarget===PatchedDate?OrigDate:newTarget);}")
                .append("if(args.length===1&&typeof args[0]==='string'){var mt=LOCAL_ISO_RE.exec(args[0].trim());if(mt){return Reflect.construct(OrigDate,[parseInTz(args[0])],newTarget===PatchedDate?OrigDate:newTarget);}}")
                .append("return Reflect.construct(OrigDate,args,newTarget===PatchedDate?OrigDate:newTarget);}});")
                .append("NATIVE_MAP.set(PatchedDate,'function Date() { [native code] }');")
                .append("try{Object.defineProperty(dp,'constructor',{value:PatchedDate,configurable:true,writable:true});}catch(e){}")
                .append("G.Date=PatchedDate;")
                .append("}") // end if(targetTz)
                .append("['toLocaleString','toLocaleDateString','toLocaleTimeString'].forEach(function(fn){")
                .append("var orig=G.Date.prototype[fn];if(!orig)return;")
                .append("G.Date.prototype[fn]=makeMethod(fn,0,function(loc,opt){var l=normDateLoc(loc);var o=opt?Object.assign({},opt):{};if(targetTz&&!o.timeZone)o.timeZone=targetTz;return orig.call(this,l,o);});});")
                .append("}catch(e){}}")

                // 7. WebRTC 严格防泄露与本地 TURN 隔离：
                // - muse.ai / meta.ai + 本地 SOCKS5 UDP TURN：完全替换 iceServers=[localTurnEntry]（绝不保留外部 UDP TURN 并行建联）+ relay；
                // - muse.ai / meta.ai + 纯 HTTP/HTTPS 代理（无 SOCKS5 UDP）：fail-closed 锁 relay 且清空 iceServers=[]，堵死 turns:?transport=udp 与直连绕过 HTTP 代理；
                // - muse.ai / meta.ai + 无单号代理（含外侧系统 VPN）：保持原生 RTCPeerConnection，确保系统 VPN 语音丝滑；
                // - 第三方域（有代理或开启指纹隔离）：锁 relay 且清空 iceServers=[]，彻底堵死 STUN 与外部 UDP TURN 泄露；
                // - 同步覆写 getConfiguration() 与 getStats()，彻底隐藏 127.0.0.1 本地 TURN 地址与内部凭据。
                .append("if(!isWorker&&(CFG.rtc||CFG.turnPort>0||CFG.httpProxy)){")
                .append("try{")
                .append("var rtcHost=(G.location&&G.location.hostname||'').toLowerCase();")
                .append("var isMuseCallHost=(rtcHost==='muse.ai'||rtcHost.endsWith('.muse.ai')||rtcHost==='meta.ai'||rtcHost.endsWith('.meta.ai'));")
                .append("var useLocalTurn=isMuseCallHost&&CFG.turnPort>0;")
                .append("var useMuseFailClosed=isMuseCallHost&&CFG.turnPort<=0&&CFG.httpProxy;")
                .append("var useThirdPartyBlock=!isMuseCallHost&&CFG.rtc;")
                .append("var OrigPC=(useLocalTurn||useMuseFailClosed||useThirdPartyBlock)&&(G.RTCPeerConnection||G.webkitRTCPeerConnection);")
                .append("if(OrigPC){")
                .append("var localTurnEntry=useLocalTurn?{urls:['turn:127.0.0.1:'+CFG.turnPort+'?transport=tcp'],username:CFG.turnUser,credential:CFG.turnPass}:null;")
                .append("var origRtcCfgMap=new WeakMap();")
                .append("function firstOrigTurnUrl(servers){if(!Array.isArray(servers))return '';for(var i=0;i<servers.length;i++){var s=servers[i];if(!s||!s.urls)continue;var us=Array.isArray(s.urls)?s.urls:[s.urls];for(var j=0;j<us.length;j++){if(typeof us[j]==='string'&&/^turns?:/i.test(us[j]))return us[j];}}return '';}")
                .append("function saveOrigCfg(pc,cfg){try{var arr=Array.isArray(cfg&&cfg.iceServers)?cfg.iceServers.slice():[];origRtcCfgMap.set(pc,{iceServers:arr,iceTransportPolicy:(cfg&&cfg.iceTransportPolicy)||'all',origTurnUrl:firstOrigTurnUrl(arr)});}catch(e){}}")
                .append("function patchRtcCfg(cfg){var c=cfg?Object.assign({},cfg):{};if(useLocalTurn){c.iceServers=[localTurnEntry];}else{c.iceServers=[];}c.iceTransportPolicy='relay';return c;}")
                .append("function scrubStatEntry(st,saved){if(!st||typeof st!=='object')return st;var hasLocalUrl=typeof st.url==='string'&&st.url.indexOf('127.0.0.1')>=0;var hasLocalRel=st.relatedAddress==='127.0.0.1';if(!hasLocalUrl&&!hasLocalRel)return st;var cp=Object.assign({},st);if(hasLocalUrl){if(saved&&saved.origTurnUrl)cp.url=saved.origTurnUrl;else delete cp.url;}if(hasLocalRel){cp.relatedAddress='0.0.0.0';if(typeof cp.relatedPort==='number')cp.relatedPort=0;}return cp;}")
                .append("function wrapStatsReport(rep,saved){if(!rep||typeof rep!=='object')return rep;try{return new G.Proxy(rep,{get:function(t,p,r){if(p==='get'){return function(k){return scrubStatEntry(t.get(k),saved);};}if(p==='forEach'){return function(cb,thisArg){return t.forEach(function(v,k){cb.call(thisArg,scrubStatEntry(v,saved),k,r);});};}if(p==='values'){return function(){var it=t.values();return {next:function(){var n=it.next();return n.done?n:{done:false,value:scrubStatEntry(n.value,saved)};},[Symbol.iterator]:function(){return this;}};};}if(p==='entries'||p===Symbol.iterator){return function(){var it=t.entries();return {next:function(){var n=it.next();return n.done?n:{done:false,value:[n.value[0],scrubStatEntry(n.value[1],saved)]};},[Symbol.iterator]:function(){return this;}};};}var v=Reflect.get(t,p,t);return typeof v==='function'?v.bind(t):v;}});}catch(e){return rep;}}")
                .append("var origSetCfg=OrigPC.prototype.setConfiguration;")
                .append("if(origSetCfg){OrigPC.prototype.setConfiguration=makeMethod('setConfiguration',1,function(cfg){saveOrigCfg(this,cfg);return origSetCfg.call(this,patchRtcCfg(cfg));});}")
                .append("var origGetCfg=OrigPC.prototype.getConfiguration;")
                .append("if(origGetCfg){OrigPC.prototype.getConfiguration=makeMethod('getConfiguration',0,function(){var res=origGetCfg.apply(this,arguments);var saved=origRtcCfgMap.get(this);if(res&&saved){try{res.iceServers=saved.iceServers.slice();res.iceTransportPolicy=saved.iceTransportPolicy;}catch(e){}}return res;});}")
                .append("var origGetStats=OrigPC.prototype.getStats;")
                .append("if(origGetStats){OrigPC.prototype.getStats=makeMethod('getStats',0,function(){var selfPc=this;var p=origGetStats.apply(this,arguments);if(p&&typeof p.then==='function'){return p.then(function(rep){return wrapStatsReport(rep,origRtcCfgMap.get(selfPc));});}return p;});}")
                .append("var PatchedPC=markNative(function(cfg,constraints){var inst=new OrigPC(patchRtcCfg(cfg),constraints);saveOrigCfg(inst,cfg);return inst;},'RTCPeerConnection',0);")
                .append("PatchedPC.prototype=OrigPC.prototype;")
                .append("try{Object.defineProperty(PatchedPC.prototype,'constructor',{value:PatchedPC,configurable:true,writable:true});}catch(e){}")
                .append("if(OrigPC.generateCertificate)PatchedPC.generateCertificate=OrigPC.generateCertificate;")
                .append("G.RTCPeerConnection=PatchedPC;if(G.webkitRTCPeerConnection)G.webkitRTCPeerConnection=PatchedPC;")
                .append("}}catch(e){}}")

                // 8. 同步拦截动态 iframe（contentWindow/contentDocument + DOM 插入钩子堵死 window.frames[i]/window[i]）+ IIFE 隔离 Blob Worker/SharedWorker
                .append("if(!isWorker){")
                .append("try{")
                .append("var iframeProto=G.HTMLIFrameElement&&G.HTMLIFrameElement.prototype;")
                .append("var origCwGet=null;")
                .append("if(iframeProto){")
                .append("var cwDesc=Object.getOwnPropertyDescriptor(iframeProto,'contentWindow');")
                .append("origCwGet=cwDesc&&cwDesc.get;")
                .append("if(origCwGet){Object.defineProperty(iframeProto,'contentWindow',{get:makeMethod('get contentWindow',0,function(){var cw=origCwGet.call(this);try{if(cw&&cw.Object)applyToScope(cw,false);}catch(e){}return cw;}),configurable:true,enumerable:true});}")
                .append("var cdDesc=Object.getOwnPropertyDescriptor(iframeProto,'contentDocument');")
                .append("if(cdDesc&&cdDesc.get){Object.defineProperty(iframeProto,'contentDocument',{get:makeMethod('get contentDocument',0,function(){var cd=cdDesc.get.call(this);try{if(cd&&cd.defaultView)applyToScope(cd.defaultView,false);}catch(e){}return cd;}),configurable:true,enumerable:true});}")
                .append("}")
                .append("function patchIframeEl(fr){try{var cw=origCwGet?origCwGet.call(fr):fr.contentWindow;if(cw&&cw.Object)applyToScope(cw,false);}catch(e){}}")
                .append("function patchIframeNode(el){try{")
                .append("if(!el||el.nodeType!==1)return;")
                .append("if(el.tagName==='IFRAME'){patchIframeEl(el);return;}")
                // 快路径：80%+ SPA 叶子元素无子元素，跳过 getElementsByTagName('iframe') 避免流式输出卡顿
                .append("if(!el.firstElementChild)return;")
                .append("var ifs=el.getElementsByTagName('iframe');for(var i=0;i<ifs.length;i++)patchIframeEl(ifs[i]);")
                .append("}catch(e){}}")
                .append("function collectFragIframes(frag){if(!frag||frag.nodeType!==11||!frag.firstElementChild)return null;try{var q=frag.querySelectorAll('iframe');return (q&&q.length)?Array.prototype.slice.call(q):null;}catch(e){return null;}}")
                .append("var nodeProto=G.Node&&G.Node.prototype;")
                .append("if(nodeProto){")
                .append("['appendChild','insertBefore','replaceChild'].forEach(function(fn){")
                .append("var orig=nodeProto[fn];if(typeof orig!=='function')return;")
                .append("nodeProto[fn]=makeMethod(fn,orig.length,function(){var node=arguments[0],fragIfs=collectFragIframes(node);var r=orig.apply(this,arguments);if(fragIfs){for(var i=0;i<fragIfs.length;i++)patchIframeEl(fragIfs[i]);}else if(node&&node.nodeType===1){patchIframeNode(node);}return r;});});")
                .append("}")
                .append("var elProto=G.Element&&G.Element.prototype;")
                .append("if(elProto){")
                .append("['append','prepend','before','after'].forEach(function(fn){")
                .append("var orig=elProto[fn];if(typeof orig!=='function')return;")
                .append("elProto[fn]=makeMethod(fn,orig.length,function(){var frags=null;for(var j=0;j<arguments.length;j++){var fi=collectFragIframes(arguments[j]);if(fi){if(!frags)frags=fi;else frags=frags.concat(fi);}}var r=orig.apply(this,arguments);if(frags){for(var k=0;k<frags.length;k++)patchIframeEl(frags[k]);}for(var i=0;i<arguments.length;i++){var a=arguments[i];if(a&&a.nodeType===1)patchIframeNode(a);}return r;});});")
                .append("if(typeof elProto.insertAdjacentElement==='function'){var origIAE=elProto.insertAdjacentElement;elProto.insertAdjacentElement=makeMethod('insertAdjacentElement',2,function(pos,el){var r=origIAE.apply(this,arguments);patchIframeNode(r||el);return r;});}")
                .append("if(typeof elProto.insertAdjacentHTML==='function'){var origIAH=elProto.insertAdjacentHTML;elProto.insertAdjacentHTML=makeMethod('insertAdjacentHTML',2,function(pos,html){var r=origIAH.apply(this,arguments);if(typeof html==='string'&&/<iframe\\b/i.test(html))patchIframeNode(this.parentNode||this);return r;});}")
                .append("var ihDesc=Object.getOwnPropertyDescriptor(elProto,'innerHTML');")
                .append("if(ihDesc&&ihDesc.set){Object.defineProperty(elProto,'innerHTML',{get:ihDesc.get,set:makeMethod('set innerHTML',1,function(v){ihDesc.set.call(this,v);if(typeof v==='string'&&/<iframe\\b/i.test(v))patchIframeNode(this);}),configurable:true,enumerable:true});}")
                .append("}}catch(e){}")

                // Blob Worker & SharedWorker：懒序列化 workerBootstrap（不用 Worker 零开销），blobCache 限 512KB×8 且 15s 自动回收
                .append("try{")
                .append("var OrigWorker=G.Worker,OrigSharedWorker=G.SharedWorker;")
                .append("if((typeof OrigWorker==='function'||typeof OrigSharedWorker==='function')&&G.URL&&G.Blob){")
                .append("var blobCache=new Map(),pinnedRevokes=new Set(),cachedWorkerBootstrap=null;")
                .append("var origCreateUrl=G.URL.createObjectURL,origRevokeUrl=G.URL.revokeObjectURL;")
                .append("if(typeof origCreateUrl==='function'){")
                .append("G.URL.createObjectURL=makeMethod('createObjectURL',1,function(obj){var u=origCreateUrl.apply(this,arguments);try{if(obj instanceof G.Blob&&obj.size<=512*1024){var t=(obj.type||'').toLowerCase();if(!t||t.indexOf('javascript')>=0||t.indexOf('ecmascript')>=0||t==='text/plain'){blobCache.set(u,obj);if(blobCache.size>8){blobCache.delete(blobCache.keys().next().value);}G.setTimeout(function(){blobCache.delete(u);},15000);}}}catch(e){}return u;});")
                .append("}")
                .append("if(typeof origRevokeUrl==='function'){")
                .append("G.URL.revokeObjectURL=makeMethod('revokeObjectURL',1,function(u){var us=typeof u==='string'?u:(u&&typeof u.href==='string'?u.href:'');if(us&&pinnedRevokes.has(us)){G.setTimeout(function(){pinnedRevokes.delete(us);try{origRevokeUrl.call(G.URL,us);}catch(e){}},4000);return;}if(us)blobCache.delete(us);return origRevokeUrl.apply(this,arguments);});")
                .append("}")
                .append("function getWorkerBootstrap(){if(!cachedWorkerBootstrap){cachedWorkerBootstrap='(function(){\\'use strict\\';var PATCHED_WINS=new WeakSet();var NATIVE_MAP=new WeakMap();var CFG='+JSON.stringify(CFG)+';('+applyToScope.toString()+')(self,true);})();\\n';}return cachedWorkerBootstrap;}")
                .append("function wrapWorkerUrl(scriptUrl,opts){try{")
                .append("var urlStr=typeof scriptUrl==='string'?scriptUrl:(scriptUrl&&typeof scriptUrl.href==='string'?scriptUrl.href:'');")
                .append("if(!urlStr||!/^blob:/i.test(urlStr))return null;")
                .append("var wbStr=getWorkerBootstrap(),origBlob=blobCache.get(urlStr),wrapBlob=null;")
                .append("if(origBlob){wrapBlob=new G.Blob([wbStr,origBlob],{type:'application/javascript'});}")
                .append("else if(!opts||opts.type!=='module'){pinnedRevokes.add(urlStr);G.setTimeout(function(){pinnedRevokes.delete(urlStr);},4500);wrapBlob=new G.Blob([wbStr+'importScripts('+JSON.stringify(urlStr)+');'],{type:'application/javascript'});}")
                .append("if(!wrapBlob)return null;")
                .append("var wUrl=origCreateUrl.call(G.URL,wrapBlob);")
                .append("G.setTimeout(function(){try{origRevokeUrl.call(G.URL,wUrl);}catch(e){}},10000);")
                .append("return wUrl;}catch(e){return null;}}")
                .append("if(typeof OrigWorker==='function'){")
                .append("var PatchedWorker=markNative(function(scriptUrl,opts){var wUrl=wrapWorkerUrl(scriptUrl,opts);return new OrigWorker(wUrl||scriptUrl,opts);},'Worker',1);")
                .append("PatchedWorker.prototype=OrigWorker.prototype;")
                .append("try{Object.defineProperty(PatchedWorker.prototype,'constructor',{value:PatchedWorker,configurable:true,writable:true});}catch(e){}")
                .append("G.Worker=PatchedWorker;}")
                .append("if(typeof OrigSharedWorker==='function'){")
                .append("var PatchedSW=markNative(function(scriptUrl,opts){var wUrl=wrapWorkerUrl(scriptUrl,typeof opts==='object'?opts:null);return new OrigSharedWorker(wUrl||scriptUrl,opts);},'SharedWorker',1);")
                .append("PatchedSW.prototype=OrigSharedWorker.prototype;")
                .append("try{Object.defineProperty(PatchedSW.prototype,'constructor',{value:PatchedSW,configurable:true,writable:true});}catch(e){}")
                .append("G.SharedWorker=PatchedSW;}")
                .append("}}catch(e){}")
                .append("}") // end if(!isWorker)
                .append("}") // end applyToScope
                .append("applyToScope(window,false);")
                .append("})();");
        return js.toString();
    }

    private static String buildBrandsArrayJs(List<BrandEntry> brands, boolean full) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < brands.size(); i++) {
            if (i > 0) sb.append(',');
            BrandEntry b = brands.get(i);
            sb.append("{brand:").append(jsStr(b.brand))
                    .append(",version:").append(jsStr(full ? b.fullVersion : b.majorVersion)).append('}');
        }
        sb.append(']');
        return sb.toString();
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
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '\'': sb.append("\\'"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\u2028': sb.append("\\u2028"); break;
                case '\u2029': sb.append("\\u2029"); break;
                default: sb.append(c); break;
            }
        }
        sb.append('\'');
        return sb.toString();
    }
}
