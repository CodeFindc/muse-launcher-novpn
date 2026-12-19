package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.Semaphore;

/**
 * 100% 复刻 Muse_6.20.0.0-Windows 全部 13 项本地文件指令（安卓端 Java 实现）：
 * files.list / files.search / files.read / files.write / files.edit / files.mkdir /
 * files.rename / files.copy / files.trash / files.delete / files.restore / files.upload / files.download。
 */
public final class LocalFilesCommandEngine {

    public static final List<String> ALL_COMMANDS = Collections.unmodifiableList(Arrays.asList(
            "files.list", "files.search", "files.read",
            "files.write", "files.edit", "files.mkdir",
            "files.rename", "files.copy",
            "files.trash", "files.delete", "files.restore",
            "files.upload", "files.download"
    ));

    public static final class NodeAttachment {
        public final String name;
        public final String mimeType;
        public final byte[] data;

        public NodeAttachment(String name, String mimeType, byte[] data) {
            this.name = name;
            this.mimeType = mimeType;
            this.data = data;
        }
    }

    public static final class CommandResult {
        public final boolean ok;
        public final JSONObject payload;
        public final String errorCode;
        public final String errorMessage;
        public final List<NodeAttachment> files;
        public final String summary;

        private CommandResult(boolean ok, JSONObject payload, String errorCode, String errorMessage,
                              List<NodeAttachment> files, String summary) {
            this.ok = ok;
            this.payload = payload;
            this.errorCode = errorCode;
            this.errorMessage = errorMessage;
            this.files = files == null ? Collections.emptyList() : files;
            this.summary = summary == null ? "" : summary;
        }

        public static CommandResult success(JSONObject payload, String summary) {
            return new CommandResult(true, payload, null, null, null, summary);
        }

        public static CommandResult success(JSONObject payload, String summary, List<NodeAttachment> files) {
            return new CommandResult(true, payload, null, null, files, summary);
        }

        public static CommandResult fail(String code, String message) {
            return new CommandResult(false, null, code, message, null, message);
        }
    }

    public static final class VmUploadOutcome {
        public final boolean ok;
        public final String uploadedPath;
        public final long bytesWritten;
        public final String error;

        public VmUploadOutcome(boolean ok, String uploadedPath, long bytesWritten, String error) {
            this.ok = ok;
            this.uploadedPath = uploadedPath;
            this.bytesWritten = bytesWritten;
            this.error = error;
        }
    }

    public static final class VmDownloadOutcome {
        public final boolean ok;
        public final byte[] data;
        public final String errorCode;
        public final String errorMessage;

        public VmDownloadOutcome(boolean ok, byte[] data, String errorCode, String errorMessage) {
            this.ok = ok;
            this.data = data;
            this.errorCode = errorCode;
            this.errorMessage = errorMessage;
        }
    }

    public static final class VmStreamDownloadOutcome {
        public final boolean ok;
        public final long bytesWritten;
        public final String errorCode;
        public final String errorMessage;

        public VmStreamDownloadOutcome(boolean ok, long bytesWritten, String errorCode, String errorMessage) {
            this.ok = ok;
            this.bytesWritten = bytesWritten;
            this.errorCode = errorCode;
            this.errorMessage = errorMessage;
        }
    }

    public interface VmFileTransferBridge {
        VmUploadOutcome uploadFileToVm(File localFile, String originalName) throws Exception;
        VmDownloadOutcome downloadFileFromVm(String vmPath, long maxBytes) throws Exception;

        /** 流式落盘下载接口（默认回退内存接口，生产 NoiseVmTransferBridge 覆写为直写磁盘零 50MB 堆缓冲）。 */
        default VmStreamDownloadOutcome downloadFileFromVmToFile(String vmPath, File destTempFile, long maxBytes) throws Exception {
            VmDownloadOutcome out = downloadFileFromVm(vmPath, maxBytes);
            if (!out.ok || out.data == null) {
                return new VmStreamDownloadOutcome(false, 0L, out.errorCode, out.errorMessage);
            }
            try (FileOutputStream fos = new FileOutputStream(destTempFile)) {
                fos.write(out.data);
                fos.getFD().sync();
            }
            return new VmStreamDownloadOutcome(true, out.data.length, null, null);
        }
    }

    private static final class TrashedItem {
        final String originalPath;
        final String trashedPath;
        final boolean isDirectory;

        TrashedItem(String originalPath, String trashedPath, boolean isDirectory) {
            this.originalPath = originalPath;
            this.trashedPath = trashedPath;
            this.isDirectory = isDirectory;
        }
    }

    private static final class FileEntry {
        final String name;
        final String path;
        final long sizeBytes;
        final long modifiedMs;
        final boolean isDirectory;

        FileEntry(String name, String path, long sizeBytes, long modifiedMs, boolean isDirectory) {
            this.name = name;
            this.path = path;
            this.sizeBytes = sizeBytes;
            this.modifiedMs = modifiedMs;
            this.isDirectory = isDirectory;
        }
    }

    private final LocalFilesPolicy policy;
    private final Object trashGate = new Object();
    private final List<TrashedItem> sessionTrash = new ArrayList<>();
    private final Semaphore heavyOpGate = new Semaphore(4, true);

    /** 安全读取 JSONObject 字符串：修复 Android AOSP JSONObject.optString 对 JSON null 返回字面 "null" 的坑。 */
    static String optStr(JSONObject obj, String key, String def) {
        if (obj == null || key == null || obj.isNull(key)) return def;
        String val = obj.optString(key, def);
        return val == null ? def : val;
    }

    public LocalFilesCommandEngine(LocalFilesPolicy policy) {
        this.policy = policy;
    }

    public LocalFilesPolicy getPolicy() {
        return policy;
    }

    /** 构造与 Muse_6.20.0.0-Windows 完全一致的 capabilities.device_commands 注册 JSON（整数 NodeArgType）。 */
    public static JSONObject buildOfficialDeviceCommandsJson(String workspaceHome) {
        return buildOfficialDeviceCommandsJson(workspaceHome, false, Collections.emptyList());
    }

