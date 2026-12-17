package com.seekstars.muselauncher;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

public class FileManagerActivity extends AppCompatActivity {

    public static final String EXTRA_ACCOUNT_ID = "account_id";

    private static final String PREF_NAME = "jarvis_fs_prefs";
    private static final String KEY_BASE_URL_PREFIX = "base_url_";
    private static final String KEY_JWT_ENC_PREFIX = "vm_jwt_enc_";
    private static final long PROGRESS_THROTTLE_MS = 100L;

    private TextView tvTitle;
    private EditText etBaseUrl;
    private EditText etJwt;
    private EditText etPath;
    private LinearLayout layoutConfig;
    private ProgressBar pbProgress;
    private TextView tvStatus;
    private ListView lvEntries;

    private AccountsStore accountsStore;
    private Account currentAccount;
    private long accountId = -1L;
    private final ProxyCrypto proxyCrypto = new ProxyCrypto();

    private final List<JarvisFsClient.FsEntry> entries = new ArrayList<>();
    private ArrayAdapter<JarvisFsClient.FsEntry> adapter;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicLong listRequestSeq = new AtomicLong(0);

    private ActivityResultLauncher<Intent> pickFilesLauncher;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_file_manager);

        tvTitle = findViewById(R.id.tvFmTitle);
        etBaseUrl = findViewById(R.id.etFmBaseUrl);
        etJwt = findViewById(R.id.etFmJwt);
        etPath = findViewById(R.id.etFmPath);
        layoutConfig = findViewById(R.id.layoutFmConfig);
        pbProgress = findViewById(R.id.pbFmProgress);
        tvStatus = findViewById(R.id.tvFmStatus);
        lvEntries = findViewById(R.id.lvFmEntries);

        Button btnBack = findViewById(R.id.btnFmBack);
        Button btnConfigToggle = findViewById(R.id.btnFmConfigToggle);
        Button btnSaveConfig = findViewById(R.id.btnFmSaveConfig);
        Button btnUp = findViewById(R.id.btnFmUp);
        Button btnRefresh = findViewById(R.id.btnFmRefresh);
        Button btnUpload = findViewById(R.id.btnFmUpload);

        accountsStore = new AccountsStore(this);
        long passedId = getIntent().getLongExtra(EXTRA_ACCOUNT_ID, -1L);
        if (passedId <= 0) {
            passedId = accountsStore.getCurrentId();
        }
        accountId = passedId;
        for (Account a : accountsStore.all()) {
            if (a.id == accountId) {
                currentAccount = a;
                break;
            }
        }
        if (currentAccount != null) {
            tvTitle.setText("Jarvis 文件管理 · " + currentAccount.name);
        }

        // 启动时异步清理历史遗留的临时上传分片
        executor.execute(this::cleanupStaleTempUploads);

        SharedPreferences sp = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
        String baseKey = KEY_BASE_URL_PREFIX + accountId;
        String jwtKey = KEY_JWT_ENC_PREFIX + accountId;
        String savedBase = sp.getString(baseKey, "");
        String savedEncJwt = sp.getString(jwtKey, "");
        etBaseUrl.setText(savedBase);

        // 后台解密 Keystore 密文，避免主线程 TEE IPC 卡顿
        if (!savedEncJwt.isEmpty()) {
            executor.execute(() -> {
                String decrypted = proxyCrypto.decrypt(savedEncJwt);
                runUiSafe(() -> {
                    if (decrypted != null && !decrypted.isEmpty()) {
                        etJwt.setText(decrypted);
                        if (buildClient() != null) {
                            refreshDirectory();
                        }
                    } else {
                        layoutConfig.setVisibility(View.VISIBLE);
                        tvStatus.setText("凭据解密失败，请重新输入 VM_JWT");
                    }
                });
            });
        } else {
            layoutConfig.setVisibility(View.VISIBLE);
        }

        adapter = new ArrayAdapter<JarvisFsClient.FsEntry>(this, android.R.layout.simple_list_item_2, android.R.id.text1, entries) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View v = super.getView(position, convertView, parent);
                TextView t1 = v.findViewById(android.R.id.text1);
                TextView t2 = v.findViewById(android.R.id.text2);
                JarvisFsClient.FsEntry item = entries.get(position);
                t1.setText((item.isDir ? "[目录] " : "[文件] ") + item.name);
                t1.setTextColor(item.isDir ? 0xFF93C5FD : 0xFFF3F4F6);
                t2.setText(item.isDir ? item.path : (formatSize(item.size) + "  •  " + item.path));
                t2.setTextColor(0xFF9CA3AF);
                return v;
            }
        };
        lvEntries.setAdapter(adapter);

        pickFilesLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() != RESULT_OK || result.getData() == null) return;
                    List<Uri> uris = new ArrayList<>();
                    Intent data = result.getData();
                    if (data.getClipData() != null) {
                        ClipData clip = data.getClipData();
                        for (int i = 0; i < clip.getItemCount(); i++) {
                            uris.add(clip.getItemAt(i).getUri());
                        }
                    } else if (data.getData() != null) {
                        uris.add(data.getData());
                    }
                    if (!uris.isEmpty()) {
                        uploadUris(uris);
                    }
                }
        );

        btnBack.setOnClickListener(v -> finish());
        btnConfigToggle.setOnClickListener(v ->
                layoutConfig.setVisibility(layoutConfig.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
        btnSaveConfig.setOnClickListener(v -> {
            String rawBase = etBaseUrl.getText().toString().trim();
            String jwt = etJwt.getText().toString().trim();
            String resolved = JarvisFsClient.jarvisHttpBaseUrl(rawBase);
            if (resolved == null || jwt.isEmpty()) {
                Toast.makeText(this, "请填写有效的 https:// 或 wss:// 网关地址及 VM_JWT", Toast.LENGTH_SHORT).show();
                return;
            }
            executor.execute(() -> {
                String encJwt = proxyCrypto.encrypt(jwt);
                if (encJwt == null || encJwt.isEmpty()) {
                    runUiSafe(() -> Toast.makeText(this, "Keystore 加密失败，未保存明文凭据", Toast.LENGTH_LONG).show());
                    return;
                }
                sp.edit().putString(baseKey, resolved).putString(jwtKey, encJwt).apply();
                runUiSafe(() -> {
                    etBaseUrl.setText(resolved);
                    layoutConfig.setVisibility(View.GONE);
                    refreshDirectory();
                });
            });
        });

        btnUp.setOnClickListener(v -> {
            String cur = etPath.getText().toString().trim();
            while (cur.endsWith("/") && cur.length() > 1) cur = cur.substring(0, cur.length() - 1);
            int idx = cur.lastIndexOf('/');
            if (idx > 0) {
                etPath.setText(cur.substring(0, idx));
                refreshDirectory();
            }
        });

        btnRefresh.setOnClickListener(v -> refreshDirectory());

        btnUpload.setOnClickListener(v -> {
            if (buildClient() == null) {
                layoutConfig.setVisibility(View.VISIBLE);
                Toast.makeText(this, "请先保存账号凭据", Toast.LENGTH_SHORT).show();
                return;
            }
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            pickFilesLauncher.launch(intent);
        });

        lvEntries.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= entries.size()) return;
            JarvisFsClient.FsEntry item = entries.get(position);
            if (item.isDir) {
                etPath.setText(item.path);
                refreshDirectory();
            } else {
                showFileActions(item);
            }
        });
    }

    private void runUiSafe(Runnable r) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            r.run();
        });
    }

    private void cleanupStaleTempUploads() {
        File cacheDir = getCacheDir();
        if (cacheDir == null || !cacheDir.isDirectory()) return;
        File[] files = cacheDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f != null && f.isFile() && f.getName().startsWith("fm_up_")) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    private JarvisFsClient buildClient() {
        String rawBase = etBaseUrl.getText().toString().trim();
        String jwt = etJwt.getText().toString().trim();
        String resolved = JarvisFsClient.jarvisHttpBaseUrl(rawBase);
        if (resolved == null || jwt.isEmpty()) return null;
        String rawProxy = currentAccount != null ? currentAccount.proxy : null;
        return new JarvisFsClient(resolved, jwt, rawProxy);
    }

    private void refreshDirectory() {
        JarvisFsClient client = buildClient();
        if (client == null) {
            tvStatus.setText("未配置有效凭据");
            return;
        }
        String path = etPath.getText().toString().trim();
        if (path.isEmpty()) path = JarvisFsClient.UPLOAD_PATH_PREFIX;
        final String targetPath = path;
        final long reqId = listRequestSeq.incrementAndGet();
        tvStatus.setText("正在加载: " + targetPath);

        executor.execute(() -> {
            JarvisFsClient.ListResult res = client.listDirectory(targetPath, null);
            runUiSafe(() -> {
                if (reqId != listRequestSeq.get()) return;
                if (res.ok) {
                    entries.clear();
                    entries.addAll(res.entries);
                    adapter.notifyDataSetChanged();
                    tvStatus.setText("目录 " + targetPath + "（共 " + entries.size() + " 项）");
                } else {
                    tvStatus.setText("加载失败: " + res.message);
                }
            });
        });
    }

    private void uploadUris(List<Uri> uris) {
        JarvisFsClient client = buildClient();
        if (client == null) return;
        String currentDir = etPath.getText().toString().trim();
        if (currentDir.isEmpty()) currentDir = JarvisFsClient.UPLOAD_PATH_PREFIX;
        if (!currentDir.endsWith("/")) currentDir += "/";
        final String dirPrefix = currentDir;

        pbProgress.setVisibility(View.VISIBLE);
        pbProgress.setProgress(0);

        executor.execute(() -> {
            int okCount = 0;
            int total = uris.size();
            long maxBytes = AttachmentStagingHelper.DEFAULT_MAX_FILE_BYTES;
            for (int i = 0; i < total; i++) {
                if (isFinishing() || isDestroyed()) break;
                Uri uri = uris.get(i);
                String name = queryDisplayName(uri);
                String safeName = JarvisFsClient.sanitizeFilename(name);
                final int idx = i + 1;
                File temp = new File(getCacheDir(), "fm_up_" + System.currentTimeMillis() + "_" + safeName);
                try {
                    long copied = 0L;
                    try (InputStream in = getContentResolver().openInputStream(uri);
                         OutputStream out = new BufferedOutputStream(new FileOutputStream(temp), JarvisFsClient.COPY_BUFFER)) {
                        if (in == null) throw new IOException("无法读取文件");
                        byte[] buf = new byte[JarvisFsClient.COPY_BUFFER];
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            copied += n;
                            if (copied > maxBytes) {
                                throw new IOException("文件超过上限 (" + formatSize(maxBytes) + ")");
                            }
                            out.write(buf, 0, n);
                        }
                    }
                    if (copied <= 0) {
                        throw new IOException("空文件跳过");
                    }
                    String remotePath = dirPrefix + safeName;
                    final long[] lastUpdateMs = {0L};
                    final int[] lastPct = {-1};
                    JarvisFsClient.WriteResult wr = client.uploadFile(temp, remotePath, null, true, false, null,
                            (sent, all) -> {
                                int pct = all > 0 ? (int) ((sent * 100L) / all) : 0;
                                long now = SystemClock.uptimeMillis();
                                if (pct != lastPct[0] && (now - lastUpdateMs[0] >= PROGRESS_THROTTLE_MS || pct == 100)) {
                                    lastUpdateMs[0] = now;
                                    lastPct[0] = pct;
                                    runUiSafe(() -> {
                                        pbProgress.setProgress(pct);
                                        tvStatus.setText(String.format(Locale.US, "上传中 (%d/%d): %s (%d%%)", idx, total, safeName, pct));
                                    });
                                }
                            });
                    if (wr.ok) {
                        okCount++;
                    } else {
                        String errMsg = wr.message;
                        runUiSafe(() -> Toast.makeText(this, "上传失败: " + errMsg, Toast.LENGTH_SHORT).show());
                    }
                } catch (Exception e) {
                    String errMsg = e.getMessage();
                    runUiSafe(() -> Toast.makeText(this, "上传异常: " + errMsg, Toast.LENGTH_SHORT).show());
                } finally {
                    if (temp.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        temp.delete();
                    }
                }
            }
            final int finalOk = okCount;
            runUiSafe(() -> {
                pbProgress.setVisibility(View.GONE);
                tvStatus.setText(String.format(Locale.US, "上传完成: %d/%d 成功", finalOk, total));
                refreshDirectory();
            });
        });
    }

    private void showFileActions(JarvisFsClient.FsEntry entry) {
        if (isFinishing() || isDestroyed()) return;
        String[] actions = {"下载到系统下载目录", "生成 chat.stream 帧", "复制远程路径", "重命名", "删除"};
        new AlertDialog.Builder(this)
                .setTitle(entry.name)
                .setItems(actions, (dialog, which) -> {
                    if (which == 0) downloadEntry(entry);
                    else if (which == 1) promptChatStreamFrame(entry);
                    else if (which == 2) copyToClipboard(entry.path);
                    else if (which == 3) promptRename(entry);
                    else if (which == 4) confirmDelete(entry);
                })
                .show();
    }

    private void promptChatStreamFrame(JarvisFsClient.FsEntry entry) {
        if (isFinishing() || isDestroyed()) return;
        EditText input = new EditText(this);
        input.setHint("输入附带对话内容（可留空）");
        new AlertDialog.Builder(this)
                .setTitle("生成 chat.stream 帧")
                .setView(input)
                .setPositiveButton("生成", (d, w) -> {
                    String text = input.getText().toString().trim();
                    List<JarvisFsClient.AttachmentResult> list = new ArrayList<>();
                    list.add(new JarvisFsClient.AttachmentResult(entry.path, "application/octet-stream", entry.name, entry.size));
                    String acceptLang = currentAccount != null ? currentAccount.fpLanguage : null;
                    String frameJson = JarvisFsClient.buildChatStreamFrame(text, list, null, null, acceptLang);
                    if (isFinishing() || isDestroyed()) return;
                    new AlertDialog.Builder(this)
                            .setTitle("chat.stream 帧")
                            .setMessage(frameJson)
                            .setPositiveButton("复制", (dd, ww) -> copyToClipboard(frameJson))
                            .setNegativeButton("关闭", null)
                            .show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void downloadEntry(JarvisFsClient.FsEntry entry) {
        JarvisFsClient client = buildClient();
        if (client == null) return;
        String safeFileName = JarvisFsClient.sanitizeFilename(entry.name);
        String customTreeUri = accountsStore != null ? accountsStore.getDownloadTreeUri() : "";

        pbProgress.setVisibility(View.VISIBLE);
        pbProgress.setProgress(0);
        tvStatus.setText("准备下载: " + safeFileName);

        executor.execute(() -> {
            MediaDownloadHelper.PendingMedia pending = null;
            try {
                MediaDownloadHelper.Destination dest = MediaDownloadHelper.resolveDestination(
                        "https://jarvis.local/" + safeFileName, null, "application/octet-stream", safeFileName);
                pending = MediaDownloadHelper.openPendingDownload(getApplicationContext(), dest, customTreeUri);

                final long[] lastUpdateMs = {0L};
                final int[] lastPct = {-1};
                boolean ok = client.downloadToStream(entry.path, pending.out, (recv, total) -> {
                    int pct = total > 0 ? (int) ((recv * 100L) / total) : 0;
                    long now = SystemClock.uptimeMillis();
                    if (pct != lastPct[0] && (now - lastUpdateMs[0] >= PROGRESS_THROTTLE_MS || pct == 100)) {
                        lastUpdateMs[0] = now;
                        lastPct[0] = pct;
                        runUiSafe(() -> {
                            pbProgress.setProgress(pct);
                            tvStatus.setText("下载中: " + safeFileName + " (" + pct + "%)");
                        });
                    }
                });
                if (ok) {
                    MediaDownloadHelper.SavedMedia saved = pending.commit();
                    pending = null;
                    String savedDesc = saved.destination.relativePath + "/" + saved.destination.fileName;
                    runUiSafe(() -> {
                        pbProgress.setVisibility(View.GONE);
                        tvStatus.setText("已保存到: " + savedDesc);
                        Toast.makeText(this, "下载完成: " + saved.destination.fileName, Toast.LENGTH_SHORT).show();
                    });
                } else {
                    pending.abort();
                    pending = null;
                    runUiSafe(() -> {
                        pbProgress.setVisibility(View.GONE);
                        tvStatus.setText("下载失败");
                    });
                }
            } catch (Exception e) {
                if (pending != null) pending.abort();
                String errMsg = e.getMessage();
                runUiSafe(() -> {
                    pbProgress.setVisibility(View.GONE);
                    tvStatus.setText("下载异常: " + errMsg);
                });
            }
        });
    }

    private void promptRename(JarvisFsClient.FsEntry entry) {
        if (isFinishing() || isDestroyed()) return;
        EditText input = new EditText(this);
        input.setText(entry.name);
        new AlertDialog.Builder(this)
                .setTitle("重命名")
                .setView(input)
                .setPositiveButton("确定", (d, w) -> {
                    String newName = JarvisFsClient.sanitizeFilename(input.getText().toString().trim());
                    if (newName.isEmpty()) return;
                    int slash = entry.path.lastIndexOf('/');
                    String destPath = (slash >= 0 ? entry.path.substring(0, slash + 1) : "") + newName;
                    JarvisFsClient client = buildClient();
                    if (client == null) return;
                    executor.execute(() -> {
                        JarvisFsClient.WriteResult r = client.rename(entry.path, destPath, false);
                        runUiSafe(() -> {
                            tvStatus.setText(r.ok ? "重命名成功" : ("重命名失败: " + r.message));
                            if (r.ok) refreshDirectory();
                        });
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmDelete(JarvisFsClient.FsEntry entry) {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this)
                .setTitle("确认删除")
                .setMessage("确定删除 " + entry.path + " 吗？")
                .setPositiveButton("删除", (d, w) -> {
                    JarvisFsClient client = buildClient();
                    if (client == null) return;
                    executor.execute(() -> {
                        JarvisFsClient.WriteResult r = client.deleteFile(entry.path, false);
                        runUiSafe(() -> {
                            tvStatus.setText(r.ok ? "已删除" : ("删除失败: " + r.message));
                            if (r.ok) refreshDirectory();
                        });
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void copyToClipboard(String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("path", text));
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
        }
    }

    private String queryDisplayName(Uri uri) {
        String name = "upload_" + System.currentTimeMillis();
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0 && c.getString(idx) != null) {
                    name = c.getString(idx);
                }
            }
        } catch (Exception ignored) {
        }
        return name;
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024 * 1024 * 1024) return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        executor.shutdownNow();
    }
}
