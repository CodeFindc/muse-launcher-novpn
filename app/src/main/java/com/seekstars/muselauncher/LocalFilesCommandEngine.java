package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.time.Instant;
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
import java.util.regex.Pattern;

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

    public interface VmFileTransferBridge {
        VmUploadOutcome uploadFileToVm(File localFile, String originalName) throws Exception;
        VmDownloadOutcome downloadFileFromVm(String vmPath, long maxBytes) throws Exception;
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

    public LocalFilesCommandEngine(LocalFilesPolicy policy) {
        this.policy = policy;
    }

    public LocalFilesPolicy getPolicy() {
        return policy;
    }

    /** 构造与 Muse_6.20.0.0-Windows 完全一致的 capabilities.device_commands 注册 JSON（整数 NodeArgType）。 */
    public static JSONObject buildOfficialDeviceCommandsJson(String workspaceHome) {
        String home = (workspaceHome == null || workspaceHome.isEmpty()) ? "/workspace" : workspaceHome;
        JSONObject cmds = new JSONObject();
        try {
            cmds.put("files.list", makeCmd(
                    "List one folder on this Android device. ~ resolves to the isolated workspace (" + home + "). Returns {path, sort, offset, total_count, match_count, scanned_count, truncated, partial, partial_reason?, permission_denied?, next_offset?, entries:[{name, path, size_bytes, modified_at, is_directory}]}.",
                    new Object[][]{{"path", 1, "Absolute folder path on this device. ~ is the workspace folder (" + home + ")."}},
                    new Object[][]{
                            {"sort", 1, "size_desc (default), size_asc, modified_desc, modified_asc, or name."},
                            {"limit", 2, "Entries to return (default 20, max 200)."},
                            {"offset", 2, "Zero-based offset, 0-999."}
                    }));

            cmds.put("files.search", makeCmd(
                    "Find or list files and folders on this Android device (~ = " + home + "). Scans stop at 100000 entries or 6 seconds and keep the best 1000 matches. Returns {path, query, recursive, sort, offset, next_offset?, total_count, match_count, scanned_count, truncated, partial, entries:[...]}.",
                    new Object[][]{{"path", 1, "Absolute folder on this device; ~ is " + home + "."}},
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
                    "Read UTF-8 or UTF-16 text from a file on this device (~ = " + home + "). PNG, JPEG, GIF and WebP images up to 3 MB come back as attached files. Returns {ok, path, content, start_line, line_count, total_lines, truncated, next_offset?, truncated_reason?, upload_hint?, eof, size_bytes}.",
                    new Object[][]{{"path", 1, "Absolute file path (~ = " + home + ")."}},
                    new Object[][]{
                            {"offset", 2, "1-indexed line to start from (default 1; start_line accepted)."},
                            {"limit", 2, "Most lines to return (default 2000)."}
                    }));

            cmds.put("files.write", makeCmd(
                    "Create or overwrite a file on this device (~ = " + home + "). Pass exactly one of content (UTF-8 up to 10 MB) or vm_path (file on connected VM up to 50 MB). Parent folder must exist. Returns {ok, path, bytes_written}.",
                    new Object[][]{{"path", 1, "Absolute file path to write (~ = " + home + ")."}},
                    new Object[][]{
                            {"content", 1, "Full new UTF-8 contents of the file."},
                            {"vm_path", 1, "Path of a regular file on the connected VM, relative to VM home."}
                    }));

            cmds.put("files.edit", makeCmd(
                    "Replace exactly one text snippet in an existing text file in place (~ = " + home + "). Returns {ok, path, bytes_written, replacements}.",
                    new Object[][]{
                            {"path", 1, "Absolute path of the existing file to edit."},
                            {"old_text", 1, "Exact text to find (must match once)."},
                            {"new_text", 1, "Replacement text."}
                    },
                    new Object[0][]));

            cmds.put("files.mkdir", makeCmd(
                    "Create a folder on this device (~ = " + home + "). Returns {ok, path}.",
                    new Object[][]{{"path", 1, "Absolute folder path to create."}},
                    new Object[][]{{"create_intermediates", 4, "Create missing parent folders (default false)."}}));

            cmds.put("files.rename", makeCmd(
                    "Move or rename a file or folder on this device (~ = " + home + "). Destination must not exist. Returns {ok, from_path, to_path}.",
                    new Object[][]{
                            {"from_path", 1, "Source absolute path."},
                            {"to_path", 1, "Destination absolute path."}
                    },
                    new Object[0][]));

            cmds.put("files.copy", makeCmd(
                    "Copy a file or folder byte for byte (~ = " + home + "). Destination must not exist. Returns {ok, from_path, to_path}.",
                    new Object[][]{
                            {"from_path", 1, "Source absolute path."},
                            {"to_path", 1, "Destination absolute path."}
                    },
                    new Object[0][]));

            cmds.put("files.trash", makeCmd(
                    "Move files or folders to a recoverable trash folder (~ = " + home + "). files.restore puts an item back. Returns {ok, permanent, requested_count, removed_count, failed_count, results:[...]}.",
                    new Object[][]{{"paths_json", 1, "JSON array string of 1+ absolute paths, at most 4 KiB."}},
                    new Object[0][]));

            cmds.put("files.delete", makeCmd(
                    "Permanently delete files or folders; cannot be undone. Prefer files.trash. Returns {ok, permanent, requested_count, removed_count, failed_count, results:[...]}.",
                    new Object[][]{{"paths_json", 1, "JSON array string of 1+ absolute paths, at most 4 KiB."}},
                    new Object[0][]));

            cmds.put("files.restore", makeCmd(
                    "Restore an item moved by files.trash since Muse started back to its original path. Returns {ok, path}.",
                    new Object[][]{{"path", 1, "Original absolute path reported by files.trash."}},
                    new Object[0][]));

            cmds.put("files.upload", makeCmd(
                    "Copy a local regular file (up to 50 MB) to the connected VM. Returns {ok, path, uploaded_path, size_bytes}.",
                    new Object[][]{{"path", 1, "Absolute path of the file on this device (~ = " + home + ")."}},
                    new Object[0][]));

            cmds.put("files.download", makeCmd(
                    "Save a file from the connected VM (up to 50 MB) to a new path on this device. Never overwrites and refuses executables/APKs. Returns {ok, vm_path, path, size_bytes, quarantined}.",
                    new Object[][]{
                            {"vm_path", 1, "Path on the VM relative to VM home."},
                            {"path", 1, "New destination path on this device (~ = " + home + ")."}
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
        String path = args.optString("path", "");
        String from = args.optString("from_path", "");
        String to = args.optString("to_path", "");
        String vm = args.optString("vm_path", "");
        switch (command) {
            case "files.list": return "列出目录：" + path;
            case "files.search": return "搜索文件：" + path;
            case "files.read": return "读取文件：" + path;
            case "files.write": return vm.isEmpty() ? ("写入文件：" + path) : ("从 VM 写入：" + vm + " → " + path);
            case "files.edit": return "局部编辑：" + path;
            case "files.mkdir": return "新建目录：" + path;
            case "files.rename": return "移动/重命名：" + from + " → " + to;
            case "files.copy": return "复制：" + from + " → " + to;
            case "files.trash": return "移入回收站：" + args.optString("paths_json", "");
            case "files.delete": return "⚠ 永久删除：" + args.optString("paths_json", "");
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
        LocalFilesPolicy.PathValidation pv = policy.validatePath(args.optString("path", ""));
        if (!pv.ok()) return CommandResult.fail(pv.errorCode, pv.errorMessage);
        if (pv.canonicalFile.isFile()) return CommandResult.fail("invalid_params", "That path is a file, not a folder.");
        if (!pv.canonicalFile.exists() || !pv.canonicalFile.isDirectory()) return CommandResult.fail("not_found", "No file or folder exists at that path.");

        String sort = args.optString("sort", "size_desc");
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
                if (policy.checkDenylistOnly(cp) != null) continue;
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
        LocalFilesPolicy.PathValidation pv = policy.validatePath(args.optString("path", ""));
        if (!pv.ok()) return CommandResult.fail(pv.errorCode, pv.errorMessage);
        if (pv.canonicalFile.isFile()) return CommandResult.fail("invalid_params", "That path is a file, not a folder.");
        if (!pv.canonicalFile.exists() || !pv.canonicalFile.isDirectory()) return CommandResult.fail("not_found", "No file or folder exists at that path.");

        String sort = args.optString("sort", "modified_desc");
        if (sort.isEmpty()) sort = "modified_desc";
        String kind = args.optString("kind", "any");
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
        String query = args.optString("query", "");
        Pattern glob = null;
        if (!query.isEmpty() && (query.contains("*") || query.contains("?"))) {
            StringBuilder rx = new StringBuilder("^");
            for (int i = 0; i < query.length(); i++) {
                char c = query.charAt(i);
                if (c == '*') rx.append(".*");
                else if (c == '?') rx.append('.');
                else rx.append(Pattern.quote(String.valueOf(c)));
            }
            rx.append("$");
            glob = Pattern.compile(rx.toString(), Pattern.CASE_INSENSITIVE);
        }
        String ext = args.optString("extension", "").trim();
        if (ext.startsWith(".")) ext = ext.substring(1);
        Long minSize = args.has("min_size_bytes") && !args.isNull("min_size_bytes") ? args.optLong("min_size_bytes") : null;
        Long maxSize = args.has("max_size_bytes") && !args.isNull("max_size_bytes") ? args.optLong("max_size_bytes") : null;
        if (minSize != null && maxSize != null && minSize > maxSize) {
            return CommandResult.fail("invalid_params", "min_size_bytes must not exceed max_size_bytes.");
        }
        Long modAfter = parseIsoMs(args.optString("modified_after", ""));
        Long modBefore = parseIsoMs(args.optString("modified_before", ""));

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
                if (child.getName().startsWith(".") || child.isHidden()) continue;
                if (Files.isSymbolicLink(child.toPath())) continue;
                String cp = LocalFilesPolicy.normalizeCanonical(child);
                if (policy.checkDenylistOnly(cp) != null) continue;
                boolean isDir = child.isDirectory();
                if (isDir && recursive) queue.add(child);

                if ("file".equals(kind) && isDir) continue;
                if ("folder".equals(kind) && !isDir) continue;
                if (!query.isEmpty()) {
                    boolean nameOk = glob != null
                            ? glob.matcher(child.getName()).matches()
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
        LocalFilesPolicy.PathValidation pv = policy.validatePath(args.optString("path", ""));
        if (!pv.ok()) return CommandResult.fail(pv.errorCode, pv.errorMessage);
        if (pv.canonicalFile.isDirectory()) return CommandResult.fail("invalid_params", "That path is a folder. Use files.list or files.search.");
        if (!pv.canonicalFile.exists()) return CommandResult.fail("not_found", "No file or folder exists at that path.");
        if (pv.canonicalFile.length() > LocalFilesPolicy.MAX_FILE_BYTES) {
            return CommandResult.fail("invalid_params", "That file is over 50 MB. Use files.upload.");
        }

        byte[] raw = readAllBytes(pv.canonicalFile);
        if (LocalFilesPolicy.isPasswordExportCsv(raw)) {
            return CommandResult.fail("permission_denied", "That file appears to be a password export.");
        }
        String imgMime = detectSupportedImageMime(raw);
        if (imgMime != null) {
            if (raw.length > LocalFilesPolicy.IMAGE_MAX_BYTES) {
                return CommandResult.fail("invalid_params", "That image is over the 3 MB inline image limit. Use files.upload.");
            }
            JSONObject payload = new JSONObject();
            payload.put("ok", true);
            payload.put("path", pv.canonicalPath);
            payload.put("mime_type", imgMime);
            payload.put("size_bytes", raw.length);
            return CommandResult.success(payload, "读取图片 " + pv.canonicalFile.getName(),
                    Collections.singletonList(new NodeAttachment(pv.canonicalFile.getName(), imgMime, raw)));
        }

        DecodedText dt = tryDecodeText(raw);
        if (dt == null) {
            return CommandResult.fail("invalid_params", "That file isn't UTF-8 or UTF-16 text and isn't a supported image. Use files.upload.");
        }

        int defOff = args.has("offset") ? args.optInt("offset", 1) : args.optInt("start_line", 1);
        int startLine = Math.max(1, defOff);
        int limit = Math.max(1, args.optInt("limit", LocalFilesPolicy.READ_DEFAULT_LINES));
        List<String> lines = splitLines(dt.text);
        int totalLines = lines.size();
        if (totalLines > 0 && startLine > totalLines) {
            return CommandResult.fail("invalid_params", "offset is past the end of the file (" + totalLines + " lines).");
        }

        StringBuilder sb = new StringBuilder();
        int usedBytes = 0;
        int emitted = 0;
        boolean truncated = false;
        String truncatedReason = null;

        for (int idx = startLine - 1; idx < totalLines && emitted < limit; idx++) {
            String line = lines.get(idx);
            int lineBytes = line.getBytes(StandardCharsets.UTF_8).length + (emitted > 0 ? 1 : 0);
            if (usedBytes + lineBytes > LocalFilesPolicy.READ_MAX_BYTES) {
                if (emitted == 0) {
                    sb.append(clipUtf8(line, LocalFilesPolicy.READ_MAX_BYTES));
                    emitted = 1;
                    truncated = true;
                    truncatedReason = "line_too_long";
                } else {
                    truncated = true;
                    truncatedReason = "byte_limit";
                }
                break;
            }
            if (emitted > 0) {
                sb.append('\n');
                usedBytes++;
            }
            sb.append(line);
            usedBytes += line.getBytes(StandardCharsets.UTF_8).length;
            emitted++;
        }

        int nextLine = startLine + emitted;
        boolean eof = totalLines == 0 || (nextLine > totalLines && !"line_too_long".equals(truncatedReason));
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
        payload.put("size_bytes", raw.length);
        if (truncated) {
            if (!eof) payload.put("next_offset", nextLine);
            if (truncatedReason != null) payload.put("truncated_reason", truncatedReason);
            payload.put("upload_hint", "Use files.upload with this path to copy the complete file to the VM.");
        }
        return CommandResult.success(payload, "读取 " + pv.canonicalFile.getName() + " (" + emitted + "/" + totalLines + " 行)");
    }

    private CommandResult executeWrite(JSONObject args, VmFileTransferBridge vmBridge) throws Exception {
        boolean hasContent = args.has("content") && !args.isNull("content");
        String rawVm = args.optString("vm_path", "");
        boolean hasVm = !rawVm.trim().isEmpty();
        if (!hasContent && !hasVm) return CommandResult.fail("invalid_params", "files.write requires content or vm_path.");
        if (hasContent && hasVm) return CommandResult.fail("invalid_params", "files.write accepts either content or vm_path, not both.");

        LocalFilesPolicy.PathValidation pv = policy.validatePath(args.optString("path", ""));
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
            VmDownloadOutcome dl = vmBridge.downloadFileFromVm(vmPath, LocalFilesPolicy.MAX_FILE_BYTES);
            if (!dl.ok || dl.data == null) {
                return CommandResult.fail(dl.errorCode != null ? dl.errorCode : "temporarily_unavailable",
                        dl.errorMessage != null ? dl.errorMessage : "VM download failed.");
            }
            writeAtomic(pv.canonicalFile, dl.data);
            JSONObject payload = new JSONObject();
            payload.put("ok", true);
            payload.put("path", pv.canonicalPath);
            payload.put("bytes_written", dl.data.length);
            payload.put("vm_path", vmPath);
            return CommandResult.success(payload, "从 VM 写入 " + pv.canonicalFile.getName() + " (" + dl.data.length + " B)");
        } else {
            byte[] data = args.optString("content", "").getBytes(StandardCharsets.UTF_8);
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
        LocalFilesPolicy.PathValidation pv = policy.validatePath(args.optString("path", ""));
        if (!pv.ok()) return CommandResult.fail(pv.errorCode, pv.errorMessage);
        if (pv.canonicalFile.isDirectory()) return CommandResult.fail("invalid_params", "That path is a folder, not a file.");
        if (!pv.canonicalFile.exists()) return CommandResult.fail("not_found", "No file or folder exists at that path.");
        if (LocalFilesPolicy.isExecutablePath(pv.canonicalPath)) {
            return CommandResult.fail("permission_denied", "Editing executable files or scripts is refused.");
        }
        String oldText = args.optString("old_text", "");
        if (oldText.isEmpty()) return CommandResult.fail("invalid_params", "old_text is required and must not be empty.");
        if (!args.has("new_text") || args.isNull("new_text")) return CommandResult.fail("invalid_params", "new_text is required.");
        String newText = args.optString("new_text", "");
        if (oldText.equals(newText)) return CommandResult.fail("invalid_params", "old_text and new_text are identical.");
        if (pv.canonicalFile.length() > LocalFilesPolicy.MAX_FILE_BYTES) return CommandResult.fail("invalid_params", "File is over 50 MB.");

        byte[] raw = readAllBytes(pv.canonicalFile);
        if (LocalFilesPolicy.isPasswordExportCsv(raw)) return CommandResult.fail("permission_denied", "That file appears to be a password export.");
        DecodedText dt = tryDecodeText(raw);
        if (dt == null) return CommandResult.fail("invalid_params", "File is not UTF-8 or UTF-16 text.");

        String normOld = normalizeNewlines(oldText, dt.newline);
        String normNew = normalizeNewlines(newText, dt.newline);
        if (normOld.equals(normNew)) return CommandResult.fail("invalid_params", "old_text and new_text are identical after newline normalization.");

        int first = dt.text.indexOf(normOld);
        if (first < 0) return CommandResult.fail("not_found", "old_text wasn't found in the file.");
        if (dt.text.indexOf(normOld, first + normOld.length()) >= 0) {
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
        LocalFilesPolicy.PathValidation pv = policy.validatePath(args.optString("path", ""));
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
        LocalFilesPolicy.PathValidation from = policy.validatePath(args.optString("from_path", ""));
        if (!from.ok()) return CommandResult.fail(from.errorCode, from.errorMessage);
        LocalFilesPolicy.PathValidation to = policy.validatePath(args.optString("to_path", ""));
        if (!to.ok()) return CommandResult.fail(to.errorCode, to.errorMessage);
        if (from.canonicalPath.equals(to.canonicalPath)) return CommandResult.fail("invalid_params", "from_path and to_path are the same.");
        if (!from.canonicalFile.exists()) return CommandResult.fail("not_found", "from_path does not exist.");
        if (to.canonicalFile.exists()) return CommandResult.fail("invalid_params", "Destination already exists.");
        if (LocalFilesPolicy.isExecutablePath(to.canonicalPath)) return CommandResult.fail("permission_denied", "Executable extension refused.");
        if (from.canonicalFile.isDirectory()) {
            if (LocalFilesPolicy.isWithin(to.canonicalPath, from.canonicalPath)) {
                return CommandResult.fail("invalid_params", "A folder can't be moved into itself.");
            }
            if (policy.enclosesProtectedRoot(from.canonicalPath)) {
                return CommandResult.fail("permission_denied", "Folder encloses a protected or blocked directory.");
            }
        }
        File parent = to.canonicalFile.getParentFile();
        if (parent == null || !parent.exists()) return CommandResult.fail("not_found", "Destination parent folder does not exist.");

        if (!from.canonicalFile.renameTo(to.canonicalFile)) {
            moveFallback(from.canonicalFile, to.canonicalFile);
        }
        JSONObject ok = new JSONObject();
        ok.put("ok", true);
        ok.put("from_path", from.canonicalPath);
        ok.put("to_path", to.canonicalPath);
        return CommandResult.success(ok, "已移动至 " + to.canonicalPath);
    }

    private CommandResult executeCopy(JSONObject args) throws Exception {
        LocalFilesPolicy.PathValidation from = policy.validatePath(args.optString("from_path", ""));
        if (!from.ok()) return CommandResult.fail(from.errorCode, from.errorMessage);
        LocalFilesPolicy.PathValidation to = policy.validatePath(args.optString("to_path", ""));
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
            copySingleFile(from.canonicalFile, to.canonicalFile);
        } else {
            if (LocalFilesPolicy.isWithin(to.canonicalPath, from.canonicalPath)) {
                return CommandResult.fail("invalid_params", "A folder can't be copied into itself.");
            }
            if (policy.enclosesProtectedRoot(from.canonicalPath)) {
                return CommandResult.fail("permission_denied", "Folder encloses a protected or blocked directory.");
            }
            long[] stats = new long[]{0L, 0L}; // [items, bytes]
            CommandResult check = validateSubtreeForCopy(from.canonicalFile, stats);
            if (check != null) return check;
            copyDirectoryRecursive(from.canonicalFile, to.canonicalFile);
        }

        JSONObject ok = new JSONObject();
        ok.put("ok", true);
        ok.put("from_path", from.canonicalPath);
        ok.put("to_path", to.canonicalPath);
        return CommandResult.success(ok, "已复制至 " + to.canonicalPath);
    }

    private CommandResult executeRemoval(JSONObject args, boolean permanent) throws Exception {
        String raw = args.optString("paths_json", "");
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
            String rp = arr.optString(i, "").trim();
            LocalFilesPolicy.PathValidation pv = policy.validatePath(rp);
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
            if (pv.canonicalFile.isDirectory() && policy.enclosesProtectedRoot(pv.canonicalPath)) {
                failed++;
                deniedPaths.put(pv.canonicalPath);
                JSONObject r = new JSONObject();
                r.put("path", pv.canonicalPath);
                r.put("status", "failed");
                r.put("message", "Folder encloses protected paths.");
                results.put(r);
                continue;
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
                        moveFallback(pv.canonicalFile, dst);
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
        LocalFilesPolicy.PathValidation pv = policy.validatePath(args.optString("path", ""));
        if (!pv.ok()) return CommandResult.fail(pv.errorCode, pv.errorMessage);
        if (pv.canonicalFile.exists()) {
            return CommandResult.fail("invalid_params", "Something is at that path again.");
        }
        TrashedItem found = null;
        synchronized (trashGate) {
            for (int i = sessionTrash.size() - 1; i >= 0; i--) {
                if (sessionTrash.get(i).originalPath.equals(pv.canonicalPath)) {
                    found = sessionTrash.get(i);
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
        File parent = pv.canonicalFile.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        if (!src.renameTo(pv.canonicalFile)) {
            moveFallback(src, pv.canonicalFile);
        }
        synchronized (trashGate) {
            sessionTrash.remove(found);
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
        LocalFilesPolicy.PathValidation pv = policy.validatePath(args.optString("path", ""));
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
        String vmPath = normalizeVmRelativePath(args.optString("vm_path", ""));
        if (vmPath == null) return CommandResult.fail("invalid_params", "vm_path must be a safe relative path inside VM home.");
        LocalFilesPolicy.PathValidation pv = policy.validatePath(args.optString("path", ""));
        if (!pv.ok()) return CommandResult.fail(pv.errorCode, pv.errorMessage);
        if (pv.canonicalFile.exists()) return CommandResult.fail("invalid_params", "Destination already exists. files.download never overwrites.");
        if (LocalFilesPolicy.isExecutablePath(pv.canonicalPath)) {
            return CommandResult.fail("permission_denied", "Programs, scripts and APKs can't be saved from the VM.");
        }
        File parent = pv.canonicalFile.getParentFile();
        if (parent == null || !parent.exists()) return CommandResult.fail("not_found", "Destination parent folder does not exist.");
        if (vmBridge == null) return CommandResult.fail("temporarily_unavailable", "Device is not connected to the VM right now.");

        VmDownloadOutcome dl = vmBridge.downloadFileFromVm(vmPath, LocalFilesPolicy.MAX_FILE_BYTES);
        if (!dl.ok || dl.data == null) {
            return CommandResult.fail(dl.errorCode != null ? dl.errorCode : "temporarily_unavailable",
                    dl.errorMessage != null ? dl.errorMessage : "VM download failed.");
        }
        writeAtomic(pv.canonicalFile, dl.data);
        JSONObject payload = new JSONObject();
        payload.put("ok", true);
        payload.put("vm_path", vmPath);
        payload.put("path", pv.canonicalPath);
        payload.put("size_bytes", dl.data.length);
        payload.put("quarantined", false);
        return CommandResult.success(payload, "已下载至 " + pv.canonicalFile.getName() + " (" + dl.data.length + " B)");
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

    private CommandResult validateSubtreeForCopy(File dir, long[] stats) {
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
            stats[0]++;
            if (c.isFile()) stats[1] += c.length();
            if (stats[0] > LocalFilesPolicy.COPY_MAX_ITEMS || stats[1] > LocalFilesPolicy.COPY_MAX_BYTES) {
                return CommandResult.fail("invalid_params", "Copy exceeds 2 GiB or 50,000 items.");
            }
            if (c.isDirectory()) {
                CommandResult sub = validateSubtreeForCopy(c, stats);
                if (sub != null) return sub;
            }
        }
        return null;
    }

    private static void copyDirectoryRecursive(File src, File dst) throws IOException {
        if (!dst.exists() && !dst.mkdirs()) throw new IOException("mkdir failed: " + dst);
        File[] children = src.listFiles();
        if (children == null) return;
        for (File c : children) {
            File target = new File(dst, c.getName());
            if (c.isDirectory()) copyDirectoryRecursive(c, target);
            else copySingleFile(c, target);
        }
    }

    private static void copySingleFile(File src, File dst) throws IOException {
        byte[] buf = new byte[64 * 1024];
        try (FileInputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(dst)) {
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        }
    }

    private static void moveFallback(File src, File dst) throws IOException {
        if (src.isDirectory()) {
            copyDirectoryRecursive(src, dst);
            deleteRecursive(src);
        } else {
            copySingleFile(src, dst);
            if (!src.delete()) throw new IOException("Failed to remove source after move: " + src);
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

    private static DecodedText tryDecodeText(byte[] raw) {
        if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE) {
            String t = new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16LE);
            return new DecodedText(t, StandardCharsets.UTF_16LE, new byte[]{(byte) 0xFF, (byte) 0xFE}, detectNewline(t));
        }
        if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFE && (raw[1] & 0xFF) == 0xFF) {
            String t = new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16BE);
            return new DecodedText(t, StandardCharsets.UTF_16BE, new byte[]{(byte) 0xFE, (byte) 0xFF}, detectNewline(t));
        }
        boolean utf8Bom = raw.length >= 3 && (raw[0] & 0xFF) == 0xEF && (raw[1] & 0xFF) == 0xBB && (raw[2] & 0xFF) == 0xBF;
        int start = utf8Bom ? 3 : 0;
        for (int i = start; i < raw.length; i++) {
            if (raw[i] == 0) return null;
        }
        try {
            CharBuffer cb = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw, start, raw.length - start));
            String t = cb.toString();
            return new DecodedText(t, StandardCharsets.UTF_8,
                    utf8Bom ? new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF} : new byte[0],
                    detectNewline(t));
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

    private static Long parseIsoMs(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        try {
            return Instant.parse(raw.trim()).toEpochMilli();
        } catch (Exception e) {
            return null;
        }
    }

    private static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }
}