    public static JSONObject buildOfficialDeviceCommandsJson(String workspaceHome, boolean allowlistOnly, List<String> allowedFolders) {
        String home = (workspaceHome == null || workspaceHome.isEmpty()) ? "/workspace" : workspaceHome;
        List<String> allCleanAllowed = new ArrayList<>();
        if (allowedFolders != null) {
            for (String f : allowedFolders) {
                if (f != null && !f.trim().isEmpty()) {
                    String norm = f.trim();
                    if ("~".equals(norm)) {
                        norm = home;
                    } else if (norm.startsWith("~/")) {
                        norm = home + "/" + norm.substring(2);
                    }
                    while (norm.length() > 1 && norm.endsWith("/")) norm = norm.substring(0, norm.length() - 1);
                    if (!allCleanAllowed.contains(norm)) allCleanAllowed.add(norm);
                }
            }
        }
        int shown = Math.min(allCleanAllowed.size(), 8);
        StringBuilder joinedSb = new StringBuilder();
        for (int i = 0; i < shown; i++) {
            if (i > 0) joinedSb.append(", ");
            joinedSb.append(allCleanAllowed.get(i));
        }
        if (allCleanAllowed.size() > shown) {
            joinedSb.append(" (+").append(allCleanAllowed.size() - shown).append(" more)");
        }
        String joinedAllowed = joinedSb.toString();
        String primaryRoot = allowlistOnly
                ? (!allCleanAllowed.isEmpty() ? allCleanAllowed.get(0) : "<allowed-folder>")
                : home;
        String scopeHint;
        if (allowlistOnly) {
            scopeHint = !allCleanAllowed.isEmpty()
                    ? ("Allowlist mode is active; ONLY paths inside these allowed folders are accessible: " + joinedAllowed
                        + ". Start from " + allCleanAllowed.get(0) + " (do not use ~ unless it is inside an allowed folder).")
                    : "Allowlist mode is active, but no allowed folders are configured yet. Ask the user to add an allowed folder in Muse Local Files settings.";
        } else {
            scopeHint = !allCleanAllowed.isEmpty()
                    ? ("~ is the workspace folder (" + home + "). Additional allowed folders: " + joinedAllowed + ".")
                    : ("~ is the workspace folder (" + home + ").");
        }
        JSONObject cmds = new JSONObject();
        try {
            cmds.put("files.list", makeCmd(
                    "List one folder on this Android device. " + scopeHint + " Returns {path, sort, offset, total_count, match_count, scanned_count, truncated, partial, partial_reason?, permission_denied?, next_offset?, entries:[{name, path, size_bytes, modified_at, is_directory}]}.",
                    new Object[][]{{"path", 1, "Absolute folder path on this device, such as " + primaryRoot + ". " + scopeHint}},
                    new Object[][]{
                            {"sort", 1, "size_desc (default), size_asc, modified_desc, modified_asc, or name."},
                            {"limit", 2, "Entries to return (default 20, max 200)."},
                            {"offset", 2, "Zero-based offset, 0-999."}
                    }));

            cmds.put("files.search", makeCmd(
                    "Find or list files and folders on this Android device. " + scopeHint + " Scans stop at 100000 entries or 6 seconds and keep the best 1000 matches. Returns {path, query, recursive, sort, offset, next_offset?, total_count, match_count, scanned_count, truncated, partial, entries:[...]}.",
                    new Object[][]{{"path", 1, "Absolute folder on this device, such as " + primaryRoot + ". " + scopeHint}},
                    new Object[][]{
                            {"query", 1, "Case-insensitive name substring, or whole-name glob with * and ?."},
                            {"recursive", 4, "Search subfolders (default true)."},
                            {"kind", 1, "any (default), file, or folder."},
                            {"extension", 1, "Case-insensitive file extension, such as pdf or .pdf."},
                            {"min_size_bytes", 2, "Inclusive minimum size in bytes."},
                            {"max_size_bytes", 2, "Inclusive maximum size in bytes."},
                            {"modified_after", 1, "Inclusive lower bound, ISO 8601."},
                            {"modified_before", 1, "Inclusive upper bound, ISO 8601."},
                            {"sort", 1, "modified_desc (default), modified_asc, size_desc, size_asc, name, or name_desc."},
                            {"offset", 2, "Zero-based offset, 0-999."},
                            {"limit", 2, "Entries per page (default 50, max 200)."}
                    }));

            cmds.put("files.read", makeCmd(
                    "Read UTF-8 or UTF-16 text from a file on this device. " + scopeHint + " PNG, JPEG, GIF and WebP images up to 3 MB come back as attached files. Returns {ok, path, content, start_line, line_count, total_lines, truncated, next_offset?, truncated_reason?, upload_hint?, eof, size_bytes}.",
                    new Object[][]{{"path", 1, "Absolute file path on this device. " + scopeHint}},
                    new Object[][]{
                            {"offset", 2, "1-indexed line to start from (default 1; start_line accepted)."},
                            {"limit", 2, "Most lines to return (default 2000)."}
                    }));

            cmds.put("files.write", makeCmd(
                    "Create or overwrite a file on this device. " + scopeHint + " Pass exactly one of content (UTF-8 up to 10 MB) or vm_path (file on connected VM up to 50 MB). Parent folder must exist. Returns {ok, path, bytes_written}.",
                    new Object[][]{{"path", 1, "Absolute file path to write, such as " + primaryRoot + "/notes.txt. " + scopeHint}},
                    new Object[][]{
                            {"content", 1, "Full new UTF-8 contents of the file."},
                            {"vm_path", 1, "Path of a regular file on the connected VM, relative to VM home."}
                    }));

            cmds.put("files.edit", makeCmd(
                    "Replace exactly one text snippet in an existing text file in place. " + scopeHint + " Returns {ok, path, bytes_written, replacements}.",
                    new Object[][]{
                            {"path", 1, "Absolute path of the existing file to edit. " + scopeHint},
                            {"old_text", 1, "Exact text to find (must match once)."},
                            {"new_text", 1, "Replacement text."}
                    },
                    new Object[0][]));

            cmds.put("files.mkdir", makeCmd(
                    "Create a folder on this device. " + scopeHint + " Returns {ok, path}.",
                    new Object[][]{{"path", 1, "Absolute folder path to create. " + scopeHint}},
                    new Object[][]{{"create_intermediates", 4, "Create missing parent folders (default false)."}}));

            cmds.put("files.rename", makeCmd(
                    "Move or rename a file or folder on this device. " + scopeHint + " Destination must not exist. Returns {ok, from_path, to_path}.",
                    new Object[][]{
                            {"from_path", 1, "Source absolute path. " + scopeHint},
                            {"to_path", 1, "Destination absolute path. " + scopeHint}
                    },
                    new Object[0][]));

            cmds.put("files.copy", makeCmd(
                    "Copy a file or folder byte for byte. " + scopeHint + " Destination must not exist. Returns {ok, from_path, to_path}.",
                    new Object[][]{
                            {"from_path", 1, "Source absolute path. " + scopeHint},
                            {"to_path", 1, "Destination absolute path. " + scopeHint}
                    },
                    new Object[0][]));

            cmds.put("files.trash", makeCmd(
                    "Move files or folders to a recoverable trash folder. " + scopeHint + " files.restore puts an item back. Returns {ok, permanent, requested_count, removed_count, failed_count, results:[...]}.",
                    new Object[][]{{"paths_json", 1, "JSON array string of 1+ absolute paths, at most 4 KiB. " + scopeHint}},
                    new Object[0][]));

            cmds.put("files.delete", makeCmd(
                    "Permanently delete files or folders; cannot be undone. Prefer files.trash. " + scopeHint + " Returns {ok, permanent, requested_count, removed_count, failed_count, results:[...]}.",
                    new Object[][]{{"paths_json", 1, "JSON array string of 1+ absolute paths, at most 4 KiB. " + scopeHint}},
                    new Object[0][]));

            cmds.put("files.restore", makeCmd(
                    "Restore an item moved by files.trash since Muse started back to its original path. " + scopeHint + " Returns {ok, path}.",
                    new Object[][]{{"path", 1, "Original absolute path reported by files.trash. " + scopeHint}},
                    new Object[0][]));

            cmds.put("files.upload", makeCmd(
                    "Copy a local regular file (up to 50 MB) to the connected VM. " + scopeHint + " Returns {ok, path, uploaded_path, size_bytes}.",
                    new Object[][]{{"path", 1, "Absolute path of the file on this device. " + scopeHint}},
                    new Object[0][]));

            cmds.put("files.download", makeCmd(
                    "Save a file from the connected VM (up to 50 MB) to a new path on this device. Never overwrites and refuses executables/APKs. " + scopeHint + " Returns {ok, vm_path, path, size_bytes, quarantined}.",
                    new Object[][]{
                            {"vm_path", 1, "Path on the VM relative to VM home."},
                            {"path", 1, "New destination path on this device, such as " + primaryRoot + "/report.txt. " + scopeHint}
                    },
                    new Object[0][]));
        } catch (Exception ignored) {
        }
        return cmds;
    }

    private static JSONObject makeCmd(String desc, Object[][] req, Object[][] opt) throws Exception {
        JSONObject cmd = new JSONObject();
        cmd.put("description", desc);
        cmd.put("required", makeSig(req));
        cmd.put("optional", makeSig(opt));
        cmd.put("permissions", new JSONArray());
        cmd.put("timeout_ms", 120_000);
        return cmd;
    }

    private static JSONObject makeSig(Object[][] specs) throws Exception {
        JSONObject sig = new JSONObject();
        for (Object[] s : specs) {
            JSONObject a = new JSONObject();
            a.put("type", (Integer) s[1]);
            a.put("description", (String) s[2]);
            sig.put((String) s[0], a);
        }
        return sig;
    }

    public String describeAction(String command, JSONObject args) {
        if (args == null) args = new JSONObject();
        String path = optStr(args, "path", "");
        String from = optStr(args, "from_path", "");
        String to = optStr(args, "to_path", "");
        String vm = optStr(args, "vm_path", "");
        switch (command) {
            case "files.list": return "列出目录：" + path;
            case "files.search": return "搜索文件：" + path;
            case "files.read": return "读取文件：" + path;
            case "files.write": return vm.isEmpty() ? ("写入文件：" + path) : ("从 VM 写入：" + vm + " → " + path);
            case "files.edit": return "局部编辑：" + path;
            case "files.mkdir": return "新建目录：" + path;
            case "files.rename": return "移动/重命名：" + from + " → " + to;
            case "files.copy": return "复制：" + from + " → " + to;
            case "files.trash": return "移入回收站：" + optStr(args, "paths_json", "");
            case "files.delete": return "⚠ 永久删除：" + optStr(args, "paths_json", "");
            case "files.restore": return "从回收站恢复：" + path;
            case "files.upload": return "上传至 VM：" + path;
            case "files.download": return "从 VM 下载：" + vm + " → " + path;
            default: return command;
        }
    }

