package com.seekstars.muselauncher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 长按左侧账号头像弹出的工具箱：
 * 1. 工具箱（独立账号 Profile + 指纹隔离 + 代理校验的内置浏览器、抓包日志、JS 脚本执行）
 * 2. 记事本（AndroidKeyStore ProxyCrypto 硬件级 AES-GCM 加密保存，后台加解密）
 * 3. 提示词库（模板管理 + React 原生 setter 一键插入当前账号输入框）
 * 4. 跨账号交接包（提取对话范围并发送到另一个账号续聊，带重试与生命周期防护）
 */
public final class AccountToolboxHelper {

    public interface HostBridge {
        WebView getWebView(long accountId);
        List<Account> getAllAccounts();
        void switchToAccount(long accountId);
        void configureIsolatedWebView(WebView webView, Account account);
        void ensureAccountProxy(Account account, ProxyHelper.ApplyCallback callback);
    }

    private static final String PREF_TOOLBOX = "account_toolbox_prefs";
    private static final String KEY_NOTES_KS = "ks_notes_v2_";
    private static final String KEY_PROMPTS = "prompt_templates_v1";

    private static final ExecutorService CRYPTO_EXECUTOR = Executors.newSingleThreadExecutor();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ProxyCrypto PROXY_CRYPTO = new ProxyCrypto();

    private AccountToolboxHelper() {}

    private static boolean isAlive(Context ctx) {
        if (ctx instanceof Activity) {
            Activity act = (Activity) ctx;
            return !act.isFinishing() && !act.isDestroyed();
        }
        return ctx != null;
    }

