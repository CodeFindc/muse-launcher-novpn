package com.seekstars.muselauncher;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;

/**
 * 复刻 Muse_6.20.0.0-Windows (Muse.Core.Files.FileDenylist / ExecutableFiles / FileLimits)
 * 并针对安卓 Scoped Storage 适配的本地文件安全边界与权限配置引擎：
 * - 默认工作根目录 ~ = App 专属隔离工作区 (<filesDir>/muse_workspace/)，零存储权限冲突且天然隔离；
 * - 始终强制保护 MuseLauncher 自身私密数据（WebView Cookie/账号库/Keystore prefs/数据库）与凭证/系统目录；
 * - 支持额外挂载外部工作目录（如 App 外部目录或 Downloads/MuseFiles）及自定义屏蔽目录；
 * - 默认审批策略：读/列/搜索自动放行，写/改/删/传输弹窗确认（支持一键切为全自动或每步确认）。
 */
public final class LocalFilesPolicy {

    public static final int MAX_SCANNED = 100_000;
    public static final int MAX_MATCHES = 1_000;
    public static final long SCAN_BUDGET_MS = 6_000L;
    public static final int LIST_DEFAULT = 20;
    public static final int SEARCH_DEFAULT = 50;
    public static final int PAGE_MAX = 200;
    public static final int MAX_OFFSET = 999;
    public static final int READ_DEFAULT_LINES = 2_000;
    public static final int READ_MAX_BYTES = 131_072;
    public static final int IMAGE_MAX_BYTES = 3 * 1024 * 1024;
    public static final long MAX_FILE_BYTES = 50L * 1024L * 1024L;
    public static final long WRITE_MAX_BYTES = 10L * 1024L * 1024L;
    public static final long COPY_MAX_BYTES = 2L * 1024L * 1024L * 1024L;
    public static final int COPY_MAX_ITEMS = 50_000;
    public static final int PATHS_JSON_MAX_BYTES = 4096;

    public enum ScopeMode {
        /** 默认：App 独立隔离工作区 ~ + 官方黑名单（并允许用户额外挂载的目录） */
        WORKSPACE_WITH_DENYLIST,
        /** 严格白名单：仅允许用户明确添加的目录 */
        ALLOWLIST_ONLY
    }

    public enum ApprovalMode {
        /** 默认：读/列/搜索自动放行，写/改/移动/删除/传输弹窗确认 */
        CONFIRM_WRITES,
        /** 授权范围内全自动执行（永久删除 files.delete 仍默认二次确认） */
        AUTO_ALL,
        /** 每次操作均弹窗确认 */
        CONFIRM_ALL
    }

    public enum ApprovalDecision {
        ALLOW_ONCE,
        ALLOW_FOR_TASK,
        DENY
    }

    public static final class ApprovalRequest {
        public final String invokeId;
        public final String command;
        public final String actionSummary;
        public final String detail;
        public final boolean destructive;
        public final long accountId;
        public final String accountName;

        public ApprovalRequest(String invokeId, String command, String actionSummary, String detail, boolean destructive) {
            this(invokeId, command, actionSummary, detail, destructive, 0L, "");
        }

        public ApprovalRequest(String invokeId, String command, String actionSummary, String detail,
                               boolean destructive, long accountId, String accountName) {
            this.invokeId = invokeId;
            this.command = command;
            this.actionSummary = actionSummary;
            this.detail = detail;
            this.destructive = destructive;
            this.accountId = accountId;
            this.accountName = accountName == null ? "" : accountName;
        }
    }

    public static final class AuditEntry {
        public final long timestampMs;
        public final String command;
        public final String targetPath;
        public final boolean ok;
        public final String summary;
        public final long durationMs;
        public final long accountId;
        public final String accountName;

        public AuditEntry(long timestampMs, String command, String targetPath, boolean ok, String summary, long durationMs) {
            this(timestampMs, command, targetPath, ok, summary, durationMs, 0L, "");
        }