    public CommandResult execute(String command, JSONObject args, VmFileTransferBridge vmBridge) {
        if (args == null) args = new JSONObject();
        try {
            switch (command) {
                case "files.list": return executeList(args);
                case "files.search": return executeSearch(args);
                case "files.read": return executeRead(args);
                case "files.write": return executeWrite(args, vmBridge);
                case "files.edit": return executeEdit(args);
                case "files.mkdir": return executeMkdir(args);
                case "files.rename": return executeRename(args);
                case "files.copy": return executeCopy(args);
                case "files.trash": return executeRemoval(args, false);
                case "files.delete": return executeRemoval(args, true);
                case "files.restore": return executeRestore(args);
                case "files.upload": return executeUpload(args, vmBridge);
                case "files.download": return executeDownload(args, vmBridge);
                default: return CommandResult.fail("unsupported_command", "Unsupported command: " + command);
            }
        } catch (SecurityException se) {
            return CommandResult.fail("permission_denied", "OS denied access: " + se.getMessage());
        } catch (IOException ioe) {
            return CommandResult.fail("temporarily_unavailable", "I/O error: " + ioe.getMessage());
        } catch (Exception e) {
            return CommandResult.fail("internal_error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    private CommandResult executeList(JSONObject args) throws Exception {
        LocalFilesPolicy.PathValidation pv = policy.validatePath(optStr(args, "path", ""));
        if (!pv.ok()) return CommandResult.fail(pv.errorCode, pv.errorMessage);
        if (pv.canonicalFile.isFile()) return CommandResult.fail("invalid_params", "That path is a file, not a folder.");
        if (!pv.canonicalFile.exists() || !pv.canonicalFile.isDirectory()) return CommandResult.fail("not_found", "No file or folder exists at that path.");

        String sort = optStr(args, "sort", "size_desc");
        if (!("size_desc".equals(sort) || "size_asc".equals(sort) || "modified_desc".equals(sort)
                || "modified_asc".equals(sort) || "name".equals(sort))) {
            sort = "size_desc";
        }
        int limit = clamp(args.optInt("limit", LocalFilesPolicy.LIST_DEFAULT), 1, LocalFilesPolicy.PAGE_MAX);
        long offset = args.optLong("offset", 0L);
        if (offset < 0 || offset > LocalFilesPolicy.MAX_OFFSET) {
            return CommandResult.fail("invalid_params", "offset must be 0-999.");
        }

        File[] children = pv.canonicalFile.listFiles();
        List<FileEntry> entries = new ArrayList<>();
        int scanned = 0;
        boolean partial = false;
        String partialReason = null;
        boolean permDenied = false;

        if (children == null) {
            permDenied = true;
            partial = true;
            partialReason = "permission_denied";
        } else {
            for (File child : children) {
                scanned++;
                if (child.getName().startsWith(".") || child.isHidden()) continue;
                String cp = LocalFilesPolicy.normalizeCanonical(child);
                // 过滤指向沙箱外或受保护目录的符号链接，杜绝通过 files.list 探测外部元信息
                if (Files.isSymbolicLink(child.toPath())) {
                    if (!policy.validatePath(cp).ok()) continue;
                } else if (policy.checkDenylistOnly(cp) != null) {
                    continue;
                }
                boolean isDir = child.isDirectory();
                entries.add(new FileEntry(child.getName(), cp, isDir ? 0L : child.length(), child.lastModified(), isDir));
                if (scanned >= LocalFilesPolicy.MAX_SCANNED) {
                    partial = true;
                    partialReason = "scan_limit";
                    break;
                }
            }
        }
        sortEntries(entries, sort);
        JSONObject payload = buildPageJson(pv.canonicalPath, sort, (int) offset, limit, entries, scanned, partial, partialReason, permDenied);
        return CommandResult.success(payload, "列出 " + entries.size() + " 项");
    }

    private CommandResult executeSearch(JSONObject args) throws Exception {
        LocalFilesPolicy.PathValidation pv = policy.validatePath(optStr(args, "path", ""));
        if (!pv.ok()) return CommandResult.fail(pv.errorCode, pv.errorMessage);
        if (pv.canonicalFile.isFile()) return CommandResult.fail("invalid_params", "That path is a file, not a folder.");
        if (!pv.canonicalFile.exists() || !pv.canonicalFile.isDirectory()) return CommandResult.fail("not_found", "No file or folder exists at that path.");

        String sort = optStr(args, "sort", "modified_desc");
        if (sort.isEmpty()) sort = "modified_desc";
        String kind = optStr(args, "kind", "any");
        if (kind.isEmpty()) kind = "any";
        if (!("any".equals(kind) || "file".equals(kind) || "folder".equals(kind))) {
            return CommandResult.fail("invalid_params", "kind must be any, file or folder.");
        }
        int limit = clamp(args.optInt("limit", LocalFilesPolicy.SEARCH_DEFAULT), 1, LocalFilesPolicy.PAGE_MAX);
        long offset = args.optLong("offset", 0L);
        if (offset < 0 || offset > LocalFilesPolicy.MAX_OFFSET) {
            return CommandResult.fail("invalid_params", "offset must be 0-999.");
        }
        boolean recursive = args.optBoolean("recursive", true);
        String query = optStr(args, "query", "");
        if (query.length() > 256) {
            return CommandResult.fail("invalid_params", "query must be at most 256 characters.");
        }
        boolean isGlob = !query.isEmpty() && (query.contains("*") || query.contains("?"));
        String collapsedGlob = isGlob ? collapseWildcards(query) : "";
        String ext = optStr(args, "extension", "").trim();
        if (ext.startsWith(".")) ext = ext.substring(1);
        Long minSize = args.has("min_size_bytes") && !args.isNull("min_size_bytes") ? args.optLong("min_size_bytes") : null;
        Long maxSize = args.has("max_size_bytes") && !args.isNull("max_size_bytes") ? args.optLong("max_size_bytes") : null;
        if (minSize != null && maxSize != null && minSize > maxSize) {
            return CommandResult.fail("invalid_params", "min_size_bytes must not exceed max_size_bytes.");
        }
        String rawModAfter = optStr(args, "modified_after", "").trim();
        Long modAfter = null;
        if (!rawModAfter.isEmpty()) {
            modAfter = parseIsoMs(rawModAfter);
            if (modAfter == null) return CommandResult.fail("invalid_params", "modified_after must be a valid ISO 8601 date-time.");
        }
        String rawModBefore = optStr(args, "modified_before", "").trim();
        Long modBefore = null;
        if (!rawModBefore.isEmpty()) {
            modBefore = parseIsoMs(rawModBefore);
            if (modBefore == null) return CommandResult.fail("invalid_params", "modified_before must be a valid ISO 8601 date-time.");
        }

        Queue<File> queue = new ArrayDeque<>();
        queue.add(pv.canonicalFile);
        List<FileEntry> matches = new ArrayList<>();
        int scanned = 0;
        boolean partial = false;
        String partialReason = null;
        boolean permDenied = false;
        long startMs = System.currentTimeMillis();

        while (!queue.isEmpty()) {
            if (System.currentTimeMillis() - startMs >= LocalFilesPolicy.SCAN_BUDGET_MS) {
                partial = true;
                if (partialReason == null) partialReason = "timeout";
                break;
            }
            File cur = queue.poll();
            File[] children = cur != null ? cur.listFiles() : null;
            if (children == null) {
                permDenied = true;
                partial = true;
                if (partialReason == null) partialReason = "permission_denied";
                continue;
            }
            for (File child : children) {
                scanned++;
                if (scanned > LocalFilesPolicy.MAX_SCANNED) {
                    partial = true;
                    if (partialReason == null) partialReason = "scan_limit";
                    queue.clear();
                    break;
                }
                if (System.currentTimeMillis() - startMs >= LocalFilesPolicy.SCAN_BUDGET_MS) {
                    partial = true;
                    if (partialReason == null) partialReason = "timeout";
                    queue.clear();
                    break;
                }
                if (child.getName().startsWith(".") || child.isHidden()) continue;
                if (Files.isSymbolicLink(child.toPath())) continue;
                String cp = LocalFilesPolicy.normalizeCanonical(child);
                if (policy.checkDenylistOnly(cp) != null) continue;
                boolean isDir = child.isDirectory();
                if (isDir && recursive) queue.add(child);

                if ("file".equals(kind) && isDir) continue;
                if ("folder".equals(kind) && !isDir) continue;
                if (!query.isEmpty()) {
                    boolean nameOk = isGlob
                            ? globMatchIgnoreCase(child.getName(), collapsedGlob)
                            : child.getName().toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT));
                    if (!nameOk) continue;
                }
                if (!ext.isEmpty()) {
                    if (isDir) continue;
                    int dot = child.getName().lastIndexOf('.');
                    if (dot < 0 || !child.getName().substring(dot + 1).equalsIgnoreCase(ext)) continue;
                }
                long sz = isDir ? 0L : child.length();
                long lm = child.lastModified();
                if (minSize != null && sz < minSize) continue;
                if (maxSize != null && sz > maxSize) continue;
                if (modAfter != null && lm < modAfter) continue;
                if (modBefore != null && lm > modBefore) continue;

                matches.add(new FileEntry(child.getName(), cp, sz, lm, isDir));
                if (matches.size() >= LocalFilesPolicy.MAX_MATCHES * 2) {
                    sortEntries(matches, sort);
                    matches.subList(LocalFilesPolicy.MAX_MATCHES, matches.size()).clear();
                    partial = true;
                    if (partialReason == null) partialReason = "match_limit";
                }
            }
        }

        sortEntries(matches, sort);
        if (matches.size() > LocalFilesPolicy.MAX_MATCHES) {
            matches.subList(LocalFilesPolicy.MAX_MATCHES, matches.size()).clear();
            partial = true;
            if (partialReason == null) partialReason = "match_limit";
        }
        JSONObject payload = buildPageJson(pv.canonicalPath, sort, (int) offset, limit, matches, scanned, partial, partialReason, permDenied);
        payload.put("query", query);
        payload.put("recursive", recursive);
        return CommandResult.success(payload, "搜索命中 " + matches.size() + " 项");
    }

