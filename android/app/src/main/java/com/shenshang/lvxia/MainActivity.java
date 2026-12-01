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
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

public class MainActivity extends Activity {

    private static final int REQ_PICK = 2001;
    private static final int REQ_COMP_FILES = 2002;
    private static final int REQ_COMP_TREE = 2003;
    private static final int MAX_DEPTH = 5;

    private final Handler ui = new Handler(Looper.getMainLooper());

    private PasswordBook pwdBook;

    // 界面
    private LinearLayout permissionCard;
    private LinearLayout taskCard;
    private LinearLayout resultCard;
    private LinearLayout recentBox;
    private LinearLayout recentSection;
    private TextView tvTaskName, tvTaskMeta, tvEntryLabel, tvLog, tvResultTitle, tvResultPath;
    private UiKit.Bar barTotal, barFile;
    private TextView btnCancel;

    // 状态
    private volatile boolean cancelled;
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
    private AlertDialog compDialog;
    private TextView compSrcView;
    private EditText compNameInput;
    private EditText compPwdInput;
    private TextView btnOpenDir, btnOpenFile, btnAgain;
    private String pwdUriKey = "";
    private int pwdTries = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        pwdBook = new PasswordBook(this);
        outSubDir = getPreferences(MODE_PRIVATE).getString("outSub", "小白解压");
        buildUi();
        consumeIncoming(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        consumeIncoming(intent);
    }

    /** 常见的压缩包后缀，只用来做一次快速预判，判断错了后面还会再探一次头 */
    static boolean looksLikeArchive(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(Locale.US);
        String[] ext = {".zip", ".7z", ".rar", ".tar", ".gz", ".tgz", ".bz2", ".xz",
                ".zst", ".lz4", ".iso", ".cab", ".arj", ".lzh", ".z", ".jar", ".001"};
        for (String e : ext) if (n.endsWith(e)) return true;
        return n.matches(".*\\.\\d{3}");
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
        refreshPermissionCard();
        if (recentBox.getChildCount() == 0) scanRecent();
    }

    // ============================================================ 界面搭建

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(UiKit.PAGE_BG);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = UiKit.dp(this, 20);
        root.setPadding(pad, UiKit.dp(this, 28), pad, UiKit.dp(this, 34));
        scroll.addView(root);
        setContentView(scroll);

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
        sub.setText("解压 · 压缩　　手机版 v2.5.1");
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

