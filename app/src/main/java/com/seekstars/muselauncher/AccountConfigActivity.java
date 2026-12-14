package com.seekstars.muselauncher;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.View;
import android.webkit.HttpAuthHandler;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 账号配置页：头像（文字/图片） / 名称 / 代理 / 标签，代理测活，桌面快捷方式 */
public class AccountConfigActivity extends AppCompatActivity {

    private static final String TEST_URL = "https://www.gstatic.com/generate_204";
    /** 出口 IP 查询（ipwho.is HTTPS，无需 key）：测活成功后在同一 WebView 加载，走同一代理（含 407 账密应答） */
    private static final String IP_LOOKUP_URL = "https://ipwho.is/?fields=success,ip,country";
    private static final long TEST_TIMEOUT_MS = 10000;
    /** Clash 本地监听端口扫描范围：7890..7899，由 ProxyProbe 逐口判定 HTTP / SOCKS5 协议 */
    static final int CLASH_PORT_START = 7890;
    static final int CLASH_PORT_END = 7899;

    private AccountsStore store;
    private ProxySubscriptionStore subStore;
    private Account account;
    private MergedPoolStore poolStore;
    private MergedPoolStore.MergedAccountPool pool;
    private boolean isPoolMode;
    private String initialPoolProxy = "";
    private String initialPoolAvatar = "";

    private android.widget.FrameLayout tileFrame;
    private TextView avatarStatus;
    private TextView avatarClearBtn;
    private EditText avatarInput;
    private EditText nameInput;
    private EditText proxyInput;
    private EditText tagsInput;
    private TextView pickNodeBtn;
    private TextView detectBtn;
    private TextView testBtn;
    private TextView testStatus;
    private TextView proxyNodeBadge;
    private String selectedProxySubId = "";
    private String selectedProxyNodeName = "";
    private boolean updatingProxyProgrammatically = false;
    private View fpCard;
    private TextView fpSummaryView;
    private TextView fpDeviceBtn;
    private TextView fpTimezoneBtn;
    private TextView fpLanguageBtn;
    private String draftFpSeed = "";
    private String draftFpTimezone = "";
    private String draftFpLanguage = "";
    private String draftFpDeviceModel = "";

    /** 头像图片草稿：选择后仅驻内存预览，点保存才写盘（失败/取消不污染正在使用的配置） */
    private byte[] pendingPng;
    private Bitmap pendingPreview;
    private boolean pendingClear;
    private Uri importingUri;
    private Thread imageThread;
    private int imageGeneration;
    private boolean importing;