    private CommandResult executeRead(JSONObject args) throws Exception {
        LocalFilesPolicy.PathValidation pv = policy.validatePath(optStr(args, "path", ""));
        if (!pv.ok()) return CommandResult.fail(pv.errorCode, pv.errorMessage);
        if (pv.canonicalFile.isDirectory()) return CommandResult.fail("invalid_params", "That path is a folder. Use files.list or files.search.");
        if (!pv.canonicalFile.exists()) return CommandResult.fail("not_found", "No file or folder exists at that path.");
        long fileLen = pv.canonicalFile.length();
        if (fileLen > LocalFilesPolicy.MAX_FILE_BYTES) {
            return CommandResult.fail("invalid_params", "That file is over 50 MB. Use files.upload.");
        }

        // 仅读头部 8 KiB 探测密码 CSV / 图片魔数 / 文本编码，绝不将 50 MB 全量载入 Java 堆
        byte[] head = fileLen > 0 ? readHead(pv.canonicalFile, (int) Math.min(8192L, fileLen)) : new byte[0];
        if (LocalFilesPolicy.isPasswordExportCsv(head)) {
            return CommandResult.fail("permission_denied", "That file appears to be a password export.");
        }
        String imgMime = detectSupportedImageMime(head);
        if (imgMime != null) {
            if (fileLen > LocalFilesPolicy.IMAGE_MAX_BYTES) {
                return CommandResult.fail("invalid_params", "That image is over the 3 MB inline image limit. Use files.upload.");
            }
            byte[] imgBytes = readAllBytes(pv.canonicalFile);
            JSONObject payload = new JSONObject();
            payload.put("ok", true);
            payload.put("path", pv.canonicalPath);
            payload.put("mime_type", imgMime);
            payload.put("size_bytes", imgBytes.length);
            return CommandResult.success(payload, "读取图片 " + pv.canonicalFile.getName(),
                    Collections.singletonList(new NodeAttachment(pv.canonicalFile.getName(), imgMime, imgBytes)));
        }

        DetectedEncoding det = detectTextEncoding(head, fileLen);
        if (det == null) {
            return CommandResult.fail("invalid_params", "That file isn't UTF-8 or UTF-16 text and isn't a supported image. Use files.upload.");
        }

        int defOff = args.has("offset") && !args.isNull("offset") ? args.optInt("offset", 1) : args.optInt("start_line", 1);
        int startLine = Math.max(1, defOff);
        int limit = Math.max(1, args.optInt("limit", LocalFilesPolicy.READ_DEFAULT_LINES));

        StringBuilder sb = new StringBuilder();
        int usedBytes = 0;
        int emitted = 0;
        int totalLines = 0;
        boolean truncated = false;
        String truncatedReason = null;
        boolean stopEmitting = false;

        try (FileInputStream fis = new FileInputStream(pv.canonicalFile)) {
            if (det.bomLen > 0) {
                long skipped = 0;
                while (skipped < det.bomLen) {
                    long s = fis.skip(det.bomLen - skipped);
                    if (s <= 0) break;
                    skipped += s;
                }
            }
            CharsetDecoder decoder = det.charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            Reader reader = new InputStreamReader(new BufferedInputStream(fis, 16384), decoder);

            char[] cbuf = new char[8192];
            StringBuilder lineSb = new StringBuilder(256);
            boolean sawAny = false;
            boolean hasCharsOnLine = false;
            boolean endedWithNl = false;
            boolean prevCr = false;
            boolean lineOverflow = false;
            final int maxLineChars = LocalFilesPolicy.READ_MAX_BYTES * 2;

            int n;
            while ((n = reader.read(cbuf, 0, cbuf.length)) != -1) {
                sawAny = true;
                for (int i = 0; i < n; i++) {
                    char c = cbuf[i];
                    if (c == '\0') {
                        return CommandResult.fail("invalid_params", "That file isn't UTF-8 or UTF-16 text and isn't a supported image. Use files.upload.");
                    }
                    if (prevCr) {
                        prevCr = false;
                        if (c == '\n') {
                            endedWithNl = true;
                            continue;
                        }
                    }
                    if (c == '\r' || c == '\n') {
                        totalLines++;
                        if (!stopEmitting && totalLines >= startLine && emitted < limit) {
                            String line = lineSb.toString();
                            int lineBytes = line.getBytes(StandardCharsets.UTF_8).length + (emitted > 0 ? 1 : 0);
                            if (lineOverflow || usedBytes + lineBytes > LocalFilesPolicy.READ_MAX_BYTES) {
                                if (emitted == 0) {
                                    sb.append(clipUtf8(line, LocalFilesPolicy.READ_MAX_BYTES));
                                    emitted = 1;
                                    truncated = true;
                                    truncatedReason = "line_too_long";
                                } else {
                                    truncated = true;
                                    truncatedReason = "byte_limit";
                                }
                                stopEmitting = true;
                            } else {
                                if (emitted > 0) { sb.append('\n'); usedBytes++; }
                                sb.append(line);
                                usedBytes += line.getBytes(StandardCharsets.UTF_8).length;
                                emitted++;
                            }
                        }
                        lineSb.setLength(0);
                        lineOverflow = false;
                        hasCharsOnLine = false;
                        prevCr = (c == '\r');
                        endedWithNl = true;
                    } else {
                        endedWithNl = false;
                        hasCharsOnLine = true;
                        if (!stopEmitting && (totalLines + 1) >= startLine && emitted < limit) {
                            if (lineSb.length() < maxLineChars) lineSb.append(c);
                            else lineOverflow = true;
                        }
                    }
                }
            }
            if (sawAny && (hasCharsOnLine || endedWithNl)) {
                totalLines++;
                if (!stopEmitting && totalLines >= startLine && emitted < limit) {
                    String line = lineSb.toString();
                    int lineBytes = line.getBytes(StandardCharsets.UTF_8).length + (emitted > 0 ? 1 : 0);
                    if (lineOverflow || usedBytes + lineBytes > LocalFilesPolicy.READ_MAX_BYTES) {
                        if (emitted == 0) {
                            sb.append(clipUtf8(line, LocalFilesPolicy.READ_MAX_BYTES));
                            emitted = 1;
                            truncated = true;
                            truncatedReason = "line_too_long";
                        } else {
                            truncated = true;
                            truncatedReason = "byte_limit";
                        }
                    } else {
                        if (emitted > 0) { sb.append('\n'); usedBytes++; }
                        sb.append(line);
                        usedBytes += line.getBytes(StandardCharsets.UTF_8).length;
                        emitted++;
                    }
                }
            }
        } catch (CharacterCodingException e) {
            return CommandResult.fail("invalid_params", "That file isn't UTF-8 or UTF-16 text and isn't a supported image. Use files.upload.");
        }

        if (totalLines > 0 && startLine > totalLines) {
            return CommandResult.fail("invalid_params", "offset is past the end of the file (" + totalLines + " lines).");
        }

        int nextLine = startLine + emitted;
        boolean hasMoreLines = totalLines > 0 && nextLine <= totalLines;
        boolean eof = totalLines == 0 || !hasMoreLines;
        if (!eof && !truncated) truncated = true;

        JSONObject payload = new JSONObject();
        payload.put("ok", true);
        payload.put("path", pv.canonicalPath);
        payload.put("content", sb.toString());
        payload.put("start_line", totalLines == 0 ? 0 : startLine);
        payload.put("line_count", emitted);
        payload.put("total_lines", totalLines);
        payload.put("truncated", truncated);
        payload.put("eof", eof);
        payload.put("size_bytes", fileLen);
        if (truncated) {
            if (hasMoreLines) payload.put("next_offset", nextLine);
            if (truncatedReason != null) payload.put("truncated_reason", truncatedReason);
            payload.put("upload_hint", "Use files.upload with this path to copy the complete file to the VM.");
        }
        return CommandResult.success(payload, "读取 " + pv.canonicalFile.getName() + " (" + emitted + "/" + totalLines + " 行)");
    }

    private CommandResult executeWrite(JSONObject args, VmFileTransferBridge vmBridge) throws Exception {
        boolean hasContent = args.has("content") && !args.isNull("content");
        String rawVm = optStr(args, "vm_path", "");
        boolean hasVm = !rawVm.trim().isEmpty();
        if (!hasContent && !hasVm) return CommandResult.fail("invalid_params", "files.write requires content or vm_path.");
        if (hasContent && hasVm) return CommandResult.fail("invalid_params", "files.write accepts either content or vm_path, not both.");

        LocalFilesPolicy.PathValidation pv = policy.validatePath(optStr(args, "path", ""), true);
        if (!pv.ok()) return CommandResult.fail(pv.errorCode, pv.errorMessage);
        if (pv.canonicalFile.isDirectory()) return CommandResult.fail("invalid_params", "That path is a folder, not a file.");
        if (LocalFilesPolicy.isExecutablePath(pv.canonicalPath)) {
            return CommandResult.fail("permission_denied", "Writing executable files or scripts is refused.");
        }
        File parent = pv.canonicalFile.getParentFile();
        if (parent == null || !parent.exists() || !parent.isDirectory()) {
            return CommandResult.fail("not_found", "Parent folder does not exist. Use files.mkdir first.");
        }

        if (hasVm) {
            String vmPath = normalizeVmRelativePath(rawVm);
            if (vmPath == null) return CommandResult.fail("invalid_params", "vm_path must be a safe relative path inside VM home.");
            if (vmBridge == null) return CommandResult.fail("temporarily_unavailable", "Device is not connected to the VM right now.");
            File tmp = new File(parent, ".muse-vm-write-" + UUID.randomUUID().toString().replace("-", "") + ".tmp");
            try {
                VmStreamDownloadOutcome dl = vmBridge.downloadFileFromVmToFile(vmPath, tmp, LocalFilesPolicy.MAX_FILE_BYTES);
                if (!dl.ok) {
                    if (tmp.exists()) tmp.delete();
                    return CommandResult.fail(dl.errorCode != null ? dl.errorCode : "temporarily_unavailable",
                            dl.errorMessage != null ? dl.errorMessage : "VM download failed.");
                }
                moveTempToDest(tmp, pv.canonicalFile, true);
                JSONObject payload = new JSONObject();
                payload.put("ok", true);
                payload.put("path", pv.canonicalPath);
                payload.put("bytes_written", dl.bytesWritten);
                payload.put("vm_path", vmPath);
                return CommandResult.success(payload, "从 VM 写入 " + pv.canonicalFile.getName() + " (" + dl.bytesWritten + " B)");
            } catch (Exception e) {
                if (tmp.exists()) tmp.delete();
                throw e;
            }
        } else {
            byte[] data = optStr(args, "content", "").getBytes(StandardCharsets.UTF_8);
            if (data.length > LocalFilesPolicy.WRITE_MAX_BYTES) {
                return CommandResult.fail("invalid_params", "content is over 10 MB.");
            }
            writeAtomic(pv.canonicalFile, data);
            JSONObject payload = new JSONObject();
            payload.put("ok", true);
            payload.put("path", pv.canonicalPath);
            payload.put("bytes_written", data.length);
            return CommandResult.success(payload, "写入 " + pv.canonicalFile.getName() + " (" + data.length + " B)");
        }
    }

    private CommandResult executeEdit(JSONObject args) throws Exception {
        LocalFilesPolicy.PathValidation pv = policy.validatePath(optStr(args, "path", ""), true);
        if (!pv.ok()) return CommandResult.fail(pv.errorCode, pv.errorMessage);
        if (pv.canonicalFile.isDirectory()) return CommandResult.fail("invalid_params", "That path is a folder, not a file.");
        if (!pv.canonicalFile.exists()) return CommandResult.fail("not_found", "No file or folder exists at that path.");
        if (LocalFilesPolicy.isExecutablePath(pv.canonicalPath)) {
            return CommandResult.fail("permission_denied", "Editing executable files or scripts is refused.");
        }
        String oldText = optStr(args, "old_text", "");
        if (oldText.isEmpty()) return CommandResult.fail("invalid_params", "old_text is required and must not be empty.");
        if (!args.has("new_text") || args.isNull("new_text")) return CommandResult.fail("invalid_params", "new_text is required.");
        String newText = optStr(args, "new_text", "");
        if (oldText.equals(newText)) return CommandResult.fail("invalid_params", "old_text and new_text are identical.");
        if (pv.canonicalFile.length() > LocalFilesPolicy.WRITE_MAX_BYTES) {
            return CommandResult.fail("invalid_params", "File is over 10 MB, too large to edit in place.");
        }

        byte[] raw;
        heavyOpGate.acquire();
        try {
            raw = readAllBytes(pv.canonicalFile);
        } finally {
            heavyOpGate.release();
        }
        if (LocalFilesPolicy.isPasswordExportCsv(raw)) return CommandResult.fail("permission_denied", "That file appears to be a password export.");
        DecodedText dt = tryDecodeText(raw);
        if (dt == null) return CommandResult.fail("invalid_params", "File is not UTF-8 or UTF-16 text.");

        String normOld = normalizeNewlines(oldText, dt.newline);
        String normNew = normalizeNewlines(newText, dt.newline);
        if (normOld.equals(normNew)) return CommandResult.fail("invalid_params", "old_text and new_text are identical after newline normalization.");

        int first = dt.text.indexOf(normOld);
        if (first < 0) return CommandResult.fail("not_found", "old_text wasn't found in the file.");
        // 从 first + 1 检查二次匹配，防止 "aaa" 匹配 "aaaa" 时漏判重叠重复
        if (dt.text.indexOf(normOld, first + 1) >= 0) {
            return CommandResult.fail("invalid_params", "old_text appears more than once in the file.");
        }
        String updated = dt.text.substring(0, first) + normNew + dt.text.substring(first + normOld.length());
        byte[] encoded = encodeWithBom(updated, dt.charset, dt.bom);
        if (encoded.length > LocalFilesPolicy.MAX_FILE_BYTES) return CommandResult.fail("invalid_params", "Edited file exceeds 50 MB.");
        writeAtomic(pv.canonicalFile, encoded);

        JSONObject payload = new JSONObject();
        payload.put("ok", true);
        payload.put("path", pv.canonicalPath);
        payload.put("bytes_written", encoded.length);
        payload.put("replacements", 1);
        return CommandResult.success(payload, "编辑 " + pv.canonicalFile.getName() + " (1 处替换)");
    }