    public static void showToolboxMenu(Context ctx, Account account, HostBridge bridge) {
        if (!isAlive(ctx) || account == null) return;
        String[] items = {
                "工具箱（内置浏览器 / 抓包 / 脚本）",
                "记事本（随手记 · Keystore 加密保存）",
                "提示词库（模板一键插入）",
                "跨账号交接包（选范围发到另一账号）",
                "Jarvis 文件管理 / 直传"
        };
        new AlertDialog.Builder(ctx)
                .setTitle(account.name + " · 工具箱")
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0 -> showBrowserAndSnifferDialog(ctx, account, bridge);
                        case 1 -> showEncryptedNotesDialog(ctx, account);
                        case 2 -> showPromptLibraryDialog(ctx, account, bridge);
                        case 3 -> showCrossAccountHandoffDialog(ctx, account, bridge);
                        case 4 -> {
                            Intent intent = new Intent(ctx, FileManagerActivity.class);
                            intent.putExtra(FileManagerActivity.EXTRA_ACCOUNT_ID, account.id);
                            ctx.startActivity(intent);
                        }
                    }
                })
                .show();
    }

    // ----------------------------------------------------------------------- //
    // 1. 工具箱：内置浏览器（独立 Profile + 指纹 + 代理校验）+ 抓包 + 脚本
    // ----------------------------------------------------------------------- //
    private static void showBrowserAndSnifferDialog(Context ctx, Account account, HostBridge bridge) {
        if (!isAlive(ctx)) return;
        // 严格防串 IP：先切换到目标账号，复用 MainActivity.switchTo 的跨代理暂停在跑 WebView 与切换纪律
        bridge.switchToAccount(account.id);
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 20, 24, 20);

        LinearLayout nav = new LinearLayout(ctx);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        EditText etUrl = new EditText(ctx);
        etUrl.setHint("输入网址，如 https://example.com");
        etUrl.setText("https://");
        etUrl.setSingleLine(true);
        etUrl.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button btnGo = new Button(ctx);
        btnGo.setText("前往");
        nav.addView(etUrl);
        nav.addView(btnGo);
        root.addView(nav);

        WebView miniWeb = new WebView(ctx);
        WebSettings ws = miniWeb.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        miniWeb.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 520));

        // 复用主应用的完整账号隔离（独立 Profile / 剥离 X-Requested-With & ; wv / UA Metadata / 指纹脚本）
        bridge.configureIsolatedWebView(miniWeb, account);

        List<String> captureLogs = new ArrayList<>();
        miniWeb.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (request != null && request.getUrl() != null) {
                    String line = request.getMethod() + " " + request.getUrl().toString();
                    synchronized (captureLogs) {
                        if (captureLogs.size() < 200) captureLogs.add(line);
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }
        });
        root.addView(miniWeb);

        LinearLayout actions = new LinearLayout(ctx);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button btnSniff = new Button(ctx);
        btnSniff.setText("查看抓包");
        Button btnScript = new Button(ctx);
        btnScript.setText("执行脚本");
        actions.addView(btnSniff);
        actions.addView(btnScript);
        root.addView(actions);

        btnGo.setOnClickListener(v -> {
            String raw = etUrl.getText().toString().trim();
            if (raw.isEmpty()) return;
            final String targetUrl = (!raw.startsWith("http://") && !raw.startsWith("https://"))
                    ? ("https://" + raw) : raw;
            // 严格先应用并校验该账号代理（Fail-Closed），通过后再加载
            bridge.ensureAccountProxy(account, (ok, err) -> {
                if (!isAlive(ctx)) return;
                if (!ok) {
                    Toast.makeText(ctx, "代理未就绪，已阻止加载: " + err, Toast.LENGTH_LONG).show();
                    return;
                }
                Map<String, String> headers = new HashMap<>();
                String acceptLang = FingerprintProfile.formatAcceptLanguage(account.fpLanguage);
                if (acceptLang != null && !acceptLang.isEmpty()) {
                    headers.put("Accept-Language", acceptLang);
                }
                miniWeb.loadUrl(targetUrl, headers);
            });
        });

        btnSniff.setOnClickListener(v -> {
            if (!isAlive(ctx)) return;
            StringBuilder sb = new StringBuilder();
            int count;
            synchronized (captureLogs) {
                count = captureLogs.size();
                for (String l : captureLogs) sb.append(l).append('\n');
            }
            String text = sb.length() == 0 ? "暂无抓包记录" : sb.toString();
            new AlertDialog.Builder(ctx)
                    .setTitle("抓包日志（" + count + "）")
                    .setMessage(text)
                    .setPositiveButton("复制", (dd, w) -> copyText(ctx, text))
                    .setNeutralButton("清空", (dd, w) -> {
                        synchronized (captureLogs) { captureLogs.clear(); }
                    })
                    .setNegativeButton("关闭", null)
                    .show();
        });

        btnScript.setOnClickListener(v -> {
            if (!isAlive(ctx)) return;
            EditText etJs = new EditText(ctx);
            etJs.setHint("输入 JS（作用于当前账号页面或内置浏览器）");
            etJs.setMinLines(3);
            new AlertDialog.Builder(ctx)
                    .setTitle("执行 JS 脚本")
                    .setView(etJs)
                    .setPositiveButton("在账号页执行", (dd, w) -> {
                        WebView target = bridge.getWebView(account.id);
                        if (target != null) {
                            target.evaluateJavascript(etJs.getText().toString(),
                                    res -> {
                                        if (isAlive(ctx)) {
                                            Toast.makeText(ctx, "执行结果: " + res, Toast.LENGTH_SHORT).show();
                                        }
                                    });
                        } else {
                            Toast.makeText(ctx, "当前账号尚未加载 WebView", Toast.LENGTH_SHORT).show();
                        }
                    })
                    .setNeutralButton("在内置浏览器执行", (dd, w) ->
                            miniWeb.evaluateJavascript(etJs.getText().toString(),
                                    res -> {
                                        if (isAlive(ctx)) {
                                            Toast.makeText(ctx, "执行结果: " + res, Toast.LENGTH_SHORT).show();
                                        }
                                    }))
                    .setNegativeButton("取消", null)
                    .show();
        });

        AlertDialog dialog = new AlertDialog.Builder(ctx)
                .setTitle("工具箱 · " + account.name)
                .setView(root)
                .setNegativeButton("关闭", null)
                .create();
        // 统一在 onDismiss 中销毁 WebView，覆盖返回键、点击外部和关闭按钮，彻底避免泄漏
        dialog.setOnDismissListener(d -> {
            try {
                miniWeb.stopLoading();
                miniWeb.loadUrl("about:blank");
                miniWeb.removeAllViews();
                miniWeb.destroy();
            } catch (Throwable ignored) {
            }
        });
        dialog.show();
        // 清除 AlertDialog 默认焦点拦截标志，确保内置浏览器内网页输入框可正常弹出软键盘
        Window win = dialog.getWindow();
        if (win != null) {
            win.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
        }
    }

    // ----------------------------------------------------------------------- //
    // 2. 记事本（AndroidKeyStore ProxyCrypto 加密保存，后台线程执行，失败绝不覆盖）
    // ----------------------------------------------------------------------- //
    private static void showEncryptedNotesDialog(Context ctx, Account account) {
        if (!isAlive(ctx)) return;
        SharedPreferences sp = ctx.getSharedPreferences(PREF_TOOLBOX, Context.MODE_PRIVATE);
        String key = KEY_NOTES_KS + account.id;
        String cipher = sp.getString(key, "");

        CRYPTO_EXECUTOR.execute(() -> {
            String plain = "";
            boolean decryptFailed = false;
            if (cipher != null && !cipher.isEmpty()) {
                String dec = PROXY_CRYPTO.decrypt(cipher);
                if (dec == null) {
                    decryptFailed = true;
                } else {
                    plain = dec;
                }
            }
            final String initialText = plain;
            final boolean hadDecryptErr = decryptFailed;

            MAIN_HANDLER.post(() -> {
                if (!isAlive(ctx)) return;
                EditText et = new EditText(ctx);
                et.setMinLines(8);
                et.setHint("随手记（使用 AndroidKeyStore AES-GCM 加密保存）");
                et.setText(initialText);
                et.setPadding(24, 20, 24, 20);
                if (hadDecryptErr) {
                    Toast.makeText(ctx, "旧笔记解密失败，请勿覆盖或重新输入后保存", Toast.LENGTH_LONG).show();
                }

                new AlertDialog.Builder(ctx)
                        .setTitle("加密记事本 · " + account.name)
                        .setView(et)
                        .setPositiveButton("加密保存", (d, w) -> {
                            String content = et.getText().toString();
                            if (hadDecryptErr && content.isEmpty()) {
                                Toast.makeText(ctx, "原笔记解密失败且当前输入为空，已保留原密文未删除", Toast.LENGTH_LONG).show();
                                return;
                            }
                            CRYPTO_EXECUTOR.execute(() -> {
                                if (content.isEmpty()) {
                                    sp.edit().remove(key).apply();
                                    MAIN_HANDLER.post(() -> {
                                        if (isAlive(ctx)) Toast.makeText(ctx, "已清空笔记", Toast.LENGTH_SHORT).show();
                                    });
                                    return;
                                }
                                String enc = PROXY_CRYPTO.encrypt(content);
                                if (enc == null || enc.isEmpty()) {
                                    // 加密失败绝不覆盖原有密文
                                    MAIN_HANDLER.post(() -> {
                                        if (isAlive(ctx)) {
                                            Toast.makeText(ctx, "Keystore 加密失败，已保留原笔记", Toast.LENGTH_LONG).show();
                                        }
                                    });
                                    return;
                                }
                                sp.edit().putString(key, enc).apply();
                                MAIN_HANDLER.post(() -> {
                                    if (isAlive(ctx)) Toast.makeText(ctx, "已加密保存", Toast.LENGTH_SHORT).show();
                                });
                            });
                        })
                        .setNegativeButton("关闭", null)
                        .show();
            });
        });
    }

    // ----------------------------------------------------------------------- //
    // 3. 提示词库（模板一键插入）
    // ----------------------------------------------------------------------- //
    private static void showPromptLibraryDialog(Context ctx, Account account, HostBridge bridge) {
        if (!isAlive(ctx)) return;
        SharedPreferences sp = ctx.getSharedPreferences(PREF_TOOLBOX, Context.MODE_PRIVATE);
        List<String> prompts = loadPrompts(sp);
        String[] labels = prompts.toArray(new String[0]);

        new AlertDialog.Builder(ctx)
                .setTitle("提示词库（点击一键插入）")
                .setItems(labels, (d, which) -> {
                    String text = prompts.get(which);
                    insertTextIntoAccountWebView(ctx, bridge.getWebView(account.id), text, 1, true);
                })
                .setPositiveButton("新增模板", (d, w) -> {
                    if (!isAlive(ctx)) return;
                    EditText et = new EditText(ctx);
                    et.setHint("输入新的提示词模板");
                    et.setMinLines(3);
                    new AlertDialog.Builder(ctx)
                            .setTitle("新增提示词模板")
                            .setView(et)
                            .setPositiveButton("保存", (dd, ww) -> {
                                String t = et.getText().toString().trim();
                                if (!t.isEmpty()) {
                                    prompts.add(t);
                                    savePrompts(sp, prompts);
                                    if (isAlive(ctx)) Toast.makeText(ctx, "已添加模板", Toast.LENGTH_SHORT).show();
                                }
                            })
                            .setNegativeButton("取消", null)
                            .show();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private static List<String> loadPrompts(SharedPreferences sp) {
        List<String> list = new ArrayList<>();
        String raw = sp.getString(KEY_PROMPTS, null);
        if (raw != null) {
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) list.add(arr.getString(i));
                if (!list.isEmpty()) return list;
            } catch (Exception ignored) {}
        }
        list.add("请用中文分点总结以上内容，并给出可执行的下一步清单。");
        list.add("请逐行检查这段代码中的潜在 Bug、边界条件和性能问题，并给出修复补丁。");
        list.add("请将以下内容翻译为自然、专业的英文，保留原有技术术语。");
        return list;
    }

    private static void savePrompts(SharedPreferences sp, List<String> list) {
        JSONArray arr = new JSONArray();
        for (String s : list) arr.put(s);
        sp.edit().putString(KEY_PROMPTS, arr.toString()).apply();
    }

    // ----------------------------------------------------------------------- //
    // 4. 跨账号交接包（选范围发到另一个账号续聊）
    // ----------------------------------------------------------------------- //
    private static void showCrossAccountHandoffDialog(Context ctx, Account sourceAccount, HostBridge bridge) {
        if (!isAlive(ctx)) return;
        String[] ranges = {"最近 5 条消息", "最近 10 条消息", "全部可见对话"};
        int[] counts = {5, 10, 999};
        new AlertDialog.Builder(ctx)
                .setTitle("选择交接范围")
                .setItems(ranges, (d, which) -> extractAndSendHandoff(ctx, sourceAccount, counts[which], bridge))
                .show();
    }

    private static void extractAndSendHandoff(Context ctx, Account sourceAccount, int maxMessages, HostBridge bridge) {
        WebView srcWv = bridge.getWebView(sourceAccount.id);
        if (srcWv == null) {
            if (isAlive(ctx)) Toast.makeText(ctx, "源账号尚未加载页面", Toast.LENGTH_SHORT).show();
            return;
        }
        String js = "(function(){var els=document.querySelectorAll('article, [data-message-author-role], .message, p');"
                + "var out=[];for(var i=Math.max(0,els.length-" + maxMessages + ");i<els.length;i++){"
                + "var t=(els[i].innerText||'').trim();if(t)out.push(t);}return out.join('\\n---\\n');})();";
        srcWv.evaluateJavascript(js, raw -> {
            if (!isAlive(ctx)) return;
            String extracted = unescapeJsString(raw);
            if (extracted.isEmpty()) {
                extracted = "（未能自动提取到对话文本，请手动补充交接内容）";
            }
            final String handoffText = "【跨账号交接包 · 来自 " + sourceAccount.name + "】\n" + extracted
                    + "\n\n请基于以上上下文继续处理：";

            List<Account> others = new ArrayList<>();
            for (Account a : bridge.getAllAccounts()) {
                if (a.id != sourceAccount.id) others.add(a);
            }
            if (others.isEmpty()) {
                copyText(ctx, handoffText);
                Toast.makeText(ctx, "没有其他账号，已复制交接包到剪贴板", Toast.LENGTH_SHORT).show();
                return;
            }
            String[] names = new String[others.size()];
            for (int i = 0; i < others.size(); i++) names[i] = others.get(i).name;
            new AlertDialog.Builder(ctx)
                    .setTitle("选择接收交接包的账号")
                    .setItems(names, (dd, idx) -> {
                        Account target = others.get(idx);
                        copyText(ctx, handoffText);
                        bridge.switchToAccount(target.id);
                        // 冷启动目标账号可能还在初始化 WebView / 代理，延迟并自动重试注入（不再重复写剪贴板）
                        MAIN_HANDLER.postDelayed(() -> {
                            if (!isAlive(ctx)) return;
                            insertTextIntoAccountWebView(ctx, bridge.getWebView(target.id), handoffText, 5, false);
                        }, 600);
                    })
                    .show();
        });
    }

    /**
     * 使用原生原型链 setter（兼容 React 受控 textarea/input）与 contenteditable 注入文本，
     * 严格校验返回值并在目标页尚未渲染完成时自动重试，不误报成功。
     */
    private static void insertTextIntoAccountWebView(Context ctx, WebView wv, String text,
                                                     int remainingAttempts, boolean copyToClipboard) {
        if (copyToClipboard) {
            copyText(ctx, text);
        }
        if (!isAlive(ctx)) return;
        if (wv == null) {
            Toast.makeText(ctx, "页面尚未加载，内容已复制到剪贴板，请手动粘贴", Toast.LENGTH_LONG).show();
            return;
        }
        String quoted = JSONObject.quote(text);
        String js = "(function(){"
                + "var el=document.querySelector('textarea, [contenteditable=\"true\"], input[type=\"text\"]');"
                + "if(!el)return 'no_input';"
                + "el.focus();"
                + "var nextText;"
                + "if(el.tagName==='TEXTAREA'){"
                + "  nextText=(el.value?el.value+'\\n':'')+" + quoted + ";"
                + "  var desc=Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype,'value');"
                + "  if(desc&&desc.set){desc.set.call(el,nextText);}else{el.value=nextText;}"
                + "}else if(el.tagName==='INPUT'){"
                + "  nextText=(el.value?el.value+'\\n':'')+" + quoted + ";"
                + "  var descI=Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype,'value');"
                + "  if(descI&&descI.set){descI.set.call(el,nextText);}else{el.value=nextText;}"
                + "}else{"
                + "  el.innerText=(el.innerText?el.innerText+'\\n':'')+" + quoted + ";"
                + "}"
                + "el.dispatchEvent(new Event('input',{bubbles:true}));"
                + "el.dispatchEvent(new Event('change',{bubbles:true}));"
                + "return 'ok';"
                + "})();";

        wv.evaluateJavascript(js, res -> {
            if (!isAlive(ctx)) return;
            String val = unescapeJsString(res);
            if ("ok".equals(val)) {
                Toast.makeText(ctx, "已插入输入框（并已复制到剪贴板）", Toast.LENGTH_SHORT).show();
            } else if (remainingAttempts > 1) {
                MAIN_HANDLER.postDelayed(() ->
                        insertTextIntoAccountWebView(ctx, wv, text, remainingAttempts - 1, false), 600);
            } else {
                Toast.makeText(ctx, "目标页输入框尚未就绪，内容已复制到剪贴板，请手动粘贴", Toast.LENGTH_LONG).show();
            }
        });
    }

    private static String unescapeJsString(String raw) {
        if (raw == null || "null".equals(raw)) return "";
        try {
            return new JSONArray("[" + raw + "]").getString(0);
        } catch (Exception e) {
            return raw;
        }
    }

    private static void copyText(Context ctx, String text) {
        ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("muse", text));
    }
}
