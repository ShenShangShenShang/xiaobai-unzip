package com.shenshang.lvxia;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.system.Os;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.app.ProgressDialog;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.Locale;
import java.util.function.Consumer;

public class MainActivity extends Activity {

    private static final int REQ_PICK = 2001;
    private static final int REQ_COMP_FILES = 2002;
    private static final int REQ_COMP_TREE = 2003;
    private static final int REQ_IMPORT_PWD = 2004;
    private static final int REQ_PICK_TREE = 2005;
    private static final int MAX_DEPTH = 5;
    private static final String PRIVACY_PREFS = "privacy_consent";
    private static final String PRIVACY_ACCEPTED = "accepted";
    private static final String PRIVACY_POLICY_URL =
            "https://shenshangshenshang.github.io/xiaobai-unzip/privacy.html";

    private final Handler ui = new Handler(Looper.getMainLooper());

    private PasswordBook pwdBook;
    private OutputHistory outHistory;
    private OutputSettings outSettings;
    private boolean privacyAccepted;
    private AlertDialog privacyDialog;

    // 输出目录（解压页 / 压缩页各自独立）
    private EditText unzipDefaultEdit, unzipThisEdit, compressDefaultEdit, compressThisEdit;
    private CheckBox chkVerifyUnzip, chkDelUnzip, chkBruteSimple, chkVerifyZip, chkDelZip, chkSumZip;
    private EditText compThreadsInput;
    private int maxCompressThreads;
    private int compThreads;
    private String lastVerifyNote = "";
    private AlertDialog pwdDialog;
    private boolean reopenPwdAfterImport = false;

    // 压缩素材来源（校验通过后删除源文件用）
    private final List<Uri> compSourceUris = new ArrayList<>();
    private final List<Uri> compTreeUris = new ArrayList<>();
    private final List<File> compLocalRoots = new ArrayList<>();

    // 界面
    private LinearLayout permissionCard;
    private LinearLayout taskCard;
    private LinearLayout resultCard;
    private LinearLayout recentBox;
    private LinearLayout recentSection;
    private LinearLayout historyBox;
    private LinearLayout historyBar;
    private TextView tabRecent, tabHistory, btnSelectAll;
    private final Set<String> selectedHistory = new LinkedHashSet<>();
    private final Set<String> selectedRecent = new LinkedHashSet<>();
    private List<OutputHistory.Record> historyRecords = new ArrayList<>();
    private List<File> recentFiles = new ArrayList<>();
    private boolean historyTab = false;
    private boolean historySynced = false;
    private TextView tvTaskName, tvTaskMeta, tvEntryLabel, tvLog, tvResultTitle, tvResultPath;
    private UiKit.Bar barTotal, barFile;
    private TextView btnCancel, btnPause;

    // 状态
    private volatile boolean cancelled;
    private volatile boolean paused;
    private final Object pauseLock = new Object();
    private final Object procLock = new Object();
    private Process activeProcess;
    private Thread worker;
    private File lastResultDir;
    private File lastSingleFile;
    private long grandTotal = 0;
    private long lastUiPost = 0;
    /** 测试钩子：null 表示按真实系统状态判断 */
    static Boolean storageAccessForTest = null;

    private String outSubDir = "小白解压";

    // 压缩
    private final List<CompressEngine.Item> compItems = new ArrayList<>();
    private String compFormat = "7z";
    private int compLevel = 3;
    private long compVolume = 0;
    private int compVolCount = 0;      // >0 表示按「分成几份」分卷
    private int compLayers = 1;        // 嵌套压缩层数，1 = 普通压缩
    private AlertDialog compDialog;
    private TextView compSrcView;
    private EditText compNameInput;
    private EditText compPwdInput;
    private TextView btnOpenDir, btnOpenFile, btnAgain;
    private final List<String> queueFailures = new ArrayList<>();
    private final List<File> queueTempDirs = new ArrayList<>();
    private int queueTotal = 0;
    private volatile CountDownLatch passwordLatch;
    private volatile String passwordAnswer;
    private volatile AlertDialog passwordDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        pwdBook = new PasswordBook(this);
        pwdBook.ensureSeed("shenshangNB", "默认密码");
        outHistory = new OutputHistory(this);
        outSettings = new OutputSettings(this);
        maxCompressThreads = CompressEngine.maxThreads();
        compThreads = CompressEngine.defaultThreads();
        outSubDir = getPreferences(MODE_PRIVATE).getString("outSub", "小白解压");
        privacyAccepted = isPrivacyAccepted();
        buildUi();
        if (privacyAccepted) {
            consumeIncoming(getIntent());
        } else {
            showPrivacyDialog();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (privacyAccepted) consumeIncoming(intent);
    }

    private boolean isPrivacyAccepted() {
        return getSharedPreferences(PRIVACY_PREFS, MODE_PRIVATE)
                .getBoolean(PRIVACY_ACCEPTED, false);
    }

    /** 常见的压缩包后缀，只用来做一次快速预判，判断错了后面还会再探一次头 */
    static boolean looksLikeArchive(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(Locale.US);
        String[] ext = {".zip", ".7z", ".rar", ".tar", ".gz", ".tgz", ".bz2", ".xz",
                ".zst", ".lz4", ".iso", ".cab", ".arj", ".lzh", ".z", ".jar", ".001"};
        for (String e : ext) if (n.endsWith(e)) return true;
        if (n.matches(".*\\.\\d{3}")) return true;
        return Util.parsePollutedVolume(name) != null;
    }