    private CommandResult executeMkdir(JSONObject args) throws Exception {
        LocalFilesPolicy.PathValidation pv = policy.validatePath(optStr(args, "path", ""), true);
        if (!pv.ok()) return CommandResult.fail(pv.errorCode, pv.errorMessage);
        boolean inter = args.optBoolean("create_intermediates", false);
        if (pv.canonicalFile.isFile()) return CommandResult.fail("invalid_params", "A file is in the way of that folder path.");
        if (pv.canonicalFile.exists()) {
            if (inter) {
                JSONObject ok = new JSONObject();
                ok.put("ok", true);
                ok.put("path", pv.canonicalPath);
                return CommandResult.success(ok, "目录已存在");
            }
            return CommandResult.fail("invalid_params", "That folder already exists.");
        }
        File parent = pv.canonicalFile.getParentFile();
        if (!inter && (parent == null || !parent.exists())) {
            return CommandResult.fail("not_found", "Parent folder does not exist.");
        }
        boolean created = inter ? pv.canonicalFile.mkdirs() : pv.canonicalFile.mkdir();
        if (!created && !pv.canonicalFile.isDirectory()) {
            return CommandResult.fail("temporarily_unavailable", "Could not create folder.");
        }
        JSONObject ok = new JSONObject();
        ok.put("ok", true);
        ok.put("path", pv.canonicalPath);
        return CommandResult.success(ok, "新建目录 " + pv.canonicalPath);
    }

    private CommandResult executeRename(JSONObject args) throws Exception {
        LocalFilesPolicy.PathValidation from = policy.validatePath(optStr(args, "from_path", ""), true);
        if (!from.ok()) return CommandResult.fail(from.errorCode, from.errorMessage);
        LocalFilesPolicy.PathValidation to = policy.validatePath(optStr(args, "to_path", ""), true);
        if (!to.ok()) return CommandResult.fail(to.errorCode, to.errorMessage);
        if (from.canonicalPath.equals(to.canonicalPath)) return CommandResult.fail("invalid_params", "from_path and to_path are the same.");
        if (!from.canonicalFile.exists()) return CommandResult.fail("not_found", "from_path does not exist.");
        if (to.canonicalFile.exists()) return CommandResult.fail("invalid_params", "Destination already exists.");
        if (LocalFilesPolicy.isExecutablePath(to.canonicalPath)) return CommandResult.fail("permission_denied", "Executable extension refused.");
        if (from.canonicalFile.isDirectory()) {
            if (LocalFilesPolicy.isWithin(to.canonicalPath, from.canonicalPath)) {
                return CommandResult.fail("invalid_params", "A folder can't be moved into itself.");
            }
            if (policy.enclosesProtectedRoot(to.canonicalPath)) {
                return CommandResult.fail("permission_denied", "Destination path encloses or targets a protected, credential, root, or blocked folder.");
            }
            String[] subtreeDeny = policy.checkSubtreeSafeForMutation(from.canonicalFile, LocalFilesPolicy.COPY_MAX_ITEMS);
            if (subtreeDeny != null) {
                return CommandResult.fail(subtreeDeny[0], subtreeDeny[1]);
            }
        }
        File parent = to.canonicalFile.getParentFile();
        if (parent == null || !parent.exists()) return CommandResult.fail("not_found", "Destination parent folder does not exist.");

        if (!from.canonicalFile.renameTo(to.canonicalFile)) {
            moveFallback(from.canonicalFile, to.canonicalFile, true);
        }
        JSONObject ok = new JSONObject();
        ok.put("ok", true);
        ok.put("from_path", from.canonicalPath);
        ok.put("to_path", to.canonicalPath);
        return CommandResult.success(ok, "已移动至 " + to.canonicalPath);
    }

    private CommandResult executeCopy(JSONObject args) throws Exception {
        LocalFilesPolicy.PathValidation from = policy.validatePath(optStr(args, "from_path", ""), true);
        if (!from.ok()) return CommandResult.fail(from.errorCode, from.errorMessage);
        LocalFilesPolicy.PathValidation to = policy.validatePath(optStr(args, "to_path", ""), true);
        if (!to.ok()) return CommandResult.fail(to.errorCode, to.errorMessage);
        if (from.canonicalPath.equals(to.canonicalPath)) return CommandResult.fail("invalid_params", "from_path and to_path are the same.");
        if (!from.canonicalFile.exists()) return CommandResult.fail("not_found", "from_path does not exist.");
        if (to.canonicalFile.exists()) return CommandResult.fail("invalid_params", "Destination already exists.");
        if (LocalFilesPolicy.isExecutablePath(to.canonicalPath)) return CommandResult.fail("permission_denied", "Executable extension refused.");
        File parent = to.canonicalFile.getParentFile();
        if (parent == null || !parent.exists()) return CommandResult.fail("not_found", "Destination parent folder does not exist.");

        if (from.canonicalFile.isFile()) {
            if (from.canonicalFile.length() > LocalFilesPolicy.COPY_MAX_BYTES) {
                return CommandResult.fail("invalid_params", "File is over 2 GiB.");
            }
            copySingleFileExclusive(from.canonicalFile, to.canonicalFile);
        } else {
            if (LocalFilesPolicy.isWithin(to.canonicalPath, from.canonicalPath)) {
                return CommandResult.fail("invalid_params", "A folder can't be copied into itself.");
            }
            if (policy.enclosesProtectedRoot(from.canonicalPath)) {
                return CommandResult.fail("permission_denied", "Folder encloses a protected or blocked directory.");
            }
            if (policy.enclosesProtectedRoot(to.canonicalPath)) {
                return CommandResult.fail("permission_denied", "Destination path encloses or targets a protected, credential, root, or blocked folder.");
            }
            long[] stats = new long[]{0L, 0L}; // [items, bytes]
            CommandResult check = validateSubtreeForCopy(from.canonicalFile, to.canonicalFile, stats, 0);
            if (check != null) return check;
            long[] copyStats = new long[]{0L, 0L};
            safeCopyDirectoryRecursive(from.canonicalFile, to.canonicalFile, 0, true, copyStats);
        }

        JSONObject ok = new JSONObject();
        ok.put("ok", true);
        ok.put("from_path", from.canonicalPath);
        ok.put("to_path", to.canonicalPath);
        return CommandResult.success(ok, "已复制至 " + to.canonicalPath);
    }

