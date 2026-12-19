package com.seekstars.muselauncher;

import android.Manifest;
import android.app.ActivityManager;
import android.app.Dialog;
import android.app.DownloadManager;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.util.Base64;
import android.util.Log;
import android.util.SparseArray;
import android.view.DragEvent;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebBackForwardList;
import android.webkit.WebChromeClient;
import android.webkit.WebHistoryItem;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.Profile;
import androidx.webkit.ProfileStore;
import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends AppCompatActivity {

    private static final String START_URL = "https://muse.ai/";
    /** 仅向 muse.ai 与其空间域暴露的单一 WebMessageListener 桥接名（第三方域名零暴露） */
    private static final String NATIVE_BRIDGE_NAME = "__museNative";
    private static final Set<String> MUSE_MAIN_ORIGINS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "https://muse.ai",
            "https://*.muse.ai"
    )));
    private static final Set<String> MUSE_BRIDGE_ORIGINS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "https://muse.ai",
            "https://*.muse.ai",
            "https://*.metaaiusercontent.com"
    )));
    private static final int REQ_FILE = 10001;
    private static final int REQ_CONFIG = 10002;
    private static final int REQ_WEB_PERMISSION = 10003;
    private static final int REQ_SHARED_ADD_FILES = 10004;
    private static final int REQ_SHARED_EXPORT_ZIP = 10005;
    private static final int REQ_SHARED_IMPORT_ZIP = 10006;
    private static final int REQ_CLIENT_CHAT_UPLOAD = 10007;
    private static final int REQ_WEB_FILES_UPLOAD = 10008;
    private static final int REQ_NATIVE_CHAT_UPLOAD = 10009;
    private static final int REQ_NATIVE_FILES_UPLOAD = 10010;
    private static final long SHARED_FEED_ARM_MS = 45_000L;
    private static final long MIN_SPLASH_MS = 500;
    private static final long SPLASH_TIMEOUT_MS = 8000;
    private static final long POPUP_BRIDGE_TIMEOUT_MS = 15000;
    /** muse.ai 登录会话 cookie（httpOnly）。匿名访问只会落下 hatch_native_auth_* 等流程 cookie。 */
    private static final String AUTH_COOKIE_MARKER = "hatch_sess=";

    private AccountsStore store;
    private ProfileStore profileStore;
    private boolean darkTheme = true;

    private View rootFrame;
    private DrawerLayout drawerLayout;
    private View drawerContent;
    private View rail;
    private View edgeSwipe;
    private View mainContentArea;
    private ImageButton btnRailExpand;
    private ImageButton btnRailQuickUpload;
    private ImageButton btnThemeToggle;
    private ImageButton btnFullscreen;
    private ImageButton btnRailAdd;
    private ImageButton btnDrawerThemeToggle;
    private ImageButton btnCollapse;
    private LinearLayout railAvatars;
    private LinearLayout accountList;
    private long draggingAccountId = -1;
    private boolean dragDropHandled;
    private View searchBox;
    private ImageView searchIcon;
    private EditText searchInput;
    private TextView drawerTitle;
    private View drawerEmpty;
    private TextView accCount;
    private View btnAddAccount;
    private ImageView addPlusIcon;
    private TextView addAccountTitle;
    private TextView addAccountSub;
    private ImageView shieldIcon;
    private TextView drawerFootnote;
    private FrameLayout webContainer;
    private FrameLayout sideChatFloatingAvatar;
    private long floatingAvatarAccountId = -1;
    private MuseVideoAvatarView floatingVideoView;
    private final SparseArray<Boolean> pageAvatarVisibleMap = new SparseArray<>();
    private Runnable pendingFloatingSingleTap;
    private View emptyState;
    private TextView emptyTile;
    private TextView emptyTitle;
    private TextView emptySub;
    private View splash;
    private TextView splashTile;
    private TextView splashName;
    private TextView splashSub;
    private View errorOverlay;
    private TextView errorTile;
    private TextView errorTitle;
    private TextView errorMsg;
    private TextView errorHint;
    private View btnBackToMuse;
    private ImageView iconBackToMuse;
    private TextView textBackToMuse;
    private ProgressBar webLoadProgress;
    private FrameLayout fullscreenVideoContainer;
    private View customFullscreenView;
    private WebChromeClient.CustomViewCallback customViewCallback;
    private Dialog activeContextDialog;
    private View downloadBanner;
    private FrameLayout downloadBadge;
    private ImageView downloadBadgeIcon;
    private TextView textDownloadTitle;
    private TextView textDownloadSaved;
    private ProgressBar downloadProgressBar;
    private TextView btnOpenDownload;
    private View btnGlobalSettings;
    private ImageView globalSettingsIcon;
    private TextView globalSettingsTitle;
    private TextView globalSettingsBadge;
    private int autoApproveLevel;
    private Dialog globalSettingsDialog;
    private View updateBadgeDot;
    private TextView updateVersionSub;
    private final TaskBoardStore taskBoard = new TaskBoardStore();
    private boolean taskBoardEnabled;
    private boolean showingTaskTab;
    private boolean taskListDirty = true;
    private View railTaskWrap;
    private ImageButton btnRailTasks;
    private TextView railTaskBadge;
    private View drawerTabBar;
    private TextView tabAccounts;
    private TextView tabTasks;
    private View accountListWrap;
    private View taskBoardPanel;
    private TextView taskBoardSummary;
    private TextView btnClearAllTasks;
    private TextView taskBoardEmpty;
    private LinearLayout taskList;
    private SharedSpaceStore sharedSpace;
    private boolean sharedSpaceEnabled = false;
    private boolean sharedAutoArchiveEnabled;
    private boolean showingSharedTab;
    private boolean sharedListDirty = true;
    private final Set<String> selectedSharedItemIds = new HashSet<>();
    private Uri pendingSharedFeedUri;
    private long pendingSharedFeedExpiresAt;
    private View railSharedWrap;
    private ImageButton btnRailShared;
    private TextView railSharedBadge;
    private TextView tabShared;
    private View sharedSpacePanel;
    private TextView btnSharedWsPicker;
    private TextView sharedBoundAccountsText;
    private TextView sharedUnboundWarning;
    private TextView btnSharedNewWs;
    private TextView btnSharedImportWs;
    private TextView btnSharedExportWs;
    private TextView btnSharedDeleteWs;
    private TextView btnSharedClearWs;
    private TextView btnSharedClipboard;
    private TextView btnSharedAddFiles;
    private TextView btnSharedAutoArchive;
    private TextView sharedSpaceSummary;
    private TextView btnSharedSelectAll;
    private TextView sharedSpaceEmpty;
    private LinearLayout sharedItemList;
    private TextView btnSharedFeed;
    private TextView sharedFeedHint;
    private WorkflowEngine workflowEngine;
    private boolean showingWorkflowSubTab = true;
    private boolean workflowAutoSend;
    private View sharedSubTabBar;
    private TextView btnSharedSubWorkflow;
    private TextView btnSharedSubFiles;
    private View sharedWorkflowView;
    private View sharedFilesView;
    private TextView btnWfSetup;
    private TextView btnWfImportDag;
    private TextView btnWfAutoSend;
    private View workflowGoalCard;
    private TextView workflowGoalText;
    private TextView workflowPlannerText;
    private TextView btnWfDispatchPlanner;
    private TextView btnWfDispatchReplan;
    private TextView workflowStatusText;
    private TextView workflowEmptyText;
    private LinearLayout workflowNodeList;
    private MergedPoolStore mergedPools;
    private final Set<String> expandedPoolIds = new HashSet<>();
    private String editPoolId;
    private EditText renamePoolInput;
    private final Map<String, PoolHandoffWaiter> pendingPoolHandoffs = new ConcurrentHashMap<>();
    private final Map<String, StreamedHandoffSession> activeMediaStreams = new ConcurrentHashMap<>();
    private final Map<String, List<File>> pendingHandoffDownloads = new ConcurrentHashMap<>();
    private final Map<Long, PendingPoolStitch> pendingPoolStitches = new HashMap<>();
    private final Map<String, Runnable> pendingRevealActions = new ConcurrentHashMap<>();
    private final Map<Long, Runnable> pendingPreloadReveals = new HashMap<>();
    private String activeQuotaPoolId;
    private long activeQuotaAccountId;
    private boolean activeQuotaBalanceConfirmMode;
    private boolean poolBalanceDialogShowing;
    private long lastAutoHandoffAtMs;
    private boolean poolHandoffBusy;
    private TextView btnMergeAccounts;
    private View mergedPoolBar;
    private View poolBarLeft;
    private View mergedPoolBarDivider;
    private TextView poolBarTitle;
    private TextView btnPoolActiveMember;
    private ImageButton btnPoolMore;
    private View mergedQuotaBanner;
    private TextView poolQuotaText;
    private TextView btnPoolQuotaAction;
    private TextView btnPoolQuotaDismiss;
    private View downloadDirCard;
    private TextView downloadDirTitle;
    private TextView downloadDirPath;
    private TextView btnPickDownloadDir;
    private TextView btnResetDownloadDir;
    private View updateCard;
    private TextView updateCardTitle;
    private TextView btnCheckUpdate;
    private ActivityResultLauncher<Uri> pickDownloadDirLauncher;
    private ActivityResultLauncher<Intent> installPermissionLauncher;
    private ActivityResultLauncher<String> backupExportLauncher;
    private ActivityResultLauncher<String[]> backupImportLauncher;
    private boolean pendingExportIncludeCreds = false;
    private long pendingClientChatAccountId = -1L;
    private long pendingWebFilesAccountId = -1L;
    private long pendingNativeChatAccountId = -1L;
    private long pendingNativeFilesAccountId = -1L;
    private String pendingNativeFilesDir = "";
    private volatile boolean webInjectFilesInFlight = false;
    private volatile boolean nativeUploadInFlight = false;
    private static final long WEB_INJECT_MAX_FILE_BYTES = AttachmentStagingHelper.DEFAULT_MAX_FILE_BYTES;
    private static final long WEB_INJECT_WATCHDOG_MS = 60_000L;
    private static final ConcurrentHashMap<String, List<WebInjectFile>> WEB_INJECT_BY_TOKEN = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, String> accountWebInjectToken = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Runnable> webInjectWatchdogs = new ConcurrentHashMap<>();

    public static final class WebInjectFile {
        public final File file;
        public final String name;
        public final String mime;
        public final long size;

        public WebInjectFile(File file, String name, String mime, long size) {
            this.file = file;
            this.name = name;
            this.mime = mime;
            this.size = size;
        }
    }

    private static final String UPDATE_DOWNLOAD_TOKEN = "__app_update__";
    /** 闲置 30 秒自动回收下载工作线程，不下载时零后台线程常驻 */
    private final ExecutorService downloadExecutor = new ThreadPoolExecutor(
            0, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    /** 独立附件流式暂存执行器，避免大文件下载期间阻塞选图上传 */
    private final ExecutorService uploadStageExecutor = new ThreadPoolExecutor(
            0, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    /** 专用于 WebMessageListener JSON 解析与消息分发的单线程 FIFO 执行器（闲置 30 秒回收，杜绝主线程解析大块 Base64 掉帧） */
    private final ExecutorService bridgeExecutor = new ThreadPoolExecutor(
            0, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    private final Map<String, WebDownloadSession> activeWebDownloads = new ConcurrentHashMap<>();
    private String bannerDownloadToken;
    private boolean bannerShowsApkReady;
    private MediaDownloadHelper.SavedMedia lastSavedMedia;
    private AppUpdateHelper.ReleaseInfo availableUpdate;
    private boolean checkingUpdate;
    private Dialog activeUpdateDialog;
    private File pendingInstallApk;
    private AtomicBoolean activeUpdateCancelFlag;
    private final Runnable hideDownloadBannerRunnable = this::hideDownloadBannerAnimated;

    /** 每个账号一个独立 WebView（Profile 只能在 WebView 初始化前设置一次）；按设备内存动态设定常驻上限 */
    private LruAccountRegistry<WebView> webViews = new LruAccountRegistry<>(3);
    private final SparseArray<Boolean> webLoaded = new SparseArray<>();
    /** 主框架加载出错标记（错误遮罩依据），重试成功后清除 */
    private final SparseArray<Boolean> webErrored = new SparseArray<>();
    /** 加载耗时统计起点 */
    private final SparseArray<Long> loadStartAt = new SparseArray<>();
    /** 临时用于捕获 window.open / target="_blank" 的桥接 WebView，防止泄漏 */
    private final Set<WebView> transientPopups = new HashSet<>();
    private WebView currentWebView;
    private Context cachedThemedContext;
    private boolean timersPaused;
    private boolean inBackground;
    private boolean bgKeepAliveEnabled;
    private boolean prewarmRunning;
    private boolean delayedEvictPending;
    private long lastLoggedProbeAt;
    private final Runnable delayedEvictRunnable = () -> {
        delayedEvictPending = false;
        if (inBackground && !isFinishing() && !isDestroyed()) {
            AvatarStore.trimMemory();
            AvatarTile.trimMemory();
            HatchNativeChannel.evictIdleConnectionsAsync(false);
            evictInactiveWebViews(true);
        }
    };

    private final Map<Long, RailRowRef> railRowRefs = new HashMap<>();
    private boolean drawerAccountsDirty;
    private long pendingRailTapAccountId = -1;
    private Runnable pendingRailSingleTap;
    private static final class RailRowRef {
        final View bar;
        final FrameLayout wrap;
        final View tile;
        RailRowRef(View bar, FrameLayout wrap, View tile) {
            this.bar = bar;
            this.wrap = wrap;
            this.tile = tile;
        }
    }

    private long editId = -1;
    private long confirmDelId = -1;
    private EditText renameInput;
    private long splashShownAt;
    private final Runnable hideSplashRunnable = this::hideSplash;
    private ValueCallback<Uri[]> fileCallback;
    private File pendingCameraFile;
    private Uri pendingCameraUri;
    private volatile AtomicBoolean activeUploadStageCancel;
    private PermissionRequest pendingPermissionRequest;
    private String[] pendingPermissionResources;
    private boolean fullscreen;
    private float edgeStartX;
    private long edgeDownAt;
    private float fabDownRawX;
    private float fabDownRawY;
    private float fabStartTransX;
    private float fabStartTransY;
    private boolean fabDragging;

    /** M4: 登录态分块探测。androidx Profile API 强制主线程调用，无法后台化；
     *  改为主线程分块（每块 20 个账号，块间让出一帧），账号多时不阻塞 UI，脏标记合并请求 */
    private static final int PROBE_CHUNK = 20;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.atomic.AtomicBoolean probeRunning =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean probeDirty =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private List<Account> probeQueue;
    private int probeIndex;
    private boolean probeChanged;

    private final Runnable probeStep = this::probeStep;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        CrashLogHelper.install(this);
        SingBoxBridge.init(this);
        ProxySubscriptionStore.warmUpAsync(this);
        store = new AccountsStore(this);
        darkTheme = store.isDarkTheme();
        AppCompatDelegate.setDefaultNightMode(
                darkTheme ? AppCompatDelegate.MODE_NIGHT_YES : AppCompatDelegate.MODE_NIGHT_NO);
        LocaleHelper.applyLanguage(store.getLanguage());
        super.onCreate(savedInstanceState);

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            showWebViewUpgradeDialog();
            return;
        }
        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true);
        }

        setContentView(R.layout.activity_main);
        webViews = new LruAccountRegistry<>(resolveWebViewCapacity());
        checkStoreNotice();
        profileStore = ProfileStore.getInstance();

        rootFrame = findViewById(R.id.rootFrame);
        drawerLayout = findViewById(R.id.drawerLayout);
        drawerContent = findViewById(R.id.drawerContent);
        rail = findViewById(R.id.rail);
        edgeSwipe = findViewById(R.id.edgeSwipe);
        mainContentArea = findViewById(R.id.mainContentArea);
        btnRailExpand = findViewById(R.id.btnRailExpand);
        btnRailQuickUpload = findViewById(R.id.btnRailQuickUpload);
        btnThemeToggle = findViewById(R.id.btnThemeToggle);
        btnFullscreen = findViewById(R.id.btnFullscreen);
        btnRailAdd = findViewById(R.id.btnRailAdd);
        btnDrawerThemeToggle = findViewById(R.id.btnDrawerThemeToggle);
        btnCollapse = findViewById(R.id.btnCollapse);
        railAvatars = findViewById(R.id.railAvatars);
        accountList = findViewById(R.id.accountList);
        accountList.setOnDragListener(this::onAccountListDrag);
        searchBox = findViewById(R.id.searchBox);
        searchIcon = findViewById(R.id.searchIcon);
        searchInput = findViewById(R.id.drawerSearch);
        drawerTitle = findViewById(R.id.drawerTitle);
        drawerEmpty = findViewById(R.id.drawerEmpty);
        accCount = findViewById(R.id.accCount);
        btnAddAccount = findViewById(R.id.btnAddAccount);
        addPlusIcon = findViewById(R.id.addPlusIcon);
        addAccountTitle = findViewById(R.id.addAccountTitle);
        addAccountSub = findViewById(R.id.addAccountSub);
        shieldIcon = findViewById(R.id.shieldIcon);
        drawerFootnote = findViewById(R.id.drawerFootnote);
        webContainer = findViewById(R.id.webContainer);
        sideChatFloatingAvatar = findViewById(R.id.sideChatFloatingAvatar);
        if (sideChatFloatingAvatar != null) {
            GradientDrawable ringBg = new GradientDrawable();
            ringBg.setShape(GradientDrawable.OVAL);
            ringBg.setColor(0xFFFFFFFF);
            ringBg.setStroke(dp(1), 0x22000000);
            sideChatFloatingAvatar.setBackground(ringBg);
            sideChatFloatingAvatar.setClipToOutline(true);
            sideChatFloatingAvatar.setOnClickListener(v -> onSideChatFloatingAvatarTap());
        }
        errorOverlay = findViewById(R.id.errorOverlay);
        errorTile = findViewById(R.id.errorTile);
        errorTitle = findViewById(R.id.errorTitle);
        errorMsg = findViewById(R.id.errorMsg);
        errorHint = findViewById(R.id.errorHint);
        emptyState = findViewById(R.id.emptyState);
        emptyTile = findViewById(R.id.emptyTile);
        emptyTitle = findViewById(R.id.emptyTitle);
        emptySub = findViewById(R.id.emptySub);
        splash = findViewById(R.id.splash);
        splashTile = findViewById(R.id.splashTile);
        splashName = findViewById(R.id.splashName);
        splashSub = findViewById(R.id.splashSub);
        btnBackToMuse = findViewById(R.id.btnBackToMuse);
        iconBackToMuse = findViewById(R.id.iconBackToMuse);
        textBackToMuse = findViewById(R.id.textBackToMuse);
        webLoadProgress = findViewById(R.id.webLoadProgress);
        fullscreenVideoContainer = findViewById(R.id.fullscreenVideoContainer);
        downloadBanner = findViewById(R.id.downloadBanner);
        downloadBadge = findViewById(R.id.downloadBadge);
        downloadBadgeIcon = findViewById(R.id.downloadBadgeIcon);
        textDownloadTitle = findViewById(R.id.textDownloadTitle);
        textDownloadSaved = findViewById(R.id.textDownloadSaved);
        downloadProgressBar = findViewById(R.id.downloadProgressBar);
        btnOpenDownload = findViewById(R.id.btnOpenDownload);
        btnGlobalSettings = findViewById(R.id.btnGlobalSettings);
        globalSettingsIcon = findViewById(R.id.globalSettingsIcon);
        globalSettingsTitle = findViewById(R.id.globalSettingsTitle);
        globalSettingsBadge = findViewById(R.id.globalSettingsBadge);
        autoApproveLevel = store.getAutoApproveLevel();
        localFilesNodeController = new LocalFilesNodeController(getApplicationContext());
        localFilesNodeController.attachActivity(this);
        localFilesNodeController.setAccountSupplier(new LocalFilesNodeController.AccountSupplier() {
            @Override
            public Account findAccountById(long id) {
                return store != null ? store.findById(id) : null;
            }

            @Override
            public List<Account> getAllAccounts() {
                if (store == null) return Collections.emptyList();
                synchronized (store) {
                    return new ArrayList<>(store.all());
                }
            }

            @Override
            public String resolveUserAgent(Account acct) {
                return resolveAccountNativeUserAgent(acct);
            }

            @Override
            public String resolveDeviceModel(Account acct) {
                if (acct != null && store != null && store.isFingerprintIsolationEnabled()) {
                    try {
                        String hostGpu = FingerprintProfile.detectHostGpuFamily(
                                android.os.Build.HARDWARE + " " + android.os.Build.BOARD);
                        FingerprintProfile fp = FingerprintProfile.resolve(
                                acct.id, acct.fpSeed, null, acct.fpTimezone, acct.fpLanguage,
                                true, hostGpu, acct.fpDeviceModel);
                        if (fp != null && fp.model != null && !fp.model.isEmpty()) return fp.model;
                    } catch (Throwable ignored) {
                    }
                }
                return "";
            }
        });
        bgKeepAliveEnabled = store.isBgKeepAliveEnabled();
        if (bgKeepAliveEnabled) {
            KeepAliveService.start(this, Math.max(1, webViews.size()));
        }
        updateBadgeDot = findViewById(R.id.updateBadgeDot);
        updateVersionSub = findViewById(R.id.updateVersionSub);
        if (downloadBanner != null) {
            downloadBanner.setOnClickListener(v -> {
                if (bannerDownloadToken != null) return;
                if (bannerShowsApkReady && pendingInstallApk != null && pendingInstallApk.exists()) {
                    requestInstallApk(pendingInstallApk);
                } else {
                    openLastDownloadedMedia();
                }
            });
        }
        if (btnOpenDownload != null) {
            btnOpenDownload.setOnClickListener(v -> {
                if (bannerDownloadToken != null) {
                    cancelActiveDownload(bannerDownloadToken);
                } else if (bannerShowsApkReady && pendingInstallApk != null && pendingInstallApk.exists()) {
                    requestInstallApk(pendingInstallApk);
                } else {
                    openLastDownloadedMedia();
                }
            });
        }
        if (btnGlobalSettings != null) {
            btnGlobalSettings.setOnLongClickListener(v -> {
                Intent fmIntent = new Intent(this, FileManagerActivity.class);
                if (store != null) {
                    fmIntent.putExtra(FileManagerActivity.EXTRA_ACCOUNT_ID, store.getCurrentId());
                }
                startActivity(fmIntent);
                return true;
            });
        }
        // 启动时异步清理过期拍照缓存与旧版安装包，避免缓存目录膨胀
        downloadExecutor.execute(() -> {
            long now = System.currentTimeMillis();
            ResourcePolicy.cleanupStaleCacheFiles(
                    new File(getCacheDir(), "captures"), now, ResourcePolicy.CAPTURE_CACHE_MAX_AGE_MS);
            ResourcePolicy.cleanupStaleCacheFiles(
                    new File(getCacheDir(), "updates"), now, 0L);
        });
        pickDownloadDirLauncher = registerForActivityResult(
                new ActivityResultContracts.OpenDocumentTree(), this::onDownloadDirPicked);
        backupExportLauncher = registerForActivityResult(
                new ActivityResultContracts.CreateDocument("application/json"),
                this::onBackupExportPicked);
        backupImportLauncher = registerForActivityResult(
                new ActivityResultContracts.OpenDocument(), this::onBackupImportPicked);
        installPermissionLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(), result -> {
                    File apk = pendingInstallApk;
                    if (apk != null && apk.exists() && getPackageManager().canRequestPackageInstalls()) {
                        launchApkInstaller(apk);
                    }
                });
        if (btnPickDownloadDir != null) {
            btnPickDownloadDir.setOnClickListener(v -> openDownloadDirPicker());
        }
        if (btnResetDownloadDir != null) {
            btnResetDownloadDir.setOnClickListener(v -> resetDownloadDir());
        }
        View.OnClickListener updateClickListener = v -> {
            if (availableUpdate != null) {
                showUpdateDialog(availableUpdate);
            } else {
                checkForUpdates(true);
            }
        };
        if (btnGlobalSettings != null) {
            btnGlobalSettings.setOnClickListener(v -> showGlobalSettingsDialog());
        }
        refreshGlobalSettingsBadgeUi();
        refreshDownloadDirUi();
        refreshUpdateCardUi();
        // 冷启动满 24 小时延迟 3.5 秒静默检查一次更新，避免与首屏网页加载争抢带宽
        mainHandler.postDelayed(() -> {
            if (!isFinishing() && !isDestroyed() && store != null
                    && AppUpdateHelper.shouldAutoCheck(store.getLastUpdateCheckAt(), System.currentTimeMillis())) {
                checkForUpdates(false);
            }
        }, 3500L);

        btnRailExpand.setOnClickListener(v -> drawerLayout.openDrawer(drawerContent));
        btnCollapse.setOnClickListener(v -> drawerLayout.closeDrawer(drawerContent));
        if (btnRailQuickUpload != null) {
            btnRailQuickUpload.setOnClickListener(v -> toggleJarvisUploadBar());
            btnRailQuickUpload.setOnLongClickListener(v -> {
                launchJarvisFileManager(false);
                return true;
            });
        }
        btnThemeToggle.setOnClickListener(v -> setDarkTheme(!darkTheme, true));
        btnDrawerThemeToggle.setOnClickListener(v -> setDarkTheme(!darkTheme, true));
        btnRailAdd.setOnClickListener(v -> addAccount());
        btnAddAccount.setOnClickListener(v -> addAccount());
        findViewById(R.id.btnEmptyAdd).setOnClickListener(v -> addAccount());
        btnFullscreen.setOnClickListener(v -> enterFullscreen());
        setupBackToMuseButton();
        taskBoardEnabled = store.isTaskBoardEnabled();
        railTaskWrap = findViewById(R.id.railTaskWrap);
        btnRailTasks = findViewById(R.id.btnRailTasks);
        railTaskBadge = findViewById(R.id.railTaskBadge);
        drawerTabBar = findViewById(R.id.drawerTabBar);
        tabAccounts = findViewById(R.id.tabAccounts);
        tabTasks = findViewById(R.id.tabTasks);
        accountListWrap = findViewById(R.id.accountListWrap);
        taskBoardPanel = findViewById(R.id.taskBoardPanel);
        taskBoardSummary = findViewById(R.id.taskBoardSummary);
        btnClearAllTasks = findViewById(R.id.btnClearAllTasks);
        taskBoardEmpty = findViewById(R.id.taskBoardEmpty);
        taskList = findViewById(R.id.taskList);
        if (btnRailTasks != null) {
            btnRailTasks.setOnClickListener(v -> {
                showingSharedTab = false;
                showingTaskTab = true;
                refreshTaskBoardVisibility();
                renderTaskBoard(true);
                drawerLayout.openDrawer(drawerContent);
            });
        }
        if (tabAccounts != null) {
            tabAccounts.setOnClickListener(v -> {
                showingTaskTab = false;
                showingSharedTab = false;
                refreshTaskBoardVisibility();
            });
        }
        if (tabTasks != null) {
            tabTasks.setOnClickListener(v -> {
                showingSharedTab = false;
                showingTaskTab = true;
                refreshTaskBoardVisibility();
                renderTaskBoard(true);
            });
        }
        initSharedSpaceUi();
        downloadExecutor.execute(() -> AttachmentStagingHelper.wipeStaleStagingFiles(
                getCacheDir(), AttachmentStagingHelper.STALE_TTL_MS));
        if (btnClearAllTasks != null) {
            btnClearAllTasks.setOnClickListener(v -> {
                if (taskBoard.clearAll() > 0) {
                    renderTaskBoard(true);
                    toast(getString(R.string.toast_task_board_cleared));
                }
            });
        }
        drawerLayout.addDrawerListener(new DrawerLayout.SimpleDrawerListener() {
            @Override
            public void onDrawerOpened(@NonNull View drawerView) {
                if (drawerView == drawerContent && drawerAccountsDirty) {
                    drawerAccountsDirty = false;
                    renderAccounts();
                }
                if (drawerView == drawerContent && taskBoardEnabled && showingTaskTab && taskListDirty) {
                    renderTaskBoard(true);
                }
                if (drawerView == drawerContent && sharedSpaceEnabled && showingSharedTab && sharedListDirty) {
                    renderSharedSpace(true);
                }
            }
        });
        applyThemeToNativeUi();

        // 加载失败遮罩：重试按钮重新加载当前账号页面
        findViewById(R.id.btnRetry).setOnClickListener(v -> {
            long curId = store.getCurrentId();
            if (currentWebView != null && curId >= 0) {
                webErrored.put((int) curId, false);
                hideErrorOverlay();
                loadStartAt.put((int) curId, SystemClock.uptimeMillis());
                Log.i("MusePerf", "load retry id=" + curId);
                currentWebView.reload();
            }
        });

        // 搜索框：输入即时按名称 + 标签过滤
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                renderAccounts();
            }
        });

        edgeSwipe.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    edgeStartX = event.getX();
                    edgeDownAt = SystemClock.uptimeMillis();
                    return true;
                case MotionEvent.ACTION_UP: {
                    float dx = event.getX() - edgeStartX;
                    boolean swipeIn = dx > dp(24);
                    boolean tap = Math.abs(dx) < dp(8)
                            && (SystemClock.uptimeMillis() - edgeDownAt) < 500;
                    if (swipeIn || tap) exitFullscreen();
                    return true;
                }
                default:
                    return true;
            }
        });

        Intent launchIntent = getIntent();
        boolean shortcutIntent = ShortcutsHelper.isShortcutIntent(launchIntent);
        boolean viaShortcut = savedInstanceState == null && handleShortcutIntent(launchIntent);

        if (!viaShortcut) {
            Long cur = store.getCurrentId();
            if (cur == null || cur < 0 || store.findById(cur) == null) {
                if (store.all().isEmpty()) {
                    renderAccounts();
                } else {
                    switchTo(store.all().get(0).id, false);
                }
            } else {
                switchTo(cur, false);
            }
        }

        // 恢复上次的全屏状态；调试 extra 优先
        if (store.isFullscreen()) enterFullscreen();

        // 调试入口：am start --ez show_drawer true / --el start_account <id> / --ez fullscreen true
        if (savedInstanceState == null && launchIntent != null && !shortcutIntent)
            handleLaunchExtras(launchIntent);
        if (shortcutIntent) consumeShortcutIntent(launchIntent);
    }

    @Override
    protected void onNewIntent(Intent launchIntent) {
        super.onNewIntent(launchIntent);
        setIntent(launchIntent);
        if (store == null || drawerLayout == null) return;
        store.reload();
        boolean shortcutIntent = ShortcutsHelper.isShortcutIntent(launchIntent);
        if (shortcutIntent) {
            handleShortcutIntent(launchIntent);
            consumeShortcutIntent(launchIntent);
        } else if (launchIntent != null) {
            handleLaunchExtras(launchIntent);
        }
    }

    /** 消费一次性启动参数，避免退出全屏/切号后重建 Activity 又重放旧快捷方式。 */
    private void consumeShortcutIntent(Intent intent) {
        Intent consumed = new Intent(intent);
        consumed.removeExtra(ShortcutsHelper.EXTRA_ACCOUNT);
        consumed.removeExtra(ShortcutsHelper.EXTRA_POOL);
        consumed.removeExtra(ShortcutsHelper.EXTRA_TOKEN);
        consumed.setAction(Intent.ACTION_MAIN);
        setIntent(consumed);
    }

    private boolean handleShortcutIntent(Intent i) {
        if (!ShortcutsHelper.isShortcutIntent(i)) return false;
        if (ShortcutsHelper.isPoolShortcutIntent(i)) {
            if (mergedPools != null) mergedPools.reload();
            MergedPoolStore.MergedAccountPool pool = ShortcutsHelper.resolvePool(mergedPools, i);
            if (pool == null || pool.memberAccountIds.isEmpty()) {
                toast(getString(R.string.toast_shortcut_invalid));
                return false;
            }
            activateMergedPool(pool.id);
            enterFullscreen();
            return true;
        }
        Account a = ShortcutsHelper.resolve(store, i);
        if (a == null) {
            toast(getString(R.string.toast_shortcut_invalid));
            return false;
        }
        if (!switchTo(a.id, true)) return false;
        enterFullscreen();
        return true;
    }

    private void handleLaunchExtras(Intent launchIntent) {
        // M1: 调试/自动化参数仅 debug 构建响应；release 对 intent extra 不做任何动作，
        // 避免第三方应用通过显式 intent 操纵账号配置（如改写代理）。
        if (!LaunchCommands.enabled(BuildConfig.DEBUG)) return;
        LaunchCommands cmd = LaunchCommands.fromIntent(launchIntent);
        // 先切账号（switchTo 会关抽屉），再处理全屏/主题，最后开抽屉，保证终态符合预期
        if (cmd.startAccount >= 0 && store.findById(cmd.startAccount) != null) {
            switchTo(cmd.startAccount, true);
        }
        if (cmd.hasDarkTheme) {
            setDarkTheme(cmd.darkTheme, false);
        }
        if (cmd.hasFullscreen) {
            if (cmd.fullscreen) {
                enterFullscreen();
            } else {
                exitFullscreen();
            }
        }
        if (cmd.showDrawer) {
            drawerLayout.openDrawer(drawerContent);
        }
        if (cmd.hasOpenConfig) {
            long cfgId = cmd.openConfigId >= 0 ? cmd.openConfigId : store.getCurrentId();
            if (cfgId >= 0) {
                openConfig(cfgId, cmd.proxyPreset, cmd.proxyAutoTest, cmd.proxySave);
            }
        }
        if (launchIntent != null && launchIntent.getBooleanExtra("preview_update_dialog", false)) {
            AppUpdateHelper.ReleaseInfo sample = new AppUpdateHelper.ReleaseInfo(
                    "v1.4", "1.4", "Muse Launcher v1.4",
                    "• 新增：应用内一键检查更新与代理下载安装\n• 新增：可配置自定义下载目录与悬浮实时进度卡\n• 新增：长按图片保存、顶部渐变加载条与视频真全屏\n• 优化：后台延迟回收与 R8 精简（安装包缩至 1.4 MB）",
                    AppUpdateHelper.RELEASES_WEB_URL, "muse-launcher-v1.4.apk", 1450000L,
                    AppUpdateHelper.RELEASES_WEB_URL);
            availableUpdate = sample;
            refreshUpdateCardUi();
            mainHandler.postDelayed(() -> showUpdateDialog(sample), 300L);
        }
        if (launchIntent != null && launchIntent.getBooleanExtra("preview_context_menu", false)) {
            mainHandler.postDelayed(() -> {
                if (currentWebView != null) {
                    showWebContextMenu(currentWebView, store.getCurrentId(),
                            "https://cdn.muse.ai/assets/generated_poster_2026.png",
                            "https://muse.ai/space/demo");
                }
            }, 300L);
        }
        if (cmd.searchQuery != null) {
            searchInput.setText(cmd.searchQuery);
        }
        if (cmd.dumpAuth) {
            dumpAuthState();
        }
        if (cmd.addAccount) {
            addAccount();
        }
        if (cmd.hasDelAccount && cmd.delAccountId >= 0 && store.findById(cmd.delAccountId) != null) {
            deleteAccount(cmd.delAccountId);
        }
    }

    private void dumpAuthState() {
        for (Account a : store.all()) {
            Profile p = profileStore.getProfile(profileName(a.id));
            String cookies = null;
            try {
                cookies = p != null ? p.getCookieManager().getCookie("https://muse.ai/") : null;
            } catch (Exception ignored) {
            }
            Log.i("MuseAuth", "acct=" + a.id + " name=" + a.name
                    + " cookies=" + cookieNames(cookies));
            WebView wv = webViews.get(a.id);
            if (wv != null) {
                wv.evaluateJavascript(
                        "(function(){try{return 'LS:'+(Object.keys(localStorage).join(',')||'-')"
                                + "+'|CK:'+document.cookie}catch(e){return 'ERR:'+e}})()",
                        v -> Log.i("MuseAuth", "acct=" + a.id + " js=" + v));
            } else {
                Log.i("MuseAuth", "acct=" + a.id + " js=<no webview>");
            }
        }
    }

    private static String cookieNames(String header) {
        if (header == null) return "null";
        StringBuilder sb = new StringBuilder("[");
        for (String c : header.split(";")) {
            c = c.trim();
            int eq = c.indexOf('=');
            sb.append(eq > 0 ? c.substring(0, eq) : c).append(' ');
        }
        return sb.append(']').toString();
    }

    // ---------- 日夜模式切换（侧栏 + Muse 网页同步） ----------

    private Configuration nightModeConfiguration() {
        Configuration cfg = new Configuration(getResources().getConfiguration());
        cfg.uiMode = (cfg.uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
                | (darkTheme ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
        return cfg;
    }

    /** 基于当前日夜模式缓存显式配置上下文，避免每次 renderAccounts 重复分配 Context/Resources */
    private Context themedContext() {
        if (cachedThemedContext == null) {
            cachedThemedContext = createConfigurationContext(nightModeConfiguration());
        }
        return cachedThemedContext;
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        cachedThemedContext = null;
    }

    private void setDarkTheme(boolean dark, boolean showToast) {
        if (darkTheme == dark) return;
        darkTheme = dark;
        cachedThemedContext = null;
        store.setDarkTheme(dark);
        AppCompatDelegate.setDefaultNightMode(
                dark ? AppCompatDelegate.MODE_NIGHT_YES : AppCompatDelegate.MODE_NIGHT_NO);
        applyThemeToNativeUi();
        syncThemeToAllWebViews();
        if (showToast) {
            toast(getString(dark ? R.string.toast_theme_dark : R.string.toast_theme_light));
        }
    }

    private void showGlobalSettingsDialog() {
        if (isFinishing() || isDestroyed()) return;
        if (globalSettingsDialog != null && globalSettingsDialog.isShowing()) {
            try { globalSettingsDialog.dismiss(); } catch (Exception ignored) {}
        }
        Context tc = themedContext();
        View content = LayoutInflater.from(tc).inflate(R.layout.dialog_global_settings, null);
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(content);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int width = Math.min((int) (getResources().getDisplayMetrics().widthPixels * 0.90f), dp(420));
            dialog.getWindow().setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        TextView gsThemeSub = content.findViewById(R.id.gsThemeSub);
        TextView gsBtnTheme = content.findViewById(R.id.gsBtnTheme);
        TextView gsLangSub = content.findViewById(R.id.gsLangSub);
        TextView gsBtnLangSystem = content.findViewById(R.id.gsBtnLangSystem);
        TextView gsBtnLangZh = content.findViewById(R.id.gsBtnLangZh);
        TextView gsBtnLangEn = content.findViewById(R.id.gsBtnLangEn);
        TextView gsAutoApproveBadge = content.findViewById(R.id.gsAutoApproveBadge);
        android.widget.RadioGroup gsGroup = content.findViewById(R.id.gsAutoApproveGroup);
        TextView gsDownloadPath = content.findViewById(R.id.gsDownloadPath);
        TextView gsBtnResetDir = content.findViewById(R.id.gsBtnResetDir);
        TextView gsBtnPickDir = content.findViewById(R.id.gsBtnPickDir);
        TextView gsUpdateSub = content.findViewById(R.id.gsUpdateSub);
        TextView gsBtnCheckUpdate = content.findViewById(R.id.gsBtnCheckUpdate);
        TextView gsBtnClose = content.findViewById(R.id.gsBtnClose);

        // 同步主题文案
        if (gsThemeSub != null) {
            gsThemeSub.setText(darkTheme ? R.string.gs_theme_sub_dark : R.string.gs_theme_sub_light);
        }
        if (gsBtnTheme != null) {
            gsBtnTheme.setText(darkTheme ? R.string.gs_theme_btn_to_light : R.string.gs_theme_btn_to_dark);
            gsBtnTheme.setOnClickListener(v -> {
                setDarkTheme(!darkTheme, true);
                dialog.dismiss();
                showGlobalSettingsDialog();
            });
        }

        // 同步界面语言
        String curLang = store.getLanguage();
        if (gsLangSub != null) {
            gsLangSub.setText(LocaleHelper.LANG_ZH.equals(curLang) ? R.string.gs_lang_sub_zh
                    : LocaleHelper.LANG_EN.equals(curLang) ? R.string.gs_lang_sub_en
                    : R.string.gs_lang_sub_system);
        }
        Runnable refreshLangButtons = () -> {
            String active = store.getLanguage();
            Context cardCtx = themedContext();
            styleLangButton(cardCtx, gsBtnLangSystem, LocaleHelper.LANG_SYSTEM.equals(active));
            styleLangButton(cardCtx, gsBtnLangZh, LocaleHelper.LANG_ZH.equals(active));
            styleLangButton(cardCtx, gsBtnLangEn, LocaleHelper.LANG_EN.equals(active));
        };
        refreshLangButtons.run();
        View.OnClickListener langClick = v -> {
            String chosen = v == gsBtnLangZh ? LocaleHelper.LANG_ZH
                    : v == gsBtnLangEn ? LocaleHelper.LANG_EN
                    : LocaleHelper.LANG_SYSTEM;
            if (chosen.equals(store.getLanguage())) return;
            store.setLanguage(chosen);
            dialog.dismiss();
            boolean changed = LocaleHelper.applyLanguage(chosen);
            if (!changed) {
                toast(getString(R.string.toast_language_changed));
            }
        };
        if (gsBtnLangSystem != null) gsBtnLangSystem.setOnClickListener(langClick);
        if (gsBtnLangZh != null) gsBtnLangZh.setOnClickListener(langClick);
        if (gsBtnLangEn != null) gsBtnLangEn.setOnClickListener(langClick);

        // 同步自动审批分级
        final boolean[] suppress = { true };
        int checkId = autoApproveLevel == AutoApproveHelper.LEVEL_FULL_BACKGROUND ? R.id.gsRbL3
                : autoApproveLevel == AutoApproveHelper.LEVEL_MULTI_ACCOUNT ? R.id.gsRbL2
                : autoApproveLevel == AutoApproveHelper.LEVEL_FOREGROUND ? R.id.gsRbL1
                : R.id.gsRbL0;
        if (gsGroup != null) gsGroup.check(checkId);
        if (gsAutoApproveBadge != null) {
            gsAutoApproveBadge.setText(autoApproveLevel == AutoApproveHelper.LEVEL_OFF
                    ? getString(R.string.gs_auto_approve_off)
                    : "L" + autoApproveLevel + " · " + autoApproveLevelShortName(autoApproveLevel));
        }
        suppress[0] = false;
        if (gsGroup != null) {
            gsGroup.setOnCheckedChangeListener((group, checkedId) -> {
                if (suppress[0]) return;
                int chosen = checkedId == R.id.gsRbL3 ? AutoApproveHelper.LEVEL_FULL_BACKGROUND
                        : checkedId == R.id.gsRbL2 ? AutoApproveHelper.LEVEL_MULTI_ACCOUNT
                        : checkedId == R.id.gsRbL1 ? AutoApproveHelper.LEVEL_FOREGROUND
                        : AutoApproveHelper.LEVEL_OFF;
                if (chosen == autoApproveLevel) return;
                if (autoApproveLevel == AutoApproveHelper.LEVEL_OFF && chosen > AutoApproveHelper.LEVEL_OFF) {
                    new AlertDialog.Builder(this)
                            .setTitle(R.string.gs_auto_approve_confirm_title)
                            .setMessage(getString(R.string.gs_auto_approve_confirm_msg,
                                    chosen, autoApproveLevelShortName(chosen)))
                            .setNegativeButton(R.string.btn_cancel, (d, w) -> {
                                suppress[0] = true;
                                group.check(R.id.gsRbL0);
                                suppress[0] = false;
                            })
                            .setPositiveButton(R.string.gs_auto_approve_confirm_ok, (d, w) -> {
                                setAutoApproveLevel(chosen);
                                if (gsAutoApproveBadge != null) {
                                    gsAutoApproveBadge.setText("L" + chosen + " · " + autoApproveLevelShortName(chosen));
                                }
                            })
                            .show();
                } else {
                    setAutoApproveLevel(chosen);
                    if (gsAutoApproveBadge != null) {
                        gsAutoApproveBadge.setText(chosen == AutoApproveHelper.LEVEL_OFF
                                ? getString(R.string.gs_auto_approve_off)
                                : "L" + chosen + " · " + autoApproveLevelShortName(chosen));
                    }
                }
            });
        }

        // 多号常驻上限、后台保活服务与一键静默预热
        TextView gsKeepAliveBadge = content.findViewById(R.id.gsKeepAliveBadge);
        TextView gsCapAuto = content.findViewById(R.id.gsCapAuto);
        TextView gsCap6 = content.findViewById(R.id.gsCap6);
        TextView gsCap10 = content.findViewById(R.id.gsCap10);
        TextView gsCap16 = content.findViewById(R.id.gsCap16);
        TextView gsCapAll = content.findViewById(R.id.gsCapAll);
        TextView gsBtnBgKeepAlive = content.findViewById(R.id.gsBtnBgKeepAlive);
        TextView gsBtnPrewarm = content.findViewById(R.id.gsBtnPrewarm);
        TextView gsBtnFpIsolation = content.findViewById(R.id.gsBtnFpIsolation);
        Runnable refreshKeepAliveCard = () -> {
            Context cardCtx = themedContext();
            int storedCap = store.getWebViewCapacity();
            int effCap = webViews != null ? webViews.getMaxAlive() : resolveWebViewCapacity();
            int aliveNow = webViews != null ? webViews.size() : 0;
            if (gsKeepAliveBadge != null) {
                gsKeepAliveBadge.setText("常驻 " + aliveNow + "/" + (effCap >= 99 ? "不限" : effCap));
            }
            styleLangButton(cardCtx, gsCapAuto, storedCap == 0);
            styleLangButton(cardCtx, gsCap6, storedCap == 6);
            styleLangButton(cardCtx, gsCap10, storedCap == 10);
            styleLangButton(cardCtx, gsCap16, storedCap == 16);
            styleLangButton(cardCtx, gsCapAll, storedCap >= 99);
            if (gsBtnBgKeepAlive != null) {
                gsBtnBgKeepAlive.setText(bgKeepAliveEnabled ? "后台保活：开" : "后台保活：关");
                styleLangButton(cardCtx, gsBtnBgKeepAlive, bgKeepAliveEnabled);
            }
            if (gsBtnPrewarm != null) {
                gsBtnPrewarm.setText(prewarmRunning ? "预热中…" : "预热已登录号");
            }
            if (gsBtnFpIsolation != null) {
                boolean fpOn = store.isFingerprintIsolationEnabled();
                gsBtnFpIsolation.setText(fpOn
                        ? "多号独立指纹隔离：开（各号独立设备/时区/语言）"
                        : "多号独立指纹隔离：关（各号配置仍可单独设时区/语言）");
                styleLangButton(cardCtx, gsBtnFpIsolation, fpOn);
            }
        };
        refreshKeepAliveCard.run();
        View.OnClickListener capClick = v -> {
            int chosen = v == gsCap6 ? 6
                    : v == gsCap10 ? 10
                    : v == gsCap16 ? 16
                    : v == gsCapAll ? 99 : 0;
            store.setWebViewCapacity(chosen);
            int eff = resolveWebViewCapacity();
            if (webViews != null) webViews.setMaxAlive(eff);
            refreshKeepAliveCard.run();
            toast(chosen == 0 ? "已恢复自动常驻上限（" + eff + " 个）"
                    : (chosen >= 99 ? "已设为全部账号常驻" : "已将多号常驻上限设为 " + eff + " 个"));
        };
        if (gsCapAuto != null) gsCapAuto.setOnClickListener(capClick);
        if (gsCap6 != null) gsCap6.setOnClickListener(capClick);
        if (gsCap10 != null) gsCap10.setOnClickListener(capClick);
        if (gsCap16 != null) gsCap16.setOnClickListener(capClick);
        if (gsCapAll != null) gsCapAll.setOnClickListener(capClick);
        if (gsBtnBgKeepAlive != null) {
            gsBtnBgKeepAlive.setOnClickListener(v -> {
                setBgKeepAliveEnabled(!bgKeepAliveEnabled);
                refreshKeepAliveCard.run();
            });
        }
        if (gsBtnPrewarm != null) {
            gsBtnPrewarm.setOnClickListener(v -> {
                dialog.dismiss();
                prewarmLoggedAccounts();
            });
        }
        if (gsBtnFpIsolation != null) {
            gsBtnFpIsolation.setOnClickListener(v -> {
                boolean next = !store.isFingerprintIsolationEnabled();
                store.setFingerprintIsolationEnabled(next);
                refreshKeepAliveCard.run();
                // 销毁所有已存活 WebView 并重建当前页，确保新指纹配置立即生效
                rebuildAllWebViewsForFingerprintChange();
                toast(next
                        ? "已开启多号独立指纹隔离并重建当前会话"
                        : "已关闭多号独立指纹隔离并恢复默认设备");
            });
        }

        // 主任务面板（跨账号简报，默认关闭）
        TextView gsTaskBoardSub = content.findViewById(R.id.gsTaskBoardSub);
        TextView gsBtnTaskBoard = content.findViewById(R.id.gsBtnTaskBoard);
        Runnable refreshTaskBoardCard = () -> {
            Context cardCtx = themedContext();
            if (taskBoardEnabled) {
                if (gsTaskBoardSub != null) {
                    gsTaskBoardSub.setText(R.string.gs_task_board_sub_on);
                }
                if (gsBtnTaskBoard != null) {
                    gsBtnTaskBoard.setText(R.string.gs_state_on);
                    gsBtnTaskBoard.setBackground(ContextCompat.getDrawable(cardCtx, R.drawable.bg_blue_btn));
                    gsBtnTaskBoard.setTextColor(0xFFFFFFFF);
                }
            } else {
                if (gsTaskBoardSub != null) {
                    gsTaskBoardSub.setText(R.string.gs_task_board_sub_off);
                }
                if (gsBtnTaskBoard != null) {
                    gsBtnTaskBoard.setText(R.string.gs_state_off);
                    gsBtnTaskBoard.setBackground(ContextCompat.getDrawable(cardCtx, R.drawable.bg_editbtn));
                    gsBtnTaskBoard.setTextColor(ContextCompat.getColor(cardCtx, R.color.btn_gray_text));
                }
            }
        };
        refreshTaskBoardCard.run();
        if (gsBtnTaskBoard != null) {
            gsBtnTaskBoard.setOnClickListener(v -> {
                setTaskBoardEnabled(!taskBoardEnabled);
                refreshTaskBoardCard.run();
            });
        }

        // 本地共享区（多账号零登录接力）
        TextView gsBtnSharedSpace = content.findViewById(R.id.gsBtnSharedSpace);
        TextView gsBtnSharedAutoArchive = content.findViewById(R.id.gsBtnSharedAutoArchive);
        Runnable refreshSharedCard = () -> {
            Context cardCtx = themedContext();
            int grayText = ContextCompat.getColor(cardCtx, R.color.btn_gray_text);
            if (gsBtnSharedSpace != null) {
                gsBtnSharedSpace.setText(sharedSpaceEnabled ? R.string.gs_state_on : R.string.gs_state_off);
                gsBtnSharedSpace.setBackground(ContextCompat.getDrawable(cardCtx,
                        sharedSpaceEnabled ? R.drawable.bg_blue_btn : R.drawable.bg_editbtn));
                gsBtnSharedSpace.setTextColor(sharedSpaceEnabled ? 0xFFFFFFFF : grayText);
            }
            if (gsBtnSharedAutoArchive != null) {
                gsBtnSharedAutoArchive.setText(sharedAutoArchiveEnabled ? R.string.gs_state_on : R.string.gs_state_off);
                gsBtnSharedAutoArchive.setBackground(ContextCompat.getDrawable(cardCtx,
                        sharedAutoArchiveEnabled ? R.drawable.bg_blue_btn : R.drawable.bg_editbtn));
                gsBtnSharedAutoArchive.setTextColor(sharedAutoArchiveEnabled ? 0xFFFFFFFF : grayText);
            }
        };
        refreshSharedCard.run();
        if (gsBtnSharedSpace != null) {
            gsBtnSharedSpace.setOnClickListener(v -> {
                setSharedSpaceEnabled(!sharedSpaceEnabled);
                refreshSharedCard.run();
            });
        }
        if (gsBtnSharedAutoArchive != null) {
            gsBtnSharedAutoArchive.setOnClickListener(v -> {
                setSharedAutoArchiveEnabled(!sharedAutoArchiveEnabled);
                refreshSharedCard.run();
            });
        }

        // 同步下载目录
        String treeUri = store.getDownloadTreeUri();
        boolean hasCustomDir = treeUri != null && !treeUri.isEmpty();
        if (gsDownloadPath != null) {
            gsDownloadPath.setText(hasCustomDir
                    ? MediaDownloadHelper.formatTreeUriDisplay(treeUri)
                    : getString(R.string.drawer_download_dir_default));
        }
        if (gsBtnResetDir != null) {
            gsBtnResetDir.setVisibility(hasCustomDir ? View.VISIBLE : View.GONE);
            gsBtnResetDir.setOnClickListener(v -> {
                resetDownloadDir();
                if (gsDownloadPath != null) gsDownloadPath.setText(R.string.drawer_download_dir_default);
                gsBtnResetDir.setVisibility(View.GONE);
            });
        }
        if (gsBtnPickDir != null) {
            gsBtnPickDir.setOnClickListener(v -> {
                dialog.dismiss();
                openDownloadDirPicker();
            });
        }

        // 代理订阅管理（内置 sing-box，读内存单例 0ms 响应）
        TextView gsSubSummary = content.findViewById(R.id.gsSubSummary);
        TextView gsBtnSubManage = content.findViewById(R.id.gsBtnSubManage);
        ProxySubscriptionStore subStore = ProxySubscriptionStore.getInstance(this);
        Runnable updateSubSummaryView = () -> {
            int subCnt = subStore.allSubscriptions().size();
            int nodeCnt = subStore.totalNodeCount();
            if (gsSubSummary != null) {
                gsSubSummary.setText(nodeCnt > 0
                        ? getString(R.string.gs_sub_sub_fmt, subCnt, nodeCnt)
                        : getString(R.string.gs_sub_sub_empty));
            }
        };
        updateSubSummaryView.run();
        if (gsBtnSubManage != null) {
            gsBtnSubManage.setOnClickListener(v -> {
                Account curAcct = store.findById(store.getCurrentId());
                String curProxy = curAcct != null ? curAcct.proxy : "";
                ProxySubscriptionDialogs.showManageDialog(
                        this, subStore, store, curProxy, () -> {
                            subStore.reload();
                            updateSubSummaryView.run();
                            Account latest = store.findById(store.getCurrentId());
                            if (latest != null) ProxyHelper.applyForAccount(latest.id, latest.proxy);
                            if (localFilesNodeController != null) {
                                localFilesNodeController.syncAllAccountProxiesIfChanged(latest);
                            }
                        });
            });
        }

        // 账号备份（导出 / 导入）
        TextView gsBtnBackupExport = content.findViewById(R.id.gsBtnBackupExport);
        TextView gsBtnBackupImport = content.findViewById(R.id.gsBtnBackupImport);
        if (gsBtnBackupExport != null) {
            gsBtnBackupExport.setOnClickListener(v -> {
                dialog.dismiss();
                exportBackup();
            });
        }
        if (gsBtnBackupImport != null) {
            gsBtnBackupImport.setOnClickListener(v -> {
                dialog.dismiss();
                importBackup();
            });
        }

        // 同步版本更新
        if (gsUpdateSub != null) {
            gsUpdateSub.setText(availableUpdate != null
                    ? getString(R.string.drawer_update_available, availableUpdate.versionName)
                    : getString(R.string.drawer_update_current, BuildConfig.VERSION_NAME));
        }
        if (gsBtnCheckUpdate != null) {
            if (availableUpdate != null) {
                gsBtnCheckUpdate.setText(R.string.drawer_update_go);
                gsBtnCheckUpdate.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_editbtn_ok));
                gsBtnCheckUpdate.setTextColor(Color.WHITE);
            }
            gsBtnCheckUpdate.setOnClickListener(v -> {
                dialog.dismiss();
                if (availableUpdate != null) showUpdateDialog(availableUpdate);
                else checkForUpdates(true);
            });
        }

        if (gsBtnClose != null) gsBtnClose.setOnClickListener(v -> dialog.dismiss());
        globalSettingsDialog = dialog;
        dialog.show();
    }

    private boolean hasSameProxyAsCurrent(long accountId) {
        if (store == null) return true;
        long curId = store.getCurrentId();
        if (accountId == curId) return true;
        Account cur = store.findById(curId);
        Account other = store.findById(accountId);
        String curKey = ProxyHelper.normalizedProxyKey(cur != null ? cur.proxy : "");
        String otherKey = ProxyHelper.normalizedProxyKey(other != null ? other.proxy : "");
        return curKey.equals(otherKey);
    }

    private boolean shouldKeepInactiveWebViewAlive(long accountId) {
        // Android ProxyController 是进程级全局单例：仅当失活账号与当前前台账号使用相同代理出口时
        // 才允许后台保活，杜绝不同代理账号在后台发心跳/重连 WebSocket 串走当前前台账号 IP。
        if (!hasSameProxyAsCurrent(accountId)) {
            return false;
        }
        return !inBackground
                || bgKeepAliveEnabled
                || autoApproveLevel >= AutoApproveHelper.LEVEL_MULTI_ACCOUNT
                || (taskBoardEnabled && taskBoard.hasRunningTask(accountId));
    }

    private void setBgKeepAliveEnabled(boolean enabled) {
        bgKeepAliveEnabled = enabled;
        store.setBgKeepAliveEnabled(enabled);
        if (enabled) {
            if (android.os.Build.VERSION.SDK_INT >= 33
                    && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this,
                        new String[]{Manifest.permission.POST_NOTIFICATIONS}, 4202);
            }
            KeepAliveService.start(this, Math.max(1, webViews != null ? webViews.size() : 1));
            toast("已开启后台持续保活（锁屏/切应用不断线）");
        } else {
            KeepAliveService.stop(this);
            toast("已关闭后台持续保活");
        }
    }

    /**
     * 按 1.2s 错峰在后台静默预热与当前前台账号同代理出口的已登录账号：
     * 因 Android WebView 共享进程级 ProxyController，仅预热同代理账号，杜绝后台预热劫持/串改前台账号 IP。
     */
    private void prewarmLoggedAccounts() {
        if (prewarmRunning || store == null || webViews == null) return;
        int cap = webViews.getMaxAlive();
        int room = cap - webViews.size();
        if (room <= 0) {
            toast("已达当前常驻上限（" + cap + " 个），请先调高上限");
            return;
        }
        Account curAcct = store.findById(store.getCurrentId());
        String curProxyKey = ProxyHelper.normalizedProxyKey(curAcct != null ? curAcct.proxy : "");
        List<Account> candidates = new ArrayList<>();
        int skippedDiffProxy = 0;
        for (Account a : store.all()) {
            if (!webViews.contains(a.id) && a.logged) {
                if (curProxyKey.equals(ProxyHelper.normalizedProxyKey(a.proxy))) {
                    candidates.add(a);
                } else {
                    skippedDiffProxy++;
                }
            }
        }
        if (candidates.isEmpty() && skippedDiffProxy == 0) {
            for (Account a : store.all()) {
                if (!webViews.contains(a.id)) {
                    if (curProxyKey.equals(ProxyHelper.normalizedProxyKey(a.proxy))) {
                        candidates.add(a);
                    } else {
                        skippedDiffProxy++;
                    }
                }
            }
        }
        if (candidates.isEmpty()) {
            toast(skippedDiffProxy > 0
                    ? ("其余 " + skippedDiffProxy + " 个账号代理不同，为防串 IP 将在切号时按需加载")
                    : "所有同代理账号均已在后台常驻，可直接秒切");
            return;
        }
        final int targetCount = Math.min(room, candidates.size());
        final int skippedCount = skippedDiffProxy;
        final List<Account> queue = new ArrayList<>(candidates.subList(0, targetCount));
        prewarmRunning = true;
        toast("开始后台静默预热 " + targetCount + " 个同代理账号…");
        scheduleNextPrewarmStep(queue, 0, curProxyKey, skippedCount);
    }

    private void scheduleNextPrewarmStep(List<Account> queue, int index, String expectedProxyKey, int skippedCount) {
        if (isFinishing() || isDestroyed() || index >= queue.size()) {
            prewarmRunning = false;
            if (!isFinishing() && !isDestroyed()) {
                Account cur = store.findById(store.getCurrentId());
                if (cur != null) ProxyHelper.applyForAccount(cur.id, cur.proxy);
                if (bgKeepAliveEnabled && webViews != null) {
                    KeepAliveService.start(this, Math.max(1, webViews.size()));
                }
                String extra = skippedCount > 0 ? ("（" + skippedCount + " 个不同代理号将在切号时加载）") : "";
                toast("预热完成，当前共常驻 " + (webViews != null ? webViews.size() : 0) + " 个账号" + extra);
            }
            return;
        }
        mainHandler.postDelayed(() -> {
            if (isFinishing() || isDestroyed()) {
                prewarmRunning = false;
                return;
            }
            Account cur = store.findById(store.getCurrentId());
            String liveProxyKey = ProxyHelper.normalizedProxyKey(cur != null ? cur.proxy : "");
            if (!expectedProxyKey.equals(liveProxyKey)) {
                prewarmRunning = false; // 用户切到了不同代理的账号，中止旧队列防止串 IP
                return;
            }
            Account a = queue.get(index);
            if (store.findById(a.id) != null && !webViews.contains(a.id)
                    && webViews.size() < webViews.getMaxAlive()
                    && expectedProxyKey.equals(ProxyHelper.normalizedProxyKey(a.proxy))) {
                WebView wv = getOrCreateWebView(a);
                if (wv != null && wv != currentWebView) {
                    wv.setVisibility(View.INVISIBLE);
                    wv.onResume();
                }
            }
            scheduleNextPrewarmStep(queue, index + 1, expectedProxyKey, skippedCount);
        }, index == 0 ? 150L : 1200L);
    }

    private void setAutoApproveLevel(int level) {
        int clamped = AutoApproveHelper.clampLevel(level);
        autoApproveLevel = clamped;
        store.setAutoApproveLevel(clamped);
        refreshGlobalSettingsBadgeUi();
        String js = AutoApproveHelper.buildSyncScript(clamped);
        for (Map.Entry<Long, WebView> en : webViews.snapshot().entrySet()) {
            long accId = en.getKey();
            WebView wv = en.getValue();
            if (wv == null) continue;
            if (wv != currentWebView) {
                boolean keepAlive = shouldKeepInactiveWebViewAlive(accId);
                wv.setVisibility(keepAlive ? View.INVISIBLE : View.GONE);
                if (keepAlive) wv.onResume();
                else wv.onPause();
            }
            if (wv.getUrl() == null || MuseUrlHelper.isMusePage(wv.getUrl())) {
                wv.evaluateJavascript(js, null);
            }
        }
        if (clamped == AutoApproveHelper.LEVEL_OFF) {
            toast(getString(R.string.toast_auto_approve_off));
        } else {
            toast(getString(R.string.toast_auto_approve_set, clamped, autoApproveLevelShortName(clamped)));
        }
    }

    private void styleLangButton(Context ctx, TextView btn, boolean selected) {
        if (btn == null) return;
        btn.setBackground(ContextCompat.getDrawable(ctx, selected ? R.drawable.bg_blue_btn : R.drawable.bg_editbtn));
        btn.setTextColor(selected ? 0xFFFFFFFF : ContextCompat.getColor(ctx, R.color.btn_gray_text));
    }

    private String autoApproveLevelShortName(int level) {
        switch (AutoApproveHelper.clampLevel(level)) {
            case AutoApproveHelper.LEVEL_FOREGROUND:
                return getString(R.string.gs_auto_approve_short_l1);
            case AutoApproveHelper.LEVEL_MULTI_ACCOUNT:
                return getString(R.string.gs_auto_approve_short_l2);
            case AutoApproveHelper.LEVEL_FULL_BACKGROUND:
                return getString(R.string.gs_auto_approve_short_l3);
            default:
                return getString(R.string.gs_auto_approve_short_l0);
        }
    }

    private String localizeTaskText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        switch (raw) {
            case "新对话任务":
                return getString(R.string.task_default_title_new);
            case "重新生成任务":
                return getString(R.string.task_default_title_regen);
            case "等待审批":
                return getString(R.string.task_default_title_waiting);
            case "正在生成回复…":
                return getString(R.string.task_default_summary_generating);
            case "等待审核确认":
                return getString(R.string.task_default_summary_waiting);
            case "回复已完成":
                return getString(R.string.task_default_summary_done);
            case "页面已休眠回收，点击查看最新状态":
                return getString(R.string.task_default_summary_evicted);
            default:
                return raw;
        }
    }

    private void setTaskBoardEnabled(boolean enabled) {
        if (taskBoardEnabled == enabled) return;
        taskBoardEnabled = enabled;
        store.setTaskBoardEnabled(enabled);
        if (!enabled) {
            showingTaskTab = false;
            taskBoard.clearAll();
        }
        String js = TaskProbeHelper.buildSyncScript(enabled);
        for (Map.Entry<Long, WebView> en : webViews.snapshot().entrySet()) {
            long accId = en.getKey();
            WebView wv = en.getValue();
            if (wv == null) continue;
            if (wv != currentWebView && !shouldKeepInactiveWebViewAlive(accId)) {
                wv.setVisibility(View.GONE);
                wv.onPause();
            }
            if (wv.getUrl() == null || MuseUrlHelper.isMusePage(wv.getUrl())) {
                wv.evaluateJavascript(js, null);
            }
        }
        refreshTaskBoardVisibility();
        renderTaskBoard();
        refreshGlobalSettingsBadgeUi();
        toast(getString(enabled ? R.string.toast_task_board_on : R.string.toast_task_board_off));
    }

    private void refreshGlobalSettingsBadgeUi() {
        if (globalSettingsBadge == null) return;
        List<String> parts = new ArrayList<>(3);
        if (autoApproveLevel > AutoApproveHelper.LEVEL_OFF) {
            parts.add(getString(R.string.gs_badge_approve, autoApproveLevel));
        }
        if (taskBoardEnabled) {
            parts.add(getString(R.string.gs_badge_task));
        }
        if (sharedSpaceEnabled) {
            parts.add(getString(R.string.gs_badge_shared));
        }
        if (parts.isEmpty()) {
            globalSettingsBadge.setVisibility(View.GONE);
        } else {
            globalSettingsBadge.setText(TextUtils.join(" · ", parts));
            globalSettingsBadge.setVisibility(View.VISIBLE);
        }
    }

    private void applyThemeToNativeUi() {
        Context tc = themedContext();
        int bg = ContextCompat.getColor(tc, R.color.bg);
        int chatBg = ContextCompat.getColor(tc, R.color.chat_bg);
        int railBg = ContextCompat.getColor(tc, R.color.rail_bg);
        int drawerBg = ContextCompat.getColor(tc, R.color.drawer_bg);
        int splashBg = ContextCompat.getColor(tc, R.color.splash_bg);
        int textPrimary = ContextCompat.getColor(tc, R.color.text_primary);
        int textMuted = ContextCompat.getColor(tc, R.color.text_muted);
        int textDim = ContextCompat.getColor(tc, R.color.text_dim);
        int iconPrimary = ContextCompat.getColor(tc, R.color.icon_primary);
        int iconSearch = ContextCompat.getColor(tc, R.color.icon_search);
        int blue = ContextCompat.getColor(tc, R.color.blue);
        int fabText = ContextCompat.getColor(tc, R.color.fab_text);

        Window window = getWindow();
        if (window != null) {
            window.setStatusBarColor(bg);
            window.setNavigationBarColor(bg);
            WindowInsetsControllerCompat insets =
                    WindowCompat.getInsetsController(window, window.getDecorView());
            if (insets != null) {
                insets.setAppearanceLightStatusBars(!darkTheme);
                insets.setAppearanceLightNavigationBars(!darkTheme);
            }
        }

        if (rootFrame != null) rootFrame.setBackgroundColor(bg);
        if (drawerLayout != null) drawerLayout.setBackgroundColor(bg);
        if (rail != null) rail.setBackgroundColor(railBg);
        if (drawerContent != null) drawerContent.setBackgroundColor(drawerBg);
        if (mainContentArea != null) mainContentArea.setBackgroundColor(chatBg);
        if (webContainer != null) webContainer.setBackgroundColor(chatBg);
        if (emptyState != null) emptyState.setBackgroundColor(chatBg);
        if (errorOverlay != null) errorOverlay.setBackgroundColor(chatBg);
        if (splash != null) splash.setBackgroundColor(splashBg);

        int toggleIcon = darkTheme ? R.drawable.ic_sun : R.drawable.ic_moon;
        String toggleCd = getString(darkTheme ? R.string.cd_theme_to_light : R.string.cd_theme_to_dark);
        ColorStateList iconPrimaryTint = ColorStateList.valueOf(iconPrimary);
        ColorStateList iconSearchTint = ColorStateList.valueOf(iconSearch);
        ColorStateList blueTint = ColorStateList.valueOf(blue);

        if (btnRailExpand != null) {
            btnRailExpand.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_rail_btn));
            btnRailExpand.setImageTintList(iconPrimaryTint);
        }
        if (btnRailQuickUpload != null) {
            btnRailQuickUpload.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_rail_btn));
            btnRailQuickUpload.setImageTintList(iconPrimaryTint);
        }
        if (btnThemeToggle != null) {
            btnThemeToggle.setImageResource(toggleIcon);
            btnThemeToggle.setContentDescription(toggleCd);
            btnThemeToggle.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_rail_btn));
            btnThemeToggle.setImageTintList(iconPrimaryTint);
        }
        if (btnFullscreen != null) {
            btnFullscreen.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_rail_btn));
            btnFullscreen.setImageTintList(iconPrimaryTint);
        }
        if (btnRailAdd != null) {
            btnRailAdd.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_rail_add));
            btnRailAdd.setImageTintList(blueTint);
        }
        if (btnDrawerThemeToggle != null) {
            btnDrawerThemeToggle.setImageResource(toggleIcon);
            btnDrawerThemeToggle.setContentDescription(toggleCd);
            btnDrawerThemeToggle.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_rail_btn));
            btnDrawerThemeToggle.setImageTintList(iconPrimaryTint);
        }
        if (btnCollapse != null) {
            btnCollapse.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_rail_btn));
            btnCollapse.setImageTintList(iconPrimaryTint);
        }
        if (drawerTitle != null) drawerTitle.setTextColor(textPrimary);
        if (accCount != null) accCount.setTextColor(textMuted);
        if (searchBox != null) searchBox.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_search));
        if (searchIcon != null) searchIcon.setImageTintList(iconSearchTint);
        if (searchInput != null) {
            searchInput.setTextColor(textPrimary);
            searchInput.setHintTextColor(textDim);
        }
        if (drawerEmpty instanceof TextView) ((TextView) drawerEmpty).setTextColor(textMuted);
        if (btnAddAccount != null) {
            btnAddAccount.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_addcard));
        }
        if (addPlusIcon != null) addPlusIcon.setImageTintList(blueTint);
        if (addAccountTitle != null) addAccountTitle.setTextColor(textPrimary);
        if (addAccountSub != null) addAccountSub.setTextColor(textMuted);
        if (shieldIcon != null) shieldIcon.setImageTintList(iconSearchTint);
        if (drawerFootnote != null) drawerFootnote.setTextColor(textMuted);

        if (emptyTile != null) emptyTile.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_mtile));
        if (emptyTitle != null) emptyTitle.setTextColor(textPrimary);
        if (emptySub != null) emptySub.setTextColor(textMuted);
        if (splashTile != null) splashTile.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_mtile));
        if (splashName != null) splashName.setTextColor(textPrimary);
        if (splashSub != null) splashSub.setTextColor(textMuted);
        if (errorTile != null) errorTile.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_mtile));
        if (errorTitle != null) errorTitle.setTextColor(textPrimary);
        if (errorMsg != null) errorMsg.setTextColor(textMuted);
        if (errorHint != null) errorHint.setTextColor(textMuted);

        if (btnBackToMuse != null) {
            btnBackToMuse.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_fab_muse));
        }
        if (iconBackToMuse != null) iconBackToMuse.setImageTintList(blueTint);
        if (textBackToMuse != null) textBackToMuse.setTextColor(fabText);
        if (downloadBanner != null) {
            downloadBanner.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_download_banner));
        }
        if (textDownloadTitle != null) textDownloadTitle.setTextColor(fabText);
        if (textDownloadSaved != null) textDownloadSaved.setTextColor(textMuted);
        if (downloadProgressBar != null) {
            downloadProgressBar.setProgressDrawable(
                    ContextCompat.getDrawable(tc, R.drawable.bg_download_progress));
        }
        int btnGrayText = ContextCompat.getColor(tc, R.color.btn_gray_text);
        if (downloadBadge != null && downloadBadgeIcon != null) {
            boolean active = bannerDownloadToken != null;
            downloadBadge.setBackground(ContextCompat.getDrawable(tc,
                    active ? R.drawable.bg_download_badge_active : R.drawable.bg_download_badge_done));
            downloadBadgeIcon.setImageTintList(ColorStateList.valueOf(active ? blue : Color.WHITE));
        }
        if (btnOpenDownload != null) {
            boolean active = bannerDownloadToken != null;
            btnOpenDownload.setBackground(ContextCompat.getDrawable(tc,
                    active ? R.drawable.bg_pill_btn_muted : R.drawable.bg_pill_btn_primary));
            btnOpenDownload.setTextColor(active ? btnGrayText : Color.WHITE);
        }
        View bottomDivider = findViewById(R.id.drawerBottomDivider);
        if (bottomDivider != null) {
            bottomDivider.setBackgroundColor(ContextCompat.getColor(tc, R.color.line));
        }
        if (btnGlobalSettings != null) {
            btnGlobalSettings.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_card));
        }
        if (globalSettingsIcon != null) globalSettingsIcon.setImageTintList(ColorStateList.valueOf(textMuted));
        if (globalSettingsTitle != null) globalSettingsTitle.setTextColor(textPrimary);
        if (globalSettingsBadge != null) globalSettingsBadge.setTextColor(blue);
        refreshGlobalSettingsBadgeUi();
        if (downloadDirCard != null) {
            downloadDirCard.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_card));
        }
        if (downloadDirTitle != null) downloadDirTitle.setTextColor(textPrimary);
        if (downloadDirPath != null) downloadDirPath.setTextColor(textMuted);
        if (btnPickDownloadDir != null) {
            btnPickDownloadDir.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_editbtn));
            btnPickDownloadDir.setTextColor(btnGrayText);
        }
        if (btnResetDownloadDir != null) {
            btnResetDownloadDir.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_editbtn));
            btnResetDownloadDir.setTextColor(btnGrayText);
        }
        if (btnRailTasks != null) {
            btnRailTasks.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_rail_btn));
            btnRailTasks.setImageTintList(ColorStateList.valueOf(iconPrimary));
        }
        if (taskBoardSummary != null) taskBoardSummary.setTextColor(textMuted);
        if (btnClearAllTasks != null) {
            btnClearAllTasks.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_editbtn));
            btnClearAllTasks.setTextColor(btnGrayText);
        }
        if (taskBoardEmpty != null) taskBoardEmpty.setTextColor(textMuted);
        applySharedSpaceThemeUi(tc, textPrimary, textMuted, iconPrimary, btnGrayText);
        refreshTaskBoardVisibility();
        renderTaskBoard();
        renderSharedSpace(false);
        refreshUpdateCardUi();

        renderAccounts();
    }

    private void syncThemeCookie(long accountId) {
        if (profileStore == null) return;
        try {
            Profile p = profileStore.getProfile(profileName(accountId));
            if (p == null) return;
            CookieManager cm = p.getCookieManager();
            String existing = cm.getCookie(START_URL);
            cm.setCookie(START_URL, ThemeCookieHelper.buildClearHostThemeCookieHeader());
            cm.setCookie(START_URL, ThemeCookieHelper.buildThemeCookieHeader(existing, darkTheme));
            cm.flush();
        } catch (Exception ignored) {
        }
    }

    private void syncThemeToAllWebViews() {
        Configuration cfg = nightModeConfiguration();
        int chatBg = ContextCompat.getColor(themedContext(), R.color.chat_bg);
        String js = ThemeCookieHelper.buildDomThemeSyncScript(darkTheme);
        // 仅同步当前存活 WebView 的 Cookie 与 DOM（休眠账号打开时会自动同步主题 Cookie，免主线程全量刷盘）
        for (Map.Entry<Long, WebView> entry : webViews.snapshot().entrySet()) {
            syncThemeCookie(entry.getKey());
            WebView wv = entry.getValue();
            if (wv == null) continue;
            wv.setBackgroundColor(chatBg);
            try {
                wv.dispatchConfigurationChanged(cfg);
            } catch (Exception ignored) {
            }
            String url = wv.getUrl();
            if (url == null || MuseUrlHelper.isMusePage(url)) {
                wv.evaluateJavascript(js, null);
            }
        }
    }

    // ---------- 外部页面悬浮返回 Muse 按钮 ----------

    private void setupBackToMuseButton() {
        if (btnBackToMuse == null) return;
        final int touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        btnBackToMuse.setOnClickListener(v -> returnToMuse());
        btnBackToMuse.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    fabDownRawX = event.getRawX();
                    fabDownRawY = event.getRawY();
                    fabStartTransX = v.getTranslationX();
                    fabStartTransY = v.getTranslationY();
                    fabDragging = false;
                    v.setPressed(true);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = event.getRawX() - fabDownRawX;
                    float dy = event.getRawY() - fabDownRawY;
                    if (!fabDragging && Math.hypot(dx, dy) > touchSlop) {
                        fabDragging = true;
                        v.setPressed(false);
                    }
                    if (fabDragging && mainContentArea != null) {
                        float nextX = fabStartTransX + dx;
                        float nextY = fabStartTransY + dy;
                        int margin = dp(8);
                        float minTransX = -(v.getLeft() - margin);
                        float maxTransX = (mainContentArea.getWidth() - v.getRight()) - margin;
                        float minTransY = -(v.getTop() - margin);
                        float maxTransY = (mainContentArea.getHeight() - v.getBottom()) - margin;
                        if (minTransX > maxTransX) {
                            float tmp = minTransX;
                            minTransX = maxTransX;
                            maxTransX = tmp;
                        }
                        if (minTransY > maxTransY) {
                            float tmp = minTransY;
                            minTransY = maxTransY;
                            maxTransY = tmp;
                        }
                        v.setTranslationX(Math.max(minTransX, Math.min(maxTransX, nextX)));
                        v.setTranslationY(Math.max(minTransY, Math.min(maxTransY, nextY)));
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    v.setPressed(false);
                    if (!fabDragging) {
                        v.performClick();
                    }
                    fabDragging = false;
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    v.setPressed(false);
                    fabDragging = false;
                    return true;
                default:
                    return false;
            }
        });
    }

    private void updateBackToMuseButton() {
        if (btnBackToMuse == null) return;
        String url = currentWebView != null ? currentWebView.getUrl() : null;
        boolean show = currentWebView != null
                && !store.all().isEmpty()
                && MuseUrlHelper.isExternalPage(url);
        btnBackToMuse.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void returnToMuse() {
        if (currentWebView == null) return;
        long curId = store.getCurrentId();
        if (curId >= 0) webErrored.put((int) curId, false);
        hideErrorOverlay();

        WebBackForwardList list = currentWebView.copyBackForwardList();
        int step = 0;
        if (list != null && list.getSize() > 0) {
            List<String> urls = new ArrayList<>(list.getSize());
            for (int i = 0; i < list.getSize(); i++) {
                WebHistoryItem item = list.getItemAtIndex(i);
                urls.add(item != null ? item.getUrl() : null);
            }
            step = MuseUrlHelper.findLastMuseHistoryStep(urls, list.getCurrentIndex());
        }
        if (step < 0 && currentWebView.canGoBackOrForward(step)) {
            currentWebView.goBackOrForward(step);
        } else {
            loadUrlWithAccountHeaders(currentWebView, store.getCurrentId(), START_URL);
        }
        btnBackToMuse.setVisibility(View.GONE);
    }

    // ---------- 全屏模式 ----------

    private void enterFullscreen() {
        if (fullscreen) return;
        fullscreen = true;
        store.setFullscreen(true);
        rail.setVisibility(View.GONE);
        edgeSwipe.setVisibility(View.VISIBLE);
        // 锁定抽屉，避免左缘手势先被抽屉拦截
        drawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED);
        drawerLayout.closeDrawer(drawerContent);
    }

    private void exitFullscreen() {
        if (!fullscreen) return;
        fullscreen = false;
        store.setFullscreen(false);
        rail.setVisibility(View.VISIBLE);
        edgeSwipe.setVisibility(View.GONE);
        drawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED);
    }

    // ---------- WebView（每账号独立实例） ----------

    private WebView getOrCreateWebView(final Account a) {
        WebView wv = webViews.get(a.id);
        if (wv != null) return wv;

        wv = new WebView(this);
        wv.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        wv.setBackgroundColor(ContextCompat.getColor(themedContext(), R.color.chat_bg));

        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        // 支持 window.open / target="_blank"（空间与外链打开依赖）
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        // 允许语音通话与空间媒体直接播放，不被自动播放策略拦截
        s.setMediaPlaybackRequiresUserGesture(false);
        // muse.ai 原生支持日夜主题，禁用算法强行反色避免画面发灰/失真
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(s, false);
        }
        // 剥离 Android WebView 原生 X-Requested-With 包名头，防止暴露定制客户端身份与关联多号
        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
            try {
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(s, java.util.Collections.emptySet());
            } catch (Throwable ignored) {
            }
        }
        // 去掉 WebView 标识（; wv / Version/4.0），否则 muse.ai 会把页面重定向到 Play 商店
        String ua = s.getUserAgentString();
        if (ua != null) {
            String chromeUa = ua.replace("; wv", "");
            chromeUa = chromeUa.replaceAll("\\s*Version/[\\d.]+", "");
            s.setUserAgentString(chromeUa);
        }

        // 多号自洽设备指纹 + HTTP Sec-CH-UA* Client Hints + 时区/语言/WebRTC 防泄露（字节 0 注入）
        boolean fpOn = store != null && store.isFingerprintIsolationEnabled();
        if (fpOn && (a.fpSeed == null || a.fpSeed.trim().isEmpty())) {
            a.fpSeed = FingerprintProfile.generateSeed();
            store.save();
        }
        String hostGpu = FingerprintProfile.detectHostGpuFamily(
                android.os.Build.HARDWARE + " " + android.os.Build.BOARD);
        FingerprintProfile fpProfile = FingerprintProfile.resolve(
                a.id, a.fpSeed, ua, a.fpTimezone, a.fpLanguage, fpOn, hostGpu, a.fpDeviceModel);
        if (fpOn) {
            s.setUserAgentString(fpProfile.userAgent);
        }
        // 无论指纹开关是否开启，均同步 HTTP Sec-CH-UA* 以剥离 "Android WebView" 标识
        applyUserAgentMetadata(s, fpProfile, fpOn);
        boolean hasAccountProxy = a.proxy != null && !a.proxy.trim().isEmpty();
        boolean blockWebRtcLeak = hasAccountProxy || fpOn;
        int turnPort = 0;
        String turnUser = "";
        String turnPass = "";
        if (ProxyHelper.supportsSocks5Udp(a.proxy)) {
            LocalTurnProxyServer turnSrv = ensureLocalTurnServer();
            turnPort = turnSrv.ensureStarted();
            if (turnPort > 0) {
                turnUser = turnSrv.usernameForAccount(a.id);
                turnPass = turnSrv.getPassword();
            }
        }
        boolean hasPlainHttpProxy = hasAccountProxy && turnPort <= 0;
        final String fpInitScript = FingerprintProfile.buildDocumentStartScript(
                fpProfile, blockWebRtcLeak, turnPort, turnUser, turnPass, hasPlainHttpProxy);
        final boolean hasDocStartApi = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT);
        if (!fpInitScript.isEmpty() && hasDocStartApi) {
            try {
                WebViewCompat.addDocumentStartJavaScript(wv, fpInitScript, java.util.Collections.singleton("*"));
            } catch (Throwable ignored) {
            }
        }
        if (!a.hasImage && hasDocStartApi) {
            try {
                java.util.Set<String> museOrigins = new java.util.HashSet<>(
                        java.util.Arrays.asList("https://muse.ai", "https://*.muse.ai"));
                WebViewCompat.addDocumentStartJavaScript(
                        wv, MuseAvatarHelper.buildEarlyBlobHookScript(), museOrigins);
            } catch (Throwable ignored) {
            }
        }
        // 自动捕获当前账号的 Jarvis Base URL 与 VM_JWT（严格限定 https://muse.ai 与 https://*.muse.ai 主框架，
        // 统一走 WebMessageListener，绝不向第三方域名暴露任何 JavascriptInterface 或注入脚本）
        final long captureAccountId = a.id;
        final Context captureAppCtx = getApplicationContext();
        if (hasDocStartApi) {
            try {
                WebViewCompat.addDocumentStartJavaScript(
                        wv, JarvisSessionStore.buildAutoCaptureScript(), MUSE_MAIN_ORIGINS);
            } catch (Throwable ignored) {
            }
        }

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                if (webErrored.get((int) a.id, false)) {
                    // 新一次加载开始：清错误标记，失败会由 onReceivedError 重新置位
                    webErrored.put((int) a.id, false);
                }
                if (!fpInitScript.isEmpty() && !hasDocStartApi) {
                    view.evaluateJavascript(fpInitScript, null);
                }
                if (!hasDocStartApi && MuseUrlHelper.isMusePage(url)) {
                    view.evaluateJavascript(JarvisSessionStore.buildAutoCaptureScript(), null);
                }
                if (url != null && MuseUrlHelper.isMusePage(url)) {
                    if (!a.hasImage) {
                        view.evaluateJavascript(MuseAvatarHelper.buildEarlyBlobHookScript(), null);
                    }
                    if (mergedPools != null && mergedPools.findPoolForAccount(a.id) != null) {
                        view.evaluateJavascript(MergedPoolBridgeHelper.buildEarlyNetworkSpyScript(), null);
                    }
                }
                if (a.id == store.getCurrentId()) {
                    updateBackToMuseButton();
                    refreshSideChatFloatingAvatar();
                }
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                super.doUpdateVisitedHistory(view, url, isReload);
                onWebViewPoolUrlChanged(a.id, url);
                if (a.id == store.getCurrentId()) {
                    updateBackToMuseButton();
                    refreshSideChatFloatingAvatar();
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                webLoaded.put((int) a.id, true);
                Long st = loadStartAt.get((int) a.id);
                if (st != null) {
                    Log.i("MusePerf", "load end id=" + a.id + " cost="
                            + (SystemClock.uptimeMillis() - st) + "ms errored="
                            + webErrored.get((int) a.id, false));
                    loadStartAt.remove((int) a.id);
                }
                if (MuseUrlHelper.isMusePage(url)) {
                    if (hasDocStartApi) {
                        view.evaluateJavascript("try{if(window.__museJarvisRescan)window.__museJarvisRescan();}catch(e){}", null);
                    } else {
                        view.evaluateJavascript(JarvisSessionStore.buildAutoCaptureScript(), null);
                    }
                    view.evaluateJavascript(ThemeCookieHelper.buildDomThemeSyncScript(darkTheme), null);
                    if (autoApproveLevel > AutoApproveHelper.LEVEL_OFF) {
                        view.evaluateJavascript(AutoApproveHelper.buildSyncScript(autoApproveLevel), null);
                    }
                    if (taskBoardEnabled) {
                        view.evaluateJavascript(TaskProbeHelper.buildStartScript(), null);
                    }
                    onWebViewPoolPageFinished(view, a.id, url);
                    if (!a.hasImage) {
                        scheduleMuseAvatarSync(view, a.id);
                    }
                }
                if (isBridgeAllowedUrl(url)) {
                    view.evaluateJavascript(MediaDownloadHelper.buildRevokeObjectUrlGuardScript(), null);
                }
                if (a.id != store.getCurrentId()) return;
                if (webErrored.get((int) a.id, false)) {
                    showErrorOverlay(null); // 错误页已渲染，保持遮罩等用户重试
                } else {
                    hideErrorOverlay();
                }
                updateBackToMuseButton();
                long elapsed = SystemClock.uptimeMillis() - splashShownAt;
                webContainer.postDelayed(hideSplashRunnable,
                        Math.max(0, MIN_SPLASH_MS - elapsed));
                if (MuseUrlHelper.isMusePage(url)) {
                    refreshLogged(false);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        WebResourceError error) {
                if (!request.isForMainFrame()) return;
                webErrored.put((int) a.id, true);
                Log.i("MusePerf", "load error id=" + a.id
                        + " desc=" + error.getDescription());
                if (a.id == store.getCurrentId()) {
                    showErrorOverlay(error.getDescription() != null
                            ? error.getDescription().toString() : null);
                    updateBackToMuseButton();
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // M2: 渲染进程崩溃时销毁并重建该账号的 WebView，返回 true 拦截，避免拖垮整个应用。
                // 账号的 Profile 数据不受影响，重建后仍是同一隔离环境（登录态保留）。
                Long crashedId = null;
                for (Map.Entry<Long, WebView> en : webViews.snapshot().entrySet()) {
                    if (en.getValue() == view) {
                        crashedId = en.getKey();
                        break;
                    }
                }
                webViews.remove(crashedId != null ? crashedId : -1L);
                if (crashedId != null) {
                    webLoaded.remove(crashedId.intValue());
                    if (accountWebInjectToken.containsKey(crashedId)) {
                        clearPendingWebUploadForAccount(crashedId);
                        webInjectFilesInFlight = false;
                    }
                }
                destroyWebView(view);

                boolean wasCurrent = crashedId != null
                        && crashedId.longValue() == store.getCurrentId();
                if (wasCurrent) {
                    currentWebView = null;
                    Account ca = store.findById(crashedId);
                    WebView nv = ca != null ? getOrCreateWebView(ca) : null;
                    if (nv != null) {
                        nv.setVisibility(View.VISIBLE);
                        currentWebView = nv;
                    }
                    updateBackToMuseButton();
                }
                if (crashedId != null) {
                    Log.i("MuseWebview", "renderer gone, id=" + crashedId + " rebuilt=" + wasCurrent);
                    toast(getString(R.string.toast_webview_recovered));
                }
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                WebResourceResponse virtualUploadResp = tryServeVirtualWebUpload(captureAccountId, request);
                if (virtualUploadResp != null) return virtualUploadResp;
                WebResourceResponse handoffResp = tryServeVirtualHandoffMedia(request);
                if (handoffResp != null) return handoffResp;
                if (request != null && request.getUrl() != null) {
                    boolean captured = JarvisSessionStore.captureFromNativeRequest(
                            captureAppCtx, captureAccountId, request.getUrl().toString(), request.getRequestHeaders());
                    if (captured) {
                        notifyLocalFilesNodeCredentialsCaptured(captureAccountId);
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request != null ? request.getUrl() : null;
                if (u == null) return false;
                // 放行 http/https 以及 about/blob/data/javascript（空间 iframe 与前端路由依赖）
                if (MuseUrlHelper.isWebViewInternalScheme(u.getScheme())) return false;
                if (!request.isForMainFrame()) return true;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception ignored) {
                }
                return true;
            }
        });

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                return handleShowFileChooser(callback, params);
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog,
                                          boolean isUserGesture, Message resultMsg) {
                return handleCreateWindow(view, a.id, resultMsg);
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> handleWebPermissionRequest(request));
            }

            @Override
            public void onPermissionRequestCanceled(PermissionRequest request) {
                runOnUiThread(() -> {
                    if (pendingPermissionRequest == request) {
                        pendingPermissionRequest = null;
                        pendingPermissionResources = null;
                    }
                });
            }

            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (a.id == store.getCurrentId()) {
                    updatePageLoadProgress(newProgress);
                }
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                enterCustomFullscreenVideo(view, callback);
            }

            @Override
            public void onHideCustomView() {
                exitCustomFullscreenVideo();
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage consoleMessage) {
                if (BuildConfig.DEBUG && consoleMessage != null) {
                    Log.d("MuseConsole", consoleMessage.messageLevel() + ": "
                            + consoleMessage.message() + " (" + consoleMessage.sourceId()
                            + ":" + consoleMessage.lineNumber() + ")");
                }
                return super.onConsoleMessage(consoleMessage);
            }
        });

        MuseDownloadBridge dlBridge = new MuseDownloadBridge();
        MuseTaskBridge taskBridge = new MuseTaskBridge(a.id);
        MusePoolBridge poolBridge = new MusePoolBridge(a.id);
        MuseAvatarBridge avatarBridge = new MuseAvatarBridge(a.id);
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            // 仅对 muse.ai / *.metaaiusercontent.com 暴露单一白名单 WebMessageListener，
            // 彻底消除全局 JavascriptInterface 对第三方/风控域名的暴露面；Jarvis 通道额外强验主框架与 muse.ai 源。
            WebViewCompat.addWebMessageListener(wv, NATIVE_BRIDGE_NAME, MUSE_BRIDGE_ORIGINS,
                    (view, message, sourceOrigin, isMainFrame, replyProxy) ->
                            handleNativeBridgeMessage(a.id, view, dlBridge, taskBridge, poolBridge, avatarBridge,
                                    message != null ? message.getData() : null,
                                    sourceOrigin != null ? sourceOrigin.toString() : "",
                                    isMainFrame, replyProxy));
        } else {
            wv.addJavascriptInterface(dlBridge, "MuseDownload");
            wv.addJavascriptInterface(taskBridge, "MuseTask");
            wv.addJavascriptInterface(poolBridge, "MusePool");
            wv.addJavascriptInterface(avatarBridge, "MuseAvatar");
        }
        final WebView downloadWebView = wv;
        wv.setDownloadListener((url, userAgent, contentDisposition, mimeType, length) ->
                handleWebDownload(downloadWebView, a.id, url, userAgent, contentDisposition, mimeType));
        wv.setOnLongClickListener(v -> handleWebLongClick(downloadWebView, a.id));

        // Profile 必须在任何页面加载前设置，且每个 WebView 只能设置一次
        try {
            WebViewCompat.setProfile(wv, profileName(a.id));
        } catch (Exception e) {
            wv.destroy();
            toast(getString(R.string.toast_profile_create_failed, e.getMessage()));
            return null;
        }

        // 允许第三方 Cookie（muse.ai 空间 iframe 托管在 *.metaaiusercontent.com，默认禁用三方 Cookie 会导致空间打不开）
        try {
            Profile p = profileStore.getProfile(profileName(a.id));
            if (p != null) {
                CookieManager cm = p.getCookieManager();
                cm.setAcceptCookie(true);
                cm.setAcceptThirdPartyCookies(wv, true);
            }
        } catch (Exception ignored) {
        }
        syncThemeCookie(a.id);

        webContainer.addView(wv);
        webViews.put(a.id, wv);
        loadStartAt.put((int) a.id, SystemClock.uptimeMillis());
        Log.i("MusePerf", "load start id=" + a.id);
        final WebView targetWv = wv;
        // 严格 Fail-Closed：等待代理真正生效（含 sing-box 异步就绪）后才发首包 loadUrl；失败时绝不发请求、弹出错误遮罩
        ProxyHelper.applyForAccount(a.id, a.proxy, (ok, err) -> {
            if (isFinishing() || isDestroyed() || webViews.get(a.id) != targetWv) return;
            if (!ok) {
                webErrored.put((int) a.id, true);
                if (a.id == store.getCurrentId()) {
                    hideSplash();
                    showErrorOverlay("代理启动失败（已拦截直连以防泄露本机 IP）：" + (err != null ? err : ""));
                }
                return;
            }
            loadUrlWithAccountHeaders(targetWv, a.id, START_URL);
        });
        return wv;
    }

    private LocalTurnProxyServer ensureLocalTurnServer() {
        LocalTurnProxyServer srv = LocalTurnProxyServer.getInstance();
        srv.setUpstreamResolver(accountId -> {
            Account acct = store != null ? store.findById(accountId) : null;
            return acct != null ? ProxyHelper.resolveSocks5Upstream(acct.proxy) : null;
        });
        return srv;
    }

    private void loadUrlWithAccountHeaders(WebView wv, long accountId, String url) {
        if (wv == null || url == null || url.isEmpty()) return;
        Account acct = store != null ? store.findById(accountId) : null;
        String acceptLang = acct != null ? FingerprintProfile.formatAcceptLanguage(acct.fpLanguage) : "";
        if (!acceptLang.isEmpty()) {
            Map<String, String> headers = new HashMap<>(1);
            headers.put("Accept-Language", acceptLang);
            wv.loadUrl(url, headers);
        } else {
            wv.loadUrl(url);
        }
    }

    /** 严格 Fail-Closed：等待账号代理就绪后再带 Accept-Language 头加载目标 URL。 */
    private void applyProxyAndLoadUrl(WebView wv, long accountId, String url) {
        if (wv == null || url == null || url.isEmpty()) return;
        Account acct = store != null ? store.findById(accountId) : null;
        String proxy = acct != null ? acct.proxy : "";
        final WebView targetWv = wv;
        ProxyHelper.applyForAccount(accountId, proxy, (ok, err) -> {
            if (isFinishing() || isDestroyed() || webViews.get(accountId) != targetWv) return;
            if (!ok) {
                webErrored.put((int) accountId, true);
                if (accountId == store.getCurrentId()) {
                    hideSplash();
                    showErrorOverlay("代理启动失败（已拦截直连以防泄露本机 IP）：" + (err != null ? err : ""));
                }
                return;
            }
            loadUrlWithAccountHeaders(targetWv, accountId, url);
        });
    }

    private static boolean isBridgeAllowedUrl(String url) {
        if (url == null || url.isEmpty()) return false;
        try {
            Uri u = Uri.parse(url);
            if (!"https".equalsIgnoreCase(u.getScheme())) return false;
            String h = u.getHost();
            if (h == null) return false;
            String lower = h.toLowerCase(Locale.ROOT);
            return "muse.ai".equals(lower)
                    || lower.endsWith(".muse.ai")
                    || lower.endsWith(".metaaiusercontent.com");
        } catch (Exception e) {
            return false;
        }
    }

    private void handleNativeBridgeMessage(long accountId,
                                           WebView view,
                                           MuseDownloadBridge dlBridge,
                                           MuseTaskBridge taskBridge,
                                           MusePoolBridge poolBridge,
                                           MuseAvatarBridge avatarBridge,
                                           String rawData,
                                           String sourceOrigin,
                                           boolean isMainFrame,
                                           JavaScriptReplyProxy replyProxy) {
        if (rawData == null || rawData.isEmpty()) return;
        // WebMessageListener 强制在 UI 主线程回调：立即投递到单线程 FIFO bridgeExecutor，
        // 让高频下载/媒体/头像分片的 JSON 解析与大字符串拷贝全部脱离主线程，零 UI 掉帧且严格保序。
        try {
            bridgeExecutor.execute(() -> dispatchNativeBridgeMessageBg(
                    accountId, view, dlBridge, taskBridge, poolBridge, avatarBridge,
                    rawData, sourceOrigin, isMainFrame, replyProxy));
        } catch (Throwable ignored) {
        }
    }

    private void dispatchNativeBridgeMessageBg(long accountId,
                                               WebView view,
                                               MuseDownloadBridge dlBridge,
                                               MuseTaskBridge taskBridge,
                                               MusePoolBridge poolBridge,
                                               MuseAvatarBridge avatarBridge,
                                               String rawData,
                                               String sourceOrigin,
                                               boolean isMainFrame,
                                               JavaScriptReplyProxy replyProxy) {
        try {
            JSONObject msg = new JSONObject(rawData);
            String ch = msg.optString("ch", "");
            String fn = msg.optString("fn", "");
            switch (ch) {
                case "avatar":
                    if ("avatar".equals(fn)) {
                        avatarBridge.onMuseAvatar(msg.optString("payload", ""));
                    } else if ("chunk".equals(fn)) {
                        avatarBridge.onMuseVideoChunk(
                                msg.optString("txId", ""),
                                msg.optInt("i", -1),
                                msg.optInt("t", 0),
                                msg.optString("d", ""));
                    } else if ("vis".equals(fn)) {
                        avatarBridge.onPageAvatarVisibility(msg.optBoolean("v", true));
                    }
                    break;
                case "task":
                    if ("event".equals(fn)) {
                        taskBridge.onTaskEvent(msg.optString("payload", ""));
                    }
                    break;
                case "pool":
                    if ("event".equals(fn)) {
                        poolBridge.onPoolEvent(msg.optString("payload", ""));
                    } else if ("mediaBegin".equals(fn)) {
                        final String tok = msg.optString("token", "");
                        final String kind = msg.optString("kind", "");
                        final String fname = msg.optString("fileName", "");
                        final String mime = msg.optString("mimeType", "");
                        downloadExecutor.execute(() -> poolBridge.onMediaBegin(tok, kind, fname, mime));
                    } else if ("mediaChunk".equals(fn)) {
                        final String tok = msg.optString("token", "");
                        final String data = msg.optString("d", "");
                        downloadExecutor.execute(() -> poolBridge.onMediaChunk(tok, data));
                    } else if ("mediaEnd".equals(fn)) {
                        final String tok = msg.optString("token", "");
                        final boolean ok = msg.optBoolean("ok", false);
                        downloadExecutor.execute(() -> poolBridge.onMediaEnd(tok, ok));
                    } else if ("reveal".equals(fn)) {
                        poolBridge.onHandoffRevealReady(msg.optString("token", ""));
                    } else if ("consumed".equals(fn)) {
                        poolBridge.onHandoffStreamConsumed(msg.optString("token", ""));
                    }
                    break;
                case "download":
                    String tok = msg.optString("token", "");
                    if ("begin".equals(fn)) {
                        WebDownloadSession s = activeWebDownloads.get(tok);
                        if (s != null && replyProxy != null) s.replyProxy = replyProxy;
                        dlBridge.onBegin(tok, msg.optString("ct", ""), msg.optString("cd", ""), msg.optLong("len", 0L));
                    } else if ("chunk".equals(fn)) {
                        dlBridge.onChunk(tok, msg.optString("d", ""));
                    } else if ("end".equals(fn)) {
                        dlBridge.onEnd(tok);
                    } else if ("fail".equals(fn)) {
                        dlBridge.onFetchFailed(tok, msg.optString("err", ""));
                    }
                    break;
                case "jarvis":
                    // 仅接受 muse.ai / *.muse.ai 主框架消息，严禁任何跨域 iframe 或内容预览域读写 VM_JWT 或触发上传
                    if (!isMainFrame || !MuseUrlHelper.isMusePage(sourceOrigin)) {
                        break;
                    }
                    handleJarvisBridgeAction(accountId, view, fn, msg, replyProxy);
                    break;
                default:
                    break;
            }
        } catch (Throwable ignored) {
        }
    }

    private void handleJarvisBridgeAction(long accountId, WebView view, String fn, JSONObject msg,
                                          JavaScriptReplyProxy replyProxy) {
        Context appCtx = getApplicationContext();
        switch (fn) {
            case "captured":
                JarvisSessionStore.captureFromJsHook(appCtx, accountId,
                        msg.optString("url", ""), msg.optString("auth", ""), msg.optString("dir", ""));
                notifyLocalFilesNodeCredentialsCaptured(accountId);
                break;
            case "trace":
                JarvisSessionStore.recordTrace(accountId,
                        msg.optString("tag", "JS"), msg.optString("detail", ""));
                break;
            case "getSavedStateJson": {
                String savedJson = JarvisSessionStore.buildSavedStateJson(appCtx, accountId);
                if (replyProxy != null && view != null && !"{}".equals(savedJson)) {
                    mainHandler.post(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        if (webViews == null || webViews.get(accountId) != view
                                || !MuseUrlHelper.isMusePage(view.getUrl())) {
                            return;
                        }
                        try {
                            // 经由绑定当前文档/Origin 的 replyProxy 回传，页面跳转时 Chromium 自动丢弃，彻底杜绝 TOCTOU 泄露 VM_JWT
                            replyProxy.postMessage("jarvis_state:" + savedJson);
                        } catch (Throwable ignored) {
                        }
                    });
                }
                break;
            }
            case "openSystemFilesUpload":
                mainHandler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (webInjectFilesInFlight || nativeUploadInFlight) {
                        toast("附件正在上传，请稍候");
                        return;
                    }
                    pendingWebFilesAccountId = accountId;
                    try {
                        startActivityForResult(
                                FileChooserHelper.buildMultiPickerIntent(getString(R.string.chooser_pick_file)),
                                REQ_WEB_FILES_UPLOAD);
                    } catch (Exception e) {
                        pendingWebFilesAccountId = -1L;
                        toast("无法打开文件选择器");
                    }
                });
                break;
            case "openClientChatUpload":
                mainHandler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (webInjectFilesInFlight || nativeUploadInFlight) {
                        toast("附件正在上传，请稍候");
                        return;
                    }
                    pendingClientChatAccountId = accountId;
                    try {
                        startActivityForResult(
                                FileChooserHelper.buildMultiPickerIntent(getString(R.string.chooser_pick_file)),
                                REQ_CLIENT_CHAT_UPLOAD);
                    } catch (Exception e) {
                        pendingClientChatAccountId = -1L;
                        toast("无法打开文件选择器");
                    }
                });
                break;
            case "openNativeChatUpload":
                mainHandler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (nativeUploadInFlight || webInjectFilesInFlight) {
                        toast("附件正在上传，请稍候");
                        return;
                    }
                    pendingNativeChatAccountId = accountId;
                    try {
                        startActivityForResult(
                                FileChooserHelper.buildMultiPickerIntent(getString(R.string.chooser_pick_file)),
                                REQ_NATIVE_CHAT_UPLOAD);
                    } catch (Exception e) {
                        pendingNativeChatAccountId = -1L;
                        toast("无法打开文件选择器");
                    }
                });
                break;
            case "openNativeFilesUpload": {
                final String dir = msg.optString("dir", "").trim();
                mainHandler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (nativeUploadInFlight || webInjectFilesInFlight) {
                        toast("附件正在上传，请稍候");
                        return;
                    }
                    pendingNativeFilesAccountId = accountId;
                    pendingNativeFilesDir = dir;
                    try {
                        startActivityForResult(
                                FileChooserHelper.buildMultiPickerIntent(getString(R.string.chooser_pick_file)),
                                REQ_NATIVE_FILES_UPLOAD);
                    } catch (Exception e) {
                        pendingNativeFilesAccountId = -1L;
                        pendingNativeFilesDir = "";
                        toast("无法打开文件选择器");
                    }
                });
                break;
            }
            case "openSystemFilesManager": {
                final String dir = msg.optString("dir", "").trim();
                mainHandler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Intent fmIntent = new Intent(MainActivity.this, FileManagerActivity.class);
                    fmIntent.putExtra(FileManagerActivity.EXTRA_ACCOUNT_ID, accountId);
                    if (!dir.isEmpty()) {
                        fmIntent.putExtra(FileManagerActivity.EXTRA_INITIAL_PATH, dir);
                    }
                    startActivity(fmIntent);
                });
                break;
            }
            case "webUploadDone": {
                final String token = msg.optString("token", "");
                final String res = msg.optString("result", "");
                mainHandler.post(() -> finishVirtualWebUpload(accountId, token, res));
                break;
            }
            default:
                break;
        }
    }

    /**
     * 同步原生 HTTP Sec-CH-UA* Client Hints 与 JS NavigatorUAData：
     * - 使用真实 Chromium GREASE 顺序（fp.orderedBrands），无论是否开启伪装均剥离 "Android WebView"；
     * - 严格按移动 Chrome 规范将 architecture 置空、bitness 置 0（不输出桌面 arm/64）。
     */
    private void applyUserAgentMetadata(WebSettings s, FingerprintProfile fp, boolean spoofDevice) {
        if (s == null || fp == null || !WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
            return;
        }
        try {
            java.util.List<androidx.webkit.UserAgentMetadata.BrandVersion> brands = new ArrayList<>(3);
            for (FingerprintProfile.BrandEntry be : fp.orderedBrands) {
                brands.add(new androidx.webkit.UserAgentMetadata.BrandVersion.Builder()
                        .setBrand(be.brand)
                        .setMajorVersion(be.majorVersion)
                        .setFullVersion(be.fullVersion)
                        .build());
            }
            String metaModel = spoofDevice ? fp.model : (android.os.Build.MODEL != null ? android.os.Build.MODEL : "");
            String metaPlatVer = spoofDevice
                    ? (fp.androidVersion + ".0.0")
                    : ((android.os.Build.VERSION.RELEASE != null ? android.os.Build.VERSION.RELEASE : "14") + ".0.0");
            androidx.webkit.UserAgentMetadata meta = new androidx.webkit.UserAgentMetadata.Builder()
                    .setBrandVersionList(brands)
                    .setFullVersion(fp.chromeFull)
                    .setPlatform("Android")
                    .setPlatformVersion(metaPlatVer)
                    .setArchitecture("")
                    .setModel(metaModel)
                    .setMobile(true)
                    .setBitness(0)
                    .setWow64(false)
                    .build();
            WebSettingsCompat.setUserAgentMetadata(s, meta);
        } catch (Throwable ignored) {
        }
    }

    private void rebuildAccountWebView(long accountId) {
        if (webViews == null || accountId < 0) return;
        WebView old = webViews.remove(accountId);
        if (old != null) {
            if (old == currentWebView) currentWebView = null;
            webLoaded.remove((int) accountId);
            webErrored.remove((int) accountId);
            destroyWebView(old);
        }
        if (accountId == store.getCurrentId()) {
            switchTo(accountId, false);
        }
    }

    private void rebuildAllWebViewsForFingerprintChange() {
        if (webViews == null) return;
        long curId = store.getCurrentId();
        for (Map.Entry<Long, WebView> en : webViews.snapshot().entrySet()) {
            WebView old = webViews.remove(en.getKey());
            if (old != null) {
                if (old == currentWebView) currentWebView = null;
                webLoaded.remove(en.getKey().intValue());
                webErrored.remove(en.getKey().intValue());
                destroyWebView(old);
            }
        }
        if (curId >= 0) {
            switchTo(curId, false);
        }
    }

    /**
     * 捕获 window.open / target="_blank"（空间与外链打开）：
     * 使用绑定同一账号 Profile 的临时桥接 WebView 获取目标 URL 后在当前 WebView 打开，
     * 既不丢隔离态，也不会让 window.open 静默失效。
     */
    private boolean handleCreateWindow(final WebView parentView, long accountId, Message resultMsg) {
        if (resultMsg == null || !(resultMsg.obj instanceof WebView.WebViewTransport)) {
            return false;
        }
        final WebView child = new WebView(this);
        WebSettings cs = child.getSettings();
        cs.setJavaScriptEnabled(true);
        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
            try {
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(cs, java.util.Collections.emptySet());
            } catch (Throwable ignored) {
            }
        }
        String childUa = cs.getUserAgentString();
        if (childUa != null) {
            cs.setUserAgentString(childUa.replace("; wv", "").replaceAll("\\s*Version/[\\d.]+", ""));
        }
        Account popupAcct = store != null ? store.findById(accountId) : null;
        if (popupAcct != null) {
            boolean popupFpOn = store.isFingerprintIsolationEnabled();
            String popupGpu = FingerprintProfile.detectHostGpuFamily(
                    android.os.Build.HARDWARE + " " + android.os.Build.BOARD);
            FingerprintProfile pfp = FingerprintProfile.resolve(
                    popupAcct.id, popupAcct.fpSeed, childUa, popupAcct.fpTimezone, popupAcct.fpLanguage, popupFpOn, popupGpu, popupAcct.fpDeviceModel);
            if (popupFpOn) {
                cs.setUserAgentString(pfp.userAgent);
            }
            applyUserAgentMetadata(cs, pfp, popupFpOn);
            int pTurnPort = 0;
            String pTurnUser = "";
            String pTurnPass = "";
            if (ProxyHelper.supportsSocks5Udp(popupAcct.proxy)) {
                LocalTurnProxyServer turnSrv = ensureLocalTurnServer();
                pTurnPort = turnSrv.ensureStarted();
                if (pTurnPort > 0) {
                    pTurnUser = turnSrv.usernameForAccount(popupAcct.id);
                    pTurnPass = turnSrv.getPassword();
                }
            }
            boolean pHasProxy = popupAcct.proxy != null && !popupAcct.proxy.trim().isEmpty();
            boolean pPlainHttp = pHasProxy && pTurnPort <= 0;
            String pScript = FingerprintProfile.buildDocumentStartScript(
                    pfp, pHasProxy || popupFpOn,
                    pTurnPort, pTurnUser, pTurnPass, pPlainHttp);
            if (!pScript.isEmpty() && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                try {
                    WebViewCompat.addDocumentStartJavaScript(child, pScript, java.util.Collections.singleton("*"));
                } catch (Throwable ignored) {
                }
            }
        }
        try {
            WebViewCompat.setProfile(child, profileName(accountId));
        } catch (Exception e) {
            child.destroy();
            return false;
        }
        transientPopups.add(child);
        final boolean[] routed = {false};
        final Runnable cleanup = () -> destroyTransientPopup(child);
        mainHandler.postDelayed(cleanup, POPUP_BRIDGE_TIMEOUT_MS);

        final java.util.function.Consumer<Uri> routeTarget = uri -> {
            if (routed[0] || uri == null) return;
            String scheme = uri.getScheme();
            String urlStr = uri.toString();
            if ("about".equalsIgnoreCase(scheme) || urlStr.isEmpty()) return;
            routed[0] = true;
            mainHandler.removeCallbacks(cleanup);
            child.stopLoading();
            if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                loadUrlWithAccountHeaders(parentView, accountId, urlStr);
            } else if (!MuseUrlHelper.isWebViewInternalScheme(scheme)) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (Exception ignored) {
                }
            }
            mainHandler.post(cleanup);
        };

        child.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                WebResourceResponse virtualUploadResp = tryServeVirtualWebUpload(accountId, request);
                if (virtualUploadResp != null) return virtualUploadResp;
                WebResourceResponse handoffResp = tryServeVirtualHandoffMedia(request);
                if (handoffResp != null) return handoffResp;
                if (request != null && request.getUrl() != null) {
                    JarvisSessionStore.captureFromNativeRequest(
                            getApplicationContext(), accountId, request.getUrl().toString(), request.getRequestHeaders());
                    notifyLocalFilesNodeCredentialsCaptured(accountId);
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request != null ? request.getUrl() : null;
                if (u != null) {
                    routeTarget.accept(u);
                    return true;
                }
                return false;
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                if (url != null && !url.isEmpty() && !"about:blank".equals(url)) {
                    routeTarget.accept(Uri.parse(url));
                }
            }
        });

        ((WebView.WebViewTransport) resultMsg.obj).setWebView(child);
        resultMsg.sendToTarget();
        return true;
    }

    private void destroyTransientPopup(WebView popup) {
        if (popup == null) return;
        if (transientPopups.remove(popup)) {
            try {
                popup.stopLoading();
                popup.destroy();
            } catch (Exception ignored) {
            }
        }
    }

    // ---------- 附件上传（修复 + 号上传失败） ----------

    /** 按需切换当前 muse.ai 页内「添加附件 / ⚡原生」悬浮条；非上传页或未就绪时回退打开文件管理器。 */
    private void toggleJarvisUploadBar() {
        if (isFinishing() || isDestroyed()) return;
        final WebView wv = currentWebView;
        if (wv == null || !MuseUrlHelper.isMusePage(wv.getUrl())) {
            launchJarvisFileManager(false);
            return;
        }
        try {
            wv.evaluateJavascript(
                    "(function(){try{if(window.__museJarvisToggleUploadBar)return window.__museJarvisToggleUploadBar();return 'no_hook';}catch(e){return 'err';}})();",
                    raw -> {
                        if (isFinishing() || isDestroyed()) return;
                        String r = raw == null ? "" : raw.trim();
                        if ("\"shown\"".equals(r) || "\"hidden\"".equals(r)) {
                            return;
                        }
                        launchJarvisFileManager(false);
                    });
        } catch (Throwable ignored) {
            launchJarvisFileManager(false);
        }
    }

    /** 拉起 Jarvis 文件管理/快捷上传前，先在当前 WebView 触发一次主动扫描，尽量补齐页面中已存在的凭据。 */
    private void launchJarvisFileManager(boolean autoPickUpload) {
        if (autoPickUpload) {
            toggleJarvisUploadBar();
            return;
        }
        final long currentId = store != null ? store.getCurrentId() : -1L;
        Runnable openActivity = () -> {
            if (isFinishing() || isDestroyed()) return;
            Intent fmIntent = new Intent(MainActivity.this, FileManagerActivity.class);
            if (currentId > 0) {
                fmIntent.putExtra(FileManagerActivity.EXTRA_ACCOUNT_ID, currentId);
            }
            startActivity(fmIntent);
        };
        WebView wv = currentWebView;
        if (wv != null) {
            try {
                wv.evaluateJavascript(
                        "(function(){try{if(window.__museJarvisRescan)window.__museJarvisRescan();}catch(e){}})();",
                        null);
                mainHandler.postDelayed(openActivity, 150L);
                return;
            } catch (Throwable ignored) {
            }
        }
        openActivity.run();
    }

    private boolean handleShowFileChooser(ValueCallback<Uri[]> callback,
                                          WebChromeClient.FileChooserParams params) {
        if (fileCallback != null) {
            fileCallback.onReceiveValue(null);
            fileCallback = null;
        }
        clearPendingCameraCapture();

        // 优先级 1：用户刚在共享区点击了「投喂给当前账号」，零弹窗直接回填 FileProvider Uri
        Uri armed = consumePendingSharedFeedUri();
        if (armed != null) {
            callback.onReceiveValue(new Uri[]{armed});
            toast(getString(R.string.toast_shared_feed_done));
            return true;
        }

        fileCallback = callback;

        // 优先级 2：共享区启用、当前账号属于活跃项目绑定账号、且项目非空时，弹出原生来源菜单（零 DOM 依赖）
        int sharedCount = countBoundActiveSharedItemsSafe();
        if (sharedSpaceEnabled && sharedCount > 0) {
            if (isFinishing() || isDestroyed()) {
                cancelPendingFileCallback();
                return false;
            }
            String[] choices = new String[]{
                    getString(R.string.shared_chooser_from_space, sharedCount),
                    getString(R.string.shared_chooser_from_system)
            };
            try {
                new AlertDialog.Builder(this)
                        .setTitle(R.string.shared_chooser_title)
                        .setItems(choices, (d, which) -> {
                            if (which == 0) {
                                showSharedSpacePickerForUpload(params);
                            } else {
                                launchSystemFilePicker(params);
                            }
                        })
                        .setNegativeButton(R.string.btn_cancel, (d, w) -> cancelPendingFileCallback())
                        .setOnCancelListener(d -> cancelPendingFileCallback())
                        .show();
                return true;
            } catch (Throwable t) {
                cancelPendingFileCallback();
                return false;
            }
        }

        return launchSystemFilePicker(params);
    }

    private void cancelPendingFileCallback() {
        if (fileCallback != null) {
            ValueCallback<Uri[]> cb = fileCallback;
            fileCallback = null;
            cb.onReceiveValue(null);
        }
    }

    /** 原生第二通道：按 APK 的 /fs/upload 直传；失败自动回退网页 Noise RPC 通道。 */
    private void uploadViaNativeChannel(long accountId, Uri[] rawUris, String mode, String dirPath) {
        if (rawUris == null || rawUris.length == 0) return;
        final long aid = accountId > 0 ? accountId : (store != null ? store.getCurrentId() : -1L);
        if (aid <= 0) {
            toast("未找到当前账号");
            return;
        }
        final String uploadMode = mode == null ? "chat" : mode;
        final String baseDir = dirPath == null ? "" : dirPath.trim();
        if (nativeUploadInFlight || webInjectFilesInFlight) {
            toast("附件正在上传，请稍候");
            return;
        }
        nativeUploadInFlight = true;
        final Context appCtx = getApplicationContext();
        runOnUiThread(() -> toast("原生通道准备上传：" + rawUris.length + " 个文件"));
        uploadStageExecutor.execute(() -> {
            boolean handedToWebFallback = false;
            try {
                JarvisSessionStore.Credentials creds = JarvisSessionStore.loadBlocking(appCtx, aid);
                String vmHost = creds.vmHost;
                if (vmHost == null || vmHost.isEmpty()) {
                    JarvisSessionStore.recordTrace(aid, "NATIVE_UP_ERR", "vmHost missing, fallback web");
                    handedToWebFallback = true;
                    runOnUiThread(() -> {
                        nativeUploadInFlight = false;
                        toast("未捕获 VM 主机，改走网页通道");
                        injectFilesToWebPage(aid, rawUris, uploadMode);
                    });
                    return;
                }
                String edgeBase = creds.hasValidBaseUrl() ? creds.baseUrl : "https://hatch.metaaivm.com/";
                String cookie = JarvisSessionStore.getAccountCookie(aid, edgeBase);
                String noiseAuth = JarvisSessionStore.getNoiseAuthToken(appCtx, aid);
                if (noiseAuth == null || noiseAuth.isEmpty()) noiseAuth = creds.jwt;
                Account acct = store != null ? store.findById(aid) : null;
                String rawProxy = (acct != null && acct.proxy != null) ? acct.proxy.trim() : "";
                String accountUa = resolveAccountNativeUserAgent(acct);
                String accountLang = acct != null ? acct.fpLanguage : "";
                HatchNativeChannel channel = new HatchNativeChannel(
                        edgeBase, vmHost, noiseAuth, cookie, accountUa,
                        JarvisSessionStore.getVmId(appCtx, aid), JarvisSessionStore.getNotaryToken(appCtx, aid),
                        rawProxy, accountLang);
                JarvisSessionStore.recordTrace(aid, "NATIVE_UP_START",
                        "mode=" + uploadMode + " vmHost=" + vmHost + " edge=" + channel.edgeHost()
                                + " proxy=" + (rawProxy.isEmpty() ? "direct" : "configured"));
                List<WebInjectFile> staged = new ArrayList<>();
                File uploadDir = new File(appCtx.getCacheDir(), AttachmentStagingHelper.UPLOAD_DIR);
                List<String> uploadedPaths = new ArrayList<>();
                List<String> uploadedMimes = new ArrayList<>();
                List<String> uploadedNames = new ArrayList<>();
                int okCount = 0;
                String lastError = "";
                boolean fatalLocalError = false;
                try {
                    for (Uri uri : rawUris) {
                        if (uri == null) continue;
                        String displayName = queryClientUploadName(appCtx, uri);
                        String mime = appCtx.getContentResolver().getType(uri);
                        if (mime == null || mime.trim().isEmpty()) mime = guessClientUploadMime(displayName);
                        try (InputStream in = AttachmentStagingHelper.openUriInputStream(appCtx.getContentResolver(), uri)) {
                            if (in == null) throw new IOException("无法读取所选文件");
                            File f = AttachmentStagingHelper.stageStream(
                                    in, uploadDir, displayName, AttachmentStagingHelper.DEFAULT_MAX_FILE_BYTES,
                                    new java.util.concurrent.atomic.AtomicBoolean(false));
                            staged.add(new WebInjectFile(f, displayName, mime, f.length()));
                        }
                    }
                    for (WebInjectFile sf : staged) {
                        String targetPath;
                        boolean overwrite = true;
                        if ("files".equals(uploadMode)) {
                            String dir = baseDir.isEmpty() ? "workspace/user/files" : baseDir;
                            while (dir.endsWith("/")) dir = dir.substring(0, dir.length() - 1);
                            targetPath = dir + "/" + JarvisFsClient.sanitizeFilename(sf.name);
                        } else {
                            targetPath = JarvisFsClient.makeUploadPath(sf.name, JarvisFsClient.UPLOAD_PATH_PREFIX);
                        }
                        JarvisFsClient.WriteResult wr = channel.uploadFile(
                                sf.file, targetPath, overwrite, false, null, null);
                        JarvisSessionStore.recordTrace(aid, wr.ok ? "NATIVE_UP_OK" : "NATIVE_UP_ERR",
                                (wr.ok ? "ok " : "fail ") + targetPath + " "
                                        + (wr.message == null ? "" : wr.message));
                        if (wr.ok && wr.path != null) {
                            okCount++;
                            uploadedPaths.add(wr.path);
                            uploadedMimes.add(sf.mime);
                            uploadedNames.add(sf.name);
                        } else {
                            lastError = wr.message == null ? ("HTTP " + wr.httpStatus) : wr.message;
                        }
                    }
                } catch (AttachmentStagingHelper.AttachmentTooLargeException e) {
                    fatalLocalError = true;
                    lastError = "文件超过 250MB 上限";
                } catch (AttachmentStagingHelper.EmptyAttachmentException e) {
                    fatalLocalError = true;
                    lastError = "所选文件为空，无法上传";
                } catch (Exception e) {
                    lastError = e.getMessage() == null ? e.toString() : e.getMessage();
                } finally {
                    for (WebInjectFile sf : staged) {
                        try {
                            if (sf.file != null && sf.file.exists()) {
                                //noinspection ResultOfMethodCallIgnored
                                sf.file.delete();
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }
                final int finalOk = okCount;
                final String finalErr = lastError == null ? "" : lastError;
                if (finalOk > 0) {
                    String json = buildNativeFileRefItemsJson(uploadedPaths, uploadedMimes, uploadedNames);
                    runOnUiThread(() -> {
                        nativeUploadInFlight = false;
                        toast("原生通道上传成功 " + finalOk + " 个文件");
                        if (isFinishing() || isDestroyed()) return;
                        WebView target = webViews != null ? webViews.snapshot().get(aid) : null;
                        if (target != null && MuseUrlHelper.isMusePage(target.getUrl())) {
                            if ("files".equals(uploadMode)) {
                                target.evaluateJavascript("window.location.reload()", null);
                            } else {
                                String js = "try{if(window.__museJarvisAddPendingAttachments)window.__museJarvisAddPendingAttachments("
                                        + JSONObject.quote(json) + ");}catch(e){}";
                                target.evaluateJavascript(js, null);
                            }
                        }
                    });
                } else if (fatalLocalError) {
                    // 文件超限或空文件绝不重复暂存回退网页通道
                    runOnUiThread(() -> {
                        nativeUploadInFlight = false;
                        toast(finalErr);
                    });
                } else {
                    JarvisSessionStore.recordTrace(aid, "NATIVE_UP_FALLBACK", finalErr);
                    handedToWebFallback = true;
                    runOnUiThread(() -> {
                        nativeUploadInFlight = false;
                        toast("原生通道失败，改走网页通道：" + finalErr);
                        injectFilesToWebPage(aid, rawUris, uploadMode);
                    });
                }
            } finally {
                if (!handedToWebFallback) {
                    nativeUploadInFlight = false;
                }
            }
        });
    }

    private String resolveAccountNativeUserAgent(Account acct) {
        try {
            String baseUa = android.webkit.WebSettings.getDefaultUserAgent(this);
            if (baseUa != null) {
                baseUa = baseUa.replace("; wv", "").replaceAll("\\s*Version/[\\d.]+", "");
            }
            boolean fpOn = store != null && store.isFingerprintIsolationEnabled();
            if (acct != null && fpOn) {
                String hostGpu = FingerprintProfile.detectHostGpuFamily(
                        android.os.Build.HARDWARE + " " + android.os.Build.BOARD);
                FingerprintProfile fp = FingerprintProfile.resolve(
                        acct.id, acct.fpSeed, baseUa, acct.fpTimezone, acct.fpLanguage,
                        true, hostGpu, acct.fpDeviceModel);
                if (fp != null && fp.userAgent != null && !fp.userAgent.isEmpty()) {
                    return fp.userAgent;
                }
            }
            if (baseUa != null && !baseUa.trim().isEmpty()) return baseUa.trim();
        } catch (Throwable ignored) {
        }
        return JarvisFsClient.DEFAULT_USER_AGENT;
    }

    private static String buildNativeFileRefItemsJson(List<String> paths, List<String> mimes, List<String> names) {
        try {
            JSONArray arr = new JSONArray();
            for (int i = 0; i < paths.size(); i++) {
                JSONObject o = new JSONObject();
                o.put("type", "file_ref");
                o.put("mime_type", i < mimes.size() ? mimes.get(i) : "application/octet-stream");
                o.put("path", paths.get(i));
                o.put("filename", i < names.size() ? names.get(i) : "");
                arr.put(o);
            }
            return arr.toString();
        } catch (Exception e) {
            return "[]";
        }
    }

    /**
     * 把原生选择器选中的文件暂存后，通过同源虚拟路径 + shouldInterceptRequest 零 Base64 异步流式交给网页 file input：
     * - 彻底消除 JS 主线程同步分块 IPC + atob 阻塞与 OOM 风险；
     * - 内置 60s Watchdog，即使 WebView 被销毁或渲染进程崩溃也必复位 webInjectFilesInFlight 并删除暂存文件。
     */
    private void injectFilesToWebPage(long accountId, Uri[] rawUris, String mode) {
        if (rawUris == null || rawUris.length == 0) return;
        if (accountId <= 0) accountId = store != null ? store.getCurrentId() : -1L;
        final long aid = accountId;
        if (aid <= 0) {
            toast("未找到当前账号");
            return;
        }
        if (webInjectFilesInFlight || nativeUploadInFlight) {
            toast("附件正在上传，请稍候");
            return;
        }
        webInjectFilesInFlight = true;
        final Context appCtx = getApplicationContext();
        runOnUiThread(() -> toast("准备上传：" + rawUris.length + " 个文件"));
        uploadStageExecutor.execute(() -> {
            List<WebInjectFile> staged = new ArrayList<>();
            File uploadDir = new File(appCtx.getCacheDir(), AttachmentStagingHelper.UPLOAD_DIR);
            boolean dispatchedToWeb = false;
            try {
                for (Uri uri : rawUris) {
                    if (uri == null) continue;
                    String displayName = queryClientUploadName(appCtx, uri);
                    String mime = appCtx.getContentResolver().getType(uri);
                    if (mime == null || mime.trim().isEmpty()) mime = guessClientUploadMime(displayName);
                    try (InputStream in = AttachmentStagingHelper.openUriInputStream(appCtx.getContentResolver(), uri)) {
                        if (in == null) throw new IOException("无法读取所选文件");
                        File f = AttachmentStagingHelper.stageStream(
                                in, uploadDir, displayName, WEB_INJECT_MAX_FILE_BYTES,
                                new java.util.concurrent.atomic.AtomicBoolean(false));
                        staged.add(new WebInjectFile(f, displayName, mime, f.length()));
                    }
                }
                if (staged.isEmpty()) {
                    runOnUiThread(() -> toast("所选文件为空，无法上传"));
                    return;
                }
                WebView target = webViews != null ? webViews.snapshot().get(aid) : null;
                if (target == null) {
                    deleteWebInjectFiles(staged);
                    runOnUiThread(() -> toast("网页已关闭，无法上传"));
                    return;
                }
                clearPendingWebUploadForAccount(aid);
                final String token = UUID.randomUUID().toString().replace("-", "");
                WEB_INJECT_BY_TOKEN.put(token, staged);
                accountWebInjectToken.put(aid, token);

                JSONArray metaArr = new JSONArray();
                for (WebInjectFile f : staged) {
                    JSONObject o = new JSONObject();
                    o.put("name", f.name);
                    o.put("mime", f.mime);
                    o.put("size", f.size);
                    metaArr.put(o);
                }
                final String metaJson = metaArr.toString();

                Runnable watchdog = () -> {
                    List<WebInjectFile> removed = WEB_INJECT_BY_TOKEN.remove(token);
                    if (removed == null) return;
                    boolean wasActive = accountWebInjectToken.remove(aid, token);
                    webInjectWatchdogs.remove(token);
                    deleteWebInjectFiles(removed);
                    if (wasActive) {
                        webInjectFilesInFlight = false;
                    }
                    if (!isFinishing() && !isDestroyed()) {
                        toast("网页上传注入超时，已自动复位");
                    }
                };
                webInjectWatchdogs.put(token, watchdog);
                mainHandler.postDelayed(watchdog, WEB_INJECT_WATCHDOG_MS);

                dispatchedToWeb = true;
                mainHandler.post(() -> {
                    if (isFinishing() || isDestroyed() || webViews.get(aid) != target
                            || !MuseUrlHelper.isMusePage(target.getUrl())) {
                        finishVirtualWebUpload(aid, token, "page_navigated");
                        return;
                    }
                    String js = "(function(){try{if(window.__museJarvisInjectVirtualFiles)return window.__museJarvisInjectVirtualFiles("
                            + JSONObject.quote(token) + "," + metaJson
                            + ");return 'no_hook';}catch(e){return 'err:'+String(e);}})();";
                    target.evaluateJavascript(js, raw -> {
                        String result = raw == null ? "" : raw;
                        if (!result.contains("started")) {
                            finishVirtualWebUpload(aid, token, result);
                        }
                    });
                });
            } catch (AttachmentStagingHelper.AttachmentTooLargeException e) {
                deleteWebInjectFiles(staged);
                runOnUiThread(() -> toast("文件超过 250MB 上限，已跳过"));
            } catch (AttachmentStagingHelper.EmptyAttachmentException e) {
                deleteWebInjectFiles(staged);
                runOnUiThread(() -> toast("所选文件为空，已跳过"));
            } catch (Exception e) {
                deleteWebInjectFiles(staged);
                runOnUiThread(() -> toast("上传准备失败：" + e.getMessage()));
            } finally {
                if (!dispatchedToWeb) {
                    webInjectFilesInFlight = false;
                }
            }
        });
    }

    private void finishVirtualWebUpload(long accountId, String token, String result) {
        if (token == null || token.isEmpty()) return;
        // 严格按 token 单次原子消费：防止 JS 异常双回调或超时后迟到回调误清后续新上传锁
        List<WebInjectFile> removed = WEB_INJECT_BY_TOKEN.remove(token);
        if (removed == null) return;
        boolean wasActive = accountWebInjectToken.remove(accountId, token);
        Runnable wd = webInjectWatchdogs.remove(token);
        if (wd != null) mainHandler.removeCallbacks(wd);
        deleteWebInjectFiles(removed);
        if (wasActive) {
            webInjectFilesInFlight = false;
        }
        if (isFinishing() || isDestroyed()) return;
        boolean ok = result != null && result.contains("ok");
        toast(ok ? ("已交给网页上传 " + Math.max(1, removed.size()) + " 个文件") : ("网页上传注入失败：" + result));
    }

    /** 判定是否为启动器内部虚拟路径（命中时必须本地拦截或返回 404，绝不放行到公网暴露路径指纹）。 */
    static boolean isVirtualInternalRequest(String host, String path, String prefix) {
        return host != null && MuseUrlHelper.isMusePage("https://" + host + "/")
                && path != null && path.startsWith(prefix);
    }

    private static WebResourceResponse buildLocalNotFoundResponse() {
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-store");
        return new WebResourceResponse(
                "text/plain", "UTF-8", 404, "Not Found", headers,
                new ByteArrayInputStream(new byte[0]));
    }

    private WebResourceResponse tryServeVirtualWebUpload(long accountId, WebResourceRequest request) {
        if (request == null || request.getUrl() == null) return null;
        Uri uri = request.getUrl();
        String host = uri.getHost();
        String path = uri.getPath();
        if (!isVirtualInternalRequest(host, path, JarvisSessionStore.VIRTUAL_WEB_UPLOAD_PREFIX)) {
            return null;
        }
        // 已命中内部虚拟上传前缀：任何异常/过期/跨号情况均返回本地 404，绝不放行到真实 muse.ai 公网
        String method = request.getMethod();
        if (method != null && !"GET".equalsIgnoreCase(method)) return buildLocalNotFoundResponse();
        String rest = path.substring(JarvisSessionStore.VIRTUAL_WEB_UPLOAD_PREFIX.length());
        int slash = rest.indexOf('/');
        if (slash <= 0 || slash >= rest.length() - 1) return buildLocalNotFoundResponse();
        String token = rest.substring(0, slash);
        // 严格按账号绑定 token，杜绝跨账号 WebView 读取暂存上传文件
        if (!token.equals(accountWebInjectToken.get(accountId))) return buildLocalNotFoundResponse();
        List<WebInjectFile> files = WEB_INJECT_BY_TOKEN.get(token);
        if (files == null) return buildLocalNotFoundResponse();
        int idx;
        try {
            idx = Integer.parseInt(rest.substring(slash + 1));
        } catch (NumberFormatException e) {
            return buildLocalNotFoundResponse();
        }
        if (idx < 0 || idx >= files.size()) return buildLocalNotFoundResponse();
        WebInjectFile wf = files.get(idx);
        if (wf == null || wf.file == null || !wf.file.isFile()) return buildLocalNotFoundResponse();
        try {
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-store");
            headers.put("Content-Length", String.valueOf(wf.file.length()));
            return new WebResourceResponse(
                    (wf.mime == null || wf.mime.isEmpty()) ? "application/octet-stream" : wf.mime,
                    null,
                    200,
                    "OK",
                    headers,
                    new BufferedInputStream(new FileInputStream(wf.file), 64 * 1024));
        } catch (Exception e) {
            Log.w("MuseUpload", "virtual web upload stream failed: " + e.getMessage());
            return buildLocalNotFoundResponse();
        }
    }

    private void clearPendingWebUploadForAccount(long accountId) {
        String oldToken = accountWebInjectToken.remove(accountId);
        if (oldToken != null) {
            clearPendingWebUploadByToken(oldToken, accountId);
        }
    }

    private void clearPendingWebUploadByToken(String token, long accountId) {
        if (token == null || token.isEmpty()) return;
        accountWebInjectToken.remove(accountId, token);
        Runnable wd = webInjectWatchdogs.remove(token);
        if (wd != null) mainHandler.removeCallbacks(wd);
        deleteWebInjectFiles(WEB_INJECT_BY_TOKEN.remove(token));
    }

    private static void deleteWebInjectFiles(List<WebInjectFile> list) {
        if (list == null) return;
        for (WebInjectFile f : list) {
            try {
                if (f.file != null && f.file.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    f.file.delete();
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static String queryClientUploadName(Context ctx, Uri uri) {
        try (Cursor c = ctx.getContentResolver().query(
                uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) return n.trim();
            }
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        return (last == null || last.trim().isEmpty()) ? "upload" : last;
    }

    private static String guessClientUploadMime(String name) {
        if (name == null) return "application/octet-stream";
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "application/octet-stream";
        String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        return (mime == null || mime.isEmpty()) ? "application/octet-stream" : mime;
    }

    /**
     * 后台 64 KiB 流式暂存系统选择器返回的附件到 cacheDir/uploads 并转为本应用 FileProvider Uri，
     * 防止国产 ROM 临时 content:// 权限失效、中文特殊文件名异常及超大文件 OOM；无论成败必回调 ValueCallback。
     */
    private void stageSelectedFilesForWebView(Uri[] rawUris, ValueCallback<Uri[]> callback) {
        AtomicBoolean prev = activeUploadStageCancel;
        if (prev != null) prev.set(true);
        AtomicBoolean cancel = new AtomicBoolean(false);
        activeUploadStageCancel = cancel;
        final Context appCtx = getApplicationContext();
        uploadStageExecutor.execute(() -> {
            List<Uri> stagedUris = new ArrayList<>(rawUris.length);
            int tooLargeCount = 0;
            int emptyCount = 0;
            int readErrCount = 0;
            try {
                for (Uri uri : rawUris) {
                    if (uri == null || cancel.get() || isFinishing() || isDestroyed()) break;
                    try {
                        Uri staged = AttachmentStagingHelper.stageUri(
                                appCtx, uri, AttachmentStagingHelper.DEFAULT_MAX_FILE_BYTES, cancel);
                        if (staged != null) stagedUris.add(staged);
                    } catch (AttachmentStagingHelper.AttachmentTooLargeException e) {
                        tooLargeCount++;
                    } catch (AttachmentStagingHelper.EmptyAttachmentException e) {
                        emptyCount++;
                    } catch (java.util.concurrent.CancellationException e) {
                        break;
                    } catch (Exception e) {
                        readErrCount++;
                        Log.w("MuseUpload", "stage uri failed: " + e.getMessage());
                    }
                }
            } finally {
                final Uri[] finalResult = (!cancel.get() && !stagedUris.isEmpty())
                        ? stagedUris.toArray(new Uri[0]) : null;
                final int fTooLarge = tooLargeCount;
                final int fEmpty = emptyCount;
                final int fReadErr = readErrCount;
                mainHandler.post(() -> {
                    try {
                        callback.onReceiveValue(finalResult);
                    } catch (Throwable ignored) {
                    }
                    if (isFinishing() || isDestroyed()) return;
                    if (fTooLarge > 0) {
                        toast("有 " + fTooLarge + " 个文件超过 250MB 上限，已跳过");
                    } else if (fEmpty > 0) {
                        toast("所选文件为空，无法上传");
                    } else if (fReadErr > 0 && finalResult == null) {
                        toast("无法读取所选文件，请重试");
                    }
                });
            }
        });
    }

    private boolean launchSystemFilePicker(WebChromeClient.FileChooserParams params) {
        Uri cameraUri = null;
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            cameraUri = createCameraOutputUri();
        }
        Intent intent = FileChooserHelper.buildPickerIntent(
                params, cameraUri, getString(R.string.chooser_pick_file));
        try {
            startActivityForResult(intent, REQ_FILE);
            return true;
        } catch (Exception primaryErr) {
            clearPendingCameraCapture();
            try {
                startActivityForResult(FileChooserHelper.buildFallbackDocumentIntent(params), REQ_FILE);
                return true;
            } catch (Exception fallbackErr) {
                cancelPendingFileCallback();
                toast(getString(R.string.toast_no_filechooser));
                return false;
            }
        }
    }

    private Uri createCameraOutputUri() {
        try {
            File dir = new File(getCacheDir(), "captures");
            if (!dir.exists() && !dir.mkdirs()) return null;
            File file = File.createTempFile("muse_upload_", ".jpg", dir);
            pendingCameraFile = file;
            pendingCameraUri = FileProvider.getUriForFile(
                    this, BuildConfig.APPLICATION_ID + ".fileprovider", file);
            return pendingCameraUri;
        } catch (IOException | IllegalArgumentException e) {
            clearPendingCameraCapture();
            return null;
        }
    }

    private void clearPendingCameraCapture() {
        if (pendingCameraFile != null && pendingCameraFile.exists() && pendingCameraFile.length() == 0) {
            //noinspection ResultOfMethodCallIgnored
            pendingCameraFile.delete();
        }
        pendingCameraFile = null;
        pendingCameraUri = null;
    }

    // ---------- 网页麦克风 / 摄像头权限（启动器有权限即可直接放行） ----------

    private void handleWebPermissionRequest(PermissionRequest request) {
        if (request == null) return;
        String[] requested = request.getResources();
        if (requested == null || requested.length == 0) {
            request.deny();
            return;
        }
        List<String> supported = new ArrayList<>();
        for (String res : requested) {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res)
                    || PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res)
                    || PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID.equals(res)) {
                supported.add(res);
            }
        }
        if (supported.isEmpty()) {
            request.deny();
            return;
        }
        final String[] grantCandidates = supported.toArray(new String[0]);
        String origin = request.getOrigin() != null ? request.getOrigin().toString() : null;

        if (MuseUrlHelper.isTrustedWebPermissionOrigin(origin)) {
            grantOrRequestAndroidPermissions(request, grantCandidates);
            return;
        }

        // 非 Muse 的第三方网页需要用户确认一次
        boolean wantsAudio = supported.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE);
        boolean wantsVideo = supported.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE);
        if (!wantsAudio && !wantsVideo) {
            request.grant(grantCandidates);
            return;
        }
        int msgRes = wantsAudio && wantsVideo ? R.string.perm_dialog_msg_both
                : wantsAudio ? R.string.perm_dialog_msg_mic : R.string.perm_dialog_msg_cam;
        new AlertDialog.Builder(this)
                .setTitle(R.string.perm_dialog_title)
                .setMessage(getString(msgRes, MuseUrlHelper.displayHost(origin)))
                .setPositiveButton(R.string.btn_allow,
                        (d, w) -> grantOrRequestAndroidPermissions(request, grantCandidates))
                .setNegativeButton(R.string.btn_deny, (d, w) -> request.deny())
                .setOnCancelListener(d -> request.deny())
                .show();
    }

    private void grantOrRequestAndroidPermissions(PermissionRequest request, String[] resources) {
        List<String> missingAndroidPerms = new ArrayList<>();
        for (String res : resources) {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res)
                    && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                missingAndroidPerms.add(Manifest.permission.RECORD_AUDIO);
            } else if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res)
                    && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED) {
                missingAndroidPerms.add(Manifest.permission.CAMERA);
            }
        }
        if (missingAndroidPerms.isEmpty()) {
            try {
                request.grant(resources);
            } catch (Exception ignored) {
            }
            return;
        }
        if (pendingPermissionRequest != null) {
            try {
                pendingPermissionRequest.deny();
            } catch (Exception ignored) {
            }
        }
        pendingPermissionRequest = request;
        pendingPermissionResources = resources;
        ActivityCompat.requestPermissions(this,
                missingAndroidPerms.toArray(new String[0]), REQ_WEB_PERMISSION);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        if (requestCode == REQ_WEB_PERMISSION && pendingPermissionRequest != null) {
            PermissionRequest req = pendingPermissionRequest;
            String[] candidates = pendingPermissionResources;
            pendingPermissionRequest = null;
            pendingPermissionResources = null;

            List<String> granted = new ArrayList<>();
            boolean wantedAudio = false;
            if (candidates != null) {
                for (String res : candidates) {
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res)) {
                        wantedAudio = true;
                        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                                == PackageManager.PERMISSION_GRANTED) {
                            granted.add(res);
                        }
                    } else if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res)) {
                        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                                == PackageManager.PERMISSION_GRANTED) {
                            granted.add(res);
                        }
                    } else {
                        granted.add(res);
                    }
                }
            }
            try {
                if (!granted.isEmpty()) {
                    req.grant(granted.toArray(new String[0]));
                } else {
                    req.deny();
                    toast(getString(wantedAudio ? R.string.toast_mic_denied : R.string.toast_perm_denied));
                }
            } catch (Exception ignored) {
            }
            return;
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }

    private void showErrorOverlay(String msg) {
        if (msg != null && !msg.isEmpty()) {
            errorMsg.setText(msg);
        } else {
            errorMsg.setText(R.string.error_generic);
        }
        errorOverlay.setVisibility(View.VISIBLE);
    }

    private void hideErrorOverlay() {
        errorOverlay.setVisibility(View.GONE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_CLIENT_CHAT_UPLOAD) {
            long uploadAccountId = pendingClientChatAccountId;
            pendingClientChatAccountId = -1L;
            if (resultCode == RESULT_OK) {
                Uri[] uris = FileChooserHelper.extractUris(resultCode, data, null, false);
                if (uris != null && uris.length > 0) {
                    injectFilesToWebPage(uploadAccountId, uris, "chat");
                }
            }
            return;
        }
        if (requestCode == REQ_WEB_FILES_UPLOAD) {
            long uploadAccountId = pendingWebFilesAccountId;
            pendingWebFilesAccountId = -1L;
            if (resultCode == RESULT_OK) {
                Uri[] uris = FileChooserHelper.extractUris(resultCode, data, null, false);
                if (uris != null && uris.length > 0) {
                    injectFilesToWebPage(uploadAccountId, uris, "files");
                }
            }
            return;
        }
        if (requestCode == REQ_NATIVE_CHAT_UPLOAD) {
            long uploadAccountId = pendingNativeChatAccountId;
            pendingNativeChatAccountId = -1L;
            if (resultCode == RESULT_OK) {
                Uri[] uris = FileChooserHelper.extractUris(resultCode, data, null, false);
                if (uris != null && uris.length > 0) {
                    uploadViaNativeChannel(uploadAccountId, uris, "chat", "");
                }
            }
            return;
        }
        if (requestCode == REQ_NATIVE_FILES_UPLOAD) {
            long uploadAccountId = pendingNativeFilesAccountId;
            String dir = pendingNativeFilesDir;
            pendingNativeFilesAccountId = -1L;
            pendingNativeFilesDir = "";
            if (resultCode == RESULT_OK) {
                Uri[] uris = FileChooserHelper.extractUris(resultCode, data, null, false);
                if (uris != null && uris.length > 0) {
                    uploadViaNativeChannel(uploadAccountId, uris, "files", dir);
                }
            }
            return;
        }
        if (requestCode == REQ_FILE && fileCallback != null) {
            boolean cameraReady = pendingCameraFile != null
                    && pendingCameraFile.exists()
                    && pendingCameraFile.length() > 0;
            Uri[] results = FileChooserHelper.extractUris(
                    resultCode, data, pendingCameraUri, cameraReady);
            if (!cameraReady) clearPendingCameraCapture();
            else {
                pendingCameraFile = null;
                pendingCameraUri = null;
            }
            ValueCallback<Uri[]> cb = fileCallback;
            fileCallback = null;
            if (results == null || results.length == 0 || cameraReady) {
                cb.onReceiveValue(results);
            } else {
                stageSelectedFilesForWebView(results, cb);
            }
            return;
        }
        if (requestCode == REQ_CONFIG && resultCode == RESULT_OK && store != null) {
            store.reload();
            if (mergedPools != null) mergedPools.reload();
            Account cur = store.findById(store.getCurrentId());
            if (cur != null) ProxyHelper.applyForAccount(cur.id, cur.proxy);
            // 头像图片可能已更新，失效对应账号/工作组的内存缓存再重渲染；
            // 仅当指纹（种子/时区/语言）或代理确有变更时才重建 WebView，避免改名/换头像/改标签引发整页白屏重载。
            boolean fpOrProxyChanged = data != null && data.getBooleanExtra("fp_or_proxy_changed", false);
            long changedId = data != null ? data.getLongExtra("account_id", -1) : -1;
            if (changedId >= 0) {
                AvatarStore.evict(changedId);
                if (fpOrProxyChanged) {
                    rebuildAccountWebView(changedId);
                    // 多账号并行模式：精确针对被修改的该账号重建其文件节点，不误断其他账号
                    Account changedAcct = store.findById(changedId);
                    if (localFilesNodeController != null && changedAcct != null) {
                        localFilesNodeController.onAccountProxyOrSubscriptionChanged(changedAcct);
                    }
                }
            }
            String changedPoolId = data != null ? data.getStringExtra("pool_id") : null;
            if (changedPoolId != null && !changedPoolId.isEmpty()) {
                AvatarStore.evictPool(changedPoolId);
                if (fpOrProxyChanged) {
                    MergedPoolStore.MergedAccountPool changedPool = mergedPools != null ? mergedPools.getPool(changedPoolId) : null;
                    if (changedPool != null && changedPool.memberAccountIds != null) {
                        for (Long mid : changedPool.memberAccountIds) {
                            if (mid != null) {
                                rebuildAccountWebView(mid);
                                Account member = store.findById(mid);
                                if (localFilesNodeController != null && member != null) {
                                    localFilesNodeController.onAccountProxyOrSubscriptionChanged(member);
                                }
                            }
                        }
                    }
                }
            }
            renderAccounts();
            refreshMergedPoolBar();
            syncCurrentWebViewPoolHistory();
            return;
        }
        if (requestCode == REQ_SHARED_ADD_FILES && resultCode == RESULT_OK && data != null) {
            handleSharedAddFilesResult(data);
            return;
        }
        if (requestCode == REQ_SHARED_EXPORT_ZIP && resultCode == RESULT_OK && data != null && data.getData() != null) {
            handleSharedExportResult(data.getData());
            return;
        }
        if (requestCode == REQ_SHARED_IMPORT_ZIP && resultCode == RESULT_OK && data != null && data.getData() != null) {
            handleSharedImportResult(data.getData());
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    protected void onStart() {
        super.onStart();
        inBackground = false;
        cancelDelayedEviction();
        resumeWebViewTimersIfNeeded();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (store == null || drawerLayout == null) return;
        inBackground = false;
        cancelDelayedEviction();
        resumeWebViewTimersIfNeeded();
        // 元数据刷新不能依赖 Cookie 状态发生变化。
        store.reload();
        checkStoreNotice();
        renderAccounts();
        refreshLogged(false);
        Account cur = store.findById(store.getCurrentId());
        long curId = cur != null ? cur.id : -1L;
        String curProxy = cur != null ? cur.proxy : "";
        // 先确保前台账号代理生效（Fail-Closed）再恢复当前与同代理后台 WebView，杜绝恢复瞬间串 IP
        ProxyHelper.applyForAccount(curId, curProxy, (ok, err) -> {
            if (isFinishing() || isDestroyed() || inBackground) return;
            if (!ok) {
                if (localFilesNodeController != null) {
                    if (cur != null) localFilesNodeController.disconnectAccount(cur.id, false);
                    localFilesNodeController.syncAllAccountProxiesIfChanged(cur);
                }
                if (curId >= 0 && curId == store.getCurrentId()) {
                    showErrorOverlay("代理启动失败（已拦截直连以防泄露本机 IP）：" + (err != null ? err : ""));
                }
                return;
            }
            if (localFilesNodeController != null) {
                localFilesNodeController.syncAllAccountProxiesIfChanged(cur);
            }
            if (currentWebView != null) currentWebView.onResume();
            syncInactiveWebViewsVisibility(currentWebView);
        });
    }

    @Override
    protected void onPause() {
        if (!bgKeepAliveEnabled && autoApproveLevel < AutoApproveHelper.LEVEL_FULL_BACKGROUND) {
            for (WebView wv : webViews.snapshot().values()) {
                if (wv != null) wv.onPause();
            }
        }
        // 只刷新存在存活 WebView 的账号 Cookie，避免遍历全部账号造成主线程无谓 IPC 与磁盘刷写
        try {
            if (profileStore != null) {
                for (Long aliveId : webViews.snapshot().keySet()) {
                    Profile p = profileStore.getProfile(profileName(aliveId));
                    if (p != null) p.getCookieManager().flush();
                }
            }
        } catch (Exception ignored) {
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        super.onStop();
        inBackground = true;
        if (!isChangingConfigurations() && !bgKeepAliveEnabled
                && autoApproveLevel < AutoApproveHelper.LEVEL_FULL_BACKGROUND) {
            scheduleDelayedEviction();
        }
        // 退到后台且无正在进行的语音通话/文件下载/后台保活/L3 自动审批时暂停 WebView 定时器，降低耗电
        if (currentWebView != null && !timersPaused
                && !bgKeepAliveEnabled
                && autoApproveLevel < AutoApproveHelper.LEVEL_FULL_BACKGROUND
                && activeWebDownloads.isEmpty() && !hasActiveAudioRecording()) {
            try {
                currentWebView.pauseTimers();
                timersPaused = true;
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (ResourcePolicy.shouldTrimBitmapCache(level)) {
            AvatarStore.trimMemory();
            AvatarTile.trimMemory();
            HatchNativeChannel.evictIdleConnectionsAsync(false);
            pendingHandoffDownloads.clear();
            if (mergedPools != null && downloadExecutor != null && !downloadExecutor.isShutdown()) {
                downloadExecutor.execute(() -> mergedPools.pruneHandoffMedia());
            }
        }
        boolean manualHighCap = bgKeepAliveEnabled || (store != null && store.getWebViewCapacity() > 0);
        if (manualHighCap) {
            // 用户主动开启多号常驻/后台保活时，仅在真正濒临 OOM（RUNNING_CRITICAL）才兜底回收，防止整包被杀
            if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
                    && level < android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
                cancelDelayedEviction();
                evictInactiveWebViews(true);
            }
        } else if (ResourcePolicy.shouldEvictInactiveWebViewsImmediately(level)) {
            cancelDelayedEviction();
            evictInactiveWebViews(false);
        } else if (ResourcePolicy.shouldScheduleDelayedEviction(level)) {
            scheduleDelayedEviction();
        }
    }

    private void scheduleDelayedEviction() {
        if (delayedEvictPending || isFinishing() || isDestroyed()) return;
        if (webViews == null || webViews.size() <= 1) return;
        delayedEvictPending = true;
        mainHandler.postDelayed(delayedEvictRunnable, ResourcePolicy.BACKGROUND_EVICT_DELAY_MS);
        Log.i("MuseWebview", "scheduled delayed eviction in "
                + (ResourcePolicy.BACKGROUND_EVICT_DELAY_MS / 1000L) + "s");
    }

    private void cancelDelayedEviction() {
        if (delayedEvictPending) {
            mainHandler.removeCallbacks(delayedEvictRunnable);
            delayedEvictPending = false;
        }
    }

    private void resumeWebViewTimersIfNeeded() {
        if (timersPaused && currentWebView != null) {
            try {
                currentWebView.resumeTimers();
            } catch (Exception ignored) {
            }
            timersPaused = false;
        }
    }

    private boolean hasActiveAudioRecording() {
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            return am != null && !am.getActiveRecordingConfigurations().isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    private int resolveWebViewCapacity() {
        if (store != null) {
            int custom = store.getWebViewCapacity();
            if (custom > 0) return Math.max(2, custom);
        }
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                return ResourcePolicy.recommendedWebViewCapacity(mi.totalMem, am.isLowRamDevice());
            }
        } catch (Exception ignored) {
        }
        return 2;
    }

    /** 回收全部隐藏态非当前 WebView（保留当前账号页与所有账号的 Profile 登录数据），立即释放渲染进程内存 */
    private void evictInactiveWebViews(boolean respectRunningTasks) {
        if (webViews == null) return;
        int evicted = 0;
        boolean markedTask = false;
        for (Map.Entry<Long, WebView> entry : webViews.snapshot().entrySet()) {
            WebView wv = entry.getValue();
            if (wv == null || wv == currentWebView) continue;
            long id = entry.getKey();
            if (respectRunningTasks && taskBoardEnabled && taskBoard.hasRunningTask(id)) {
                continue;
            }
            WebView removed = webViews.remove(id);
            if (removed != null) {
                webLoaded.remove((int) id);
                destroyWebView(removed);
                evicted++;
                if (taskBoardEnabled && taskBoard.hasRunningTask(id)) {
                    taskBoard.markEvicted(id);
                    markedTask = true;
                }
            }
        }
        if (markedTask) {
            renderTaskBoard();
        }
        if (evicted > 0) {
            Log.i("MuseWebview", "trim evicted inactive count=" + evicted);
        }
    }

    private void destroyWebView(WebView view) {
        if (view == null) return;
        try {
            view.stopLoading();
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                try {
                    WebViewCompat.removeWebMessageListener(view, NATIVE_BRIDGE_NAME);
                } catch (Exception ignored) {
                }
            }
            view.removeJavascriptInterface("MuseDownload");
            view.removeJavascriptInterface("MuseTask");
            view.removeJavascriptInterface("MusePool");
            view.removeJavascriptInterface("MuseAvatar");
            view.setWebChromeClient(null);
            view.setWebViewClient(new WebViewClient());
            view.setDownloadListener(null);
            view.setOnLongClickListener(null);
            if (webContainer != null) webContainer.removeView(view);
            view.loadUrl("about:blank");
            view.removeAllViews();
            view.destroy();
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onDestroy() {
        exitCustomFullscreenVideo();
        if (activeContextDialog != null) {
            try {
                activeContextDialog.dismiss();
            } catch (Exception ignored) {
            }
            activeContextDialog = null;
        }
        if (activeUpdateDialog != null) {
            try {
                activeUpdateDialog.dismiss();
            } catch (Exception ignored) {
            }
            activeUpdateDialog = null;
        }
        if (activeUpdateCancelFlag != null) {
            activeUpdateCancelFlag.set(true);
            activeUpdateCancelFlag = null;
        }
        mainHandler.removeCallbacksAndMessages(null);
        // 先关闭全部本地文件节点监督线程再停 SingBoxBridge，彻底杜绝停桥瞬间重连竞态拉起残留实例
        if (localFilesNodeController != null) {
            localFilesNodeController.shutdown();
            localFilesNodeController = null;
        }
        KeepAliveService.stop(this);
        SingBoxBridge.stop();
        if (webContainer != null) webContainer.removeCallbacks(hideSplashRunnable);
        probeQueue = null;
        for (WebView popup : new ArrayList<>(transientPopups)) {
            destroyTransientPopup(popup);
        }
        for (Map.Entry<Long, WebView> entry : webViews.snapshot().entrySet()) {
            WebView view = webViews.remove(entry.getKey());
            destroyWebView(view);
        }
        currentWebView = null;
        if (fileCallback != null) {
            fileCallback.onReceiveValue(null);
            fileCallback = null;
        }
        clearPendingCameraCapture();
        if (pendingPermissionRequest != null) {
            try {
                pendingPermissionRequest.deny();
            } catch (Exception ignored) {
            }
            pendingPermissionRequest = null;
            pendingPermissionResources = null;
        }
        for (WebDownloadSession session : activeWebDownloads.values()) {
            if (session.pending != null) session.pending.abort();
        }
        activeWebDownloads.clear();
        for (StreamedHandoffSession hs : activeMediaStreams.values()) {
            hs.closeCurrentStream(false);
        }
        activeMediaStreams.clear();
        pendingHandoffDownloads.clear();
        pendingPoolHandoffs.clear();
        pendingPoolStitches.clear();
        pendingRevealActions.clear();
        pendingPreloadReveals.clear();
        AtomicBoolean stageCancel = activeUploadStageCancel;
        if (stageCancel != null) stageCancel.set(true);
        for (String tok : new ArrayList<>(WEB_INJECT_BY_TOKEN.keySet())) {
            deleteWebInjectFiles(WEB_INJECT_BY_TOKEN.remove(tok));
        }
        accountWebInjectToken.clear();
        webInjectWatchdogs.clear();
        AttachmentStagingHelper.wipeAllStagingFiles(getCacheDir());
        HatchNativeChannel.evictIdleConnectionsAsync(true);
        LocalTurnProxyServer.getInstance().stop();
        bridgeExecutor.shutdownNow();
        uploadStageExecutor.shutdownNow();
        downloadExecutor.shutdownNow();
        super.onDestroy();
    }

    // ---------- 下载目录配置 + 媒体与文件下载 ----------

    private void openDownloadDirPicker() {
        if (pickDownloadDirLauncher == null) return;
        try {
            String current = store != null ? store.getDownloadTreeUri() : "";
            Uri initial = (current != null && !current.isEmpty()) ? Uri.parse(current) : null;
            pickDownloadDirLauncher.launch(initial);
        } catch (Exception e) {
            toast(getString(R.string.toast_download_dir_pick_failed));
        }
    }

    private void onDownloadDirPicked(Uri treeUri) {
        if (treeUri == null || store == null) return;
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        try {
            getContentResolver().takePersistableUriPermission(treeUri, flags);
        } catch (Exception ignored) {
        }
        String old = store.getDownloadTreeUri();
        String next = treeUri.toString();
        if (old != null && !old.isEmpty() && !old.equals(next)) {
            try {
                getContentResolver().releasePersistableUriPermission(Uri.parse(old), flags);
            } catch (Exception ignored) {
            }
        }
        store.setDownloadTreeUri(next);
        refreshDownloadDirUi();
        toast(getString(R.string.toast_download_dir_set,
                MediaDownloadHelper.formatTreeUriDisplay(next)));
    }

    private void resetDownloadDir() {
        if (store == null) return;
        String old = store.getDownloadTreeUri();
        if (old != null && !old.isEmpty()) {
            try {
                getContentResolver().releasePersistableUriPermission(
                        Uri.parse(old),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {
            }
        }
        store.setDownloadTreeUri("");
        refreshDownloadDirUi();
        toast(getString(R.string.toast_download_dir_reset));
    }

    // ---------- 账号备份（导出 / 导入） ----------

    private void exportBackup() {
        if (store == null) return;
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        layout.setPadding(pad, dp(8), pad, 0);
        TextView warn = new TextView(this);
        warn.setText(R.string.backup_warn_msg);
        warn.setTextSize(15f);
        layout.addView(warn);
        CheckBox includeCreds = new CheckBox(this);
        includeCreds.setText(R.string.backup_include_creds);
        includeCreds.setChecked(false);
        layout.addView(includeCreds);
        new AlertDialog.Builder(this)
                .setTitle(R.string.backup_warn_title)
                .setView(layout)
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.gs_backup_export, (d, w) -> {
                    if (backupExportLauncher == null) return;
                    pendingExportIncludeCreds = includeCreds.isChecked();
                    try {
                        String name = "muse-launcher-accounts-"
                                + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                                        .format(new Date()) + ".json";
                        backupExportLauncher.launch(name);
                    } catch (Exception e) {
                        toast(getString(R.string.toast_backup_export_failed));
                    }
                })
                .show();
    }

    private void onBackupExportPicked(Uri uri) {
        if (uri == null || store == null) return;
        String json = AccountBackup.exportJson(store.all(), pendingExportIncludeCreds);
        pendingExportIncludeCreds = false;
        if (json == null) {
            toast(getString(R.string.toast_backup_export_failed));
            return;
        }
        try (OutputStream out = getContentResolver().openOutputStream(uri)) {
            if (out == null) throw new IOException("openOutputStream returned null");
            out.write(json.getBytes(StandardCharsets.UTF_8));
            out.flush();
            toast(getString(R.string.toast_backup_export_ok));
        } catch (Exception e) {
            toast(getString(R.string.toast_backup_export_failed));
        }
    }

    private void importBackup() {
        if (backupImportLauncher == null) return;
        try {
            backupImportLauncher.launch(new String[]{"application/json"});
        } catch (Exception e) {
            toast(getString(R.string.toast_backup_import_failed));
        }
    }

    private void onBackupImportPicked(Uri uri) {
        if (uri == null || store == null) return;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("openInputStream returned null");
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            String raw = buf.toString(StandardCharsets.UTF_8.name());
            List<Account> parsed = AccountBackup.parseImport(raw);
            if (parsed == null || parsed.isEmpty()) {
                toast(getString(R.string.toast_backup_import_corrupt));
                return;
            }
            AccountBackup.ImportSummary summary =
                    AccountBackup.summarize(store.all(), parsed);
            new AlertDialog.Builder(this)
                    .setTitle(R.string.backup_import_title)
                    .setMessage(getString(R.string.backup_import_msg,
                            summary.total, summary.update, summary.add))
                    .setNegativeButton(R.string.btn_cancel, null)
                    .setPositiveButton(R.string.gs_backup_import, (d, w) -> {
                        int count = store.importAccounts(parsed);
                        if (count <= 0) {
                            toast(getString(R.string.toast_backup_import_corrupt));
                            return;
                        }
                        renderAccounts();
                        if (localFilesNodeController != null) {
                            Account cur = store.findById(store.getCurrentId());
                            localFilesNodeController.syncAccountProxyIfChanged(cur);
                        }
                        toast(getString(R.string.toast_backup_import_ok, count));
                    })
                    .show();
        } catch (Exception e) {
            toast(getString(R.string.toast_backup_import_failed));
        }
    }

    private void refreshDownloadDirUi() {
        if (downloadDirPath == null || store == null) return;
        String custom = store.getDownloadTreeUri();
        boolean hasCustom = custom != null && !custom.isEmpty();
        downloadDirPath.setText(hasCustom
                ? MediaDownloadHelper.formatTreeUriDisplay(custom)
                : getString(R.string.drawer_download_dir_default));
        if (btnResetDownloadDir != null) {
            btnResetDownloadDir.setVisibility(hasCustom ? View.VISIBLE : View.GONE);
        }
    }

    private static final class WebDownloadSession {
        final String token;
        final long accountId;
        final String url;
        final String userAgent;
        final String referer;
        final String contentDisposition;
        final String mimeType;
        final CookieManager cookieManager;
        final String proxy;
        final String customTreeUri;
        volatile String displayName;
        volatile boolean cancelled;
        volatile long downloadedBytes;
        volatile long totalBytes;
        volatile long lastProgressUiAt;
        volatile JavaScriptReplyProxy replyProxy;
        MediaDownloadHelper.PendingMedia pending;

        WebDownloadSession(String token, long accountId, String url, String userAgent, String referer,
                           String contentDisposition, String mimeType,
                           CookieManager cookieManager, String proxy, String customTreeUri,
                           String displayName) {
            this.token = token;
            this.accountId = accountId;
            this.url = url;
            this.userAgent = userAgent;
            this.referer = referer;
            this.contentDisposition = contentDisposition;
            this.mimeType = mimeType;
            this.cookieManager = cookieManager;
            this.proxy = proxy;
            this.customTreeUri = customTreeUri;
            this.displayName = displayName;
        }
    }

    private void handleWebDownload(WebView view, long accountId, String url,
                                   String userAgent, String contentDisposition, String mimeType) {
        if (url == null || url.trim().isEmpty()) return;
        final String customTreeUri = store != null ? store.getDownloadTreeUri() : "";
        MediaDownloadHelper.Destination preview = MediaDownloadHelper.resolveDestination(
                url, contentDisposition, mimeType, null);

        // 1. data: URL 直接本地解码写入（优先用户配置目录，未配置走默认 MediaStore）
        if (url.regionMatches(true, 0, "data:", 0, 5)) {
            showDownloadProgressBanner(null, preview.fileName, 0L, 0L);
            downloadExecutor.execute(() -> {
                MediaDownloadHelper.PendingMedia pending = null;
                try {
                    MediaDownloadHelper.DataUrlPayload payload = MediaDownloadHelper.parseDataUrl(url);
                    if (payload == null || payload.bytes.length == 0) {
                        throw new IOException("Invalid data URL");
                    }
                    MediaDownloadHelper.Destination dest = MediaDownloadHelper.resolveDestination(
                            url, contentDisposition, payload.mimeType, null);
                    pending = MediaDownloadHelper.openPendingDownload(
                            getApplicationContext(), dest, customTreeUri);
                    pending.out.write(payload.bytes);
                    MediaDownloadHelper.SavedMedia saved = pending.commit();
                    runOnUiThread(() -> showDownloadSavedBanner(saved));
                } catch (Exception e) {
                    if (pending != null) pending.abort();
                    Log.w("MuseDownload", "data download failed: " + e.getMessage());
                    runOnUiThread(() -> {
                        hideDownloadBannerAnimated();
                        toast(getString(R.string.toast_download_failed));
                    });
                }
            });
            return;
        }

        // 在主线程提取该账号的 Profile CookieManager 与代理（androidx ProfileStore 要求主线程访问）
        CookieManager accountCookies = null;
        String accountProxy = "";
        try {
            Profile p = profileStore != null ? profileStore.getProfile(profileName(accountId)) : null;
            if (p != null) accountCookies = p.getCookieManager();
            Account acct = store != null ? store.findById(accountId) : null;
            if (acct != null && acct.proxy != null) accountProxy = acct.proxy;
        } catch (Exception ignored) {
        }

        // 2. blob: 与 http(s): 优先在当前 WebView 内流式 fetch（复用账号独立 Profile Cookie 与代理）
        //    若 http(s): 遇跨域 CORS 失败，onFetchFailed 会自动无缝回退原生流式下载或公共 DownloadManager
        String token = UUID.randomUUID().toString();
        String referer = view != null ? view.getUrl() : START_URL;
        WebDownloadSession session = new WebDownloadSession(
                token, accountId, url, userAgent, referer, contentDisposition, mimeType,
                accountCookies, accountProxy, customTreeUri, preview.fileName);
        activeWebDownloads.put(token, session);
        showDownloadProgressBanner(token, preview.fileName, 0L, 0L);
        boolean canWebBridge = view != null
                && (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
                    || isBridgeAllowedUrl(referer));
        if (canWebBridge) {
            view.evaluateJavascript(MediaDownloadHelper.buildWebFetchDownloadScript(token, url), null);
        } else {
            fallbackNativeDownload(session);
        }
    }

    private void notifyDownloadProgressThrottled(WebDownloadSession session, boolean force) {
        if (session == null || session.cancelled) return;
        long now = SystemClock.uptimeMillis();
        if (!force && (now - session.lastProgressUiAt) < 150L) return;
        session.lastProgressUiAt = now;
        final String token = session.token;
        final String name = session.displayName;
        final long done = session.downloadedBytes;
        final long total = session.totalBytes;
        runOnUiThread(() -> {
            if (!session.cancelled && token.equals(bannerDownloadToken)) {
                showDownloadProgressBanner(token, name, done, total);
            }
        });
    }

    private void cancelActiveDownload(String token) {
        if (token == null) return;
        if (UPDATE_DOWNLOAD_TOKEN.equals(token)) {
            if (activeUpdateCancelFlag != null) {
                activeUpdateCancelFlag.set(true);
                activeUpdateCancelFlag = null;
            }
            if (token.equals(bannerDownloadToken)) {
                bannerDownloadToken = null;
                bannerShowsApkReady = false;
                hideDownloadBannerAnimated();
            }
            toast(getString(R.string.toast_download_cancelled));
            return;
        }
        WebDownloadSession session = activeWebDownloads.remove(token);
        if (session != null) {
            session.cancelled = true;
            if (session.replyProxy != null) {
                try {
                    session.replyProxy.postMessage("cancel:" + token);
                } catch (Throwable ignored) {
                }
            }
            downloadExecutor.execute(() -> {
                if (session.pending != null) {
                    session.pending.abort();
                    session.pending = null;
                }
            });
        }
        if (token.equals(bannerDownloadToken)) {
            bannerDownloadToken = null;
            bannerShowsApkReady = false;
            hideDownloadBannerAnimated();
        }
        toast(getString(R.string.toast_download_cancelled));
    }

    private void scheduleMuseAvatarSync(WebView view, long accountId) {
        if (view == null) return;
        Runnable runExtract = () -> {
            if (isFinishing() || isDestroyed()) return;
            Account acct = store.findById(accountId);
            if (acct == null || acct.hasImage) return;
            WebView active = webViews.snapshot().get(accountId);
            if (active != view) return;
            String u = view.getUrl();
            if (u != null && !u.isEmpty() && !MuseUrlHelper.isMusePage(u)) return;
            view.evaluateJavascript(MuseAvatarHelper.buildExtractScript(), null);
        };
        mainHandler.postDelayed(runExtract, 1500L);
        mainHandler.postDelayed(runExtract, 4500L);
    }

    private final class MuseAvatarBridge {
        private static final int MAX_VIDEO_CHUNKS = 180;
        private final long accountId;
        private final java.util.Map<String, String[]> chunkBuffers =
                new java.util.concurrent.ConcurrentHashMap<>();

        MuseAvatarBridge(long accountId) {
            this.accountId = accountId;
        }

        @JavascriptInterface
        public void onPageAvatarVisibility(boolean visible) {
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                pageAvatarVisibleMap.put((int) accountId, visible);
                if (accountId == store.getCurrentId()) {
                    refreshSideChatFloatingAvatar();
                }
            });
        }

        @JavascriptInterface
        public void onMuseVideoChunk(String txId, int index, int total, String chunk) {
            if (txId == null || txId.isEmpty() || chunk == null) return;
            if (total <= 0 || total > MAX_VIDEO_CHUNKS || index < 0 || index >= total) return;
            if (chunkBuffers.size() > 4 && !chunkBuffers.containsKey(txId)) {
                chunkBuffers.clear();
            }
            String[] arr = chunkBuffers.computeIfAbsent(txId, k -> new String[total]);
            if (arr.length != total) return;
            arr[index] = chunk;
        }

        private byte[] decodeChunkedVideoArray(String[] arr) {
            if (arr == null || arr.length == 0) return null;
            StringBuilder sb = new StringBuilder(arr.length * 65536);
            for (String part : arr) {
                if (part == null) return null;
                sb.append(part);
            }
            return MuseAvatarHelper.decodeRawBase64Video(sb.toString());
        }

        @JavascriptInterface
        public void onMuseAvatar(String json) {
            MuseAvatarHelper.AvatarPayload payload = MuseAvatarHelper.parsePayload(json);
            if (payload == null) return;
            Account acct = store.findById(accountId);
            if (acct == null || acct.hasImage) {
                if (!payload.videoTxId.isEmpty()) chunkBuffers.remove(payload.videoTxId);
                return;
            }
            final String acctProxy = acct.proxy;
            // 仅 O(1) 取走分片数组引用，把最多 11.5MB Base64 拼接与解码全部放进 downloadExecutor 后台线程执行
            final String[] rawVideoChunks = !payload.videoTxId.isEmpty()
                    ? chunkBuffers.remove(payload.videoTxId) : null;
            downloadExecutor.execute(() -> {
                byte[] chunkedVidBytes = decodeChunkedVideoArray(rawVideoChunks);
                String cookie = null;
                String cookieTarget = !payload.videoUrl.isEmpty() ? payload.videoUrl : payload.url;
                if (!cookieTarget.isEmpty()) {
                    try {
                        Profile prof = profileStore != null
                                ? profileStore.getProfile("acct_" + accountId) : null;
                        if (prof != null && prof.getCookieManager() != null) {
                            cookie = prof.getCookieManager().getCookie(cookieTarget);
                        }
                    } catch (Throwable ignored) {
                    }
                }

                // 1. 静态兜底图（WebP / PNG）
                boolean staticChanged = false;
                byte[] staticBytes = MuseAvatarHelper.decodeDataUrlPng(payload.dataUrl);
                if (staticBytes == null && !payload.url.isEmpty()) {
                    staticBytes = MuseAvatarHelper.fetchAvatarUrl(payload.url, cookie, acctProxy);
                }
                if (staticBytes != null && staticBytes.length > 0) {
                    staticChanged = AvatarStore.persistMuseFromRaw(getApplicationContext(), accountId, staticBytes);
                }

                // 2. 480x480 24fps MP4/WebM 状态视频（支持 64KB 分片 blob: 数据、内联 dataUrl 与 https:// URL）
                String activeVideoPath = null;
                if (chunkedVidBytes != null && chunkedVidBytes.length > 0) {
                    activeVideoPath = AvatarStore.persistMuseVideoByBytes(
                            getApplicationContext(), accountId, payload.videoMime, chunkedVidBytes);
                } else if (!payload.videoDataUrl.isEmpty()) {
                    byte[] vidBytes = MuseAvatarHelper.decodeDataUrlVideo(payload.videoDataUrl);
                    if (vidBytes != null && vidBytes.length > 0) {
                        activeVideoPath = AvatarStore.persistMuseVideoByBytes(
                                getApplicationContext(), accountId, payload.videoMime, vidBytes);
                    }
                } else if (!payload.videoUrl.isEmpty()) {
                    activeVideoPath = AvatarStore.activateCachedMuseVideoIfExists(
                            getApplicationContext(), accountId, payload.videoUrl);
                    if (activeVideoPath == null) {
                        byte[] vidBytes = MuseAvatarHelper.fetchVideoUrl(payload.videoUrl, cookie, acctProxy);
                        if (vidBytes != null && vidBytes.length > 0) {
                            activeVideoPath = AvatarStore.persistMuseVideo(
                                    getApplicationContext(), accountId, payload.videoUrl, vidBytes);
                        }
                    }
                }

                if (activeVideoPath != null && staticBytes == null) {
                    staticChanged = AvatarStore.persistMusePosterFromVideo(
                            getApplicationContext(), accountId, activeVideoPath) || staticChanged;
                }

                final String finalVideoPath = activeVideoPath;
                final boolean finalStaticChanged = staticChanged;
                final int startPosMs = payload.currentTimeMs;
                final int transitionMs = payload.transitionMs;
                Log.i("MuseAvatar", "sync id=" + accountId + " hasVid=" + (finalVideoPath != null)
                        + " staticChanged=" + finalStaticChanged + " curMs=" + startPosMs);
                if (finalVideoPath != null || finalStaticChanged) {
                    mainHandler.post(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        if (finalVideoPath != null
                                && AvatarTile.updateLiveVideoTile(getApplicationContext(), accountId,
                                        finalVideoPath, startPosMs, transitionMs)) {
                            if (accountId == store.getCurrentId()) {
                                updateSideChatFloatingVideoInPlace(accountId, finalVideoPath, startPosMs, transitionMs);
                            }
                            return; // 已原地双槽交叉淡入切换状态视频，无需重建左侧栏
                        }
                        renderAccounts();
                        if (accountId == store.getCurrentId()) {
                            refreshSideChatFloatingAvatar();
                        }
                    });
                }
            });
        }
    }

    private final class MuseTaskBridge {
        private final long accountId;

        MuseTaskBridge(long accountId) {
            this.accountId = accountId;
        }

        @JavascriptInterface
        public void onTaskEvent(String json) {
            if (!taskBoardEnabled || json == null || json.length() > 16_384) return;
            TaskBoardStore.ParsedTaskEvent ev = TaskBoardStore.parseEventJson(json);
            if (ev == null) return;
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed() || !taskBoardEnabled) return;
                if (store.findById(accountId) == null) return;
                WebView wv = webViews.snapshot().get(accountId);
                if (wv == null) return;
                String currentUrl = wv.getUrl();
                if (currentUrl != null && !currentUrl.isEmpty() && !MuseUrlHelper.isMusePage(currentUrl)) {
                    return;
                }
                boolean changed = taskBoard.reportEvent(
                        accountId,
                        ev.type,
                        ev.url,
                        ev.title,
                        ev.summary,
                        System.currentTimeMillis());
                if (!changed) return;
                if ("completed".equals(ev.type)
                        && wv != currentWebView
                        && !shouldKeepInactiveWebViewAlive(accountId)) {
                    wv.onPause();
                    wv.setVisibility(View.GONE);
                }
                renderTaskBoard();
            });
        }
    }

    private final class MuseDownloadBridge {
        @JavascriptInterface
        public boolean isCancelled(String token) {
            WebDownloadSession session = activeWebDownloads.get(token);
            return session == null || session.cancelled;
        }

        @JavascriptInterface
        public void onBegin(String token, String contentType, String contentDisposition, long length) {
            WebDownloadSession session = activeWebDownloads.get(token);
            if (session == null || session.cancelled) return;
            session.totalBytes = Math.max(0L, length);
            downloadExecutor.execute(() -> {
                if (session.cancelled || !activeWebDownloads.containsKey(token)) return;
                try {
                    String cd = (contentDisposition != null && !contentDisposition.isEmpty())
                            ? contentDisposition : session.contentDisposition;
                    String mime = (contentType != null && !contentType.isEmpty())
                            ? contentType : session.mimeType;
                    MediaDownloadHelper.Destination dest = MediaDownloadHelper.resolveDestination(
                            session.url, cd, mime, null);
                    session.displayName = dest.fileName;
                    session.pending = MediaDownloadHelper.openPendingDownload(
                            getApplicationContext(), dest, session.customTreeUri);
                    notifyDownloadProgressThrottled(session, true);
                } catch (Exception e) {
                    activeWebDownloads.remove(token);
                    Log.w("MuseDownload", "openPendingDownload failed: " + e.getMessage());
                    runOnUiThread(() -> {
                        if (token.equals(bannerDownloadToken)) {
                            bannerDownloadToken = null;
                            hideDownloadBannerAnimated();
                        }
                        toast(getString(R.string.toast_download_failed));
                    });
                }
            });
        }

        @JavascriptInterface
        public void onChunk(String token, String base64Chunk) {
            WebDownloadSession session = activeWebDownloads.get(token);
            if (session == null || session.cancelled || base64Chunk == null) return;
            downloadExecutor.execute(() -> {
                if (session.cancelled || session.pending == null) return;
                try {
                    byte[] bytes = Base64.decode(base64Chunk, Base64.DEFAULT);
                    session.pending.out.write(bytes);
                    session.downloadedBytes += bytes.length;
                    notifyDownloadProgressThrottled(session, false);
                } catch (Exception e) {
                    session.pending.abort();
                    session.pending = null;
                    activeWebDownloads.remove(token);
                    Log.w("MuseDownload", "write chunk failed: " + e.getMessage());
                    runOnUiThread(() -> {
                        if (token.equals(bannerDownloadToken)) {
                            bannerDownloadToken = null;
                            hideDownloadBannerAnimated();
                        }
                        toast(getString(R.string.toast_download_failed));
                    });
                }
            });
        }

        @JavascriptInterface
        public void onEnd(String token) {
            WebDownloadSession session = activeWebDownloads.remove(token);
            if (session == null || session.cancelled) return;
            downloadExecutor.execute(() -> {
                if (session.cancelled) {
                    if (session.pending != null) {
                        session.pending.abort();
                        session.pending = null;
                    }
                    return;
                }
                if (session.pending == null) return;
                try {
                    MediaDownloadHelper.SavedMedia saved = session.pending.commit();
                    session.pending = null;
                    runOnUiThread(() -> showDownloadSavedBanner(saved));
                } catch (Exception e) {
                    session.pending.abort();
                    session.pending = null;
                    Log.w("MuseDownload", "commit failed: " + e.getMessage());
                    runOnUiThread(() -> {
                        if (token.equals(bannerDownloadToken)) {
                            bannerDownloadToken = null;
                            hideDownloadBannerAnimated();
                        }
                        toast(getString(R.string.toast_download_failed));
                    });
                }
            });
        }

        @JavascriptInterface
        public void onFetchFailed(String token, String reason) {
            WebDownloadSession session = activeWebDownloads.get(token);
            if (session == null || session.cancelled) {
                activeWebDownloads.remove(token);
                return;
            }
            downloadExecutor.execute(() -> {
                if (session.pending != null) {
                    session.pending.abort();
                    session.pending = null;
                }
                if (session.cancelled) {
                    activeWebDownloads.remove(token);
                    return;
                }
                if (session.url.regionMatches(true, 0, "http://", 0, 7)
                        || session.url.regionMatches(true, 0, "https://", 0, 8)) {
                    Log.i("MuseDownload", "web fetch failed (" + reason + "), fallback to native HTTP");
                    fallbackNativeDownload(session);
                } else {
                    activeWebDownloads.remove(token);
                    Log.w("MuseDownload", "blob fetch failed: " + reason);
                    runOnUiThread(() -> {
                        if (token.equals(bannerDownloadToken)) {
                            bannerDownloadToken = null;
                            hideDownloadBannerAnimated();
                        }
                        toast(getString(R.string.toast_download_failed));
                    });
                }
            });
        }
    }

    /** 兜底路径：先原生带代理+Cookie 流式写入 MediaStore，失败再回退系统 DownloadManager（公共 Download/Muse/） */
    private void fallbackNativeDownload(WebDownloadSession session) {
        downloadExecutor.execute(() -> {
            if (session.cancelled) {
                activeWebDownloads.remove(session.token);
                return;
            }
            session.downloadedBytes = 0L;
            session.totalBytes = 0L;
            try {
                MediaDownloadHelper.SavedMedia saved = MediaDownloadHelper.downloadHttpToMediaStore(
                        getApplicationContext(),
                        session.url,
                        session.userAgent,
                        session.referer,
                        session.contentDisposition,
                        session.mimeType,
                        session.cookieManager,
                        session.proxy,
                        session.customTreeUri,
                        new MediaDownloadHelper.DownloadProgressListener() {
                            @Override
                            public void onProgress(long downloadedBytes, long totalBytes) {
                                session.downloadedBytes = downloadedBytes;
                                session.totalBytes = Math.max(0L, totalBytes);
                                notifyDownloadProgressThrottled(session, downloadedBytes == 0L);
                            }

                            @Override
                            public boolean isCancelled() {
                                return session.cancelled;
                            }
                        });
                activeWebDownloads.remove(session.token);
                runOnUiThread(() -> showDownloadSavedBanner(saved));
                return;
            } catch (MediaDownloadHelper.DownloadCancelledException cancelled) {
                activeWebDownloads.remove(session.token);
                return;
            } catch (Exception nativeErr) {
                Log.w("MuseDownload", "native HTTP fallback failed: " + nativeErr.getMessage());
            }

            activeWebDownloads.remove(session.token);
            if (session.cancelled) return;
            // 最终兜底：系统 DownloadManager 明确落盘到公共 Download/Muse/（绝不进私有隐藏缓存）
            runOnUiThread(() -> {
                if (session.token.equals(bannerDownloadToken)) {
                    bannerDownloadToken = null;
                    hideDownloadBannerAnimated();
                }
                enqueuePublicDownloadManager(session, session.cookieManager);
            });
        });
    }

    private void enqueuePublicDownloadManager(WebDownloadSession session, CookieManager cm) {
        try {
            MediaDownloadHelper.Destination dest = MediaDownloadHelper.resolveDestination(
                    session.url, session.contentDisposition, session.mimeType, null);
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(session.url));
            req.setTitle(dest.fileName);
            req.setDescription("Download/Muse/" + dest.fileName);
            req.setMimeType(dest.mimeType);
            req.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS, "Muse/" + dest.fileName);
            if (session.userAgent != null && !session.userAgent.isEmpty()) {
                req.addRequestHeader("User-Agent", session.userAgent);
            }
            if (session.referer != null && !session.referer.isEmpty()) {
                req.addRequestHeader("Referer", session.referer);
            }
            if (cm != null) {
                String cookies = cm.getCookie(session.url);
                if (cookies != null && !cookies.isEmpty()) {
                    req.addRequestHeader("Cookie", cookies);
                }
            }
            DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
            dm.enqueue(req);
            toast(getString(R.string.toast_download_fallback_dm, dest.fileName));
        } catch (Exception e) {
            Log.w("MuseDownload", "DownloadManager fallback failed: " + e.getMessage());
            toast(getString(R.string.toast_download_failed));
        }
    }

    private void showDownloadProgressBanner(String token, String fileName,
                                            long downloadedBytes, long totalBytes) {
        if (isFinishing() || isDestroyed() || downloadBanner == null) return;
        mainHandler.removeCallbacks(hideDownloadBannerRunnable);
        bannerDownloadToken = token;
        bannerShowsApkReady = false;
        Context tc = themedContext();
        int blue = ContextCompat.getColor(tc, R.color.blue);
        int btnGrayText = ContextCompat.getColor(tc, R.color.btn_gray_text);

        if (downloadBadge != null && downloadBadgeIcon != null) {
            downloadBadge.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_download_badge_active));
            downloadBadgeIcon.setImageResource(R.drawable.ic_download);
            downloadBadgeIcon.setImageTintList(ColorStateList.valueOf(blue));
        }
        String title;
        if (totalBytes > 0) {
            title = getString(R.string.download_title_active_ratio,
                    MediaDownloadHelper.formatBytes(downloadedBytes),
                    MediaDownloadHelper.formatBytes(totalBytes));
        } else if (downloadedBytes > 0) {
            title = getString(R.string.download_title_active_bytes,
                    MediaDownloadHelper.formatBytes(downloadedBytes));
        } else {
            title = getString(R.string.download_title_active);
        }
        if (textDownloadTitle != null) textDownloadTitle.setText(title);
        if (textDownloadSaved != null) {
            textDownloadSaved.setText(fileName != null ? fileName : "");
        }
        if (downloadProgressBar != null) {
            downloadProgressBar.setVisibility(View.VISIBLE);
            int pct = MediaDownloadHelper.computeProgressPercent(downloadedBytes, totalBytes);
            if (pct >= 0) {
                downloadProgressBar.setIndeterminate(false);
                downloadProgressBar.setProgress(pct, true);
            } else {
                downloadProgressBar.setIndeterminate(true);
            }
        }
        if (btnOpenDownload != null) {
            if (token != null) {
                btnOpenDownload.setVisibility(View.VISIBLE);
                btnOpenDownload.setText(R.string.btn_cancel);
                btnOpenDownload.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_pill_btn_muted));
                btnOpenDownload.setTextColor(btnGrayText);
            } else {
                btnOpenDownload.setVisibility(View.GONE);
            }
        }
        revealDownloadBannerAnimated();
    }

    private void showDownloadSavedBanner(MediaDownloadHelper.SavedMedia saved) {
        if (isFinishing() || isDestroyed() || saved == null) return;
        maybeAutoArchiveDownloadToSharedSpace(saved);
        bannerDownloadToken = null;
        bannerShowsApkReady = false;
        lastSavedMedia = saved;
        Context tc = themedContext();
        String title;
        if (saved.customDirFallback) {
            title = getString(R.string.download_title_custom_fallback);
        } else if (!saved.usedCustomDir && (saved.destination.category == MediaDownloadHelper.Category.IMAGE
                || saved.destination.category == MediaDownloadHelper.Category.VIDEO)) {
            title = getString(R.string.download_title_saved_gallery);
        } else {
            title = getString(R.string.download_title_saved_file);
        }
        String subtitle = saved.destination.relativePath + "/" + saved.destination.fileName;

        if (downloadBanner != null && textDownloadSaved != null) {
            if (downloadBadge != null && downloadBadgeIcon != null) {
                downloadBadge.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_download_badge_done));
                downloadBadgeIcon.setImageResource(R.drawable.ic_check);
                downloadBadgeIcon.setImageTintList(ColorStateList.valueOf(Color.WHITE));
            }
            if (textDownloadTitle != null) textDownloadTitle.setText(title);
            textDownloadSaved.setText(subtitle);
            if (downloadProgressBar != null) {
                downloadProgressBar.setIndeterminate(false);
                downloadProgressBar.setVisibility(View.GONE);
            }
            if (btnOpenDownload != null) {
                btnOpenDownload.setVisibility(View.VISIBLE);
                btnOpenDownload.setText(R.string.btn_open_download);
                btnOpenDownload.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_pill_btn_primary));
                btnOpenDownload.setTextColor(Color.WHITE);
            }
            revealDownloadBannerAnimated();
            mainHandler.removeCallbacks(hideDownloadBannerRunnable);
            mainHandler.postDelayed(hideDownloadBannerRunnable, 6000);
        } else {
            Toast.makeText(this, title + " · " + subtitle, Toast.LENGTH_LONG).show();
        }
    }

    private void revealDownloadBannerAnimated() {
        if (downloadBanner == null) return;
        downloadBanner.animate().cancel();
        if (downloadBanner.getVisibility() != View.VISIBLE) {
            downloadBanner.setAlpha(0f);
            downloadBanner.setTranslationY(-dp(10));
            downloadBanner.setVisibility(View.VISIBLE);
            downloadBanner.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(180)
                    .start();
        } else {
            downloadBanner.setAlpha(1f);
            downloadBanner.setTranslationY(0f);
        }
    }

    private void hideDownloadBannerAnimated() {
        if (downloadBanner == null || downloadBanner.getVisibility() != View.VISIBLE) return;
        downloadBanner.animate().cancel();
        downloadBanner.animate()
                .alpha(0f)
                .translationY(-dp(10))
                .setDuration(160)
                .withEndAction(() -> {
                    if (downloadBanner != null) {
                        downloadBanner.setVisibility(View.GONE);
                        downloadBanner.setAlpha(1f);
                        downloadBanner.setTranslationY(0f);
                    }
                })
                .start();
    }

    private void openLastDownloadedMedia() {
        MediaDownloadHelper.SavedMedia saved = lastSavedMedia;
        if (saved == null) return;
        mainHandler.removeCallbacks(hideDownloadBannerRunnable);
        hideDownloadBannerAnimated();
        try {
            Intent viewIntent = new Intent(Intent.ACTION_VIEW);
            viewIntent.setDataAndType(saved.uri, saved.destination.mimeType);
            viewIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(viewIntent);
        } catch (Exception e) {
            toast(getString(R.string.toast_cannot_open_file, saved.destination.relativePath));
        }
    }

    // ---------- 顶部加载进度条 / 视频真全屏 / 长按图片与链接操作面板 ----------

    private void updatePageLoadProgress(int progress) {
        if (webLoadProgress == null) return;
        if (progress <= 0 || progress >= 100) {
            if (webLoadProgress.getVisibility() == View.VISIBLE) {
                webLoadProgress.setProgress(100, true);
                webLoadProgress.animate().cancel();
                webLoadProgress.animate()
                        .alpha(0f)
                        .setDuration(200)
                        .withEndAction(() -> {
                            if (webLoadProgress != null) {
                                webLoadProgress.setVisibility(View.GONE);
                                webLoadProgress.setProgress(0);
                                webLoadProgress.setAlpha(1f);
                            }
                        })
                        .start();
            }
            return;
        }
        webLoadProgress.animate().cancel();
        webLoadProgress.setAlpha(1f);
        if (webLoadProgress.getVisibility() != View.VISIBLE) {
            webLoadProgress.setVisibility(View.VISIBLE);
        }
        webLoadProgress.setProgress(Math.max(8, progress), true);
    }

    private void resetPageLoadProgress() {
        if (webLoadProgress == null) return;
        webLoadProgress.animate().cancel();
        webLoadProgress.setVisibility(View.GONE);
        webLoadProgress.setProgress(0);
        webLoadProgress.setAlpha(1f);
    }

    private void enterCustomFullscreenVideo(View view, WebChromeClient.CustomViewCallback callback) {
        if (view == null || fullscreenVideoContainer == null) {
            if (callback != null) callback.onCustomViewHidden();
            return;
        }
        if (customFullscreenView != null) {
            if (callback != null) callback.onCustomViewHidden();
            return;
        }
        customFullscreenView = view;
        customViewCallback = callback;
        fullscreenVideoContainer.removeAllViews();
        fullscreenVideoContainer.addView(view, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        fullscreenVideoContainer.setVisibility(View.VISIBLE);
        fullscreenVideoContainer.setKeepScreenOn(true);
        setSystemBarsVisible(false);
    }

    private void exitCustomFullscreenVideo() {
        if (customFullscreenView == null) return;
        View view = customFullscreenView;
        WebChromeClient.CustomViewCallback cb = customViewCallback;
        customFullscreenView = null;
        customViewCallback = null;
        if (fullscreenVideoContainer != null) {
            fullscreenVideoContainer.removeView(view);
            fullscreenVideoContainer.setVisibility(View.GONE);
            fullscreenVideoContainer.setKeepScreenOn(false);
        }
        setSystemBarsVisible(true);
        if (cb != null) {
            try {
                cb.onCustomViewHidden();
            } catch (Exception ignored) {
            }
        }
    }

    private void setSystemBarsVisible(boolean visible) {
        Window window = getWindow();
        if (window == null) return;
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(window, window.getDecorView());
        if (controller == null) return;
        if (visible) {
            controller.show(WindowInsetsCompat.Type.systemBars());
        } else {
            controller.setSystemBarsBehavior(
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            controller.hide(WindowInsetsCompat.Type.systemBars());
        }
    }

    private boolean handleWebLongClick(WebView view, long accountId) {
        if (view == null || isFinishing() || isDestroyed()) return false;
        WebView.HitTestResult hit = view.getHitTestResult();
        if (hit == null) return false;
        int type = hit.getType();
        String extra = hit.getExtra();
        if (type == WebView.HitTestResult.IMAGE_TYPE) {
            if (extra == null || extra.trim().isEmpty()) return false;
            showWebContextMenu(view, accountId, extra.trim(), null);
            return true;
        }
        if (type == WebView.HitTestResult.SRC_ANCHOR_TYPE) {
            if (extra == null || extra.trim().isEmpty()) return false;
            showWebContextMenu(view, accountId, null, extra.trim());
            return true;
        }
        if (type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) {
            final String fallbackImg = extra != null ? extra.trim() : null;
            Message msg = Message.obtain(new Handler(Looper.getMainLooper()) {
                @Override
                public void handleMessage(@NonNull Message m) {
                    Bundle data = m.getData();
                    String href = data != null ? data.getString("url") : null;
                    String src = data != null ? data.getString("src") : null;
                    String imgUrl = (src != null && !src.trim().isEmpty()) ? src.trim() : fallbackImg;
                    String linkUrl = (href != null && !href.trim().isEmpty()) ? href.trim() : null;
                    if (imgUrl != null || linkUrl != null) {
                        showWebContextMenu(view, accountId, imgUrl, linkUrl);
                    }
                }
            });
            view.requestFocusNodeHref(msg);
            return true;
        }
        return false;
    }

    private void showWebContextMenu(WebView view, long accountId, String imageUrl, String linkUrl) {
        if (isFinishing() || isDestroyed()) return;
        if (activeContextDialog != null) {
            try {
                activeContextDialog.dismiss();
            } catch (Exception ignored) {
            }
            activeContextDialog = null;
        }
        Context tc = themedContext();
        View content = LayoutInflater.from(tc).inflate(R.layout.dialog_web_context_menu, null);
        TextView badge = content.findViewById(R.id.sheetBadge);
        TextView subtitle = content.findViewById(R.id.sheetSubtitle);
        LinearLayout actionsCard = content.findViewById(R.id.sheetActionsCard);
        TextView cancelBtn = content.findViewById(R.id.sheetCancel);

        boolean hasImage = imageUrl != null && !imageUrl.isEmpty();
        boolean hasLink = linkUrl != null && !linkUrl.isEmpty();
        badge.setText(hasImage ? R.string.sheet_badge_image : R.string.sheet_badge_link);
        String previewUrl = hasImage ? imageUrl : linkUrl;
        if (previewUrl != null && previewUrl.regionMatches(true, 0, "data:", 0, 5)) {
            subtitle.setText("data:image/...");
        } else {
            subtitle.setText(previewUrl != null ? previewUrl : "");
        }

        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(content);
        dialog.setCanceledOnTouchOutside(true);

        int blue = ContextCompat.getColor(tc, R.color.blue);
        int iconColor = ContextCompat.getColor(tc, R.color.icon_primary);
        int textColor = ContextCompat.getColor(tc, R.color.text_primary);
        int lineColor = ContextCompat.getColor(tc, R.color.line);

        List<View> rows = new ArrayList<>();
        if (hasImage) {
            rows.add(makeSheetActionRow(tc, R.drawable.ic_download, blue,
                    getString(R.string.sheet_action_save_image), textColor, true, v -> {
                        dialog.dismiss();
                        String ua = view.getSettings() != null ? view.getSettings().getUserAgentString() : null;
                        handleWebDownload(view, accountId, imageUrl, ua, null, "image/*");
                    }));
            rows.add(makeSheetActionRow(tc, R.drawable.ic_copy, iconColor,
                    getString(R.string.sheet_action_copy_image_url), textColor, false, v -> {
                        dialog.dismiss();
                        copyTextToClipboard(imageUrl);
                    }));
        }
        if (hasLink) {
            rows.add(makeSheetActionRow(tc, R.drawable.ic_copy, iconColor,
                    getString(R.string.sheet_action_copy_link), textColor, false, v -> {
                        dialog.dismiss();
                        copyTextToClipboard(linkUrl);
                    }));
            if (linkUrl.regionMatches(true, 0, "http://", 0, 7)
                    || linkUrl.regionMatches(true, 0, "https://", 0, 8)) {
                rows.add(makeSheetActionRow(tc, R.drawable.ic_open_external, iconColor,
                        getString(R.string.sheet_action_open_external), textColor, false, v -> {
                            dialog.dismiss();
                            try {
                                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(linkUrl)));
                            } catch (Exception ignored) {
                            }
                        }));
            }
        }

        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) {
                View divider = new View(tc);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
                dlp.leftMargin = dp(48);
                dlp.rightMargin = dp(14);
                divider.setLayoutParams(dlp);
                divider.setBackgroundColor(lineColor);
                actionsCard.addView(divider);
            }
            actionsCard.addView(rows.get(i));
        }

        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        dialog.setOnDismissListener(d -> {
            if (activeContextDialog == dialog) activeContextDialog = null;
        });

        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setGravity(Gravity.BOTTOM);
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = WindowManager.LayoutParams.MATCH_PARENT;
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            lp.dimAmount = 0.45f;
            w.setAttributes(lp);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        activeContextDialog = dialog;
        dialog.show();
    }

    private View makeSheetActionRow(Context tc, int iconRes, int iconTint, String label,
                                    int textColor, boolean bold, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(tc);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(50));
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        row.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_row));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(onClick);

        ImageView iv = new ImageView(tc);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(20), dp(20));
        iv.setLayoutParams(ilp);
        iv.setImageResource(iconRes);
        iv.setImageTintList(ColorStateList.valueOf(iconTint));
        row.addView(iv);

        TextView tv = new TextView(tc);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = dp(12);
        tv.setLayoutParams(tlp);
        tv.setText(label);
        tv.setTextColor(textColor);
        tv.setTextSize(14.5f);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(tv);
        return row;
    }

    private void copyTextToClipboard(String text) {
        if (text == null || text.isEmpty()) return;
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Muse", text));
                toast(getString(R.string.toast_copied));
            }
        } catch (Exception ignored) {
        }
    }

    // ---------- 应用内在线检查更新与一键安装（方案 A） ----------

    private void refreshUpdateCardUi() {
        Context tc = themedContext();
        int textPrimary = ContextCompat.getColor(tc, R.color.text_primary);
        int textMuted = ContextCompat.getColor(tc, R.color.text_muted);
        int blue = ContextCompat.getColor(tc, R.color.blue);
        int btnGrayText = ContextCompat.getColor(tc, R.color.btn_gray_text);

        if (updateBadgeDot != null) {
            updateBadgeDot.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_update_dot));
            updateBadgeDot.setVisibility(availableUpdate != null ? View.VISIBLE : View.GONE);
        }
        if (updateVersionSub != null) {
            updateVersionSub.setText("v" + BuildConfig.VERSION_NAME);
            updateVersionSub.setTextColor(textMuted);
        }
        if (updateCard == null) return;
        updateCard.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_card));
        if (updateCardTitle != null) updateCardTitle.setTextColor(textPrimary);
        if (updateVersionSub != null) {
            if (availableUpdate != null) {
                updateVersionSub.setText(getString(R.string.drawer_update_available, availableUpdate.versionName));
                updateVersionSub.setTextColor(blue);
            } else {
                updateVersionSub.setText(getString(R.string.drawer_update_current, BuildConfig.VERSION_NAME));
                updateVersionSub.setTextColor(textMuted);
            }
        }
        if (btnCheckUpdate != null) {
            if (checkingUpdate) {
                btnCheckUpdate.setText(R.string.drawer_update_checking);
                btnCheckUpdate.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_editbtn));
                btnCheckUpdate.setTextColor(textMuted);
                btnCheckUpdate.setEnabled(false);
            } else if (availableUpdate != null) {
                btnCheckUpdate.setText(R.string.drawer_update_go);
                btnCheckUpdate.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_editbtn_ok));
                btnCheckUpdate.setTextColor(Color.WHITE);
                btnCheckUpdate.setEnabled(true);
            } else {
                btnCheckUpdate.setText(R.string.drawer_update_check);
                btnCheckUpdate.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_editbtn));
                btnCheckUpdate.setTextColor(btnGrayText);
                btnCheckUpdate.setEnabled(true);
            }
        }
    }

    private String currentAccountProxy() {
        if (store == null) return "";
        Account cur = store.findById(store.getCurrentId());
        return (cur != null && cur.proxy != null) ? cur.proxy.trim() : "";
    }

    private void checkForUpdates(boolean userInitiated) {
        if (checkingUpdate || isFinishing() || isDestroyed()) return;
        checkingUpdate = true;
        refreshUpdateCardUi();
        final String proxy = currentAccountProxy();
        downloadExecutor.execute(() -> {
            try {
                AppUpdateHelper.ReleaseInfo info = AppUpdateHelper.fetchLatestRelease(proxy);
                if (store != null) store.setLastUpdateCheckAt(System.currentTimeMillis());
                boolean newer = AppUpdateHelper.isNewerVersion(info.versionName, BuildConfig.VERSION_NAME);
                runOnUiThread(() -> {
                    checkingUpdate = false;
                    if (isFinishing() || isDestroyed()) return;
                    if (newer) {
                        availableUpdate = info;
                        refreshUpdateCardUi();
                        String skipped = store != null ? store.getSkippedUpdateTag() : "";
                        if (userInitiated || !info.tagName.equalsIgnoreCase(skipped)) {
                            showUpdateDialog(info);
                        }
                    } else {
                        availableUpdate = null;
                        refreshUpdateCardUi();
                        if (userInitiated) {
                            toast(getString(R.string.toast_update_latest, BuildConfig.VERSION_NAME));
                        }
                    }
                });
            } catch (Exception e) {
                Log.w("MuseUpdate", "check update failed: " + e.getMessage());
                runOnUiThread(() -> {
                    checkingUpdate = false;
                    refreshUpdateCardUi();
                    if (userInitiated && !isFinishing() && !isDestroyed()) {
                        toast(getString(R.string.toast_update_check_failed));
                    }
                });
            }
        });
    }

    private void showUpdateDialog(AppUpdateHelper.ReleaseInfo info) {
        if (info == null || isFinishing() || isDestroyed()) return;
        if (activeUpdateDialog != null) {
            try {
                activeUpdateDialog.dismiss();
            } catch (Exception ignored) {
            }
            activeUpdateDialog = null;
        }
        Context tc = themedContext();
        View content = LayoutInflater.from(tc).inflate(R.layout.dialog_app_update, null);
        TextView verBadge = content.findViewById(R.id.updateDialogVersion);
        TextView notesView = content.findViewById(R.id.updateDialogNotes);
        View notesScroll = content.findViewById(R.id.updateDialogNotesScroll);
        TextView btnNow = content.findViewById(R.id.btnUpdateNow);
        TextView btnLater = content.findViewById(R.id.btnUpdateLater);
        TextView btnSkip = content.findViewById(R.id.btnUpdateSkip);
        TextView btnBrowser = content.findViewById(R.id.btnUpdateBrowser);

        if (info.apkSizeBytes > 0) {
            verBadge.setText(getString(R.string.update_dialog_version_size_fmt,
                    BuildConfig.VERSION_NAME, info.versionName,
                    MediaDownloadHelper.formatBytes(info.apkSizeBytes)));
        } else {
            verBadge.setText(getString(R.string.update_dialog_version_fmt,
                    BuildConfig.VERSION_NAME, info.versionName));
        }
        String notes = (info.notes != null && !info.notes.isEmpty())
                ? info.notes : getString(R.string.update_notes_default);
        notesView.setText(notes);
        // 限制更新日志卡片最大高度，确保小屏不溢出
        notesView.post(() -> {
            int maxH = dp(210);
            if (notesScroll.getHeight() > maxH) {
                ViewGroup.LayoutParams lp = notesScroll.getLayoutParams();
                lp.height = maxH;
                notesScroll.setLayoutParams(lp);
            }
        });

        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(content);
        dialog.setCanceledOnTouchOutside(true);

        btnNow.setOnClickListener(v -> {
            dialog.dismiss();
            if (drawerLayout != null && drawerLayout.isDrawerOpen(drawerContent)) {
                drawerLayout.closeDrawer(drawerContent);
            }
            startApkUpdateDownload(info);
        });
        btnLater.setOnClickListener(v -> dialog.dismiss());
        btnSkip.setOnClickListener(v -> {
            if (store != null) store.setSkippedUpdateTag(info.tagName);
            dialog.dismiss();
        });
        btnBrowser.setOnClickListener(v -> {
            dialog.dismiss();
            openExternalUrl(info.htmlUrl);
        });
        dialog.setOnDismissListener(d -> {
            if (activeUpdateDialog == dialog) activeUpdateDialog = null;
        });

        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            WindowManager.LayoutParams lp = w.getAttributes();
            int screenW = getResources().getDisplayMetrics().widthPixels;
            lp.width = Math.min(dp(336), Math.max(dp(260), screenW - dp(40)));
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            lp.dimAmount = 0.48f;
            w.setAttributes(lp);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        activeUpdateDialog = dialog;
        dialog.show();
    }

    private void startApkUpdateDownload(AppUpdateHelper.ReleaseInfo info) {
        if (info == null) return;
        if (info.apkUrl == null || info.apkUrl.isEmpty()) {
            toast(getString(R.string.toast_update_no_apk));
            openExternalUrl(info.htmlUrl);
            return;
        }
        if (activeUpdateCancelFlag != null) {
            activeUpdateCancelFlag.set(true);
        }
        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        activeUpdateCancelFlag = cancelFlag;
        final String fileName = (info.apkName != null && !info.apkName.isEmpty())
                ? info.apkName : ("muse-launcher-" + info.tagName + ".apk");
        final File destFile = new File(new File(getCacheDir(), "updates"), fileName);
        final String proxy = currentAccountProxy();
        final long[] lastUiAt = {0L};

        showDownloadProgressBanner(UPDATE_DOWNLOAD_TOKEN, fileName, 0L, info.apkSizeBytes);
        downloadExecutor.execute(() -> {
            try {
                File apk = AppUpdateHelper.downloadApkToFile(
                        info.apkUrl, destFile, proxy,
                        new MediaDownloadHelper.DownloadProgressListener() {
                            @Override
                            public void onProgress(long downloadedBytes, long totalBytes) {
                                if (cancelFlag.get()) return;
                                long now = SystemClock.uptimeMillis();
                                if (downloadedBytes > 0 && (now - lastUiAt[0]) < 150L) return;
                                lastUiAt[0] = now;
                                long displayTotal = totalBytes > 0 ? totalBytes : info.apkSizeBytes;
                                runOnUiThread(() -> {
                                    if (!cancelFlag.get() && UPDATE_DOWNLOAD_TOKEN.equals(bannerDownloadToken)) {
                                        showDownloadProgressBanner(
                                                UPDATE_DOWNLOAD_TOKEN, fileName, downloadedBytes, displayTotal);
                                    }
                                });
                            }

                            @Override
                            public boolean isCancelled() {
                                return cancelFlag.get();
                            }
                        });
                // 若 Release 附带 .sha256 校验文件，安装前强制校验（校验失败或无法拉取时删除安装包并拒绝安装）
                String shaError = null;
                if (info.sha256Url != null && !info.sha256Url.isEmpty()) {
                    try {
                        String expected = AppUpdateHelper.fetchExpectedSha256(
                                info.sha256Url, info.apkName, proxy);
                        if (!AppUpdateHelper.verifyApkSha256(apk, expected)) {
                            shaError = getString(R.string.toast_update_sha256_mismatch);
                        }
                    } catch (Exception e) {
                        shaError = getString(R.string.toast_update_sha256_failed);
                    }
                }
                final String shaErrorFinal = shaError;
                if (shaErrorFinal != null) {
                    //noinspection ResultOfMethodCallIgnored
                    apk.delete();
                }
                runOnUiThread(() -> {
                    if (activeUpdateCancelFlag == cancelFlag) activeUpdateCancelFlag = null;
                    if (cancelFlag.get() || isFinishing() || isDestroyed()) return;
                    if (shaErrorFinal != null) {
                        if (UPDATE_DOWNLOAD_TOKEN.equals(bannerDownloadToken)) {
                            bannerDownloadToken = null;
                            bannerShowsApkReady = false;
                            hideDownloadBannerAnimated();
                        }
                        toast(shaErrorFinal);
                        return;
                    }
                    pendingInstallApk = apk;
                    showUpdateReadyBanner(apk);
                    requestInstallApk(apk);
                });
            } catch (MediaDownloadHelper.DownloadCancelledException ignored) {
                runOnUiThread(() -> {
                    if (activeUpdateCancelFlag == cancelFlag) activeUpdateCancelFlag = null;
                });
            } catch (Exception e) {
                Log.w("MuseUpdate", "APK download failed: " + e.getMessage());
                runOnUiThread(() -> {
                    if (activeUpdateCancelFlag == cancelFlag) activeUpdateCancelFlag = null;
                    if (UPDATE_DOWNLOAD_TOKEN.equals(bannerDownloadToken)) {
                        bannerDownloadToken = null;
                        bannerShowsApkReady = false;
                        hideDownloadBannerAnimated();
                    }
                    if (!isFinishing() && !isDestroyed()) {
                        toast(getString(R.string.toast_update_download_failed));
                    }
                });
            }
        });
    }

    private void showUpdateReadyBanner(File apkFile) {
        if (isFinishing() || isDestroyed() || downloadBanner == null || apkFile == null) return;
        bannerDownloadToken = null;
        bannerShowsApkReady = true;
        Context tc = themedContext();
        if (downloadBadge != null && downloadBadgeIcon != null) {
            downloadBadge.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_download_badge_done));
            downloadBadgeIcon.setImageResource(R.drawable.ic_check);
            downloadBadgeIcon.setImageTintList(ColorStateList.valueOf(Color.WHITE));
        }
        if (textDownloadTitle != null) textDownloadTitle.setText(R.string.update_banner_ready);
        if (textDownloadSaved != null) textDownloadSaved.setText(apkFile.getName());
        if (downloadProgressBar != null) {
            downloadProgressBar.setIndeterminate(false);
            downloadProgressBar.setVisibility(View.GONE);
        }
        if (btnOpenDownload != null) {
            btnOpenDownload.setVisibility(View.VISIBLE);
            btnOpenDownload.setText(R.string.update_btn_install);
            btnOpenDownload.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_pill_btn_primary));
            btnOpenDownload.setTextColor(Color.WHITE);
        }
        revealDownloadBannerAnimated();
        mainHandler.removeCallbacks(hideDownloadBannerRunnable);
        mainHandler.postDelayed(hideDownloadBannerRunnable, 8000);
    }

    private void requestInstallApk(File apkFile) {
        if (apkFile == null || !apkFile.exists() || isFinishing() || isDestroyed()) return;
        pendingInstallApk = apkFile;
        if (!getPackageManager().canRequestPackageInstalls()) {
            toast(getString(R.string.toast_update_install_permission));
            try {
                Intent permIntent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()));
                installPermissionLauncher.launch(permIntent);
            } catch (Exception e) {
                toast(getString(R.string.toast_update_install_failed));
            }
            return;
        }
        launchApkInstaller(apkFile);
    }

    private void launchApkInstaller(File apkFile) {
        if (apkFile == null || !apkFile.exists()) return;
        try {
            Uri uri = FileProvider.getUriForFile(
                    this, BuildConfig.APPLICATION_ID + ".fileprovider", apkFile);
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(uri, "application/vnd.android.package-archive");
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(install);
        } catch (Exception e) {
            Log.w("MuseUpdate", "launch installer failed: " + e.getMessage());
            toast(getString(R.string.toast_update_install_failed));
        }
    }

    private void openExternalUrl(String url) {
        if (url == null || url.trim().isEmpty()) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url.trim())));
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onBackPressed() {
        if (customFullscreenView != null) {
            exitCustomFullscreenVideo();
        } else if (drawerLayout == null) {
            finish();
        } else if (fullscreen) {
            exitFullscreen();
        } else if (drawerLayout.isDrawerOpen(drawerContent)) {
            drawerLayout.closeDrawer(drawerContent);
        } else if (currentWebView != null && currentWebView.canGoBack()) {
            currentWebView.goBack();
        } else {
            moveTaskToBack(true);
        }
    }

    // ---------- 账号操作 ----------

    private void openConfig(long id) {
        openConfig(id, null, false, false);
    }

    private void openConfig(long id, String proxyPreset, boolean autoTest, boolean autoSave) {
        Intent i = new Intent(this, AccountConfigActivity.class);
        i.putExtra("account_id", id);
        if (proxyPreset != null) {
            i.putExtra("proxy_preset", proxyPreset);
            i.putExtra("proxy_autotest", autoTest);
            i.putExtra("proxy_save", autoSave);
        }
        startActivityForResult(i, REQ_CONFIG);
    }

    private void addAccount() {
        // 新环境继承当前账号的代理：国内直连 muse.ai 不通，空代理的新环境必然卡在加载（问题 2）
        Account prev = store.findById(store.getCurrentId());
        Account a = store.addDefault(prev != null ? prev.proxy : null);
        editId = -1;
        confirmDelId = -1;
        switchTo(a.id, true);
        toast(getString(R.string.toast_created, a.name));
    }

    private boolean switchTo(long id, boolean animate) {
        Account a = store.findById(id);
        if (a == null) return false;
        WebView existing = webViews.get(id);
        if (id == store.getCurrentId() && currentWebView != null && currentWebView == existing) {
            drawerLayout.closeDrawer(drawerContent);
            return true;
        }
        Account previous = store.findById(store.getCurrentId());
        String prevProxyKey = ProxyHelper.normalizedProxyKey(previous != null ? previous.proxy : "");
        String nextProxyKey = ProxyHelper.normalizedProxyKey(a.proxy);
        boolean proxyChanged = previous == null || !prevProxyKey.equals(nextProxyKey);
        boolean isNewWebView = (existing == null);
        final WebView prevWebView = currentWebView;

        // 切到不同代理前，先暂停所有不同代理的在跑 WebView，杜绝旧账号心跳/WS 串走新账号代理 IP
        if (proxyChanged) {
            for (Map.Entry<Long, WebView> en : webViews.snapshot().entrySet()) {
                WebView other = en.getValue();
                if (other == null || en.getKey() == a.id) continue;
                Account oa = store.findById(en.getKey());
                String oKey = ProxyHelper.normalizedProxyKey(oa != null ? oa.proxy : "");
                if (!nextProxyKey.equals(oKey)) {
                    other.evaluateJavascript(MergedPoolBridgeHelper.buildSetPausedScript(true), null);
                    other.onPause();
                }
            }
        }

        WebView target = getOrCreateWebView(a);
        if (target == null) {
            if (previous != null) ProxyHelper.applyForAccount(previous.id, previous.proxy);
            else ProxyHelper.apply("");
            return false;
        }
        // 目标准备成功后才发布选中账号，避免失败时画面/代理/账号互相错位。
        store.setCurrent(id);
        if (!updateRailSelectionInPlace(id)) {
            renderAccounts();
        }
        renderSharedSpace(false);
        refreshMergedPoolBar();
        if (prevWebView != null && prevWebView != target) {
            prevWebView.evaluateJavascript(MergedPoolBridgeHelper.buildSetPausedScript(true), null);
            if (previous == null || !shouldKeepInactiveWebViewAlive(previous.id)) {
                prevWebView.onPause();
            }
        }

        boolean reloadingAfterError = false;
        if (webErrored.get((int) a.id, false)) {
            webErrored.put((int) a.id, false);
            reloadingAfterError = true;
            loadStartAt.put((int) a.id, SystemClock.uptimeMillis());
            Log.i("MusePerf", "load reload-on-switch id=" + a.id);
        }
        boolean alreadyLoaded = Boolean.TRUE.equals(webLoaded.get((int) a.id)) && !reloadingAfterError;

        target.animate().cancel();
        target.setVisibility(View.VISIBLE);
        target.bringToFront();
        currentWebView = target;
        if (localFilesNodeController != null) {
            localFilesNodeController.onAccountSwitched(a);
        }

        if (!isNewWebView && (reloadingAfterError || proxyChanged)) {
            // 严格等待目标代理真正生效后再 onResume/reload，杜绝跨代理异步竞态串 IP
            final WebView resumeTarget = target;
            final boolean doReload = reloadingAfterError;
            ProxyHelper.applyForAccount(a.id, a.proxy, (ok, err) -> {
                if (isFinishing() || isDestroyed() || webViews.get(a.id) != resumeTarget) return;
                if (!ok) {
                    webErrored.put((int) a.id, true);
                    if (a.id == store.getCurrentId()) {
                        hideSplash();
                        showErrorOverlay("代理启动失败（已拦截直连以防泄露本机 IP）：" + (err != null ? err : ""));
                    }
                    return;
                }
                if (a.id != store.getCurrentId()) return;
                resumeTarget.onResume();
                syncWebViewPoolBridge(resumeTarget, a.id);
                resumeTarget.evaluateJavascript(MergedPoolBridgeHelper.buildSetPausedScript(false), null);
                if (doReload) resumeTarget.reload();
                syncInactiveWebViewsVisibility(resumeTarget);
            });
        } else {
            target.onResume();
            syncWebViewPoolBridge(target, a.id);
            target.evaluateJavascript(MergedPoolBridgeHelper.buildSetPausedScript(false), null);
        }

        // 已加载账号做 110ms 轻量 GPU 淡入（底层保留旧画面零闪白），彻底移除 450ms 全屏遮罩卡顿
        if (animate && alreadyLoaded && prevWebView != null && prevWebView != target) {
            target.setAlpha(0f);
            target.animate()
                    .alpha(1f)
                    .setDuration(110)
                    .withEndAction(() -> {
                        if (currentWebView == target) {
                            target.setAlpha(1f);
                            syncInactiveWebViewsVisibility(target);
                        }
                    })
                    .start();
        } else {
            target.setAlpha(1f);
            syncInactiveWebViewsVisibility(target);
        }

        // M4: LRU 驱逐超出上限的旧账号页面（Profile 数据保留，仅页面状态丢弃）
        boolean markedEvicted = false;
        for (long evictedId : webViews.touchAndEvict(a.id, target)) {
            WebView old = webViews.remove(evictedId);
            if (old != null) {
                webLoaded.remove((int) evictedId);
                destroyWebView(old);
                Log.i("MuseWebview", "lru evict id=" + evictedId);
            }
            if (taskBoardEnabled && taskBoard.hasRunningTask(evictedId)) {
                taskBoard.markEvicted(evictedId);
                markedEvicted = true;
            }
        }
        if (markedEvicted) renderTaskBoard();
        if (bgKeepAliveEnabled && webViews != null) {
            KeepAliveService.start(this, Math.max(1, webViews.size()));
        }

        hideErrorOverlay();
        resetPageLoadProgress();
        updateBackToMuseButton();
        refreshSideChatFloatingAvatar();

        if (animate && !alreadyLoaded) {
            showSplashFor(a);
        } else {
            hideSplash();
        }
        drawerLayout.closeDrawer(drawerContent);
        return true;
    }

    private void syncInactiveWebViewsVisibility(WebView active) {
        for (Map.Entry<Long, WebView> en : webViews.snapshot().entrySet()) {
            WebView wv = en.getValue();
            if (wv != null && wv != active) {
                boolean keepAlive = shouldKeepInactiveWebViewAlive(en.getKey());
                if (keepAlive) {
                    wv.setVisibility(View.INVISIBLE);
                    wv.onResume();
                } else {
                    wv.onPause();
                    wv.setVisibility(View.GONE);
                }
            }
        }
    }

    /** 原地更新左侧栏选中高亮（不销毁重建 View 与 MuseVideoAvatarView，切号零闪烁、零卡顿）。 */
    private boolean updateRailSelectionInPlace(long activeId) {
        if (railRowRefs.isEmpty() || !railRowRefs.containsKey(activeId)) return false;
        Context tc = themedContext();
        float inactiveAlpha = darkTheme ? 0.68f : 0.82f;
        for (Map.Entry<Long, RailRowRef> en : railRowRefs.entrySet()) {
            boolean active = en.getKey() == activeId;
            RailRowRef ref = en.getValue();
            if (ref.bar != null) {
                ref.bar.setVisibility(active ? View.VISIBLE : View.INVISIBLE);
            }
            if (ref.wrap != null) {
                ref.wrap.setBackground(ContextCompat.getDrawable(tc,
                        active ? R.drawable.bg_rail_active : R.drawable.bg_rail_btn));
            }
            if (ref.tile != null) {
                ref.tile.setAlpha(active ? 1f : inactiveAlpha);
            }
        }
        drawerAccountsDirty = true;
        updateBackToMuseButton();
        return true;
    }

    private void commitRename(long id) {
        Account a = store.findById(id);
        editId = -1;
        if (a == null) {
            renderAccounts();
            return;
        }
        String name = renameInput != null ? renameInput.getText().toString().trim() : "";
        if (name.length() > 16) name = name.substring(0, 16);
        if (name.isEmpty() || name.equals(a.name)) {
            renderAccounts();
            return;
        }
        if (!store.rename(id, name)) {
            renderAccounts();
            toast(getString(R.string.toast_config_save_failed));
            return;
        }
        // 已固定的桌面快捷方式同步新名称（图标不变，仅刷新 label）
        ShortcutsHelper.refresh(this, a, null);
        renderAccounts();
        toast(getString(R.string.toast_renamed, name));
    }

    private void deleteAccount(long id) {
        Account a = store.findById(id);
        if (a == null) return;
        if (!store.remove(id)) {
            toast(getString(R.string.toast_config_save_failed));
            return;
        }
        try {
            Profile p = profileStore.getProfile(profileName(id));
            if (p != null) {
                p.getCookieManager().removeAllCookies(null);
                p.getCookieManager().flush();
                p.getWebStorage().deleteAllData();
            }
            profileStore.deleteProfile(profileName(id));
        } catch (Exception ignored) {
        }
        // 销毁该账号的 WebView 实例
        WebView wv = webViews.remove(id);
        if (wv != null) {
            if (wv == currentWebView) currentWebView = null;
            webLoaded.remove((int) id);
            destroyWebView(wv);
        }
        if (localFilesNodeController != null) {
            localFilesNodeController.onAccountDeleted(id);
        }
        // 同步清理：头像图片文件 + 桌面上残留的快捷方式（置灰失效）
        AvatarStore.clear(this, id);
        AvatarStore.clearMuse(this, id);
        ShortcutsHelper.disable(this, id);
        editId = -1;
        confirmDelId = -1;
        taskBoard.removeByAccount(id);
        if (mergedPools != null) mergedPools.removeDeletedAccount(id, a.name);
        renderTaskBoard();
        renderAccounts();
        refreshMergedPoolBar();
        syncCurrentWebViewPoolHistory();
        toast(getString(R.string.toast_deleted));
        long cur = store.getCurrentId();
        if (cur >= 0) switchTo(cur, true);
        else {
            if (localFilesNodeController != null) localFilesNodeController.onAccountSwitched(null);
            updateBackToMuseButton();
        }
    }

    private void refreshLogged(boolean force) {
        long now = SystemClock.uptimeMillis();
        if (!force && lastLoggedProbeAt > 0
                && (now - lastLoggedProbeAt) < ResourcePolicy.LOGGED_PROBE_THROTTLE_MS) {
            return;
        }
        if (!probeRunning.compareAndSet(false, true)) {
            probeDirty.set(true); // 已有一轮在跑，结束后补一轮
            return;
        }
        lastLoggedProbeAt = now;
        probeQueue = new ArrayList<>(store.all());
        probeIndex = 0;
        probeChanged = false;
        probeStep();
    }

    private void probeStep() {
        if (probeQueue == null || probeIndex >= probeQueue.size()) {
            if (probeChanged) {
                if (editId == -1 && confirmDelId == -1 && editPoolId == null) renderAccounts();
                syncCurrentWebViewPoolHistory();
            }
            probeQueue = null;
            probeRunning.set(false);
            probeChanged = false;
            if (probeDirty.compareAndSet(true, false)) refreshLogged(true);
            return;
        }
        int end = Math.min(probeIndex + PROBE_CHUNK, probeQueue.size());
        for (int i = probeIndex; i < end; i++) {
            Account a = probeQueue.get(i);
            try {
                Profile p = profileStore.getProfile(profileName(a.id));
                // 不能用 hasCookies()：匿名访问也会落下 Cloudflare/Meta 埋点 cookie，一律误判已登录。
                // 只认 muse.ai 的登录会话 cookie hatch_sess。
                String cookies = p != null
                        ? p.getCookieManager().getCookie("https://muse.ai/") : null;
                boolean logged = cookies != null && cookies.contains(AUTH_COOKIE_MARKER);
                if (logged != a.logged) {
                    a.logged = logged;
                    probeChanged = true;
                }
            } catch (Exception ignored) {
            }
        }
        probeIndex = end;
        mainHandler.postDelayed(probeStep, 16); // 让出一帧再继续下一块
    }

    private String profileName(long id) {
        return "acct_" + id;
    }

    // ---------- 渲染 ----------

    private void renderAccounts() {
        if (railAvatars == null || accountList == null) return;
        Context tc = themedContext();
        railRowRefs.clear();
        drawerAccountsDirty = false;
        railAvatars.removeAllViews();
        accountList.removeAllViews();
        String q = query();
        int[] shownRef = new int[]{0};
        Set<Long> pooledIds = renderMergedPoolsInSidebar(tc, q, shownRef);
        int shown = shownRef[0];
        for (Account a : store.all()) {
            if (pooledIds.contains(a.id)) continue;
            if (!matches(a, q)) continue;
            shown++;
            railAvatars.addView(makeRailAvatar(tc, a));
            accountList.addView(makeDrawerRow(tc, a));
        }
        accCount.setText(getString(R.string.accounts_count_fmt, store.all().size()));
        emptyState.setVisibility(store.all().isEmpty() ? View.VISIBLE : View.GONE);
        drawerEmpty.setVisibility(!q.isEmpty() && shown == 0 ? View.VISIBLE : View.GONE);
        updateBackToMuseButton();
    }

    private void refreshTaskBoardVisibility() {
        if (railTaskWrap != null) {
            railTaskWrap.setVisibility(taskBoardEnabled ? View.VISIBLE : View.GONE);
        }
        if (railSharedWrap != null) {
            railSharedWrap.setVisibility(sharedSpaceEnabled ? View.VISIBLE : View.GONE);
        }
        if (!taskBoardEnabled) {
            showingTaskTab = false;
        }
        if (!sharedSpaceEnabled) {
            showingSharedTab = false;
        }
        if (showingTaskTab && showingSharedTab) {
            showingTaskTab = false;
        }
        boolean showTabBar = taskBoardEnabled || sharedSpaceEnabled;
        if (drawerTabBar != null) {
            drawerTabBar.setVisibility(showTabBar ? View.VISIBLE : View.GONE);
        }
        if (tabTasks != null) {
            tabTasks.setVisibility(taskBoardEnabled ? View.VISIBLE : View.GONE);
            ViewGroup.LayoutParams lp = tabTasks.getLayoutParams();
            if (lp instanceof LinearLayout.LayoutParams) {
                ((LinearLayout.LayoutParams) lp).setMarginEnd(sharedSpaceEnabled ? dp(6) : 0);
                tabTasks.setLayoutParams(lp);
            }
        }
        if (tabShared != null) {
            tabShared.setVisibility(sharedSpaceEnabled ? View.VISIBLE : View.GONE);
        }
        boolean showTasks = taskBoardEnabled && showingTaskTab;
        boolean showShared = sharedSpaceEnabled && showingSharedTab;
        boolean showAccounts = !showTasks && !showShared;
        if (accountListWrap != null) {
            accountListWrap.setVisibility(showAccounts ? View.VISIBLE : View.GONE);
        }
        if (taskBoardPanel != null) {
            taskBoardPanel.setVisibility(showTasks ? View.VISIBLE : View.GONE);
        }
        if (sharedSpacePanel != null) {
            sharedSpacePanel.setVisibility(showShared ? View.VISIBLE : View.GONE);
        }
        Context tc = themedContext();
        int grayText = ContextCompat.getColor(tc, R.color.btn_gray_text);
        if (tabAccounts != null) {
            tabAccounts.setBackground(ContextCompat.getDrawable(tc, showAccounts ? R.drawable.bg_blue_btn : R.drawable.bg_editbtn));
            tabAccounts.setTextColor(showAccounts ? 0xFFFFFFFF : grayText);
        }
        if (tabTasks != null) {
            tabTasks.setBackground(ContextCompat.getDrawable(tc, showTasks ? R.drawable.bg_blue_btn : R.drawable.bg_editbtn));
            tabTasks.setTextColor(showTasks ? 0xFFFFFFFF : grayText);
        }
        if (tabShared != null) {
            tabShared.setBackground(ContextCompat.getDrawable(tc, showShared ? R.drawable.bg_blue_btn : R.drawable.bg_editbtn));
            tabShared.setTextColor(showShared ? 0xFFFFFFFF : grayText);
        }
    }

    private void renderTaskBoard() {
        renderTaskBoard(false);
    }

    private void renderTaskBoard(boolean forceList) {
        if (!taskBoardEnabled) {
            if (railTaskBadge != null) railTaskBadge.setVisibility(View.GONE);
            if (tabTasks != null) tabTasks.setText(R.string.tab_tasks);
            if (taskList != null && taskList.getChildCount() > 0) taskList.removeAllViews();
            taskListDirty = false;
            return;
        }
        TaskBoardStore.Snapshot snap = taskBoard.snapshot();
        if (railTaskBadge != null) {
            if (snap.totalCount() == 0) {
                railTaskBadge.setVisibility(View.GONE);
            } else {
                railTaskBadge.setVisibility(View.VISIBLE);
                railTaskBadge.setText(snap.totalCount() > 99 ? "99+" : String.valueOf(snap.totalCount()));
                GradientDrawable bg = new GradientDrawable();
                bg.setShape(GradientDrawable.RECTANGLE);
                bg.setCornerRadius(dp(8));
                int color = snap.needsReviewCount > 0 ? 0xFFF59E0B
                        : (snap.runningCount > 0 ? 0xFF3B82F6 : 0xFF16A34A);
                bg.setColor(color);
                railTaskBadge.setBackground(bg);
            }
        }
        if (tabTasks != null) {
            tabTasks.setText(snap.totalCount() > 0
                    ? getString(R.string.tab_tasks_count, snap.totalCount())
                    : getString(R.string.tab_tasks));
        }
        if (taskList == null) return;

        boolean listVisible = forceList
                || (taskBoardEnabled && showingTaskTab
                && drawerLayout != null && drawerLayout.isDrawerOpen(drawerContent));
        if (!listVisible) {
            taskListDirty = true;
            return;
        }
        taskListDirty = false;

        if (taskBoardSummary != null) {
            if (snap.totalCount() == 0) {
                taskBoardSummary.setText(R.string.task_board_empty_summary);
            } else {
                StringBuilder sb = new StringBuilder();
                if (snap.needsReviewCount > 0) {
                    sb.append(getString(R.string.task_summary_review, snap.needsReviewCount));
                }
                if (snap.runningCount > 0) {
                    if (sb.length() > 0) sb.append(" · ");
                    sb.append(getString(R.string.task_summary_running, snap.runningCount));
                }
                if (snap.completedCount > 0) {
                    if (sb.length() > 0) sb.append(" · ");
                    sb.append(getString(R.string.task_summary_completed, snap.completedCount));
                }
                taskBoardSummary.setText(sb.toString());
            }
        }
        if (btnClearAllTasks != null) {
            btnClearAllTasks.setVisibility(snap.totalCount() > 0 ? View.VISIBLE : View.GONE);
        }
        if (taskBoardEmpty != null) {
            taskBoardEmpty.setVisibility(snap.totalCount() == 0 ? View.VISIBLE : View.GONE);
        }

        taskList.removeAllViews();
        if (snap.totalCount() == 0) return;

        Context tc = themedContext();
        List<TaskBoardStore.TaskBrief> inProgress = new ArrayList<>();
        List<TaskBoardStore.TaskBrief> done = new ArrayList<>();
        for (TaskBoardStore.TaskBrief b : snap.tasks) {
            if (b.state == TaskBoardStore.State.COMPLETED) done.add(b);
            else inProgress.add(b);
        }
        if (!inProgress.isEmpty()) {
            taskList.addView(makeTaskSectionHeader(tc, getString(R.string.task_section_in_progress, inProgress.size())));
            for (TaskBoardStore.TaskBrief b : inProgress) {
                taskList.addView(makeTaskCard(tc, b));
            }
        }
        if (!done.isEmpty()) {
            taskList.addView(makeTaskSectionHeader(tc, getString(R.string.task_section_completed, done.size())));
            for (TaskBoardStore.TaskBrief b : done) {
                taskList.addView(makeTaskCard(tc, b));
            }
        }
    }

    private View makeTaskSectionHeader(Context tc, String title) {
        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextColor(ContextCompat.getColor(tc, R.color.text_muted));
        tv.setTextSize(11f);
        tv.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        lp.bottomMargin = dp(6);
        lp.leftMargin = dp(4);
        tv.setLayoutParams(lp);
        return tv;
    }

    private View makeTaskCard(Context tc, TaskBoardStore.TaskBrief brief) {
        int textPrimary = ContextCompat.getColor(tc, R.color.text_primary);
        int textMuted = ContextCompat.getColor(tc, R.color.text_muted);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_card));
        card.setPadding(dp(11), dp(9), dp(9), dp(9));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = dp(8);
        card.setLayoutParams(clp);

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        Account acct = store.findById(brief.accountId);
        if (acct != null) {
            topRow.addView(makeTile(tc, acct, dp(22), 11f));
            View gap = new View(this);
            topRow.addView(gap, new LinearLayout.LayoutParams(dp(6), 1));
        }

        TextView accName = new TextView(this);
        accName.setText(acct != null ? acct.name : getString(R.string.task_account_fallback, brief.accountId));
        accName.setTextColor(textPrimary);
        accName.setTextSize(12f);
        accName.setTypeface(null, Typeface.BOLD);
        accName.setMaxLines(1);
        accName.setEllipsize(TextUtils.TruncateAt.END);
        topRow.addView(accName, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        String statusLabel;
        int statusColor;
        if (brief.state == TaskBoardStore.State.NEEDS_REVIEW) {
            statusLabel = getString(R.string.task_status_review);
            statusColor = 0xFFD97706;
        } else if (brief.evicted) {
            statusLabel = getString(R.string.task_status_evicted);
            statusColor = 0xFF64748B;
        } else if (brief.state == TaskBoardStore.State.COMPLETED) {
            statusLabel = getString(R.string.task_status_completed);
            statusColor = 0xFF16A34A;
        } else {
            statusLabel = getString(R.string.task_status_running);
            statusColor = 0xFF2563EB;
        }
        TextView badge = new TextView(this);
        badge.setText(statusLabel);
        badge.setTextColor(0xFFFFFFFF);
        badge.setTextSize(10f);
        badge.setTypeface(null, Typeface.BOLD);
        badge.setPadding(dp(7), dp(2), dp(7), dp(2));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setShape(GradientDrawable.RECTANGLE);
        badgeBg.setCornerRadius(dp(6));
        badgeBg.setColor(statusColor);
        badge.setBackground(badgeBg);
        topRow.addView(badge);

        TextView btnRemove = new TextView(this);
        btnRemove.setText("×");
        btnRemove.setTextColor(textMuted);
        btnRemove.setTextSize(16f);
        btnRemove.setTypeface(null, Typeface.BOLD);
        btnRemove.setGravity(Gravity.CENTER);
        btnRemove.setMinWidth(dp(26));
        btnRemove.setPadding(dp(4), 0, dp(4), 0);
        btnRemove.setOnClickListener(v -> {
            taskBoard.remove(brief.key);
            renderTaskBoard();
        });
        topRow.addView(btnRemove);

        card.addView(topRow);

        TextView titleView = new TextView(this);
        titleView.setText(localizeTaskText(brief.title));
        titleView.setTextColor(textPrimary);
        titleView.setTextSize(13f);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setMaxLines(2);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(5);
        titleView.setLayoutParams(tlp);
        card.addView(titleView);

        if (brief.summary != null && !brief.summary.isEmpty()) {
            TextView summaryView = new TextView(this);
            summaryView.setText(localizeTaskText(brief.summary));
            summaryView.setTextColor(textMuted);
            summaryView.setTextSize(11.5f);
            summaryView.setMaxLines(2);
            summaryView.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(2);
            summaryView.setLayoutParams(slp);
            card.addView(summaryView);
        }

        card.setOnClickListener(v -> openTaskBrief(brief));
        return card;
    }

    private void openTaskBrief(TaskBoardStore.TaskBrief brief) {
        taskBoard.remove(brief.key);
        renderTaskBoard();
        Account a = store.findById(brief.accountId);
        if (a == null) {
            toast(getString(R.string.toast_account_missing));
            return;
        }
        boolean ok = switchTo(a.id, false);
        if (ok && currentWebView != null && MuseUrlHelper.isMusePage(brief.chatUrl)) {
            String curUrl = currentWebView.getUrl();
            String curNorm = TaskBoardStore.normalizeChatUrl(curUrl);
            if (!brief.chatUrl.equals(curNorm)
                    && (!START_URL.equals(brief.chatUrl) || !MuseUrlHelper.isMusePage(curUrl))) {
                applyProxyAndLoadUrl(currentWebView, a.id, brief.chatUrl);
            }
        }
    }

    private String query() {
        return searchInput != null ? searchInput.getText().toString().trim() : "";
    }

    /** 按 名称 + 标签 过滤（忽略大小写，空 query 全匹配） */
    private boolean matches(Account a, String q) {
        if (q.isEmpty()) return true;
        String key = q.toLowerCase();
        if (a.name.toLowerCase().contains(key)) return true;
        for (String t : a.tags) {
            if (t.toLowerCase().contains(key)) return true;
        }
        return false;
    }

    private void showSplashFor(Account a) {
        splashName.setText(a.name);
        splash.setVisibility(View.VISIBLE);
        splashShownAt = SystemClock.uptimeMillis();
        webContainer.removeCallbacks(hideSplashRunnable);
        // 已加载过的账号不会再次触发 onPageFinished，直接短延时收起
        Boolean loaded = webLoaded.get((int) a.id);
        if (loaded != null && loaded) {
            webContainer.postDelayed(hideSplashRunnable, 450);
        }
        // 兜底：加载异常时也不会卡在过渡层
        webContainer.postDelayed(hideSplashRunnable, SPLASH_TIMEOUT_MS);
    }

    private void hideSplash() {
        webContainer.removeCallbacks(hideSplashRunnable);
        splash.setVisibility(View.GONE);
    }

    private View makeRailAvatar(Context tc, Account a) {
        boolean active = a.id == store.getCurrentId();

        FrameLayout row = new FrameLayout(this);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        rlp.topMargin = dp(2);
        rlp.bottomMargin = dp(2);
        row.setLayoutParams(rlp);

        // 左侧边缘高对比选中指示条（常驻 View，切号仅切换可见性，避免增删子视图引发重排）
        View bar = new View(this);
        bar.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_rail_indicator));
        bar.setVisibility(active ? View.VISIBLE : View.INVISIBLE);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                Math.max(dp(4), Math.round(getResources().getDisplayMetrics().density * 3.5f)),
                dp(24),
                Gravity.START | Gravity.CENTER_VERTICAL);
        row.addView(bar, blp);

        // 外框 44dp + 内头像 36dp，留出完整 2dp 蓝环 + 2dp 呼吸间距，不再被头像本体遮挡
        FrameLayout wrap = new FrameLayout(this);
        wrap.setBackground(ContextCompat.getDrawable(tc,
                active ? R.drawable.bg_rail_active : R.drawable.bg_rail_btn));
        row.addView(wrap, new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER));

        View tile = makeTile(tc, a, dp(36), 19f, true);
        if (!active) {
            tile.setAlpha(darkTheme ? 0.68f : 0.82f);
        }
        wrap.addView(tile, new FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER));
        railRowRefs.put(a.id, new RailRowRef(bar, wrap, tile));

        View dot = new View(this);
        dot.setBackground(ContextCompat.getDrawable(tc,
                a.logged ? R.drawable.bg_dot_on : R.drawable.bg_dot_off));
        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(dp(11), dp(11),
                Gravity.BOTTOM | Gravity.END);
        dlp.rightMargin = dp(2);
        dlp.bottomMargin = dp(2);
        wrap.addView(dot, dlp);

        row.setOnClickListener(v -> onRailAccountTap(a.id));
        row.setOnLongClickListener(v -> {
            showAccountToolboxMenu(a);
            return true;
        });
        return row;
    }

    /**
     * 左侧栏头像交互：
     * - 点击非当前账号：0ms 立即切换账号；
     * - 点击当前账号 1 次（260ms 去重后）：刷新当前页面；
     * - 连续点击当前账号 2 次：在页面内弹出 Approvals（审批）面板。
     */
    private void onRailAccountTap(long accountId) {
        if (accountId != store.getCurrentId()) {
            cancelPendingRailTap();
            switchTo(accountId, true);
            return;
        }
        if (pendingRailSingleTap != null && pendingRailTapAccountId == accountId) {
            cancelPendingRailTap();
            openMuseStatusPanel(accountId, true);
            return;
        }
        cancelPendingRailTap();
        pendingRailTapAccountId = accountId;
        pendingRailSingleTap = () -> {
            pendingRailSingleTap = null;
            pendingRailTapAccountId = -1;
            reloadCurrentAccountPage(accountId);
        };
        mainHandler.postDelayed(pendingRailSingleTap, 260L);
    }

    private void cancelPendingRailTap() {
        if (pendingRailSingleTap != null) {
            mainHandler.removeCallbacks(pendingRailSingleTap);
            pendingRailSingleTap = null;
        }
        pendingRailTapAccountId = -1;
    }

    private void reloadCurrentAccountPage(long accountId) {
        if (isFinishing() || isDestroyed() || store.getCurrentId() != accountId) return;
        WebView wv = currentWebView;
        if (wv == null) return;
        webErrored.put((int) accountId, false);
        hideErrorOverlay();
        loadStartAt.put((int) accountId, SystemClock.uptimeMillis());
        updatePageLoadProgress(12);
        wv.reload();
    }

    private void openMuseStatusPanel(long accountId, boolean openApprovalsTab) {
        if (isFinishing() || isDestroyed() || store.getCurrentId() != accountId) return;
        WebView wv = currentWebView;
        if (wv == null) return;
        String url = wv.getUrl();
        if (url != null && !url.isEmpty() && !MuseUrlHelper.isMusePage(url)) {
            return;
        }
        wv.evaluateJavascript(MuseAvatarHelper.buildOpenStatusPanelScript(openApprovalsTab), null);
    }

    /** 旁聊顶部悬浮 Muse 头像交互：单击弹出状态面板，双击直达 Approvals 审批页。 */
    private void onSideChatFloatingAvatarTap() {
        long curId = store.getCurrentId();
        if (curId < 0) return;
        if (pendingFloatingSingleTap != null) {
            mainHandler.removeCallbacks(pendingFloatingSingleTap);
            pendingFloatingSingleTap = null;
            openMuseStatusPanel(curId, true);
            return;
        }
        pendingFloatingSingleTap = () -> {
            pendingFloatingSingleTap = null;
            openMuseStatusPanel(curId, false);
        };
        mainHandler.postDelayed(pendingFloatingSingleTap, 240L);
    }

    private void updateSideChatFloatingVideoInPlace(long accountId, String videoPath, int startPosMs, int transitionMs) {
        if (sideChatFloatingAvatar == null || floatingAvatarAccountId != accountId) return;
        if (floatingVideoView != null && floatingVideoView.isAttachedToWindow()) {
            floatingVideoView.switchVideo(videoPath, AvatarStore.loadMuse(this, accountId), startPosMs, transitionMs);
        } else {
            refreshSideChatFloatingAvatar();
        }
    }

    /** 仅当处于 muse.ai 旁聊（页面自身隐藏顶部 Muse 头像）且存在已同步 Muse 头像时，顶部居中淡入悬浮头像。 */
    private void refreshSideChatFloatingAvatar() {
        if (sideChatFloatingAvatar == null || store == null) return;
        long curId = store.getCurrentId();
        Account a = store.findById(curId);
        WebView wv = currentWebView;
        String url = wv != null ? wv.getUrl() : null;
        boolean onMuse = url != null && !url.isEmpty() && MuseUrlHelper.isMusePage(url);
        boolean pageAvatarVisible = pageAvatarVisibleMap.get((int) curId, true);
        boolean overlayBlocking = (errorOverlay != null && errorOverlay.getVisibility() == View.VISIBLE)
                || (emptyState != null && emptyState.getVisibility() == View.VISIBLE);

        String vidPath = a != null ? AvatarStore.loadMuseVideoPath(this, a.id) : null;
        Bitmap staticMuse = a != null ? AvatarStore.loadMuse(this, a.id) : null;
        Bitmap customBmp = (a != null && a.hasImage) ? AvatarStore.load(this, a.id) : null;
        boolean hasAvatar = (vidPath != null && !vidPath.isEmpty()) || staticMuse != null || customBmp != null;

        boolean shouldShow = a != null && onMuse && !pageAvatarVisible && !overlayBlocking && hasAvatar;
        if (!shouldShow) {
            if (sideChatFloatingAvatar.getVisibility() == View.VISIBLE) {
                sideChatFloatingAvatar.animate().cancel();
                sideChatFloatingAvatar.animate()
                        .alpha(0f)
                        .scaleX(0.88f)
                        .scaleY(0.88f)
                        .setDuration(140)
                        .withEndAction(() -> {
                            if (sideChatFloatingAvatar != null) {
                                sideChatFloatingAvatar.setVisibility(View.GONE);
                                sideChatFloatingAvatar.removeAllViews();
                                floatingVideoView = null;
                                floatingAvatarAccountId = -1;
                            }
                        })
                        .start();
            }
            return;
        }

        int sizePx = dp(50);
        boolean needMount = floatingAvatarAccountId != a.id || sideChatFloatingAvatar.getChildCount() == 0;
        if (needMount) {
            sideChatFloatingAvatar.removeAllViews();
            floatingVideoView = null;
            if (vidPath != null && !vidPath.isEmpty()) {
                MuseVideoAvatarView v = new MuseVideoAvatarView(
                        this, sizePx, vidPath, staticMuse != null ? staticMuse : customBmp, true);
                floatingVideoView = v;
                sideChatFloatingAvatar.addView(v, new FrameLayout.LayoutParams(sizePx, sizePx, Gravity.CENTER));
            } else {
                Bitmap bmp = staticMuse != null ? staticMuse : customBmp;
                ImageView iv = new ImageView(this);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setImageBitmap(bmp);
                GradientDrawable bg = new GradientDrawable();
                bg.setShape(GradientDrawable.OVAL);
                bg.setColor(0xFFFFFFFF);
                iv.setBackground(bg);
                iv.setClipToOutline(true);
                sideChatFloatingAvatar.addView(iv, new FrameLayout.LayoutParams(sizePx, sizePx, Gravity.CENTER));
            }
            floatingAvatarAccountId = a.id;
        }

        if (sideChatFloatingAvatar.getVisibility() != View.VISIBLE) {
            sideChatFloatingAvatar.animate().cancel();
            sideChatFloatingAvatar.setAlpha(0f);
            sideChatFloatingAvatar.setScaleX(0.88f);
            sideChatFloatingAvatar.setScaleY(0.88f);
            sideChatFloatingAvatar.setVisibility(View.VISIBLE);
            sideChatFloatingAvatar.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(180)
                    .start();
        }
    }

    private View makeDrawerRow(Context tc, Account a) {
        int colorText = ContextCompat.getColor(tc, R.color.text_primary);
        int colorMuted = ContextCompat.getColor(tc, R.color.text_muted);
        int colorDim = ContextCompat.getColor(tc, R.color.text_dim);
        int colorIcon = ContextCompat.getColor(tc, R.color.icon_gray);
        int colorGreen = ContextCompat.getColor(tc, R.color.green);
        int colorDotOff = ContextCompat.getColor(tc, R.color.dot_off);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(9), dp(10), dp(9));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(4);
        row.setLayoutParams(rlp);

        // 删除确认态
        if (confirmDelId == a.id) {
            row.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_row));
            TextView msg = new TextView(this);
            msg.setText(getString(R.string.confirm_delete_fmt, a.name));
            msg.setTextColor(colorText);
            msg.setTextSize(12.5f);
            msg.setLineSpacing(dp(2), 1f);
            row.addView(msg, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(makeTextBtn(tc, getString(R.string.btn_delete), true,
                    v -> deleteAccount(a.id)));
            row.addView(makeTextBtn(tc, getString(R.string.btn_cancel), false,
                    v -> {
                        confirmDelId = -1;
                        renderAccounts();
                    }));
            return row;
        }

        // 重命名编辑态
        if (editId == a.id) {
            row.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_row));
            row.addView(makeTile(tc, a, dp(40), 20f));

            EditText input = new EditText(this);
            input.setText(a.name);
            input.setTextColor(colorText);
            input.setHintTextColor(colorDim);
            input.setHint(R.string.rename_hint);
            input.setTextSize(13.5f);
            input.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_rename));
            input.setSingleLine(true);
            input.setInputType(InputType.TYPE_CLASS_TEXT);
            input.setImeOptions(EditorInfo.IME_ACTION_DONE);
            input.setPadding(dp(10), dp(7), dp(10), dp(7));
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            ilp.leftMargin = dp(8);
            input.setLayoutParams(ilp);
            input.setOnEditorActionListener((v, actionId, event) -> {
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    commitRename(a.id);
                    return true;
                }
                return false;
            });
            row.addView(input);
            renameInput = input;

            row.addView(makeIconBtn(tc, R.drawable.ic_check, 0xFFFFFFFF, R.drawable.bg_editbtn_ok,
                    getString(R.string.cd_rename), v -> commitRename(a.id)));
            row.addView(makeIconBtn(tc, R.drawable.ic_close, colorIcon, R.drawable.bg_editbtn,
                    getString(R.string.btn_cancel), v -> {
                        editId = -1;
                        renderAccounts();
                    }));
            row.post(() -> {
                input.requestFocus();
                input.selectAll();
            });
            return row;
        }

        // 常规态
        row.setBackground(ContextCompat.getDrawable(tc, a.id == store.getCurrentId()
                ? R.drawable.bg_row_active : R.drawable.bg_row));
        View avatarTile = makeTile(tc, a, dp(40), 20f);
        avatarTile.setOnClickListener(v -> switchTo(a.id, true));
        avatarTile.setOnLongClickListener(v -> {
            showAccountToolboxMenu(a);
            return true;
        });
        row.addView(avatarTile);

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ilp.leftMargin = dp(11);
        info.setLayoutParams(ilp);

        TextView name = new TextView(this);
        name.setText(a.name);
        name.setTextColor(colorText);
        name.setTextSize(14.5f);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        info.addView(name);

        String status = getString(a.logged ? R.string.status_logged : R.string.status_not_logged);
        SpannableString ss = new SpannableString("●  " + status);
        ss.setSpan(new ForegroundColorSpan(a.logged ? colorGreen : colorDotOff),
                0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        TextView sub = new TextView(this);
        sub.setText(ss);
        sub.setTextColor(colorMuted);
        sub.setTextSize(11.5f);
        sub.setPadding(0, dp(3), 0, 0);
        sub.setMaxLines(1);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        info.addView(sub);

        row.addView(info);
        row.addView(makeIconBtn(tc, R.drawable.ic_more, colorIcon, R.drawable.bg_rail_btn,
                getString(R.string.cd_more_actions), v -> showAccountRowMenu(v, a)));

        // 长按拖动排序（拖动框架不可用或取消时弹出上移/下移菜单兜底）
        row.setTag(a.id);
        row.setOnLongClickListener(v -> {
            ClipData clip = ClipData.newPlainText("muse-account", String.valueOf(a.id));
            draggingAccountId = a.id;
            dragDropHandled = false;
            boolean started = v.startDragAndDrop(clip, new View.DragShadowBuilder(v), v, 0);
            if (started) {
                v.setAlpha(0.5f);
            } else {
                draggingAccountId = -1;
                showReorderMenu(a);
            }
            return true;
        });

        row.setOnClickListener(v -> switchTo(a.id, true));
        return row;
    }

    private void showAccountToolboxMenu(Account a) {
        AccountToolboxHelper.showToolboxMenu(this, themedContext(), a, new AccountToolboxHelper.HostBridge() {
            @Override
            public WebView getWebView(long accountId) {
                return webViews.get(accountId);
            }

            @Override
            public List<Account> getAllAccounts() {
                return store.all();
            }

            @Override
            public void switchToAccount(long accountId) {
                switchTo(accountId, true);
            }

            @Override
            public String configureIsolatedWebView(WebView wv, Account account) {
                if (wv == null || account == null) return "";
                if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    try {
                        WebViewCompat.setProfile(wv, profileName(account.id));
                    } catch (Throwable ignored) {
                    }
                }
                WebSettings s = wv.getSettings();
                s.setAllowFileAccess(false);
                s.setAllowContentAccess(false);
                if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                    try {
                        WebSettingsCompat.setRequestedWithHeaderOriginAllowList(s, java.util.Collections.emptySet());
                    } catch (Throwable ignored) {
                    }
                }
                String ua = s.getUserAgentString();
                if (ua != null) {
                    String chromeUa = ua.replace("; wv", "").replaceAll("\\s*Version/[\\d.]+", "");
                    s.setUserAgentString(chromeUa);
                }
                boolean fpOn = store != null && store.isFingerprintIsolationEnabled();
                if (fpOn && (account.fpSeed == null || account.fpSeed.trim().isEmpty())) {
                    account.fpSeed = FingerprintProfile.generateSeed();
                    store.save();
                }
                String hostGpu = FingerprintProfile.detectHostGpuFamily(
                        android.os.Build.HARDWARE + " " + android.os.Build.BOARD);
                FingerprintProfile fpProfile = FingerprintProfile.resolve(
                        account.id, account.fpSeed, ua, account.fpTimezone, account.fpLanguage,
                        fpOn, hostGpu, account.fpDeviceModel);
                if (fpOn) {
                    s.setUserAgentString(fpProfile.userAgent);
                }
                applyUserAgentMetadata(s, fpProfile, fpOn);
                boolean hasAccountProxy = account.proxy != null && !account.proxy.trim().isEmpty();
                boolean blockWebRtcLeak = hasAccountProxy || fpOn;
                int turnPort = 0;
                String turnUser = "";
                String turnPass = "";
                if (ProxyHelper.supportsSocks5Udp(account.proxy)) {
                    LocalTurnProxyServer turnSrv = ensureLocalTurnServer();
                    turnPort = turnSrv.ensureStarted();
                    if (turnPort > 0) {
                        turnUser = turnSrv.usernameForAccount(account.id);
                        turnPass = turnSrv.getPassword();
                    }
                }
                boolean hasPlainHttpProxy = hasAccountProxy && turnPort <= 0;
                String fpInitScript = FingerprintProfile.buildDocumentStartScript(
                        fpProfile, blockWebRtcLeak, turnPort, turnUser, turnPass, hasPlainHttpProxy);
                boolean hasDocStart = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT);
                if (!fpInitScript.isEmpty() && hasDocStart) {
                    try {
                        WebViewCompat.addDocumentStartJavaScript(wv, fpInitScript, java.util.Collections.singleton("*"));
                        return "";
                    } catch (Throwable ignored) {
                    }
                }
                return fpInitScript;
            }

            @Override
            public void ensureAccountProxy(Account account, ProxyHelper.ApplyCallback callback) {
                if (account == null) {
                    if (callback != null) callback.onDone(false, "无效账号");
                    return;
                }
                ProxyHelper.applyForAccount(account.id, account.proxy, callback);
            }

            @Override
            public void openLocalFilesNode(Account account) {
                if (localFilesNodeController != null && account != null) {
                    localFilesNodeController.showManagerDialog(MainActivity.this, themedContext(), account);
                }
            }
        });
    }

    private LocalFilesNodeController localFilesNodeController;

    private void notifyLocalFilesNodeCredentialsCaptured(long accountId) {
        LocalFilesNodeController ctrl = localFilesNodeController;
        AccountsStore st = store;
        if (ctrl == null || st == null || accountId <= 0) return;
        Account acct = st.findById(accountId);
        if (acct != null) ctrl.onCredentialsCaptured(acct);
    }

    /** 抽屉账号列表的拖动落点处理（跳过非独立账号行，兼容联合工作组卡片）。 */
    private boolean onAccountListDrag(View v, DragEvent event) {
        if (accountList == null) return false;
        switch (event.getAction()) {
            case DragEvent.ACTION_DRAG_STARTED: {
                ClipDescription desc = event.getClipDescription();
                return desc != null && "muse-account".equals(desc.getLabel());
            }
            case DragEvent.ACTION_DRAG_LOCATION: {
                for (int i = 0; i < accountList.getChildCount(); i++) {
                    View child = accountList.getChildAt(i);
                    if (!(child.getTag() instanceof Long)) continue;
                    child.setAlpha(event.getY() < child.getTop() + child.getHeight() / 2f ? 0.5f : 1f);
                }
                return true;
            }
            case DragEvent.ACTION_DRAG_EXITED: {
                for (int i = 0; i < accountList.getChildCount(); i++) {
                    View child = accountList.getChildAt(i);
                    if (child.getTag() instanceof Long) child.setAlpha(1f);
                }
                return true;
            }
            case DragEvent.ACTION_DROP: {
                long id = -1;
                try {
                    CharSequence text = event.getClipData().getItemAt(0).getText();
                    if (text != null) id = Long.parseLong(text.toString());
                } catch (Exception ignored) {
                }
                dragDropHandled = true;
                draggingAccountId = -1;
                if (id >= 0) {
                    store.move(id, dropTargetIndex(event.getY(), id));
                }
                renderAccounts();
                return true;
            }
            case DragEvent.ACTION_DRAG_ENDED: {
                long id = draggingAccountId;
                draggingAccountId = -1;
                renderAccounts();
                if (!dragDropHandled && id >= 0) {
                    Account a = store.findById(id);
                    if (a != null) showReorderMenu(a);
                }
                return true;
            }
            default:
                return false;
        }
    }

    private int dropTargetIndex(float y, long draggedId) {
        if (accountList == null) return Math.max(0, store.all().size() - 1);
        for (int i = 0; i < accountList.getChildCount(); i++) {
            View child = accountList.getChildAt(i);
            Object tag = child.getTag();
            if (!(tag instanceof Long)) continue;
            long childId = (Long) tag;
            if (childId == draggedId) continue;
            if (y < child.getTop() + child.getHeight() / 2f) {
                for (int j = 0; j < store.all().size(); j++) {
                    if (store.all().get(j).id == childId) return j;
                }
            }
        }
        return Math.max(0, store.all().size() - 1);
    }

    /** 排序菜单：上移 / 下移 / 移到最前面 / 移到最后面 */
    private void showReorderMenu(Account a) {
        CharSequence[] items = new CharSequence[]{
                getString(R.string.reorder_move_up),
                getString(R.string.reorder_move_down),
                getString(R.string.reorder_move_top),
                getString(R.string.reorder_move_bottom)};
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.reorder_title, a.name))
                .setItems(items, (dialog, which) -> {
                    boolean ok;
                    if (which == 0) ok = store.moveUp(a.id);
                    else if (which == 1) ok = store.moveDown(a.id);
                    else if (which == 2) ok = store.move(a.id, 0);
                    else ok = store.move(a.id, store.all().size() - 1);
                    if (ok) renderAccounts();
                })
                .setNegativeButton(R.string.btn_cancel, null)
                .show();
    }

    private static final class OverflowMenuItem {
        final String label;
        final String badge;
        final boolean badgeActive;
        final boolean destructive;
        final boolean dividerBefore;
        final Runnable action;

        OverflowMenuItem(String label, String badge, boolean badgeActive, boolean destructive,
                         boolean dividerBefore, Runnable action) {
            this.label = label;
            this.badge = badge;
            this.badgeActive = badgeActive;
            this.destructive = destructive;
            this.dividerBefore = dividerBefore;
            this.action = action;
        }
    }

    private void showOverflowMenuPopup(View anchor, List<OverflowMenuItem> items) {
        if (anchor == null || items == null || items.isEmpty() || isFinishing() || isDestroyed()) return;
        Context tc = themedContext();
        int cardBg = ContextCompat.getColor(tc, R.color.card_bg);
        int borderColor = ContextCompat.getColor(tc, R.color.line);
        int textPrimary = ContextCompat.getColor(tc, R.color.text_primary);
        int textMuted = ContextCompat.getColor(tc, R.color.text_muted);
        int blue = ContextCompat.getColor(tc, R.color.blue);
        int danger = 0xFFF87171;

        LinearLayout card = new LinearLayout(tc);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(cardBg);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), borderColor);
        card.setBackground(bg);
        card.setPadding(dp(4), dp(5), dp(4), dp(5));
        card.setElevation(dp(8));

        PopupWindow popup = new PopupWindow(card,
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setElevation(dp(8));

        for (OverflowMenuItem item : items) {
            if (item.dividerBefore) {
                View div = new View(tc);
                div.setBackgroundColor(borderColor);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
                dlp.setMargins(dp(10), dp(4), dp(10), dp(4));
                card.addView(div, dlp);
            }
            LinearLayout row = new LinearLayout(tc);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            row.setMinimumHeight(dp(40));
            row.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_row));

            TextView tv = new TextView(tc);
            tv.setText(item.label);
            tv.setTextColor(item.destructive ? danger : textPrimary);
            tv.setTextSize(13.5f);
            tv.setMaxLines(1);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            row.addView(tv, tlp);

            if (item.badge != null && !item.badge.isEmpty()) {
                TextView pill = new TextView(tc);
                pill.setText(item.badge);
                pill.setTextSize(10.5f);
                pill.setTypeface(null, Typeface.BOLD);
                pill.setTextColor(item.badgeActive ? 0xFFFFFFFF : textMuted);
                pill.setBackground(item.badgeActive
                        ? makePillDrawable(blue, 10)
                        : ContextCompat.getDrawable(tc, R.drawable.bg_editbtn));
                pill.setPadding(dp(7), dp(2), dp(7), dp(2));
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                plp.leftMargin = dp(12);
                row.addView(pill, plp);
            }

            row.setOnClickListener(v -> {
                popup.dismiss();
                if (item.action != null) item.action.run();
            });
            card.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        card.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int minW = dp(176);
        int popupW = Math.max(minW, card.getMeasuredWidth());
        card.setMinimumWidth(popupW);
        card.measure(View.MeasureSpec.makeMeasureSpec(popupW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int popupH = card.getMeasuredHeight();
        popup.setWidth(popupW);

        int[] loc = new int[2];
        anchor.getLocationOnScreen(loc);
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int x = Math.max(dp(8), Math.min(loc[0] + anchor.getWidth() - popupW, dm.widthPixels - popupW - dp(8)));
        int y = loc[1] + anchor.getHeight() + dp(4);
        if (y + popupH > dm.heightPixels - dp(24)) {
            y = Math.max(dp(24), loc[1] - popupH - dp(4));
        }
        popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y);
    }

    private void showAccountRowMenu(View anchor, Account a) {
        if (a == null) return;
        List<OverflowMenuItem> items = new ArrayList<>();
        items.add(new OverflowMenuItem(getString(R.string.cd_config), null, false, false, false,
                () -> openConfig(a.id)));
        items.add(new OverflowMenuItem(getString(R.string.cd_rename), null, false, false, false, () -> {
            editId = a.id;
            confirmDelId = -1;
            renderAccounts();
        }));
        if (store != null && store.all().size() > 1) {
            items.add(new OverflowMenuItem(getString(R.string.cd_reorder), null, false, false, false,
                    () -> showReorderMenu(a)));
        }
        items.add(new OverflowMenuItem(getString(R.string.cd_delete), null, false, true, true, () -> {
            confirmDelId = a.id;
            editId = -1;
            renderAccounts();
        }));
        showOverflowMenuPopup(anchor, items);
    }

    /** 账号头像磁贴：图片头像（圆角位图）优先，否则文字磁贴（按字宽自动缩放，双字不换行不裁切） */
    private View makeTile(Context tc, Account a, int sizePx, float textSp) {
        return AvatarTile.create(tc, sizePx, textSp, a, false);
    }

    private View makeTile(Context tc, Account a, int sizePx, float textSp, boolean allowVideo) {
        return AvatarTile.create(tc, sizePx, textSp, a, allowVideo);
    }

    private ImageButton makeIconBtn(Context tc, int icon, int tint, int bg, String cd,
                                    View.OnClickListener onClick) {
        ImageButton b = new ImageButton(this);
        b.setImageResource(icon);
        b.setImageTintList(ColorStateList.valueOf(tint));
        b.setBackground(ContextCompat.getDrawable(tc, bg));
        b.setContentDescription(cd);
        b.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        b.setPadding(dp(6), dp(6), dp(6), dp(6));
        b.setOnClickListener(onClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(30), dp(30));
        lp.leftMargin = dp(6);
        b.setLayoutParams(lp);
        return b;
    }

    private TextView makeTextBtn(Context tc, String text, boolean danger,
                                 View.OnClickListener onClick) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(danger ? 0xFFFFFFFF : ContextCompat.getColor(tc, R.color.btn_gray_text));
        b.setTextSize(12);
        b.setGravity(Gravity.CENTER);
        b.setBackground(ContextCompat.getDrawable(tc,
                danger ? R.drawable.bg_delbtn_ok : R.drawable.bg_editbtn));
        b.setPadding(dp(10), dp(6), dp(10), dp(6));
        b.setOnClickListener(onClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(6);
        b.setLayoutParams(lp);
        return b;
    }

    // ---------- 其他 ----------

    private void showWebViewUpgradeDialog() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.webview_need_update_title)
                .setMessage(R.string.webview_need_update_msg)
                .setCancelable(false)
                .setPositiveButton(R.string.webview_update_btn, (d, w) -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW,
                                Uri.parse("market://details?id=com.google.android.webview")));
                    } catch (Exception e) {
                        try {
                            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(
                                    "https://play.google.com/store/apps/details?id=com.google.android.webview")));
                        } catch (Exception ignored) {
                        }
                    }
                    finish();
                })
                .setNegativeButton(R.string.btn_exit, (d, w) -> finish())
                .show();
    }

    // ---------- 本地共享区（方案一：多账号零登录接力） ----------

    private void initSharedSpaceUi() {
        sharedSpaceEnabled = store.isSharedSpaceEnabled();
        sharedAutoArchiveEnabled = store.isSharedSpaceAutoArchive();
        try {
            sharedSpace = new SharedSpaceStore(new File(getFilesDir(), "shared_space"));
            workflowEngine = new WorkflowEngine(sharedSpace);
        } catch (IOException e) {
            Log.w("MuseSharedSpace", "init failed: " + e.getMessage());
            sharedSpace = null;
            workflowEngine = null;
        }

        railSharedWrap = findViewById(R.id.railSharedWrap);
        btnRailShared = findViewById(R.id.btnRailShared);
        railSharedBadge = findViewById(R.id.railSharedBadge);
        tabShared = findViewById(R.id.tabShared);
        sharedSpacePanel = findViewById(R.id.sharedSpacePanel);
        btnSharedWsPicker = findViewById(R.id.btnSharedWsPicker);
        sharedBoundAccountsText = findViewById(R.id.sharedBoundAccountsText);
        sharedUnboundWarning = findViewById(R.id.sharedUnboundWarning);
        btnSharedNewWs = findViewById(R.id.btnSharedNewWs);
        btnSharedImportWs = findViewById(R.id.btnSharedImportWs);
        btnSharedExportWs = findViewById(R.id.btnSharedExportWs);
        btnSharedDeleteWs = findViewById(R.id.btnSharedDeleteWs);
        btnSharedClearWs = findViewById(R.id.btnSharedClearWs);
        btnSharedClipboard = findViewById(R.id.btnSharedClipboard);
        btnSharedAddFiles = findViewById(R.id.btnSharedAddFiles);
        btnSharedAutoArchive = findViewById(R.id.btnSharedAutoArchive);
        sharedSpaceSummary = findViewById(R.id.sharedSpaceSummary);
        btnSharedSelectAll = findViewById(R.id.btnSharedSelectAll);
        sharedSpaceEmpty = findViewById(R.id.sharedSpaceEmpty);
        sharedItemList = findViewById(R.id.sharedItemList);
        btnSharedFeed = findViewById(R.id.btnSharedFeed);
        sharedFeedHint = findViewById(R.id.sharedFeedHint);
        sharedSubTabBar = findViewById(R.id.sharedSubTabBar);
        btnSharedSubWorkflow = findViewById(R.id.btnSharedSubWorkflow);
        btnSharedSubFiles = findViewById(R.id.btnSharedSubFiles);
        sharedWorkflowView = findViewById(R.id.sharedWorkflowView);
        sharedFilesView = findViewById(R.id.sharedFilesView);
        btnWfSetup = findViewById(R.id.btnWfSetup);
        btnWfImportDag = findViewById(R.id.btnWfImportDag);
        btnWfAutoSend = findViewById(R.id.btnWfAutoSend);
        workflowGoalCard = findViewById(R.id.workflowGoalCard);
        workflowGoalText = findViewById(R.id.workflowGoalText);
        workflowPlannerText = findViewById(R.id.workflowPlannerText);
        btnWfDispatchPlanner = findViewById(R.id.btnWfDispatchPlanner);
        btnWfDispatchReplan = findViewById(R.id.btnWfDispatchReplan);
        workflowStatusText = findViewById(R.id.workflowStatusText);
        workflowEmptyText = findViewById(R.id.workflowEmptyText);
        workflowNodeList = findViewById(R.id.workflowNodeList);

        if (btnRailShared != null) {
            btnRailShared.setOnClickListener(v -> {
                showingTaskTab = false;
                showingSharedTab = true;
                refreshTaskBoardVisibility();
                renderSharedSpace(true);
                drawerLayout.openDrawer(drawerContent);
            });
        }
        if (tabShared != null) {
            tabShared.setOnClickListener(v -> {
                showingTaskTab = false;
                showingSharedTab = true;
                refreshTaskBoardVisibility();
                renderSharedSpace(true);
            });
        }
        if (btnSharedWsPicker != null) btnSharedWsPicker.setOnClickListener(v -> showSharedWorkspaceSwitchDialog());
        if (btnSharedNewWs != null) btnSharedNewWs.setOnClickListener(v -> showNewSharedWorkspaceDialog());
        if (btnSharedImportWs != null) btnSharedImportWs.setOnClickListener(v -> startImportSharedArchivePicker());
        if (btnSharedExportWs != null) btnSharedExportWs.setOnClickListener(v -> startExportSharedArchivePicker());
        if (btnSharedDeleteWs != null) btnSharedDeleteWs.setOnClickListener(v -> confirmDeleteSharedWorkspace());
        if (btnSharedClearWs != null) btnSharedClearWs.setOnClickListener(v -> confirmClearSharedWorkspace());
        if (btnSharedClipboard != null) btnSharedClipboard.setOnClickListener(v -> saveClipboardToSharedSpace());
        if (btnSharedAddFiles != null) btnSharedAddFiles.setOnClickListener(v -> startAddFilesToSharedSpacePicker());
        if (btnSharedAutoArchive != null) {
            btnSharedAutoArchive.setOnClickListener(v -> setSharedAutoArchiveEnabled(!sharedAutoArchiveEnabled));
        }
        if (btnSharedSelectAll != null) btnSharedSelectAll.setOnClickListener(v -> toggleSelectAllSharedItems());
        if (btnSharedFeed != null) btnSharedFeed.setOnClickListener(v -> feedSelectedSharedItemsToCurrentAccount());
        if (btnSharedSubWorkflow != null) {
            btnSharedSubWorkflow.setOnClickListener(v -> {
                showingWorkflowSubTab = true;
                renderSharedSpace(true);
            });
        }
        if (btnSharedSubFiles != null) {
            btnSharedSubFiles.setOnClickListener(v -> {
                showingWorkflowSubTab = false;
                renderSharedSpace(true);
            });
        }
        if (btnWfSetup != null) btnWfSetup.setOnClickListener(v -> onWfSetupClick());
        if (btnWfImportDag != null) btnWfImportDag.setOnClickListener(v -> onWfImportDagClick());
        if (btnWfAutoSend != null) {
            btnWfAutoSend.setOnClickListener(v -> {
                workflowAutoSend = !workflowAutoSend;
                refreshWorkflowAutoSendButtonUi();
            });
        }
        if (btnWfDispatchPlanner != null) btnWfDispatchPlanner.setOnClickListener(v -> onWfDispatchPlannerClick());
        if (btnWfDispatchReplan != null) btnWfDispatchReplan.setOnClickListener(v -> onWfDispatchReplanClick());
        refreshWorkflowAutoSendButtonUi();
        initMergedPoolsUi();
    }

    private void setSharedSpaceEnabled(boolean enabled) {
        if (sharedSpaceEnabled == enabled) return;
        sharedSpaceEnabled = enabled;
        store.setSharedSpaceEnabled(enabled);
        if (!enabled) showingSharedTab = false;
        refreshTaskBoardVisibility();
        renderSharedSpace(false);
        refreshGlobalSettingsBadgeUi();
        toast(getString(enabled ? R.string.toast_shared_on : R.string.toast_shared_off));
    }

    private void setSharedAutoArchiveEnabled(boolean enabled) {
        if (sharedAutoArchiveEnabled == enabled) return;
        sharedAutoArchiveEnabled = enabled;
        store.setSharedSpaceAutoArchive(enabled);
        refreshSharedAutoArchiveButtonUi();
        toast(getString(enabled ? R.string.toast_shared_auto_on : R.string.toast_shared_auto_off));
    }

    private void applySharedSpaceThemeUi(Context tc, int textPrimary, int textMuted, int iconPrimary, int btnGrayText) {
        if (btnRailShared != null) {
            btnRailShared.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_rail_btn));
            btnRailShared.setImageTintList(ColorStateList.valueOf(iconPrimary));
        }
        if (btnSharedWsPicker != null) {
            btnSharedWsPicker.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_card));
            btnSharedWsPicker.setTextColor(textPrimary);
        }
        if (sharedBoundAccountsText != null) {
            sharedBoundAccountsText.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_card));
            sharedBoundAccountsText.setTextColor(textMuted);
        }
        for (TextView b : new TextView[]{btnSharedNewWs, btnSharedImportWs, btnSharedExportWs, btnSharedClearWs, btnSharedSelectAll}) {
            if (b != null) {
                b.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_editbtn));
                b.setTextColor(btnGrayText);
            }
        }
        for (TextView b : new TextView[]{btnSharedClipboard, btnSharedAddFiles}) {
            if (b != null) {
                b.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_card));
                b.setTextColor(textPrimary);
            }
        }
        if (sharedSpaceSummary != null) sharedSpaceSummary.setTextColor(textMuted);
        if (sharedSpaceEmpty != null) sharedSpaceEmpty.setTextColor(textMuted);
        if (sharedFeedHint != null) sharedFeedHint.setTextColor(textMuted);
        if (btnSharedFeed != null) {
            btnSharedFeed.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_blue_btn));
            btnSharedFeed.setTextColor(0xFFFFFFFF);
        }
        if (workflowGoalCard != null) {
            workflowGoalCard.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_card));
        }
        if (workflowGoalText != null) workflowGoalText.setTextColor(textPrimary);
        if (workflowPlannerText != null) workflowPlannerText.setTextColor(textMuted);
        if (workflowStatusText != null) workflowStatusText.setTextColor(textMuted);
        if (workflowEmptyText != null) workflowEmptyText.setTextColor(textMuted);
        for (TextView b : new TextView[]{btnWfSetup, btnWfImportDag}) {
            if (b != null) {
                b.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_card));
                b.setTextColor(textPrimary);
            }
        }
        if (btnWfDispatchPlanner != null) {
            btnWfDispatchPlanner.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_blue_btn));
            btnWfDispatchPlanner.setTextColor(0xFFFFFFFF);
        }
        if (btnWfDispatchReplan != null) {
            btnWfDispatchReplan.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_delbtn_ok));
            btnWfDispatchReplan.setTextColor(0xFFFFFFFF);
        }
        refreshSharedAutoArchiveButtonUi();
        refreshWorkflowAutoSendButtonUi();
        refreshSharedSubTabButtonsUi();
        applyMergedPoolsThemeUi(tc, textPrimary, textMuted, btnGrayText);
    }

    private void refreshSharedAutoArchiveButtonUi() {
        if (btnSharedAutoArchive == null) return;
        Context tc = themedContext();
        int grayText = ContextCompat.getColor(tc, R.color.btn_gray_text);
        btnSharedAutoArchive.setText(sharedAutoArchiveEnabled
                ? R.string.shared_auto_archive_on : R.string.shared_auto_archive_off);
        btnSharedAutoArchive.setBackground(ContextCompat.getDrawable(tc,
                sharedAutoArchiveEnabled ? R.drawable.bg_blue_btn : R.drawable.bg_editbtn));
        btnSharedAutoArchive.setTextColor(sharedAutoArchiveEnabled ? 0xFFFFFFFF : grayText);
    }

    private int countBoundActiveSharedItemsSafe() {
        if (sharedSpace == null || store == null) return 0;
        long curId = store.getCurrentId();
        if (curId <= 0L) return 0;
        String wsId = sharedSpace.getActiveWorkspaceId();
        if (wsId == null || !sharedSpace.isAccountBound(wsId, curId)) return 0;
        try {
            return sharedSpace.getManifest(wsId).items.size();
        } catch (IOException e) {
            return 0;
        }
    }

    private String formatBoundAccountsDisplay(List<Long> ids, List<String> fallbackNames) {
        List<String> out = new ArrayList<>(ids.size());
        for (int i = 0; i < ids.size(); i++) {
            long id = ids.get(i);
            Account live = store != null ? store.findById(id) : null;
            if (live != null && live.name != null && !live.name.trim().isEmpty()) {
                out.add(live.name.trim());
            } else if (fallbackNames != null && i < fallbackNames.size()
                    && fallbackNames.get(i) != null && !fallbackNames.get(i).trim().isEmpty()) {
                out.add(fallbackNames.get(i).trim());
            } else {
                out.add("Muse " + id);
            }
        }
        return TextUtils.join("、", out);
    }

    private void setViewEnabledVisual(View v, boolean enabled) {
        if (v == null) return;
        v.setEnabled(enabled);
        v.setAlpha(enabled ? 1.0f : 0.42f);
    }

    private Uri consumePendingSharedFeedUri() {
        Uri uri = pendingSharedFeedUri;
        long exp = pendingSharedFeedExpiresAt;
        pendingSharedFeedUri = null;
        pendingSharedFeedExpiresAt = 0L;
        if (uri != null && SystemClock.uptimeMillis() <= exp) return uri;
        return null;
    }

    private void renderSharedSpace(boolean forceList) {
        if (sharedSpace == null) return;
        if (!sharedSpaceEnabled) {
            if (railSharedBadge != null) railSharedBadge.setVisibility(View.GONE);
            if (tabShared != null) tabShared.setText(R.string.tab_shared);
            if (sharedItemList != null && sharedItemList.getChildCount() > 0) sharedItemList.removeAllViews();
            sharedListDirty = false;
            return;
        }
        try {
            String wsId = sharedSpace.getActiveWorkspaceId();
            if (wsId == null) {
                selectedSharedItemIds.clear();
                if (railSharedBadge != null) railSharedBadge.setVisibility(View.GONE);
                if (tabShared != null) tabShared.setText(R.string.tab_shared);
                if (btnSharedWsPicker != null) btnSharedWsPicker.setVisibility(View.GONE);
                if (sharedBoundAccountsText != null) sharedBoundAccountsText.setVisibility(View.GONE);
                if (sharedUnboundWarning != null) sharedUnboundWarning.setVisibility(View.GONE);
                if (sharedSpaceSummary != null) {
                    sharedSpaceSummary.setText(getString(R.string.shared_summary_fmt, 0, "0 B"));
                }
                if (sharedSpaceEmpty != null) {
                    sharedSpaceEmpty.setText(R.string.shared_no_projects_empty);
                    sharedSpaceEmpty.setVisibility(View.VISIBLE);
                }
                setViewEnabledVisual(btnSharedExportWs, false);
                setViewEnabledVisual(btnSharedDeleteWs, false);
                setViewEnabledVisual(btnSharedClearWs, false);
                setViewEnabledVisual(btnSharedSelectAll, false);
                setViewEnabledVisual(btnSharedClipboard, false);
                setViewEnabledVisual(btnSharedAddFiles, false);
                setViewEnabledVisual(btnSharedFeed, false);
                if (btnSharedFeed != null) btnSharedFeed.setText(R.string.shared_btn_feed);
                if (sharedItemList != null) sharedItemList.removeAllViews();
                refreshSharedAutoArchiveButtonUi();
                renderWorkflowSubView(null, false);
                sharedListDirty = false;
                return;
            }

            SharedSpaceStore.WorkspaceManifest manifest = sharedSpace.getManifest(wsId);
            SharedSpaceStore.WorkspaceInfo activeInfo = sharedSpace.getWorkspaceInfo(wsId);
            int count = manifest.items.size();
            long totalBytes = 0L;
            Set<String> existingIds = new HashSet<>();
            for (SharedSpaceStore.ArtifactItem it : manifest.items) {
                totalBytes += Math.max(0L, it.sizeBytes);
                existingIds.add(it.id);
            }
            selectedSharedItemIds.retainAll(existingIds);

            long curId = store != null ? store.getCurrentId() : -1L;
            Account curAcct = curId > 0L ? store.findById(curId) : null;
            String curName = curAcct != null ? curAcct.name : ("Muse " + curId);
            boolean curBound = curId > 0L && sharedSpace.isAccountBound(wsId, curId);

            if (btnSharedWsPicker != null) {
                btnSharedWsPicker.setVisibility(View.VISIBLE);
                btnSharedWsPicker.setText(manifest.workspaceName + " (" + count + ")  ▾");
            }
            if (sharedBoundAccountsText != null) {
                sharedBoundAccountsText.setVisibility(View.VISIBLE);
                sharedBoundAccountsText.setText(getString(R.string.shared_bound_accounts_fmt,
                        formatBoundAccountsDisplay(manifest.boundAccountIds, manifest.boundAccountNames)));
            }
            if (sharedUnboundWarning != null) {
                if (curId > 0L && !curBound) {
                    sharedUnboundWarning.setVisibility(View.VISIBLE);
                    sharedUnboundWarning.setText(getString(R.string.shared_unbound_warning_fmt, curName));
                } else {
                    sharedUnboundWarning.setVisibility(View.GONE);
                }
            }

            if (railSharedBadge != null) {
                if (count == 0) {
                    railSharedBadge.setVisibility(View.GONE);
                } else {
                    railSharedBadge.setVisibility(View.VISIBLE);
                    railSharedBadge.setText(count > 99 ? "99+" : String.valueOf(count));
                    GradientDrawable bg = new GradientDrawable();
                    bg.setShape(GradientDrawable.RECTANGLE);
                    bg.setCornerRadius(dp(8));
                    bg.setColor(0xFF16A34A);
                    railSharedBadge.setBackground(bg);
                }
            }
            if (tabShared != null) {
                tabShared.setText(count > 0
                        ? getString(R.string.tab_shared_count, count)
                        : getString(R.string.tab_shared));
            }
            if (sharedSpaceSummary != null) {
                sharedSpaceSummary.setText(getString(R.string.shared_summary_fmt, count, SharedSpaceStore.formatByteSize(totalBytes)));
            }
            if (sharedSpaceEmpty != null) {
                sharedSpaceEmpty.setText(R.string.shared_empty_hint);
                sharedSpaceEmpty.setVisibility(count == 0 ? View.VISIBLE : View.GONE);
            }

            setViewEnabledVisual(btnSharedExportWs, true);
            setViewEnabledVisual(btnSharedDeleteWs, true);
            setViewEnabledVisual(btnSharedClearWs, count > 0);
            setViewEnabledVisual(btnSharedSelectAll, count > 0);
            setViewEnabledVisual(btnSharedClipboard, curBound);
            setViewEnabledVisual(btnSharedAddFiles, curBound);
            setViewEnabledVisual(btnSharedFeed, count > 0 && curBound);
            if (btnSharedFeed != null) {
                btnSharedFeed.setText(selectedSharedItemIds.isEmpty()
                        ? getString(R.string.shared_btn_feed)
                        : getString(R.string.shared_btn_feed_selected, selectedSharedItemIds.size()));
            }
            refreshSharedAutoArchiveButtonUi();

            boolean visible = forceList
                    || (sharedSpaceEnabled && showingSharedTab
                    && drawerLayout != null && drawerLayout.isDrawerOpen(drawerContent));
            renderWorkflowSubView(activeInfo, visible);

            if (sharedItemList == null) return;
            if (!visible || showingWorkflowSubTab) {
                sharedListDirty = true;
                return;
            }
            sharedListDirty = false;
            sharedItemList.removeAllViews();
            Context tc = themedContext();
            int textPrimary = ContextCompat.getColor(tc, R.color.text_primary);
            int textMuted = ContextCompat.getColor(tc, R.color.text_muted);
            int grayText = ContextCompat.getColor(tc, R.color.btn_gray_text);

            for (SharedSpaceStore.ArtifactItem item : manifest.items) {
                LinearLayout card = new LinearLayout(tc);
                card.setOrientation(LinearLayout.HORIZONTAL);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_card));
                card.setPadding(dp(8), dp(7), dp(8), dp(7));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.bottomMargin = dp(6);
                card.setLayoutParams(lp);

                CheckBox cb = new CheckBox(tc);
                cb.setChecked(selectedSharedItemIds.contains(item.id));
                cb.setOnCheckedChangeListener((btn, checked) -> {
                    if (checked) selectedSharedItemIds.add(item.id);
                    else selectedSharedItemIds.remove(item.id);
                    renderSharedSpace(true);
                });
                card.addView(cb);

                LinearLayout info = new LinearLayout(tc);
                info.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                infoLp.setMarginStart(dp(4));
                infoLp.setMarginEnd(dp(4));
                info.setLayoutParams(infoLp);

                TextView tvName = new TextView(tc);
                tvName.setText("[" + item.kind.toUpperCase(Locale.ROOT) + "] " + item.fileName);
                tvName.setTextColor(textPrimary);
                tvName.setTextSize(12f);
                tvName.setTypeface(null, Typeface.BOLD);
                tvName.setMaxLines(1);
                tvName.setEllipsize(TextUtils.TruncateAt.END);
                info.addView(tvName);

                String from = item.sourceAccountName.isEmpty()
                        ? getString(R.string.shared_from_local) : item.sourceAccountName;
                TextView tvMeta = new TextView(tc);
                tvMeta.setText(from + " · " + SharedSpaceStore.formatByteSize(item.sizeBytes));
                tvMeta.setTextColor(textMuted);
                tvMeta.setTextSize(10.5f);
                tvMeta.setMaxLines(1);
                tvMeta.setEllipsize(TextUtils.TruncateAt.END);
                info.addView(tvMeta);

                if (!item.summary.isEmpty()) {
                    TextView tvSum = new TextView(tc);
                    tvSum.setText(item.summary);
                    tvSum.setTextColor(textMuted);
                    tvSum.setTextSize(10.5f);
                    tvSum.setMaxLines(1);
                    tvSum.setEllipsize(TextUtils.TruncateAt.END);
                    info.addView(tvSum);
                }
                card.addView(info);

                TextView btnDel = new TextView(tc);
                btnDel.setText("×");
                btnDel.setTextColor(grayText);
                btnDel.setTextSize(14f);
                btnDel.setGravity(Gravity.CENTER);
                btnDel.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_editbtn));
                btnDel.setPadding(dp(8), dp(3), dp(8), dp(3));
                btnDel.setOnClickListener(v -> {
                    try {
                        selectedSharedItemIds.remove(item.id);
                        sharedSpace.removeItem(wsId, item.id);
                        renderSharedSpace(true);
                    } catch (IOException ex) {
                        toast(getString(R.string.toast_shared_op_failed, ex.getMessage()));
                    }
                });
                card.addView(btnDel);

                sharedItemList.addView(card);
            }
        } catch (IOException e) {
            Log.w("MuseSharedSpace", "render failed: " + e.getMessage());
        }
    }

    private interface ProjectBindCallback {
        void onConfirmed(String projectName, List<Long> accountIds, Map<Long, String> accountNames);
    }

    /** 新建/导入项目弹窗：输入名称并手动勾选参与账号（默认全不选，至少 1 个，创建后永久锁定）。 */
    private void showProjectAccountBindDialog(int titleRes, String defaultName, ProjectBindCallback callback) {
        List<Account> accounts = store != null ? new ArrayList<>(store.all()) : new ArrayList<>();
        if (accounts.isEmpty()) {
            toast(getString(R.string.toast_shared_need_account_first));
            return;
        }
        Context tc = themedContext();
        int textPrimary = ContextCompat.getColor(tc, R.color.text_primary);
        int textMuted = ContextCompat.getColor(tc, R.color.text_muted);

        LinearLayout root = new LinearLayout(tc);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(10), dp(18), dp(6));

        EditText input = new EditText(tc);
        input.setHint(R.string.shared_ws_new_hint);
        if (defaultName != null && !defaultName.isEmpty()) {
            input.setText(defaultName);
            input.setSelection(defaultName.length());
        }
        input.setSingleLine(true);
        input.setTextColor(textPrimary);
        input.setHintTextColor(textMuted);
        root.addView(input);

        TextView hint = new TextView(tc);
        hint.setText(R.string.shared_pick_accounts_hint);
        hint.setTextColor(textMuted);
        hint.setTextSize(11.5f);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = dp(10);
        hintLp.bottomMargin = dp(6);
        hint.setLayoutParams(hintLp);
        root.addView(hint);

        ScrollView scroller = new ScrollView(tc);
        LinearLayout listBox = new LinearLayout(tc);
        listBox.setOrientation(LinearLayout.VERTICAL);
        List<CheckBox> boxes = new ArrayList<>(accounts.size());

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(titleRes)
                .setView(root)
                .setPositiveButton(R.string.gs_done, null)
                .setNegativeButton(R.string.btn_cancel, null)
                .create();

        Runnable updatePositiveState = () -> {
            Button ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (ok == null) return;
            boolean any = false;
            for (CheckBox cb : boxes) {
                if (cb.isChecked()) {
                    any = true;
                    break;
                }
            }
            ok.setEnabled(any);
        };

        for (Account a : accounts) {
            CheckBox cb = new CheckBox(tc);
            cb.setText(a.name);
            cb.setTextColor(textPrimary);
            cb.setChecked(false); // 强制手动勾选
            cb.setOnCheckedChangeListener((b, c) -> updatePositiveState.run());
            boxes.add(cb);
            listBox.addView(cb);
        }
        scroller.addView(listBox);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.min(dp(220), dp(46) * accounts.size()));
        scroller.setLayoutParams(scrollLp);
        root.addView(scroller);

        dialog.setOnShowListener(d -> {
            updatePositiveState.run();
            Button ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (ok != null) {
                ok.setOnClickListener(v -> {
                    List<Long> chosenIds = new ArrayList<>();
                    Map<Long, String> nameMap = new HashMap<>();
                    for (int i = 0; i < accounts.size(); i++) {
                        if (boxes.get(i).isChecked()) {
                            Account a = accounts.get(i);
                            chosenIds.add(a.id);
                            nameMap.put(a.id, a.name);
                        }
                    }
                    if (chosenIds.isEmpty()) {
                        toast(getString(R.string.toast_shared_select_at_least_one));
                        return;
                    }
                    String name = input.getText() != null ? input.getText().toString().trim() : "";
                    if (name.isEmpty()) name = defaultName != null && !defaultName.isEmpty() ? defaultName : SharedSpaceStore.DEFAULT_WORKSPACE_NAME_ZH;
                    dialog.dismiss();
                    callback.onConfirmed(name, chosenIds, nameMap);
                });
            }
        });
        dialog.show();
    }

    private void showSharedWorkspaceSwitchDialog() {
        if (sharedSpace == null) return;
        try {
            List<SharedSpaceStore.WorkspaceInfo> list = sharedSpace.listWorkspaces();
            if (list.isEmpty()) {
                showNewSharedWorkspaceDialog();
                return;
            }
            String[] labels = new String[list.size()];
            for (int i = 0; i < list.size(); i++) {
                SharedSpaceStore.WorkspaceInfo w = list.get(i);
                String bound = formatBoundAccountsDisplay(w.boundAccountIds, w.boundAccountNames);
                labels[i] = w.name + " (" + w.itemCount + ") · 🔒" + bound;
            }
            new AlertDialog.Builder(this)
                    .setTitle(R.string.shared_ws_switch_title)
                    .setItems(labels, (d, which) -> {
                        try {
                            sharedSpace.setActiveWorkspace(list.get(which).id);
                            selectedSharedItemIds.clear();
                            renderSharedSpace(true);
                        } catch (IOException ex) {
                            toast(getString(R.string.toast_shared_op_failed, ex.getMessage()));
                        }
                    })
                    .setPositiveButton(R.string.shared_btn_new, (d, w) -> showNewSharedWorkspaceDialog())
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show();
        } catch (IOException ex) {
            toast(getString(R.string.toast_shared_op_failed, ex.getMessage()));
        }
    }

    private void showNewSharedWorkspaceDialog() {
        if (sharedSpace == null) return;
        showProjectAccountBindDialog(R.string.shared_ws_new_title, SharedSpaceStore.DEFAULT_WORKSPACE_NAME_ZH,
                (name, ids, nameMap) -> {
                    try {
                        SharedSpaceStore.WorkspaceInfo created = sharedSpace.createWorkspace(name, ids, nameMap);
                        selectedSharedItemIds.clear();
                        renderSharedSpace(true);
                        toast(getString(R.string.toast_shared_ws_created, created.name));
                    } catch (Exception ex) {
                        toast(getString(R.string.toast_shared_op_failed, ex.getMessage()));
                    }
                });
    }

    private void confirmDeleteSharedWorkspace() {
        if (sharedSpace == null) return;
        String wsId = sharedSpace.getActiveWorkspaceId();
        if (wsId == null) return;
        try {
            SharedSpaceStore.WorkspaceManifest m = sharedSpace.getManifest(wsId);
            String wsName = m.workspaceName;
            new AlertDialog.Builder(this)
                    .setTitle(R.string.shared_delete_confirm_title)
                    .setMessage(getString(R.string.shared_delete_confirm_msg, wsName))
                    .setPositiveButton(R.string.shared_btn_delete, (d, w) -> {
                        try {
                            sharedSpace.deleteWorkspace(wsId);
                            selectedSharedItemIds.clear();
                            renderSharedSpace(true);
                            toast(getString(R.string.toast_shared_ws_deleted, wsName));
                        } catch (IOException ex) {
                            toast(getString(R.string.toast_shared_op_failed, ex.getMessage()));
                        }
                    })
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show();
        } catch (IOException ex) {
            toast(getString(R.string.toast_shared_op_failed, ex.getMessage()));
        }
    }

    private void confirmClearSharedWorkspace() {
        if (sharedSpace == null) return;
        String wsId = sharedSpace.getActiveWorkspaceId();
        if (wsId == null) return;
        try {
            SharedSpaceStore.WorkspaceManifest m = sharedSpace.getManifest(wsId);
            if (m.items.isEmpty()) return;
            new AlertDialog.Builder(this)
                    .setTitle(R.string.shared_clear_confirm_title)
                    .setMessage(getString(R.string.shared_clear_confirm_msg, m.workspaceName))
                    .setPositiveButton(R.string.shared_btn_clear, (d, w) -> {
                        try {
                            sharedSpace.clearWorkspace(wsId);
                            selectedSharedItemIds.clear();
                            renderSharedSpace(true);
                            toast(getString(R.string.toast_shared_ws_cleared));
                        } catch (IOException ex) {
                            toast(getString(R.string.toast_shared_op_failed, ex.getMessage()));
                        }
                    })
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show();
        } catch (IOException ex) {
            toast(getString(R.string.toast_shared_op_failed, ex.getMessage()));
        }
    }

    private String requireBoundActiveWorkspaceForCurrentAccount() {
        if (sharedSpace == null) return null;
        String wsId = sharedSpace.getActiveWorkspaceId();
        if (wsId == null) {
            toast(getString(R.string.toast_shared_need_project_first));
            return null;
        }
        long curId = store != null ? store.getCurrentId() : -1L;
        if (curId <= 0L) {
            toast(getString(R.string.toast_shared_need_account_first));
            return null;
        }
        if (!sharedSpace.isAccountBound(wsId, curId)) {
            String wsName = wsId;
            try { wsName = sharedSpace.getManifest(wsId).workspaceName; } catch (IOException ignored) {}
            toast(getString(R.string.toast_shared_account_not_bound, wsName));
            return null;
        }
        return wsId;
    }

    private void saveClipboardToSharedSpace() {
        String wsId = requireBoundActiveWorkspaceForCurrentAccount();
        if (wsId == null) return;
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        String text = null;
        if (cm != null && cm.hasPrimaryClip()) {
            ClipData clip = cm.getPrimaryClip();
            if (clip != null && clip.getItemCount() > 0) {
                CharSequence cs = clip.getItemAt(0).coerceToText(this);
                if (cs != null) text = cs.toString();
            }
        }
        if (text == null || text.trim().isEmpty()) {
            toast(getString(R.string.toast_shared_clipboard_empty));
            return;
        }
        try {
            long curId = store.getCurrentId();
            Account cur = store.findById(curId);
            SharedSpaceStore.ArtifactItem saved = sharedSpace.addNoteText(
                    wsId, text, curId, null, cur != null ? cur.name : "");
            renderSharedSpace(true);
            toast(getString(R.string.toast_shared_note_saved, saved.fileName));
        } catch (Exception ex) {
            toast(getString(R.string.toast_shared_op_failed, ex.getMessage()));
        }
    }

    private void startAddFilesToSharedSpacePicker() {
        if (requireBoundActiveWorkspaceForCurrentAccount() == null) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(intent, REQ_SHARED_ADD_FILES);
        } catch (Exception ex) {
            toast(getString(R.string.toast_no_filechooser));
        }
    }

    private void handleSharedAddFilesResult(Intent data) {
        String wsId = requireBoundActiveWorkspaceForCurrentAccount();
        if (wsId == null) return;
        List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null && clip.getItemCount() > 0) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) return;

        long curId = store.getCurrentId();
        Account cur = store.findById(curId);
        String curName = cur != null ? cur.name : "";
        downloadExecutor.execute(() -> {
            int added = 0;
            try {
                for (Uri u : uris) {
                    String name = queryDisplayName(u);
                    try (InputStream in = getContentResolver().openInputStream(u)) {
                        if (in != null) {
                            sharedSpace.addFromStream(wsId, in, name, curId, curName, null);
                            added++;
                        }
                    }
                }
                int finalAdded = added;
                runOnUiThread(() -> {
                    renderSharedSpace(true);
                    if (finalAdded > 0) toast(getString(R.string.toast_shared_files_added, finalAdded));
                });
            } catch (Exception ex) {
                runOnUiThread(() -> toast(getString(R.string.toast_shared_op_failed, ex.getMessage())));
            }
        });
    }

    private void startExportSharedArchivePicker() {
        if (sharedSpace == null) return;
        String wsId = sharedSpace.getActiveWorkspaceId();
        if (wsId == null) {
            toast(getString(R.string.toast_shared_need_project_first));
            return;
        }
        try {
            SharedSpaceStore.WorkspaceManifest m = sharedSpace.getManifest(wsId);
            String name = SharedSpaceStore.sanitizeDisplayFileName(m.workspaceName, "workspace") + ".musespace.zip";
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/zip");
            intent.putExtra(Intent.EXTRA_TITLE, name);
            startActivityForResult(intent, REQ_SHARED_EXPORT_ZIP);
        } catch (Exception ex) {
            toast(getString(R.string.toast_shared_op_failed, ex.getMessage()));
        }
    }

    private void handleSharedExportResult(Uri destUri) {
        if (sharedSpace == null) return;
        String wsId = sharedSpace.getActiveWorkspaceId();
        if (wsId == null) return;
        downloadExecutor.execute(() -> {
            try {
                try (OutputStream out = getContentResolver().openOutputStream(destUri)) {
                    if (out == null) throw new IOException("Unable to open output stream");
                    sharedSpace.exportWorkspaceArchive(wsId, out);
                }
                runOnUiThread(() -> toast(getString(R.string.toast_shared_exported)));
            } catch (Exception ex) {
                runOnUiThread(() -> toast(getString(R.string.toast_shared_op_failed, ex.getMessage())));
            }
        });
    }

    private void startImportSharedArchivePicker() {
        if (store == null || store.all().isEmpty()) {
            toast(getString(R.string.toast_shared_need_account_first));
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, REQ_SHARED_IMPORT_ZIP);
        } catch (Exception ex) {
            toast(getString(R.string.toast_no_filechooser));
        }
    }

    private void handleSharedImportResult(Uri srcUri) {
        if (sharedSpace == null) return;
        String rawName = queryDisplayName(srcUri);
        String defaultName = rawName.replaceAll("(?i)\\.musespace\\.zip$", "").replaceAll("(?i)\\.zip$", "");
        showProjectAccountBindDialog(R.string.shared_import_bind_title, defaultName,
                (projectName, chosenIds, nameMap) -> downloadExecutor.execute(() -> {
                    try (InputStream in = getContentResolver().openInputStream(srcUri)) {
                        if (in == null) throw new IOException("Unable to open archive");
                        SharedSpaceStore.WorkspaceInfo imported = sharedSpace.importWorkspaceArchive(
                                in, chosenIds, nameMap, projectName);
                        runOnUiThread(() -> {
                            selectedSharedItemIds.clear();
                            renderSharedSpace(true);
                            toast(getString(R.string.toast_shared_imported, imported.name, imported.itemCount));
                        });
                    } catch (Exception ex) {
                        runOnUiThread(() -> toast(getString(R.string.toast_shared_op_failed, ex.getMessage())));
                    }
                }));
    }

    private void toggleSelectAllSharedItems() {
        if (sharedSpace == null) return;
        String wsId = sharedSpace.getActiveWorkspaceId();
        if (wsId == null) return;
        try {
            List<SharedSpaceStore.ArtifactItem> items = sharedSpace.getManifest(wsId).items;
            if (items.isEmpty()) return;
            if (selectedSharedItemIds.size() == items.size()) {
                selectedSharedItemIds.clear();
            } else {
                for (SharedSpaceStore.ArtifactItem it : items) selectedSharedItemIds.add(it.id);
            }
            renderSharedSpace(true);
        } catch (IOException ignored) {
        }
    }

    private void feedSelectedSharedItemsToCurrentAccount() {
        String wsId = requireBoundActiveWorkspaceForCurrentAccount();
        if (wsId == null) return;
        long curId = store.getCurrentId();
        List<String> picked = selectedSharedItemIds.isEmpty() ? null : new ArrayList<>(selectedSharedItemIds);
        boolean chinese = LocaleHelper.LANG_ZH.equals(LocaleHelper.resolveEffectiveLanguage(store != null ? store.getLanguage() : LocaleHelper.LANG_SYSTEM, Locale.getDefault().toLanguageTag()));
        downloadExecutor.execute(() -> {
            try {
                SharedSpaceStore.FeedPayload payload = sharedSpace.prepareFeedPayload(wsId, curId, picked, chinese);
                Uri contentUri = FileProvider.getUriForFile(
                        MainActivity.this, BuildConfig.APPLICATION_ID + ".fileprovider", payload.file);
                runOnUiThread(() -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("Muse Handoff", payload.handoffPrompt));
                    }
                    pendingSharedFeedUri = contentUri;
                    pendingSharedFeedExpiresAt = SystemClock.uptimeMillis() + SHARED_FEED_ARM_MS;
                    if (drawerLayout != null && drawerLayout.isDrawerOpen(drawerContent)) {
                        drawerLayout.closeDrawer(drawerContent);
                    }
                    if (currentWebView != null) {
                        currentWebView.evaluateJavascript(
                                "(function(){var a=document.querySelectorAll('input[type=file]');"
                                        + "if(a&&a.length){a[a.length-1].click();return '1';}return '0';})()",
                                null);
                    }
                    toast(getString(R.string.toast_shared_feed_armed, payload.displayFileName));
                });
            } catch (Exception ex) {
                runOnUiThread(() -> toast(getString(R.string.toast_shared_op_failed, ex.getMessage())));
            }
        });
    }

    private void showSharedSpacePickerForUpload(WebChromeClient.FileChooserParams params) {
        if (sharedSpace == null || store == null) {
            cancelPendingFileCallback();
            return;
        }
        long curId = store.getCurrentId();
        String wsId = sharedSpace.getActiveWorkspaceId();
        if (wsId == null || !sharedSpace.isAccountBound(wsId, curId)) {
            launchSystemFilePicker(params);
            return;
        }
        try {
            List<SharedSpaceStore.ArtifactItem> items = sharedSpace.getManifest(wsId).items;
            if (items.isEmpty()) {
                launchSystemFilePicker(params);
                return;
            }
            String[] labels = new String[items.size()];
            boolean[] checked = new boolean[items.size()];
            for (int i = 0; i < items.size(); i++) {
                SharedSpaceStore.ArtifactItem it = items.get(i);
                labels[i] = "[" + it.kind.toUpperCase(Locale.ROOT) + "] " + it.fileName
                        + " (" + SharedSpaceStore.formatByteSize(it.sizeBytes) + ")";
                checked[i] = (i == 0);
            }
            boolean chinese = LocaleHelper.LANG_ZH.equals(LocaleHelper.resolveEffectiveLanguage(store.getLanguage(), Locale.getDefault().toLanguageTag()));
            new AlertDialog.Builder(this)
                    .setTitle(R.string.shared_pick_items_title)
                    .setMultiChoiceItems(labels, checked, (d, which, isChecked) -> checked[which] = isChecked)
                    .setPositiveButton(R.string.shared_pick_items_ok, (d, w) -> {
                        List<String> chosenIds = new ArrayList<>();
                        for (int i = 0; i < checked.length; i++) {
                            if (checked[i]) chosenIds.add(items.get(i).id);
                        }
                        if (chosenIds.isEmpty()) {
                            cancelPendingFileCallback();
                            return;
                        }
                        downloadExecutor.execute(() -> {
                            try {
                                SharedSpaceStore.FeedPayload payload = sharedSpace.prepareFeedPayload(wsId, curId, chosenIds, chinese);
                                Uri uri = FileProvider.getUriForFile(
                                        MainActivity.this, BuildConfig.APPLICATION_ID + ".fileprovider", payload.file);
                                runOnUiThread(() -> {
                                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                                    if (cm != null) {
                                        cm.setPrimaryClip(ClipData.newPlainText("Muse Handoff", payload.handoffPrompt));
                                    }
                                    ValueCallback<Uri[]> cb = fileCallback;
                                    fileCallback = null;
                                    if (cb != null) cb.onReceiveValue(new Uri[]{uri});
                                    toast(getString(R.string.toast_shared_feed_done));
                                });
                            } catch (Exception ex) {
                                runOnUiThread(() -> {
                                    cancelPendingFileCallback();
                                    toast(getString(R.string.toast_shared_op_failed, ex.getMessage()));
                                });
                            }
                        });
                    })
                    .setNegativeButton(R.string.btn_cancel, (d, w) -> cancelPendingFileCallback())
                    .setOnCancelListener(d -> cancelPendingFileCallback())
                    .show();
        } catch (IOException ex) {
            cancelPendingFileCallback();
            toast(getString(R.string.toast_shared_op_failed, ex.getMessage()));
        }
    }

    private void maybeAutoArchiveDownloadToSharedSpace(MediaDownloadHelper.SavedMedia saved) {
        if (!sharedAutoArchiveEnabled || sharedSpace == null || store == null || saved == null || saved.uri == null) return;
        long curId = store.getCurrentId();
        String wsId = sharedSpace.getActiveWorkspaceId();
        if (curId <= 0L || wsId == null || !sharedSpace.isAccountBound(wsId, curId)) return;
        Account cur = store.findById(curId);
        String curName = cur != null ? cur.name : "";
        String fileName = saved.destination != null ? saved.destination.fileName : "download.bin";
        downloadExecutor.execute(() -> {
            try (InputStream in = getContentResolver().openInputStream(saved.uri)) {
                if (in == null) return;
                SharedSpaceStore.ArtifactItem added = sharedSpace.addFromStream(
                        wsId, in, fileName, curId, curName, null);
                runOnUiThread(() -> {
                    renderSharedSpace(false);
                    toast(getString(R.string.toast_shared_archived, added.fileName));
                });
            } catch (Exception ex) {
                Log.w("MuseSharedSpace", "auto-archive failed: " + ex.getMessage());
            }
        });
    }

    // ---------- 多账号联合工作流（DAG 编排 + WebView 提示词注入/抽取） ----------

    private interface TextCallback {
        void onText(String text);
    }

    private interface AccountIdCallback {
        void onPicked(long accountId);
    }

    private boolean isEffectiveChinese() {
        return LocaleHelper.LANG_ZH.equals(LocaleHelper.resolveEffectiveLanguage(
                store != null ? store.getLanguage() : LocaleHelper.LANG_SYSTEM,
                Locale.getDefault().toLanguageTag()));
    }

    private void refreshSharedSubTabButtonsUi() {
        if (btnSharedSubWorkflow == null || btnSharedSubFiles == null) return;
        Context tc = themedContext();
        int grayText = ContextCompat.getColor(tc, R.color.btn_gray_text);
        btnSharedSubWorkflow.setBackground(ContextCompat.getDrawable(tc,
                showingWorkflowSubTab ? R.drawable.bg_blue_btn : R.drawable.bg_editbtn));
        btnSharedSubWorkflow.setTextColor(showingWorkflowSubTab ? 0xFFFFFFFF : grayText);
        btnSharedSubFiles.setBackground(ContextCompat.getDrawable(tc,
                !showingWorkflowSubTab ? R.drawable.bg_blue_btn : R.drawable.bg_editbtn));
        btnSharedSubFiles.setTextColor(!showingWorkflowSubTab ? 0xFFFFFFFF : grayText);
    }

    private void refreshWorkflowAutoSendButtonUi() {
        if (btnWfAutoSend == null) return;
        Context tc = themedContext();
        int grayText = ContextCompat.getColor(tc, R.color.btn_gray_text);
        btnWfAutoSend.setText(workflowAutoSend ? R.string.wf_auto_send_on : R.string.wf_auto_send_off);
        btnWfAutoSend.setBackground(ContextCompat.getDrawable(tc,
                workflowAutoSend ? R.drawable.bg_blue_btn : R.drawable.bg_editbtn));
        btnWfAutoSend.setTextColor(workflowAutoSend ? 0xFFFFFFFF : grayText);
    }

    private String resolveAccountDisplayName(long accountId, SharedSpaceStore.WorkspaceInfo wsInfo) {
        Account live = store != null ? store.findById(accountId) : null;
        if (live != null && live.name != null && !live.name.trim().isEmpty()) {
            return live.name.trim();
        }
        if (wsInfo != null) {
            for (int i = 0; i < wsInfo.boundAccountIds.size(); i++) {
                if (wsInfo.boundAccountIds.get(i) == accountId && i < wsInfo.boundAccountNames.size()) {
                    String n = wsInfo.boundAccountNames.get(i);
                    if (n != null && !n.trim().isEmpty()) return n.trim();
                }
            }
        }
        return "Muse " + accountId;
    }

    private void renderWorkflowSubView(SharedSpaceStore.WorkspaceInfo activeInfo, boolean drawerVisible) {
        if (sharedSubTabBar == null || sharedWorkflowView == null || sharedFilesView == null) return;
        if (activeInfo == null || workflowEngine == null) {
            sharedSubTabBar.setVisibility(View.GONE);
            sharedWorkflowView.setVisibility(View.GONE);
            sharedFilesView.setVisibility(View.VISIBLE);
            if (workflowNodeList != null) workflowNodeList.removeAllViews();
            return;
        }

        sharedSubTabBar.setVisibility(View.VISIBLE);
        refreshSharedSubTabButtonsUi();
        sharedWorkflowView.setVisibility(showingWorkflowSubTab ? View.VISIBLE : View.GONE);
        sharedFilesView.setVisibility(showingWorkflowSubTab ? View.GONE : View.VISIBLE);

        if (!showingWorkflowSubTab || !drawerVisible) return;

        workflowEngine.recoverExpiredLeases(activeInfo.id);
        WorkflowEngine.WorkflowState state = workflowEngine.getWorkflow(activeInfo.id);
        if (workflowNodeList != null) workflowNodeList.removeAllViews();

        if (state == null) {
            if (workflowGoalCard != null) workflowGoalCard.setVisibility(View.GONE);
            if (workflowStatusText != null) workflowStatusText.setVisibility(View.GONE);
            if (btnWfImportDag != null) {
                btnWfImportDag.setText(R.string.wf_btn_import_dag);
                setViewEnabledVisual(btnWfImportDag, false);
            }
            if (workflowEmptyText != null) {
                workflowEmptyText.setText(R.string.wf_empty_init_hint);
                workflowEmptyText.setVisibility(View.VISIBLE);
            }
            return;
        }

        String plannerName = resolveAccountDisplayName(state.plannerAccountId, activeInfo);
        if (workflowGoalCard != null) workflowGoalCard.setVisibility(View.VISIBLE);
        if (workflowGoalText != null) workflowGoalText.setText(state.goal);
        if (workflowPlannerText != null) {
            workflowPlannerText.setText(getString(R.string.wf_planner_label_fmt, plannerName, state.graphVersion));
        }

        boolean hasNodes = !state.nodes.isEmpty();
        boolean hasReplan = state.pendingReplanReason != null && !state.pendingReplanReason.trim().isEmpty();
        if (btnWfImportDag != null) {
            setViewEnabledVisual(btnWfImportDag, true);
            btnWfImportDag.setText(hasReplan ? R.string.wf_btn_patch_dag : R.string.wf_btn_import_dag);
        }
        if (btnWfDispatchPlanner != null) {
            btnWfDispatchPlanner.setVisibility(!hasNodes ? View.VISIBLE : View.GONE);
        }
        if (btnWfDispatchReplan != null) {
            btnWfDispatchReplan.setVisibility(hasReplan ? View.VISIBLE : View.GONE);
        }

        if (!hasNodes) {
            if (workflowStatusText != null) workflowStatusText.setVisibility(View.GONE);
            if (workflowEmptyText != null) {
                workflowEmptyText.setText(R.string.wf_empty_dag_hint);
                workflowEmptyText.setVisibility(View.VISIBLE);
            }
            return;
        }

        int ready = 0, running = 0, verifying = 0, committed = 0;
        for (WorkflowEngine.WorkflowNode n : state.nodes) {
            if (WorkflowEngine.STATUS_READY.equals(n.status) || WorkflowEngine.STATUS_REWORK.equals(n.status)) ready++;
            else if (WorkflowEngine.STATUS_RUNNING.equals(n.status)) running++;
            else if (WorkflowEngine.STATUS_VERIFYING.equals(n.status)) verifying++;
            else if (WorkflowEngine.STATUS_COMMITTED.equals(n.status)) committed++;
        }
        if (workflowStatusText != null) {
            workflowStatusText.setText(getString(R.string.wf_summary_fmt, ready, running, verifying, committed, state.nodes.size()));
            workflowStatusText.setVisibility(View.VISIBLE);
        }
        if (workflowEmptyText != null) workflowEmptyText.setVisibility(View.GONE);
        if (workflowNodeList == null) return;

        Context tc = themedContext();
        for (WorkflowEngine.WorkflowNode node : state.nodes) {
            workflowNodeList.addView(makeWorkflowNodeCard(tc, activeInfo, node));
        }
    }

    private int workflowStatusColor(String status) {
        if (WorkflowEngine.STATUS_READY.equals(status) || WorkflowEngine.STATUS_RUNNING.equals(status)) return 0xFF2563EB;
        if (WorkflowEngine.STATUS_VERIFYING.equals(status)) return 0xFF7C3AED;
        if (WorkflowEngine.STATUS_REWORK.equals(status)) return 0xFFD97706;
        if (WorkflowEngine.STATUS_COMMITTED.equals(status)) return 0xFF16A34A;
        if (WorkflowEngine.STATUS_FAILED.equals(status)) return 0xFFDC2626;
        return 0xFF6B7280;
    }

    private GradientDrawable makePillDrawable(int bgColor, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.RECTANGLE);
        gd.setCornerRadius(dp(radiusDp));
        gd.setColor(bgColor);
        return gd;
    }

    private View makeWorkflowNodeCard(Context tc, SharedSpaceStore.WorkspaceInfo wsInfo, WorkflowEngine.WorkflowNode node) {
        int textPrimary = ContextCompat.getColor(tc, R.color.text_primary);
        int textMuted = ContextCompat.getColor(tc, R.color.text_muted);
        int grayText = ContextCompat.getColor(tc, R.color.btn_gray_text);

        LinearLayout card = new LinearLayout(tc);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_card));
        card.setPadding(dp(9), dp(8), dp(9), dp(8));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.bottomMargin = dp(7);
        card.setLayoutParams(cardLp);

        LinearLayout topRow = new LinearLayout(tc);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView badge = new TextView(tc);
        badge.setText(node.status);
        badge.setTextColor(0xFFFFFFFF);
        badge.setTextSize(9f);
        badge.setTypeface(null, Typeface.BOLD);
        badge.setPadding(dp(5), dp(1), dp(5), dp(1));
        badge.setBackground(makePillDrawable(workflowStatusColor(node.status), 5));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeLp.setMarginEnd(dp(6));
        badge.setLayoutParams(badgeLp);
        topRow.addView(badge);

        TextView title = new TextView(tc);
        title.setText(node.nodeId + " · " + node.title);
        title.setTextColor(textPrimary);
        title.setTextSize(12f);
        title.setTypeface(null, Typeface.BOLD);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        title.setLayoutParams(titleLp);
        topRow.addView(title);
        card.addView(topRow);

        List<String> metaParts = new ArrayList<>();
        if (!node.deps.isEmpty()) {
            metaParts.add(getString(R.string.wf_node_deps_fmt, TextUtils.join(",", node.deps)));
        }
        if (!node.requiredCaps.isEmpty()) {
            metaParts.add(getString(R.string.wf_node_caps_fmt, TextUtils.join(",", node.requiredCaps)));
        }
        if (node.criticRequired) metaParts.add("Critic");
        if (!metaParts.isEmpty()) {
            TextView tvMeta = new TextView(tc);
            tvMeta.setText(TextUtils.join(" · ", metaParts));
            tvMeta.setTextColor(textMuted);
            tvMeta.setTextSize(10f);
            LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mLp.topMargin = dp(3);
            tvMeta.setLayoutParams(mLp);
            card.addView(tvMeta);
        }

        if (node.reworkFeedback != null && !node.reworkFeedback.trim().isEmpty()) {
            TextView tvWarn = new TextView(tc);
            tvWarn.setText("⚠ " + node.reworkFeedback);
            tvWarn.setTextColor(0xFFD97706);
            tvWarn.setTextSize(10.5f);
            LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            wLp.topMargin = dp(3);
            tvWarn.setLayoutParams(wLp);
            card.addView(tvWarn);
        }

        if (WorkflowEngine.STATUS_COMMITTED.equals(node.status)) {
            TextView tvDone = new TextView(tc);
            tvDone.setText(getString(R.string.wf_node_committed_fmt, node.artifactItemIds.size()));
            tvDone.setTextColor(0xFF16A34A);
            tvDone.setTextSize(10.5f);
            tvDone.setTypeface(null, Typeface.BOLD);
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dLp.topMargin = dp(4);
            tvDone.setLayoutParams(dLp);
            card.addView(tvDone);
            if (node.outputSummary != null && !node.outputSummary.trim().isEmpty()) {
                TextView tvSum = new TextView(tc);
                tvSum.setText(node.outputSummary);
                tvSum.setTextColor(textMuted);
                tvSum.setTextSize(10.5f);
                tvSum.setMaxLines(2);
                tvSum.setEllipsize(TextUtils.TruncateAt.END);
                card.addView(tvSum);
            }
        } else if (WorkflowEngine.STATUS_READY.equals(node.status) || WorkflowEngine.STATUS_REWORK.equals(node.status)) {
            try {
                WorkflowEngine.AccountRecommendation rec = workflowEngine.recommendAccountForNode(wsInfo.id, node.nodeId, false);
                String recName = resolveAccountDisplayName(rec.accountId, wsInfo);
                LinearLayout row = new LinearLayout(tc);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rLp.topMargin = dp(6);
                row.setLayoutParams(rLp);

                TextView btnGo = new TextView(tc);
                btnGo.setText(getString(R.string.wf_btn_dispatch_fmt, recName));
                btnGo.setTextColor(0xFFFFFFFF);
                btnGo.setTextSize(11f);
                btnGo.setTypeface(null, Typeface.BOLD);
                btnGo.setGravity(Gravity.CENTER);
                btnGo.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_blue_btn));
                btnGo.setPadding(dp(8), dp(6), dp(8), dp(6));
                LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                gLp.setMarginEnd(dp(5));
                btnGo.setLayoutParams(gLp);
                btnGo.setOnClickListener(v -> dispatchWorkflowNode(wsInfo.id, node.nodeId, rec.accountId));
                row.addView(btnGo);

                TextView btnPick = new TextView(tc);
                btnPick.setText(R.string.wf_btn_pick_acct);
                btnPick.setTextColor(grayText);
                btnPick.setTextSize(10.5f);
                btnPick.setTypeface(null, Typeface.BOLD);
                btnPick.setGravity(Gravity.CENTER);
                btnPick.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_editbtn));
                btnPick.setPadding(dp(9), dp(6), dp(9), dp(6));
                btnPick.setOnClickListener(v -> showPickBoundAccountDialog(wsInfo, 0L,
                        chosenId -> dispatchWorkflowNode(wsInfo.id, node.nodeId, chosenId)));
                row.addView(btnPick);
                card.addView(row);
            } catch (IOException ignored) {
            }
        } else if (WorkflowEngine.STATUS_RUNNING.equals(node.status)) {
            String workerName = resolveAccountDisplayName(node.assignedAccountId, wsInfo);
            TextView tvRun = new TextView(tc);
            tvRun.setText("▶ " + workerName + " (Attempt #" + node.attempt + ")");
            tvRun.setTextColor(0xFF2563EB);
            tvRun.setTextSize(10.5f);
            tvRun.setTypeface(null, Typeface.BOLD);
            LinearLayout.LayoutParams runLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            runLp.topMargin = dp(4);
            tvRun.setLayoutParams(runLp);
            card.addView(tvRun);

            LinearLayout row = new LinearLayout(tc);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rLp.topMargin = dp(6);
            row.setLayoutParams(rLp);

            TextView btnSubmit = new TextView(tc);
            btnSubmit.setText(R.string.wf_btn_submit_l1);
            btnSubmit.setTextColor(0xFFFFFFFF);
            btnSubmit.setTextSize(11f);
            btnSubmit.setTypeface(null, Typeface.BOLD);
            btnSubmit.setGravity(Gravity.CENTER);
            btnSubmit.setBackground(makePillDrawable(0xFF16A34A, 8));
            btnSubmit.setPadding(dp(8), dp(6), dp(8), dp(6));
            LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            sLp.setMarginEnd(dp(5));
            btnSubmit.setLayoutParams(sLp);
            btnSubmit.setOnClickListener(v -> submitWorkflowNode(wsInfo, node));
            row.addView(btnSubmit);

            TextView btnTrip = new TextView(tc);
            btnTrip.setText(R.string.wf_btn_trip_cap);
            btnTrip.setTextColor(0xFFFFFFFF);
            btnTrip.setTextSize(10.5f);
            btnTrip.setTypeface(null, Typeface.BOLD);
            btnTrip.setGravity(Gravity.CENTER);
            btnTrip.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_delbtn_ok));
            btnTrip.setPadding(dp(8), dp(6), dp(8), dp(6));
            btnTrip.setOnClickListener(v -> tripWorkflowCapability(wsInfo, node));
            row.addView(btnTrip);
            card.addView(row);
        } else if (WorkflowEngine.STATUS_VERIFYING.equals(node.status)) {
            try {
                WorkflowEngine.AccountRecommendation recCritic = workflowEngine.recommendAccountForNode(wsInfo.id, node.nodeId, true);
                String criticName = resolveAccountDisplayName(recCritic.accountId, wsInfo);
                LinearLayout row = new LinearLayout(tc);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rLp.topMargin = dp(6);
                row.setLayoutParams(rLp);

                TextView btnCritic = new TextView(tc);
                btnCritic.setText(getString(R.string.wf_btn_dispatch_critic_fmt, criticName));
                btnCritic.setTextColor(0xFFFFFFFF);
                btnCritic.setTextSize(11f);
                btnCritic.setTypeface(null, Typeface.BOLD);
                btnCritic.setGravity(Gravity.CENTER);
                btnCritic.setBackground(makePillDrawable(0xFF7C3AED, 8));
                btnCritic.setPadding(dp(8), dp(6), dp(8), dp(6));
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                cLp.setMarginEnd(dp(5));
                btnCritic.setLayoutParams(cLp);
                btnCritic.setOnClickListener(v -> dispatchWorkflowCritic(wsInfo.id, node.nodeId, recCritic.accountId));
                row.addView(btnCritic);

                TextView btnVerdict = new TextView(tc);
                btnVerdict.setText(R.string.wf_btn_submit_critic);
                btnVerdict.setTextColor(0xFFFFFFFF);
                btnVerdict.setTextSize(10.5f);
                btnVerdict.setTypeface(null, Typeface.BOLD);
                btnVerdict.setGravity(Gravity.CENTER);
                btnVerdict.setBackground(makePillDrawable(0xFF16A34A, 8));
                btnVerdict.setPadding(dp(9), dp(6), dp(9), dp(6));
                btnVerdict.setOnClickListener(v -> submitWorkflowCriticVerdict(wsInfo, node));
                row.addView(btnVerdict);
                card.addView(row);
            } catch (IOException ignored) {
            }
        }
        return card;
    }

    private void onWfSetupClick() {
        if (sharedSpace == null || workflowEngine == null) return;
        String wsId = sharedSpace.getActiveWorkspaceId();
        if (wsId == null) {
            toast(getString(R.string.toast_shared_need_project_first));
            return;
        }
        try {
            SharedSpaceStore.WorkspaceInfo wsInfo = sharedSpace.getWorkspaceInfo(wsId);
            if (wsInfo == null) return;
            WorkflowEngine.WorkflowState existing = workflowEngine.getWorkflow(wsId);
            showWorkflowSetupDialog(wsInfo, existing);
        } catch (IOException ex) {
            toast(getString(R.string.toast_wf_error_fmt, ex.getMessage()));
        }
    }

    private void showWorkflowSetupDialog(SharedSpaceStore.WorkspaceInfo wsInfo, WorkflowEngine.WorkflowState existing) {
        Context tc = themedContext();
        int textPrimary = ContextCompat.getColor(tc, R.color.text_primary);
        int textMuted = ContextCompat.getColor(tc, R.color.text_muted);

        ScrollView scroller = new ScrollView(tc);
        LinearLayout root = new LinearLayout(tc);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(10), dp(18), dp(8));

        TextView goalLabel = new TextView(tc);
        goalLabel.setText(R.string.wf_goal_label);
        goalLabel.setTextColor(textPrimary);
        goalLabel.setTextSize(12.5f);
        goalLabel.setTypeface(null, Typeface.BOLD);
        root.addView(goalLabel);

        EditText goalInput = new EditText(tc);
        goalInput.setHint(R.string.wf_goal_hint);
        goalInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        goalInput.setMinLines(2);
        goalInput.setMaxLines(4);
        goalInput.setTextColor(textPrimary);
        goalInput.setHintTextColor(textMuted);
        if (existing != null && existing.goal != null) {
            goalInput.setText(existing.goal);
            goalInput.setSelection(existing.goal.length());
        }
        root.addView(goalInput);

        TextView plannerLabel = new TextView(tc);
        plannerLabel.setText(R.string.wf_planner_pick_label);
        plannerLabel.setTextColor(textPrimary);
        plannerLabel.setTextSize(12f);
        plannerLabel.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pLp.topMargin = dp(10);
        plannerLabel.setLayoutParams(pLp);
        root.addView(plannerLabel);

        RadioGroup plannerGroup = new RadioGroup(tc);
        plannerGroup.setOrientation(RadioGroup.VERTICAL);
        List<RadioButton> plannerRadios = new ArrayList<>();
        long prePlanner = existing != null ? existing.plannerAccountId
                : (wsInfo.boundAccountIds.isEmpty() ? 0L : wsInfo.boundAccountIds.get(0));
        for (int i = 0; i < wsInfo.boundAccountIds.size(); i++) {
            long aid = wsInfo.boundAccountIds.get(i);
            RadioButton rb = new RadioButton(tc);
            rb.setId(View.generateViewId());
            rb.setTag(aid);
            rb.setText(resolveAccountDisplayName(aid, wsInfo));
            rb.setTextColor(textPrimary);
            plannerGroup.addView(rb);
            plannerRadios.add(rb);
            if (aid == prePlanner || (i == 0 && prePlanner == 0L)) {
                plannerGroup.check(rb.getId());
            }
        }
        root.addView(plannerGroup);

        TextView capsLabel = new TextView(tc);
        capsLabel.setText(R.string.wf_caps_label);
        capsLabel.setTextColor(textPrimary);
        capsLabel.setTextSize(12f);
        capsLabel.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.topMargin = dp(10);
        cLp.bottomMargin = dp(4);
        capsLabel.setLayoutParams(cLp);
        root.addView(capsLabel);

        Map<Long, List<CheckBox>> capBoxes = new HashMap<>();
        List<String> defaultCaps = Arrays.asList("research", "browser", "writing", "code");
        for (long aid : wsInfo.boundAccountIds) {
            LinearLayout card = new LinearLayout(tc);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_card));
            card.setPadding(dp(10), dp(7), dp(10), dp(7));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.bottomMargin = dp(6);
            card.setLayoutParams(clp);

            TextView acctTitle = new TextView(tc);
            acctTitle.setText(resolveAccountDisplayName(aid, wsInfo));
            acctTitle.setTextColor(textPrimary);
            acctTitle.setTextSize(12f);
            acctTitle.setTypeface(null, Typeface.BOLD);
            card.addView(acctTitle);

            Set<String> activeCaps = new HashSet<>(defaultCaps);
            if (existing != null) {
                for (WorkflowEngine.AccountCapabilityProfile prof : existing.accountProfiles) {
                    if (prof.accountId == aid && !prof.capabilities.isEmpty()) {
                        activeCaps = new HashSet<>(prof.capabilities);
                        break;
                    }
                }
            }

            List<CheckBox> acctList = new ArrayList<>();
            for (int r = 0; r < WorkflowEngine.KNOWN_CAPABILITIES.length; r += 3) {
                LinearLayout row = new LinearLayout(tc);
                row.setOrientation(LinearLayout.HORIZONTAL);
                for (int j = r; j < Math.min(r + 3, WorkflowEngine.KNOWN_CAPABILITIES.length); j++) {
                    String cap = WorkflowEngine.KNOWN_CAPABILITIES[j];
                    CheckBox cb = new CheckBox(tc);
                    cb.setText(cap);
                    cb.setTag(cap);
                    cb.setTextColor(textMuted);
                    cb.setTextSize(10.5f);
                    cb.setChecked(activeCaps.contains(cap));
                    cb.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    acctList.add(cb);
                    row.addView(cb);
                }
                card.addView(row);
            }
            capBoxes.put(aid, acctList);
            root.addView(card);
        }

        scroller.addView(root);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.wf_setup_title)
                .setView(scroller)
                .setPositiveButton(R.string.gs_done, null)
                .setNegativeButton(R.string.btn_cancel, null)
                .create();
        dialog.setOnShowListener(d -> {
            Button ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (ok != null) {
                ok.setOnClickListener(v -> {
                    String goal = goalInput.getText() != null ? goalInput.getText().toString().trim() : "";
                    if (goal.isEmpty()) return;
                    long plannerId = wsInfo.boundAccountIds.get(0);
                    int checkedId = plannerGroup.getCheckedRadioButtonId();
                    for (RadioButton rb : plannerRadios) {
                        if (rb.getId() == checkedId && rb.getTag() instanceof Long) {
                            plannerId = (Long) rb.getTag();
                            break;
                        }
                    }
                    Map<Long, List<String>> capsMap = new HashMap<>();
                    for (Map.Entry<Long, List<CheckBox>> en : capBoxes.entrySet()) {
                        List<String> picked = new ArrayList<>();
                        for (CheckBox cb : en.getValue()) {
                            if (cb.isChecked() && cb.getTag() instanceof String) {
                                picked.add((String) cb.getTag());
                            }
                        }
                        if (picked.isEmpty()) picked.add("writing");
                        capsMap.put(en.getKey(), picked);
                    }
                    try {
                        workflowEngine.initWorkflow(wsInfo.id, goal, plannerId, capsMap);
                        showingWorkflowSubTab = true;
                        dialog.dismiss();
                        renderSharedSpace(true);
                        toast(getString(R.string.toast_wf_initialized));
                    } catch (Exception ex) {
                        toast(getString(R.string.toast_wf_error_fmt, ex.getMessage()));
                    }
                });
            }
        });
        dialog.show();
    }

    private void showPickBoundAccountDialog(SharedSpaceStore.WorkspaceInfo wsInfo, long excludeId, AccountIdCallback cb) {
        List<Long> ids = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (long id : wsInfo.boundAccountIds) {
            if (id == excludeId) continue;
            ids.add(id);
            labels.add(resolveAccountDisplayName(id, wsInfo));
        }
        if (ids.isEmpty()) return;
        new AlertDialog.Builder(this)
                .setTitle(R.string.wf_pick_account_title)
                .setItems(labels.toArray(new String[0]), (d, which) -> cb.onPicked(ids.get(which)))
                .setNegativeButton(R.string.btn_cancel, null)
                .show();
    }

    private void onWfDispatchPlannerClick() {
        if (sharedSpace == null || workflowEngine == null) return;
        String wsId = sharedSpace.getActiveWorkspaceId();
        if (wsId == null) return;
        try {
            WorkflowEngine.WorkflowState state = workflowEngine.getWorkflow(wsId);
            if (state == null) return;
            String prompt = workflowEngine.buildPlannerPrompt(wsId, isEffectiveChinese());
            switchAndDeliverWorkflowPrompt(state.plannerAccountId, prompt, null,
                    getString(R.string.toast_wf_planner_dispatched));
        } catch (Exception ex) {
            toast(getString(R.string.toast_wf_error_fmt, ex.getMessage()));
        }
    }

    private void onWfDispatchReplanClick() {
        if (sharedSpace == null || workflowEngine == null) return;
        String wsId = sharedSpace.getActiveWorkspaceId();
        if (wsId == null) return;
        try {
            WorkflowEngine.WorkflowState state = workflowEngine.getWorkflow(wsId);
            if (state == null) return;
            String prompt = workflowEngine.buildReplanPrompt(wsId, state.pendingReplanReason, isEffectiveChinese());
            switchAndDeliverWorkflowPrompt(state.plannerAccountId, prompt, null,
                    getString(R.string.toast_wf_planner_dispatched));
        } catch (Exception ex) {
            toast(getString(R.string.toast_wf_error_fmt, ex.getMessage()));
        }
    }

    private void onWfImportDagClick() {
        if (sharedSpace == null || workflowEngine == null) return;
        String wsId = sharedSpace.getActiveWorkspaceId();
        if (wsId == null) return;
        WorkflowEngine.WorkflowState state = workflowEngine.getWorkflow(wsId);
        if (state == null) return;
        captureJsonSourceFromPageOrClipboard(raw -> {
            if (raw == null || raw.trim().isEmpty()) {
                toast(getString(R.string.toast_wf_no_json_found));
                return;
            }
            try {
                boolean hasCommitted = false;
                for (WorkflowEngine.WorkflowNode n : state.nodes) {
                    if (WorkflowEngine.STATUS_COMMITTED.equals(n.status)) {
                        hasCommitted = true;
                        break;
                    }
                }
                if (state.pendingReplanReason != null && !state.pendingReplanReason.trim().isEmpty() && hasCommitted) {
                    WorkflowEngine.WorkflowState patched = workflowEngine.hotPatchSubDag(wsId, raw);
                    renderSharedSpace(true);
                    toast(getString(R.string.toast_wf_subdag_patched_fmt, patched.graphVersion));
                } else {
                    WorkflowEngine.WorkflowState compiled = workflowEngine.compileDagFromJson(wsId, raw);
                    int readyCount = 0;
                    for (WorkflowEngine.WorkflowNode n : compiled.nodes) {
                        if (WorkflowEngine.STATUS_READY.equals(n.status)) readyCount++;
                    }
                    renderSharedSpace(true);
                    toast(getString(R.string.toast_wf_dag_compiled_fmt, compiled.nodes.size(), readyCount));
                }
            } catch (Exception ex) {
                toast(getString(R.string.toast_wf_error_fmt, ex.getMessage()));
            }
        });
    }

    private void dispatchWorkflowNode(String wsId, String nodeId, long targetAccountId) {
        if (workflowEngine == null) return;
        boolean chinese = isEffectiveChinese();
        downloadExecutor.execute(() -> {
            try {
                WorkflowEngine.DispatchPackage pkg = workflowEngine.claimAndBuildDispatch(wsId, nodeId, targetAccountId, chinese);
                runOnUiThread(() -> {
                    renderSharedSpace(true);
                    Account a = store != null ? store.findById(targetAccountId) : null;
                    String name = a != null ? a.name : ("Muse " + targetAccountId);
                    String msg = pkg.attachment != null
                            ? getString(R.string.toast_wf_dispatched_armed_fmt, nodeId, name)
                            : getString(R.string.toast_wf_dispatched_fmt, nodeId, name);
                    switchAndDeliverWorkflowPrompt(targetAccountId, pkg.prompt, pkg.attachment, msg);
                });
            } catch (Exception ex) {
                runOnUiThread(() -> toast(getString(R.string.toast_wf_error_fmt, ex.getMessage())));
            }
        });
    }

    private void dispatchWorkflowCritic(String wsId, String nodeId, long criticAccountId) {
        if (workflowEngine == null) return;
        boolean chinese = isEffectiveChinese();
        downloadExecutor.execute(() -> {
            try {
                WorkflowEngine.DispatchPackage pkg = workflowEngine.buildCriticDispatch(wsId, nodeId, criticAccountId, chinese);
                runOnUiThread(() -> {
                    renderSharedSpace(true);
                    Account a = store != null ? store.findById(criticAccountId) : null;
                    String name = a != null ? a.name : ("Muse " + criticAccountId);
                    String msg = pkg.attachment != null
                            ? getString(R.string.toast_wf_dispatched_armed_fmt, nodeId, name)
                            : getString(R.string.toast_wf_dispatched_fmt, nodeId, name);
                    switchAndDeliverWorkflowPrompt(criticAccountId, pkg.prompt, pkg.attachment, msg);
                });
            } catch (Exception ex) {
                runOnUiThread(() -> toast(getString(R.string.toast_wf_error_fmt, ex.getMessage())));
            }
        });
    }

    private void submitWorkflowNode(SharedSpaceStore.WorkspaceInfo wsInfo, WorkflowEngine.WorkflowNode node) {
        if (workflowEngine == null) return;
        long workerId = node.assignedAccountId > 0L ? node.assignedAccountId : (store != null ? store.getCurrentId() : 0L);
        String workerName = resolveAccountDisplayName(workerId, wsInfo);
        boolean chinese = isEffectiveChinese();
        captureJsonSourceFromPageOrClipboard(raw -> {
            if (raw == null || raw.trim().isEmpty()) {
                toast(getString(R.string.toast_wf_no_json_found));
                return;
            }
            try {
                WorkflowEngine.L1SubmitResult res = workflowEngine.submitNodeOutput(
                        wsInfo.id, node.nodeId, raw, workerId, workerName, null, chinese);
                renderSharedSpace(true);
                if (!res.passed) {
                    copyTextToClipboard("Muse L1 Fix", res.correctionPrompt);
                    if (store != null && store.getCurrentId() == workerId && currentWebView != null) {
                        injectPromptIntoWebView(currentWebView, res.correctionPrompt, false);
                    }
                    toast(getString(R.string.toast_wf_l1_failed_fmt, node.nodeId, TextUtils.join("; ", res.errors)));
                    return;
                }
                if (WorkflowEngine.STATUS_VERIFYING.equals(res.newStatus)) {
                    toast(getString(R.string.toast_wf_l1_verifying_fmt, node.nodeId));
                } else {
                    String unlocked = res.unlockedNodeIds.isEmpty() ? "-" : TextUtils.join(", ", res.unlockedNodeIds);
                    toast(getString(R.string.toast_wf_l1_passed_fmt, node.nodeId, unlocked));
                }
            } catch (Exception ex) {
                toast(getString(R.string.toast_wf_error_fmt, ex.getMessage()));
            }
        });
    }

    private void submitWorkflowCriticVerdict(SharedSpaceStore.WorkspaceInfo wsInfo, WorkflowEngine.WorkflowNode node) {
        if (workflowEngine == null) return;
        boolean chinese = isEffectiveChinese();
        captureJsonSourceFromPageOrClipboard(raw -> {
            if (raw == null || raw.trim().isEmpty()) {
                toast(getString(R.string.toast_wf_no_json_found));
                return;
            }
            try {
                WorkflowEngine.CriticSubmitResult res = workflowEngine.submitCriticVerdict(
                        wsInfo.id, node.nodeId, raw, chinese);
                renderSharedSpace(true);
                if ("PASS".equals(res.verdict)) {
                    String unlocked = res.unlockedNodeIds.isEmpty() ? "-" : TextUtils.join(", ", res.unlockedNodeIds);
                    toast(getString(R.string.toast_wf_critic_pass_fmt, node.nodeId, unlocked));
                } else if ("REWORK".equals(res.verdict)) {
                    toast(getString(R.string.toast_wf_critic_rework_fmt, node.nodeId, TextUtils.join("; ", res.issues)));
                } else {
                    copyTextToClipboard("Muse Replan", res.replanPrompt);
                    toast(getString(R.string.toast_wf_critic_replan_fmt, node.nodeId));
                }
            } catch (Exception ex) {
                toast(getString(R.string.toast_wf_error_fmt, ex.getMessage()));
            }
        });
    }

    private void tripWorkflowCapability(SharedSpaceStore.WorkspaceInfo wsInfo, WorkflowEngine.WorkflowNode node) {
        if (workflowEngine == null) return;
        try {
            long acctId = node.assignedAccountId > 0L ? node.assignedAccountId : (store != null ? store.getCurrentId() : 0L);
            WorkflowEngine.CircuitBreakerResult res = workflowEngine.tripCapabilityCircuitBreaker(
                    wsInfo.id, node.nodeId, acctId, null, WorkflowEngine.DEFAULT_COOLDOWN_MS);
            renderSharedSpace(true);
            toast(res.message);
        } catch (Exception ex) {
            toast(getString(R.string.toast_wf_error_fmt, ex.getMessage()));
        }
    }

    private void copyTextToClipboard(String label, String text) {
        if (text == null) return;
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
        }
    }

    private void switchAndDeliverWorkflowPrompt(long targetAccountId, String prompt,
                                                SharedSpaceStore.FeedPayload attachment, String toastMsg) {
        copyTextToClipboard("Muse Workflow", prompt);
        boolean switched = false;
        if (store != null && store.getCurrentId() != targetAccountId) {
            switched = switchTo(targetAccountId, false);
        } else if (drawerLayout != null && drawerLayout.isDrawerOpen(drawerContent)) {
            drawerLayout.closeDrawer(drawerContent);
        }

        if (attachment != null && attachment.file != null && attachment.file.isFile()) {
            try {
                Uri contentUri = FileProvider.getUriForFile(
                        MainActivity.this, BuildConfig.APPLICATION_ID + ".fileprovider", attachment.file);
                pendingSharedFeedUri = contentUri;
                pendingSharedFeedExpiresAt = SystemClock.uptimeMillis() + SHARED_FEED_ARM_MS;
            } catch (Exception ex) {
                Log.w("MuseWorkflow", "fileprovider arm failed: " + ex.getMessage());
            }
        }

        boolean allowAutoSend = workflowAutoSend && attachment == null;
        long delayMs = switched ? 360L : 120L;
        mainHandler.postDelayed(() -> {
            WebView wv = currentWebView;
            if (wv == null || isFinishing() || isDestroyed()) return;
            injectPromptIntoWebView(wv, prompt, allowAutoSend);
            if (attachment != null) {
                mainHandler.postDelayed(() -> {
                    if (currentWebView == wv && !isFinishing() && !isDestroyed()) {
                        wv.evaluateJavascript(
                                "(function(){var a=document.querySelectorAll('input[type=file]');"
                                        + "if(a&&a.length){a[a.length-1].click();return '1';}return '0';})()",
                                null);
                    }
                }, 220L);
            }
        }, delayMs);

        if (toastMsg != null && !toastMsg.isEmpty()) toast(toastMsg);
    }

    private void injectPromptIntoWebView(WebView wv, String prompt, boolean autoSend) {
        if (wv == null || prompt == null || prompt.trim().isEmpty()) return;
        String jsText = JSONObject.quote(prompt);
        String jsSend = autoSend ? "true" : "false";
        String script = "(function(){"
                + "var text=" + jsText + ";"
                + "var autoSend=" + jsSend + ";"
                + "function isVisible(el){if(!el||!el.isConnected)return false;var r=el.getBoundingClientRect();return r&&r.width>10&&r.height>10;}"
                + "var boxes=Array.prototype.slice.call(document.querySelectorAll('textarea,[contenteditable=\"true\"][role=\"textbox\"],[contenteditable=\"true\"]'));"
                + "var target=null;for(var i=boxes.length-1;i>=0;i--){if(isVisible(boxes[i])){target=boxes[i];break;}}"
                + "if(!target)return '0';"
                + "target.focus();"
                + "if(target.tagName==='TEXTAREA'||target.tagName==='INPUT'){"
                + "var proto=target.tagName==='TEXTAREA'?window.HTMLTextAreaElement.prototype:window.HTMLInputElement.prototype;"
                + "var desc=Object.getOwnPropertyDescriptor(proto,'value');"
                + "if(desc&&desc.set)desc.set.call(target,text);else target.value=text;"
                + "target.dispatchEvent(new Event('input',{bubbles:true}));"
                + "target.dispatchEvent(new Event('change',{bubbles:true}));"
                + "}else{"
                + "try{document.execCommand('selectAll',false,null);if(!document.execCommand('insertText',false,text)){target.textContent=text;}}catch(e){target.textContent=text;}"
                + "target.dispatchEvent(new InputEvent('input',{bubbles:true,data:text,inputType:'insertText'}));"
                + "}"
                + "if(autoSend){setTimeout(function(){"
                + "var btns=document.querySelectorAll('button,[role=\"button\"],input[type=\"submit\"]');"
                + "for(var j=btns.length-1;j>=0;j--){var b=btns[j];if(!isVisible(b)||b.disabled||b.getAttribute('aria-disabled')==='true')continue;"
                + "var aria=(b.getAttribute('aria-label')||'').trim();"
                + "var sig=[aria,b.getAttribute('title'),b.getAttribute('data-testid'),b.textContent].join(' ').trim();"
                + "if(/(语音|附加|返回|voice|attach|back|upload|mic)/i.test(sig))continue;"
                + "if(/^(发送|提交|send|submit)$/i.test(aria)||/(发送消息|发送提示|\\bsend\\b|arrow-up|paper-plane)/i.test(sig)){b.click();return;}}"
                + "target.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',code:'Enter',bubbles:true}));"
                + "},300);}"
                + "return '1';})();";
        wv.evaluateJavascript(script, null);
    }

    private void captureJsonSourceFromPageOrClipboard(TextCallback callback) {
        WebView wv = currentWebView;
        Runnable fallbackClipboard = () -> {
            String clipText = readClipboardText();
            if (WorkflowEngine.extractJsonObject(clipText) != null) {
                callback.onText(clipText);
            } else {
                callback.onText("");
            }
        };
        if (wv == null) {
            fallbackClipboard.run();
            return;
        }
        String script = "(function(){"
                + "var root=document.querySelector('main')||document.body;if(!root)return '';"
                + "var codes=root.querySelectorAll('pre code, pre');"
                + "for(var i=codes.length-1;i>=0;i--){var t=(codes[i].textContent||'').trim();if(t.length>=2&&t.indexOf('{')!==-1&&t.indexOf('}')!==-1)return t;}"
                + "var msgs=root.querySelectorAll('[data-message-author-role=\"assistant\"],article,[class*=\"assistant\"],[class*=\"message\"]');"
                + "for(var j=msgs.length-1;j>=0;j--){var mt=(msgs[j].textContent||'').trim();if(mt.length>=2&&mt.indexOf('{')!==-1&&mt.indexOf('}')!==-1)return mt;}"
                + "return '';})();";
        wv.evaluateJavascript(script, raw -> {
            String decoded = "";
            if (raw != null && !raw.isEmpty() && !"null".equals(raw)) {
                try {
                    decoded = new JSONArray("[" + raw + "]").optString(0, "");
                } catch (Exception ignored) {
                }
            }
            if (WorkflowEngine.extractJsonObject(decoded) != null) {
                callback.onText(decoded);
            } else {
                fallbackClipboard.run();
            }
        });
    }

    private String readClipboardText() {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null && cm.hasPrimaryClip()) {
            ClipData clip = cm.getPrimaryClip();
            if (clip != null && clip.getItemCount() > 0) {
                CharSequence cs = clip.getItemAt(0).coerceToText(this);
                if (cs != null) return cs.toString();
            }
        }
        return "";
    }

    // ---------- 合并虚拟账号池（侧栏长按展开 + 额度轮转 + 跨号图文视频缝合续聊） ----------

    private interface PoolHandoffWaiter {
        void onSnapshot(MergedPoolBridgeHelper.ParsedPoolEvent ev);
    }

    private static final class PendingPoolStitch {
        final String poolId;
        final long fromAccountId;
        final String stitchedHtml;
        final String promptText;
        final List<File> mediaFiles;
        final String revealToken;
        final boolean autoSend;

        PendingPoolStitch(String poolId, long fromAccountId, String stitchedHtml, String promptText,
                          List<File> mediaFiles, String revealToken, boolean autoSend) {
            this.poolId = poolId;
            this.fromAccountId = fromAccountId;
            this.stitchedHtml = stitchedHtml;
            this.promptText = promptText;
            this.mediaFiles = mediaFiles;
            this.revealToken = revealToken;
            this.autoSend = autoSend;
        }
    }

    private static final class StreamedHandoffSession {
        private static final long MAX_TOTAL_STREAM_BYTES = 260L * 1024L * 1024L;
        final File workDir;
        final List<File> savedFiles = new ArrayList<>();
        volatile long lastActivityAtMs = SystemClock.uptimeMillis();
        private File currentFile;
        private BufferedOutputStream currentOut;
        private long totalWritten;
        private boolean failed;

        StreamedHandoffSession(File workDir) {
            this.workDir = workDir;
        }

        synchronized void beginFile(String kind, String fileName, String mimeType) {
            lastActivityAtMs = SystemClock.uptimeMillis();
            closeCurrentStream(false);
            failed = false;
            try {
                if (!workDir.exists()) //noinspection ResultOfMethodCallIgnored
                    workDir.mkdirs();
                int idx = savedFiles.size() + 1;
                String ext = MergedPoolStore.guessExtensionForMedia(mimeType, fileName, kind);
                String base = MergedPoolStore.sanitizeMediaBase(fileName, kind == null || kind.isEmpty() ? "media" : kind);
                currentFile = new File(workDir, String.format(Locale.ROOT, "%02d_%s%s", idx, base, ext));
                currentOut = new BufferedOutputStream(new FileOutputStream(currentFile), 64 * 1024);
            } catch (Exception e) {
                failed = true;
                closeCurrentStream(false);
            }
        }

        synchronized void appendChunk(String base64Chunk) {
            lastActivityAtMs = SystemClock.uptimeMillis();
            if (failed || currentOut == null || base64Chunk == null || base64Chunk.isEmpty()) return;
            try {
                byte[] bytes = Base64.decode(base64Chunk, Base64.DEFAULT);
                if (bytes.length == 0) return;
                if (totalWritten + bytes.length > MAX_TOTAL_STREAM_BYTES) {
                    failed = true;
                    closeCurrentStream(false);
                    return;
                }
                currentOut.write(bytes);
                totalWritten += bytes.length;
            } catch (Exception e) {
                failed = true;
                closeCurrentStream(false);
            }
        }

        synchronized void closeCurrentStream(boolean commit) {
            lastActivityAtMs = SystemClock.uptimeMillis();
            if (currentOut != null) {
                try {
                    currentOut.flush();
                } catch (Exception ignored) {
                }
                try {
                    currentOut.close();
                } catch (Exception ignored) {
                }
                currentOut = null;
            }
            if (currentFile != null) {
                if (commit && !failed && currentFile.isFile() && currentFile.length() > 0L) {
                    savedFiles.add(currentFile);
                } else {
                    //noinspection ResultOfMethodCallIgnored
                    currentFile.delete();
                }
                currentFile = null;
            }
        }

        synchronized List<File> snapshotFiles() {
            closeCurrentStream(false);
            return new ArrayList<>(savedFiles);
        }
    }

    private WebResourceResponse tryServeVirtualHandoffMedia(WebResourceRequest request) {
        if (request == null || request.getUrl() == null) return null;
        Uri uri = request.getUrl();
        String host = uri.getHost();
        String path = uri.getPath();
        if (!isVirtualInternalRequest(host, path, MergedPoolBridgeHelper.VIRTUAL_HANDOFF_PREFIX)) {
            return null;
        }
        // 已命中内部虚拟接力前缀：任何异常或过期均返回本地 404，绝不放行公网暴露路径指纹
        String method = request.getMethod();
        if (method != null && !"GET".equalsIgnoreCase(method)) return buildLocalNotFoundResponse();
        String rest = path.substring(MergedPoolBridgeHelper.VIRTUAL_HANDOFF_PREFIX.length());
        int slash = rest.indexOf('/');
        if (slash <= 0 || slash >= rest.length() - 1) return buildLocalNotFoundResponse();
        String token = rest.substring(0, slash);
        List<File> files = pendingHandoffDownloads.get(token);
        if (files == null) return buildLocalNotFoundResponse();
        int idx;
        try {
            idx = Integer.parseInt(rest.substring(slash + 1));
        } catch (NumberFormatException e) {
            return buildLocalNotFoundResponse();
        }
        if (idx < 0 || idx >= files.size()) return buildLocalNotFoundResponse();
        File f = files.get(idx);
        if (f == null || !f.isFile()) return buildLocalNotFoundResponse();
        try {
            String mime = MergedPoolBridgeHelper.guessMimeFromName(f.getName());
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-store");
            headers.put("Content-Length", String.valueOf(f.length()));
            return new WebResourceResponse(
                    mime,
                    null,
                    200,
                    "OK",
                    headers,
                    new BufferedInputStream(new FileInputStream(f), 16 * 1024));
        } catch (Exception e) {
            Log.w("MusePool", "virtual handoff stream failed: " + e.getMessage());
            return buildLocalNotFoundResponse();
        }
    }

    private final class MusePoolBridge {
        private final long accountId;

        MusePoolBridge(long accountId) {
            this.accountId = accountId;
        }

        @JavascriptInterface
        public void onPoolEvent(String json) {
            if (json == null || json.isEmpty()) return;
            MergedPoolBridgeHelper.ParsedPoolEvent ev = MergedPoolBridgeHelper.parsePoolEvent(json);
            if (ev == null) return;
            mainHandler.post(() -> handlePoolBridgeEvent(accountId, ev));
        }

        @JavascriptInterface
        public void onMediaBegin(String token, String kind, String fileName, String mimeType) {
            if (token == null || token.isEmpty()) return;
            StreamedHandoffSession s = activeMediaStreams.get(token);
            if (s != null) s.beginFile(kind, fileName, mimeType);
        }

        @JavascriptInterface
        public void onMediaChunk(String token, String base64Chunk) {
            if (token == null || token.isEmpty()) return;
            StreamedHandoffSession s = activeMediaStreams.get(token);
            if (s != null) s.appendChunk(base64Chunk);
        }

        @JavascriptInterface
        public void onMediaEnd(String token, boolean ok) {
            if (token == null || token.isEmpty()) return;
            StreamedHandoffSession s = activeMediaStreams.get(token);
            if (s != null) s.closeCurrentStream(ok);
        }

        @JavascriptInterface
        public void onHandoffStreamConsumed(String token) {
            if (token == null || token.isEmpty()) return;
            List<File> consumed = pendingHandoffDownloads.remove(token);
            if (consumed != null && !consumed.isEmpty()) {
                // 阅后即焚：Chromium 已通过 fetch().blob() 接管媒体，延后 3 秒删除本地临时大文件以释放存储空间
                mainHandler.postDelayed(() -> {
                    if (downloadExecutor != null && !downloadExecutor.isShutdown()) {
                        downloadExecutor.execute(() -> {
                            int n = MergedPoolStore.deleteTempMediaFiles(consumed);
                            if (n > 0) Log.i("MusePool", "burn-after-attach deleted files=" + n);
                        });
                    }
                }, 3000L);
            }
        }

        @JavascriptInterface
        public void onHandoffRevealReady(String revealToken) {
            if (revealToken == null || revealToken.isEmpty()) return;
            mainHandler.post(() -> runPendingReveal(revealToken));
        }
    }

    private void runPendingReveal(String revealToken) {
        if (revealToken == null || revealToken.isEmpty()) return;
        Runnable action = pendingRevealActions.remove(revealToken);
        if (action != null && !isFinishing() && !isDestroyed()) {
            action.run();
        }
    }

    private void initMergedPoolsUi() {
        try {
            mergedPools = new MergedPoolStore(new File(getFilesDir(), "merged_pools"));
        } catch (IOException e) {
            Log.w("MusePool", "init failed: " + e.getMessage());
            mergedPools = null;
        }
        btnMergeAccounts = findViewById(R.id.btnMergeAccounts);
        mergedPoolBar = findViewById(R.id.mergedPoolBar);
        poolBarLeft = findViewById(R.id.poolBarLeft);
        mergedPoolBarDivider = findViewById(R.id.mergedPoolBarDivider);
        poolBarTitle = findViewById(R.id.poolBarTitle);
        btnPoolActiveMember = findViewById(R.id.btnPoolActiveMember);
        btnPoolMore = findViewById(R.id.btnPoolMore);
        mergedQuotaBanner = findViewById(R.id.mergedQuotaBanner);
        poolQuotaText = findViewById(R.id.poolQuotaText);
        btnPoolQuotaAction = findViewById(R.id.btnPoolQuotaAction);
        btnPoolQuotaDismiss = findViewById(R.id.btnPoolQuotaDismiss);

        if (btnMergeAccounts != null) btnMergeAccounts.setOnClickListener(v -> showCreateMergedPoolDialog());
        View.OnClickListener openPoolDrawer = v -> {
            MergedPoolStore.MergedAccountPool p = getCurrentMergedPool();
            if (p == null) return;
            expandedPoolIds.add(p.id);
            showingTaskTab = false;
            showingSharedTab = false;
            refreshTaskBoardVisibility();
            renderAccounts();
            drawerLayout.openDrawer(drawerContent);
        };
        if (poolBarLeft != null) poolBarLeft.setOnClickListener(openPoolDrawer);
        if (btnPoolActiveMember != null) btnPoolActiveMember.setOnClickListener(openPoolDrawer);
        if (btnPoolMore != null) {
            btnPoolMore.setOnClickListener(v -> {
                MergedPoolStore.MergedAccountPool p = getCurrentMergedPool();
                if (p != null) showPoolBarMoreMenu(v, p);
            });
        }
        if (btnPoolQuotaAction != null) {
            btnPoolQuotaAction.setOnClickListener(v -> {
                MergedPoolStore.MergedAccountPool p = getCurrentMergedPool();
                if (p == null) return;
                if (activeQuotaBalanceConfirmMode) {
                    long curId = store.getCurrentId();
                    MergedPoolStore.QuotaDecision dec = mergedPools.evaluateQuotaAction(p.id, curId, System.currentTimeMillis());
                    showBalanceConsumptionConfirmDialog(p, curId, dec, "", false, null);
                } else {
                    performMergedPoolHandoff(p.id, true, "quota_detected", false);
                }
            });
        }
        if (btnPoolQuotaDismiss != null) {
            btnPoolQuotaDismiss.setOnClickListener(v -> {
                activeQuotaPoolId = null;
                activeQuotaBalanceConfirmMode = false;
                if (mergedQuotaBanner != null) mergedQuotaBanner.setVisibility(View.GONE);
            });
        }
        refreshMergedPoolBar();
    }

    private void applyMergedPoolsThemeUi(Context tc, int textPrimary, int textMuted, int btnGrayText) {
        int blue = ContextCompat.getColor(tc, R.color.blue);
        if (btnMergeAccounts != null) {
            btnMergeAccounts.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_card));
            btnMergeAccounts.setTextColor(blue);
        }
        if (mergedPoolBar != null) {
            mergedPoolBar.setBackgroundColor(ContextCompat.getColor(tc, R.color.chat_bg));
        }
        if (mergedPoolBarDivider != null) {
            mergedPoolBarDivider.setBackgroundColor(ContextCompat.getColor(tc, R.color.line));
        }
        if (poolBarTitle != null) poolBarTitle.setTextColor(textPrimary);
        if (btnPoolActiveMember != null) {
            btnPoolActiveMember.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_editbtn));
            btnPoolActiveMember.setTextColor(btnGrayText);
        }
        if (btnPoolMore != null) {
            btnPoolMore.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_rail_btn));
            btnPoolMore.setImageTintList(ColorStateList.valueOf(ContextCompat.getColor(tc, R.color.icon_primary)));
        }
        refreshMergedPoolBar();
    }

    private void showPoolBarMoreMenu(View anchor, MergedPoolStore.MergedAccountPool pool) {
        if (pool == null) return;
        String onText = getString(R.string.gs_state_on);
        String offText = getString(R.string.gs_state_off);
        List<OverflowMenuItem> items = new ArrayList<>();
        items.add(new OverflowMenuItem(getString(R.string.pool_menu_new_chat), null, false, false, false,
                () -> startMergedPoolNewChat(pool.id)));
        items.add(new OverflowMenuItem(getString(R.string.pool_menu_manual_handoff), null, false, false, false,
                () -> performMergedPoolHandoff(pool.id, false, "manual", false)));
        items.add(new OverflowMenuItem(getString(R.string.pool_menu_history), null, false, false, false,
                () -> showMergedPoolHistoryDialog(pool)));
        items.add(new OverflowMenuItem(
                getString(R.string.pool_menu_auto_fmt, "").replace("：", "").replace(":", "").trim(),
                pool.autoHandoffOnQuota ? onText : offText,
                pool.autoHandoffOnQuota, false, true, () -> {
            if (mergedPools == null) return;
            mergedPools.setAutoHandoffOnQuota(pool.id, !pool.autoHandoffOnQuota);
            refreshMergedPoolBar();
            MergedPoolStore.MergedAccountPool fp = mergedPools.getPool(pool.id);
            if (fp != null && currentWebView != null) syncQuotaGuardForWebView(currentWebView, fp, store.getCurrentId());
        }));
        items.add(new OverflowMenuItem(
                getString(R.string.pool_menu_sticky_fmt, "").replace("：", "").replace(":", "").trim(),
                pool.heavyMediaSticky ? onText : offText,
                pool.heavyMediaSticky, false, false, () -> {
            if (mergedPools == null) return;
            mergedPools.setHeavyMediaSticky(pool.id, !pool.heavyMediaSticky);
            refreshMergedPoolBar();
        }));
        items.add(new OverflowMenuItem(getString(R.string.pool_menu_config), null, false, false, true,
                () -> openPoolConfig(pool.id)));
        items.add(new OverflowMenuItem(getString(R.string.pool_btn_edit_members), null, false, false, false,
                () -> showEditMergedPoolDialog(pool)));
        showOverflowMenuPopup(anchor, items);
    }

    private void showPoolCardMenu(View anchor, MergedPoolStore.MergedAccountPool pool) {
        if (pool == null) return;
        List<OverflowMenuItem> items = new ArrayList<>();
        items.add(new OverflowMenuItem(getString(R.string.pool_menu_config), null, false, false, false,
                () -> openPoolConfig(pool.id)));
        items.add(new OverflowMenuItem(getString(R.string.cd_rename), null, false, false, false, () -> {
            editPoolId = pool.id;
            editId = -1;
            confirmDelId = -1;
            renderAccounts();
        }));
        items.add(new OverflowMenuItem(getString(R.string.pool_btn_edit_members), null, false, false, false,
                () -> showEditMergedPoolDialog(pool)));
        items.add(new OverflowMenuItem(getString(R.string.pool_menu_history), null, false, false, false,
                () -> showMergedPoolHistoryDialog(pool)));
        items.add(new OverflowMenuItem(getString(R.string.pool_btn_dissolve), null, false, true, true,
                () -> confirmDissolveMergedPool(pool)));
        showOverflowMenuPopup(anchor, items);
    }

    private MergedPoolStore.MergedAccountPool getCurrentMergedPool() {
        if (mergedPools == null || store == null) return null;
        long curId = store.getCurrentId();
        return curId > 0L ? mergedPools.findPoolForAccount(curId) : null;
    }

    private Set<Long> renderMergedPoolsInSidebar(Context tc, String q, int[] shownRef) {
        Set<Long> pooledIds = new HashSet<>();
        if (mergedPools == null || store == null) return pooledIds;

        Map<Long, Account> acctMap = new HashMap<>();
        for (Account a : store.all()) acctMap.put(a.id, a);

        List<MergedPoolStore.MergedAccountPool> pools = mergedPools.listPools();
        for (MergedPoolStore.MergedAccountPool pool : pools) {
            List<Account> members = new ArrayList<>();
            for (Long id : pool.memberAccountIds) {
                Account a = acctMap.get(id);
                if (a != null) members.add(a);
            }
            if (members.isEmpty()) continue;
            for (Account m : members) pooledIds.add(m.id);

            boolean matchesPool = q.isEmpty() || pool.name.toLowerCase(Locale.ROOT).contains(q.toLowerCase(Locale.ROOT));
            if (!matchesPool && pool.tags != null) {
                String ql = q.toLowerCase(Locale.ROOT);
                for (String tg : pool.tags) {
                    if (tg != null && tg.toLowerCase(Locale.ROOT).contains(ql)) {
                        matchesPool = true;
                        break;
                    }
                }
            }
            if (!matchesPool) {
                for (Account m : members) {
                    if (matches(m, q)) {
                        matchesPool = true;
                        break;
                    }
                }
            }
            if (!matchesPool) continue;

            shownRef[0]++;
            railAvatars.addView(makeRailPoolTile(tc, pool, members));
            accountList.addView(makeDrawerPoolCard(tc, pool, members, !q.isEmpty()));
        }
        return pooledIds;
    }

    private void openPoolConfig(String poolId) {
        if (poolId == null || poolId.isEmpty()) return;
        Intent i = new Intent(this, AccountConfigActivity.class);
        i.putExtra("pool_id", poolId);
        startActivityForResult(i, REQ_CONFIG);
    }

    private void commitPoolRename(String poolId) {
        String raw = renamePoolInput != null ? renamePoolInput.getText().toString().trim() : "";
        editPoolId = null;
        renamePoolInput = null;
        if (mergedPools == null || raw.isEmpty()) {
            renderAccounts();
            return;
        }
        MergedPoolStore.MergedAccountPool before = mergedPools.getPool(poolId);
        if (before == null || raw.equals(before.name)) {
            renderAccounts();
            return;
        }
        if (!mergedPools.renamePool(poolId, raw)) {
            renderAccounts();
            toast(getString(R.string.toast_config_save_failed));
            return;
        }
        MergedPoolStore.MergedAccountPool updated = mergedPools.getPool(poolId);
        if (updated != null) {
            Account fb = store.findById(updated.activeAccountId);
            ShortcutsHelper.refreshPool(this, updated, AvatarStore.poolShortcutIcon(this, updated, fb));
        }
        renderAccounts();
        refreshMergedPoolBar();
        syncCurrentWebViewPoolHistory();
        toast(getString(R.string.toast_renamed, updated != null ? updated.name : raw));
    }

    private View makeRailPoolTile(Context tc, MergedPoolStore.MergedAccountPool pool, List<Account> members) {
        long curId = store.getCurrentId();
        boolean isActive = false;
        Account activeMember = members.get(0);
        for (Account m : members) {
            if (m.id == curId) {
                isActive = true;
                activeMember = m;
                break;
            }
            if (m.id == pool.activeAccountId) activeMember = m;
        }

        FrameLayout wrap = new FrameLayout(tc);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(48), dp(46));
        lp.topMargin = dp(2);
        lp.bottomMargin = dp(2);
        wrap.setLayoutParams(lp);

        View tile = AvatarTile.createForPool(tc, dp(36), 17f, pool, activeMember, true);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER);
        tile.setLayoutParams(tlp);
        wrap.addView(tile);

        if (isActive) {
            View bar = new View(tc);
            bar.setBackground(makePillDrawable(ContextCompat.getColor(tc, R.color.blue), 2));
            FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(dp(3), dp(22), Gravity.START | Gravity.CENTER_VERTICAL);
            wrap.addView(bar, blp);
        }

        TextView badge = new TextView(tc);
        badge.setText("×" + members.size());
        badge.setTextColor(0xFFFFFFFF);
        badge.setTextSize(8.5f);
        badge.setTypeface(null, Typeface.BOLD);
        badge.setPadding(dp(4), 0, dp(4), 0);
        badge.setBackground(makePillDrawable(ContextCompat.getColor(tc, R.color.blue), 7));
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(14), Gravity.BOTTOM | Gravity.END);
        badgeLp.bottomMargin = dp(2);
        badgeLp.rightMargin = dp(2);
        wrap.addView(badge, badgeLp);

        wrap.setOnClickListener(v -> activateMergedPool(pool.id));
        wrap.setOnLongClickListener(v -> {
            expandedPoolIds.add(pool.id);
            showingTaskTab = false;
            showingSharedTab = false;
            refreshTaskBoardVisibility();
            renderAccounts();
            drawerLayout.openDrawer(drawerContent);
            return true;
        });
        return wrap;
    }

    private View makeDrawerPoolCard(Context tc, MergedPoolStore.MergedAccountPool pool, List<Account> members, boolean forceExpanded) {
        long now = System.currentTimeMillis();
        long curId = store.getCurrentId();
        boolean isActive = false;
        Account activeMember = members.get(0);
        for (Account m : members) {
            if (m.id == curId) {
                isActive = true;
                activeMember = m;
                break;
            }
            if (m.id == pool.activeAccountId) activeMember = m;
        }
        int healthy = mergedPools.countHealthyMembers(pool, now);
        int cooled = members.size() - healthy;
        int unavailThreads = countPoolUnavailableThreads(pool);
        boolean expanded = forceExpanded || expandedPoolIds.contains(pool.id);

        int textPrimary = ContextCompat.getColor(tc, R.color.text_primary);
        int textMuted = ContextCompat.getColor(tc, R.color.text_muted);
        int colorDim = ContextCompat.getColor(tc, R.color.text_dim);
        int colorIcon = ContextCompat.getColor(tc, R.color.icon_primary);
        int grayText = ContextCompat.getColor(tc, R.color.btn_gray_text);
        int blue = ContextCompat.getColor(tc, R.color.blue);

        LinearLayout outer = new LinearLayout(tc);
        outer.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        olp.bottomMargin = dp(6);
        outer.setLayoutParams(olp);

        LinearLayout header = new LinearLayout(tc);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackground(ContextCompat.getDrawable(tc, isActive ? R.drawable.bg_row_active : R.drawable.bg_row));
        header.setPadding(dp(10), dp(9), dp(8), dp(9));

        FrameLayout avatarWrap = new FrameLayout(tc);
        avatarWrap.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        avatarWrap.addView(AvatarTile.createForPool(tc, dp(40), 19f, pool, activeMember));
        TextView countPill = new TextView(tc);
        countPill.setText("×" + members.size());
        countPill.setTextColor(0xFFFFFFFF);
        countPill.setTextSize(8.5f);
        countPill.setTypeface(null, Typeface.BOLD);
        countPill.setPadding(dp(4), 0, dp(4), 0);
        countPill.setBackground(makePillDrawable(blue, 7));
        avatarWrap.addView(countPill, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(14), Gravity.BOTTOM | Gravity.END));
        header.addView(avatarWrap);

        if (pool.id.equals(editPoolId)) {
            EditText input = new EditText(this);
            input.setText(pool.name);
            input.setTextColor(textPrimary);
            input.setHintTextColor(colorDim);
            input.setHint(R.string.rename_hint);
            input.setTextSize(13.5f);
            input.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_rename));
            input.setSingleLine(true);
            input.setInputType(InputType.TYPE_CLASS_TEXT);
            input.setImeOptions(EditorInfo.IME_ACTION_DONE);
            input.setPadding(dp(10), dp(7), dp(10), dp(7));
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            ilp.leftMargin = dp(8);
            input.setLayoutParams(ilp);
            input.setOnEditorActionListener((v, actionId, event) -> {
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    commitPoolRename(pool.id);
                    return true;
                }
                return false;
            });
            header.addView(input);
            renamePoolInput = input;
            header.addView(makeIconBtn(tc, R.drawable.ic_check, 0xFFFFFFFF, R.drawable.bg_editbtn_ok,
                    getString(R.string.cd_rename), v -> commitPoolRename(pool.id)));
            header.addView(makeIconBtn(tc, R.drawable.ic_close, colorIcon, R.drawable.bg_editbtn,
                    getString(R.string.btn_cancel), v -> {
                        editPoolId = null;
                        renamePoolInput = null;
                        renderAccounts();
                    }));
            header.post(() -> {
                input.requestFocus();
                input.selectAll();
            });
            outer.addView(header);
            return outer;
        }

        LinearLayout info = new LinearLayout(tc);
        info.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ilp.leftMargin = dp(10);
        ilp.rightMargin = dp(4);
        info.setLayoutParams(ilp);

        TextView tvName = new TextView(tc);
        tvName.setText(pool.name);
        tvName.setTextColor(textPrimary);
        tvName.setTextSize(14f);
        tvName.setTypeface(Typeface.DEFAULT_BOLD);
        tvName.setMaxLines(1);
        tvName.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(tvName);

        String subLine;
        MergedPoolStore.PoolMemberStats activeSt = pool.memberStats.get(String.valueOf(activeMember.id));
        if (unavailThreads > 0) {
            subLine = activeMember.name + getString(R.string.pool_sub_unavail_fmt, unavailThreads);
        } else if (MergedPoolStore.areAllWeeklyQuotasExhausted(pool, now) && MergedPoolStore.isBalanceApproved(pool, now)) {
            subLine = getString(R.string.pool_sub_balance_fmt, activeMember.name);
        } else if (activeSt != null && activeSt.weeklyPercentUsed >= 0) {
            subLine = MergedPoolStore.isWeeklyExhausted(activeSt, now)
                    ? getString(R.string.pool_bar_empty_short_fmt, activeMember.name)
                    : getString(R.string.pool_sub_weekly_fmt, activeMember.name,
                            Math.max(0, 100 - MergedPoolStore.effectiveWeeklyPercent(activeSt, now)));
        } else if (cooled > 0) {
            subLine = getString(R.string.pool_sub_cool_short_fmt, activeMember.name, cooled);
        } else {
            subLine = getString(R.string.pool_sub_ready_short_fmt, activeMember.name, healthy);
        }
        TextView tvSub = new TextView(tc);
        tvSub.setText(subLine);
        tvSub.setTextColor(unavailThreads > 0 ? 0xFFF87171 : textMuted);
        tvSub.setTextSize(11.5f);
        tvSub.setPadding(0, dp(2), 0, 0);
        tvSub.setMaxLines(1);
        tvSub.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(tvSub);
        header.addView(info);

        TextView btnExpand = new TextView(tc);
        btnExpand.setText(expanded ? "▾" : "▸");
        btnExpand.setTextColor(grayText);
        btnExpand.setTextSize(12f);
        btnExpand.setGravity(Gravity.CENTER);
        btnExpand.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_editbtn));
        LinearLayout.LayoutParams expLp = new LinearLayout.LayoutParams(dp(26), dp(26));
        expLp.leftMargin = dp(4);
        btnExpand.setLayoutParams(expLp);
        btnExpand.setOnClickListener(v -> togglePoolExpanded(pool.id));
        header.addView(btnExpand);

        ImageButton btnMore = makeIconBtn(tc, R.drawable.ic_more, colorIcon, R.drawable.bg_rail_btn,
                getString(R.string.cd_more_actions), v -> showPoolCardMenu(v, pool));
        LinearLayout.LayoutParams moreLp = new LinearLayout.LayoutParams(dp(28), dp(28));
        moreLp.leftMargin = dp(4);
        btnMore.setLayoutParams(moreLp);
        header.addView(btnMore);

        header.setOnClickListener(v -> activateMergedPool(pool.id));
        header.setOnLongClickListener(v -> {
            togglePoolExpanded(pool.id);
            return true;
        });
        outer.addView(header);

        if (expanded) {
            LinearLayout subWrap = new LinearLayout(tc);
            subWrap.setOrientation(LinearLayout.VERTICAL);
            subWrap.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_card));
            subWrap.setPadding(dp(8), dp(6), dp(6), dp(6));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.leftMargin = dp(12);
            slp.topMargin = dp(4);
            subWrap.setLayoutParams(slp);

            for (Account m : members) {
                subWrap.addView(makeExpandedPoolMemberRow(tc, pool, m, curId, now, textPrimary, textMuted));
            }

            LinearLayout foot = new LinearLayout(tc);
            foot.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            flp.topMargin = dp(4);
            foot.setLayoutParams(flp);

            TextView btnEdit = new TextView(tc);
            btnEdit.setText(R.string.pool_btn_edit_members);
            btnEdit.setTextColor(grayText);
            btnEdit.setTextSize(10.5f);
            btnEdit.setTypeface(null, Typeface.BOLD);
            btnEdit.setGravity(Gravity.CENTER);
            btnEdit.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_editbtn));
            btnEdit.setPadding(dp(6), dp(5), dp(6), dp(5));
            LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            elp.rightMargin = dp(5);
            btnEdit.setLayoutParams(elp);
            btnEdit.setOnClickListener(v -> showEditMergedPoolDialog(pool));
            foot.addView(btnEdit);

            TextView btnDissolve = new TextView(tc);
            btnDissolve.setText(R.string.pool_btn_dissolve);
            btnDissolve.setTextColor(0xFFFFFFFF);
            btnDissolve.setTextSize(10.5f);
            btnDissolve.setTypeface(null, Typeface.BOLD);
            btnDissolve.setGravity(Gravity.CENTER);
            btnDissolve.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_delbtn_ok));
            btnDissolve.setPadding(dp(6), dp(5), dp(6), dp(5));
            btnDissolve.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            btnDissolve.setOnClickListener(v -> confirmDissolveMergedPool(pool));
            foot.addView(btnDissolve);

            subWrap.addView(foot);
            outer.addView(subWrap);
        }
        return outer;
    }

    private View makeExpandedPoolMemberRow(Context tc, MergedPoolStore.MergedAccountPool pool, Account m,
                                           long curId, long now, int textPrimary, int textMuted) {
        boolean isCur = m.id == curId;
        boolean cooled = MergedPoolStore.isInCooldown(pool, m.id, now);
        MergedPoolStore.PoolMemberStats st = pool.memberStats.get(String.valueOf(m.id));
        int uses = st != null ? st.dispatchCount : 0;

        LinearLayout row = new LinearLayout(tc);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        if (isCur) row.setBackground(ContextCompat.getDrawable(tc, R.drawable.bg_row_active));
        row.setPadding(dp(6), dp(5), dp(4), dp(5));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(3);
        row.setLayoutParams(rlp);

        row.addView(makeTile(tc, m, dp(26), 12f));

        LinearLayout info = new LinearLayout(tc);
        info.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ilp.leftMargin = dp(7);
        ilp.rightMargin = dp(4);
        info.setLayoutParams(ilp);

        TextView tvName = new TextView(tc);
        tvName.setText(m.name);
        tvName.setTextColor(textPrimary);
        tvName.setTextSize(12f);
        tvName.setTypeface(null, isCur ? Typeface.BOLD : Typeface.NORMAL);
        tvName.setMaxLines(1);
        tvName.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(tvName);

        int tier = MergedPoolStore.classifyMemberTier(pool, m.id, now);
        String dot = tier == MergedPoolStore.TIER_EXHAUSTED ? ("🔴 " + getString(R.string.pool_member_cool))
                : (tier == MergedPoolStore.TIER_BALANCE_ONLY ? ("🟡 " + (isCur ? getString(R.string.pool_member_active) : getString(R.string.pool_member_idle)))
                : (isCur ? ("🔵 " + getString(R.string.pool_member_active)) : ("🟢 " + getString(R.string.pool_member_idle))));
        StringBuilder meta = new StringBuilder(dot);
        if (st != null && st.weeklyPercentUsed >= 0) {
            if (MergedPoolStore.isWeeklyExhausted(st, now)) {
                meta.append(" · ").append(getString(R.string.pool_member_weekly_done));
            } else {
                int rem = Math.max(0, 100 - MergedPoolStore.effectiveWeeklyPercent(st, now));
                meta.append(" · ").append(getString(R.string.pool_member_weekly_rem_fmt, rem));
            }
            if (st.topupBalance > 0L) {
                meta.append(" · ").append(getString(R.string.pool_member_has_balance));
            }
        } else {
            meta.append(" · ").append(getString(R.string.pool_member_uses_fmt, uses));
        }
        TextView tvMeta = new TextView(tc);
        tvMeta.setText(meta.toString());
        tvMeta.setTextColor(tier == MergedPoolStore.TIER_EXHAUSTED ? 0xFFF87171
                : (tier == MergedPoolStore.TIER_BALANCE_ONLY ? 0xFFF59E0B : textMuted));
        tvMeta.setTextSize(10f);
        tvMeta.setMaxLines(1);
        tvMeta.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(tvMeta);
        row.addView(info);

        if (cooled) {
            TextView btnUncool = new TextView(tc);
            btnUncool.setText(R.string.pool_btn_clear_cool);
            btnUncool.setTextColor(0xFFFFFFFF);
            btnUncool.setTextSize(9.5f);
            btnUncool.setTypeface(null, Typeface.BOLD);
            btnUncool.setBackground(makePillDrawable(0xFFD97706, 6));
            btnUncool.setPadding(dp(6), dp(3), dp(6), dp(3));
            btnUncool.setOnClickListener(v -> {
                mergedPools.clearMemberCooldown(pool.id, m.id);
                renderAccounts();
                refreshMergedPoolBar();
                MergedPoolStore.MergedAccountPool fp = mergedPools.getPool(pool.id);
                if (fp != null && currentWebView != null) syncQuotaGuardForWebView(currentWebView, fp, store.getCurrentId());
                toast(getString(R.string.toast_pool_cool_cleared_fmt, m.name));
            });
            row.addView(btnUncool);
        }

        int colorIcon = ContextCompat.getColor(tc, R.color.icon_primary);
        row.addView(makeIconBtn(tc, R.drawable.ic_settings, colorIcon, R.drawable.bg_rail_btn,
                getString(R.string.cd_config), v -> openConfig(m.id)));

        row.setOnClickListener(v -> {
            mergedPools.setActivePoolId(pool.id);
            mergedPools.setPoolActiveMember(pool.id, m.id);
            switchTo(m.id, false);
        });
        return row;
    }

    private void togglePoolExpanded(String poolId) {
        if (!expandedPoolIds.add(poolId)) expandedPoolIds.remove(poolId);
        renderAccounts();
    }

    private void activateMergedPool(String poolId) {
        if (mergedPools == null) return;
        MergedPoolStore.MergedAccountPool pool = mergedPools.getPool(poolId);
        if (pool == null || pool.memberAccountIds.isEmpty()) return;
        mergedPools.setActivePoolId(pool.id);
        long targetId = pool.memberAccountIds.contains(pool.activeAccountId)
                ? pool.activeAccountId : pool.memberAccountIds.get(0);
        if (store.getCurrentId() != targetId) {
            switchTo(targetId, false);
        } else {
            refreshMergedPoolBar();
            if (drawerLayout != null && drawerLayout.isDrawerOpen(drawerContent)) {
                drawerLayout.closeDrawer(drawerContent);
            }
        }
    }

    private void refreshMergedPoolBar() {
        if (mergedPoolBar == null) return;
        MergedPoolStore.MergedAccountPool pool = getCurrentMergedPool();
        if (pool == null) {
            mergedPoolBar.setVisibility(View.GONE);
            if (mergedQuotaBanner != null) mergedQuotaBanner.setVisibility(View.GONE);
            return;
        }
        long curId = store.getCurrentId();
        Account acct = store.findById(curId);
        long now = System.currentTimeMillis();
        int healthy = mergedPools.countHealthyMembers(pool, now);
        mergedPoolBar.setVisibility(View.VISIBLE);
        if (poolBarTitle != null) poolBarTitle.setText(pool.name);
        if (btnPoolActiveMember != null) {
            String acctName = acct != null ? acct.name : ("Muse " + curId);
            MergedPoolStore.PoolMemberStats curSt = pool.memberStats.get(String.valueOf(curId));
            if (MergedPoolStore.areAllWeeklyQuotasExhausted(pool, now) && MergedPoolStore.isBalanceApproved(pool, now)) {
                btnPoolActiveMember.setText(getString(R.string.pool_bar_balance_short_fmt, acctName));
            } else if (curSt != null && curSt.weeklyPercentUsed >= 0) {
                if (MergedPoolStore.isWeeklyExhausted(curSt, now)) {
                    btnPoolActiveMember.setText(getString(R.string.pool_bar_empty_short_fmt, acctName));
                } else {
                    int rem = Math.max(0, 100 - MergedPoolStore.effectiveWeeklyPercent(curSt, now));
                    btnPoolActiveMember.setText(getString(R.string.pool_bar_weekly_short_fmt, acctName, rem));
                }
            } else {
                btnPoolActiveMember.setText(getString(R.string.pool_bar_active_fmt,
                        acctName, healthy, pool.memberAccountIds.size()));
            }
        }
        if (mergedQuotaBanner != null && (!pool.id.equals(activeQuotaPoolId) || activeQuotaAccountId != curId)) {
            mergedQuotaBanner.setVisibility(View.GONE);
        }
    }

    private Map<Long, String> buildPoolAccountNameMap(MergedPoolStore.MergedAccountPool pool) {
        Map<Long, String> names = new HashMap<>();
        if (pool == null || store == null) return names;
        for (Long id : pool.memberAccountIds) {
            if (id == null) continue;
            Account a = store.findById(id);
            names.put(id, a != null ? a.name : ("Muse " + id));
        }
        for (MergedPoolStore.MergedPoolThread t : pool.threads) {
            if (t == null || names.containsKey(t.accountId)) continue;
            Account a = store.findById(t.accountId);
            if (a != null) names.put(t.accountId, a.name);
            else if (t.accountNameSnapshot != null && !t.accountNameSnapshot.isEmpty()) {
                names.put(t.accountId, t.accountNameSnapshot);
            } else {
                names.put(t.accountId, "Muse " + t.accountId);
            }
        }
        return names;
    }

    private Map<Long, Boolean> buildPoolMemberLoggedMap(MergedPoolStore.MergedAccountPool pool) {
        Map<Long, Boolean> loggedMap = new HashMap<>();
        if (pool == null || store == null) return loggedMap;
        for (Long id : pool.memberAccountIds) {
            if (id == null) continue;
            Account a = store.findById(id);
            if (a != null) loggedMap.put(id, a.logged);
        }
        return loggedMap;
    }

    private int countPoolUnavailableThreads(MergedPoolStore.MergedAccountPool pool) {
        if (pool == null || pool.threads.isEmpty()) return 0;
        Set<Long> memberSet = new HashSet<>(pool.memberAccountIds);
        Map<Long, Boolean> loggedMap = buildPoolMemberLoggedMap(pool);
        int count = 0;
        for (MergedPoolStore.MergedPoolThread t : pool.threads) {
            if (t == null) continue;
            if (t.chatUrl != null && t.chatUrl.toLowerCase(Locale.ROOT).endsWith("/thread/new")) continue;
            if (!MergedPoolBridgeHelper.resolveEffectiveUnavailableReason(t, memberSet, loggedMap).isEmpty()) {
                count++;
            }
        }
        return count;
    }

    private void injectPoolHistoryIntoWebView(WebView wv, MergedPoolStore.MergedAccountPool pool) {
        if (wv == null || pool == null) return;
        Set<Long> memberSet = new HashSet<>(pool.memberAccountIds);
        wv.evaluateJavascript(MergedPoolBridgeHelper.buildInjectMergedHistoryScript(
                pool.name, pool.threads, wv.getUrl(),
                buildPoolAccountNameMap(pool), memberSet, buildPoolMemberLoggedMap(pool),
                isEffectiveChinese()), null);
    }

    private void syncCurrentWebViewPoolHistory() {
        if (currentWebView == null || mergedPools == null || store == null) return;
        MergedPoolStore.MergedAccountPool pool = getCurrentMergedPool();
        if (pool != null) injectPoolHistoryIntoWebView(currentWebView, pool);
    }

    private String resolveAccountName(long accountId) {
        Account a = store != null ? store.findById(accountId) : null;
        return a != null ? a.name : "";
    }

    private boolean hasHealthyBackupMember(MergedPoolStore.MergedAccountPool pool, long excludeAccountId, long nowMs) {
        if (pool == null) return false;
        for (Long id : pool.memberAccountIds) {
            if (id != null && id != excludeAccountId && !MergedPoolStore.isInCooldown(pool, id, nowMs)) {
                return true;
            }
        }
        return false;
    }

    private WebView prepareOffscreenPoolWebView(Account targetAcct) {
        if (targetAcct == null) return null;
        Account curAcct = store.findById(store.getCurrentId());
        String curKey = ProxyHelper.normalizedProxyKey(curAcct != null ? curAcct.proxy : "");
        String tgtKey = ProxyHelper.normalizedProxyKey(targetAcct.proxy);
        // 不同代理出口禁止离屏预加载（会改写全局 ProxyController 导致当前前台账号串 IP），
        // 返回 null 交由调用方先原子切号、待代理就绪后再安全加载目标页面。
        if (!tgtKey.equals(curKey)) {
            return null;
        }
        WebView targetWv = getOrCreateWebView(targetAcct);
        if (targetWv == null) return null;
        if (targetWv != currentWebView) {
            targetWv.setVisibility(View.INVISIBLE);
            if (currentWebView != null) {
                currentWebView.setVisibility(View.VISIBLE);
                currentWebView.bringToFront();
            }
        }
        targetWv.onResume();
        targetWv.evaluateJavascript(MergedPoolBridgeHelper.buildSetPausedScript(false), null);
        return targetWv;
    }

    private void syncQuotaGuardForWebView(WebView wv, MergedPoolStore.MergedAccountPool pool, long accountId) {
        if (wv == null || pool == null || mergedPools == null) return;
        MergedPoolStore.QuotaDecision dec = mergedPools.evaluateQuotaAction(pool.id, accountId, System.currentTimeMillis());
        String mode = "allow";
        if (MergedPoolStore.QUOTA_ACTION_SILENT_SWITCH_WEEKLY.equals(dec.action)) {
            mode = pool.autoHandoffOnQuota ? "switch_weekly" : "allow";
        } else if (MergedPoolStore.QUOTA_ACTION_CONFIRM_BALANCE.equals(dec.action)) {
            mode = "confirm_balance";
        } else if (MergedPoolStore.QUOTA_ACTION_SILENT_SWITCH_BALANCE.equals(dec.action)) {
            mode = pool.autoHandoffOnQuota ? "switch_balance" : "allow";
        } else if (MergedPoolStore.QUOTA_ACTION_ALL_EXHAUSTED.equals(dec.action)) {
            mode = "exhausted";
        }
        wv.evaluateJavascript(MergedPoolBridgeHelper.buildSetQuotaGuardScript(mode), null);
    }

    private void probeOtherWarmMembersQuota(MergedPoolStore.MergedAccountPool pool, long excludeAccountId) {
        if (pool == null) return;
        long now = System.currentTimeMillis();
        for (Long mid : pool.memberAccountIds) {
            if (mid == null || mid == excludeAccountId) continue;
            WebView otherWv = webViews.get(mid);
            if (otherWv == null || !Boolean.TRUE.equals(webLoaded.get((int) mid.longValue()))) continue;
            MergedPoolStore.PoolMemberStats st = pool.memberStats.get(String.valueOf(mid));
            if (st != null && st.quotaCheckedAtMs > 0L && (now - st.quotaCheckedAtMs) < 60_000L) continue;
            otherWv.evaluateJavascript(MergedPoolBridgeHelper.buildProbeQuotaScript(true), null);
        }
    }

    private void switchMergedPoolToMemberSilently(String poolId, long targetAccountId, boolean openNewThread) {
        if (mergedPools == null || targetAccountId <= 0L || store.getCurrentId() == targetAccountId) return;
        Account targetAcct = store.findById(targetAccountId);
        if (targetAcct == null) return;
        mergedPools.setActivePoolId(poolId);
        mergedPools.setPoolActiveMember(poolId, targetAccountId);
        String targetUrl = openNewThread ? MergedPoolBridgeHelper.NEW_THREAD_URL : null;
        WebView targetWv = prepareOffscreenPoolWebView(targetAcct);
        if (targetWv == null) {
            switchTo(targetAccountId, false);
            if (targetUrl != null && currentWebView != null) {
                applyProxyAndLoadUrl(currentWebView, targetAccountId, targetUrl);
            }
            renderAccounts();
            refreshMergedPoolBar();
            return;
        }
        if (targetUrl != null) {
            AtomicBoolean revealed = new AtomicBoolean(false);
            Runnable reveal = () -> {
                if (!revealed.compareAndSet(false, true) || isFinishing() || isDestroyed()) return;
                pendingPreloadReveals.remove(targetAccountId);
                switchTo(targetAccountId, false);
                renderAccounts();
                refreshMergedPoolBar();
            };
            pendingPreloadReveals.put(targetAccountId, reveal);
            loadUrlWithAccountHeaders(targetWv, targetAccountId, targetUrl);
            mainHandler.postDelayed(reveal, 3800L);
        } else {
            switchTo(targetAccountId, false);
            renderAccounts();
            refreshMergedPoolBar();
        }
    }

    private void syncWebViewPoolBridge(WebView wv, long accountId) {
        if (wv == null || mergedPools == null) return;
        String url = wv.getUrl();
        if (url != null && !url.isEmpty() && !MuseUrlHelper.isMusePage(url)) return;
        MergedPoolStore.MergedAccountPool pool = mergedPools.findPoolForAccount(accountId);
        if (pool == null) {
            wv.evaluateJavascript(MergedPoolBridgeHelper.buildStopScript(), null);
            return;
        }
        wv.evaluateJavascript(MergedPoolBridgeHelper.buildStartBridgeScript(pool.id, pool.name, accountId), null);
        syncQuotaGuardForWebView(wv, pool, accountId);
        if (!pool.threads.isEmpty()) {
            injectPoolHistoryIntoWebView(wv, pool);
        }
    }

    private void onWebViewPoolUrlChanged(long accountId, String url) {
        if (mergedPools == null || url == null || !MuseUrlHelper.isMusePage(url)) return;
        MergedPoolStore.MergedAccountPool pool = mergedPools.findPoolForAccount(accountId);
        if (pool == null) return;
        mergedPools.upsertThread(pool.id, accountId, resolveAccountName(accountId), url, null, 0L, null, null, System.currentTimeMillis());
    }

    private void onWebViewPoolPageFinished(WebView view, long accountId, String url) {
        if (mergedPools == null || view == null) return;
        MergedPoolStore.MergedAccountPool pool = mergedPools.findPoolForAccount(accountId);
        if (pool == null) return;
        syncWebViewPoolBridge(view, accountId);
        mergedPools.upsertThread(pool.id, accountId, resolveAccountName(accountId), url, null, 0L, null, null, System.currentTimeMillis());
        if (url != null && url.contains("/thread/")) {
            PendingPoolStitch pending = pendingPoolStitches.get(accountId);
            if (pending != null) {
                deliverPendingPoolStitchToWebView(view, accountId, pending);
            } else {
                Runnable preloadReveal = pendingPreloadReveals.remove(accountId);
                if (preloadReveal != null) {
                    mainHandler.postDelayed(() -> {
                        if (!isFinishing() && !isDestroyed()) preloadReveal.run();
                    }, 160L);
                }
            }
        }
    }

    private void handlePoolBridgeEvent(long accountId, MergedPoolBridgeHelper.ParsedPoolEvent ev) {
        if (isFinishing() || isDestroyed() || mergedPools == null) return;
        if ("HANDOFF_SNAPSHOT".equals(ev.type) && !ev.token.isEmpty()) {
            PoolHandoffWaiter waiter = pendingPoolHandoffs.remove(ev.token);
            if (waiter != null) waiter.onSnapshot(ev);
            return;
        }
        MergedPoolStore.MergedAccountPool pool = mergedPools.findPoolForAccount(accountId);
        if (pool == null) return;

        if ("NEW_CHAT_REQUEST".equals(ev.type)) {
            startMergedPoolNewChat(pool.id);
        } else if ("THREAD_TITLE".equals(ev.type) && !ev.url.isEmpty() && !ev.title.isEmpty()) {
            mergedPools.upsertThread(pool.id, accountId, resolveAccountName(accountId), ev.url, ev.title, 0L, null, null, System.currentTimeMillis());
            if (currentWebView != null) {
                MergedPoolStore.MergedAccountPool fresh = mergedPools.getPool(pool.id);
                if (fresh != null) injectPoolHistoryIntoWebView(currentWebView, fresh);
            }
        } else if ("HISTORY_SYNC".equals(ev.type)) {
            int changed = mergedPools.syncScrapedThreads(pool.id, accountId, resolveAccountName(accountId), ev.historyItems, System.currentTimeMillis());
            if (changed > 0 && currentWebView != null) {
                MergedPoolStore.MergedAccountPool fresh = mergedPools.getPool(pool.id);
                if (fresh != null) injectPoolHistoryIntoWebView(currentWebView, fresh);
            }
        } else if ("OPEN_THREAD".equals(ev.type) && ev.accountId > 0L && !ev.url.isEmpty()) {
            openMergedPoolThread(pool.id, ev.accountId, ev.url);
        } else if ("OPEN_UNAVAILABLE_THREAD".equals(ev.type)) {
            showUnavailablePoolThreadDialog(pool, ev.threadId, ev.accountId, ev.url, ev.title, ev.detail, ev.acct);
        } else if ("THREAD_UNAVAILABLE".equals(ev.type) && !ev.url.isEmpty()) {
            if (mergedPools.markThreadUnavailable(pool.id, accountId, ev.url,
                    MergedPoolStore.REASON_THREAD_MISSING, resolveAccountName(accountId), System.currentTimeMillis())) {
                renderAccounts();
                syncCurrentWebViewPoolHistory();
            }
        } else if ("QUOTA_STATUS".equals(ev.type)) {
            long now = System.currentTimeMillis();
            mergedPools.updateMemberQuota(pool.id, accountId,
                    ev.weeklyPercentUsed, ev.weeklyQuotaStatus, ev.weeklyResetAtMs,
                    ev.topupBalance, ev.topupTotal, ev.usageLabel, ev.topupLabel, now);
            MergedPoolStore.MergedAccountPool fresh = mergedPools.getPool(pool.id);
            if (fresh == null) return;
            renderAccounts();
            refreshMergedPoolBar();
            WebView wv = webViews.get(accountId);
            if (wv != null) syncQuotaGuardForWebView(wv, fresh, accountId);
            if (store.getCurrentId() == accountId) {
                if (ev.weeklyPercentUsed >= 85) {
                    probeOtherWarmMembersQuota(fresh, accountId);
                }
                MergedPoolStore.QuotaDecision dec = mergedPools.evaluateQuotaAction(fresh.id, accountId, now);
                if (MergedPoolStore.QUOTA_ACTION_SILENT_SWITCH_WEEKLY.equals(dec.action)
                        && fresh.autoHandoffOnQuota && !poolHandoffBusy
                        && dec.recommendedAccountId > 0L && dec.recommendedAccountId != accountId) {
                    String curUrl = currentWebView != null ? currentWebView.getUrl() : "";
                    boolean onBlankNew = curUrl == null || curUrl.isEmpty()
                            || curUrl.endsWith("/thread/new")
                            || curUrl.matches("^https?://[^/]+/?$");
                    if (onBlankNew && (now - lastAutoHandoffAtMs) >= 8_000L) {
                        lastAutoHandoffAtMs = now;
                        switchMergedPoolToMemberSilently(fresh.id, dec.recommendedAccountId, curUrl != null && curUrl.endsWith("/thread/new"));
                    }
                } else if (MergedPoolStore.QUOTA_ACTION_CONFIRM_BALANCE.equals(dec.action)) {
                    showPoolBalanceWarningBanner(fresh, accountId);
                } else if (MergedPoolStore.QUOTA_ACTION_OK.equals(dec.action) && activeQuotaBalanceConfirmMode) {
                    activeQuotaPoolId = null;
                    activeQuotaBalanceConfirmMode = false;
                    if (mergedQuotaBanner != null) mergedQuotaBanner.setVisibility(View.GONE);
                }
            }
        } else if ("PRE_SEND_GUARD".equals(ev.type) || "QUOTA_DETECTED".equals(ev.type)) {
            handlePoolQuotaOrPreSend(pool, accountId, ev);
        }
    }

    private void handlePoolQuotaOrPreSend(MergedPoolStore.MergedAccountPool pool, long accountId,
                                          MergedPoolBridgeHelper.ParsedPoolEvent ev) {
        if (pool == null || mergedPools == null) return;
        long now = System.currentTimeMillis();
        boolean isPreSend = "PRE_SEND_GUARD".equals(ev.type);
        if (!isPreSend) {
            // 实时命中 out_of_credits / 429 / 402：若当前账号此前仍被视为周额可用，则立即标为本轮额度受限
            MergedPoolStore.PoolMemberStats curSt = pool.memberStats.get(String.valueOf(accountId));
            int prevTier = MergedPoolStore.classifyMemberTier(pool, accountId, now);
            if (prevTier <= MergedPoolStore.TIER_WEEKLY_UNKNOWN) {
                mergedPools.updateMemberQuota(pool.id, accountId, 100, "EXHAUSTED",
                        curSt != null ? curSt.weeklyResetAtMs : 0L,
                        curSt != null ? curSt.topupBalance : 0L,
                        curSt != null ? curSt.topupTotal : -1L,
                        curSt != null ? curSt.usageLabel : "",
                        curSt != null ? curSt.topupLabel : "", now);
            }
        }
        MergedPoolStore.MergedAccountPool fresh = mergedPools.getPool(pool.id);
        if (fresh == null) return;
        if (currentWebView != null && store.getCurrentId() == accountId) {
            syncQuotaGuardForWebView(currentWebView, fresh, accountId);
        }
        probeOtherWarmMembersQuota(fresh, accountId);
        MergedPoolStore.QuotaDecision dec = mergedPools.evaluateQuotaAction(fresh.id, accountId, now);

        if ((MergedPoolStore.QUOTA_ACTION_SILENT_SWITCH_WEEKLY.equals(dec.action)
                || MergedPoolStore.QUOTA_ACTION_SILENT_SWITCH_BALANCE.equals(dec.action))
                && fresh.autoHandoffOnQuota
                && !poolHandoffBusy
                && store.getCurrentId() == accountId
                && (now - lastAutoHandoffAtMs) >= 12_000L
                && dec.recommendedAccountId > 0L && dec.recommendedAccountId != accountId) {
            lastAutoHandoffAtMs = now;
            String reason = MergedPoolStore.QUOTA_ACTION_SILENT_SWITCH_WEEKLY.equals(dec.action)
                    ? "auto_weekly" : "auto_balance";
            performMergedPoolHandoff(fresh.id, true, reason, true, ev.userDraft);
            return;
        }

        if (MergedPoolStore.QUOTA_ACTION_CONFIRM_BALANCE.equals(dec.action) && store.getCurrentId() == accountId) {
            showBalanceConsumptionConfirmDialog(fresh, accountId, dec, ev.userDraft, isPreSend, null);
            return;
        }

        if (MergedPoolStore.QUOTA_ACTION_ALL_EXHAUSTED.equals(dec.action)) {
            showPoolQuotaBanner(fresh, accountId, getString(R.string.pool_all_exhausted_banner));
            return;
        }

        // 若因状态尚未同步导致 dec 仍为 OK，但实际收到了 QUOTA_DETECTED 且有其他健康/周额备份号，同样自动无感切换
        if (!isPreSend && fresh.autoHandoffOnQuota && !poolHandoffBusy
                && store.getCurrentId() == accountId
                && (now - lastAutoHandoffAtMs) >= 12_000L
                && hasHealthyBackupMember(fresh, accountId, now)) {
            lastAutoHandoffAtMs = now;
            performMergedPoolHandoff(fresh.id, true, "auto_quota", true, ev.userDraft);
        } else if (!isPreSend) {
            showPoolQuotaBanner(fresh, accountId, ev.detail);
        }
    }

    private void showPoolBalanceWarningBanner(MergedPoolStore.MergedAccountPool pool, long accountId) {
        if (store.getCurrentId() != accountId || mergedQuotaBanner == null) return;
        activeQuotaPoolId = pool.id;
        activeQuotaAccountId = accountId;
        activeQuotaBalanceConfirmMode = true;
        if (poolQuotaText != null) poolQuotaText.setText(R.string.pool_balance_banner_text);
        if (btnPoolQuotaAction != null) {
            btnPoolQuotaAction.setText(R.string.pool_balance_banner_action);
            setViewEnabledVisual(btnPoolQuotaAction, true);
        }
        mergedQuotaBanner.setVisibility(View.VISIBLE);
    }

    private void showBalanceConsumptionConfirmDialog(MergedPoolStore.MergedAccountPool pool, long accountId,
                                                     MergedPoolStore.QuotaDecision dec, String draftText,
                                                     boolean resumeSendOnConfirm, Runnable onApprovedOverride) {
        if (poolBalanceDialogShowing || isFinishing() || isDestroyed() || mergedPools == null) return;
        poolBalanceDialogShowing = true;
        long now = System.currentTimeMillis();
        StringBuilder details = new StringBuilder();
        for (Long mid : pool.memberAccountIds) {
            Account a = store.findById(mid);
            String name = a != null ? a.name : ("Muse " + mid);
            MergedPoolStore.PoolMemberStats st = pool.memberStats.get(String.valueOf(mid));
            details.append("• ").append(name).append("：");
            details.append(getString(R.string.pool_member_weekly_done));
            if (st != null && st.topupBalance > 0L) {
                if (st.topupLabel != null && !st.topupLabel.isEmpty()) {
                    details.append(" · ").append(st.topupLabel);
                } else {
                    details.append(" · ").append(getString(R.string.pool_member_has_balance));
                }
            }
            details.append("\n");
        }
        String body = getString(R.string.pool_balance_dialog_body_fmt, pool.name, details.toString().trim());
        new AlertDialog.Builder(this)
                .setTitle(R.string.pool_balance_dialog_title)
                .setMessage(body)
                .setPositiveButton(R.string.pool_balance_dialog_confirm, (dlg, which) -> {
                    poolBalanceDialogShowing = false;
                    mergedPools.approveBalanceConsumption(pool.id, System.currentTimeMillis());
                    activeQuotaPoolId = null;
                    activeQuotaBalanceConfirmMode = false;
                    if (mergedQuotaBanner != null) mergedQuotaBanner.setVisibility(View.GONE);
                    MergedPoolStore.MergedAccountPool updated = mergedPools.getPool(pool.id);
                    renderAccounts();
                    refreshMergedPoolBar();
                    toast(getString(R.string.toast_pool_balance_approved));
                    if (onApprovedOverride != null) {
                        onApprovedOverride.run();
                        return;
                    }
                    if (updated == null) return;
                    if (dec != null && dec.recommendedAccountId > 0L && dec.recommendedAccountId != accountId) {
                        performMergedPoolHandoff(updated.id, false, "balance_mode", resumeSendOnConfirm, draftText);
                    } else if (currentWebView != null && store.getCurrentId() == accountId) {
                        syncQuotaGuardForWebView(currentWebView, updated, accountId);
                        if (resumeSendOnConfirm) {
                            mainHandler.postDelayed(() -> {
                                if (currentWebView != null && store.getCurrentId() == accountId) {
                                    currentWebView.evaluateJavascript(MergedPoolBridgeHelper.buildTriggerSendScript(), null);
                                }
                            }, 160L);
                        }
                    }
                })
                .setNegativeButton(R.string.pool_balance_dialog_cancel, (dlg, which) -> {
                    poolBalanceDialogShowing = false;
                    showPoolBalanceWarningBanner(pool, accountId);
                })
                .setOnCancelListener(d -> poolBalanceDialogShowing = false)
                .show();
    }

    private void showPoolQuotaBanner(MergedPoolStore.MergedAccountPool pool, long accountId, String detail) {
        if (store.getCurrentId() != accountId || mergedQuotaBanner == null) return;
        activeQuotaPoolId = pool.id;
        activeQuotaAccountId = accountId;
        activeQuotaBalanceConfirmMode = false;
        Account cur = store.findById(accountId);
        String curName = cur != null ? cur.name : ("Muse " + accountId);
        long now = System.currentTimeMillis();
        long nextId = 0L;
        for (Long id : pool.memberAccountIds) {
            if (id != accountId && !MergedPoolStore.isInCooldown(pool, id, now)) {
                nextId = id;
                break;
            }
        }
        if (nextId == 0L) {
            for (Long id : pool.memberAccountIds) {
                if (id != accountId) {
                    nextId = id;
                    break;
                }
            }
        }
        Account next = nextId > 0L ? store.findById(nextId) : null;
        String nextName = next != null ? next.name : (nextId > 0L ? ("Muse " + nextId) : "-");
        if (poolQuotaText != null) {
            poolQuotaText.setText(getString(R.string.pool_quota_banner_fmt, curName,
                    detail == null || detail.trim().isEmpty() ? "Quota" : detail.trim()));
        }
        if (btnPoolQuotaAction != null) {
            btnPoolQuotaAction.setText(getString(R.string.pool_quota_banner_action, nextName));
            setViewEnabledVisual(btnPoolQuotaAction, nextId > 0L);
        }
        mergedQuotaBanner.setVisibility(View.VISIBLE);
    }

    private void startMergedPoolNewChat(String poolId) {
        if (mergedPools == null) return;
        MergedPoolStore.MergedAccountPool prePool = mergedPools.getPool(poolId);
        long now = System.currentTimeMillis();
        if (prePool != null
                && MergedPoolStore.areAllWeeklyQuotasExhausted(prePool, now)
                && MergedPoolStore.countBalanceAvailableMembers(prePool, now) > 0
                && !MergedPoolStore.isBalanceApproved(prePool, now)) {
            MergedPoolStore.QuotaDecision dec = mergedPools.evaluateQuotaAction(poolId, store.getCurrentId(), now);
            showBalanceConsumptionConfirmDialog(prePool, store.getCurrentId(), dec, "", false,
                    () -> startMergedPoolNewChat(poolId));
            return;
        }
        try {
            MergedPoolStore.PoolRouteResult route = mergedPools.pickAccountForNewChat(poolId, null, now);
            activeQuotaPoolId = null;
            activeQuotaBalanceConfirmMode = false;
            if (mergedQuotaBanner != null) mergedQuotaBanner.setVisibility(View.GONE);
            Account a = store.findById(route.accountId);
            String name = a != null ? a.name : ("Muse " + route.accountId);
            String msg = route.allInCooldown
                    ? getString(R.string.toast_pool_new_chat_all_cool_fmt, name)
                    : getString(R.string.toast_pool_new_chat_fmt, name);

            if (store.getCurrentId() == route.accountId || a == null) {
                switchTo(route.accountId, false);
                if (currentWebView != null) {
                    loadUrlWithAccountHeaders(currentWebView, route.accountId, MergedPoolBridgeHelper.NEW_THREAD_URL);
                }
                renderAccounts();
                refreshMergedPoolBar();
                toast(msg);
                return;
            }

            // 双缓冲无感切换：同代理账号后台隐藏加载 /thread/new，就绪后单帧原子切换；异代理直接切号并等待代理就绪
            WebView targetWv = prepareOffscreenPoolWebView(a);
            if (targetWv == null) {
                switchTo(route.accountId, false);
                if (currentWebView != null) {
                    applyProxyAndLoadUrl(currentWebView, route.accountId, MergedPoolBridgeHelper.NEW_THREAD_URL);
                }
                renderAccounts();
                refreshMergedPoolBar();
                toast(msg);
                return;
            }
            AtomicBoolean revealed = new AtomicBoolean(false);
            Runnable reveal = () -> {
                if (!revealed.compareAndSet(false, true) || isFinishing() || isDestroyed()) return;
                pendingPreloadReveals.remove(route.accountId);
                switchTo(route.accountId, false);
                renderAccounts();
                refreshMergedPoolBar();
                toast(msg);
            };
            pendingPreloadReveals.put(route.accountId, reveal);
            loadUrlWithAccountHeaders(targetWv, route.accountId, MergedPoolBridgeHelper.NEW_THREAD_URL);
            mainHandler.postDelayed(reveal, 3800L);
        } catch (Exception ex) {
            toast(getString(R.string.toast_pool_error_fmt, ex.getMessage()));
        }
    }

    private void openMergedPoolThread(String poolId, long accountId, String url) {
        if (mergedPools == null) return;
        mergedPools.setActivePoolId(poolId);
        mergedPools.setPoolActiveMember(poolId, accountId);
        String normTarget = url == null ? "" : url.replaceAll("/+$", "");
        if (store.getCurrentId() == accountId) {
            if (currentWebView != null && !normTarget.isEmpty()) {
                String curUrl = currentWebView.getUrl();
                if (curUrl == null || !curUrl.replaceAll("/+$", "").equalsIgnoreCase(normTarget)) {
                    loadUrlWithAccountHeaders(currentWebView, accountId, url);
                }
            }
            renderAccounts();
            refreshMergedPoolBar();
            return;
        }
        Account targetAcct = store.findById(accountId);
        WebView existingWv = webViews.get(accountId);
        String existingUrl = existingWv != null ? existingWv.getUrl() : null;
        boolean alreadyAtUrl = existingWv != null && Boolean.TRUE.equals(webLoaded.get((int) accountId))
                && existingUrl != null && !normTarget.isEmpty()
                && existingUrl.replaceAll("/+$", "").equalsIgnoreCase(normTarget);
        if (alreadyAtUrl || targetAcct == null || normTarget.isEmpty()) {
            switchTo(accountId, false);
            if (currentWebView != null && !normTarget.isEmpty()) {
                String curUrl = currentWebView.getUrl();
                if (curUrl == null || !curUrl.replaceAll("/+$", "").equalsIgnoreCase(normTarget)) {
                    applyProxyAndLoadUrl(currentWebView, accountId, url);
                }
            }
            renderAccounts();
            refreshMergedPoolBar();
            return;
        }
        WebView targetWv = prepareOffscreenPoolWebView(targetAcct);
        if (targetWv == null) {
            switchTo(accountId, false);
            if (currentWebView != null) applyProxyAndLoadUrl(currentWebView, accountId, url);
            renderAccounts();
            refreshMergedPoolBar();
            return;
        }
        AtomicBoolean revealed = new AtomicBoolean(false);
        Runnable reveal = () -> {
            if (!revealed.compareAndSet(false, true) || isFinishing() || isDestroyed()) return;
            pendingPreloadReveals.remove(accountId);
            switchTo(accountId, false);
            renderAccounts();
            refreshMergedPoolBar();
        };
        pendingPreloadReveals.put(accountId, reveal);
        loadUrlWithAccountHeaders(targetWv, accountId, url);
        mainHandler.postDelayed(reveal, 3800L);
    }

    private void performMergedPoolHandoff(String poolId, boolean markFromCooldown, String reason) {
        performMergedPoolHandoff(poolId, markFromCooldown, reason, false, null);
    }

    private void performMergedPoolHandoff(String poolId, boolean markFromCooldown, String reason, boolean autoSend) {
        performMergedPoolHandoff(poolId, markFromCooldown, reason, autoSend, null);
    }

    private void performMergedPoolHandoff(String poolId, boolean markFromCooldown, String reason, boolean autoSend, String overrideDraft) {
        if (mergedPools == null || poolHandoffBusy) return;
        MergedPoolStore.MergedAccountPool pool = mergedPools.getPool(poolId);
        if (pool == null) return;
        if (pool.memberAccountIds.size() < 2) {
            toast(getString(R.string.toast_pool_no_backup));
            return;
        }
        poolHandoffBusy = true;
        long fromId = store.getCurrentId();
        Account fromAcct = store.findById(fromId);
        String fromName = fromAcct != null ? fromAcct.name : ("Muse " + fromId);
        if (!autoSend) {
            toast(getString(R.string.toast_pool_handoff_started));
        }

        final String streamToken = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        StreamedHandoffSession createdSession = null;
        try {
            createdSession = new StreamedHandoffSession(mergedPools.createHandoffWorkDir(pool.id));
            activeMediaStreams.put(streamToken, createdSession);
        } catch (IOException ignored) {
        }
        final StreamedHandoffSession mediaSession = createdSession;

        final AtomicBoolean finished = new AtomicBoolean(false);
        PoolHandoffWaiter finishHandoff = ev -> {
            if (!finished.compareAndSet(false, true)) return;
            activeMediaStreams.remove(streamToken);
            boolean chinese = isEffectiveChinese();
            downloadExecutor.execute(() -> {
                try {
                    List<MergedPoolStore.HandoffTurn> turns = ev != null ? ev.turns : new ArrayList<>();
                    List<MergedPoolStore.ExtractedMediaPayload> media = ev != null ? ev.media : new ArrayList<>();
                    List<File> streamedFiles = mediaSession != null ? mediaSession.snapshotFiles() : Collections.emptyList();
                    List<String> previews = ev != null ? ev.stitchPreviews : Collections.emptyList();
                    String effectiveDraft = (overrideDraft != null && !overrideDraft.trim().isEmpty())
                            ? overrideDraft.trim()
                            : (ev != null ? ev.userDraft : "");
                    MergedPoolStore.SavedHandoffPackage pkg = mergedPools.saveHandoffPackageWithPreSavedMedia(
                            mediaSession != null ? mediaSession.workDir : null,
                            pool.id, pool.name, fromName, turns,
                            streamedFiles, media, previews,
                            ev != null && ev.videoUsedKeyframesOnly,
                            effectiveDraft,
                            chinese);
                    MergedPoolStore.PoolRouteResult route = mergedPools.triggerQuotaHandoff(
                            pool.id, fromId, markFromCooldown, reason,
                            MergedPoolStore.DEFAULT_COOLDOWN_MS, System.currentTimeMillis());

                    List<File> attachFiles = new ArrayList<>(pkg.mediaFiles);
                    if (!turns.isEmpty() && pkg.transcriptFile != null
                            && pkg.transcriptFile.isFile() && pkg.transcriptFile.length() > 0L) {
                        attachFiles.add(pkg.transcriptFile);
                    }

                    runOnUiThread(() -> {
                        if (route.accountId <= 0L) {
                            poolHandoffBusy = false;
                            toast(getString(R.string.toast_pool_no_backup));
                            return;
                        }
                        activeQuotaPoolId = null;
                        if (mergedQuotaBanner != null) mergedQuotaBanner.setVisibility(View.GONE);

                        Account targetAcct = store.findById(route.accountId);
                        String targetName = targetAcct != null ? targetAcct.name : ("Muse " + route.accountId);
                        String revealToken = UUID.randomUUID().toString().replace("-", "").substring(0, 12);

                        AtomicBoolean revealed = new AtomicBoolean(false);
                        Runnable revealAction = () -> {
                            if (!revealed.compareAndSet(false, true) || isFinishing() || isDestroyed()) return;
                            pendingRevealActions.remove(revealToken);
                            poolHandoffBusy = false;
                            switchTo(route.accountId, false);
                            renderAccounts();
                            refreshMergedPoolBar();
                            if (autoSend) {
                                toast(getString(R.string.toast_pool_auto_handoff_fmt, targetName));
                            }
                        };
                        pendingRevealActions.put(revealToken, revealAction);

                        PendingPoolStitch ctx = new PendingPoolStitch(
                                pool.id, fromId, pkg.stitchedHtml, pkg.promptText, attachFiles, revealToken, autoSend);
                        pendingPoolStitches.put(route.accountId, ctx);

                        WebView targetWv = prepareOffscreenPoolWebView(targetAcct);
                        if (targetWv != null) {
                            // 后台预装配完成后由 onHandoffRevealReady 单帧切至前台；7.5s 兜底防止网络慢时卡死
                            loadUrlWithAccountHeaders(targetWv, route.accountId, MergedPoolBridgeHelper.NEW_THREAD_URL);
                            mainHandler.postDelayed(() -> runPendingReveal(revealToken), 7500L);
                        } else {
                            runPendingReveal(revealToken);
                            if (currentWebView != null) {
                                applyProxyAndLoadUrl(currentWebView, route.accountId, MergedPoolBridgeHelper.NEW_THREAD_URL);
                            }
                        }
                    });
                } catch (Exception ex) {
                    runOnUiThread(() -> {
                        poolHandoffBusy = false;
                        toast(getString(R.string.toast_pool_error_fmt, ex.getMessage()));
                    });
                }
            });
        };

        if (currentWebView != null && Boolean.TRUE.equals(webLoaded.get((int) fromId))) {
            pendingPoolHandoffs.put(streamToken, finishHandoff);
            // 256KB 分片流式落盘：视频放宽至 250MB、图片 20MB，峰值内存 < 2MB（超限仍自动截关键帧 PNG）
            currentWebView.evaluateJavascript(
                    MergedPoolBridgeHelper.buildExtractHandoffSnapshotScript(
                            streamToken, 250L * 1024L * 1024L, 20L * 1024L * 1024L), null);
            final long startedAt = SystemClock.uptimeMillis();
            final Runnable[] watchdog = new Runnable[1];
            watchdog[0] = () -> {
                if (finished.get()) return;
                long nowUp = SystemClock.uptimeMillis();
                long lastAct = mediaSession != null ? mediaSession.lastActivityAtMs : startedAt;
                // 活跃超时：只要持续有分片写入就不掐断，连续 12s 无新分片或总耗时达 180s 兜底结束
                if ((nowUp - lastAct) >= 12_000L || (nowUp - startedAt) >= 180_000L) {
                    if (pendingPoolHandoffs.remove(streamToken) != null) {
                        finishHandoff.onSnapshot(null);
                    }
                } else {
                    mainHandler.postDelayed(watchdog[0], 3000L);
                }
            };
            mainHandler.postDelayed(watchdog[0], 4000L);
        } else {
            finishHandoff.onSnapshot(null);
        }
    }

    private void deliverPendingPoolStitchToWebView(WebView wv, long accountId, PendingPoolStitch ctx) {
        if (pendingPoolStitches.remove(accountId) == null || wv == null) return;
        Runnable applyUi = () -> {
            // 注意：双缓冲预装配期间 wv 处于 View.INVISIBLE 后台态，因此校验 webViews.get(accountId) == wv 而非 currentWebView == wv
            if (isFinishing() || isDestroyed() || webViews.get(accountId) != wv) return;
            wv.evaluateJavascript(MergedPoolBridgeHelper.buildStitchHistoryScript(ctx.stitchedHtml, darkTheme), null);
            injectPromptIntoWebView(wv, ctx.promptText, false);
        };
        mainHandler.postDelayed(() -> {
            if (isFinishing() || isDestroyed() || webViews.get(accountId) != wv) return;
            copyTextToClipboard("Muse Continuation", ctx.promptText);
            applyUi.run();
            // SPA 水合可能滞后，1.2 秒后再温和补挂一次顶部缝合气泡（仅手动模式补填输入框，避免自动发送后重复写回草稿）
            mainHandler.postDelayed(() -> {
                if (isFinishing() || isDestroyed() || webViews.get(accountId) != wv) return;
                wv.evaluateJavascript(MergedPoolBridgeHelper.buildStitchHistoryScript(ctx.stitchedHtml, darkTheme), null);
                if (!ctx.autoSend) {
                    wv.evaluateJavascript(
                            "(function(){var t=document.querySelector('textarea');return (t&&t.value&&t.value.length>0)?'1':'0';})()",
                            hasVal -> {
                                if (hasVal == null || !hasVal.contains("1")) {
                                    injectPromptIntoWebView(wv, ctx.promptText, false);
                                }
                            });
                }
            }, 1200L);

            // <=120MB：同源虚拟路径 + shouldInterceptRequest 零 Base64 流式自动挂入，接管后 3s 阅后即焚；
            // >120MB（120MB~250MB 超大视频）：避免 WebView 渲染进程持有过大 Blob，自动切换 FileProvider 零拷贝直填。
            boolean hasMedia = ctx.mediaFiles != null && !ctx.mediaFiles.isEmpty();
            Account target = store.findById(accountId);
            String targetName = target != null ? target.name : ("Muse " + accountId);

            if (hasMedia) {
                long totalMediaBytes = 0L;
                for (File f : ctx.mediaFiles) {
                    if (f != null && f.isFile()) totalMediaBytes += f.length();
                }

                if (totalMediaBytes <= 120L * 1024L * 1024L) {
                    String dlToken = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                    List<File> filesCopy = new ArrayList<>(ctx.mediaFiles);
                    pendingHandoffDownloads.clear();
                    pendingHandoffDownloads.put(dlToken, filesCopy);
                    mainHandler.postDelayed(() -> {
                        List<File> expired = pendingHandoffDownloads.remove(dlToken);
                        if (expired != null && downloadExecutor != null && !downloadExecutor.isShutdown()) {
                            downloadExecutor.execute(() -> MergedPoolStore.deleteTempMediaFiles(expired));
                        }
                    }, 90_000L);
                    String attachJs = MergedPoolBridgeHelper.buildAttachFilesViaVirtualUrlScript(
                            dlToken, filesCopy, ctx.revealToken, ctx.autoSend);
                    if (attachJs != null) {
                        wv.evaluateJavascript(attachJs, null);
                    } else {
                        mainHandler.postDelayed(() -> runPendingReveal(ctx.revealToken), 350L);
                    }
                    if (!ctx.autoSend) {
                        toast(getString(R.string.toast_pool_handoff_done_fmt, targetName, filesCopy.size()));
                    }
                } else {
                    File primary = ctx.mediaFiles.get(0);
                    boolean armed = false;
                    if (primary != null && primary.isFile()) {
                        try {
                            pendingSharedFeedUri = FileProvider.getUriForFile(
                                    MainActivity.this, BuildConfig.APPLICATION_ID + ".fileprovider", primary);
                            pendingSharedFeedExpiresAt = SystemClock.uptimeMillis() + (15L * 60L * 1000L);
                            armed = true;
                        } catch (Exception ex) {
                            Log.w("MusePool", "fileprovider arm failed: " + ex.getMessage());
                        }
                    }
                    mainHandler.postDelayed(() -> runPendingReveal(ctx.revealToken), 350L);
                    toast(armed
                            ? getString(R.string.toast_pool_handoff_armed_fmt, targetName)
                            : getString(R.string.toast_pool_handoff_done_fmt, targetName, 0));
                }
            } else {
                mainHandler.postDelayed(() -> {
                    runPendingReveal(ctx.revealToken);
                    if (ctx.autoSend && webViews.get(accountId) == wv) {
                        injectPromptIntoWebView(wv, ctx.promptText, true);
                    }
                }, 350L);
                if (!ctx.autoSend) {
                    toast(getString(R.string.toast_pool_handoff_done_fmt, targetName, 0));
                }
            }
        }, 700L);
    }

    private void showUnavailablePoolThreadDialog(MergedPoolStore.MergedAccountPool pool,
                                                 String threadId, long accountId, String url,
                                                 String title, String reason, String acctSnapshot) {
        if (pool == null || mergedPools == null) return;
        Account existingAcct = store != null && accountId > 0L ? store.findById(accountId) : null;
        String acctName = existingAcct != null ? existingAcct.name
                : (acctSnapshot != null && !acctSnapshot.isEmpty() ? acctSnapshot : ("Muse " + accountId));
        String msg;
        if (MergedPoolStore.REASON_ACCOUNT_DELETED.equals(reason)) {
            msg = getString(R.string.pool_unavail_msg_deleted_fmt, acctName);
        } else if (MergedPoolStore.REASON_MEMBER_REMOVED.equals(reason)) {
            msg = getString(R.string.pool_unavail_msg_removed_fmt, acctName);
        } else if (MergedPoolStore.REASON_ACCOUNT_LOGGED_OUT.equals(reason)) {
            msg = getString(R.string.pool_unavail_msg_logged_out_fmt, acctName);
        } else if (MergedPoolStore.REASON_ACCOUNT_CHANGED.equals(reason)) {
            msg = getString(R.string.pool_unavail_msg_changed_fmt, acctName);
        } else {
            msg = getString(R.string.pool_unavail_msg_missing_fmt, acctName);
        }
        String dialogTitle = (title != null && !title.isEmpty())
                ? title + " · " + getString(R.string.pool_unavail_dialog_title)
                : getString(R.string.pool_unavail_dialog_title);

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(dialogTitle)
                .setMessage(msg);

        if (MergedPoolStore.REASON_MEMBER_REMOVED.equals(reason) && existingAcct != null
                && mergedPools.findPoolForAccount(existingAcct.id) == null) {
            b.setPositiveButton(R.string.pool_unavail_btn_readd, (d, w) -> {
                try {
                    List<Long> nextIds = new ArrayList<>(pool.memberAccountIds);
                    nextIds.add(existingAcct.id);
                    mergedPools.updatePoolMembers(pool.id, pool.name, nextIds, buildPoolAccountNameMap(pool), System.currentTimeMillis());
                    renderAccounts();
                    refreshMergedPoolBar();
                    syncCurrentWebViewPoolHistory();
                    toast(getString(R.string.toast_pool_member_readded_fmt, existingAcct.name));
                } catch (Exception ex) {
                    toast(getString(R.string.toast_pool_error_fmt, ex.getMessage()));
                }
            });
            b.setNeutralButton(R.string.pool_unavail_btn_open_standalone, (d, w) -> {
                switchTo(existingAcct.id, false);
                if (currentWebView != null && url != null && !url.isEmpty()) {
                    applyProxyAndLoadUrl(currentWebView, existingAcct.id, url);
                }
            });
        } else if (MergedPoolStore.REASON_ACCOUNT_LOGGED_OUT.equals(reason) && existingAcct != null) {
            b.setPositiveButton(R.string.pool_unavail_btn_go_login, (d, w) -> {
                switchTo(existingAcct.id, false);
            });
        }

        if (threadId != null && !threadId.isEmpty()) {
            b.setNegativeButton(R.string.pool_unavail_btn_remove, (d, w) -> {
                if (mergedPools.removeThread(pool.id, threadId)) {
                    renderAccounts();
                    syncCurrentWebViewPoolHistory();
                    toast(getString(R.string.toast_pool_thread_removed));
                }
            });
        } else {
            b.setNegativeButton(R.string.btn_cancel, null);
        }
        b.show();
    }

    private void showMergedPoolHistoryDialog(MergedPoolStore.MergedAccountPool pool) {
        if (pool.threads.isEmpty()) {
            toast(getString(R.string.pool_history_empty));
            return;
        }
        boolean hasReal = false;
        for (MergedPoolStore.MergedPoolThread th : pool.threads) {
            if (th.chatUrl != null && !th.chatUrl.toLowerCase(Locale.ROOT).endsWith("/thread/new")) {
                hasReal = true;
                break;
            }
        }
        List<MergedPoolStore.MergedPoolThread> display = new ArrayList<>();
        for (MergedPoolStore.MergedPoolThread th : pool.threads) {
            if (hasReal && th.chatUrl != null && th.chatUrl.toLowerCase(Locale.ROOT).endsWith("/thread/new")) {
                continue;
            }
            display.add(th);
        }
        if (display.isEmpty()) display.addAll(pool.threads);

        Set<Long> memberSet = new HashSet<>(pool.memberAccountIds);
        Map<Long, Boolean> loggedMap = buildPoolMemberLoggedMap(pool);
        boolean zh = isEffectiveChinese();
        int unavailCount = 0;
        String[] labels = new String[display.size()];
        String[] reasons = new String[display.size()];
        for (int i = 0; i < display.size(); i++) {
            MergedPoolStore.MergedPoolThread th = display.get(i);
            Account a = store.findById(th.accountId);
            String name = a != null ? a.name
                    : (th.accountNameSnapshot != null && !th.accountNameSnapshot.isEmpty()
                    ? th.accountNameSnapshot : ("Muse " + th.accountId));
            String reason = MergedPoolBridgeHelper.resolveEffectiveUnavailableReason(th, memberSet, loggedMap);
            reasons[i] = reason;
            if (!reason.isEmpty()) {
                unavailCount++;
                String tag = MergedPoolBridgeHelper.unavailableBadgeLabel(reason, zh);
                labels[i] = "[" + tag + "] " + th.title + "\n(" + name + ")";
            } else {
                labels[i] = th.title + "\n(" + name + ")";
            }
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.pool_history_title_fmt, pool.name))
                .setItems(labels, (d, which) -> {
                    MergedPoolStore.MergedPoolThread th = display.get(which);
                    if (!reasons[which].isEmpty()) {
                        showUnavailablePoolThreadDialog(pool, th.id, th.accountId, th.chatUrl,
                                th.title, reasons[which], th.accountNameSnapshot);
                    } else {
                        openMergedPoolThread(pool.id, th.accountId, th.chatUrl);
                    }
                })
                .setNegativeButton(R.string.btn_cancel, null);
        if (unavailCount > 0) {
            builder.setNeutralButton(getString(R.string.pool_history_clear_unavail_fmt, unavailCount), (d, w) -> {
                int removed = mergedPools.removeUnavailableThreads(pool.id);
                renderAccounts();
                syncCurrentWebViewPoolHistory();
                toast(getString(R.string.toast_pool_unavail_cleared_fmt, removed));
            });
        }
        builder.show();
    }

    private interface PoolPickCallback {
        void onConfirmed(String poolName, List<Long> accountIds);
    }

    private void showPoolMembersDialog(int titleRes, String defaultName, List<Account> candidates,
                                       Set<Long> preselected, int minSelect, PoolPickCallback callback) {
        Context tc = themedContext();
        int textPrimary = ContextCompat.getColor(tc, R.color.text_primary);
        int textMuted = ContextCompat.getColor(tc, R.color.text_muted);

        LinearLayout root = new LinearLayout(tc);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(10), dp(18), dp(6));

        EditText input = new EditText(tc);
        input.setHint(R.string.pool_name_hint);
        if (defaultName != null && !defaultName.isEmpty()) {
            input.setText(defaultName);
            input.setSelection(defaultName.length());
        }
        input.setSingleLine(true);
        input.setTextColor(textPrimary);
        input.setHintTextColor(textMuted);
        root.addView(input);

        TextView hint = new TextView(tc);
        hint.setText(R.string.pool_pick_members_hint);
        hint.setTextColor(textMuted);
        hint.setTextSize(11.5f);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(8);
        hlp.bottomMargin = dp(6);
        hint.setLayoutParams(hlp);
        root.addView(hint);

        ScrollView scroller = new ScrollView(tc);
        LinearLayout list = new LinearLayout(tc);
        list.setOrientation(LinearLayout.VERTICAL);
        List<CheckBox> boxes = new ArrayList<>(candidates.size());

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(titleRes)
                .setView(root)
                .setPositiveButton(R.string.gs_done, null)
                .setNegativeButton(R.string.btn_cancel, null)
                .create();

        Runnable updateOk = () -> {
            Button ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (ok == null) return;
            int count = 0;
            for (CheckBox cb : boxes) if (cb.isChecked()) count++;
            ok.setEnabled(count >= minSelect);
        };

        for (Account a : candidates) {
            CheckBox cb = new CheckBox(tc);
            cb.setText(a.name);
            cb.setTextColor(textPrimary);
            cb.setChecked(preselected != null && preselected.contains(a.id));
            cb.setOnCheckedChangeListener((b, c) -> updateOk.run());
            boxes.add(cb);
            list.addView(cb);
        }
        scroller.addView(list);
        scroller.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.min(dp(220), dp(46) * candidates.size())));
        root.addView(scroller);

        dialog.setOnShowListener(d -> {
            updateOk.run();
            Button ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (ok != null) {
                ok.setOnClickListener(v -> {
                    List<Long> chosen = new ArrayList<>();
                    for (int i = 0; i < candidates.size(); i++) {
                        if (boxes.get(i).isChecked()) chosen.add(candidates.get(i).id);
                    }
                    if (chosen.size() < minSelect) return;
                    String nm = input.getText() != null ? input.getText().toString().trim() : "";
                    if (nm.isEmpty()) nm = defaultName;
                    dialog.dismiss();
                    callback.onConfirmed(nm, chosen);
                });
            }
        });
        dialog.show();
    }

    private void showCreateMergedPoolDialog() {
        if (mergedPools == null || store == null) return;
        List<Account> eligible = new ArrayList<>();
        for (Account a : store.all()) {
            if (mergedPools.findPoolForAccount(a.id) == null) eligible.add(a);
        }
        if (eligible.size() < 2) {
            toast(getString(R.string.toast_pool_need_two));
            return;
        }
        showPoolMembersDialog(R.string.pool_dialog_create_title, getString(R.string.pool_name_default),
                eligible, null, 2, (name, ids) -> {
                    try {
                        MergedPoolStore.MergedAccountPool created = mergedPools.createPool(name, ids);
                        renderAccounts();
                        refreshMergedPoolBar();
                        toast(getString(R.string.toast_pool_created_fmt, created.name));
                        activateMergedPool(created.id);
                    } catch (Exception ex) {
                        toast(getString(R.string.toast_pool_error_fmt, ex.getMessage()));
                    }
                });
    }

    private void showEditMergedPoolDialog(MergedPoolStore.MergedAccountPool pool) {
        if (mergedPools == null || store == null) return;
        List<Account> eligible = new ArrayList<>();
        for (Account a : store.all()) {
            MergedPoolStore.MergedAccountPool owner = mergedPools.findPoolForAccount(a.id);
            if (owner == null || owner.id.equals(pool.id)) eligible.add(a);
        }
        Set<Long> pre = new HashSet<>(pool.memberAccountIds);
        showPoolMembersDialog(R.string.pool_dialog_edit_title, pool.name, eligible, pre, 1, (name, ids) -> {
            List<Long> removed = new ArrayList<>();
            for (Long old : pool.memberAccountIds) {
                if (!ids.contains(old)) removed.add(old);
            }
            Runnable apply = () -> {
                try {
                    Map<Long, String> snaps = buildPoolAccountNameMap(pool);
                    MergedPoolStore.PoolUpdateResult res = mergedPools.updatePoolMembers(
                            pool.id, name, ids, snaps, System.currentTimeMillis());
                    for (Long remId : res.removedAccountIds) {
                        WebView wv = webViews.snapshot().get(remId);
                        if (wv != null) wv.evaluateJavascript(MergedPoolBridgeHelper.buildStopScript(), null);
                    }
                    if (!res.pool.memberAccountIds.contains(store.getCurrentId()) && !res.pool.memberAccountIds.isEmpty()) {
                        switchTo(res.pool.activeAccountId, false);
                    }
                    renderAccounts();
                    refreshMergedPoolBar();
                    syncCurrentWebViewPoolHistory();
                    toast(getString(R.string.toast_pool_updated_fmt, res.pool.name));
                } catch (Exception ex) {
                    toast(getString(R.string.toast_pool_error_fmt, ex.getMessage()));
                }
            };
            if (!removed.isEmpty()) {
                int orphan = 0;
                for (MergedPoolStore.MergedPoolThread th : pool.threads) {
                    if (removed.contains(th.accountId)) orphan++;
                }
                new AlertDialog.Builder(this)
                        .setTitle(R.string.pool_dialog_edit_title)
                        .setMessage(getString(R.string.pool_edit_remove_warn_fmt, removed.size(), orphan))
                        .setPositiveButton(R.string.gs_done, (d, w) -> apply.run())
                        .setNegativeButton(R.string.btn_cancel, null)
                        .show();
            } else {
                apply.run();
            }
        });
    }

    private void confirmDissolveMergedPool(MergedPoolStore.MergedAccountPool pool) {
        if (mergedPools == null) return;
        new AlertDialog.Builder(this)
                .setTitle(R.string.pool_dissolve_title)
                .setMessage(getString(R.string.pool_dissolve_confirm_fmt, pool.name))
                .setPositiveButton(R.string.pool_btn_dissolve, (d, w) -> {
                    for (Long id : pool.memberAccountIds) {
                        WebView wv = webViews.snapshot().get(id);
                        if (wv != null) wv.evaluateJavascript(MergedPoolBridgeHelper.buildStopScript(), null);
                    }
                    AvatarStore.clearPool(this, pool.id);
                    ShortcutsHelper.disablePool(this, pool.id);
                    mergedPools.deletePool(pool.id);
                    expandedPoolIds.remove(pool.id);
                    renderAccounts();
                    refreshMergedPoolBar();
                    toast(getString(R.string.toast_pool_dissolved_fmt, pool.name));
                })
                .setNegativeButton(R.string.btn_cancel, null)
                .show();
    }

    private String queryDisplayName(Uri uri) {
        if (uri == null) return "artifact.bin";
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String n = c.getString(idx);
                    if (n != null && !n.trim().isEmpty()) return n.trim();
                }
            }
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        return (last == null || last.trim().isEmpty()) ? "artifact.bin" : last.trim();
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    /** M3: 账号存储损坏/自愈提示（takeLoadNotice 取走即清，不重复弹） */
    private void checkStoreNotice() {
        String n = store.takeLoadNotice();
        if ("recovered".equals(n)) {
            toast(getString(R.string.toast_store_recovered));
        } else if ("corrupt".equals(n)) {
            toast(getString(R.string.toast_store_corrupt));
        } else if ("proxy-decrypt".equals(n)) {
            toast(getString(R.string.toast_proxy_decrypt_failed));
        }
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }
}