        public AuditEntry(long timestampMs, String command, String targetPath, boolean ok, String summary,
                          long durationMs, long accountId, String accountName) {
            this.timestampMs = timestampMs;
            this.command = command;
            this.targetPath = targetPath;
            this.ok = ok;
            this.summary = summary;
            this.durationMs = durationMs;
            this.accountId = accountId;
            this.accountName = accountName == null ? "" : accountName;
        }
    }

    public static final class Config {
        public boolean autoConnect = false;
        public ScopeMode scopeMode = ScopeMode.WORKSPACE_WITH_DENYLIST;
        public ApprovalMode approvalMode = ApprovalMode.CONFIRM_WRITES;
        public boolean confirmPermanentDeleteEvenInAuto = true;
        public final List<String> allowedFolders = new ArrayList<>();
        public final List<String> blockedFolders = new ArrayList<>();
        public final Map<String, String> accountClientIds = new HashMap<>();

        /** 深拷贝配置快照，防止 UI 修改目录列表时后台工作线程并发遍历触发 ConcurrentModificationException。 */
        public synchronized Config copy() {
            Config c = new Config();
            c.autoConnect = this.autoConnect;
            c.scopeMode = this.scopeMode;
            c.approvalMode = this.approvalMode;
            c.confirmPermanentDeleteEvenInAuto = this.confirmPermanentDeleteEvenInAuto;
            c.allowedFolders.addAll(this.allowedFolders);
            c.blockedFolders.addAll(this.blockedFolders);
            c.accountClientIds.putAll(this.accountClientIds);
            return c;
        }