    private CommandResult executeRemoval(JSONObject args, boolean permanent) throws Exception {
        String raw = optStr(args, "paths_json", "");
        if (raw.trim().isEmpty() || raw.getBytes(StandardCharsets.UTF_8).length > LocalFilesPolicy.PATHS_JSON_MAX_BYTES) {
            return CommandResult.fail("invalid_params", "paths_json must be a JSON array string of 1+ paths, at most 4 KiB.");
        }
        JSONArray arr;
        try {
            arr = new JSONArray(raw);
        } catch (Exception e) {
            return CommandResult.fail("invalid_params", "paths_json is not a valid JSON array.");
        }
        if (arr.length() == 0) return CommandResult.fail("invalid_params", "paths_json must contain at least 1 path.");

        Set<String> seen = new HashSet<>();
        int duplicates = 0;
        int removed = 0;
        int failed = 0;
        JSONArray results = new JSONArray();
        JSONArray deniedPaths = new JSONArray();

        for (int i = 0; i < arr.length(); i++) {
            String rp = arr.isNull(i) ? "" : arr.optString(i, "").trim();
            LocalFilesPolicy.PathValidation pv = policy.validatePath(rp, true);
            if (!pv.ok()) {
                failed++;
                JSONObject r = new JSONObject();
                r.put("path", rp);
                r.put("status", "failed");
                r.put("message", pv.errorMessage);
                results.put(r);
                if ("permission_denied".equals(pv.errorCode)) deniedPaths.put(rp);
                continue;
            }
            if (!seen.add(pv.canonicalPath)) {
                duplicates++;
                continue;
            }
            if (!pv.canonicalFile.exists()) {
                failed++;
                JSONObject r = new JSONObject();
                r.put("path", pv.canonicalPath);
                r.put("status", "failed");
                r.put("message", "No file or folder exists at that path.");
                results.put(r);
                continue;
            }
            if (pv.canonicalFile.isDirectory()) {
                String[] subtreeDeny = policy.checkSubtreeSafeForMutation(pv.canonicalFile, LocalFilesPolicy.COPY_MAX_ITEMS);
                if (subtreeDeny != null) {
                    failed++;
                    if ("permission_denied".equals(subtreeDeny[0])) deniedPaths.put(pv.canonicalPath);
                    JSONObject r = new JSONObject();
                    r.put("path", pv.canonicalPath);
                    r.put("status", "failed");
                    r.put("message", subtreeDeny[1]);
                    results.put(r);
                    continue;
                }
            }

            try {
                if (permanent) {
                    deleteRecursive(pv.canonicalFile);
                    removed++;
                    JSONObject r = new JSONObject();
                    r.put("path", pv.canonicalPath);
                    r.put("status", "removed");
                    results.put(r);
                } else {
                    File trashDir = new File(policy.getTrashRoot());
                    if (!trashDir.exists()) trashDir.mkdirs();
                    File slot = new File(trashDir, System.currentTimeMillis() + "_" + UUID.randomUUID().toString().substring(0, 8));
                    slot.mkdirs();
                    File dst = new File(slot, pv.canonicalFile.getName().isEmpty() ? "item" : pv.canonicalFile.getName());
                    boolean isDir = pv.canonicalFile.isDirectory();
                    if (!pv.canonicalFile.renameTo(dst)) {
                        moveFallback(pv.canonicalFile, dst, true);
                    }
                    synchronized (trashGate) {
                        sessionTrash.add(new TrashedItem(pv.canonicalPath, dst.getAbsolutePath(), isDir));
                    }
                    removed++;
                    JSONObject r = new JSONObject();
                    r.put("path", pv.canonicalPath);
                    r.put("status", "removed");
                    r.put("trashed_path", dst.getAbsolutePath());
                    results.put(r);
                }
            } catch (Exception e) {
                failed++;
                JSONObject r = new JSONObject();
                r.put("path", pv.canonicalPath);
                r.put("status", "failed");
                r.put("message", e.getMessage());
                results.put(r);
            }
        }

        if (removed == 0) {
            return CommandResult.fail("invalid_params", "None of the paths could be removed.");
        }
        JSONObject payload = new JSONObject();
        payload.put("ok", true);
        payload.put("permanent", permanent);
        payload.put("requested_count", results.length());
        payload.put("removed_count", removed);
        payload.put("failed_count", failed);
        payload.put("results", results);
        if (deniedPaths.length() > 0) payload.put("permission_denied_paths", deniedPaths);
        if (duplicates > 0) payload.put("duplicates_ignored", duplicates);
        return CommandResult.success(payload, (permanent ? "永久删除 " : "移入回收站 ") + removed + "/" + results.length() + " 项");
    }

    private CommandResult executeRestore(JSONObject args) throws Exception {
        LocalFilesPolicy.PathValidation pv = policy.validatePath(optStr(args, "path", ""), true);
        if (!pv.ok()) return CommandResult.fail(pv.errorCode, pv.errorMessage);
        if (pv.canonicalFile.exists()) {
            return CommandResult.fail("invalid_params", "Something is at that path again.");
        }
        TrashedItem found = null;
        synchronized (trashGate) {
            for (int i = sessionTrash.size() - 1; i >= 0; i--) {
                if (sessionTrash.get(i).originalPath.equals(pv.canonicalPath)) {
                    // 先原子移除，防止并发 files.restore 重复消费同一记录；失败时放回
                    found = sessionTrash.remove(i);
                    break;
                }
            }
        }
        if (found == null) {
            return CommandResult.fail("permission_denied", "Only items moved by files.trash since Muse started can be restored.");
        }
        File src = new File(found.trashedPath);
        if (!src.exists()) {
            return CommandResult.fail("not_found", "Trashed item no longer exists.");
        }
        try {
            if (src.isDirectory()) {
                if (policy.enclosesProtectedRoot(pv.canonicalPath)) {
                    synchronized (trashGate) { sessionTrash.add(found); }
                    return CommandResult.fail("permission_denied", "Restore target encloses a protected or blocked folder.");
                }
                // 即使同卷 renameTo，也对拟恢复目标子树复核当前黑名单与用户新增屏蔽目录
                CommandResult deny = verifyRestoreSubtreeAllowed(src, pv.canonicalFile, new int[]{0}, 0);
                if (deny != null) {
                    synchronized (trashGate) { sessionTrash.add(found); }
                    return deny;
                }
            }
            File parent = pv.canonicalFile.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            if (!src.renameTo(pv.canonicalFile)) {
                moveFallback(src, pv.canonicalFile, false);
            }
        } catch (Exception e) {
            if (src.exists()) {
                synchronized (trashGate) { sessionTrash.add(found); }
            }
            throw e;
        }
        File slot = src.getParentFile();
        if (slot != null && slot.isDirectory()) {
            File[] rem = slot.listFiles();
            if (rem == null || rem.length == 0) slot.delete();
        }
        JSONObject ok = new JSONObject();
        ok.put("ok", true);
        ok.put("path", pv.canonicalPath);
        return CommandResult.success(ok, "已恢复 " + pv.canonicalPath);
    }

    private CommandResult executeUpload(JSONObject args, VmFileTransferBridge vmBridge) throws Exception {
        LocalFilesPolicy.PathValidation pv = policy.validatePath(optStr(args, "path", ""));
        if (!pv.ok()) return CommandResult.fail(pv.errorCode, pv.errorMessage);
        if (pv.canonicalFile.isDirectory()) return CommandResult.fail("invalid_params", "That path is a folder. Upload files one at a time.");
        if (!pv.canonicalFile.exists()) return CommandResult.fail("not_found", "No file exists at that path.");
        if (pv.canonicalFile.length() > LocalFilesPolicy.MAX_FILE_BYTES) {
            return CommandResult.fail("invalid_params", "That file is over 50 MB, too large to upload.");
        }
        if (pv.canonicalFile.length() > 0) {
            byte[] head = readHead(pv.canonicalFile, 4096);
            if (LocalFilesPolicy.isPasswordExportCsv(head)) {
                return CommandResult.fail("permission_denied", "That file appears to be a password export.");
            }
        }
        if (vmBridge == null) return CommandResult.fail("temporarily_unavailable", "Device is not connected to the VM right now.");
        VmUploadOutcome out = vmBridge.uploadFileToVm(pv.canonicalFile, pv.canonicalFile.getName());
        if (!out.ok || out.uploadedPath == null || out.uploadedPath.isEmpty()) {
            return CommandResult.fail("temporarily_unavailable", out.error != null ? out.error : "VM upload failed.");
        }
        JSONObject payload = new JSONObject();
        payload.put("ok", true);
        payload.put("path", pv.canonicalPath);
        payload.put("uploaded_path", out.uploadedPath);
        payload.put("size_bytes", out.bytesWritten > 0 ? out.bytesWritten : pv.canonicalFile.length());
        return CommandResult.success(payload, "已上传至 VM: " + out.uploadedPath);
    }

    private CommandResult executeDownload(JSONObject args, VmFileTransferBridge vmBridge) throws Exception {
        String vmPath = normalizeVmRelativePath(optStr(args, "vm_path", ""));
        if (vmPath == null) return CommandResult.fail("invalid_params", "vm_path must be a safe relative path inside VM home.");
        LocalFilesPolicy.PathValidation pv = policy.validatePath(optStr(args, "path", ""), true);
        if (!pv.ok()) return CommandResult.fail(pv.errorCode, pv.errorMessage);
        if (pv.canonicalFile.exists()) return CommandResult.fail("invalid_params", "Destination already exists. files.download never overwrites.");
        if (LocalFilesPolicy.isExecutablePath(pv.canonicalPath)) {
            return CommandResult.fail("permission_denied", "Programs, scripts and APKs can't be saved from the VM.");
        }
        File parent = pv.canonicalFile.getParentFile();
        if (parent == null || !parent.exists()) return CommandResult.fail("not_found", "Destination parent folder does not exist.");
        if (vmBridge == null) return CommandResult.fail("temporarily_unavailable", "Device is not connected to the VM right now.");

        File tmp = new File(parent, ".muse-vm-dl-" + UUID.randomUUID().toString().replace("-", "") + ".tmp");
        try {
            VmStreamDownloadOutcome dl = vmBridge.downloadFileFromVmToFile(vmPath, tmp, LocalFilesPolicy.MAX_FILE_BYTES);
            if (!dl.ok) {
                if (tmp.exists()) tmp.delete();
                return CommandResult.fail(dl.errorCode != null ? dl.errorCode : "temporarily_unavailable",
                        dl.errorMessage != null ? dl.errorMessage : "VM download failed.");
            }
            moveTempToDest(tmp, pv.canonicalFile, false);
            JSONObject payload = new JSONObject();
            payload.put("ok", true);
            payload.put("vm_path", vmPath);
            payload.put("path", pv.canonicalPath);
            payload.put("size_bytes", dl.bytesWritten);
            payload.put("quarantined", false);
            return CommandResult.success(payload, "已下载至 " + pv.canonicalFile.getName() + " (" + dl.bytesWritten + " B)");
        } catch (Exception e) {
            if (tmp.exists()) tmp.delete();
            throw e;
        }
    }

    // ------------------- 辅助工具 ------------------- //

    public static String normalizeVmRelativePath(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String p = raw.trim();
        if (p.startsWith("~/")) p = p.substring(2);
        if (p.isEmpty() || p.startsWith("/") || p.contains("\\") || p.indexOf('\0') >= 0) return null;
        if (p.getBytes(StandardCharsets.UTF_8).length > 1024) return null;
        for (int i = 0; i < p.length(); i++) {
            if (Character.isISOControl(p.charAt(i))) return null;
        }
        String[] segs = p.split("/");
        for (String s : segs) {
            if (s.isEmpty() || ".".equals(s) || "..".equals(s)) return null;
        }
        return String.join("/", segs);
    }