    /**
     * 「用其他应用打开」「分享到」进来的入口。
     * QQ / 微信 / 浏览器给的 content:// 常常没有扩展名，也不告诉你真实 MIME，
     * 所以这里统一按「先认名字，再探头，最后当打包素材」三级处理。
     */
    private void consumeIncoming(Intent intent) {
        if (intent == null) return;
        List<Uri> uris = new ArrayList<>();
        Uri data = intent.getData();
        if (data != null) uris.add(data);
        android.content.ClipData clip = intent.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null && !uris.contains(u)) uris.add(u);
            }
        }
        if (uris.isEmpty() && intent.getExtras() != null) {
            Object s = intent.getExtras().get(Intent.EXTRA_STREAM);
            if (s instanceof Uri) {
                uris.add((Uri) s);
            } else if (s instanceof List) {
                for (Object o : (List<?>) s) if (o instanceof Uri && !uris.contains(o)) uris.add((Uri) o);
            }
        }
        if (uris.isEmpty()) return;
        if (uris.size() > 3) uris = new ArrayList<>(uris.subList(0, 3));   // 别一口气塞几十个
        for (Uri u : uris) {
            try {
                getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) { }
        }
        final List<Uri> list = uris;
        rememberIncoming(list);
        if (looksLikeArchive(displayName(list.get(0)))) {
            ui.post(() -> startQueue(list));
            return;
        }
        new Thread(() -> {
            boolean isArchive = quickProbe(list.get(0));
            post(() -> {
                if (isArchive) {
                    startQueue(list);
                } else {
                    compItems.addAll(CompressEngine.fromUris(this, list));
                    compSourceUris.addAll(list);
                    refreshCompSrc();
                    toast("这不是压缩包，已经放进打包列表");
                    showCompressSheet();
                }
            });
        }, "lvxia-incoming").start();
    }

    /** 只看包头，判断「用小白打开的这个东西到底是不是压缩包」 */
    private boolean quickProbe(Uri uri) {
        try {
            ArchiveEngine.Source src = () -> {
                if ("file".equals(uri.getScheme())) {
                    return ParcelFileDescriptor.open(new File(uri.getPath()),
                            ParcelFileDescriptor.MODE_READ_ONLY);
                }
                ParcelFileDescriptor p = getContentResolver().openFileDescriptor(uri, "r");
                if (p == null) throw new java.io.IOException("打不开这个文件");
                return p;
            };
            ArchiveEngine.Info info = ArchiveEngine.probe(src, pwdBook.ordered());
            return info.code == ArchiveEngine.OK || info.code == ArchiveEngine.ERR_PASSWORD;
        } catch (Throwable t) {
            return looksLikeArchive(displayName(uri));
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!privacyAccepted) {
            if (privacyDialog == null || !privacyDialog.isShowing()) showPrivacyDialog();
            return;
        }
        refreshPermissionCard();
        if (recentBox.getChildCount() == 0) scanRecent();
        if (historyBox.getChildCount() == 0) refreshHistory();
    }

    /** 首次启动（或尚未同意本政策时）先弹出隐私政策，同意前不扫描、不处理任何文件。 */
    private void showPrivacyDialog() {
        if (privacyDialog != null && privacyDialog.isShowing()) return;

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = UiKit.dp(this, 22);
        box.setPadding(p, UiKit.dp(this, 8), p, UiKit.dp(this, 4));

        TextView title = new TextView(this);
        title.setText("欢迎使用小白解压");
        title.setTextSize(18);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setTextColor(UiKit.TEXT);
        box.addView(title);

        TextView body = new TextView(this);
        body.setText("在使用前，请仔细阅读并同意《小白解压隐私政策》。\n\n"
                + "本应用为本地离线工具，不收集或上传你的个人信息、压缩包和密码。"
                + "点击“同意并继续”表示你已阅读并同意上述隐私政策。");
        body.setTextSize(14);
        body.setTextColor(0xFF374151);
        body.setLineSpacing(UiKit.dp(this, 4), 1.15f);
        body.setPadding(0, UiKit.dp(this, 10), 0, UiKit.dp(this, 4));
        box.addView(body);

        TextView link = new TextView(this);
        link.setText("查看完整《隐私政策》");
        link.setTextSize(13);
        link.setTextColor(UiKit.BLUE);
        link.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        link.setPadding(0, UiKit.dp(this, 8), 0, UiKit.dp(this, 8));
        link.setOnClickListener(v -> openPrivacyPolicy());
        box.addView(link);

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setView(box)
                .setCancelable(false)
                .setNegativeButton("不同意并退出", null)
                .setPositiveButton("同意并继续", null)
                .create();
        dlg.setCanceledOnTouchOutside(false);
        dlg.setOnShowListener(d -> {
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> {
                dlg.dismiss();
                finishAndRemoveTask();
            });
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> agreePrivacyAndContinue(dlg));
        });
        dlg.setOnDismissListener(d -> {
            if (privacyDialog == dlg) privacyDialog = null;
        });
        privacyDialog = dlg;
        dlg.show();
    }

    private void agreePrivacyAndContinue(AlertDialog dlg) {
        getSharedPreferences(PRIVACY_PREFS, MODE_PRIVATE).edit()
                .putBoolean(PRIVACY_ACCEPTED, true).commit();
        privacyAccepted = true;
        if (dlg != null && dlg.isShowing()) dlg.dismiss();
        refreshPermissionCard();
        if (recentBox.getChildCount() == 0) scanRecent();
        if (historyBox.getChildCount() == 0) refreshHistory();
        consumeIncoming(getIntent());
    }

    private void openPrivacyPolicy() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_POLICY_URL)));
        } catch (Exception e) {
            copyToClipboard(PRIVACY_POLICY_URL, "隐私政策链接已复制，粘贴到浏览器打开");
        }
    }

    // ============================================================ 界面搭建

    private void buildUi() {
        FrameLayout shell = new FrameLayout(this);
        shell.setBackgroundColor(UiKit.PAGE_BG);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(UiKit.PAGE_BG);
        scroll.setFillViewport(true);
        shell.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = UiKit.dp(this, 20);
        // 底部固定操作条不再藏在列表末尾，给内容留出可滚动的空间
        root.setPadding(pad, UiKit.dp(this, 28), pad, UiKit.dp(this, 116));
        scroll.addView(root);

        // 品牌头
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        TextView logo = new TextView(this);
        logo.setText("解");
        logo.setTextSize(19);
        logo.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        logo.setTextColor(Color.WHITE);
        logo.setGravity(Gravity.CENTER);
        logo.setBackground(UiKit.round(UiKit.BLUE, UiKit.dp(this, 12)));
        head.addView(logo, new LinearLayout.LayoutParams(UiKit.dp(this, 42), UiKit.dp(this, 42)));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("小白解压");
        title.setTextSize(24);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setTextColor(UiKit.TEXT);
        titles.addView(title);
        TextView sub = new TextView(this);
        sub.setText("解压 · 压缩　　手机版 v" + BuildConfig.VERSION_NAME);
        sub.setTextSize(12);
        sub.setTextColor(UiKit.TEXT_SUB);
        sub.setPadding(0, UiKit.dp(this, 2), 0, 0);
        titles.addView(sub);
        LinearLayout.LayoutParams titlesLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        titlesLp.leftMargin = UiKit.dp(this, 12);
        head.addView(titles, titlesLp);
        root.addView(head);

        // 权限提示卡
        permissionCard = buildCard(0xFFFFF6E8, 0xFFFFDFB2);
        LinearLayout permRow = new LinearLayout(this);
        permRow.setOrientation(LinearLayout.VERTICAL);
        TextView permTitle = new TextView(this);
        permTitle.setText("需要「所有文件访问」权限");
        permTitle.setTextSize(14);
        permTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        permTitle.setTextColor(0xFF8A4B00);
        permRow.addView(permTitle);
        TextView permDesc = new TextView(this);
        permDesc.setText("用于读手机里的压缩包、把解压结果写到 Download/小白解压。点下面按钮，在系统设置里打开本应用的开关即可。");
        permDesc.setTextSize(12);
        permDesc.setTextColor(0xFF8A4B00);
        permDesc.setPadding(0, UiKit.dp(this, 4), 0, UiKit.dp(this, 8));
        permRow.addView(permDesc);
        TextView btnPerm = UiKit.smallButton(this, "去开启权限");
        btnPerm.setOnClickListener(v -> requestStorageAccess());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        permRow.addView(btnPerm, lp);
        permissionCard.addView(permRow);
        root.addView(permissionCard, cardLp());

        // 主按钮
        TextView btnPick = UiKit.button(this, "选择压缩包", true);
        btnPick.setOnClickListener(v -> pickArchive());
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 56));
        blp.topMargin = UiKit.dp(this, 20);
        root.addView(btnPick, blp);

        TextView btnPickDir = UiKit.button(this, "导入文件夹批量解压", false);
        btnPickDir.setOnClickListener(v -> pickFolder());
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 48));
        dlp.topMargin = UiKit.dp(this, 8);
        root.addView(btnPickDir, dlp);

        TextView btnComp = UiKit.button(this, "新建压缩包（打包）", false);
        btnComp.setOnClickListener(v -> showCompressSheet());
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 50));
        clp.topMargin = UiKit.dp(this, 10);
        root.addView(btnComp, clp);

        TextView hint = new TextView(this);
        hint.setText("支持 zip / 7z / rar / tar / gz / bz2 / xz / lz4 / zstd / iso / cab\n"
                + "压缩 7z / zip · 三档 · 分卷 · 嵌套 · 密码　｜　QQ/微信「用其他应用打开」也能直接选它");
        hint.setTextSize(11);
        hint.setTextColor(0xFF8A919C);
        hint.setLineSpacing(UiKit.dp(this, 3), 1.1f);
        hint.setPadding(0, UiKit.dp(this, 12), 0, 0);
        root.addView(hint);

        // 解压页自己的目录与校验选项（不放设置里，和电脑版一致）
        root.addView(buildUnzipOptions(), cardLp());

        // 任务卡
        taskCard = buildCard(UiKit.CARD_BG, UiKit.BORDER);
        tvTaskName = new TextView(this);
        tvTaskName.setTextSize(15);
        tvTaskName.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tvTaskName.setTextColor(UiKit.TEXT);
        tvTaskName.setSingleLine(true);
        tvTaskName.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        taskCard.addView(tvTaskName);

        tvTaskMeta = new TextView(this);
        tvTaskMeta.setTextSize(11);
        tvTaskMeta.setTextColor(UiKit.TEXT_SUB);
        tvTaskMeta.setPadding(0, UiKit.dp(this, 3), 0, UiKit.dp(this, 12));
        taskCard.addView(tvTaskMeta);

        taskCard.addView(label("总进度"));
        barTotal = new UiKit.Bar(this, 12);
        taskCard.addView(barTotal, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 12)));

        tvEntryLabel = new TextView(this);
        tvEntryLabel.setTextSize(11);
        tvEntryLabel.setTextColor(UiKit.TEXT_SUB);
        tvEntryLabel.setSingleLine(true);
        tvEntryLabel.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        tvEntryLabel.setPadding(0, UiKit.dp(this, 10), 0, UiKit.dp(this, 4));
        tvEntryLabel.setText("当前文件");
        taskCard.addView(tvEntryLabel);

        barFile = new UiKit.Bar(this, 8);
        taskCard.addView(barFile, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 8)));

        tvLog = new TextView(this);
        tvLog.setTextSize(10);
        tvLog.setTextColor(0xFF5B6270);
        tvLog.setTypeface(android.graphics.Typeface.MONOSPACE);
        tvLog.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 8), UiKit.dp(this, 10), UiKit.dp(this, 8));
        tvLog.setBackground(UiKit.round(0xFFF5F6F8, UiKit.dp(this, 10)));
        ScrollView logScroll = new ScrollView(this);
        logScroll.setBackgroundColor(Color.TRANSPARENT);
        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 118));
        logLp.topMargin = UiKit.dp(this, 10);
        logScroll.addView(tvLog);
        taskCard.addView(logScroll, logLp);

        btnPause = UiKit.smallButton(this, "暂停");
        btnPause.setOnClickListener(v -> togglePause());
        btnPause.setVisibility(View.GONE);
        btnCancel = UiKit.smallButton(this, "取消");
        btnCancel.setOnClickListener(v -> confirmCancelTask());
        LinearLayout cancelRow = new LinearLayout(this);
        cancelRow.setGravity(Gravity.END);
        cancelRow.setPadding(0, UiKit.dp(this, 10), 0, 0);
        LinearLayout.LayoutParams pauseLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pauseLp.rightMargin = UiKit.dp(this, 8);
        cancelRow.addView(btnPause, pauseLp);
        cancelRow.addView(btnCancel);
        taskCard.addView(cancelRow);
        taskCard.setVisibility(View.GONE);
        root.addView(taskCard, cardLp());

        // 结果卡
        resultCard = buildCard(0xFFEFF9F2, 0xFFCDEBD8);
        tvResultTitle = new TextView(this);
        tvResultTitle.setTextSize(14);
        tvResultTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tvResultTitle.setTextColor(UiKit.GREEN);
        resultCard.addView(tvResultTitle);

        tvResultPath = new TextView(this);
        tvResultPath.setTextSize(11);
        tvResultPath.setTextColor(UiKit.TEXT_SUB);
        tvResultPath.setPadding(0, UiKit.dp(this, 4), 0, UiKit.dp(this, 10));
        resultCard.addView(tvResultPath);

        LinearLayout resultBtns = new LinearLayout(this);
        resultBtns.setOrientation(LinearLayout.HORIZONTAL);
        btnOpenDir = UiKit.smallButton(this, "打开文件夹");
        btnOpenDir.setOnClickListener(v -> openDir(lastResultDir));
        btnOpenFile = UiKit.smallButton(this, "打开文件");
        btnOpenFile.setOnClickListener(v -> pickAndOpen());
        btnAgain = UiKit.smallButton(this, "再解一个");
        btnAgain.setOnClickListener(v -> pickArchive());
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.rightMargin = UiKit.dp(this, 8);
        resultBtns.addView(btnOpenDir, slp);
        resultBtns.addView(btnOpenFile, slp);
        resultBtns.addView(btnAgain, slp);
        resultCard.addView(resultBtns);
        resultCard.setVisibility(View.GONE);
        root.addView(resultCard, cardLp());

        // 最近压缩包 / 输出记录
        recentSection = new LinearLayout(this);
        recentSection.setOrientation(LinearLayout.VERTICAL);

        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setGravity(Gravity.CENTER_VERTICAL);
        tabRow.setPadding(0, 0, 0, UiKit.dp(this, 10));

        tabRecent = tabLabel("输入记录");
        tabHistory = tabLabel("输出记录");
        btnSelectAll = UiKit.smallButton(this, "全选");
        btnSelectAll.setOnClickListener(v -> toggleSelectAll());
        LinearLayout.LayoutParams tab1 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tab1.rightMargin = UiKit.dp(this, 18);
        tabRow.addView(tabRecent, tab1);
        tabRow.addView(tabHistory);
        LinearLayout.LayoutParams spacer = new LinearLayout.LayoutParams(0, 1, 1);
        tabRow.addView(new View(this), spacer);
        tabRow.addView(btnSelectAll);
        recentSection.addView(tabRow);

        recentBox = new LinearLayout(this);
        recentBox.setOrientation(LinearLayout.VERTICAL);
        recentSection.addView(recentBox);

        historyBox = new LinearLayout(this);
        historyBox.setOrientation(LinearLayout.VERTICAL);
        historyBox.setVisibility(View.GONE);
        recentSection.addView(historyBox);

        historyBar = new LinearLayout(this);
        historyBar.setOrientation(LinearLayout.HORIZONTAL);
        historyBar.setGravity(Gravity.CENTER_VERTICAL);
        int hp = UiKit.dp(this, 14);
        historyBar.setPadding(hp, hp, hp, hp);
        historyBar.setBackgroundColor(Color.WHITE);
        historyBar.setElevation(UiKit.dp(this, 8));
        historyBar.setVisibility(View.VISIBLE);
        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        shell.addView(historyBar, barLp);
        btnSelectAll.setVisibility(View.VISIBLE);
        tabRecent.setTextColor(UiKit.BLUE);
        tabHistory.setTextColor(UiKit.TEXT);

        tabRecent.setOnClickListener(v -> showTab(false));
        tabHistory.setOnClickListener(v -> showTab(true));

        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = UiKit.dp(this, 26);
        root.addView(recentSection, rlp);

        // 底部三个入口
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams bottomLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bottomLp.topMargin = UiKit.dp(this, 22);
        root.addView(bottom, bottomLp);

        TextView btnPwd = toolButton("密码本");
        btnPwd.setOnClickListener(v -> showPwdBook());
        TextView btnOut = toolButton("输出目录");
        btnOut.setOnClickListener(v -> openDir(outSettings.resolveUnzipDir("", null)));
        TextView btnAbout = toolButton("关于");
        btnAbout.setOnClickListener(v -> showAbout());
        LinearLayout.LayoutParams one = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        one.rightMargin = UiKit.dp(this, 6);
        LinearLayout.LayoutParams two = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        two.leftMargin = UiKit.dp(this, 2);
        two.rightMargin = UiKit.dp(this, 2);
        LinearLayout.LayoutParams three = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        three.leftMargin = UiKit.dp(this, 6);
        bottom.addView(btnPwd, one);
        bottom.addView(btnOut, two);
        bottom.addView(btnAbout, three);
        setContentView(shell);
        updateHistoryBar();
    }

    private LinearLayout buildUnzipOptions() {
        LinearLayout card = buildCard(UiKit.CARD_BG, UiKit.BORDER);

        card.addView(label("默认解压目录"));
        unzipDefaultEdit = new EditText(this);
        unzipDefaultEdit.setSingleLine(true);
        unzipDefaultEdit.setTextSize(12);
        unzipDefaultEdit.setText(outSettings.getUnzipDefault());
        TextView pickDef = UiKit.smallButton(this, "选择");
        pickDef.setOnClickListener(v -> chooseDirectory(startDir(unzipDefaultEdit.getText().toString()), f -> {
            unzipDefaultEdit.setText(f.getAbsolutePath());
            outSettings.setUnzipDefault(f.getAbsolutePath());
            toast("已设置默认解压目录");
        }));
        TextView clearDef = UiKit.smallButton(this, "清除");
        clearDef.setOnClickListener(v -> {
            unzipDefaultEdit.setText("");
            outSettings.clearUnzipDefault();
            toast("已清除，解压时优先放到压缩包旁边");
        });
        card.addView(editWithButtons(unzipDefaultEdit, pickDef, clearDef));

        card.addView(labelWithTop("本次解压到"));
        unzipThisEdit = new EditText(this);
        unzipThisEdit.setSingleLine(true);
        unzipThisEdit.setTextSize(12);
        unzipThisEdit.setHint("留空使用默认目录");
        TextView pickThis = UiKit.smallButton(this, "选择");
        pickThis.setOnClickListener(v -> chooseDirectory(startDir(unzipThisEdit.getText().toString()), f -> {
            thisUnzipDirText = f.getAbsolutePath();
            unzipThisEdit.setText(f.getAbsolutePath());
        }));
        card.addView(editWithButtons(unzipThisEdit, pickThis, null));

        chkVerifyUnzip = new CheckBox(this);
        chkVerifyUnzip.setText("解压后校验");
        chkVerifyUnzip.setTextSize(13);
        chkVerifyUnzip.setTextColor(UiKit.TEXT);
        card.addView(chkVerifyUnzip, topLp(8));

        chkDelUnzip = new CheckBox(this);
        chkDelUnzip.setText("校验通过后删除原压缩包");
        chkDelUnzip.setTextSize(13);
        chkDelUnzip.setTextColor(UiKit.TEXT);
        chkDelUnzip.setOnCheckedChangeListener((b, checked) -> {
            if (checked && chkVerifyUnzip != null) chkVerifyUnzip.setChecked(true);
        });
        card.addView(chkDelUnzip, topLp(2));

        chkBruteSimple = new CheckBox(this);
        chkBruteSimple.setText("穷举简单密码");
        chkBruteSimple.setTextSize(13);
        chkBruteSimple.setTextColor(UiKit.TEXT);
        chkBruteSimple.setChecked(false);
        card.addView(chkBruteSimple, topLp(2));

        TextView bruteHint = new TextView(this);
        bruteHint.setText("默认关闭；勾选后额外尝试 000–999、连号、重号等简单密码，压缩包多时会变慢");
        bruteHint.setTextSize(11);
        bruteHint.setTextColor(UiKit.TEXT_SUB);
        card.addView(bruteHint, topLp(1));
        return card;
    }

    /** 本次目录输入框内存副本，避免界面重建后丢；真正读取仍以输入框为准。 */
    private String thisUnzipDirText = "";
    private String thisCompressDirText = "";

    private LinearLayout editWithButtons(EditText edit, TextView btn1, TextView btn2) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(edit, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp1.leftMargin = UiKit.dp(this, 6);
        row.addView(btn1, lp1);
        if (btn2 != null) {
            LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp2.leftMargin = UiKit.dp(this, 4);
            row.addView(btn2, lp2);
        }
        return row;
    }

    private LinearLayout.LayoutParams topLp(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = UiKit.dp(this, topDp);
        return lp;
    }

    private File startDir(String text) {
        if (text != null && !text.trim().isEmpty()) {
            File f = new File(text.trim());
            if (f.isDirectory()) return f;
        }
        File fb = OutputSettings.fallbackBase();
        if (fb.isDirectory()) return fb;
        File ext = Environment.getExternalStorageDirectory();
        if (ext != null && ext.isDirectory()) return ext;
        File own = getExternalFilesDir(null);
        return own == null ? new File("/") : own;
    }

    /** 选目录：直接列文件夹，避免系统 SAF 把路径藏起来；需要「所有文件访问」权限才可写。 */
    private void chooseDirectory(File start, Consumer<File> onPick) {
        final File[] cur = {start != null && start.isDirectory() ? start : startDir(null)};
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = UiKit.dp(this, 16);
        box.setPadding(p, UiKit.dp(this, 8), p, 0);

        TextView pathTv = new TextView(this);
        pathTv.setTextSize(12);
        pathTv.setTextColor(UiKit.TEXT_SUB);
        pathTv.setSingleLine(false);
        box.addView(pathTv);

        ScrollView sv = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        sv.addView(list);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 280));
        slp.topMargin = UiKit.dp(this, 8);
        box.addView(sv, slp);

        final Runnable[] refresh = new Runnable[1];
        refresh[0] = () -> {
            pathTv.setText(cur[0].getAbsolutePath());
            list.removeAllViews();
            File[] kids = cur[0].listFiles();
            List<File> dirs = new ArrayList<>();
            if (kids != null) for (File k : kids) if (k.isDirectory()) dirs.add(k);
            Collections.sort(dirs, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            if (dirs.isEmpty()) {
                TextView empty = new TextView(this);
                empty.setText("（没有子文件夹）");
                empty.setTextSize(12);
                empty.setTextColor(UiKit.TEXT_SUB);
                empty.setPadding(0, UiKit.dp(this, 10), 0, UiKit.dp(this, 10));
                list.addView(empty);
            } else {
                for (File d : dirs) {
                    TextView row = new TextView(this);
                    row.setText("📁 " + d.getName());
                    row.setTextSize(13);
                    row.setTextColor(UiKit.TEXT);
                    row.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 10),
                            UiKit.dp(this, 8), UiKit.dp(this, 10));
                    row.setBackground(UiKit.round(0xFFF5F7FA, UiKit.dp(this, 8)));
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    rlp.bottomMargin = UiKit.dp(this, 4);
                    row.setOnClickListener(v -> { cur[0] = d; refresh[0].run(); });
                    list.addView(row, rlp);
                }
            }
        };
        refresh[0].run();

        final AlertDialog[] holder = new AlertDialog[1];
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("选择目录")
                .setView(box)
                .setPositiveButton("选择当前目录", null)
                .setNeutralButton("上一级", null)
                .setNegativeButton("取消", null)
                .create();
        dlg.setOnShowListener(d -> {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                File dir = cur[0];
                if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                if (!dir.isDirectory()) { toast("这个路径不是文件夹"); return; }
                if (!dir.canWrite()) { toast("这个目录不可写，请先开启「所有文件访问」权限"); return; }
                holder[0] = dlg;
                dlg.dismiss();
                onPick.accept(dir);
            });
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                File parent = cur[0].getParentFile();
                if (parent != null && parent.isDirectory()) { cur[0] = parent; refresh[0].run(); }
            });
        });
        dlg.show();
    }

    private TextView toolButton(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(13);
        tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tv.setTextColor(UiKit.TEXT);
        tv.setGravity(Gravity.CENTER);
        tv.setHeight(UiKit.dp(this, 46));
        tv.setBackground(UiKit.roundStroke(UiKit.CARD_BG, UiKit.dp(this, 12), UiKit.BORDER, UiKit.dp(this, 1)));
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    private TextView labelWithTop(String s) {
        TextView tv = label(s);
        tv.setPadding(0, UiKit.dp(this, 12), 0, UiKit.dp(this, 4));
        return tv;
    }

    private TextView label(String s) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(11);
        tv.setTextColor(UiKit.TEXT_SUB);
        tv.setPadding(0, 0, 0, UiKit.dp(this, 4));
        return tv;
    }

    private LinearLayout buildCard(int bg, int stroke) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int p = UiKit.dp(this, 16);
        card.setPadding(p, p, p, p);
        card.setBackground(UiKit.roundStroke(bg, UiKit.dp(this, 16), stroke, UiKit.dp(this, 1)));
        return card;
    }

    private LinearLayout.LayoutParams cardLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = UiKit.dp(this, 16);
        return lp;
    }

    // ============================================================ 权限

    private boolean hasStorageAccess() {
        if (storageAccessForTest != null) return storageAccessForTest;   // 只在单元测试里被赋值
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                return Environment.isExternalStorageManager();
            } catch (Throwable t) {
                return false;
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void refreshPermissionCard() {
        permissionCard.setVisibility(hasStorageAccess() ? View.GONE : View.VISIBLE);
    }

    private void requestStorageAccess() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 3001);
            }
        } catch (Exception e) {
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (Exception e2) {
                toast("请到「设置 - 应用管理 - 小白解压 - 权限」里手动开启所有文件访问");
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refreshPermissionCard();
    }

    // ============================================================ 压缩

    private LinearLayout compFmtRow, compLvlRow, compVolRow, compLayerRow;

    private TextView chip(String text, boolean on) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12);
        float r = UiKit.dp(this, 16);
        if (on) {
            tv.setBackground(UiKit.round(UiKit.BLUE, r));
            tv.setTextColor(Color.WHITE);
            tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        } else {
            tv.setBackground(UiKit.roundStroke(0xFFF2F4F7, r, UiKit.BORDER, 1));
            tv.setTextColor(UiKit.TEXT);
        }
        tv.setPadding(UiKit.dp(this, 14), UiKit.dp(this, 7), UiKit.dp(this, 14), UiKit.dp(this, 7));
        return tv;
    }

    private void fillChips(LinearLayout row, String[] labels, String[] values,
                           String selected, java.util.function.Consumer<String> pick) {
        row.removeAllViews();
        for (int i = 0; i < labels.length; i++) {
            final String v = values[i];
            TextView c = chip(labels[i], v.equals(selected));
            c.setOnClickListener(view -> {
                pick.accept(v);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = UiKit.dp(this, 8);
            row.addView(c, lp);
        }
    }

    private void showCompressSheet() {
        ScrollView sc = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = UiKit.dp(this, 18);
        box.setPadding(pad, UiKit.dp(this, 16), pad, UiKit.dp(this, 12));
        box.setBackgroundColor(Color.WHITE);

        TextView title = new TextView(this);
        title.setText("新建压缩包");
        title.setTextSize(18);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setTextColor(UiKit.TEXT);
        box.addView(title);

        TextView subT = new TextView(this);
        subT.setText("跟电脑版一样：三档压缩 · 分卷（按大小/按数量）· 嵌套层数 · 7z 密码");
        subT.setTextSize(11);
        subT.setTextColor(UiKit.TEXT_SUB);
        subT.setPadding(0, UiKit.dp(this, 3), 0, UiKit.dp(this, 12));
        box.addView(subT);

        box.addView(label("要压缩的内容"));
        compSrcView = new TextView(this);
        compSrcView.setTextSize(11);
        compSrcView.setTextColor(UiKit.TEXT);
        compSrcView.setBackground(UiKit.round(0xFFF7F9FC, UiKit.dp(this, 6)));
        compSrcView.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 8),
                UiKit.dp(this, 10), UiKit.dp(this, 8));
        compSrcView.setMinHeight(UiKit.dp(this, 56));
        box.addView(compSrcView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout srcBtns = new LinearLayout(this);
        srcBtns.setOrientation(LinearLayout.HORIZONTAL);
        srcBtns.setPadding(0, UiKit.dp(this, 8), 0, UiKit.dp(this, 8));
        TextView btnAddF = UiKit.smallButton(this, "添加文件");
        btnAddF.setOnClickListener(v -> pickCompFiles());
        TextView btnAddD = UiKit.smallButton(this, "添加文件夹");
        btnAddD.setOnClickListener(v -> pickCompFolder());
        TextView btnClr = UiKit.smallButton(this, "清空");
        btnClr.setOnClickListener(v -> {
            compItems.clear();
            compSourceUris.clear();
            compTreeUris.clear();
            compLocalRoots.clear();
            refreshCompSrc();
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.rightMargin = UiKit.dp(this, 8);
        srcBtns.addView(btnAddF, slp);
        srcBtns.addView(btnAddD, slp);
        srcBtns.addView(btnClr, slp);
        box.addView(srcBtns);

        box.addView(label("格式"));
        compFmtRow = new LinearLayout(this);
        box.addView(compFmtRow);


        box.addView(labelWithTop("压缩档位"));
        compLvlRow = new LinearLayout(this);
        box.addView(compLvlRow);

        box.addView(labelWithTop("分卷"));
        compVolRow = new LinearLayout(this);
        box.addView(compVolRow);

        box.addView(labelWithTop("嵌套层数"));
        compLayerRow = new LinearLayout(this);
        box.addView(compLayerRow);

        box.addView(labelWithTop("线程（默认 N-1，最高 N-1）"));
        compThreadsInput = new EditText(this);
        compThreadsInput.setSingleLine(true);
        compThreadsInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        compThreadsInput.setTextSize(13);
        compThreadsInput.setText(String.valueOf(compThreads));
        compThreadsInput.setHint("1 - " + maxCompressThreads);
        box.addView(compThreadsInput);
        TextView threadHint = new TextView(this);
        threadHint.setText("当前 CPU 可用 " + Runtime.getRuntime().availableProcessors()
                + " 线程；默认与最高都是 " + maxCompressThreads + "（N-1）");
        threadHint.setTextSize(11);
        threadHint.setTextColor(UiKit.TEXT_SUB);
        threadHint.setPadding(0, UiKit.dp(this, 3), 0, 0);
        box.addView(threadHint);

        box.addView(labelWithTop("密码（可选，7Z 支持头部加密）"));
        LinearLayout pwdRow = new LinearLayout(this);
        pwdRow.setOrientation(LinearLayout.HORIZONTAL);
        pwdRow.setGravity(Gravity.CENTER_VERTICAL);
        compPwdInput = new EditText(this);
        compPwdInput.setHint("不加密就留空");
        compPwdInput.setSingleLine(true);
        compPwdInput.setTextSize(13);
        pwdRow.addView(compPwdInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView pickPwd = UiKit.smallButton(this, "密码本");
        pickPwd.setOnClickListener(v -> showCompressPwdPick());
        LinearLayout.LayoutParams pplp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pplp.leftMargin = UiKit.dp(this, 6);
        pwdRow.addView(pickPwd, pplp);
        box.addView(pwdRow);

        box.addView(labelWithTop("文件名"));
        compNameInput = new EditText(this);
        compNameInput.setSingleLine(true);
        compNameInput.setTextSize(13);
        if (compNameInput.getText().toString().isEmpty()) {
            String stamp = new java.text.SimpleDateFormat("yyyyMMdd_HHmm", Locale.US)
                    .format(new java.util.Date());
            compNameInput.setText("压缩包_" + stamp);
        }
        box.addView(compNameInput);

        box.addView(labelWithTop("默认压缩目录"));
        compressDefaultEdit = new EditText(this);
        compressDefaultEdit.setSingleLine(true);
        compressDefaultEdit.setTextSize(12);
        compressDefaultEdit.setText(outSettings.getCompressDefault());
        TextView pickDef = UiKit.smallButton(this, "选择");
        pickDef.setOnClickListener(v -> chooseDirectory(startDir(compressDefaultEdit.getText().toString()), f -> {
            compressDefaultEdit.setText(f.getAbsolutePath());
            outSettings.setCompressDefault(f.getAbsolutePath());
            toast("已设置默认压缩目录");
        }));
        TextView clearDef = UiKit.smallButton(this, "清除");
        clearDef.setOnClickListener(v -> {
            compressDefaultEdit.setText("");
            outSettings.clearCompressDefault();
            toast("已清除默认压缩目录");
        });
        box.addView(editWithButtons(compressDefaultEdit, pickDef, clearDef));

        box.addView(labelWithTop("本次压缩到"));
        compressThisEdit = new EditText(this);
        compressThisEdit.setSingleLine(true);
        compressThisEdit.setTextSize(12);
        compressThisEdit.setHint("留空使用默认目录");
        compressThisEdit.setText(thisCompressDirText);
        TextView pickThis = UiKit.smallButton(this, "选择");
        pickThis.setOnClickListener(v -> chooseDirectory(startDir(compressThisEdit.getText().toString()), f -> {
            thisCompressDirText = f.getAbsolutePath();
            compressThisEdit.setText(f.getAbsolutePath());
        }));
        box.addView(editWithButtons(compressThisEdit, pickThis, null));

        chkVerifyZip = new CheckBox(this);
        chkVerifyZip.setText("压缩后校验");
        chkVerifyZip.setTextSize(13);
        chkVerifyZip.setTextColor(UiKit.TEXT);
        box.addView(chkVerifyZip, topLp(10));

        chkDelZip = new CheckBox(this);
        chkDelZip.setText("校验通过后删除源文件");
        chkDelZip.setTextSize(13);
        chkDelZip.setTextColor(UiKit.TEXT);
        chkDelZip.setOnCheckedChangeListener((b, checked) -> {
            if (checked && chkVerifyZip != null) chkVerifyZip.setChecked(true);
        });
        box.addView(chkDelZip, topLp(2));

        chkSumZip = new CheckBox(this);
        chkSumZip.setText("生成校验文件（.sha256 + 拖我校验.bat）");
        chkSumZip.setTextSize(13);
        chkSumZip.setTextColor(UiKit.TEXT);
        box.addView(chkSumZip, topLp(2));

        LinearLayout actRow = new LinearLayout(this);
        actRow.setGravity(Gravity.END);
        actRow.setPadding(0, UiKit.dp(this, 14), 0, 0);
        TextView btnCancelSheet = UiKit.smallButton(this, "取消");
        btnCancelSheet.setOnClickListener(v -> compDialog.dismiss());
        TextView btnStart = UiKit.button(this, "开始压缩", true);
        btnStart.setOnClickListener(v -> startCompressFromSheet());
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                UiKit.dp(this, 120), UiKit.dp(this, 42));
        bp.rightMargin = UiKit.dp(this, 8);
        actRow.addView(btnCancelSheet, bp);
        LinearLayout.LayoutParams bp2 = new LinearLayout.LayoutParams(
                UiKit.dp(this, 150), UiKit.dp(this, 42));
        actRow.addView(btnStart, bp2);
        box.addView(actRow);

        // 档位/分卷的 chip 依赖上面字段，创建完再填
        refreshCompChips();

        sc.addView(box);
        compDialog = new AlertDialog.Builder(this).setView(sc).create();
        compDialog.show();
        if (compDialog.getWindow() != null) {
            int h = (int) (getResources().getDisplayMetrics().heightPixels * 0.84);
            compDialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, h);
            compDialog.getWindow().setBackgroundDrawable(UiKit.round(Color.WHITE, UiKit.dp(this, 16)));
        }
        refreshCompSrc();
    }

    private void refreshCompChips() {
        if (compFmtRow != null) {
            fillChips(compFmtRow, new String[]{"7z", "ZIP"}, new String[]{"7z", "zip"},
                    compFormat, v -> { compFormat = v; refreshCompChips(); });
        }
        if (compLvlRow != null) {
            fillChips(compLvlRow,
                    new String[]{"仅储存", "快速压缩", "极限压缩（速度极慢）"},
                    new String[]{"0", "3", "9"},
                    String.valueOf(compLevel),
                    v -> { compLevel = Integer.parseInt(v); refreshCompChips(); });
        }
        if (compVolRow != null) {
            fillChips(compVolRow,
                    new String[]{"不分卷", "100MB", "500MB", "1GB", "10GB"},
                    new String[]{"0", "104857600", "524288000", "1073741824", "10737418240"},
                    compVolCount > 0 ? "" : String.valueOf(compVolume),
                    v -> { compVolume = Long.parseLong(v); compVolCount = 0; refreshCompChips(); });
            boolean custom = compVolCount == 0 && compVolume > 0 && !isPresetVolume(compVolume);
            TextView customChip = chip(custom ? "自定义 " + Util.size(compVolume) : "自定义…", custom);
            customChip.setOnClickListener(v -> showCustomVolumeDialog());
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            compVolRow.addView(customChip, lp);
            // 按「分成几份」分卷：总数/份数 就是每卷大小
            TextView countChip = chip(compVolCount > 0 ? "分 " + compVolCount + " 份" : "按数量…",
                    compVolCount > 0);
            countChip.setOnClickListener(v -> showVolumeCountDialog());
            LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp2.leftMargin = UiKit.dp(this, 6);
            compVolRow.addView(countChip, lp2);
        }
        if (compLayerRow != null) {
            fillChips(compLayerRow,
                    new String[]{"1 层", "2 层", "3 层", "5 层"},
                    new String[]{"1", "2", "3", "5"},
                    String.valueOf(compLayers),
                    v -> { compLayers = Integer.parseInt(v); refreshCompChips(); });
        }
    }

    private boolean isPresetVolume(long v) {
        return v == 0 || v == 104857600L || v == 524288000L
                || v == 1073741824L || v == 10737418240L;
    }

    /** 自己填分卷大小：数值 + MB/GB，保留原有的固定档位。 */
    private void showCustomVolumeDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = UiKit.dp(this, 18);
        box.setPadding(p, UiKit.dp(this, 8), p, 0);

        TextView hint = new TextView(this);
        hint.setText("输入每个分卷的大小，例如 200MB、1.5GB。");
        hint.setTextSize(12);
        hint.setTextColor(UiKit.TEXT_SUB);
        hint.setPadding(0, 0, 0, UiKit.dp(this, 8));
        box.addView(hint);

        EditText number = new EditText(this);
        number.setHint("数值");
        number.setSingleLine(true);
        number.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
                | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
        long mb = compVolume > 0 ? compVolume / 1048576L : 200L;
        number.setText(String.valueOf(Math.max(1, mb)));
        number.setTextSize(14);
        box.addView(number);

        RadioGroup units = new RadioGroup(this);
        RadioButton mbBtn = new RadioButton(this);
        mbBtn.setText("MB");
        mbBtn.setChecked(true);
        RadioButton gbBtn = new RadioButton(this);
        gbBtn.setText("GB");
        units.addView(mbBtn);
        units.addView(gbBtn);
        box.addView(units);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("自定义分卷")
                .setView(box)
                .setPositiveButton("确定", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                double value = Double.parseDouble(number.getText().toString().trim());
                if (value <= 0) { toast("分卷大小要大于 0"); return; }
                long bytes = (long) (value * (gbBtn.isChecked() ? 1073741824D : 1048576D));
                if (bytes < 1024L * 1024L) { toast("最小 1MB"); return; }
                if (bytes > 1024L * 1024L * 1024L * 1024L) { toast("分卷太大了"); return; }
                compVolume = bytes;
                compVolCount = 0;
                dialog.dismiss();
                refreshCompChips();
            } catch (Exception e) {
                toast("请输入数字，例如 200 或 1.5");
            }
        }));
        dialog.show();
    }

    /** 按数量分卷：填几份，每卷 = 原始总量 / 份数 */
    private void showVolumeCountDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = UiKit.dp(this, 18);
        box.setPadding(p, UiKit.dp(this, 8), p, 0);

        TextView hint = new TextView(this);
        hint.setText("分成几份？每卷大小 = 总量 ÷ 份数，压缩后体积变小，实际卷数可能少一点。");
        hint.setTextSize(12);
        hint.setTextColor(UiKit.TEXT_SUB);
        hint.setPadding(0, 0, 0, UiKit.dp(this, 8));
        box.addView(hint);

        EditText count = new EditText(this);
        count.setHint("份数，比如 3");
        count.setSingleLine(true);
        count.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        count.setText(String.valueOf(compVolCount > 0 ? compVolCount : 3));
        count.setTextSize(14);
        box.addView(count);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("按数量分卷")
                .setView(box)
                .setPositiveButton("确定", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            int n;
            try {
                n = Integer.parseInt(count.getText().toString().trim());
            } catch (Exception e) {
                toast("请填整数"); return;
            }
            if (n < 2 || n > 99) { toast("份数填 2 到 99"); return; }
            long total = 0;
            for (CompressEngine.Item it : compItems) if (it.size > 0) total += it.size;
            if (total <= 0) { toast("先添加内容，总量还不知道"); return; }
            long per = Math.max(1048576L, total / n);
            compVolCount = n;
            compVolume = per;
            dialog.dismiss();
            refreshCompChips();
        }));
        dialog.show();
    }

    private void refreshCompSrc() {
        if (compSrcView == null) return;
        if (compItems.isEmpty()) {
            compSrcView.setText("还没有添加内容。可以选多个文件，也可以整个文件夹打包。");
            return;
        }
        StringBuilder sb = new StringBuilder();
        long total = 0;
        for (CompressEngine.Item it : compItems) if (it.size > 0) total += it.size;
        int show = Math.min(compItems.size(), 4);
        for (int i = 0; i < show; i++) {
            CompressEngine.Item it = compItems.get(i);
            sb.append("· ").append(it.arcName);
            if (it.size >= 0) sb.append("  ").append(Util.size(it.size));
            sb.append('\n');
        }
        if (compItems.size() > show) sb.append("… 还有 ").append(compItems.size() - show).append(" 项\n");
        sb.append("合计 ").append(compItems.size()).append(" 项");
        if (total > 0) sb.append(" · ").append(Util.size(total));
        compSrcView.setText(sb.toString().trim());
    }

    private void pickCompFiles() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try { startActivityForResult(i, REQ_COMP_FILES); }
        catch (Exception e) { toast("没有找到文件选择器"); }
    }

    private void pickCompFolder() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        try { startActivityForResult(i, REQ_COMP_TREE); }
        catch (Exception e) { toast("没有找到文件夹选择器"); }
    }

    private void showCompressPwdPick() {
        List<PasswordBook.Item> items = pwdBook.load();
        if (items.isEmpty()) { toast("密码本还是空的"); return; }
        String[] labels = new String[items.size()];
        for (int i = 0; i < items.size(); i++) {
            PasswordBook.Item it = items.get(i);
            labels[i] = it.pwd + (it.note == null || it.note.isEmpty() ? "" : "  ·  " + it.note);
        }
        new AlertDialog.Builder(this)
                .setTitle("从密码本选密码")
                .setItems(labels, (d, w) -> {
                    if (compPwdInput != null) compPwdInput.setText(items.get(w).pwd);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private int chosenCompressThreads() {
        int n = maxCompressThreads;
        if (compThreadsInput != null) {
            try { n = Integer.parseInt(compThreadsInput.getText().toString().trim()); }
            catch (Exception ignored) { n = maxCompressThreads; }
            n = CompressEngine.clampThreads(n, maxCompressThreads);
            compThreadsInput.setText(String.valueOf(n));
        } else {
            n = CompressEngine.clampThreads(compThreads, maxCompressThreads);
        }
        compThreads = n;
        return n;
    }

    private void saveCompressDefaultField() {
        if (compressDefaultEdit != null && outSettings != null) {
            outSettings.setCompressDefault(compressDefaultEdit.getText().toString());
        }
    }

    private File resolveCompressOutDir() {
        saveCompressDefaultField();
        String thisTime = compressThisEdit == null ? thisCompressDirText
                : compressThisEdit.getText().toString().trim();
        thisCompressDirText = thisTime;
        File dir = outSettings.resolveCompressDir(thisTime);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    private void startCompressFromSheet() {
        if (compItems.isEmpty()) { toast("先添加要压缩的文件或文件夹"); return; }
        String pwd = compPwdInput == null ? "" : compPwdInput.getText().toString();
        String name = compNameInput == null ? "" : compNameInput.getText().toString().trim();
        if (name.isEmpty()) name = "压缩包";
        int layers;
        try { layers = Integer.parseInt(String.valueOf(compLayers)); }
        catch (Exception e) { layers = 1; }
        layers = Math.max(1, Math.min(layers, MAX_DEPTH));
        int threads = chosenCompressThreads();
        File outDir = resolveCompressOutDir();

        long vol = compVolume;
        if (compVolCount > 0) {
            long total = 0;
            for (CompressEngine.Item it : compItems) if (it.size > 0) total += it.size;
            if (total > 0) {
                long kb = Math.max(1, (long) Math.ceil(total / (double) compVolCount / 1024d));
                vol = kb * 1024L;
            }
        }
        if (layers > 1 && vol > 0) {
            toast("嵌套压缩要整包再套一层，分卷已关掉");
            vol = 0;
        }
        final String base = name, fmt = compFormat, pw = pwd;
        final int lv = compLevel, ly = layers, th = threads;
        final long volume = vol;
        final List<CompressEngine.Item> items = new ArrayList<>(compItems);
        final boolean doVerify = chkVerifyZip != null && chkVerifyZip.isChecked();
        final boolean doDelete = chkDelZip != null && chkDelZip.isChecked();
        final boolean doSum = chkSumZip != null && chkSumZip.isChecked();
        final List<Uri> srcUris = new ArrayList<>(compSourceUris);
        final List<Uri> treeUris = new ArrayList<>(compTreeUris);
        final List<File> localRoots = new ArrayList<>(compLocalRoots);
        if (compDialog != null) compDialog.dismiss();

        if (doDelete) {
            StringBuilder names = new StringBuilder();
            for (int i = 0; i < Math.min(items.size(), 8); i++) {
                if (i > 0) names.append("\n");
                names.append("  ").append(items.get(i).arcName);
            }
            if (items.size() > 8) names.append("\n  …等共 ").append(items.size()).append(" 项");
            new AlertDialog.Builder(this)
                    .setTitle("确认删除源文件")
                    .setMessage("只有校验通过才会删除这些源文件：\n" + names + "\n\n继续吗？")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("继续", (d, w) -> startCompress(
                            base, fmt, lv, volume, pw, items, ly, th, outDir,
                            doVerify, doDelete, doSum, srcUris, treeUris, localRoots))
                    .show();
            return;
        }
        startCompress(base, fmt, lv, volume, pw, items, ly, th, outDir,
                doVerify, doDelete, doSum, srcUris, treeUris, localRoots);
    }

    private void togglePause() {
        if (worker == null || !worker.isAlive() || cancelled) return;
        if (!paused) {
            paused = true;
            suspendActiveProcess();
            btnPause.setText("继续");
            appendLog("已暂停，点「继续」恢复。");
        } else {
            paused = false;
            resumeActiveProcess();
            synchronized (pauseLock) { pauseLock.notifyAll(); }
            btnPause.setText("暂停");
            appendLog("继续…");
        }
    }

    private void confirmCancelTask() {
        if (worker == null || !worker.isAlive() || cancelled) return;
        new AlertDialog.Builder(this)
                .setTitle("确认取消")
                .setMessage("确定要取消当前任务吗？\n\n"
                        + "取消后会停止解压 / 压缩，并清理这次已经解出或压出的文件、半成品和本次新建的目录；\n"
                        + "输出目录里原本就有的文件不会动。")
                .setPositiveButton("取消任务", (d, w) -> doCancelTask())
                .setNegativeButton("继续任务", null)
                .show();
    }

    private void doCancelTask() {
        if (worker == null || !worker.isAlive() || cancelled) return;
        paused = false;
        resumeActiveProcess();
        synchronized (pauseLock) { pauseLock.notifyAll(); }
        cancelled = true;
        btnPause.setText("暂停");
        releasePasswordWait();
        appendLog("正在取消…");
    }

    /** Java 引擎在循环里调用 Cb.isCancelled()，顺便在这里阻塞实现暂停。 */
    private void waitIfPaused() {
        if (!paused) return;
        synchronized (pauseLock) {
            while (paused && !cancelled) {
                try { pauseLock.wait(150); } catch (InterruptedException ignored) { }
            }
        }
    }

    private void onWorkerProcess(Process p, boolean start) {
        if (start) {
            synchronized (procLock) { activeProcess = p; }
            if (paused && !cancelled) suspendProcess(p, true);
        } else {
            synchronized (procLock) {
                if (activeProcess == p) activeProcess = null;
            }
        }
    }

    private void suspendActiveProcess() {
        Process p;
        synchronized (procLock) { p = activeProcess; }
        if (p != null) suspendProcess(p, true);
    }

    private void resumeActiveProcess() {
        Process p;
        synchronized (procLock) { p = activeProcess; }
        if (p != null) suspendProcess(p, false);
    }

    /** 7zzs 是外部进程，纯 Java 循环里的暂停标志拦不住它，直接给它发 SIGSTOP / SIGCONT。 */
    private static void suspendProcess(Process p, boolean pause) {
        if (p == null) return;
        try {
            long pid = -1;
            Class<?> c = p.getClass();
            while (c != null && pid <= 0) {
                try {
                    java.lang.reflect.Method m = c.getDeclaredMethod("pid");
                    m.setAccessible(true);
                    Object v = m.invoke(p);
                    if (v instanceof Number) pid = ((Number) v).longValue();
                } catch (Throwable ignored) { }
                if (pid <= 0) {
                    try {
                        java.lang.reflect.Field f = c.getDeclaredField("pid");
                        f.setAccessible(true);
                        Object v = f.get(p);
                        if (v instanceof Number) pid = ((Number) v).longValue();
                    } catch (Throwable ignored) { }
                }
                c = c.getSuperclass();
            }
            if (pid <= 0) pid = find7zzsChildPid();
            if (pid > 0) Os.kill((int) pid, pause ? 19 : 18);   // SIGSTOP / SIGCONT
        } catch (Throwable ignored) { }
    }

    /** 旧系统拿不到 Process.pid 时的兜底：在 /proc 里找本进程的 7zzs 子进程。 */
    private static long find7zzsChildPid() {
        try {
            int self = android.os.Process.myPid();
            File[] dirs = new File("/proc").listFiles();
            if (dirs == null) return -1;
            for (File d : dirs) {
                String n = d.getName();
                if (n.isEmpty()) continue;
                boolean digits = true;
                for (int i = 0; i < n.length(); i++) {
                    char c = n.charAt(i);
                    if (c < '0' || c > '9') { digits = false; break; }
                }
                if (!digits) continue;
                try {
                    String stat = readSmallFile(new File(d, "stat"));
                    int rp = stat.lastIndexOf(')');
                    if (rp < 0 || rp + 2 >= stat.length()) continue;
                    String[] rest = stat.substring(rp + 2).trim().split("\\s+");
                    if (rest.length < 2) continue;
                    if (Integer.parseInt(rest[1]) != self) continue;
                    String cmd = readSmallFile(new File(d, "cmdline"));
                    if (cmd.contains("7zzs") || stat.substring(0, rp).contains("7zzs")) {
                        return Long.parseLong(n);
                    }
                } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
        return -1;
    }

    private static String readSmallFile(File f) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[1024];
            int n = in.read(b);
            return n <= 0 ? "" : new String(b, 0, n, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    /** 开始新任务前把正在跑的旧任务停掉并解除暂停，避免卡在暂停门里。 */
    private void forceStopCurrent() {
        paused = false;
        resumeActiveProcess();
        synchronized (pauseLock) { pauseLock.notifyAll(); }
        cancelled = true;
    }

    private void showTaskButtons() {
        paused = false;
        synchronized (procLock) { activeProcess = null; }
        btnPause.setText("暂停");
        btnPause.setVisibility(View.VISIBLE);
        btnCancel.setVisibility(View.VISIBLE);
    }

    private void hideTaskButtons() {
        paused = false;
        btnPause.setText("暂停");
        btnPause.setVisibility(View.GONE);
        btnCancel.setVisibility(View.GONE);
    }

    private void startCompress(String base, String fmt, int lv, long vol, String pwd,
                               List<CompressEngine.Item> items, int layers) {
        startCompress(base, fmt, lv, vol, pwd, items, layers, compThreads,
                resolveCompressOutDir(), false, false, false,
                new ArrayList<>(compSourceUris), new ArrayList<>(compTreeUris),
                new ArrayList<>(compLocalRoots));
    }

    private void startCompress(String base, String fmt, int lv, long vol, String pwd,
                               List<CompressEngine.Item> items, int layers, int threads, File outDir,
                               boolean verifyZip, boolean deleteSrc, boolean mkSum,
                               List<Uri> sourceUris, List<Uri> treeUris, List<File> localRoots) {
        if (worker != null && worker.isAlive()) {
            forceStopCurrent();
            try { worker.join(1200); } catch (InterruptedException ignored) { }
        }
        cancelled = false;
        resultCard.setVisibility(View.GONE);
        taskCard.setVisibility(View.VISIBLE);
        barTotal.setProgress(0);
        barFile.setProgress(0);
        tvLog.setText("");
        showTaskButtons();
        tvTaskName.setText(base + "." + fmt);
        tvTaskMeta.setText(items.size() + " 项 · " + CompressEngine.levelName(lv)
                + (vol > 0 ? " · 分卷 " + Util.size(vol) : "")
                + " · 线程 " + threads
                + (pwd.isEmpty() ? "" : " · 加密"));
        tvEntryLabel.setText("准备中…");
        lastVerifyNote = "";

        final File outDirF = outDir;
        final int threadsF = threads;
        final boolean verifyF = verifyZip, deleteF = deleteSrc, sumF = mkSum;
        final List<Uri> srcUrisF = new ArrayList<>(sourceUris);
        final List<Uri> treeUrisF = new ArrayList<>(treeUris);
        final List<File> localRootsF = new ArrayList<>(localRoots);
        final long t0 = System.currentTimeMillis();
        worker = new Thread(() -> {
            CompressEngine.Options o = new CompressEngine.Options();
            o.format = fmt;
            o.level = lv;
            o.volumeBytes = vol;
            o.password = pwd;
            o.outDir = outDirF;
            o.baseName = base;
            o.threads = threadsF;

            long[] lastUi = {0};
            CompressEngine.Cb cb = new CompressEngine.Cb() {
                public void onProgress(long done, long total, String name) {
                    long now = System.currentTimeMillis();
                    if (now - lastUi[0] < 180) return;
                    lastUi[0] = now;
                    post(() -> {
                        if (total > 0) barTotal.setProgress(Math.min(1f, done / (float) total));
                        else barTotal.setProgress(0.5f);
                        barFile.setProgress(1f);
                        tvEntryLabel.setText(name);
                    });
                }
                public void onLog(String line) { post(() -> appendLog(line)); }
                public boolean isCancelled() { waitIfPaused(); return cancelled; }
                public void onProcessStart(Process p) { onWorkerProcess(p, true); }
                public void onProcessEnd(Process p) { onWorkerProcess(p, false); }
            };

            CompressEngine.Result fin = CompressEngine.compress(MainActivity.this, o, items, cb);
            List<File> made = new ArrayList<>();
            if (fin.outFiles != null) made.addAll(fin.outFiles);
            // 嵌套压缩：把压好的包再套一层，中间层压完就删，只留最外层
            for (int L = 2; L <= layers && fin.code == CompressEngine.OK && !cancelled; L++) {
                if (fin.outFiles.isEmpty()) break;
                final File src = fin.outFiles.get(0);
                final int curL = L;
                post(() -> appendLog("第 " + curL + " 层：把 " + src.getName() + " 再压一层"));
                List<CompressEngine.Item> one = new ArrayList<>();
                one.add(new CompressEngine.Item(src.getName(), src.length(),
                        () -> new java.io.FileInputStream(src), src, null));
                CompressEngine.Options o2 = new CompressEngine.Options();
                o2.format = fmt;
                o2.level = lv;
                o2.volumeBytes = 0;          // 嵌套时强制不分卷
                o2.password = pwd;
                o2.outDir = outDirF;
                o2.baseName = base + "_层" + L;
                o2.threads = threadsF;
                CompressEngine.Result r2 = CompressEngine.compress(MainActivity.this, o2, one, cb);
                if (r2.code != CompressEngine.OK) { fin = r2; break; }
                src.delete();
                made.remove(src);
                made.addAll(r2.outFiles);
                fin = r2;
            }
            // 点取消时把这次嵌套压缩前面几层已经生成的中间/最终包全部删掉
            if (cancelled && fin.code == CompressEngine.OK) {
                fin.code = CompressEngine.ERR_CANCELLED;
                fin.message = "已取消";
            }
            if (fin.code == CompressEngine.ERR_CANCELLED) {
                for (File f : made) Util.deleteQuiet(f);
                fin.outFiles.clear();
            }

            StringBuilder extra = new StringBuilder();
            boolean verifiedOk = false;
            if (fin.code == CompressEngine.OK && verifyF) {
                post(() -> appendLog("开始校验压缩包…"));
                File target = fin.outFiles.isEmpty() ? null : fin.outFiles.get(0);
                VerifyEngine.Result vr = VerifyEngine.verifyCompressed(MainActivity.this, target, pwd);
                verifiedOk = vr.ok;
                extra.append(vr.ok ? "\n\n【校验通过】" : "\n\n【校验失败】").append(vr.message);
                final boolean ok = vr.ok;
                final String msg = vr.message;
                post(() -> appendLog((ok ? "压缩包校验通过：" : "压缩包校验失败：") + msg));
            }
            if (fin.code == CompressEngine.OK && sumF) {
                String note = writeChecksumFiles(fin.outFiles);
                extra.append(note);
            }
            if (fin.code == CompressEngine.OK && deleteF) {
                if (verifiedOk) {
                    DeleteStats ds = deletePickedSources(srcUrisF, treeUrisF, localRootsF);
                    extra.append("\n\n已删除源文件 ").append(ds.deleted).append(" 个");
                    if (!ds.failed.isEmpty()) {
                        extra.append("，").append(ds.failed.size()).append(" 个删不掉：");
                        for (int i = 0; i < Math.min(5, ds.failed.size()); i++) {
                            extra.append("\n").append(ds.failed.get(i));
                        }
                    }
                    final int del = ds.deleted;
                    post(() -> appendLog("校验通过，已删除源文件 " + del + " 个"));
                    if (ds.deleted > 0) {
                        post(() -> {
                            compItems.clear();
                            compSourceUris.clear();
                            compTreeUris.clear();
                            compLocalRoots.clear();
                            refreshCompSrc();
                        });
                    }
                } else {
                    extra.append("\n\n校验未通过，源文件已保留");
                    post(() -> appendLog("校验未通过，已跳过删除源文件"));
                }
            }
            final CompressEngine.Result done = fin;
            final String notes = extra.toString();
            post(() -> finishCompress(done, base, fmt, outDirF,
                    System.currentTimeMillis() - t0, notes));
        }, "lvxia-zip");
        worker.start();
    }

    private void finishCompress(CompressEngine.Result r, String base, String fmt, File outDir, long ms) {
        finishCompress(r, base, fmt, outDir, ms, "");
    }

    private void finishCompress(CompressEngine.Result r, String base, String fmt, File outDir,
                                long ms, String notes) {
        hideTaskButtons();
        barTotal.setProgress(1f);
        barFile.setProgress(1f);
        resultCard.setVisibility(View.VISIBLE);
        lastResultDir = outDir;
        lastSingleFile = null;
        btnAgain.setText("再压一个");
        btnAgain.setOnClickListener(v -> showCompressSheet());
        btnOpenFile.setVisibility(View.GONE);

        if (r.code == CompressEngine.OK) {
            long size = 0;
            List<String> names = new ArrayList<>();
            for (File f : r.outFiles) { size += f.length(); names.add(f.getName()); }
            if (r.outFiles.size() == 1) {
                lastSingleFile = r.outFiles.get(0);
                btnOpenFile.setVisibility(View.VISIBLE);
            }
            tvResultTitle.setText("压缩完成");
            tvResultTitle.setTextColor(UiKit.GREEN);
            tvResultPath.setText(String.format(Locale.US, "%s · %d 项 · %s · %d 个文件 · 用时 %s\n%s%s",
                    base, r.files, Util.size(size), r.outFiles.size(), Util.time(ms),
                    outDir.getAbsolutePath(), notes == null ? "" : notes));
            appendLog("✓ 压缩完成：" + TextUtils.join("、", names));
            if (notes != null && !notes.isEmpty()) appendLog(notes.trim());
            tvTaskMeta.setText("完成");
            OutputHistory.Record rec = OutputHistory.compress(base + "." + fmt, r.outFiles, size);
            if (rec != null) {
                outHistory.add(rec);
                refreshHistoryIfVisible();
            }
            showCompressDoneDialog(base, r.outFiles, size, outDir, notes);
        } else if (r.code == CompressEngine.ERR_CANCELLED) {
            tvResultTitle.setText("已取消");
            tvResultTitle.setTextColor(UiKit.TEXT_SUB);
            tvResultPath.setText("没有生成文件。");
            tvTaskMeta.setText("已取消");
        } else {
            tvResultTitle.setText("压缩失败");
            tvResultTitle.setTextColor(0xFFB3261E);
            tvResultPath.setText(base + "." + fmt + " — " + r.message);
            appendLog("✗ 压缩失败：" + r.message);
            tvTaskMeta.setText("失败");
        }
    }

    /** 压缩成功后的结果弹窗：确认 = 关掉什么都不动；分享 = 直接发给别的 App。 */
    private void showCompressDoneDialog(String base, List<File> files, long size, File outDir) {
        showCompressDoneDialog(base, files, size, outDir, "");
    }

    private void showCompressDoneDialog(String base, List<File> files, long size, File outDir,
                                        String notes) {
        if (isFinishing() || files == null || files.isEmpty()) return;
        String name = files.size() == 1 ? files.get(0).getName() : base + "（" + files.size() + " 个分卷）";
        new AlertDialog.Builder(this)
                .setTitle("压缩完成")
                .setMessage(name + " · " + Util.size(size) + "\n\n" + outDir.getAbsolutePath()
                        + (notes == null ? "" : notes))
                .setNegativeButton("确认", null)
                .setPositiveButton("分享", (d, w) -> shareFiles(files))
                .show();
    }

    // ============================================================ 输出目录

    private void saveUnzipDefaultField() {
        if (unzipDefaultEdit != null && outSettings != null) {
            outSettings.setUnzipDefault(unzipDefaultEdit.getText().toString());
        }
    }

    private File realFileOf(Uri uri) {
        if (uri != null && "file".equals(uri.getScheme())) {
            String p = uri.getPath();
            if (p != null && !p.isEmpty()) return new File(p);
        }
        return null;
    }

    private String thisUnzipDir() {
        return unzipThisEdit == null ? thisUnzipDirText
                : unzipThisEdit.getText().toString().trim();
    }

    private File resolveUnzipOutDir(Uri uri, String thisTimeDir) {
        String thisTime = thisTimeDir == null ? "" : thisTimeDir.trim();
        File base = outSettings.resolveUnzipDir(thisTime, realFileOf(uri));
        //noinspection ResultOfMethodCallIgnored
        base.mkdirs();
        return base;
    }

    private VerifyEngine.Result verifyExtractedSource(Uri uri, String pwd, File outDir, int depth) {
        ParcelFileDescriptor hold = null;
        try {
            String path;
            if ("file".equals(uri.getScheme())) {
                path = uri.getPath();
            } else {
                hold = getContentResolver().openFileDescriptor(uri, "r");
                if (hold == null) return new VerifyEngine.Result(false, "打不开原压缩包，没法校验");
                path = "/proc/" + android.os.Process.myPid() + "/fd/" + hold.getFd();
            }
            return VerifyEngine.verifyExtracted(this, path, pwd, outDir, depth, new CbImpl());
        } catch (Throwable t) {
            return new VerifyEngine.Result(false, "校验出错：" + t.getMessage());
        } finally {
            if (hold != null) try { hold.close(); } catch (Exception ignored) { }
        }
    }

    private boolean deleteSourceUri(Uri uri) {
        if (uri == null) return false;
        if ("file".equals(uri.getScheme())) {
            File f = new File(uri.getPath());
            return !f.exists() || Util.deleteQuietBool(f);
        }
        try {
            return DocumentsContract.deleteDocument(getContentResolver(), uri);
        } catch (Throwable t) {
            return false;
        }
    }

    private static class DeleteStats {
        int deleted = 0;
        final List<String> failed = new ArrayList<>();
    }

    private DeleteStats deletePickedSources(List<Uri> sourceUris, List<Uri> treeUris,
                                            List<File> localRoots) {
        DeleteStats st = new DeleteStats();
        for (Uri tree : treeUris) {
            if (deleteSourceUri(tree)) st.deleted++;
            else st.failed.add("文件夹：" + tree.getLastPathSegment());
        }
        for (Uri u : sourceUris) {
            if (deleteSourceUri(u)) st.deleted++;
            else if (u != null) st.failed.add(String.valueOf(u.getLastPathSegment()));
        }
        for (File f : localRoots) {
            if (Util.deleteQuietBool(f)) st.deleted++;
            else st.failed.add(f.getName());
        }
        return st;
    }

    private String checksumBaseName(String fileName) {
        String base = fileName == null ? "archive" : fileName;
        if (base.matches(".*\\.\\d{3}$")) base = base.substring(0, base.length() - 4);
        int dot = base.lastIndexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        if (base.isEmpty()) base = "archive";
        return base;
    }

    /** 生成 .sha256（每个文件一行）和「拖我校验.bat」，返回给结果弹窗的文字。 */
    private String writeChecksumFiles(List<File> files) {
        if (files == null || files.isEmpty()) return "";
        File dir = files.get(0).getParentFile();
        if (dir == null) return "";
        StringBuilder lines = new StringBuilder();
        for (File f : files) {
            if (f == null || !f.isFile()) continue;
            try {
                final String fn = f.getName();
                post(() -> appendLog("计算校验值：" + fn + " …"));
                lines.append(Util.sha256(f)).append("  ").append(f.getName()).append("\n");
            } catch (Throwable t) {
                final String em = t.getMessage() == null ? t.toString() : t.getMessage();
                post(() -> appendLog("算不出校验值：" + em));
            }
        }
        if (lines.length() == 0) return "";
        String sumName = checksumBaseName(files.get(0).getName()) + ".sha256";
        File sum = new File(dir, sumName);
        try {
            Util.writeText(sum, lines.toString(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            final String em = t.getMessage() == null ? t.toString() : t.getMessage();
            post(() -> appendLog("校验文件写不出来：" + em));
            return "";
        }
        File bat = new File(dir, "拖我校验.bat");
        boolean batOk = bat.exists();
        if (!batOk) {
            try {
                Charset gbk;
                try { gbk = Charset.forName("GBK"); } catch (Throwable t) { gbk = StandardCharsets.UTF_8; }
                Util.writeText(bat, Util.DRAG_VERIFY_BAT, gbk);
                batOk = true;
            } catch (Throwable t) {
                final String em = t.getMessage() == null ? t.toString() : t.getMessage();
                post(() -> appendLog("校验脚本写不出来：" + em));
            }
        }
        return "\n\n校验文件：" + sumName + (batOk ? "，拖我校验.bat" : "");
    }

    private File currentOutDir() {
        if (hasStorageAccess()) {
            return new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), outSubDir);
        }
        return new File(getExternalFilesDir(null), "out");
    }

    private File outRoot() {
        File base = currentOutDir();
        //noinspection ResultOfMethodCallIgnored
        base.mkdirs();
        return base;
    }

    // ============================================================ 选包

    private void pickArchive() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (Exception e) {
            toast("没有找到文件选择器");
        }
    }

    private void pickFolder() {
        if (worker != null && worker.isAlive()) {
            toast("当前有任务在跑，先等它结束或取消");
            return;
        }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_PICK_TREE);
        } catch (Exception e) {
            toast("没有找到文件夹选择器");
        }
    }

    /** 递归扫描 SAF 文件夹里的压缩包入口（分卷只收第一卷，跳过文档/安装包） */
    private void walkTreeForArchives(Uri treeUri, String docId, String prefix,
                                     java.util.TreeMap<String, Uri> out, int depth, int[] scanned) {
        if (depth > 12 || out == null) return;
        if (scanned[0] > 5000) return;
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId);
        ContentResolver cr = getContentResolver();
        try (Cursor c = cr.query(children, new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null)) {
            if (c == null) return;
            while (c.moveToNext()) {
                if (scanned[0] > 5000) return;
                String id = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                if (id == null || name == null) continue;
                String arc = prefix.isEmpty() ? name : prefix + "/" + name;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    walkTreeForArchives(treeUri, id, arc, out, depth + 1, scanned);
                } else {
                    scanned[0]++;
                    if (Util.isArchiveEntryName(name) || Util.parseAnyVolume(name) != null) {
                        out.put(arc, DocumentsContract.buildDocumentUriUsingTree(treeUri, id));
                    }
                }
            }
        } catch (Throwable ignored) { }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) {
            if (requestCode == REQ_IMPORT_PWD) reopenPwdAfterImport = false;
            return;
        }

        if (requestCode == REQ_IMPORT_PWD) {
            importPasswordTxt(data.getData());
            return;
        }
        if (requestCode == REQ_COMP_FILES) {
            List<Uri> uris = new ArrayList<>();
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++)
                    uris.add(data.getClipData().getItemAt(i).getUri());
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            for (Uri u : uris) {
                takeReadWrite(u, false);
                compSourceUris.add(u);
            }
            compItems.addAll(CompressEngine.fromUris(this, uris));
            refreshCompSrc();
            return;
        }
        if (requestCode == REQ_COMP_TREE) {
            final Uri tree = data.getData();
            takeReadWrite(tree, true);
            compTreeUris.add(tree);
            toast("正在读取文件夹…");
            new Thread(() -> {
                try {
                    List<CompressEngine.Item> items = CompressEngine.fromTree(this, tree);
                    post(() -> {
                        compItems.addAll(items);
                        refreshCompSrc();
                        toast("已加入 " + items.size() + " 个文件");
                    });
                } catch (Exception e) {
                    post(() -> toast("读文件夹失败：" + e.getMessage()));
                }
            }, "lvxia-tree").start();
            return;
        }
        if (requestCode == REQ_PICK_TREE) {
            final Uri tree = data.getData();
            if (tree == null) return;
            takeReadWrite(tree, true);
            toast("正在扫描文件夹里的压缩包…");
            new Thread(() -> {
                List<Uri> found = new ArrayList<>();
                try {
                    java.util.TreeMap<String, Uri> acc = new java.util.TreeMap<>();
                    walkTreeForArchives(tree, DocumentsContract.getTreeDocumentId(tree), "",
                            acc, 0, new int[]{0});
                    found.addAll(acc.values());
                } catch (Throwable ignored) { }
                post(() -> {
                    if (found.isEmpty()) {
                        toast("这个文件夹（含子文件夹）里没有找到压缩包");
                    } else {
                        toast("找到 " + found.size() + " 个压缩包，开始批量解压");
                        startQueue(found);
                    }
                });
            }, "lvxia-unzip-tree").start();
            return;
        }

        if (requestCode != REQ_PICK) return;

        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            int n = data.getClipData().getItemCount();
            for (int i = 0; i < n; i++) uris.add(data.getClipData().getItemAt(i).getUri());
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) return;

        for (Uri u : uris) {
            takeReadWrite(u, false);
        }
        startQueue(uris);
    }

    private void takeReadWrite(Uri uri, boolean tree) {
        if (uri == null) return;
        try {
            getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Throwable ignored) {
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Throwable ignored2) { }
        }
    }

    // ============================================================ 主流程

    private void startQueue(List<Uri> uris) {
        saveUnzipDefaultField();
        if (chkDelUnzip != null && chkDelUnzip.isChecked()) {
            new AlertDialog.Builder(this)
                    .setTitle("确认删除")
                    .setMessage("只有校验通过才会删除原压缩包，未通过会保留。\n\n继续吗？")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("继续", (d, w) -> startQueueInternal(uris))
                    .show();
            return;
        }
        startQueueInternal(uris);
    }

    private void startQueueInternal(List<Uri> uris) {
        if (worker != null && worker.isAlive()) {
            forceStopCurrent();
            try { worker.join(1200); } catch (InterruptedException ignored) { }
            if (worker.isAlive()) { toast("还在解压，先等一下"); return; }
        }
        cancelled = false;
        queueFailures.clear();
        cleanupQueueTemps();
        queueTotal = uris.size();
        resultCard.setVisibility(View.GONE);
        taskCard.setVisibility(View.VISIBLE);
        barTotal.setProgress(0);
        barFile.setProgress(0);
        tvLog.setText("");
        showTaskButtons();

        final String dirSnap = thisUnzipDir();
        thisUnzipDirText = dirSnap;
        final boolean bruteSimpleSnap = chkBruteSimple != null && chkBruteSimple.isChecked();
        worker = new Thread(() -> {
            List<Uri> prepared = prepareQueueUris(uris);
            post(() -> { queueTotal = prepared.size(); });
            for (int idx = 0; idx < prepared.size(); idx++) {
                if (cancelled) break;
                Uri u = prepared.get(idx);
                String name = displayName(u);
                postTaskName(name, (idx + 1) + "/" + prepared.size());
                runOne(u, name, dirSnap, bruteSimpleSnap);
            }
            post(() -> {
                hideTaskButtons();
                cleanupQueueTemps();
                if (!cancelled) {
                    appendLog("全部完成。");
                    showQueueSummary();
                }
            });
        }, "lvxia-worker");
        worker.start();
    }

    private static class QueueVol {
        int num;
        Uri uri;
        QueueVol(int num, Uri uri) { this.num = num; this.uri = uri; }
    }

    private void cleanupQueueTemps() {
        for (File d : queueTempDirs) Util.deleteQuiet(d);
        queueTempDirs.clear();
    }

    /** 同一目录的 SAF/文件路径分组键，用于把同组分卷归到一起。 */
    private String uriDirKey(Uri u) {
        try {
            if (!"file".equals(u.getScheme())) {
                String docId = DocumentsContract.getDocumentId(u);
                int slash = docId.lastIndexOf('/');
                if (slash >= 0) return docId.substring(0, slash);
            } else {
                File f = new File(u.getPath());
                return f.getParent() == null ? "" : f.getParent();
            }
        } catch (Throwable ignored) { }
        return "";
    }

    /**
     * 从 SAF 多选/文件夹导入进来的分卷（content:// 路径拿不到同目录兄弟卷）：
     * 不管标准 .001/.002 还是两种插字命名，都按同一组卷号排序拼到 cache 里，
     * 再作为一个完整压缩包入队。
     */
    private List<Uri> prepareQueueUris(List<Uri> uris) {
        Map<String, List<QueueVol>> groups = new LinkedHashMap<>();
        Map<String, String> stems = new LinkedHashMap<>();
        java.util.Set<String> pollutedKeys = new java.util.HashSet<>();
        for (Uri u : uris) {
            String name = displayName(u);
            Util.PollutedVolume pv = Util.parseAnyVolume(name);
            if (pv == null) continue;
            String key = uriDirKey(u) + "\u0000" + pv.stem;
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(new QueueVol(pv.num, u));
            stems.putIfAbsent(key, pv.stem);
            if (Util.parsePollutedVolume(name) != null) pollutedKeys.add(key);
        }
        if (groups.isEmpty()) return new ArrayList<>(uris);

        Map<String, Uri> merged = new LinkedHashMap<>();
        for (Map.Entry<String, List<QueueVol>> e : groups.entrySet()) {
            String key = e.getKey();
            List<QueueVol> parts = e.getValue();
            Collections.sort(parts, (a, b) -> Integer.compare(a.num, b.num));
            boolean needMerge = parts.size() > 1 || pollutedKeys.contains(key);
            if (!needMerge) continue;
            boolean hasFirst = false;
            for (QueueVol v : parts) if (v.num == 1) { hasFirst = true; break; }
            if (!hasFirst) continue;
            try {
                File dir = new File(getCacheDir(), "qmerge_" + System.currentTimeMillis()
                        + "_" + Math.abs(e.getKey().hashCode()));
                if (!dir.mkdirs() && !dir.isDirectory()) continue;
                String stem = stems.get(key);
                File dst = new File(dir, stem == null ? "merged.7z" : stem);
                try (OutputStream out = new FileOutputStream(dst)) {
                    byte[] buf = new byte[1 << 16];
                    for (QueueVol v : parts) {
                        InputStream in;
                        if ("file".equals(v.uri.getScheme())) {
                            in = new FileInputStream(new File(v.uri.getPath()));
                        } else {
                            in = getContentResolver().openInputStream(v.uri);
                        }
                        if (in == null) continue;
                        try {
                            int n;
                            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                        } finally {
                            in.close();
                        }
                    }
                }
                if (dst.length() > 0) {
                    queueTempDirs.add(dir);
                    merged.put(key, Uri.fromFile(dst));
                } else {
                    Util.deleteQuiet(dir);
                }
            } catch (Throwable ignored) { }
        }

        List<Uri> out = new ArrayList<>();
        java.util.Set<String> added = new java.util.HashSet<>();
        for (Uri u : uris) {
            String name = displayName(u);
            Util.PollutedVolume pv = Util.parseAnyVolume(name);
            if (pv == null) {
                out.add(u);
                continue;
            }
            String key = uriDirKey(u) + "\u0000" + pv.stem;
            List<QueueVol> g = groups.get(key);
            boolean needMerge = g != null && (g.size() > 1 || pollutedKeys.contains(key));
            if (!needMerge) {
                out.add(u);
                continue;
            }
            if (!added.add(key)) continue;
            Uri m = merged.get(key);
            if (m == null && g != null) {
                for (QueueVol v : g) if (v.num == 1) { m = v.uri; break; }
            }
            out.add(m != null ? m : u);
        }
        return out;
    }

    /** 探测失败不等于包坏了：.7z 由纯 Java 引擎照样能解，别在这里把包判死 */
    /** 把刚输入的密码放到最前面；密码本里的旧密码继续保留。 */
    private List<String> withEnteredPassword(List<String> base, String entered) {
        List<String> out = new ArrayList<>(base);
        if (entered != null && !entered.isEmpty()) {
            out.remove(entered);
            out.add(0, entered);
        }
        return out;
    }

    private ArchiveEngine.Info probeRobust(ArchiveEngine.Source src, List<String> pwds, String name)
            throws Exception {
        String lower = name == null ? "" : name.toLowerCase(Locale.US);
        Util.PollutedVolume pvName = Util.parsePollutedVolume(name);
        String pvStem = pvName == null ? "" : pvName.stem.toLowerCase(Locale.US);
        boolean is7z = lower.endsWith(".7z") || Util.isSplitFirst(name)
                || pvStem.endsWith(".7z");
        boolean isRar = lower.endsWith(".rar") || Util.isSplitFirst(name)
                || pvStem.endsWith(".rar");
        boolean isTarGz = lower.endsWith(".tar.gz") || lower.endsWith(".tgz");
        boolean maybeEmbedded = Util.isVideoName(name);
        ArchiveEngine.Info info;
        try {
            info = ArchiveEngine.probe(src, pwds);
        } catch (Throwable t) {
            if (!is7z && !isRar && !isTarGz && !maybeEmbedded) throw t;
            info = null;
            post(() -> appendLog("没读到包头（" + t.getMessage() + "），交给 Java / 7-Zip 引擎自己判断"));
        }
        if (info != null && info.code == ArchiveEngine.OK) return info;
        if (maybeEmbedded) {
            // 视频后面可能藏着 ZIP；探测只看文件头会失败，先交给解压引擎切前缀试一次
            ArchiveEngine.Info fresh = new ArchiveEngine.Info();
            fresh.code = ArchiveEngine.OK;
            fresh.entries = 0;
            fresh.bytes = 0;
            fresh.encrypted = false;
            post(() -> appendLog("文件头不像压缩包，尝试按内嵌压缩包继续识别…"));
            return fresh;
        }
        if (isTarGz && (info == null || info.code != ArchiveEngine.ERR_PASSWORD)) {
            // libarchive 探测中文 tar.gz 时会在 pathname 转 locale 这一步就报错，
            // 但解压引擎本身能按 UTF-8 读，所以这里放行，让 TarGzEngine 去解。
            post(() -> appendLog("tar.gz 探测被中文路径挡住，交给 Java tar.gz 引擎"));
            ArchiveEngine.Info fresh = new ArchiveEngine.Info();
            fresh.code = ArchiveEngine.OK;
            fresh.entries = 0;
            fresh.bytes = 0;
            fresh.encrypted = false;
            return fresh;
        }
        if (!is7z && !isRar) return info;
        post(() -> appendLog("探测结果不确定，"
                + (isRar ? "RAR" : ".7z") + " 交给对应引擎自己判断"));
        ArchiveEngine.Info fresh = new ArchiveEngine.Info();
        fresh.code = ArchiveEngine.OK;
        fresh.entries = 0;
        fresh.bytes = 0;
        fresh.encrypted = true;
        return fresh;
    }

    private void runOne(Uri uri, String name, String thisTimeDir, boolean includeSimple) {
        if (!hasStorageAccess() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // 「用小白打开」的路径不能因为没授权就摆烂：先解到应用自己的目录，之后授权了再解一次即可
            post(() -> appendLog("没开「所有文件访问」，这次先解到应用自己的目录（结果卡里能打开）"));
        }

        final Uri srcUri = uri;
        ArchiveEngine.Source src = () -> {
            if ("file".equals(srcUri.getScheme())) {
                return ParcelFileDescriptor.open(new File(srcUri.getPath()),
                        ParcelFileDescriptor.MODE_READ_ONLY);
            }
            ParcelFileDescriptor p = getContentResolver().openFileDescriptor(srcUri, "r");
            if (p == null) throw new java.io.IOException("打不开这个文件");
            return p;
        };

        try {
            lastVerifyNote = "";
            List<String> probePwds = pwdBook.ordered();
            List<String> pwds = pwdBook.candidates(includeSimple);
            // 同目录说明文件里的「密码：xxx」也当候选（仅真实文件路径可读）
            File realSrc = realFileOf(uri);
            if (realSrc != null && realSrc.getParentFile() != null) {
                List<String> hints = Util.scanPasswordHints(realSrc.getParentFile());
                if (!hints.isEmpty()) {
                    post(() -> appendLog("从同目录说明文件里读到候选密码：" + TextUtils.join("、", hints)));
                    for (String h : hints) if (!pwds.contains(h)) pwds.add(h);
                }
            }
            boolean asked = false;
            String usedPassword = "";

            // 1. 探测（读文件头，认格式、数条目）；探测只带常规密码本，避免探测阶段反复算 KDF
            post(() -> { tvTaskMeta.setText("正在识别格式…"); barTotal.setProgress(0); });
            ArchiveEngine.Info info = probeRobust(src, probePwds, name);
            if (info != null && info.code == ArchiveEngine.ERR_PASSWORD) {
                // 包头也加密的包，探测阶段列不出目录；不要直接弹密码框，
                // 先交给解压引擎用密码本（或勾选后的简单密码池）自动尝试，省得明明有密码还来问用户。
                post(() -> appendLog(includeSimple
                        ? "包头被加密，先用密码本和简单密码池自动尝试…"
                        : "包头被加密，先用密码本自动尝试…"));
                ArchiveEngine.Info ph = new ArchiveEngine.Info();
                ph.code = ArchiveEngine.OK;
                ph.entries = 0;
                ph.bytes = 0;
                ph.encrypted = true;
                info = ph;
            }
            if (info == null || info.code != ArchiveEngine.OK) {
                queueFail(name, (info == null ? "格式探测失败" : ArchiveEngine.friendly(info.code))
                        + (info == null || info.message == null ? "" : "（" + info.message + "）"));
                return;
            }

            final long total = info.bytes;
            final int entries = info.entries;
            final boolean encrypted = info.encrypted;
            grandTotal = total > 0 ? total : 1;
            final int candCount = pwds.size();
            final int regularCount = probePwds.size();
            post(() -> {
                if (entries > 0) {
                    tvTaskMeta.setText(String.format(Locale.US, "%d 个条目 · %s%s",
                            entries, Util.size(total), encrypted ? " · 加密" : ""));
                } else {
                    tvTaskMeta.setText(includeSimple ? "正在用密码本和简单密码池自动尝试…" : "正在用密码本自动尝试…");
                }
                barTotal.setProgress(0);
                barFile.setProgress(1f);
                appendLog(entries > 0 ? "识别到 " + entries + " 个条目，解压中…"
                        : (includeSimple ? "包头已加密，用密码本和简单密码池自动尝试中…"
                                         : "包头已加密，用密码本自动尝试中…"));
                if (encrypted && includeSimple && candCount > regularCount) {
                    appendLog("已勾选穷举简单密码：常规密码本没命中时会继续试常见简单密码（共 "
                            + candCount + " 条候选）…");
                }
            });

            // 2. 解到底：按真实文件头分派引擎（RAR → 内置 7-Zip，7z → Java，ZIP → zip4j，其余 libarchive）
            File baseDir = resolveUnzipOutDir(uri, thisTimeDir);
            ArchiveEngine.DeepResult dr = extractOnce(src, uri, name, pwds, info.entries, baseDir, includeSimple);
            if (dr.code == ArchiveEngine.ERR_PASSWORD) {
                if (asked) {
                    queueFail(name, "密码不正确，已跳过");
                    return;
                }
                String entered = askPassword(name, includeSimple);
                if (entered == null) {
                    queueFail(name, "需要密码，已跳过");
                    return;
                }
                usedPassword = entered;
                asked = true;
                pwds = withEnteredPassword(pwds, entered);
                dr = extractOnce(src, uri, name, pwds, info.entries, baseDir, includeSimple);
                if (dr.code == ArchiveEngine.ERR_PASSWORD) {
                    queueFail(name, "密码不正确，已跳过");
                    return;
                }
            }

            if (dr.code == ArchiveEngine.OK) {
                final String matched = dr.matchedPassword == null ? "" : dr.matchedPassword;
                final String successPwd = !matched.isEmpty() ? matched : usedPassword;
                if (!successPwd.isEmpty()) {
                    boolean existed = pwdBook.rememberMatched(successPwd);
                    if (!existed) post(() -> appendLog("密码命中，已记进密码本：" + successPwd));
                    else post(() -> appendLog("密码命中，已更新密码本记录"));
                }

                // 解压后校验（可选）+ 校验通过后删除原压缩包（可选）
                if (chkVerifyUnzip != null && chkVerifyUnzip.isChecked()) {
                    post(() -> appendLog("开始解压后校验：用 7-Zip 逐条 CRC 自检…"));
                    VerifyEngine.Result vr = verifyExtractedSource(uri, successPwd,
                            dr.rootDir, dr.layers);
                    lastVerifyNote = (vr.ok ? "\n【校验通过】" : "\n【校验失败】") + vr.message;
                    post(() -> appendLog((vr.ok ? "校验通过：" : "校验失败：") + vr.message));
                    if (chkDelUnzip != null && chkDelUnzip.isChecked()) {
                        if (vr.ok) {
                            boolean del = deleteSourceUri(uri);
                            if (del) {
                                lastVerifyNote += "\n已删除原压缩包";
                                post(() -> appendLog("校验通过，已删除原压缩包"));
                            } else {
                                lastVerifyNote += "\n删除原压缩包失败（可能没有写权限）";
                                post(() -> appendLog("删除原压缩包失败（可能没有写权限）"));
                            }
                        } else {
                            lastVerifyNote += "\n校验未通过，原压缩包已保留";
                            post(() -> appendLog("校验未通过，原压缩包已保留"));
                        }
                    }
                }
                finishOk(name, dr);
            } else if (dr.code == ArchiveEngine.ERR_CANCELLED) {
                post(() -> {
                    tvResultTitle.setText("已取消");
                    tvResultTitle.setTextColor(UiKit.TEXT_SUB);
                    tvResultPath.setText(name + " 的解压已取消。");
                    tvTaskMeta.setText("已取消");
                    resultCard.setVisibility(View.VISIBLE);
                });
            } else {
                queueFail(name, ArchiveEngine.friendly(dr.code) + "：" + dr.message);
            }
        } catch (Throwable t) {
            String msg = t.getMessage() == null ? t.toString() : t.getMessage();
            queueFail(name, msg);
        }
    }

    private ArchiveEngine.DeepResult extractOnce(ArchiveEngine.Source src, Uri uri, String name,
                                                 List<String> pwds, int entries, File base,
                                                 boolean includeSimple) throws Exception {
        ParcelFileDescriptor hold = null;
        try {
            String path;
            if ("file".equals(uri.getScheme())) {
                path = uri.getPath();
            } else {
                hold = src.open();
                path = "/proc/" + android.os.Process.myPid() + "/fd/" + hold.getFd();
            }
            return ArchiveEngine.extractDeepAuto(this, path, name, base, pwds,
                    MAX_DEPTH, new CbImpl(), entries, includeSimple);
        } finally {
            if (hold != null) try { hold.close(); } catch (Exception ignored) { }
        }
    }

    private void queueFail(String name, String reason) {
        queueFailures.add(name + "：" + reason);
        post(() -> {
            appendLog("✗ " + name + "：" + reason + "（先跳过，继续后面的包）");
            tvTaskMeta.setText("已跳过，继续下一个");
        });
    }

    private void showQueueSummary() {
        if (queueFailures.isEmpty()) {
            toast("全部解压完成");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < queueFailures.size(); i++) {
            if (i > 0) sb.append("\n");
            sb.append(i + 1).append(". ").append(queueFailures.get(i));
        }
        new AlertDialog.Builder(this)
                .setTitle("解压完成，失败 " + queueFailures.size() + " 个")
                .setMessage("以下压缩包已跳过，其他包已经解完：\n\n" + sb)
                .setPositiveButton("知道了", null)
                .show();
    }

    private void finishOk(String name, ArchiveEngine.DeepResult dr) {
        File root = dr.rootDir;
        if (dr.code == ArchiveEngine.OK && dr.outputs != null && !dr.outputs.isEmpty()) {
            OutputHistory.Record rec = OutputHistory.extract(name, dr.outputs, dr.bytes);
            if (rec != null) {
                outHistory.add(rec);
                refreshHistoryIfVisible();
            }
        }
        lastResultDir = root;
        lastSingleFile = null;

        List<File> tops = new ArrayList<>();
        File[] kids = root.listFiles();
        if (kids != null) Collections.addAll(tops, kids);
        if (tops.size() == 1 && tops.get(0).isFile()) lastSingleFile = tops.get(0);

        File parentForOpen = root;
        if (tops.size() == 1 && tops.get(0).isFile()) parentForOpen = root;

        final File openTarget = parentForOpen;
        final String vnote = lastVerifyNote == null ? "" : lastVerifyNote;
        post(() -> {
            barTotal.setProgress(1f);
            barFile.setProgress(1f);
            resultCard.setVisibility(View.VISIBLE);
            btnAgain.setText("再解一个");
            btnAgain.setOnClickListener(v -> pickArchive());
            btnOpenFile.setVisibility(View.VISIBLE);
            tvResultTitle.setText("解压完成");
            tvResultTitle.setTextColor(UiKit.GREEN);
            tvResultPath.setText(String.format(Locale.US, "%s · %d 个文件 · %s · %d 层\n%s%s",
                    name, dr.files, Util.size(dr.bytes), Math.max(dr.layers, 1),
                    openTarget.getAbsolutePath(), vnote));
            appendLog("✓ 完成：" + dr.files + " 个文件，共 " + Util.size(dr.bytes));
            if (!vnote.isEmpty()) appendLog(vnote.trim());
            tvTaskMeta.setText("完成");
            lastResultDir = openTarget;
        });
    }

    /**
     * 后台线程里等用户输密码：弹窗不重启队列，只让当前这个包暂停。
     * 返回 null 表示用户点了“跳过”。
     */
    private String askPassword(String name, boolean includeSimple) {
        final CountDownLatch latch = new CountDownLatch(1);
        passwordLatch = latch;
        passwordAnswer = null;
        post(() -> {
            if (cancelled) {
                latch.countDown();
                return;
            }
            EditText input = new EditText(this);
            input.setHint("压缩包密码");
            input.setSingleLine(true);
            int p = UiKit.dp(this, 16);
            input.setPadding(p, p, p, p);
            String tried = includeSimple ? "密码本和简单密码池都没能解开这个包。"
                    : "密码本里没有能解开这个包的密码（也可以在解压页勾选「穷举简单密码」再试）。";
            AlertDialog dlg = new AlertDialog.Builder(this)
                    .setTitle("「" + name + "」需要密码")
                    .setMessage(tried + "\n"
                            + "输入后会记进密码本，后面的包遇到同一个密码会自动用。\n"
                            + "不确定就点“跳过”，这个包先挂起，其他包继续解，最后统一报告失败。")
                    .setView(input)
                    .setPositiveButton("解压", null)
                    .setNegativeButton("跳过", (d, w) -> {
                        passwordAnswer = null;
                        latch.countDown();
                    })
                    .create();
            dlg.setOnShowListener(d -> dlg.getButton(AlertDialog.BUTTON_POSITIVE)
                    .setOnClickListener(v -> {
                        String pwd = input.getText().toString().trim();
                        if (pwd.isEmpty()) { toast("密码不能为空"); return; }
                        passwordAnswer = pwd;
                        latch.countDown();
                        dlg.dismiss();
                    }));
            dlg.setOnDismissListener(d -> {
                if (passwordLatch == latch) passwordLatch = null;
                passwordDialog = null;
                // 点「解压」时先把密码写进 passwordAnswer 再 dismiss；dismiss 回调
                // 不能再把它清成 null，否则后台线程醒来只拿到 null，正确密码也被当成跳过。
                if (passwordAnswer == null) latch.countDown();
            });
            passwordDialog = dlg;
            dlg.show();
        });
        boolean answered = false;
        try {
            // 兜底：Activity 被系统回收、弹窗没机会显示时，后台线程不能永远卡住
            answered = latch.await(5, TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!answered) {
            if (passwordLatch == latch) releasePasswordWait();
            return null;
        }
        if (passwordLatch == latch) passwordLatch = null;
        return passwordAnswer;
    }

    private void releasePasswordWait() {
        CountDownLatch latch = passwordLatch;
        if (latch != null) {
            passwordAnswer = null;
            latch.countDown();
        }
        AlertDialog dlg = passwordDialog;
        passwordDialog = null;
        if (dlg != null && dlg.isShowing()) dlg.dismiss();
    }

    // ============================================================ 进度回调

    private class CbImpl implements ArchiveEngine.Cb {
        @Override public void onLog(String line) {
            post(() -> appendLog(line));
        }

        @Override public void onLayer(int depth, String archiveName) {
            post(() -> appendLog("第 " + depth + " 层：" + archiveName));
        }

        @Override public void onEntry(String name, long size) {
            long now = System.currentTimeMillis();
            if (now - lastUiPost < 60) return;
            lastUiPost = now;
            post(() -> tvEntryLabel.setText(name + (size > 0 ? "  ·  " + Util.size(size) : "")));
        }

        @Override public void onFileProgress(long done, long size) {
            long now = System.currentTimeMillis();
            if (now - lastUiPost < 80) return;
            lastUiPost = now;
            final float p = size > 0 ? (float) done / (float) size : 1f;
            post(() -> barFile.setProgress(p));
        }

        @Override public void onTotalProgress(long done, long total) {
            final float p = grandTotal > 0 ? (float) done / (float) grandTotal : 0f;
            post(() -> barTotal.setProgress(p));
        }

        @Override public void onPercent(int percent) {
            post(() -> {
                barTotal.setProgress(percent / 100f);
                barFile.setProgress(1f);
            });
        }

        @Override public void onMatchedPassword(String pwd) {
            post(() -> appendLog("自动匹配到密码：" + pwd));
        }

        @Override public boolean isCancelled() {
            waitIfPaused();
            return cancelled;
        }

        @Override public void onProcessStart(Process p) {
            onWorkerProcess(p, true);
        }

        @Override public void onProcessEnd(Process p) {
            onWorkerProcess(p, false);
        }
    }

    private void postTaskName(String name, String idx) {
        post(() -> {
            tvTaskName.setText(name);
            tvTaskMeta.setText(idx);
            barTotal.setProgress(0);
            barFile.setProgress(0);
            tvEntryLabel.setText("准备中…");
            taskCard.setVisibility(View.VISIBLE);
            resultCard.setVisibility(View.GONE);
        });
    }

    private void appendLog(String s) {
        String cur = tvLog.getText() == null ? "" : tvLog.getText().toString();
        String line = "› " + s;
        if (cur.length() > 4000) cur = cur.substring(cur.length() - 2000);
        tvLog.setText(cur + (cur.isEmpty() ? "" : "\n") + line);
    }

    private void post(Runnable r) {
        ui.post(r);
    }

    // ============================================================ 打开

    private void pickAndOpen() {
        File f = lastSingleFile;
        if (f == null) {
            File dir = lastResultDir;
            List<File> files = new ArrayList<>();
            collectFiles(dir, files, 0);
            if (files.isEmpty()) {
                toast("没有可打开的文件");
                return;
            }
            String[] names = new String[files.size()];
            for (int i = 0; i < files.size(); i++) names[i] = files.get(i).getName();
            new AlertDialog.Builder(this)
                    .setTitle("打开哪个")
                    .setItems(names, (d, which) -> openFile(files.get(which)))
                    .show();
            return;
        }
        openFile(f);
    }

    private void collectFiles(File dir, List<File> out, int depth) {
        if (dir == null || depth > 4) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (f.isDirectory()) collectFiles(f, out, depth + 1);
            else if (f.length() > 0) out.add(f);
            if (out.size() > 200) return;
        }
    }

    private void openFile(File f) {
        if (f == null || !f.exists()) { toast("文件不在了"); return; }
        Uri uri = ExportProvider.uriFor(f);
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(uri, Util.mimeOf(f.getName()));
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(i, "用哪个应用打开"));
        } catch (Exception e) {
            toast("这个文件类型没有能打开的应用");
        }
    }

    /** 点一下直接跳到解出来的文件所在目录 */
    /**
     * 「打开输出目录」。
     * Android 根本没有「打开一个文件夹」的标准接口：谁愿意接这个 intent 谁就进列表，
     * 网盘类应用（夸克/百度网盘/迅雷…）为了抢入口普遍注册了 *\/* ，真文件管理器反而
     * 多半不接 —— 这就是为什么之前一按就只弹出一堆网盘。
     * 所以这里反过来：先只认文件管理器，认不出来就自己列目录，绝不把用户丢给网盘。
     */
    private void openDir(File dir) {
        if (dir == null) dir = currentOutDir();
        if (!dir.exists()) {
            dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        }
        if (tryOpenWithFileManager(dir)) return;
        showDirBrowser(dir);
    }

    /** 认识的文件管理器：MT、系统文档、ES、RE、TotalCommander、Files 等 */
    private static final String[] FILE_MANAGERS = {
            "bin.mt.plus",
            "com.android.documentsui",
            "com.google.android.documentsui",
            "com.android.fileexplorer",
            "com.miui.fileexplorer",
            "com.estrongs.android.pop",
            "com.speedsoftware.rootexplorer",
            "com.ghisler.android.TotalCommander",
            "me.zhanghai.android.files",
            "com.lonelycatgames.Xplore"
    };

    /** 一看就是网盘/同步盘的包名片段，这些不配当「打开目录」的默认选手 */
    private static boolean isCloudApp(String pkg) {
        if (pkg == null) return false;
        String p = pkg.toLowerCase(Locale.US);
        String[] hints = {"netdisk", "baidu", "quark", "aliyun", "alicloud", "weiyun",
                "xunlei", "cloud", "drive", "dropbox", "onedrive", "megasync", "115",
                "pan.", ".pan", "docs"};
        for (String h : hints) if (p.contains(h)) return true;
        return false;
    }

    private static boolean isFileManager(String pkg) {
        for (String k : FILE_MANAGERS) if (k.equals(pkg)) return true;
        return false;
    }

    /** 只把目录交给真正的文件管理器；找不到就返回 false，由我们自己列 */
    /** 按目标路径能试着交给文件管理器的几种 intent，一路试到有一个真的被接住 */
    private List<Intent> dirIntents(File dir) {
        List<Intent> out = new ArrayList<>();
        try {
            File root = Environment.getExternalStorageDirectory();
            String abs = dir.getCanonicalPath();
            String rootAbs = root.getCanonicalPath();
            if (abs.startsWith(rootAbs)) {
                String rel = abs.substring(rootAbs.length());
                if (rel.startsWith("/")) rel = rel.substring(1);
                Uri doc = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",
                        "primary:" + rel);
                out.add(dirIntent(doc, DocumentsContract.Document.MIME_TYPE_DIR));
                out.add(dirIntent(doc, "resource/folder"));
                out.add(dirIntent(doc, "inode/directory"));
            }
            // 退一步：整个内部存储的根，至少能进到能看见 小白解压 的地方
            out.add(dirIntent(Uri.parse("content://com.android.externalstorage.documents/root/primary"),
                    "vnd.android.document/root"));
            // 老式 file://：MT 管理器、ES、RE、TotalCommander 这一挂全靠它，DocumentsUI 不吃
            Intent f = new Intent(Intent.ACTION_VIEW);
            f.setDataAndType(Uri.fromFile(dir), "resource/folder");
            out.add(f);
            Intent f2 = new Intent(Intent.ACTION_VIEW);
            f2.setDataAndType(Uri.fromFile(dir), "inode/directory");
            out.add(f2);
        } catch (Throwable ignored) { }
        return out;
    }

    private Intent dirIntent(Uri uri, String type) {
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(uri, type);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        return i;
    }

    private boolean tryOpenWithFileManager(File dir) {
        for (Intent i : dirIntents(dir)) {
            android.content.ComponentName target = pickFileManager(i);
            if (target == null) continue;
            try {
                relaxFileUriCheck();
                i.setComponent(target);
                startActivity(i);
                return true;
            } catch (Throwable ignored) { }
        }
        return false;
    }

    /** 目标是别的应用、又得传 file://，这里临时关掉 StrictMode 的就地检查（只影响本次发 intent） */
    private void relaxFileUriCheck() {
        try {
            android.os.StrictMode.setVmPolicy(new android.os.StrictMode.VmPolicy.Builder().build());
        } catch (Throwable ignored) { }
    }

    private android.content.ComponentName pickFileManager(Intent intent) {
        try {
            List<android.content.pm.ResolveInfo> list =
                    getPackageManager().queryIntentActivities(intent, 0);
            android.content.ComponentName fallback = null;
            for (android.content.pm.ResolveInfo ri : list) {
                String pkg = ri.activityInfo.packageName;
                if (pkg == null || pkg.equals(getPackageName())) continue;
                if (isFileManager(pkg)) {
                    return new android.content.ComponentName(pkg, ri.activityInfo.name);
                }
                if (fallback == null && !isCloudApp(pkg)) {
                    fallback = new android.content.ComponentName(pkg, ri.activityInfo.name);
                }
            }
            return fallback;   // 没有明确认识的文件管理器时，随便挑一个「不是网盘」的
        } catch (Throwable t) {
            return null;
        }
    }

    /** 内置目录浏览：不依赖任何外部应用，点了就能看见解压出来的东西 */
    private void showDirBrowser(final File dir) {
        final List<String> labels = new ArrayList<>();
        final List<Runnable> actions = new ArrayList<>();
        File[] kids = dir == null ? null : dir.listFiles();
        List<File> dirs = new ArrayList<>();
        List<File> files = new ArrayList<>();
        if (kids != null) {
            for (File f : kids) {
                if (f.getName().startsWith(".")) continue;
                if (f.isDirectory()) dirs.add(f); else files.add(f);
            }
        }
        java.util.Collections.sort(dirs, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        java.util.Collections.sort(files, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));

        File root = outRoot();
        final String path0 = dir == null ? "" : dir.getAbsolutePath();
        if (isInstalled("bin.mt.plus")) {
            labels.add("📂 在 MT 管理器里打开（先把路径复制好）");
            actions.add(() -> {
                copyText(path0);
                launchPackage("bin.mt.plus");
            });
        }
        if (dir != null && root != null && dir.getParentFile() != null && !dir.equals(root)) {
            final File up = dir.getParentFile();
            labels.add("⬆ 返回上一级");
            actions.add(() -> showDirBrowser(up));
        }
        for (File d : dirs) {
            labels.add("📁 " + d.getName());
            actions.add(() -> showDirBrowser(d));
        }
        for (File f : files) {
            labels.add("📄 " + f.getName() + "    " + Util.size(f.length()));
            actions.add(() -> openFile(f));
        }
        if (labels.isEmpty()) labels.add("（这个文件夹是空的）");

        final String path = dir == null ? "" : dir.getAbsolutePath();
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("输出目录 · " + (dir == null ? "" : dir.getName()))
                .setItems(labels.toArray(new String[0]), (d, which) -> actions.get(which).run())
                .setPositiveButton("关闭", null)
                .setNeutralButton("复制路径", (d, w) -> copyText(path))
                .setNegativeButton("交给文件管理器", (d, w) -> forceOpenExternally(dir));
        b.show();
    }

    /** 用户坚持要用外部应用打开时，仍然给一次机会（会弹系统选择框） */
    private void forceOpenExternally(File dir) {
        try {
            Uri doc = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",
                    "primary:" + dir.getAbsolutePath().substring(
                            Environment.getExternalStorageDirectory().getAbsolutePath().length() + 1));
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(doc, DocumentsContract.Document.MIME_TYPE_DIR);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "用哪个应用打开这个文件夹"));
        } catch (Throwable t) {
            toast("系统里没有能打开文件夹的应用，路径已经可以复制");
        }
    }

    private void copyText(String s) {
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("path", s));
            toast("路径已复制");
        } catch (Throwable t) {
            toast("复制失败，路径：" + s);
        }
    }

    private void showPathDialog(File dir) {
        final String path = dir == null ? "" : dir.getAbsolutePath();
        new AlertDialog.Builder(this)
                .setTitle("解压出来的文件在这里")
                .setMessage(path + "\n\n（系统里没有能直接打开文件夹的应用，可以复制路径，用文件管理器粘贴进去）")
                .setPositiveButton("复制路径", (d, w) -> {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("路径", path));
                    toast("已复制");
                })
                .setNegativeButton("知道了", null)
                .show();
    }

    // ============================================================ 分享 / 删除

    private void shareSelected() {
        List<OutputHistory.Record> records = selectedRecords();
        if (records.isEmpty()) { toast("先选要分享的内容"); return; }
        int mode = pwdBook.shareMode();
        if (mode == PasswordBook.SHARE_ENCRYPT && !pwdBook.sharePassword().isEmpty()) {
            doShare(records, true, pwdBook.sharePassword());
            return;
        }
        if (mode == PasswordBook.SHARE_PLAIN) {
            doShare(records, false, "");
            return;
        }
        showShareChoice(records);
    }

    private void showShareChoice(List<OutputHistory.Record> records) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = UiKit.dp(this, 18);
        box.setPadding(pad, UiKit.dp(this, 8), pad, 0);

        TextView hint = new TextView(this);
        hint.setText("分享前要不要加密？");
        hint.setTextSize(13);
        hint.setTextColor(UiKit.TEXT_SUB);
        hint.setPadding(0, 0, 0, UiKit.dp(this, 8));
        box.addView(hint);

        RadioGroup group = new RadioGroup(this);
        RadioButton enc = new RadioButton(this);
        enc.setText("加密分享（7z）");
        enc.setChecked(true);
        RadioButton plain = new RadioButton(this);
        plain.setText("直接分享原文件");
        group.addView(enc);
        group.addView(plain);
        box.addView(group);

        EditText pwd = new EditText(this);
        pwd.setHint("密码");
        pwd.setSingleLine(true);
        pwd.setText(pwdBook.sharePassword().isEmpty() ? "shenshangNB" : pwdBook.sharePassword());
        pwd.setTextSize(13);
        box.addView(pwd);

        CheckBox remember = new CheckBox(this);
        remember.setText("记住这个选择，以后不再问");
        remember.setTextSize(12);
        box.addView(remember);

        group.setOnCheckedChangeListener((g, checkedId) ->
                pwd.setVisibility(enc.isChecked() ? View.VISIBLE : View.GONE));
        plain.setOnCheckedChangeListener((b, checked) -> pwd.setVisibility(checked ? View.GONE : View.VISIBLE));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("分享")
                .setView(box)
                .setPositiveButton("分享", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            boolean encrypt = enc.isChecked();
            String pw = pwd.getText().toString().trim();
            if (encrypt && pw.isEmpty()) { toast("密码不能为空"); return; }
            if (remember.isChecked()) {
                pwdBook.setShareMode(encrypt ? PasswordBook.SHARE_ENCRYPT : PasswordBook.SHARE_PLAIN, pw);
            }
            dialog.dismiss();
            doShare(records, encrypt, pw);
        }));
        dialog.show();
    }

    private void doShare(List<OutputHistory.Record> records, boolean encrypt, String pwd) {
        List<File> roots = new ArrayList<>();
        boolean hasDir = false;
        for (OutputHistory.Record r : records) {
            for (String p : r.paths) {
                File f = new File(p);
                if (!f.exists()) continue;
                roots.add(f);
                if (f.isDirectory()) hasDir = true;
            }
        }
        if (roots.isEmpty()) { toast("文件不在了，没法分享"); return; }
        final boolean pack = encrypt || hasDir;
        final List<File> files = roots;
        ProgressDialog pd = new ProgressDialog(this);
        pd.setMessage(encrypt ? "正在加密打包…" : "正在准备分享…");
        pd.setCancelable(false);
        pd.show();
        new Thread(() -> {
            try {
                List<File> shareList = new ArrayList<>();
                if (pack) {
                    CompressEngine.Options o = new CompressEngine.Options();
                    o.format = encrypt ? "7z" : "zip";
                    o.level = 3;
                    o.password = encrypt ? pwd : "";
                    o.outDir = shareDir();
                    o.baseName = bundleName(records, encrypt);
                    CompressEngine.Result r = CompressEngine.compress(MainActivity.this, o,
                            CompressEngine.fromFiles(files), null);
                    if (r.code != CompressEngine.OK || r.outFiles.isEmpty()) {
                        post(() -> toast("打包失败：" + r.message));
                        return;
                    }
                    shareList.addAll(r.outFiles);
                } else {
                    shareList.addAll(files);
                }
                post(() -> {
                    if (!isFinishing()) shareFiles(shareList);
                });
            } catch (Throwable t) {
                post(() -> toast("分享失败：" + (t.getMessage() == null ? t.toString() : t.getMessage())));
            } finally {
                post(pd::dismiss);
            }
        }, "lvxia-share").start();
    }

    private String bundleName(List<OutputHistory.Record> records, boolean encrypt) {
        String base;
        if (records.size() == 1) {
            OutputHistory.Record r = records.get(0);
            String name = r.displayTitle();
            base = r.dir || new File(r.path).isDirectory() ? name : Util.stripArchiveExt(name);
            if (base == null || base.isEmpty()) base = name;
        } else {
            OutputHistory.Record firstRec = records.get(0);
            String first = firstRec.displayTitle();
            if (!firstRec.dir) first = Util.stripArchiveExt(first);
            base = first + "等" + records.size() + "项";
        }
        String date = new java.text.SimpleDateFormat("yyyyMMdd", Locale.US)
                .format(new java.util.Date());
        return OutputHistory.shareName(base, encrypt, date);
    }

    private File shareDir() {
        File d = new File(getExternalFilesDir(null), "share");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        File[] kids = d.listFiles();
        long now = System.currentTimeMillis();
        if (kids != null) for (File f : kids) {
            if (now - f.lastModified() > 24L * 60 * 60 * 1000) Util.deleteQuiet(f);
        }
        return d;
    }

    private void shareFiles(List<File> files) {
        if (files == null || files.isEmpty()) { toast("没有可分享的文件"); return; }
        List<Uri> uris = new ArrayList<>();
        for (File f : files) if (f.exists() && !f.isDirectory()) uris.add(ExportProvider.uriFor(f));
        if (uris.isEmpty()) { toast("没有可分享的文件"); return; }
        if (uris.size() == 1) {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType(Util.mimeOf(files.get(0).getName()));
            i.putExtra(Intent.EXTRA_STREAM, uris.get(0));
            i.setClipData(android.content.ClipData.newRawUri("file", uris.get(0)));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "分享到"));
        } else {
            Intent i = new Intent(Intent.ACTION_SEND_MULTIPLE);
            i.setType("*/*");
            i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, new ArrayList<>(uris));
            android.content.ClipData clip = android.content.ClipData.newRawUri("files", uris.get(0));
            for (int k = 1; k < uris.size(); k++) clip.addItem(new android.content.ClipData.Item(uris.get(k)));
            i.setClipData(clip);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "分享到"));
        }
    }

    private void deleteSelected() {
        final List<OutputHistory.Record> records = selectedRecords();
        if (records.isEmpty()) return;
        String[] options = {"仅删除记录", "删除记录并删除本地文件"};
        new AlertDialog.Builder(this)
                .setTitle("删除选中项")
                .setItems(options, (d, which) -> {
                    if (which == 0) deleteRecordsOnly(records);
                    else confirmDeleteFiles(records);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void deleteRecordsOnly(List<OutputHistory.Record> records) {
        for (OutputHistory.Record r : records) outHistory.remove(r.id);
        selectedHistory.clear();
        refreshHistory();
        toast("已删除记录");
    }

    private void confirmDeleteFiles(final List<OutputHistory.Record> records) {
        long bytes = 0;
        boolean allImport = true;
        for (OutputHistory.Record r : records) {
            if (r.bytes > 0) bytes += r.bytes;
            if (!OutputHistory.KIND_IMPORT.equals(r.kind)) allImport = false;
        }
        String size = bytes > 0 ? Util.size(bytes) : "大小未知";
        String note = allImport ? "\n\n导入记录只会删除应用内副本，原文件不会被删。" : "";
        new AlertDialog.Builder(this)
                .setTitle("删除本地文件？")
                .setMessage("将删除 " + records.size() + " 条记录对应的文件/文件夹（" + size + "）。\n\n删除后无法恢复。" + note)
                .setPositiveButton("确认删除", (d, w) -> deleteFilesAndRecords(records))
                .setNegativeButton("取消", null)
                .show();
    }

    private void deleteFilesAndRecords(List<OutputHistory.Record> records) {
        File root = outRoot();
        File legacyRoot = new File(getExternalFilesDir(null), "out");
        File inbox = inboxDir();
        boolean blocked = false;
        for (OutputHistory.Record r : records) {
            for (String p : r.paths) {
                File f = new File(p);
                if (!OutputHistory.canDelete(root, f)
                        && !OutputHistory.canDelete(legacyRoot, f)
                        && !OutputHistory.canDelete(inbox, f)) {
                    blocked = true;
                    break;
                }
            }
            if (blocked) break;
        }
        if (blocked) {
            toast("有记录指向输出根目录或未知位置，已停止删除文件");
            return;
        }
        for (OutputHistory.Record r : records) {
            for (String p : r.paths) Util.deleteQuiet(new File(p));
            outHistory.remove(r.id);
        }
        selectedHistory.clear();
        refreshHistory();
        toast("已删除记录和本地文件");
    }

    // ============================================================ 外部打开导入

    private File inboxDir() {
        File d = new File(getExternalFilesDir(null), "inbox");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    private void rememberIncoming(List<Uri> uris) {
        final List<Uri> list = new ArrayList<>(uris);
        new Thread(() -> {
            for (Uri u : list) {
                try {
                    String name = displayName(u);
                    if (name == null || name.isEmpty()) name = "导入文件";
                    name = name.replaceAll("[\\\\/:*?\"<>|]", "_");
                    File target = CompressEngine.uniqueTarget(inboxDir(), name);
                    try (InputStream in = "file".equals(u.getScheme())
                            ? new FileInputStream(new File(u.getPath()))
                            : getContentResolver().openInputStream(u);
                         OutputStream out = new FileOutputStream(target)) {
                        if (in == null) continue;
                        byte[] buf = new byte[1 << 16];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                    OutputHistory.Record r = OutputHistory.imported(target, name, target.length());
                    if (r != null) {
                        outHistory.add(r);
                        post(this::refreshHistoryIfVisible);
                    }
                } catch (Throwable ignored) { }
            }
        }, "lvxia-inbox").start();
    }

    // ============================================================ 最近压缩包 / 输出记录

    private TextView tabLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(15);
        tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tv.setTextColor(UiKit.TEXT);
        tv.setPadding(0, UiKit.dp(this, 4), 0, UiKit.dp(this, 4));
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    private void showTab(boolean history) {
        historyTab = history;
        tabRecent.setTextColor(history ? UiKit.TEXT : UiKit.BLUE);
        tabHistory.setTextColor(history ? UiKit.BLUE : UiKit.TEXT);
        recentBox.setVisibility(history ? View.GONE : View.VISIBLE);
        historyBox.setVisibility(history ? View.VISIBLE : View.GONE);
        historyBar.setVisibility(View.VISIBLE);
        btnSelectAll.setVisibility(View.VISIBLE);
        selectedHistory.clear();
        selectedRecent.clear();
        if (history) refreshHistory();
        else renderRecent();
    }

    private void refreshHistoryIfVisible() {
        if (historyTab) refreshHistory();
    }

    private void refreshHistory() {
        if (!historySynced) {
            historySynced = true;
            outHistory.syncFrom(outRoot());
        }
        historyRecords = outHistory.load();
        selectedHistory.clear();
        renderHistory();
    }

    private void renderHistory() {
        if (historyBox == null) return;
        historyBox.removeAllViews();
        if (historyRecords.isEmpty()) {
            TextView t = new TextView(this);
            t.setText("还没有输出记录。解压或压缩完成后，结果会自动出现在这里。");
            t.setTextSize(12);
            t.setTextColor(UiKit.TEXT_SUB);
            int ep = UiKit.dp(this, 18);
            t.setPadding(ep, ep, ep, ep);
            t.setBackground(UiKit.roundStroke(UiKit.CARD_BG, UiKit.dp(this, 14), UiKit.BORDER, UiKit.dp(this, 1)));
            historyBox.addView(t);
            updateHistoryBar();
            return;
        }
        for (OutputHistory.Record r : historyRecords) historyBox.addView(historyRow(r));
        updateHistoryBar();
    }

    private View historyRow(OutputHistory.Record r) {
        boolean selected = selectedHistory.contains(r.id);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int p = UiKit.dp(this, 14);
        row.setPadding(p, p, p, p);
        row.setBackground(UiKit.roundStroke(selected ? UiKit.SOFT_BLUE : UiKit.CARD_BG,
                UiKit.dp(this, 14), selected ? UiKit.BLUE : UiKit.BORDER, UiKit.dp(this, 1)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = UiKit.dp(this, 10);
        row.setLayoutParams(lp);

        TextView icon = new TextView(this);
        icon.setText(OutputHistory.KIND_COMPRESS.equals(r.kind) ? "压"
                : OutputHistory.KIND_IMPORT.equals(r.kind) ? "入" : "解");
        icon.setTextSize(12);
        icon.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        icon.setTextColor(selected ? Color.WHITE : UiKit.BLUE);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(UiKit.round(selected ? UiKit.BLUE : UiKit.SOFT_BLUE, UiKit.dp(this, 10)));
        row.addView(icon, new LinearLayout.LayoutParams(UiKit.dp(this, 42), UiKit.dp(this, 42)));

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams midLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        midLp.leftMargin = UiKit.dp(this, 10);
        TextView title = new TextView(this);
        title.setText(r.displayTitle());
        title.setTextSize(14);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setTextColor(UiKit.TEXT);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        mid.addView(title);
        TextView meta = new TextView(this);
        String size = r.bytes > 0 ? Util.size(r.bytes) : "大小未知";
        meta.setText(r.kind + " · " + Util.time(r.time) + " · " + size
                + (r.dir ? " · 文件夹" : "") + (r.missing() ? " · 文件已不存在" : ""));
        meta.setTextSize(11);
        meta.setTextColor(r.missing() ? 0xFFB3261E : UiKit.TEXT_SUB);
        meta.setPadding(0, UiKit.dp(this, 3), 0, 0);
        mid.addView(meta);
        row.addView(mid, midLp);

        TextView check = new TextView(this);
        check.setText(selected ? "✓" : "");
        check.setTextSize(14);
        check.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        check.setTextColor(Color.WHITE);
        check.setGravity(Gravity.CENTER);
        check.setBackground(UiKit.roundStroke(selected ? UiKit.BLUE : Color.WHITE,
                UiKit.dp(this, 6), selected ? UiKit.BLUE : UiKit.BORDER, UiKit.dp(this, 1)));
        row.addView(check, new LinearLayout.LayoutParams(UiKit.dp(this, 24), UiKit.dp(this, 24)));
        row.setOnClickListener(v -> {
            if (selectedHistory.contains(r.id)) selectedHistory.remove(r.id);
            else selectedHistory.add(r.id);
            renderHistory();
        });
        return row;
    }

    private void toggleSelectAll() {
        if (historyTab) {
            if (historyRecords.isEmpty()) return;
            boolean all = true;
            for (OutputHistory.Record r : historyRecords) {
                if (!selectedHistory.contains(r.id)) { all = false; break; }
            }
            selectedHistory.clear();
            if (!all) for (OutputHistory.Record r : historyRecords) selectedHistory.add(r.id);
            renderHistory();
        } else {
            if (recentFiles.isEmpty()) return;
            boolean all = true;
            for (File f : recentFiles) {
                if (!selectedRecent.contains(f.getAbsolutePath())) { all = false; break; }
            }
            selectedRecent.clear();
            if (!all) for (File f : recentFiles) selectedRecent.add(f.getAbsolutePath());
            renderRecent();
        }
    }

    private void updateHistoryBar() {
        if (historyBar == null) return;
        historyBar.removeAllViews();
        int n = historyTab ? selectedHistory.size() : selectedRecent.size();
        TextView info = new TextView(this);
        info.setText(n == 0 ? "未选择" : "已选 " + n + " 项");
        info.setTextSize(12);
        info.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        info.setTextColor(n == 0 ? UiKit.TEXT_SUB : UiKit.TEXT);
        LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        historyBar.addView(info, infoLp);

        if (historyTab) {
            historyBar.addView(barButton("压缩", n > 0, v -> compressSelected()));
        } else {
            historyBar.addView(barButton("解压", n > 0, v -> extractRecentSelected()));
        }
        historyBar.addView(barButton("打开", n == 1, v -> {
            if (historyTab) {
                OutputHistory.Record r = firstSelected();
                if (r != null) openRecord(r);
            } else {
                File f = firstSelectedRecent();
                if (f != null) openRecent(f);
            }
        }));
        historyBar.addView(barButton("分享", n > 0, v -> {
            if (historyTab) shareSelected();
            else shareRecentSelected();
        }));
        historyBar.addView(barButton("删除", n > 0, v -> {
            if (historyTab) deleteSelected();
            else deleteRecentSelected();
        }));
        historyBar.addView(barButton("取消", n > 0, v -> {
            selectedHistory.clear();
            selectedRecent.clear();
            if (historyTab) renderHistory(); else renderRecent();
        }));
    }

    private TextView barButton(String text, boolean enabled, View.OnClickListener l) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(13);
        tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setHeight(UiKit.dp(this, 40));
        tv.setPadding(UiKit.dp(this, 8), 0, UiKit.dp(this, 8), 0);
        tv.setTextColor(enabled ? UiKit.BLUE : 0xFFB8BEC7);
        tv.setBackground(UiKit.roundStroke(enabled ? UiKit.SOFT_BLUE : UiKit.CARD_BG,
                UiKit.dp(this, 10), enabled ? UiKit.BLUE : UiKit.BORDER, UiKit.dp(this, 1)));
        tv.setEnabled(enabled);
        tv.setClickable(enabled);
        if (enabled) tv.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = UiKit.dp(this, 6);
        tv.setLayoutParams(lp);
        return tv;
    }

    private OutputHistory.Record firstSelected() {
        for (OutputHistory.Record r : historyRecords) {
            if (selectedHistory.contains(r.id)) return r;
        }
        return null;
    }

    private List<OutputHistory.Record> selectedRecords() {
        List<OutputHistory.Record> out = new ArrayList<>();
        for (OutputHistory.Record r : historyRecords) {
            if (selectedHistory.contains(r.id)) out.add(r);
        }
        return out;
    }

    private void openRecord(OutputHistory.Record r) {
        if (r == null) return;
        File f = firstExisting(r);
        if (f == null) { toast("文件不在了"); return; }
        if (f.isDirectory()) openDir(f);
        else openFile(f);
    }

    private File firstExisting(OutputHistory.Record r) {
        for (String p : r.paths) {
            File f = new File(p);
            if (f.exists()) return f;
        }
        return null;
    }

    private File firstSelectedRecent() {
        for (File f : recentFiles) {
            if (selectedRecent.contains(f.getAbsolutePath())) return f;
        }
        return null;
    }

    private List<File> selectedRecentFiles() {
        List<File> out = new ArrayList<>();
        for (File f : recentFiles) {
            if (selectedRecent.contains(f.getAbsolutePath())) out.add(f);
        }
        return out;
    }

    private void openRecent(File f) {
        if (f == null || !f.exists()) { toast("文件不在了"); return; }
        if (f.isDirectory()) openDir(f);
        else openFile(f);
    }

    private void extractRecentSelected() {
        List<File> files = selectedRecentFiles();
        if (files.isEmpty()) { toast("先选要解压的输入记录"); return; }
        List<Uri> uris = new ArrayList<>();
        for (File f : files) if (f.exists()) uris.add(Uri.fromFile(f));
        if (uris.isEmpty()) { toast("文件不在了"); return; }
        startQueue(uris);
    }

    private void shareRecentSelected() {
        List<File> files = selectedRecentFiles();
        if (files.isEmpty()) { toast("先选要分享的输入记录"); return; }
        shareFiles(files);
    }

    private void deleteRecentSelected() {
        final List<File> files = selectedRecentFiles();
        if (files.isEmpty()) return;
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < files.size() && i < 4; i++) {
            if (i > 0) names.append("\n");
            names.append(files.get(i).getName());
        }
        if (files.size() > 4) names.append("\n… 还有 ").append(files.size() - 4).append(" 个");
        new AlertDialog.Builder(this)
                .setTitle("删除输入文件？")
                .setMessage("将删除手机里的原始文件，删除后无法恢复：\n\n" + names)
                .setNegativeButton("取消", null)
                .setPositiveButton("确认删除", (d, w) -> {
                    for (File f : files) Util.deleteQuiet(f);
                    selectedRecent.clear();
                    recentFiles = new ArrayList<>();
                    scanRecent();
                })
                .show();
    }

    /** 输出记录里的「压缩」：把选中结果直接放进打包面板当素材。 */
    private void compressSelected() {
        List<File> roots = new ArrayList<>();
        for (OutputHistory.Record r : selectedRecords()) {
            for (String p : r.paths) {
                File f = new File(p);
                if (f.exists()) roots.add(f);
            }
        }
        if (roots.isEmpty()) { toast("文件不在了，没法压缩"); return; }
        compItems.clear();
        compSourceUris.clear();
        compTreeUris.clear();
        compLocalRoots.clear();
        compLocalRoots.addAll(roots);
        compItems.addAll(CompressEngine.fromFiles(roots));
        if (compItems.isEmpty()) { toast("选中的内容里没有可压缩的文件"); return; }
        refreshCompSrc();
        showCompressSheet();
    }

    // ============================================================ 最近压缩包

    private void scanRecent() {
        recentBox.removeAllViews();
        if (!hasStorageAccess()) {
            TextView t = new TextView(this);
            t.setText("开启存储权限后，这里会列出手机里的压缩包。");
            t.setTextSize(12);
            t.setTextColor(UiKit.TEXT_SUB);
            int ep = UiKit.dp(this, 18);
            t.setPadding(ep, ep, ep, ep);
            t.setBackground(UiKit.roundStroke(UiKit.CARD_BG, UiKit.dp(this, 14), UiKit.BORDER, UiKit.dp(this, 1)));
            recentBox.addView(t);
            return;
        }

        new Thread(() -> {
            List<File> found = new ArrayList<>();
            List<File> dirs = new ArrayList<>();
            dirs.add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS));
            File ext = Environment.getExternalStorageDirectory();
            dirs.add(new File(ext, "tencent/QQfile_recv"));
            dirs.add(new File(ext, "tencent/MicroMsg/Download"));
            dirs.add(new File(ext, "BaiduNetdiskDownload"));
            for (File d : dirs) {
                if (d == null || !d.isDirectory()) continue;
                File[] kids = d.listFiles();
                if (kids == null) continue;
                for (File f : kids) {
                    if (f.isFile() && Util.looksArchive(f.getName()) && f.length() > 0) found.add(f);
                    if (found.size() > 60) break;
                }
            }
            Collections.sort(found, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            if (found.size() > 12) found = new ArrayList<>(found.subList(0, 12));
            final List<File> result = found;

            post(() -> {
                recentFiles = result;
                selectedRecent.clear();
                renderRecent();
            });
        }).start();
    }

    private void renderRecent() {
        recentBox.removeAllViews();
        if (recentFiles.isEmpty()) {
            TextView t = new TextView(this);
            t.setText("这里还没找到压缩包。点上面的「选择压缩包」，或从文件管理器里选一个。");
            t.setTextSize(12);
            t.setTextColor(UiKit.TEXT_SUB);
            int ep = UiKit.dp(this, 18);
            t.setPadding(ep, ep, ep, ep);
            t.setBackground(UiKit.roundStroke(UiKit.CARD_BG, UiKit.dp(this, 14), UiKit.BORDER, UiKit.dp(this, 1)));
            recentBox.addView(t);
        } else {
            for (File f : recentFiles) recentBox.addView(recentRow(f));
        }
        updateHistoryBar();
    }

    private View recentRow(File f) {
        boolean selected = selectedRecent.contains(f.getAbsolutePath());
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int p = UiKit.dp(this, 14);
        row.setPadding(p, p, p, p);
        row.setBackground(UiKit.roundStroke(selected ? UiKit.SOFT_BLUE : UiKit.CARD_BG,
                UiKit.dp(this, 14), selected ? UiKit.BLUE : UiKit.BORDER, UiKit.dp(this, 1)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = UiKit.dp(this, 10);
        row.setLayoutParams(lp);

        String n = f.getName();
        String ext = "ZIP";
        int dot = n.lastIndexOf('.');
        if (dot >= 0 && dot < n.length() - 1) {
            ext = n.substring(dot + 1).toUpperCase();
            if (ext.length() > 4) ext = ext.substring(0, 4);
        }
        TextView icon = new TextView(this);
        icon.setText(ext);
        icon.setTextSize(11);
        icon.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        icon.setTextColor(selected ? Color.WHITE : UiKit.BLUE);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(UiKit.round(selected ? UiKit.BLUE : UiKit.SOFT_BLUE, UiKit.dp(this, 10)));
        row.addView(icon, new LinearLayout.LayoutParams(UiKit.dp(this, 42), UiKit.dp(this, 42)));

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams midLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        midLp.leftMargin = UiKit.dp(this, 12);

        TextView name = new TextView(this);
        name.setText(n);
        name.setTextSize(15);
        name.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        name.setTextColor(UiKit.TEXT);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        mid.addView(name);

        TextView meta = new TextView(this);
        meta.setText(Util.size(f.length()) + "  ·  " + Util.time(f.lastModified()));
        meta.setTextSize(11);
        meta.setTextColor(UiKit.TEXT_SUB);
        meta.setSingleLine(true);
        meta.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        meta.setPadding(0, UiKit.dp(this, 3), 0, 0);
        mid.addView(meta);
        row.addView(mid, midLp);

        TextView check = new TextView(this);
        check.setText(selected ? "✓" : "");
        check.setTextSize(14);
        check.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        check.setTextColor(Color.WHITE);
        check.setGravity(Gravity.CENTER);
        check.setBackground(UiKit.roundStroke(selected ? UiKit.BLUE : Color.WHITE,
                UiKit.dp(this, 6), selected ? UiKit.BLUE : UiKit.BORDER, UiKit.dp(this, 1)));
        row.addView(check, new LinearLayout.LayoutParams(UiKit.dp(this, 24), UiKit.dp(this, 24)));

        row.setOnClickListener(v -> {
            String path = f.getAbsolutePath();
            if (selectedRecent.contains(path)) selectedRecent.remove(path);
            else selectedRecent.add(path);
            renderRecent();
        });
        return row;
    }

    // ============================================================ 密码本

    private void showPwdBook() {
        List<PasswordBook.Item> items = pwdBook.load();
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = UiKit.dp(this, 16);
        box.setPadding(p, p, p, p);

        TextView hint = new TextView(this);
        hint.setText("常见简单密码默认不参与轮询；在解压页勾选「穷举简单密码」后才会自动尝试。这里不显示简单密码，只有真正命中后才记入密码本。");
        hint.setTextSize(11);
        hint.setTextColor(UiKit.TEXT_SUB);
        hint.setPadding(0, 0, 0, UiKit.dp(this, 8));
        box.addView(hint);

        // 新增密码 + 备注
        LinearLayout addRow = new LinearLayout(this);
        addRow.setOrientation(LinearLayout.HORIZONTAL);
        addRow.setGravity(Gravity.CENTER_VERTICAL);
        EditText input = new EditText(this);
        input.setHint("新增密码");
        input.setSingleLine(true);
        input.setTextSize(13);
        EditText noteInput = new EditText(this);
        noteInput.setHint("备注");
        noteInput.setSingleLine(true);
        noteInput.setTextSize(13);
        addRow.addView(input, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        nlp.leftMargin = UiKit.dp(this, 6);
        addRow.addView(noteInput, nlp);
        TextView add = UiKit.smallButton(this, "添加");
        add.setOnClickListener(v -> {
            String s = input.getText().toString().trim();
            if (s.isEmpty()) { toast("密码不能为空"); return; }
            pwdBook.add(s, noteInput.getText().toString().trim());
            toast("已加入");
            if (pwdDialog != null) pwdDialog.dismiss();
            showPwdBook();
        });
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.leftMargin = UiKit.dp(this, 6);
        addRow.addView(add, alp);
        box.addView(addRow);

        if (items.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("还没有密码。解压遇到加密包时会自动记进来，也可以手动添加或导入 txt。");
            empty.setTextSize(12);
            empty.setTextColor(UiKit.TEXT_SUB);
            empty.setPadding(0, UiKit.dp(this, 14), 0, UiKit.dp(this, 6));
            box.addView(empty);
        } else {
            for (int i = 0; i < items.size(); i++) {
                final int idx = i;
                PasswordBook.Item it = items.get(i);
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                LinearLayout mid = new LinearLayout(this);
                mid.setOrientation(LinearLayout.VERTICAL);
                TextView tv = new TextView(this);
                tv.setText(it.pwd);
                tv.setTextSize(14);
                tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                tv.setTextColor(UiKit.TEXT);
                mid.addView(tv);
                StringBuilder meta = new StringBuilder();
                if (it.note != null && !it.note.isEmpty()) meta.append("备注：").append(it.note).append("  ·  ");
                meta.append("命中 ").append(it.hits).append(" 次");
                if (it.last != null && !it.last.isEmpty()) meta.append("  ·  最近 ").append(it.last);
                TextView tvMeta = new TextView(this);
                tvMeta.setText(meta.toString());
                tvMeta.setTextSize(11);
                tvMeta.setTextColor(UiKit.TEXT_SUB);
                tvMeta.setPadding(0, UiKit.dp(this, 2), 0, 0);
                mid.addView(tvMeta);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1);
                row.addView(mid, lp);
                TextView editNote = UiKit.smallButton(this, "备注");
                editNote.setOnClickListener(v -> editPasswordNote(idx, it));
                row.addView(editNote);
                TextView del = UiKit.smallButton(this, "删");
                del.setOnClickListener(v -> {
                    pwdBook.remove(idx);
                    toast("已删除");
                    if (pwdDialog != null) pwdDialog.dismiss();
                    showPwdBook();
                });
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                dlp.leftMargin = UiKit.dp(this, 4);
                row.addView(del, dlp);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.bottomMargin = UiKit.dp(this, 6);
                box.addView(row, rlp);
            }
        }

        LinearLayout foot = new LinearLayout(this);
        foot.setOrientation(LinearLayout.HORIZONTAL);
        foot.setPadding(0, UiKit.dp(this, 10), 0, 0);
        TextView imp = UiKit.smallButton(this, "导入 txt（每行一条）");
        imp.setOnClickListener(v -> {
            reopenPwdAfterImport = true;
            if (pwdDialog != null) pwdDialog.dismiss();
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            try { startActivityForResult(i, REQ_IMPORT_PWD); }
            catch (Exception e) { toast("没有找到文件选择器"); reopenPwdAfterImport = false; }
        });
        foot.addView(imp);
        TextView simpleCount = new TextView(this);
        simpleCount.setText("简单密码池 " + PasswordBook.simplePasswords().size() + " 条（解压页勾选启用）");
        simpleCount.setTextSize(11);
        simpleCount.setTextColor(UiKit.TEXT_SUB);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        slp.leftMargin = UiKit.dp(this, 8);
        foot.addView(simpleCount, slp);
        box.addView(foot);

        sv.addView(box);
        pwdDialog = new AlertDialog.Builder(this)
                .setTitle("密码本（" + items.size() + " 条）")
                .setView(sv)
                .setPositiveButton("关闭", null)
                .create();
        pwdDialog.show();
    }

    private void editPasswordNote(int idx, PasswordBook.Item item) {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(item.note == null ? "" : item.note);
        input.setHint("备注，比如：群常用 / 某整合包");
        int ep = UiKit.dp(this, 16);
        input.setPadding(ep, ep, ep, ep);
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("修改备注：" + item.pwd)
                .setView(input)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null)
                .create();
        dlg.setOnShowListener(d -> dlg.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    pwdBook.updateNote(idx, input.getText().toString().trim());
                    toast("备注已更新");
                    dlg.dismiss();
                    if (pwdDialog != null) pwdDialog.dismiss();
                    showPwdBook();
                }));
        dlg.show();
    }

    private void importPasswordTxt(Uri uri) {
        if (uri == null) { reopenPwdAfterImport = false; return; }
        new Thread(() -> {
            int added = 0;
            String err = null;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) throw new java.io.IOException("打不开这个文件");
                added = pwdBook.importTxt(in);
            } catch (Throwable t) {
                err = t.getMessage() == null ? t.toString() : t.getMessage();
            }
            final int n = added;
            final String e = err;
            post(() -> {
                toast(e != null ? ("导入失败：" + e)
                        : (n > 0 ? ("已导入 " + n + " 条密码") : "没有新增密码（可能都已经在密码本里）"));
                if (reopenPwdAfterImport) {
                    reopenPwdAfterImport = false;
                    if (!isFinishing()) showPwdBook();
                }
            });
        }, "lvxia-pwdimport").start();
    }

    private boolean isInstalled(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void launchPackage(String pkg) {
        try {
            Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } else {
                toast("这个应用没有启动入口：" + pkg);
            }
        } catch (Exception e) {
            toast("打不开：" + pkg);
        }
    }

    private void showAbout() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = UiKit.dp(this, 20);
        box.setPadding(p, p, p, p);

        TextView name = new TextView(this);
        name.setText("小白解压 · 手机版 v" + BuildConfig.VERSION_NAME);
        name.setTextSize(17);
        name.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        name.setTextColor(UiKit.TEXT);
        box.addView(name);

        TextView desc = new TextView(this);
        desc.setText("解压 / 压缩 / 密码本");
        desc.setTextSize(12);
        desc.setTextColor(UiKit.TEXT_SUB);
        desc.setPadding(0, UiKit.dp(this, 3), 0, UiKit.dp(this, 14));
        box.addView(desc);

        aboutRow(box, "制作者", "神殇", false);
        TextView qq = aboutRow(box, "反馈与建议", "QQ 群 908745038（点一下复制群号）", true);
        qq.setOnClickListener(v -> copyToClipboard("908745038", "群号已复制：908745038"));
        TextView repo = aboutRow(box, "开源", "github.com/ShenShangShenShang/xiaobai-unzip", true);
        repo.setOnClickListener(v -> openRepo());
        TextView privacy = aboutRow(box, "隐私政策", "查看《小白解压隐私政策》", true);
        privacy.setOnClickListener(v -> openPrivacyPolicy());
        aboutRow(box, "内核", "7-Zip · libarchive · Commons Compress", false);
        aboutRow(box, "协议", "开源，禁止商用 + NO CLAUDE（PolyForm Noncommercial 1.0.0）", false);

        TextView why = new TextView(this);
        why.setText("为什么做：Bandizip 免费版密码本只能存一个密码，多密码要付费，我觉得为这一个功能付费没必要。"
                + "人总是会在某个瞬间，明白自己生来是为什么而存在。于是我想到了那些不会解压缩的小白——他们不会解压，也不会压缩。"
                + "所以我想做一个傻瓜式、适合小白的解压缩工具：多层嵌套、后缀自动纠正、单击解压，能少点一步就少点一步。");
        why.setTextSize(12);
        why.setTextColor(0xFF4B5563);
        why.setLineSpacing(UiKit.dp(this, 4), 1.15f);
        why.setPadding(0, UiKit.dp(this, 14), 0, 0);
        box.addView(why);

        new AlertDialog.Builder(this)
                .setTitle("关于")
                .setView(box)
                .setPositiveButton("关闭", null)
                .setNeutralButton("复制群号", (d, w) -> copyToClipboard("908745038", "群号已复制：908745038"))
                .show();
    }

    private TextView aboutRow(LinearLayout box, String key, String value, boolean clickable) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, UiKit.dp(this, 5), 0, UiKit.dp(this, 5));
        TextView k = new TextView(this);
        k.setText(key);
        k.setTextSize(12);
        k.setTextColor(UiKit.TEXT_SUB);
        k.setWidth(UiKit.dp(this, 62));
        row.addView(k);
        TextView v = new TextView(this);
        v.setText(value);
        v.setTextSize(12);
        v.setTextColor(clickable ? UiKit.BLUE : UiKit.TEXT);
        v.setTypeface(clickable ? android.graphics.Typeface.DEFAULT_BOLD : android.graphics.Typeface.DEFAULT);
        row.addView(v, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        box.addView(row);
        return v;
    }

    private void openRepo() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://github.com/ShenShangShenShang/xiaobai-unzip")));
        } catch (Exception e) {
            copyToClipboard("https://github.com/ShenShangShenShang/xiaobai-unzip", "链接已复制，粘贴到浏览器打开");
        }
    }

    private void copyToClipboard(String text, String tip) {
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("小白解压", text));
            toast(tip);
        } catch (Exception e) {
            toast("复制失败，记一下：" + text);
        }
    }

    // ============================================================ 小工具

    private String displayName(Uri uri) {
        if ("file".equals(uri.getScheme())) {
            String p = uri.getPath();
            return p == null ? "压缩包" : new File(p).getName();
        }
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String s = c.getString(idx);
                    if (s != null && !s.isEmpty()) return s;
                }
            }
        } catch (Exception ignored) { }
        String last = uri.getLastPathSegment();
        return last == null ? "压缩包" : last;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onDestroy() {
        cancelled = true;
        releasePasswordWait();
        super.onDestroy();
    }
}