        TextView btnComp = UiKit.button(this, "新建压缩包（打包）", false);
        btnComp.setOnClickListener(v -> showCompressSheet());
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(this, 50));
        clp.topMargin = UiKit.dp(this, 10);
        root.addView(btnComp, clp);

        TextView hint = new TextView(this);
        hint.setText("支持 zip / 7z / rar / tar / gz / bz2 / xz / lz4 / zstd / iso / cab\n"
                + "压缩 7z / zip · 三档 · 分卷 · 密码　｜　QQ/微信「用其他应用打开」也能直接选它");
        hint.setTextSize(11);
        hint.setTextColor(0xFF8A919C);
        hint.setLineSpacing(UiKit.dp(this, 3), 1.1f);
        hint.setPadding(0, UiKit.dp(this, 12), 0, 0);
        root.addView(hint);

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

        btnCancel = UiKit.smallButton(this, "取消");
        btnCancel.setOnClickListener(v -> {
            cancelled = true;
            appendLog("正在取消…");
        });
        LinearLayout cancelRow = new LinearLayout(this);
        cancelRow.setGravity(Gravity.END);
        cancelRow.setPadding(0, UiKit.dp(this, 10), 0, 0);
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

        // 最近压缩包
        recentSection = new LinearLayout(this);
        recentSection.setOrientation(LinearLayout.VERTICAL);
        recentBox = new LinearLayout(this);
        recentBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = UiKit.dp(this, 26);
        recentSection.addView(recentBox);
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
        btnOut.setOnClickListener(v -> openDir(currentOutDir()));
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

    private LinearLayout compFmtRow, compLvlRow, compVolRow;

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
        subT.setText("跟电脑版一样：三档压缩 · 分卷 · 7z 密码");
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
        btnClr.setOnClickListener(v -> { compItems.clear(); refreshCompSrc(); });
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

        box.addView(labelWithTop("密码（可选，只有 7Z 支持）"));
        compPwdInput = new EditText(this);
        compPwdInput.setHint("不加密就留空");
        compPwdInput.setSingleLine(true);
        compPwdInput.setTextSize(13);
        box.addView(compPwdInput);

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
                    String.valueOf(compVolume),
                    v -> { compVolume = Long.parseLong(v); refreshCompChips(); });
        }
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

    private void startCompressFromSheet() {
        if (compItems.isEmpty()) { toast("先添加要压缩的文件或文件夹"); return; }
        String pwd = compPwdInput == null ? "" : compPwdInput.getText().toString();
        if ("zip".equals(compFormat) && !pwd.isEmpty()) {
            toast("ZIP 设不了密码，选 7Z 格式，或把密码清空");
            return;
        }
        String name = compNameInput == null ? "" : compNameInput.getText().toString().trim();
        if (name.isEmpty()) name = "压缩包";
        final String base = name;
        final String fmt = compFormat;
        final int lv = compLevel;
        final long vol = compVolume;
        final String pw = pwd;
        final List<CompressEngine.Item> items = new ArrayList<>(compItems);
        if (compDialog != null) compDialog.dismiss();
        startCompress(base, fmt, lv, vol, pw, items);
    }

    private void startCompress(String base, String fmt, int lv, long vol, String pwd,
                               List<CompressEngine.Item> items) {
        if (worker != null && worker.isAlive()) {
            cancelled = true;
            try { worker.join(1200); } catch (InterruptedException ignored) { }
        }
        cancelled = false;
        resultCard.setVisibility(View.GONE);
        taskCard.setVisibility(View.VISIBLE);
        barTotal.setProgress(0);
        barFile.setProgress(0);
        tvLog.setText("");
        btnCancel.setVisibility(View.VISIBLE);
        tvTaskName.setText(base + "." + fmt);
        tvTaskMeta.setText(items.size() + " 项 · " + CompressEngine.levelName(lv)
                + (vol > 0 ? " · 分卷 " + Util.size(vol) : "")
                + (pwd.isEmpty() ? "" : " · 加密"));
        tvEntryLabel.setText("准备中…");

        final File outDir = outRoot();
        final long t0 = System.currentTimeMillis();
        worker = new Thread(() -> {
            CompressEngine.Options o = new CompressEngine.Options();
            o.format = fmt;
            o.level = lv;
            o.volumeBytes = vol;
            o.password = pwd;
            o.outDir = outDir;
            o.baseName = base;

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
                public boolean isCancelled() { return cancelled; }
            };

            CompressEngine.Result r = CompressEngine.compress(MainActivity.this, o, items, cb);
            post(() -> finishCompress(r, base, fmt, outDir, System.currentTimeMillis() - t0));
        }, "lvxia-zip");
        worker.start();
    }

    private void finishCompress(CompressEngine.Result r, String base, String fmt, File outDir, long ms) {
        btnCancel.setVisibility(View.GONE);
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
            tvResultPath.setText(String.format(Locale.US, "%s · %d 项 · %s · %d 个文件 · 用时 %s\n%s",
                    base, r.files, Util.size(size), r.outFiles.size(), Util.time(ms),
                    outDir.getAbsolutePath()));
            appendLog("✓ 压缩完成：" + TextUtils.join("、", names));
            tvTaskMeta.setText("完成");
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

    // ============================================================ 输出目录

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

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;

        if (requestCode == REQ_COMP_FILES) {
            List<Uri> uris = new ArrayList<>();
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++)
                    uris.add(data.getClipData().getItemAt(i).getUri());
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            for (Uri u : uris) {
                try { getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
                catch (Exception ignored) { }
            }
            compItems.addAll(CompressEngine.fromUris(this, uris));
            refreshCompSrc();
            return;
        }
        if (requestCode == REQ_COMP_TREE) {
            final Uri tree = data.getData();
            try { getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
            catch (Exception ignored) { }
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
            try { getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
            catch (Exception ignored) { }
        }
        startQueue(uris);
    }

    // ============================================================ 主流程

    private void startQueue(List<Uri> uris) {
        if (worker != null && worker.isAlive()) {
            cancelled = true;
            try { worker.join(1200); } catch (InterruptedException ignored) { }
            if (worker.isAlive()) { toast("还在解压，先等一下"); return; }
        }
        cancelled = false;
        String key = uris.size() == 1 ? uris.get(0).toString() : "multi";
        if (!key.equals(pwdUriKey)) {
            pwdUriKey = key;
            pwdTries = 0;
        }
        resultCard.setVisibility(View.GONE);
        taskCard.setVisibility(View.VISIBLE);
        barTotal.setProgress(0);
        barFile.setProgress(0);
        tvLog.setText("");
        btnCancel.setVisibility(View.VISIBLE);

        worker = new Thread(() -> {
            for (int idx = 0; idx < uris.size(); idx++) {
                if (cancelled) break;
                Uri u = uris.get(idx);
                String name = displayName(u);
                postTaskName(name, (idx + 1) + "/" + uris.size());
                runOne(u, name);
            }
            post(() -> {
                btnCancel.setVisibility(View.GONE);
                if (!cancelled) {
                    appendLog("全部完成。");
                }
            });
        }, "lvxia-worker");
        worker.start();
    }

    /** 探测失败不等于包坏了：.7z 由纯 Java 引擎照样能解，别在这里把包判死 */
    private ArchiveEngine.Info probeRobust(ArchiveEngine.Source src, List<String> pwds, String name)
            throws Exception {
        boolean is7z = name.toLowerCase(Locale.US).endsWith(".7z") || Util.isSplitFirst(name);
        ArchiveEngine.Info info;
        try {
            info = ArchiveEngine.probe(src, pwds);
        } catch (Throwable t) {
            if (!is7z) throw t;
            info = null;
            post(() -> appendLog("没读到包头（" + t.getMessage() + "），.7z 交给 Java 引擎自己判断"));
        }
        if (info != null && info.code == ArchiveEngine.OK) return info;
        if (!is7z) return info;
        post(() -> appendLog("探测结果不确定，.7z 交给 Java 引擎自己判断"));
        ArchiveEngine.Info fresh = new ArchiveEngine.Info();
        fresh.code = ArchiveEngine.OK;
        fresh.entries = 0;
        fresh.bytes = 0;
        fresh.encrypted = true;
        return fresh;
    }

    private void runOne(Uri uri, String name) {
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
            List<String> pwds = pwdBook.ordered();

            // 1. 探测（读文件头，认格式、数条目）
            post(() -> { tvTaskMeta.setText("正在识别格式…"); barTotal.setProgress(0); });
            final ArchiveEngine.Info info = probeRobust(src, pwds, name);
            if (info.code == ArchiveEngine.ERR_PASSWORD) {   // 密码本里的都不对，或还没有密码，都要能补
                onPasswordNeeded(name, uri, null);
                return;
            }
            if (info.code != ArchiveEngine.OK) {
                post(() -> {
                    appendLog("✗ " + name + "：" + ArchiveEngine.friendly(info.code) + "（" + info.message + "）");
                    tvTaskMeta.setText("跳过：" + ArchiveEngine.friendly(info.code));
                    resultCard.setVisibility(View.VISIBLE);
                    tvResultTitle.setText("这个包没能解开");
                    tvResultTitle.setTextColor(0xFFB3261E);
                    tvResultPath.setText(name + " — " + ArchiveEngine.friendly(info.code));
                });
                return;
            }

            long total = info.bytes;
            grandTotal = total > 0 ? total : 1;
            post(() -> {
                tvTaskMeta.setText(String.format(Locale.US, "%d 个条目 · %s%s",
                        info.entries, Util.size(total), info.encrypted ? " · 加密" : ""));
                barTotal.setProgress(0);
                barFile.setProgress(0);
                appendLog("识别到 " + info.entries + " 个条目，解压中…");
            });

            // 2. 解到底：.7z 走纯 Java 引擎（加密/加密头都行），其余走 libarchive，失败再换内置 7-Zip
            File base = outRoot();
            ArchiveEngine.DeepResult dr = null;
            ParcelFileDescriptor hold = null;
            try {
                String path;
                if ("file".equals(uri.getScheme())) {
                    path = uri.getPath();
                } else {
                    hold = src.open();
                    path = "/proc/" + android.os.Process.myPid() + "/fd/" + hold.getFd();
                }
                dr = ArchiveEngine.extractDeepAuto(this, path, name, base, pwds,
                        MAX_DEPTH, new CbImpl(), info.entries);
            } finally {
                if (hold != null) try { hold.close(); } catch (Exception ignored) { }
            }

            if (dr.code == ArchiveEngine.ERR_PASSWORD) {
                onPasswordNeeded(name, uri, dr.rootDir);
                return;
            }

            if (dr.code == ArchiveEngine.OK || dr.code == ArchiveEngine.ERR_CANCELLED) {
                finishOk(name, dr);
            } else {
                finishFail(name, dr);
            }
        } catch (Throwable t) {
            String msg = t.getMessage() == null ? t.toString() : t.getMessage();
            post(() -> {
                appendLog("✗ " + name + "：" + msg);
                tvTaskMeta.setText("出错");
                resultCard.setVisibility(View.VISIBLE);
                tvResultTitle.setText("解压失败");
                tvResultTitle.setTextColor(0xFFB3261E);
                tvResultPath.setText(msg);
            });
        }
    }

    private void finishOk(String name, ArchiveEngine.DeepResult dr) {
        pwdTries = 0;
        File root = dr.rootDir;
        lastResultDir = root;
        lastSingleFile = null;

        List<File> tops = new ArrayList<>();
        File[] kids = root.listFiles();
        if (kids != null) Collections.addAll(tops, kids);
        if (tops.size() == 1 && tops.get(0).isFile()) lastSingleFile = tops.get(0);

        File parentForOpen = root;
        if (tops.size() == 1 && tops.get(0).isFile()) parentForOpen = root;

        final File openTarget = parentForOpen;
        post(() -> {
            barTotal.setProgress(1f);
            barFile.setProgress(1f);
            resultCard.setVisibility(View.VISIBLE);
            btnAgain.setText("再解一个");
            btnAgain.setOnClickListener(v -> pickArchive());
            btnOpenFile.setVisibility(View.VISIBLE);
            tvResultTitle.setText("解压完成");
            tvResultTitle.setTextColor(UiKit.GREEN);
            tvResultPath.setText(String.format(Locale.US, "%s · %d 个文件 · %s · %d 层\n%s",
                    name, dr.files, Util.size(dr.bytes), Math.max(dr.layers, 1),
                    openTarget.getAbsolutePath()));
            appendLog("✓ 完成：" + dr.files + " 个文件，共 " + Util.size(dr.bytes));
            tvTaskMeta.setText("完成");
            lastResultDir = openTarget;
        });
    }

    private void finishFail(String name, ArchiveEngine.DeepResult dr) {
        post(() -> {
            resultCard.setVisibility(View.VISIBLE);
            tvResultTitle.setText("解压未完全成功");
            tvResultTitle.setTextColor(0xFFB3261E);
            tvResultPath.setText(name + " — " + ArchiveEngine.friendly(dr.code) + "：" + dr.message);
            appendLog("✗ " + ArchiveEngine.friendly(dr.code) + "：" + dr.message);
            tvTaskMeta.setText("失败");
        });
    }

    /** 连续试太多次还不对，就别无限弹窗了，直接说清楚 */
    private void onPasswordNeeded(String name, Uri uri, File partialDir) {
        pwdTries++;
        if (pwdTries > 4) {
            post(() -> {
                appendLog("✗ " + name + "：连着 " + (pwdTries - 1) + " 个密码都不对，先停一下");
                resultCard.setVisibility(View.VISIBLE);
                tvResultTitle.setText("密码试不对");
                tvResultTitle.setTextColor(0xFFB3261E);
                tvResultPath.setText(name + " —— 可能密码本身不对，或这个包用了引擎不支持的特殊加密。\n"
                        + "日志里能看到引擎原话，发我就能定位。");
            });
            return;
        }
        requestPassword(name, uri, partialDir);
    }

    private void requestPassword(String name, Uri uri, File partialDir) {
        post(() -> {
            EditText input = new EditText(this);
            input.setHint("压缩包密码");
            input.setSingleLine(true);
            int p = UiKit.dp(this, 16);
            input.setPadding(p, p, p, p);
            AlertDialog dlg = new AlertDialog.Builder(this)
                    .setTitle("「" + name + "」需要密码")
                    .setMessage("输入密码后会记进密码本，下次自动填。")
                    .setView(input)
                    .setPositiveButton("解压", (d, w) -> {
                        String pwd = input.getText().toString();
                        if (pwd.isEmpty()) { toast("密码不能为空"); return; }
                        pwdBook.add(pwd, "");
                        List<Uri> one = new ArrayList<>();
                        one.add(uri);
                        startQueue(one);
                    })
                    .setNegativeButton("算了", null)
                    .create();
            dlg.show();
        });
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
            post(() -> appendLog("密码本命中：" + pwd));
        }

        @Override public boolean isCancelled() {
            return cancelled;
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

    // ============================================================ 最近压缩包

    private void scanRecent() {
        recentSection.removeAllViews();
        recentBox.removeAllViews();
        recentSection.addView(recentBox);

        TextView head = new TextView(this);
        head.setText("最近的压缩包");
        head.setTextSize(15);
        head.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        head.setTextColor(UiKit.TEXT);
        head.setPadding(0, 0, 0, UiKit.dp(this, 10));
        recentSection.addView(head, 0);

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
                recentBox.removeAllViews();
                if (result.isEmpty()) {
                    TextView t = new TextView(this);
                    t.setText("这里还没找到压缩包。点上面的「选择压缩包」，或从文件管理器里选一个。");
                    t.setTextSize(12);
                    t.setTextColor(UiKit.TEXT_SUB);
                    int ep = UiKit.dp(this, 18);
                    t.setPadding(ep, ep, ep, ep);
                    t.setBackground(UiKit.roundStroke(UiKit.CARD_BG, UiKit.dp(this, 14), UiKit.BORDER, UiKit.dp(this, 1)));
                    recentBox.addView(t);
                    return;
                }
                for (File f : result) recentBox.addView(recentRow(f));
            });
        }).start();
    }

    private View recentRow(File f) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int p = UiKit.dp(this, 14);
        row.setPadding(p, p, p, p);
        row.setBackground(UiKit.roundStroke(UiKit.CARD_BG, UiKit.dp(this, 14), UiKit.BORDER, UiKit.dp(this, 1)));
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
        icon.setTextColor(UiKit.BLUE);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(UiKit.round(UiKit.SOFT_BLUE, UiKit.dp(this, 10)));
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

        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextSize(20);
        arrow.setTextColor(0xFF9AA1AC);
        arrow.setPadding(UiKit.dp(this, 8), 0, 0, 0);
        row.addView(arrow);

        row.setOnClickListener(v -> {
            new AlertDialog.Builder(this)
                    .setTitle(f.getName())
                    .setMessage("解压到：" + outRoot().getAbsolutePath())
                    .setPositiveButton("开始解压", (d, w) -> {
                        List<Uri> one = new ArrayList<>();
                        one.add(Uri.fromFile(f));
                        startQueue(one);
                    })
                    .setNegativeButton("取消", null)
                    .show();
        });
        return row;
    }

    // ============================================================ 密码本

    private void showPwdBook() {
        List<PasswordBook.Item> items = pwdBook.load();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = UiKit.dp(this, 16);
        box.setPadding(p, p, p, p);

        if (items.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("还没有密码。解压遇到加密包时会自动记进来。");
            empty.setTextSize(12);
            empty.setTextColor(UiKit.TEXT_SUB);
            box.addView(empty);
        } else {
            for (int i = 0; i < items.size(); i++) {
                final int idx = i;
                PasswordBook.Item it = items.get(i);
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                TextView tv = new TextView(this);
                tv.setText(it.pwd);
                tv.setTextSize(14);
                tv.setTextColor(UiKit.TEXT);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1);
                row.addView(tv, lp);
                TextView del = UiKit.smallButton(this, "删");
                del.setOnClickListener(v -> {
                    pwdBook.remove(idx);
                    toast("已删除");
                });
                row.addView(del);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.bottomMargin = UiKit.dp(this, 6);
                box.addView(row, rlp);
            }
        }

        LinearLayout addRow = new LinearLayout(this);
        addRow.setOrientation(LinearLayout.HORIZONTAL);
        addRow.setPadding(0, UiKit.dp(this, 10), 0, 0);
        EditText input = new EditText(this);
        input.setHint("新增密码");
        input.setSingleLine(true);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        addRow.addView(input, ilp);
        TextView add = UiKit.smallButton(this, "加");
        add.setOnClickListener(v -> {
            String s = input.getText().toString().trim();
            if (s.isEmpty()) return;
            pwdBook.add(s, "");
            input.setText("");
            toast("已加入");
        });
        addRow.addView(add);
        box.addView(addRow);

        new AlertDialog.Builder(this)
                .setTitle("密码本（" + items.size() + " 条）")
                .setView(box)
                .setPositiveButton("关闭", null)
                .show();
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
        name.setText("小白解压 · 手机版 v2.5.1");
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
        aboutRow(box, "内核", "7-Zip · libarchive · Commons Compress", false);
        aboutRow(box, "协议", "开源，禁止商用（PolyForm Noncommercial 1.0.0）", false);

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
        super.onDestroy();
    }
}