    private CommandResult validateSubtreeForCopy(File dir, File dstDir, long[] stats, int depth) {
        if (depth > 64) {
            return CommandResult.fail("permission_denied", "Folder nesting is too deep to copy safely.");
        }
        File[] children = dir.listFiles();
        if (children == null) return CommandResult.fail("permission_denied", "Cannot enumerate folder.");
        for (File c : children) {
            if (Files.isSymbolicLink(c.toPath())) {
                return CommandResult.fail("invalid_params", "Folder holds a symbolic link and can't be copied as a whole.");
            }
            String cp = LocalFilesPolicy.normalizeCanonical(c);
            if (policy.checkDenylistOnly(cp) != null) {
                return CommandResult.fail("permission_denied", "Folder holds protected items.");
            }
            File dstChild = new File(dstDir, c.getName());
            if (policy.checkDenylistOnly(LocalFilesPolicy.normalizeCanonical(dstChild)) != null) {
                return CommandResult.fail("permission_denied", "Destination folder would create protected or credential items.");
            }
            stats[0]++;
            if (c.isFile()) stats[1] += c.length();
            if (stats[0] > LocalFilesPolicy.COPY_MAX_ITEMS || stats[1] > LocalFilesPolicy.COPY_MAX_BYTES) {
                return CommandResult.fail("invalid_params", "Copy exceeds 2 GiB or 50,000 items.");
            }
            if (c.isDirectory()) {
                CommandResult sub = validateSubtreeForCopy(c, dstChild, stats, depth + 1);
                if (sub != null) return sub;
            }
        }
        return null;
    }

    private CommandResult verifyRestoreSubtreeAllowed(File trashedDir, File destDir, int[] scanned, int depth) {
        if (depth > 64) {
            return CommandResult.fail("permission_denied", "Restore folder nesting is too deep.");
        }
        File[] children = trashedDir.listFiles();
        if (children == null) return CommandResult.fail("permission_denied", "Cannot inspect trashed folder.");
        for (File c : children) {
            scanned[0]++;
            if (scanned[0] > LocalFilesPolicy.COPY_MAX_ITEMS) {
                return CommandResult.fail("invalid_params", "Restore folder exceeds maximum item limit.");
            }
            if (Files.isSymbolicLink(c.toPath())) {
                return CommandResult.fail("permission_denied", "Restore folder contains a symbolic link.");
            }
            File dstChild = new File(destDir, c.getName());
            String dstNorm = LocalFilesPolicy.normalizeCanonical(dstChild);
            if (policy.checkDenylistOnly(dstNorm) != null) {
                return CommandResult.fail("permission_denied", "Restore target contains a path now blocked or protected.");
            }
            if (c.isDirectory()) {
                if (policy.enclosesProtectedRoot(dstNorm)) {
                    return CommandResult.fail("permission_denied", "Restore target encloses a protected or blocked folder.");
                }
                CommandResult sub = verifyRestoreSubtreeAllowed(c, dstChild, scanned, depth + 1);
                if (sub != null) return sub;
            }
        }
        return null;
    }

    private void safeCopyDirectoryRecursive(File src, File dst, int depth, boolean checkSourceDenylist, long[] stats) throws IOException {
        if (depth > 64) throw new SecurityException("Folder nesting too deep for copy/move.");
        if (Files.isSymbolicLink(src.toPath())) throw new SecurityException("Refusing to follow symbolic link during directory copy/move.");
        // 原子独占创建目标目录，绝不复用或破坏并发已存在的同名目标目录；仅在本次调用成功创建 dst 且中途失败时回滚清理
        boolean createdDst = false;
        try {
            Files.createDirectory(dst.toPath());
            createdDst = true;
            File[] children = src.listFiles();
            if (children == null) throw new IOException("Cannot enumerate directory: " + src);
            for (File c : children) {
                if (Files.isSymbolicLink(c.toPath())) {
                    throw new SecurityException("Directory contains symbolic link; copy/move refused.");
                }
                File target = new File(dst, c.getName());
                if (checkSourceDenylist && policy.checkDenylistOnly(LocalFilesPolicy.normalizeCanonical(c)) != null) {
                    throw new SecurityException("Directory contains protected or credential items.");
                }
                if (!checkSourceDenylist && policy.checkDenylistOnly(LocalFilesPolicy.normalizeCanonical(target)) != null) {
                    throw new SecurityException("Destination contains protected or credential items.");
                }
                stats[0]++;
                if (stats[0] > LocalFilesPolicy.COPY_MAX_ITEMS) {
                    throw new IOException("Directory exceeds maximum item limit for copy/move.");
                }
                if (c.isDirectory()) {
                    safeCopyDirectoryRecursive(c, target, depth + 1, checkSourceDenylist, stats);
                } else {
                    stats[1] += c.length();
                    if (stats[1] > LocalFilesPolicy.COPY_MAX_BYTES) {
                        throw new IOException("Directory exceeds 2 GiB limit for copy/move.");
                    }
                    copySingleFileExclusive(c, target);
                }
            }
        } catch (IOException | RuntimeException e) {
            if (depth == 0 && createdDst) {
                try { deleteRecursive(dst); } catch (Throwable ignored) {}
            }
            throw e;
        }
    }

    private static void copySingleFile(File src, File dst) throws IOException {
        byte[] buf = new byte[64 * 1024];
        try (FileInputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(dst)) {
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        }
    }