    private ActivityResultLauncher<String[]> pickImage;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable timeoutRunnable;
    private WebView testWebView;
    private boolean testing = false;
    private boolean detecting = false;
    private boolean didTestProxy = false;
    private boolean didSaveConfig = false;
    private boolean sessionFpOrProxyChanged = false;
    /** 测活两阶段：generate_204 通过后，第二阶段在同一 WebView 加载出口 IP 查询页 */
    private boolean ipLookupStage = false;
    /** proxy_save 调试模式：测活通过后自动入库（免触摸配置代理） */
    private boolean pendingSave = false;
    /** 测活时代理 URL 内嵌的账密（供 407 挑战应答） */
    private String[] testCreds;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        SingBoxBridge.init(this);
        store = new AccountsStore(this);
        subStore = ProxySubscriptionStore.getInstance(this);
        LocaleHelper.applyLanguage(store.getLanguage());
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_config);

        String poolId = getIntent().getStringExtra("pool_id");
        if (poolId != null && !poolId.isEmpty()) {
            isPoolMode = true;
            try {
                poolStore = new MergedPoolStore(new java.io.File(getFilesDir(), "merged_pools"));
                pool = poolStore.getPool(poolId);
            } catch (Exception ignored) {
                pool = null;
            }
            if (pool == null) {
                finish();
                return;
            }
        } else {
            long id = getIntent().getLongExtra("account_id", -1L);
            account = store.findById(id);
            if (account == null) {
                finish();
                return;
            }
        }

        tileFrame = findViewById(R.id.cfgTile);
        avatarStatus = findViewById(R.id.cfgAvatarStatus);
        avatarClearBtn = findViewById(R.id.cfgAvatarClear);
        avatarInput = findViewById(R.id.cfgAvatar);
        nameInput = findViewById(R.id.cfgName);
        proxyInput = findViewById(R.id.cfgProxy);
        tagsInput = findViewById(R.id.cfgTags);
        pickNodeBtn = findViewById(R.id.cfgProxyPickNode);
        detectBtn = findViewById(R.id.cfgProxyDetect);
        testBtn = findViewById(R.id.cfgProxyTest);
        testStatus = findViewById(R.id.cfgProxyStatus);
        proxyNodeBadge = findViewById(R.id.cfgProxyNodeBadge);

        findViewById(R.id.cfgBack).setOnClickListener(v -> finish());
        findViewById(R.id.cfgSave).setOnClickListener(v -> save());
        if (pickNodeBtn != null) pickNodeBtn.setOnClickListener(v -> openNodePicker());
        testBtn.setOnClickListener(v -> testProxy());
        detectBtn.setOnClickListener(v -> detectProxy());

        // 头像图片：系统文件选择器（位图 + SVG），解码裁方后仅存草稿，保存时才写盘
        pickImage = registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
            if (uri != null) onImagePicked(uri);
        });
        findViewById(R.id.cfgAvatarPick).setOnClickListener(v ->
                pickImage.launch(new String[]{"image/*", "image/svg+xml"}));
        avatarClearBtn.setOnClickListener(v -> {
            cancelImageImport();
            pendingPng = null;
            pendingPreview = null;
            pendingClear = true;
            updateTile();
        });
        findViewById(R.id.cfgShortcut).setOnClickListener(v -> createShortcut());

        if (isPoolMode) {
            Account activeMember = store.findById(pool.activeAccountId);
            String initAvatar = pool.avatar != null && !pool.avatar.isEmpty()
                    ? pool.avatar : (activeMember != null ? activeMember.avatar : "m");
            String initProxy = pool.proxy != null && !pool.proxy.isEmpty()
                    ? pool.proxy : (activeMember != null && activeMember.proxy != null ? activeMember.proxy : "");
            initialPoolAvatar = AvatarTile.normalize(initAvatar);
            initialPoolProxy = initProxy;
            avatarInput.setText(initAvatar);
            nameInput.setText(pool.name);
            proxyInput.setText(initProxy);
            tagsInput.setText(TextUtils.join(", ", pool.tags));
        } else {
            avatarInput.setText(account.avatar);
            nameInput.setText(account.name);
            proxyInput.setText(account.proxy);
            selectedProxySubId = account.proxySubId != null ? account.proxySubId : "";
            selectedProxyNodeName = account.proxyNodeName != null ? account.proxyNodeName : "";
            draftFpSeed = account.fpSeed != null ? account.fpSeed : "";
            draftFpTimezone = account.fpTimezone != null ? account.fpTimezone : "";
            draftFpLanguage = account.fpLanguage != null ? account.fpLanguage : "";
            draftFpDeviceModel = account.fpDeviceModel != null ? account.fpDeviceModel : "";
            tagsInput.setText(TextUtils.join(", ", account.tags));
        }
        fpCard = findViewById(R.id.cfgFpCard);
        fpSummaryView = findViewById(R.id.cfgFpSummary);
        fpDeviceBtn = findViewById(R.id.cfgFpDevice);
        fpTimezoneBtn = findViewById(R.id.cfgFpTimezone);
        fpLanguageBtn = findViewById(R.id.cfgFpLanguage);
        TextView fpResetBtn = findViewById(R.id.cfgFpReset);
        if (fpCard != null) {
            fpCard.setVisibility(isPoolMode ? View.GONE : View.VISIBLE);
        }
        if (!isPoolMode && account != null) {
            updateFingerprintUi();
            if (fpResetBtn != null) {
                fpResetBtn.setOnClickListener(v -> {
                    draftFpSeed = FingerprintProfile.generateSeed();
                    updateFingerprintUi();
                    Toast.makeText(this, "已生成新设备指纹种子，保存后生效", Toast.LENGTH_SHORT).show();
                });
            }
            if (fpDeviceBtn != null) {
                fpDeviceBtn.setOnClickListener(v -> showDeviceModelPicker());
            }
            if (fpTimezoneBtn != null) {
                fpTimezoneBtn.setOnClickListener(v -> showTimezonePicker());
            }
            if (fpLanguageBtn != null) {
                fpLanguageBtn.setOnClickListener(v -> showLanguagePicker());
            }
        }
        updateProxyNodeBadge();
        proxyInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                if (updatingProxyProgrammatically) return;
                String raw = s.toString().trim();
                ProxyNode matched = subStore != null ? subStore.findNodeByRawUri(raw) : null;
                if (matched != null) {
                    selectedProxySubId = matched.subscriptionId;
                    selectedProxyNodeName = matched.displayName();
                } else {
                    selectedProxySubId = "";
                    String name = ProxyUriParser.extractDisplayName(raw);
                    selectedProxyNodeName = name != null ? name : "";
                }
                updateProxyNodeBadge();
            }
        });
        if (savedInstanceState != null) {
            pendingPng = savedInstanceState.getByteArray("avatar_png");
            pendingPreview = pendingPng != null
                    ? BitmapFactory.decodeByteArray(pendingPng, 0, pendingPng.length) : null;
            pendingClear = savedInstanceState.getBoolean("avatar_clear");
            String uri = savedInstanceState.getString("avatar_import_uri");
            if (uri != null) avatarInput.post(() -> onImagePicked(Uri.parse(uri)));
        }
        updateTile();
        avatarInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                updateTile();
            }
        });

        if (!ProxyHelper.supported()) {
            testStatus.setText(R.string.config_proxy_unsupported);
            testBtn.setEnabled(false);
            detectBtn.setEnabled(false);
            if (pickNodeBtn != null) pickNodeBtn.setEnabled(false);
        }

        // 调试入口：预填代理 + 自动测活/自动保存（真机无法 adb 触摸，用于验证与配置代理）
        String preset = getIntent().getStringExtra("proxy_preset");
        if (preset != null) {
            proxyInput.setText(preset);
            if (getIntent().getBooleanExtra("proxy_save", false)) {
                pendingSave = true;
                proxyInput.post(this::testProxy);
            } else if (getIntent().getBooleanExtra("proxy_autotest", false)) {
                proxyInput.post(this::testProxy);
            }
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putByteArray("avatar_png", pendingPng);
        state.putBoolean("avatar_clear", pendingClear);
        if (importingUri != null) state.putString("avatar_import_uri", importingUri.toString());
        super.onSaveInstanceState(state);
    }

    @Override
    protected void onDestroy() {
        cancelImageImport();
        if (testWebView != null) {
            testWebView.destroy();
            testWebView = null;
        }
        handler.removeCallbacksAndMessages(null);
        // 仅在测活改动过全局代理且未保存时恢复原账号代理，避免保存返回时与 MainActivity 重复切换
        if (didTestProxy && !didSaveConfig) {
            store.reload();
            Account cur = store.findById(store.getCurrentId());
            if (cur != null) ProxyHelper.applyForAccount(cur.id, cur.proxy);
            else ProxyHelper.apply("");
        }
        super.onDestroy();
    }

    /** 预览磁贴：图片头像（新选草稿优先）优先，否则文字实时预览（按字宽自动缩放） */
    private void updateTile() {
        Bitmap bmp = pendingPreview;
        boolean showingCustomImage = bmp != null;
        if (bmp == null && !pendingClear) {
            if (isPoolMode) {
                if (pool != null && pool.hasImage) {
                    bmp = AvatarStore.loadPool(this, pool.id);
                    showingCustomImage = bmp != null;
                }
            } else if (account != null) {
                if (account.hasImage) {
                    bmp = AvatarStore.load(this, account.id);
                    showingCustomImage = bmp != null;
                } else {
                    bmp = AvatarStore.loadMuse(this, account.id);
                }
            }
        } else if (bmp == null && pendingClear && !isPoolMode && account != null) {
            // 清除自定义上传头像后，预览立即回退到同步的 Muse 形象（若有）
            bmp = AvatarStore.loadMuse(this, account.id);
        }
        tileFrame.removeAllViews();
        if (bmp != null) {
            tileFrame.addView(AvatarTile.image(this, dp(64), bmp));
        } else {
            tileFrame.addView(AvatarTile.text(this, dp(64), 32f,
                    avatarInput.getText().toString()));
        }
        avatarStatus.setVisibility(showingCustomImage ? View.VISIBLE : View.GONE);
        avatarClearBtn.setVisibility(showingCustomImage ? View.VISIBLE : View.GONE);
    }

    /** 异步结果按代次发布；清除、退出或新选择不会被旧解码结果覆盖。 */
    private void onImagePicked(Uri uri) {
        cancelImageImport();
        importing = true;
        importingUri = uri;
        int generation = imageGeneration;
        updateSaveButtons();
        imageThread = new Thread(() -> {
            byte[] png = AvatarStore.readAndConvert(getApplicationContext(), uri);
            Bitmap preview = png != null
                    ? BitmapFactory.decodeByteArray(png, 0, png.length) : null;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || generation != imageGeneration) return;
                importing = false;
                importingUri = null;
                imageThread = null;
                updateSaveButtons();
                if (preview == null) {
                    Toast.makeText(this, R.string.toast_avatar_invalid,
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                pendingPng = png;
                pendingPreview = preview;
                pendingClear = false;
                updateTile();
            });
        }, "avatar-convert");
        imageThread.start();
    }

    private void cancelImageImport() {
        imageGeneration++;
        if (imageThread != null) imageThread.interrupt();
        imageThread = null;
        importingUri = null;
        importing = false;
        updateSaveButtons();
    }

    private void updateSaveButtons() {
        View save = findViewById(R.id.cfgSave);
        View shortcut = findViewById(R.id.cfgShortcut);
        if (save != null) save.setEnabled(!importing);
        if (shortcut != null) shortcut.setEnabled(!importing);
    }

    /** 创建桌面快捷方式：若有未保存的名称/头像草稿则先自动保存，确保桌面图标与当前预览一致 */
    private void createShortcut() {
        if (importing) return;
        if (hasUnsavedChanges()) {
            if (!persist()) return;
        } else if (!refreshTarget()) {
            return;
        }
        if (isPoolMode) {
            if (pool.shortcutToken == null || pool.shortcutToken.isEmpty()) {
                pool.shortcutToken = UUID.randomUUID().toString();
                if (!poolStore.updatePoolConfig(pool.id, pool.name, pool.avatar, pool.hasImage,
                        pool.proxy, pool.forceProxy, pool.tags, pool.shortcutToken)) {
                    Toast.makeText(this, R.string.toast_config_save_failed, Toast.LENGTH_SHORT).show();
                    refreshTarget();
                    return;
                }
            }
            Account fb = store.findById(pool.activeAccountId);
            boolean ok = ShortcutsHelper.pinPool(this, pool, AvatarStore.poolShortcutIcon(this, pool, fb));
            Toast.makeText(this,
                    ok ? R.string.toast_shortcut_requested : R.string.toast_shortcut_unsupported,
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (account.shortcutToken == null) {
            account.shortcutToken = UUID.randomUUID().toString();
            if (!store.save()) {
                Toast.makeText(this, R.string.toast_config_save_failed, Toast.LENGTH_SHORT).show();
                refreshTarget();
                return;
            }
        }
        boolean ok = ShortcutsHelper.pin(this, account, AvatarStore.shortcutIcon(this, account));
        Toast.makeText(this,
                ok ? R.string.toast_shortcut_requested : R.string.toast_shortcut_unsupported,
                Toast.LENGTH_SHORT).show();
    }

    private boolean hasUnsavedChanges() {
        if (pendingPng != null || pendingClear) return true;
        if (isPoolMode) {
            if (pool == null) return false;
            String avatar = AvatarTile.normalize(avatarInput.getText().toString());
            if (!TextUtils.equals(avatar, initialPoolAvatar)) return true;
            String name = nameInput.getText().toString().trim();
            if (!name.isEmpty()) {
                String clipped = name.length() > 24 ? name.substring(0, 24) : name;
                if (!TextUtils.equals(clipped, pool.name)) return true;
            }
            String proxy = proxyInput.getText().toString().trim();
            if (!TextUtils.equals(proxy, initialPoolProxy)) return true;
            String tags = TextUtils.join(", ", pool.tags);
            return !TextUtils.equals(tagsInput.getText().toString().trim(), tags);
        }
        if (account == null) return false;
        String avatar = AvatarTile.normalize(avatarInput.getText().toString());
        if (!TextUtils.equals(avatar, account.avatar)) return true;
        String name = nameInput.getText().toString().trim();
        if (!name.isEmpty()) {
            String clipped = name.length() > 16 ? name.substring(0, 16) : name;
            if (!TextUtils.equals(clipped, account.name)) return true;
        }
        String proxy = proxyInput.getText().toString().trim();
        if (!TextUtils.equals(proxy, account.proxy != null ? account.proxy : "")) return true;
        if (!TextUtils.equals(draftFpSeed, account.fpSeed != null ? account.fpSeed : "")) return true;
        if (!TextUtils.equals(draftFpTimezone, account.fpTimezone != null ? account.fpTimezone : "")) return true;
        if (!TextUtils.equals(draftFpLanguage, account.fpLanguage != null ? account.fpLanguage : "")) return true;
        if (!TextUtils.equals(draftFpDeviceModel, account.fpDeviceModel != null ? account.fpDeviceModel : "")) return true;
        String tags = TextUtils.join(", ", account.tags);
        return !TextUtils.equals(tagsInput.getText().toString().trim(), tags);
    }

    private boolean refreshTarget() {
        store.reload();
        if (isPoolMode) {
            if (poolStore == null || pool == null) {
                finish();
                return false;
            }
            poolStore.reload();
            MergedPoolStore.MergedAccountPool fresh = poolStore.getPool(pool.id);
            if (fresh == null) {
                finish();
                return false;
            }
            pool = fresh;
            return true;
        }
        Account fresh = store.findById(account.id);
        if (fresh == null) {
            finish();
            return false;
        }
        account = fresh;
        return true;
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    private void save() {
        if (persist()) {
            didSaveConfig = true;
            finish();
        }
    }

    /** 图片先原子写入，元数据失败时恢复旧图片；只有两者成功才清除草稿。 */
    private boolean persist() {
        if (importing || !refreshTarget()) return false;
        List<String> tags = new ArrayList<>();
        for (String t : tagsInput.getText().toString().split("[,，]")) {
            String tag = t.trim();
            if (!tag.isEmpty()) tags.add(tag.length() > 8 ? tag.substring(0, 8) : tag);
        }
        String proxy = proxyInput.getText().toString().trim();
        String avatar = AvatarTile.normalize(avatarInput.getText().toString());
        String name = nameInput.getText().toString().trim();

        if (isPoolMode) {
            byte[] previousImage = null;
            boolean nextHasImage = pool.hasImage;
            if (pendingPng != null) {
                previousImage = AvatarStore.savedPoolBytes(this, pool.id);
                if (pool.hasImage && previousImage == null
                        || !AvatarStore.persistPool(this, pool.id, pendingPng)) {
                    Toast.makeText(this, R.string.toast_avatar_save_failed, Toast.LENGTH_SHORT).show();
                    return false;
                }
                nextHasImage = true;
            } else if (pendingClear) {
                nextHasImage = false;
            }
            String nextName = name.isEmpty() ? pool.name : (name.length() > 24 ? name.substring(0, 24) : name);
            boolean proxyChanged = !TextUtils.equals(proxy, initialPoolProxy);
            String savedPoolProxy = proxyChanged ? proxy : (pool.proxy != null ? pool.proxy : "");
            String savedPoolAvatar = TextUtils.equals(avatar, initialPoolAvatar) && (pool.avatar == null || pool.avatar.isEmpty())
                    ? "" : avatar;
            if (!poolStore.updatePoolConfig(pool.id, nextName, savedPoolAvatar, nextHasImage, savedPoolProxy, pool.forceProxy, tags, pool.shortcutToken)) {
                if (pendingPng != null) {
                    if (previousImage != null) AvatarStore.persistPool(this, pool.id, previousImage);
                    else AvatarStore.clearPool(this, pool.id);
                }
                Toast.makeText(this, R.string.toast_config_save_failed, Toast.LENGTH_SHORT).show();
                refreshTarget();
                return false;
            }
            // 仅当用户主动修改了代理输入时，才同步写入组内全部子账号，避免仅改头像/标签时覆盖不同成员的独立代理
            boolean poolMembersProxyChanged = false;
            if (proxyChanged) {
                boolean anyMemberChanged = false;
                for (Long mid : pool.memberAccountIds) {
                    Account member = store.findById(mid);
                    if (member != null && !TextUtils.equals(proxy, member.proxy != null ? member.proxy : "")) {
                        member.proxy = proxy;
                        member.proxySubId = selectedProxySubId;
                        member.proxyNodeName = selectedProxyNodeName;
                        anyMemberChanged = true;
                    }
                }
                if (anyMemberChanged) {
                    store.save();
                    poolMembersProxyChanged = true;
                }
                initialPoolProxy = proxy;
            }
            sessionFpOrProxyChanged |= poolMembersProxyChanged;
            initialPoolAvatar = avatar;
            if (pendingClear) AvatarStore.clearPool(this, pool.id);
            pool = poolStore.getPool(pool.id);
            pendingPng = null;
            pendingPreview = null;
            pendingClear = false;
            setResult(RESULT_OK, new Intent()
                    .putExtra("pool_id", pool.id)
                    .putExtra("fp_or_proxy_changed", sessionFpOrProxyChanged));
            Account fb = store.findById(pool.activeAccountId);
            ShortcutsHelper.refreshPool(this, pool, AvatarStore.poolShortcutIcon(this, pool, fb));
            updateTile();
            return true;
        }

        byte[] previousImage = null;
        if (pendingPng != null) {
            previousImage = AvatarStore.savedBytes(this, account.id);
            if (account.hasImage && previousImage == null
                    || !AvatarStore.persist(this, account.id, pendingPng)) {
                Toast.makeText(this, R.string.toast_avatar_save_failed, Toast.LENGTH_SHORT).show();
                return false;
            }
            account.hasImage = true;
        } else if (pendingClear) {
            account.hasImage = false;
        }
        boolean fpOrProxyChanged = !TextUtils.equals(proxy, account.proxy != null ? account.proxy : "")
                || !TextUtils.equals(draftFpSeed, account.fpSeed != null ? account.fpSeed : "")
                || !TextUtils.equals(draftFpTimezone, account.fpTimezone != null ? account.fpTimezone : "")
                || !TextUtils.equals(draftFpLanguage, account.fpLanguage != null ? account.fpLanguage : "")
                || !TextUtils.equals(draftFpDeviceModel, account.fpDeviceModel != null ? account.fpDeviceModel : "");
        account.avatar = avatar;
        if (!name.isEmpty()) account.name = name.length() > 16 ? name.substring(0, 16) : name;
        account.proxy = proxy;
        account.proxySubId = selectedProxySubId;
        account.proxyNodeName = selectedProxyNodeName;
        account.fpSeed = draftFpSeed;
        account.fpTimezone = draftFpTimezone;
        account.fpLanguage = draftFpLanguage;
        account.fpDeviceModel = draftFpDeviceModel;
        account.tags = tags;
        if (!store.save()) {
            if (pendingPng != null) {
                if (previousImage != null) AvatarStore.persist(this, account.id, previousImage);
                else AvatarStore.clear(this, account.id);
            }
            Toast.makeText(this, R.string.toast_config_save_failed, Toast.LENGTH_SHORT).show();
            refreshTarget();
            return false;
        }
        sessionFpOrProxyChanged |= fpOrProxyChanged;
        if (pendingClear) AvatarStore.clear(this, account.id);
        pendingPng = null;
        pendingPreview = null;
        pendingClear = false;
        setResult(RESULT_OK, new Intent()
                .putExtra("account_id", account.id)
                .putExtra("fp_or_proxy_changed", sessionFpOrProxyChanged));
        ShortcutsHelper.refresh(this, account, AvatarStore.shortcutIcon(this, account));
        updateTile();
        return true;
    }

    private void updateFingerprintUi() {
        if (account == null) return;
        boolean fpOn = store != null && store.isFingerprintIsolationEnabled();
        String hostGpu = FingerprintProfile.detectHostGpuFamily(
                android.os.Build.HARDWARE + " " + android.os.Build.BOARD);
        FingerprintProfile fp = FingerprintProfile.resolve(
                account.id, draftFpSeed, null, draftFpTimezone, draftFpLanguage, fpOn, hostGpu, draftFpDeviceModel);
        if (fpSummaryView != null) {
            fpSummaryView.setText((fpOn ? "已启用独立指纹：" : "全局指纹隔离未开（预览）：") + fp.summaryText());
        }
        if (fpDeviceBtn != null) {
            fpDeviceBtn.setText("设备型号：" + FingerprintProfile.labelForDeviceModel(draftFpDeviceModel));
        }
        if (fpTimezoneBtn != null) {
            fpTimezoneBtn.setText("时区：" + FingerprintProfile.labelForTimezone(draftFpTimezone));
        }
        if (fpLanguageBtn != null) {
            fpLanguageBtn.setText("语言：" + FingerprintProfile.labelForLanguage(draftFpLanguage));
        }
    }

    private void showDeviceModelPicker() {
        final String hostGpu = FingerprintProfile.detectHostGpuFamily(
                android.os.Build.HARDWARE + " " + android.os.Build.BOARD);
        final List<FingerprintProfile.DeviceSpec> allSpecs = FingerprintProfile.allDeviceSpecs();
        // 同 GPU 芯片系优先排序，减少真机 GPU 与所选机型跨阵营冲突
        allSpecs.sort((a, b) -> {
            boolean am = !hostGpu.isEmpty() && hostGpu.equals(a.gpuFamily);
            boolean bm = !hostGpu.isEmpty() && hostGpu.equals(b.gpuFamily);
            if (am != bm) return am ? -1 : 1;
            int bc = a.brand.compareToIgnoreCase(b.brand);
            return bc != 0 ? bc : a.label.compareToIgnoreCase(b.label);
        });

        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = dp(14);
        root.setPadding(pad, dp(10), pad, dp(4));

        EditText search = new EditText(this);
        search.setHint("搜索品牌/型号（OPPO、realme、vivo、iQOO、小米、Pixel…）");
        search.setSingleLine(true);
        search.setTextSize(13.5f);
        search.setPadding(dp(10), dp(8), dp(10), dp(8));
        root.addView(search);

        android.widget.ListView listView = new android.widget.ListView(this);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(360));
        lp.topMargin = dp(8);
        listView.setLayoutParams(lp);
        root.addView(listView);

        final List<String> shownModels = new ArrayList<>();
        final List<String> shownLabels = new ArrayList<>();
        final android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<>(
                this, android.R.layout.simple_list_item_1, shownLabels);
        listView.setAdapter(adapter);

        Runnable rebuild = () -> {
            String q = search.getText().toString().trim().toLowerCase(java.util.Locale.ROOT);
            shownModels.clear();
            shownLabels.clear();
            if (q.isEmpty() || "自动".contains(q) || "auto".contains(q)) {
                shownModels.add("");
                boolean sel = draftFpDeviceModel == null || draftFpDeviceModel.isEmpty();
                shownLabels.add((sel ? "✓ " : "") + "自动按种子分配（跟随本机芯片系）");
            }
            for (FingerprintProfile.DeviceSpec d : allSpecs) {
                String chipZh = "arm".equals(d.gpuFamily) ? "天玑/ARM" : "高通";
                String hay = (d.brand + " " + d.label + " " + d.model + " android " + d.androidVersion + " " + d.gpuFamily + " " + chipZh)
                        .toLowerCase(java.util.Locale.ROOT);
                if (!q.isEmpty() && !hay.contains(q)) continue;
                shownModels.add(d.model);
                boolean sel = d.model.equalsIgnoreCase(draftFpDeviceModel);
                boolean rec = !hostGpu.isEmpty() && hostGpu.equals(d.gpuFamily);
                String tag = (rec ? "★ " : "") + d.label
                        + (d.label.equals(d.model) ? "" : (" (" + d.model + ")"))
                        + " · A" + d.androidVersion + " · " + chipZh;
                shownLabels.add((sel ? "✓ " : "") + tag);
            }
            adapter.notifyDataSetChanged();
        };
        rebuild.run();

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { rebuild.run(); }
        });

        androidx.appcompat.app.AlertDialog dialog = new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("选择账号设备型号（" + allSpecs.size() + " 款）")
                .setView(root)
                .setNegativeButton(R.string.btn_cancel, null)
                .create();

        listView.setOnItemClickListener((parent, view, pos, id) -> {
            if (pos >= 0 && pos < shownModels.size()) {
                draftFpDeviceModel = shownModels.get(pos);
                updateFingerprintUi();
                dialog.dismiss();
            }
        });
        dialog.show();
    }

    private void showTimezonePicker() {
        String[] labels = new String[FingerprintProfile.TIMEZONE_OPTIONS.length];
        int checked = 0;
        for (int i = 0; i < FingerprintProfile.TIMEZONE_OPTIONS.length; i++) {
            labels[i] = FingerprintProfile.TIMEZONE_OPTIONS[i][1];
            if (FingerprintProfile.TIMEZONE_OPTIONS[i][0].equals(draftFpTimezone)) {
                checked = i;
            }
        }
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("选择账号时区")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    draftFpTimezone = FingerprintProfile.TIMEZONE_OPTIONS[which][0];
                    updateFingerprintUi();
                    d.dismiss();
                })
                .setNegativeButton(R.string.btn_cancel, null)
                .show();
    }

    private void showLanguagePicker() {
        String[] labels = new String[FingerprintProfile.LANGUAGE_OPTIONS.length];
        int checked = 0;
        for (int i = 0; i < FingerprintProfile.LANGUAGE_OPTIONS.length; i++) {
            labels[i] = FingerprintProfile.LANGUAGE_OPTIONS[i][1];
            if (FingerprintProfile.LANGUAGE_OPTIONS[i][0].equalsIgnoreCase(draftFpLanguage)) {
                checked = i;
            }
        }
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("选择账号语言")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    draftFpLanguage = FingerprintProfile.LANGUAGE_OPTIONS[which][0];
                    updateFingerprintUi();
                    d.dismiss();
                })
                .setNegativeButton(R.string.btn_cancel, null)
                .show();
    }

    private void openNodePicker() {
        Account cur = store.findById(store.getCurrentId());
        String curProxy = cur != null ? cur.proxy : "";
        ProxySubscriptionDialogs.showNodePickerDialog(
                this, subStore, store, curProxy, node -> {
                    updatingProxyProgrammatically = true;
                    proxyInput.setText(node.rawUri);
                    updatingProxyProgrammatically = false;
                    selectedProxySubId = node.subscriptionId;
                    selectedProxyNodeName = node.displayName();
                    updateProxyNodeBadge();
                    testProxy();
                });
    }

    private void updateProxyNodeBadge() {
        if (proxyNodeBadge == null) return;
        String raw = proxyInput != null ? proxyInput.getText().toString().trim() : "";
        if (raw.isEmpty()) {
            proxyNodeBadge.setVisibility(View.GONE);
            return;
        }
        String label = selectedProxyNodeName;
        if (label == null || label.isEmpty()) {
            ProxyNode matched = subStore != null ? subStore.findNodeByRawUri(raw) : null;
            if (matched != null) label = matched.displayName();
            else label = ProxyUriParser.extractDisplayName(raw);
        }
        if (label != null && !label.isEmpty() && ProxyUriParser.isBridgeProtocol(raw)) {
            proxyNodeBadge.setText(getString(R.string.config_proxy_node_badge_fmt,
                    label, ProxyProbe.protocolLabel(raw)));
            proxyNodeBadge.setVisibility(View.VISIBLE);
        } else {
            proxyNodeBadge.setVisibility(View.GONE);
        }
    }

    // ---------- 代理测活 ----------

    private void testProxy() {
        if (testing) return;
        final String proxy = proxyInput.getText().toString().trim();
        if (proxy.isEmpty()) {
            testStatus.setText(R.string.config_proxy_empty);
            return;
        }
        if (ProxyUriParser.isBridgeProtocol(proxy)) {
            try {
                ProxyUriParser.toSingBoxOutbound(proxy);
            } catch (Exception e) {
                testStatus.setText(getString(R.string.config_proxy_fail)
                        + "（" + (e.getMessage() != null ? e.getMessage() : "invalid URI") + "）");
                return;
            }
            if (!SingBoxBridge.isKernelAvailable()) {
                testStatus.setText(R.string.config_proxy_bridge_missing);
                return;
            }
            // 通过 SingBoxBridge 2MB 栈专用后台线程启动/热重载（绝不阻塞或撑爆 Android 主线程栈）
            testing = true;
            didTestProxy = true;
            testBtn.setEnabled(false);
            testBtn.setText(R.string.config_proxy_testing);
            testStatus.setText("");
            SingBoxBridge.ensureStartedAsync(proxy, (localProxy, err) -> runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !testing) return;
                if (localProxy == null || localProxy.isEmpty()) {
                    testing = false;
                    testBtn.setEnabled(true);
                    testBtn.setText(R.string.config_proxy_test);
                    testStatus.setText(getString(R.string.config_proxy_fail)
                            + "（" + (err == null || err.isEmpty() ? "bridge start failed" : err) + "）");
                    return;
                }
                runWebViewProbe(proxy);
            }));
            return;
        }
        testing = true;
        didTestProxy = true;
        testBtn.setEnabled(false);
        testBtn.setText(R.string.config_proxy_testing);
        testStatus.setText("");
        runWebViewProbe(proxy);
    }

    private void runWebViewProbe(final String proxy) {
        testCreds = parseProxyCreds(proxy);
        final long start = SystemClock.uptimeMillis();
        ipLookupStage = false;

        testWebView = new WebView(this);
        testWebView.getSettings().setJavaScriptEnabled(true);
        testWebView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView v, String url) {
                if (!testing) return;
                if (!ipLookupStage) {
                    ipLookupStage = true;
                    v.loadUrl(IP_LOOKUP_URL);
                    return;
                }
                v.evaluateJavascript("document.body ? document.body.innerText : ''",
                        value -> {
                            if (!testing) return;
                            ExitIpInfo info = ExitIpInfo.parse(unquoteJsString(value));
                            finishTestOkWithIp(info, SystemClock.uptimeMillis() - start);
                        });
            }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest request,
                                        WebResourceError error) {
                if (request.isForMainFrame()) {
                    if (ipLookupStage) {
                        finishTestOkWithIp(null, SystemClock.uptimeMillis() - start);
                    } else {
                        finishTest(false, String.valueOf(error.getDescription()), 0);
                    }
                }
            }

            @Override
            public void onReceivedHttpAuthRequest(WebView v, HttpAuthHandler handler,
                                                  String host, String realm) {
                // 代理 407 挑战：用 URL 内嵌账密应答（ProxyConfig 不支持内嵌凭证时的兜底）
                if (testCreds != null) {
                    handler.proceed(testCreds[0], testCreds[1]);
                } else {
                    handler.cancel();
                }
            }
        });
        timeoutRunnable = () -> {
            if (ipLookupStage) {
                finishTestOkWithIp(null, SystemClock.uptimeMillis() - start);
            } else {
                finishTest(false, null, 0);
            }
        };
        handler.postDelayed(timeoutRunnable, TEST_TIMEOUT_MS);
        // 等待 ProxyController.setProxyOverride 确认生效后再 loadUrl，避免竞态直连
        ProxyHelper.apply(proxy, () -> {
            if (!testing || isFinishing() || isDestroyed() || testWebView == null) return;
            testWebView.loadUrl(TEST_URL);
        });
    }

    /** evaluateJavascript 回调值是 JSON 字符串字面量（带双引号、转义），还原成原文 */
    static String unquoteJsString(String value) {
        if (value == null || "null".equals(value)) return null;
        try {
            org.json.JSONArray arr = new org.json.JSONArray("[" + value + "]");
            return arr.optString(0, null);
        } catch (Exception e) {
            return null;
        }
    }

    /** 测活成功后的收尾：清理 WebView 与超时定时器，显示“连接成功 · 协议 · 出口 IP …”。 */
    private void finishTestOkWithIp(ExitIpInfo info, long ms) {
        if (!testing) return;
        testing = false;
        handler.removeCallbacks(timeoutRunnable);
        if (testWebView != null) {
            testWebView.destroy();
            testWebView = null;
        }
        testBtn.setEnabled(true);
        testBtn.setText(R.string.config_proxy_test);
        String protocol = ProxyProbe.protocolLabel(proxyInput.getText().toString().trim());
        String base = getString(R.string.config_proxy_ok) + "（" + ms + " ms）· " + protocol + " · "
                + (info != null
                ? getString(R.string.config_proxy_exit_ip_fmt, info.display())
                : getString(R.string.config_proxy_exit_ip_unknown));
        if (pendingSave) {
            pendingSave = false;
            persist();
            testStatus.setText(getString(R.string.config_proxy_saved) + " · " + base);
        } else {
            testStatus.setText(base);
        }
    }

    /** 从代理地址解析 [user, pass]，无凭证返回 null */
    private static String[] parseProxyCreds(String p) {
        int at = p.indexOf('@');
        if (at < 0) return null;
        String head = p.substring(0, at);
        int si = head.indexOf("://");
        String creds = si >= 0 ? head.substring(si + 3) : head;
        if (creds.isEmpty()) return null;
        int c = creds.indexOf(':');
        if (c < 0) return new String[]{creds, ""};
        return new String[]{creds.substring(0, c), creds.substring(c + 1)};
    }

    // ---------- Clash 端口探测 ----------

    private void detectProxy() {
        if (detecting) return;
        detecting = true;
        detectBtn.setEnabled(false);
        testStatus.setText(R.string.config_proxy_detecting);
        new Thread(() -> {
            ProxyProbe.Result found = ProxyProbe.probeRange(CLASH_PORT_START, CLASH_PORT_END);
            runOnUiThread(() -> {
                detecting = false;
                detectBtn.setEnabled(true);
                if (found != null) {
                    proxyInput.setText(found.proxyUrl());
                    testStatus.setText(getString(R.string.config_proxy_detect_found,
                            found.port, ProxyProbe.protocolLabel(found.proxyUrl())));
                } else {
                    testStatus.setText(R.string.config_proxy_detect_none);
                }
            });
        }).start();
    }

    /** 探测本机 Clash 监听端口（7890..7899 顺序扫描），返回首个在监听的端口，未找到返回 0 */
    static int probeLocalProxy() {
        ProxyProbe.Result found = ProxyProbe.probeRange(CLASH_PORT_START, CLASH_PORT_END);
        return found != null ? found.port : 0;
    }

    /** 按探测到的协议拼代理地址（兼容旧单参调用，默认 HTTP）。 */
    static String proxyUrlForPort(int port) {
        return ProxyProbe.proxyUrlFor(port, ProxyProbe.PROTOCOL_HTTP);
    }

    static String proxyUrlForPort(int port, String protocol) {
        return ProxyProbe.proxyUrlFor(port, protocol);
    }

    private void finishTest(boolean ok, String err, long ms) {
        if (!testing) return;
        testing = false;
        handler.removeCallbacks(timeoutRunnable);
        if (testWebView != null) {
            testWebView.destroy();
            testWebView = null;
        }
        testBtn.setEnabled(true);
        testBtn.setText(R.string.config_proxy_test);
        if (ok) {
            testStatus.setText(getString(R.string.config_proxy_ok) + "（" + ms + " ms）");
            if (pendingSave) {
                pendingSave = false;
                persist();
                testStatus.setText(getString(R.string.config_proxy_saved)
                        + " · " + getString(R.string.config_proxy_ok) + "（" + ms + " ms）");
            }
        } else if (err == null) {
            testStatus.setText(R.string.config_proxy_timeout);
        } else {
            testStatus.setText(getString(R.string.config_proxy_fail) + err);
        }
    }
}