        public JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("autoConnect", autoConnect);
                obj.put("scopeMode", scopeMode.name());
                obj.put("approvalMode", approvalMode.name());
                obj.put("confirmPermanentDeleteEvenInAuto", confirmPermanentDeleteEvenInAuto);
                JSONArray allow = new JSONArray();
                for (String s : allowedFolders) allow.put(s);
                obj.put("allowedFolders", allow);
                JSONArray block = new JSONArray();
                for (String s : blockedFolders) block.put(s);
                obj.put("blockedFolders", block);
                JSONObject ids = new JSONObject();
                for (Map.Entry<String, String> e : accountClientIds.entrySet()) {
                    ids.put(e.getKey(), e.getValue());
                }
                obj.put("accountClientIds", ids);
            } catch (Exception ignored) {
            }
            return obj;
        }

        public static Config fromJson(String raw) {
            Config cfg = new Config();
            if (raw == null || raw.trim().isEmpty()) return cfg;
            try {
                JSONObject obj = new JSONObject(raw);
                cfg.autoConnect = obj.optBoolean("autoConnect", false);
                try {
                    cfg.scopeMode = ScopeMode.valueOf(obj.optString("scopeMode", ScopeMode.WORKSPACE_WITH_DENYLIST.name()));
                } catch (Exception ignored) {
                }
                try {
                    cfg.approvalMode = ApprovalMode.valueOf(obj.optString("approvalMode", ApprovalMode.CONFIRM_WRITES.name()));
                } catch (Exception ignored) {
                }
                cfg.confirmPermanentDeleteEvenInAuto = obj.optBoolean("confirmPermanentDeleteEvenInAuto", true);
                JSONArray allow = obj.optJSONArray("allowedFolders");
                if (allow != null) {
                    for (int i = 0; i < allow.length(); i++) {
                        String s = allow.optString(i, "").trim();
                        if (!s.isEmpty()) cfg.allowedFolders.add(s);
                    }
                }
                JSONArray block = obj.optJSONArray("blockedFolders");
                if (block != null) {
                    for (int i = 0; i < block.length(); i++) {
                        String s = block.optString(i, "").trim();
                        if (!s.isEmpty()) cfg.blockedFolders.add(s);
                    }
                }
                JSONObject ids = obj.optJSONObject("accountClientIds");
                if (ids != null) {
                    Iterator<String> it = ids.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        String v = ids.optString(k, "").trim();
                        if (!v.isEmpty()) cfg.accountClientIds.put(k, v);
                    }
                }
            } catch (Exception ignored) {
            }
            return cfg;
        }
    }

    public static final class ConfigStore {
        private static final String PREFS = "muse_local_files_node_prefs";
        private static final String KEY_CONFIG = "config_json";

        public static Config load(Context ctx) {
            if (ctx == null) return new Config();
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            return Config.fromJson(sp.getString(KEY_CONFIG, ""));
        }

        public static void save(Context ctx, Config cfg) {
            if (ctx == null || cfg == null) return;
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            sp.edit().putString(KEY_CONFIG, cfg.toJson().toString()).apply();
        }

        public static String getOrCreateClientId(Context ctx, Config cfg, long accountId) {
            String key = String.valueOf(accountId);
            String existing = cfg.accountClientIds.get(key);
            if (existing != null && !existing.isEmpty()) return existing;
            String created = UUID.randomUUID().toString();
            cfg.accountClientIds.put(key, created);
            save(ctx, cfg);
            return created;
        }
    }

    public static final class PathValidation {
        public final File canonicalFile;
        public final String canonicalPath;
        public final String errorCode;
        public final String errorMessage;

        private PathValidation(File canonicalFile, String canonicalPath, String errorCode, String errorMessage) {
            this.canonicalFile = canonicalFile;
            this.canonicalPath = canonicalPath;
            this.errorCode = errorCode;
            this.errorMessage = errorMessage;
        }

        public boolean ok() {
            return canonicalFile != null && errorCode == null;
        }

        static PathValidation valid(File f, String path) {
            return new PathValidation(f, path, null, null);
        }

        static PathValidation fail(String code, String msg) {
            return new PathValidation(null, null, code, msg);
        }
    }

    private static final Set<String> READ_ONLY_COMMANDS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "files.list", "files.search", "files.read"
    )));

    private static final Set<String> DENIED_COMPONENTS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            ".aws", ".gnupg", ".password-store", ".ssh", "keychains", "sessionstore-backups",
            "shared_prefs", "databases", "code_cache", "no_backup"
    )));

    private static final Set<String> DENIED_FILE_NAMES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            ".git-credentials", ".netrc", ".npmrc", ".pypirc", ".vault-token", "_netrc",
            "cookies", "cookies.sqlite", "credentials.tfrc.json", "credentials.toml",
            "key3.db", "key4.db", "local state", "login data", "logins.csv", "logins.json",
            "passwords.csv", "pgpass.conf", "rclone.conf", "terraform.rc", "web data",
            ".yarnrc", ".yarnrc.yml", "application_default_credentials.json",
            "kubeconfig", "kubeconfig.yaml", "kubeconfig.yml"
    )));

    private static final String[] DENIED_SUFFIXES = {
            ".1pif", ".1pux", ".kdbx", ".keychain", ".keychain-db", ".opvault", ".ppk",
            " passwords.csv", ".kubeconfig", ".jks", ".keystore", ".p12", ".pfx"
    };

    private static final String[] DENIED_PREFIXES = {
            "1passwordexport-", "bitwarden_export_", "dashlane-export", "lastpass_export"
    };

    private static final String[] ENV_TEMPLATE_SUFFIXES = {
            ".dist", ".example", ".sample", ".template"
    };

    private static final String[] SYSTEM_PREFIXES = {
            "/proc", "/sys", "/dev", "/system", "/vendor", "/apex", "/data/system", "/data/misc"
    };

    private static final String[][] DENIED_PATH_RUNS = {
            {".azure"},
            {".kube"},
            {".docker", "config.json"},
            {".docker", "contexts"},
            {".docker", "machine"},
            {".cargo", "credentials"},
            {".claude", ".credentials.json"},
            {".codex", "auth.json"},
            {".gemini", "oauth_creds.json"},
            {".gemini", "mcp-oauth-tokens.json"},
            {".gemini", "mcp-oauth-tokens-v2.json"},
            {".config", "gh"},
            {".config", "git", "credentials"},
            {".config", "containers", "auth.json"},
    };

    private static final Set<String> EXECUTABLE_EXTENSIONS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            ".apk", ".apks", ".xapk", ".dex", ".odex", ".vdex", ".so", ".elf", ".sh",
            ".exe", ".msi", ".bat", ".cmd", ".ps1", ".vbs", ".js", ".jar", ".py", ".lnk"
    )));

    public interface ConfigSupplier {
        Config get();
    }

    private final ConfigSupplier configSupplier;
    private final String workspaceHome;
    private final String appDataRoot;
    private final String trashRoot;

    public LocalFilesPolicy(ConfigSupplier configSupplier, File workspaceHomeDir, File appDataRootDir, File trashRootDir) {
        this.configSupplier = configSupplier;
        this.workspaceHome = normalizeCanonical(workspaceHomeDir);
        this.appDataRoot = appDataRootDir != null ? normalizeCanonical(appDataRootDir) : "";
        this.trashRoot = trashRootDir != null ? normalizeCanonical(trashRootDir) : "";
    }

    public static File ensureDefaultWorkspace(Context ctx) {
        File ws = new File(ctx.getApplicationContext().getFilesDir(), "muse_workspace");
        if (!ws.exists()) ws.mkdirs();
        new File(ws, "documents").mkdirs();
        new File(ws, "downloads").mkdirs();
        new File(ws, "notes").mkdirs();
        return ws;
    }

    public static File ensureDefaultTrash(Context ctx) {
        File tr = new File(ctx.getApplicationContext().getFilesDir(), "muse_workspace_trash");
        if (!tr.exists()) tr.mkdirs();
        return tr;
    }

    public String getWorkspaceHome() {
        return workspaceHome;
    }

    public String getTrashRoot() {
        return trashRoot;
    }

    public static boolean isReadOnlyCommand(String command) {
        return READ_ONLY_COMMANDS.contains(command);
    }

    public static boolean requiresApproval(String command, Config cfg, boolean taskGrantActive) {
        if (cfg.approvalMode == ApprovalMode.CONFIRM_ALL) {
            return !taskGrantActive || "files.delete".equals(command);
        }
        if (cfg.approvalMode == ApprovalMode.AUTO_ALL) {
            return "files.delete".equals(command) && cfg.confirmPermanentDeleteEvenInAuto;
        }
        if (isReadOnlyCommand(command)) return false;
        if ("files.delete".equals(command)) return true;
        return !taskGrantActive;
    }

    public static boolean isExecutablePath(String path) {
        if (path == null) return false;
        int dot = path.lastIndexOf('.');
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        if (dot <= slash || dot < 0) return false;
        return EXECUTABLE_EXTENSIONS.contains(path.substring(dot).toLowerCase(Locale.ROOT));
    }

    public String expandHomeIfNeeded(String raw) {
        if (raw == null) return "";
        String p = raw.trim();
        if ("~".equals(p)) return workspaceHome;
        if (p.startsWith("~/")) return workspaceHome + File.separator + p.substring(2);
        return p;
    }

    public static boolean isPasswordExportCsv(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return false;
        int len = Math.min(bytes.length, 4096);
        String text;
        // 识别 UTF-32 LE·BE / UTF-16 LE·BE BOM 与无 BOM UTF-16 以及 UTF-8 BOM，杜绝带 BOM 密码导出 CSV 绕过
        if (len >= 4 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE && bytes[2] == 0 && bytes[3] == 0) {
            text = new String(bytes, 4, (len - 4) & ~3, java.nio.charset.Charset.forName("UTF-32LE"));
        } else if (len >= 4 && bytes[0] == 0 && bytes[1] == 0 && (bytes[2] & 0xFF) == 0xFE && (bytes[3] & 0xFF) == 0xFF) {
            text = new String(bytes, 4, (len - 4) & ~3, java.nio.charset.Charset.forName("UTF-32BE"));
        } else if (len >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            text = new String(bytes, 2, (len - 2) & ~1, StandardCharsets.UTF_16LE);
        } else if (len >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            text = new String(bytes, 2, (len - 2) & ~1, StandardCharsets.UTF_16BE);
        } else if (len >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            text = new String(bytes, 3, len - 3, StandardCharsets.UTF_8);
        } else if (looksLikeUtf16Le(bytes, len)) {
            text = new String(bytes, 0, len & ~1, StandardCharsets.UTF_16LE);
        } else if (looksLikeUtf16Be(bytes, len)) {
            text = new String(bytes, 0, len & ~1, StandardCharsets.UTF_16BE);
        } else {
            text = new String(bytes, 0, len, StandardCharsets.UTF_8);
        }
        int lf = text.indexOf('\n');
        int cr = text.indexOf('\r');
        int nl = (lf >= 0 && cr >= 0) ? Math.min(lf, cr) : Math.max(lf, cr);
        String header = (nl >= 0 ? text.substring(0, nl) : text)
                .replace("\uFEFF", "").replace("\0", "").trim().toLowerCase(Locale.ROOT);
        if (header.length() < 10 || !header.contains(",")) return false;
        Set<String> cols = new HashSet<>();
        for (String rawCol : header.split(",")) {
            cols.add(rawCol.replace("\uFEFF", "").replace("\0", "").replace("\"", "").replace("'", "").trim());
        }
        boolean hasPwd = cols.contains("password") || cols.contains("login_password");
        boolean hasUser = cols.contains("username") || cols.contains("login_username") || cols.contains("login name");
        return hasPwd && hasUser;
    }

    private static boolean looksLikeUtf16Le(byte[] b, int len) {
        if (len < 12) return false;
        int sample = Math.min(len & ~1, 64);
        int oddZero = 0, evenZero = 0;
        for (int i = 0; i < sample; i += 2) {
            if (b[i] == 0) evenZero++;
            if (b[i + 1] == 0) oddZero++;
        }
        return oddZero >= (sample / 2) * 3 / 4 && evenZero == 0;
    }

    private static boolean looksLikeUtf16Be(byte[] b, int len) {
        if (len < 12) return false;
        int sample = Math.min(len & ~1, 64);
        int oddZero = 0, evenZero = 0;
        for (int i = 0; i < sample; i += 2) {
            if (b[i] == 0) evenZero++;
            if (b[i + 1] == 0) oddZero++;
        }
        return evenZero >= (sample / 2) * 3 / 4 && oddZero == 0;
    }

    public PathValidation validatePath(String rawPath) {
        return validatePath(rawPath, false);
    }

    public PathValidation validatePath(String rawPath, boolean rejectTopLevelSymlink) {
        if (rawPath == null || rawPath.trim().isEmpty()) {
            return PathValidation.fail("invalid_params", "path is required.");
        }
        String p = rawPath.trim();
        if (p.indexOf('\0') >= 0) {
            return PathValidation.fail("invalid_params", "path contains invalid control characters.");
        }
        if (p.equals("~")) {
            p = workspaceHome;
        } else if (p.startsWith("~/")) {
            p = workspaceHome + File.separator + p.substring(2);
        } else if (!p.startsWith("/") && !new File(p).isAbsolute()) {
            return PathValidation.fail("invalid_params", "path must be an absolute path or start with ~ (" + workspaceHome + ").");
        }

        // 写/改/移/删类操作：在 getCanonicalFile() 跟随符号链接覆写目标路径之前，严禁顶层路径本身为符号链接
        if (rejectTopLevelSymlink) {
            try {
                if (Files.isSymbolicLink(new File(p).toPath().normalize())) {
                    return PathValidation.fail("permission_denied", "Refusing to modify, move, copy, or delete a symbolic link.");
                }
            } catch (Exception ignored) {
            }
        }

        File target;
        String canonical;
        try {
            target = new File(p).getCanonicalFile();
            canonical = trimTrailingSlash(target.getPath());
        } catch (IOException e) {
            return PathValidation.fail("invalid_params", "path could not be canonicalized: " + e.getMessage());
        }

        String[] deny = checkDenylistOnly(canonical);
        if (deny != null) {
            return PathValidation.fail(deny[0], deny[1]);
        }

        Config cfg = configSupplier.get().copy();
        if (cfg.scopeMode == ScopeMode.ALLOWLIST_ONLY) {
            List<String> validAllowed = new ArrayList<>();
            for (String allowed : cfg.allowedFolders) {
                String norm = normalizeCanonicalString(expandHomeIfNeeded(allowed));
                if (!norm.isEmpty()) {
                    if (isWithin(canonical, norm)) {
                        return PathValidation.valid(target, canonical);
                    }
                    if (!validAllowed.contains(norm)) validAllowed.add(norm);
                }
            }
            if (validAllowed.isEmpty()) {
                return PathValidation.fail("permission_denied",
                        "No folders are currently allowed in Muse allowlist mode. Add at least one allowed folder in Muse Local Files settings.");
            }
            return PathValidation.fail("permission_denied",
                    "That path is outside the user's allowed folders in Muse. Allowed folders: " + formatFolderList(validAllowed));
        }

        // 默认 WORKSPACE_WITH_DENYLIST：放行 workspaceHome 以及用户额外添加的授权目录
        if (isWithin(canonical, workspaceHome)) {
            return PathValidation.valid(target, canonical);
        }
        List<String> extraAllowed = new ArrayList<>();
        for (String allowed : cfg.allowedFolders) {
            String norm = normalizeCanonicalString(expandHomeIfNeeded(allowed));
            if (!norm.isEmpty()) {
                if (isWithin(canonical, norm)) {
                    return PathValidation.valid(target, canonical);
                }
                if (!extraAllowed.contains(norm)) extraAllowed.add(norm);
            }
        }
        String extraHint = extraAllowed.isEmpty() ? "" : (" Allowed folders: " + formatFolderList(extraAllowed));
        return PathValidation.fail("permission_denied",
                "That path is outside the Muse workspace (" + workspaceHome + ") and user-allowed folders." + extraHint);
    }

    private static String formatFolderList(List<String> dirs) {
        if (dirs == null || dirs.isEmpty()) return "";
        int limit = Math.min(dirs.size(), 8);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append(", ");
            sb.append(dirs.get(i));
        }
        if (dirs.size() > limit) sb.append(" (+").append(dirs.size() - limit).append(" more)");
        return sb.toString();
    }

    public String[] checkDenylistOnly(String canonical) {
        if (canonical == null || canonical.isEmpty()) {
            return new String[]{"invalid_params", "Empty path."};
        }
        for (String sys : SYSTEM_PREFIXES) {
            if (isWithin(canonical, sys)) {
                return new String[]{"permission_denied", "Android system paths are off-limits to the agent."};
            }
        }
        if (!trashRoot.isEmpty() && isWithin(canonical, trashRoot)) {
            return new String[]{"permission_denied", "The trash folder is off-limits to the agent. Use files.restore instead."};
        }
        // 强制隔离 App 自身私有数据目录（除 workspaceHome 之外的全部内部文件，防止窃取 WebView Cookie / 账号库 / 密钥）
        if (!appDataRoot.isEmpty() && isWithin(canonical, appDataRoot) && !isWithin(canonical, workspaceHome)) {
            return new String[]{"permission_denied", "Muse's own private app data is off-limits to the agent."};
        }

        String[] segs = canonical.split("/");
        for (String seg : segs) {
            if (seg.isEmpty()) continue;
            String lower = seg.toLowerCase(Locale.ROOT);
            if (DENIED_COMPONENTS.contains(lower) || lower.startsWith("app_webview")) {
                return new String[]{"permission_denied", "That path holds credentials or private app data, so it isn't available to the agent."};
            }
        }
        for (String[] run : DENIED_PATH_RUNS) {
            if (containsRun(segs, run)) {
                return new String[]{"permission_denied", "That path holds credentials or tokens, so it isn't available to the agent."};
            }
        }

        if (segs.length > 0) {
            String leaf = segs[segs.length - 1];
            String lowerLeaf = leaf.toLowerCase(Locale.ROOT);
            if (DENIED_FILE_NAMES.contains(lowerLeaf)) {
                return new String[]{"permission_denied", "That file holds credentials or secrets, so it isn't available to the agent."};
            }
            for (String suf : DENIED_SUFFIXES) {
                if (lowerLeaf.endsWith(suf)) {
                    return new String[]{"permission_denied", "That file holds credentials or keystores, so it isn't available to the agent."};
                }
            }
            for (String pre : DENIED_PREFIXES) {
                if (lowerLeaf.startsWith(pre)) {
                    return new String[]{"permission_denied", "That file appears to be a password manager export."};
                }
            }
            if (".env".equals(lowerLeaf) || (lowerLeaf.startsWith(".env.") && !endsWithAny(lowerLeaf, ENV_TEMPLATE_SUFFIXES))) {
                return new String[]{"permission_denied", "That .env file may hold secrets or credentials."};
            }
        }

        // 用户屏蔽目录：仅拦截位于屏蔽目录内部的路径（允许 list/search 其父目录，子项遍历时跳过；
        // 对包含屏蔽目录的父目录执行 rename/trash/delete 由 enclosesProtectedRoot 单独拦截）
        Config cfg = configSupplier.get().copy();
        for (String blk : cfg.blockedFolders) {
            String normBlk = normalizeCanonicalString(expandHomeIfNeeded(blk));
            if (!normBlk.isEmpty() && isWithin(canonical, normBlk)) {
                return new String[]{"permission_denied", "That path is in a folder blocked by the user."};
            }
        }
        return null;
    }

    public boolean enclosesProtectedRoot(String canonicalDir) {
        if (canonicalDir == null || canonicalDir.isEmpty()) return true;
        if (isWithin(workspaceHome, canonicalDir)) return true;
        if (!trashRoot.isEmpty() && isWithin(trashRoot, canonicalDir)) return true;
        if (!appDataRoot.isEmpty() && isWithin(appDataRoot, canonicalDir)) return true;
        Config cfg = configSupplier.get().copy();
        for (String allow : cfg.allowedFolders) {
            String na = normalizeCanonicalString(expandHomeIfNeeded(allow));
            if (!na.isEmpty() && isWithin(na, canonicalDir)) return true;
        }
        for (String blk : cfg.blockedFolders) {
            String nb = normalizeCanonicalString(expandHomeIfNeeded(blk));
            if (!nb.isEmpty() && isWithin(nb, canonicalDir)) return true;
        }
        String[] segs = canonicalDir.split("/");
        for (String seg : segs) {
            if (seg.isEmpty()) continue;
            String lower = seg.toLowerCase(Locale.ROOT);
            if (DENIED_COMPONENTS.contains(lower) || lower.startsWith("app_webview")) return true;
        }
        for (String[] run : DENIED_PATH_RUNS) {
            if (endsWithRunPrefix(segs, run)) return true;
        }
        return false;
    }

    /** 有界检查目录子树中是否存在受保护/凭据项或符号链接（杜绝整目录 rename/trash/delete 洗白或误删 .env/.ssh）。 */
    public String[] checkSubtreeSafeForMutation(File dir, int maxScanItems) {
        String canonicalDir = normalizeCanonical(dir);
        if (enclosesProtectedRoot(canonicalDir)) {
            return new String[]{"permission_denied", "That folder is a root or encloses protected, credential, or blocked directories."};
        }
        if (dir == null || !dir.exists()) return null;
        if (Files.isSymbolicLink(dir.toPath())) {
            return new String[]{"permission_denied", "Moving or deleting symbolic links as folders is refused."};
        }
        Queue<Object[]> queue = new ArrayDeque<>();
        queue.add(new Object[]{dir, 0});
        int scanned = 0;
        while (!queue.isEmpty()) {
            Object[] cur = queue.poll();
            File folder = (File) cur[0];
            int depth = (Integer) cur[1];
            if (depth > 64) {
                return new String[]{"permission_denied", "Folder nesting is too deep to verify safely."};
            }
            File[] children = folder.listFiles();
            if (children == null) {
                return new String[]{"permission_denied", "Folder contains inaccessible entries and cannot be moved or deleted safely."};
            }
            for (File c : children) {
                scanned++;
                if (scanned > maxScanItems) {
                    return new String[]{"invalid_params", "Folder exceeds safe item limit for whole-folder mutation."};
                }
                if (Files.isSymbolicLink(c.toPath())) {
                    return new String[]{"permission_denied", "Folder contains a symbolic link and cannot be moved or deleted as a whole."};
                }
                String cp = normalizeCanonical(c);
                if (checkDenylistOnly(cp) != null) {
                    return new String[]{"permission_denied", "Folder contains protected or credential items and cannot be moved or deleted as a whole."};
                }
                if (c.isDirectory()) {
                    if (enclosesProtectedRoot(cp)) {
                        return new String[]{"permission_denied", "Folder encloses a protected or credential directory."};
                    }
                    queue.add(new Object[]{c, depth + 1});
                }
            }
        }
        return null;
    }

    private static boolean containsRun(String[] segments, String[] run) {
        if (run.length == 0 || segments.length < run.length) return false;
        for (int i = 0; i <= segments.length - run.length; i++) {
            boolean ok = true;
            for (int j = 0; j < run.length; j++) {
                if (!segments[i + j].equalsIgnoreCase(run[j])) {
                    ok = false;
                    break;
                }
            }
            if (ok) return true;
        }
        return false;
    }

    private static boolean endsWithRunPrefix(String[] rawSegs, String[] run) {
        List<String> segs = new ArrayList<>();
        for (String s : rawSegs) {
            if (!s.isEmpty()) segs.add(s);
        }
        if (segs.isEmpty() || run.length == 0) return false;
        int maxPrefix = Math.min(segs.size(), run.length);
        for (int k = 1; k <= maxPrefix; k++) {
            int start = segs.size() - k;
            boolean ok = true;
            for (int j = 0; j < k; j++) {
                if (!segs.get(start + j).equalsIgnoreCase(run[j])) {
                    ok = false;
                    break;
                }
            }
            if (ok) return true;
        }
        return false;
    }

    public static boolean isWithin(String candidate, String root) {
        if (candidate == null || root == null || candidate.isEmpty() || root.isEmpty()) return false;
        String c = trimTrailingSlash(candidate);
        String r = trimTrailingSlash(root);
        // 安卓外部存储（/storage/emulated/0、/sdcard、/mnt/sdcard）与 Windows 主机均不区分大小写，杜绝换大小写绕过屏蔽目录
        boolean ignoreCase = isCaseInsensitivePath(c) || isCaseInsensitivePath(r);
        if (ignoreCase) {
            c = c.toLowerCase(Locale.ROOT);
            r = r.toLowerCase(Locale.ROOT);
        }
        if (c.equals(r)) return true;
        if ("/".equals(r)) return c.startsWith("/");
        return c.startsWith(r + "/");
    }

    private static boolean isCaseInsensitivePath(String normPath) {
        if (File.separatorChar == '\\') return true;
        String lower = normPath.toLowerCase(Locale.ROOT);
        return lower.startsWith("/storage/") || lower.equals("/storage")
                || lower.startsWith("/sdcard/") || lower.equals("/sdcard")
                || lower.startsWith("/mnt/sdcard/") || lower.equals("/mnt/sdcard")
                || lower.startsWith("/mnt/media_rw/");
    }

    public static String normalizeCanonical(File f) {
        if (f == null) return "";
        try {
            return trimTrailingSlash(f.getCanonicalPath());
        } catch (IOException e) {
            return trimTrailingSlash(f.getAbsolutePath());
        }
    }

    public static String normalizeCanonicalString(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "";
        return normalizeCanonical(new File(raw.trim()));
    }

    private static String trimTrailingSlash(String s) {
        if (s == null) return "";
        if (File.separatorChar == '\\') {
            s = s.replace('\\', '/');
        }
        while (s.length() > 1 && s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static boolean endsWithAny(String s, String[] suffixes) {
        for (String suf : suffixes) {
            if (s.endsWith(suf)) return true;
        }
        return false;
    }
}