    /** 原子独占复制（先打开源文件再以 CREATE_NEW 创建目标，失败时仅清理自己新建的目标文件，绝不覆盖或误删既有目标）。 */
    private static void copySingleFileExclusive(File src, File dst) throws IOException {
        boolean createdDest = false;
        try (FileInputStream in = new FileInputStream(src);
             java.nio.channels.FileChannel out = java.nio.channels.FileChannel.open(
                     dst.toPath(),
                     java.nio.file.StandardOpenOption.CREATE_NEW,
                     java.nio.file.StandardOpenOption.WRITE)) {
            createdDest = true;
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf, 0, n);
                while (bb.hasRemaining()) out.write(bb);
            }
        } catch (java.nio.file.FileAlreadyExistsException e) {
            throw new IOException("Destination already exists.", e);
        } catch (IOException | RuntimeException e) {
            if (createdDest) {
                try { dst.delete(); } catch (Throwable ignored) {}
            }
            throw e;
        }
    }

    private void moveFallback(File src, File dst, boolean checkSourceDenylist) throws IOException {
        if (Files.isSymbolicLink(src.toPath())) {
            throw new SecurityException("Refusing to move symbolic link across volumes.");
        }
        if (src.isDirectory()) {
            long[] stats = new long[]{0L, 0L};
            // safeCopyDirectoryRecursive 内部保证原子独占建目录，仅在本次新建 dst 且失败时回滚，绝不误删并发既有目标
            safeCopyDirectoryRecursive(src, dst, 0, checkSourceDenylist, stats);
            deleteRecursive(src);
        } else {
            copySingleFileExclusive(src, dst);
            if (!src.delete()) {
                try { dst.delete(); } catch (Throwable ignored) {}
                throw new IOException("Failed to remove source after move: " + src);
            }
        }
    }

    private static void moveTempToDest(File tmp, File dest, boolean overwrite) throws IOException {
        if (!overwrite) {
            // 非覆盖发布（如 files.download）：绝不直接用 POSIX renameTo（会静默覆盖并发新建的同名目标），
            // 优先使用内核原子硬链 createLink，不支持硬链的卷（如 FUSE/FAT32）回退至 O_CREAT|O_EXCL (CREATE_NEW) 写入
            try {
                Files.createLink(dest.toPath(), tmp.toPath());
                tmp.delete();
                return;
            } catch (java.nio.file.FileAlreadyExistsException e) {
                throw new IOException("Destination already exists.", e);
            } catch (UnsupportedOperationException | IOException ignoredLinkUnsupported) {
                // 回退至 CREATE_NEW 原子独占创建：先打开源文件再建目标，任何写入异常或截断均自动清理不完整的 dest
                boolean createdDest = false;
                try (FileInputStream in = new FileInputStream(tmp);
                     java.nio.channels.FileChannel out = java.nio.channels.FileChannel.open(
                             dest.toPath(),
                             java.nio.file.StandardOpenOption.CREATE_NEW,
                             java.nio.file.StandardOpenOption.WRITE)) {
                    createdDest = true;
                    long expectedSize = tmp.length();
                    long copied = 0L;
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf, 0, n);
                        while (bb.hasRemaining()) {
                            copied += out.write(bb);
                        }
                    }
                    if (copied != expectedSize) {
                        throw new IOException("Incomplete atomic copy (" + copied + " vs " + expectedSize + ").");
                    }
                    out.force(false);
                } catch (java.nio.file.FileAlreadyExistsException e) {
                    throw new IOException("Destination already exists.", e);
                } catch (IOException | RuntimeException e) {
                    if (createdDest) {
                        try { dest.delete(); } catch (Throwable ignored) {}
                    }
                    throw e;
                }
                tmp.delete();
                return;
            }
        }
        // 覆盖发布（overwrite == true）：单次 renameTo（POSIX 上已原子覆盖，仅失败时回退流式复制）
        if (!tmp.renameTo(dest)) {
            copySingleFile(tmp, dest);
            tmp.delete();
        }
    }

    private static void deleteRecursive(File f) throws IOException {
        if (f.isDirectory() && !Files.isSymbolicLink(f.toPath())) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        if (f.exists() && !f.delete()) throw new IOException("Failed to delete: " + f);
    }

    private static void writeAtomic(File dest, byte[] data) throws IOException {
        File tmp = new File(dest.getParentFile(), ".muse-write-" + UUID.randomUUID().toString().replace("-", "") + ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(data);
                out.getFD().sync();
            }
            if (!tmp.renameTo(dest)) {
                copySingleFile(tmp, dest);
                tmp.delete();
            }
        } catch (IOException e) {
            if (tmp.exists()) tmp.delete();
            throw e;
        }
    }

    private static byte[] readAllBytes(File f) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(f.length(), 1024 * 1024));
        byte[] buf = new byte[64 * 1024];
        try (FileInputStream in = new FileInputStream(f)) {
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static byte[] readHead(File f, int maxBytes) throws IOException {
        byte[] buf = new byte[maxBytes];
        try (FileInputStream in = new FileInputStream(f)) {
            int n = in.read(buf);
            return n <= 0 ? new byte[0] : (n == maxBytes ? buf : Arrays.copyOf(buf, n));
        }
    }

    private static String detectSupportedImageMime(byte[] b) {
        if (b.length >= 8 && (b[0] & 0xFF) == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47) return "image/png";
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) return "image/jpeg";
        if (b.length >= 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8' && (b[4] == '7' || b[4] == '9') && b[5] == 'a') return "image/gif";
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "image/webp";
        return null;
    }

    private static final class DecodedText {
        final String text;
        final Charset charset;
        final byte[] bom;
        final String newline;

        DecodedText(String text, Charset charset, byte[] bom, String newline) {
            this.text = text;
            this.charset = charset;
            this.bom = bom;
            this.newline = newline;
        }
    }

    private static final class DetectedEncoding {
        final Charset charset;
        final int bomLen;
        final byte[] bom;

        DetectedEncoding(Charset charset, int bomLen, byte[] bom) {
            this.charset = charset;
            this.bomLen = bomLen;
            this.bom = bom;
        }
    }

    private static DetectedEncoding detectTextEncoding(byte[] head, long totalLen) {
        // 显式拒绝 UTF-32 LE/BE，避免把 UTF-32 或二进制误判为 UTF-16
        if (head.length >= 4 && (head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0xFE && head[2] == 0 && head[3] == 0) {
            return null;
        }
        if (head.length >= 4 && head[0] == 0 && head[1] == 0 && (head[2] & 0xFF) == 0xFE && (head[3] & 0xFF) == 0xFF) {
            return null;
        }
        if (head.length >= 2 && (head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0xFE) {
            if ((totalLen - 2) % 2 != 0) return null;
            if (!looksValidUtf16Head(head, StandardCharsets.UTF_16LE)) return null;
            return new DetectedEncoding(StandardCharsets.UTF_16LE, 2, new byte[]{(byte) 0xFF, (byte) 0xFE});
        }
        if (head.length >= 2 && (head[0] & 0xFF) == 0xFE && (head[1] & 0xFF) == 0xFF) {
            if ((totalLen - 2) % 2 != 0) return null;
            if (!looksValidUtf16Head(head, StandardCharsets.UTF_16BE)) return null;
            return new DetectedEncoding(StandardCharsets.UTF_16BE, 2, new byte[]{(byte) 0xFE, (byte) 0xFF});
        }
        boolean utf8Bom = head.length >= 3 && (head[0] & 0xFF) == 0xEF && (head[1] & 0xFF) == 0xBB && (head[2] & 0xFF) == 0xBF;
        int start = utf8Bom ? 3 : 0;
        for (int i = start; i < head.length; i++) {
            if (head[i] == 0) return null;
        }
        return new DetectedEncoding(StandardCharsets.UTF_8, start,
                utf8Bom ? new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF} : new byte[0]);
    }

    private static boolean looksValidUtf16Head(byte[] head, Charset cs) {
        int payloadLen = (head.length - 2) & ~1;
        if (payloadLen <= 0) return true;
        try {
            CharsetDecoder dec = cs.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            String sample;
            try {
                sample = dec.decode(ByteBuffer.wrap(head, 2, payloadLen)).toString();
            } catch (CharacterCodingException ex) {
                if (payloadLen < 2) return false;
                dec.reset();
                sample = dec.decode(ByteBuffer.wrap(head, 2, payloadLen - 2)).toString();
            }
            int badCtrl = 0;
            for (int i = 0; i < sample.length(); i++) {
                char ch = sample.charAt(i);
                if (ch == '\0') return false;
                if (ch < 0x20 && ch != '\r' && ch != '\n' && ch != '\t') badCtrl++;
            }
            return sample.isEmpty() || badCtrl * 20 <= sample.length();
        } catch (Exception e) {
            return false;
        }
    }

    private static DecodedText tryDecodeText(byte[] raw) {
        DetectedEncoding det = detectTextEncoding(raw, raw.length);
        if (det == null) return null;
        try {
            CharBuffer cb = det.charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw, det.bomLen, raw.length - det.bomLen));
            String t = cb.toString();
            if (t.indexOf('\0') >= 0) return null;
            return new DecodedText(t, det.charset, det.bom, detectNewline(t));
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static byte[] encodeWithBom(String text, Charset cs, byte[] bom) {
        byte[] body = text.getBytes(cs);
        if (bom == null || bom.length == 0) return body;
        byte[] all = new byte[bom.length + body.length];
        System.arraycopy(bom, 0, all, 0, bom.length);
        System.arraycopy(body, 0, all, bom.length, body.length);
        return all;
    }

    private static String detectNewline(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\r') return (i + 1 < s.length() && s.charAt(i + 1) == '\n') ? "\r\n" : "\r";
            if (c == '\n') return "\n";
        }
        return "\n";
    }

    private static String normalizeNewlines(String s, String target) {
        return s.replace("\r\n", "\n").replace("\r", "\n").replace("\n", target);
    }

    private static List<String> splitLines(String text) {
        List<String> lines = new ArrayList<>();
        if (text.isEmpty()) return lines;
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\r') {
                lines.add(text.substring(start, i));
                if (i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                start = i + 1;
            } else if (c == '\n') {
                lines.add(text.substring(start, i));
                start = i + 1;
            }
        }
        if (start <= text.length()) lines.add(text.substring(start));
        return lines;
    }

    private static String clipUtf8(String s, int maxBytes) {
        StringBuilder sb = new StringBuilder();
        int used = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            String ch = new String(Character.toChars(cp));
            int len = ch.getBytes(StandardCharsets.UTF_8).length;
            if (used + len > maxBytes) break;
            sb.append(ch);
            used += len;
            i += Character.charCount(cp);
        }
        return sb.toString();
    }

    private static void sortEntries(List<FileEntry> list, String sort) {
        Comparator<FileEntry> cmp;
        switch (sort) {
            case "size_asc":
                cmp = Comparator.comparingLong((FileEntry e) -> e.sizeBytes).thenComparing(e -> e.path);
                break;
            case "size_desc":
                cmp = Comparator.comparingLong((FileEntry e) -> e.sizeBytes).reversed().thenComparing(e -> e.path);
                break;
            case "modified_asc":
                cmp = Comparator.comparingLong((FileEntry e) -> e.modifiedMs).thenComparing(e -> e.path);
                break;
            case "modified_desc":
                cmp = Comparator.comparingLong((FileEntry e) -> e.modifiedMs).reversed().thenComparing(e -> e.path);
                break;
            case "name_desc":
                cmp = Comparator.comparing((FileEntry e) -> e.name, String.CASE_INSENSITIVE_ORDER).reversed();
                break;
            default:
                cmp = Comparator.comparing((FileEntry e) -> e.name, String.CASE_INSENSITIVE_ORDER);
                break;
        }
        list.sort(cmp);
    }

    private static JSONObject buildPageJson(String path, String sort, int offset, int limit,
                                            List<FileEntry> matches, int scanned,
                                            boolean partial, String partialReason, boolean permDenied) throws Exception {
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        iso.setTimeZone(TimeZone.getTimeZone("UTC"));
        JSONArray arr = new JSONArray();
        int end = Math.min(matches.size(), offset + limit);
        for (int i = offset; i < end; i++) {
            FileEntry e = matches.get(i);
            JSONObject obj = new JSONObject();
            obj.put("name", e.name);
            obj.put("path", e.path);
            obj.put("size_bytes", e.sizeBytes);
            obj.put("modified_at", e.modifiedMs > 0 ? iso.format(new Date(e.modifiedMs)) : "");
            obj.put("is_directory", e.isDirectory);
            arr.put(obj);
        }
        int nextOffset = offset + arr.length();
        boolean hasMore = nextOffset < matches.size() && nextOffset <= LocalFilesPolicy.MAX_OFFSET;
        JSONObject res = new JSONObject();
        res.put("path", path);
        res.put("sort", sort);
        res.put("offset", offset);
        res.put("total_count", matches.size());
        res.put("match_count", matches.size());
        res.put("scanned_count", scanned);
        res.put("truncated", hasMore || partial);
        res.put("partial", partial);
        res.put("entries", arr);
        if (hasMore) res.put("next_offset", nextOffset);
        if (permDenied) res.put("permission_denied", true);
        if (partial && partialReason != null) res.put("partial_reason", partialReason);
        return res;
    }

    private static String collapseWildcards(String p) {
        StringBuilder sb = new StringBuilder(p.length());
        boolean prevStar = false;
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c == '*') {
                if (!prevStar) sb.append('*');
                prevStar = true;
            } else {
                sb.append(c);
                prevStar = false;
            }
        }
        return sb.toString();
    }

    /** 无回溯 O(N*M) 迭代通配符匹配（支持 * 与 ?，大小写不敏感，100% 免疫 ReDoS）。 */
    static boolean globMatchIgnoreCase(String text, String pattern) {
        int ti = 0, pi = 0, starIdx = -1, matchIdx = 0;
        int tn = text.length(), pn = pattern.length();
        while (ti < tn) {
            if (pi < pn && (pattern.charAt(pi) == '?'
                    || Character.toUpperCase(pattern.charAt(pi)) == Character.toUpperCase(text.charAt(ti)))) {
                ti++;
                pi++;
            } else if (pi < pn && pattern.charAt(pi) == '*') {
                starIdx = pi++;
                matchIdx = ti;
            } else if (starIdx != -1) {
                pi = starIdx + 1;
                ti = ++matchIdx;
            } else {
                return false;
            }
        }
        while (pi < pn && pattern.charAt(pi) == '*') pi++;
        return pi == pn;
    }

    private static Long parseIsoMs(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String s = raw.trim();
        try {
            return OffsetDateTime.parse(s).toInstant().toEpochMilli();
        } catch (Exception ignored) {
        }
        try {
            return Instant.parse(s).toEpochMilli();
        } catch (Exception e) {
            return null;
        }
    }

    private static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }
}
