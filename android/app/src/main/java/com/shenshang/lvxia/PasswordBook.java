package com.shenshang.lvxia;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 密码本：本地保存常用密码，解压时按顺序自动轮询。
 * 桌面版免费工具只能存一条密码，这里是多条 —— 手机版保留这个核心卖点。
 *
 * 普通密码带备注、命中次数、最近命中时间；常见简单密码池默认不参与轮询，
 * 只有解压页勾选「穷举简单密码」后才追加，且不写进密码本、不在界面显示，
 * 只有真正命中并解压成功后才记入普通密码本。
 */
public class PasswordBook {

    private static final String PREF = "lvxia_pwd";
    private static final String KEY = "list";
    private static final String KEY_SEEDED = "seed_default_v1";
    private static final String KEY_SHARE_MODE = "share_default_mode";
    private static final String KEY_SHARE_PWD = "share_default_pwd";

    /** 分享默认模式：-1 每次询问，0 直接分享，1 加密分享 */
    public static final int SHARE_ASK = -1;
    public static final int SHARE_PLAIN = 0;
    public static final int SHARE_ENCRYPT = 1;

    private static volatile Set<String> SIMPLE_SET;

    public static class Item {
        public String pwd;
        public String note;
        public int hits;
        public String last;
        Item(String p, String n) { this(p, n, 0, ""); }
        Item(String p, String n, int h, String l) {
            pwd = p; note = n == null ? "" : n; hits = Math.max(0, h); last = l == null ? "" : l;
        }
    }

    private final SharedPreferences sp;

    public PasswordBook(Context ctx) {
        sp = ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public synchronized List<Item> load() {
        List<Item> out = new ArrayList<>();
        String raw = sp.getString(KEY, "[]");
        Set<String> seen = new HashSet<>();
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String p = o.optString("p", "").trim();
                if (p.isEmpty() || !seen.add(p)) continue;
                out.add(new Item(p, o.optString("n", ""),
                        o.optInt("h", 0), o.optString("l", "")));
            }
        } catch (Exception ignored) { }
        return out;
    }

    public synchronized void save(List<Item> items) {
        JSONArray arr = new JSONArray();
        for (Item it : items) {
            try {
                JSONObject o = new JSONObject();
                o.put("p", it.pwd);
                o.put("n", it.note == null ? "" : it.note);
                o.put("h", Math.max(0, it.hits));
                o.put("l", it.last == null ? "" : it.last);
                arr.put(o);
            } catch (Exception ignored) { }
        }
        sp.edit().putString(KEY, arr.toString()).apply();
    }

    /** 新增或更新备注；已有密码会被提到最前，保留原命中统计。 */
    public synchronized void add(String pwd, String note) {
        if (pwd == null) return;
        pwd = pwd.trim();
        if (pwd.isEmpty()) return;
        List<Item> items = load();
        String oldLast = "";
        for (int i = items.size() - 1; i >= 0; i--) {
            if (items.get(i).pwd.equals(pwd)) {
                oldLast = items.get(i).last;
                items.remove(i);
            }
        }
        Item it = new Item(pwd, note == null ? "" : note);
        it.last = oldLast;
        items.add(0, it);
        save(items);
    }

    public synchronized void remove(int index) {
        List<Item> items = load();
        if (index >= 0 && index < items.size()) {
            items.remove(index);
            save(items);
        }
    }

    public synchronized void updateNote(int index, String note) {
        List<Item> items = load();
        if (index >= 0 && index < items.size()) {
            items.get(index).note = note == null ? "" : note;
            save(items);
        }
    }

    public synchronized void clear() {
        save(new ArrayList<>());
    }

    /** 去重后的密码序列，供引擎轮询（按命中次数从高到低，稳定排序）。 */
    public synchronized List<String> ordered() {
        List<Item> items = load();
        Collections.sort(items, (a, b) -> Integer.compare(b.hits, a.hits));
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (Item it : items) {
            if (it.pwd != null && !it.pwd.isEmpty()) set.add(it.pwd);
        }
        return new ArrayList<>(set);
    }

    /** 兼容旧调用：命中已有密码时更新次数/时间并提到最前；不凭空加新密码。 */
    public synchronized void hit(String pwd) {
        if (pwd == null || pwd.isEmpty()) return;
        List<Item> items = load();
        for (int i = items.size() - 1; i >= 0; i--) {
            if (items.get(i).pwd.equals(pwd)) {
                Item it = items.remove(i);
                it.hits++;
                it.last = now();
                items.add(0, it);
                save(items);
                return;
            }
        }
    }

    /**
     * 真正解开包之后才调用：把命中的密码记进常规密码本（已有则提到最前、保留原备注并累加命中），
     * 返回它原本是否已经在密码本里。
     */
    public synchronized boolean rememberMatched(String pwd) {
        if (pwd == null || pwd.isEmpty()) return false;
        List<Item> items = load();
        String note = "自动命中密码";
        for (int i = items.size() - 1; i >= 0; i--) {
            if (items.get(i).pwd.equals(pwd)) {
                Item old = items.remove(i);
                if (old.note != null && !old.note.isEmpty()) note = old.note;
                items.add(0, new Item(pwd, note, old.hits + 1, now()));
                save(items);
                return true;
            }
        }
        items.add(0, new Item(pwd, note, 1, now()));
        save(items);
        return false;
    }

    private static String now() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date());
    }

    /** 导入多行文本，每行一条，空行跳过，已有密码不重复添加。返回新增条数。 */
    public synchronized int importLines(List<String> lines) {
        if (lines == null) return 0;
        List<Item> items = load();
        Set<String> have = new HashSet<>();
        for (Item it : items) have.add(it.pwd);
        int n = 0;
        for (String line : lines) {
            if (line == null) continue;
            String p = line.trim();
            if (p.isEmpty() || !have.add(p)) continue;
            items.add(new Item(p, "导入"));
            n++;
        }
        if (n > 0) save(items);
        return n;
    }

    /** 导入 txt：UTF-8，每行一条，返回新增条数。 */
    public synchronized int importTxt(InputStream in) throws IOException {
        List<String> lines = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            boolean first = true;
            while ((line = br.readLine()) != null) {
                if (first && !line.isEmpty() && line.charAt(0) == '\uFEFF') line = line.substring(1);
                first = false;
                lines.add(line);
            }
        }
        return importLines(lines);
    }

    /**
     * 常见简单密码池（与桌面版 core.simple_passwords() 同内容同顺序）：
     * 热点 → 重号（1111…88888888）→ 连号（1234…、9876…）→ 成对/回文 →
     * 000~999 三位数全量 → 1~99 不补零短号。
     * 这份池子只在内存里参与轮询，不写进密码本、不在密码本界面显示。
     */
    public static List<String> simplePasswords() {
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        String[] hot = {
                "123", "111", "123456", "88888", "66666", "77777",
                "000", "888", "666", "999", "520", "521", "1314",
                "8888", "6666", "1111", "9999", "7777", "2222", "3333", "4444", "5555",
                "1234", "12345", "1234567", "12345678", "123456789", "1234567890",
                "666666", "888888", "777777", "111111", "999999",
                "7777777", "6666666", "8888888", "77777777", "66666666", "88888888",
                "5201314", "1314520", "520520", "woaini", "admin", "abc123",
                "123321", "123123", "112233", "121212", "654321", "012345", "0123456"
        };
        for (String p : hot) addSimple(out, seen, p);

        for (char d = '0'; d <= '9'; d++) {
            for (int n = 4; n <= 9; n++) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < n; i++) sb.append(d);
                addSimple(out, seen, sb.toString());
            }
        }

        for (int len = 4; len <= 9; len++) {
            for (int start = 0; start < 10; start++) {
                StringBuilder fwd = new StringBuilder();
                StringBuilder rev = new StringBuilder();
                for (int i = 0; i < len; i++) {
                    fwd.append((start + i) % 10);
                    rev.append(((start - i) % 10 + 10) % 10);
                }
                addSimple(out, seen, fwd.toString());
                addSimple(out, seen, rev.toString());
            }
        }

        String[] paired = {
                "11223344", "12341234", "56785678", "12121212", "131313",
                "5201314520", "888999", "666888", "abc123456", "a123456", "qwerty"
        };
        for (String p : paired) addSimple(out, seen, p);

        for (int n = 0; n < 1000; n++) {
            addSimple(out, seen, String.format(Locale.US, "%03d", n));
        }
        for (int n = 1; n < 100; n++) {
            addSimple(out, seen, String.valueOf(n));
        }
        return out;
    }

    public static boolean isSimplePassword(String pwd) {
        if (pwd == null) return false;
        Set<String> set = SIMPLE_SET;
        if (set == null) {
            synchronized (PasswordBook.class) {
                set = SIMPLE_SET;
                if (set == null) {
                    set = new HashSet<>(simplePasswords());
                    SIMPLE_SET = set;
                }
            }
        }
        return set.contains(pwd);
    }

    private static void addSimple(List<String> out, Set<String> seen, String p) {
        if (p != null && !p.isEmpty() && seen.add(p)) out.add(p);
    }

    /** 轮询候选 = 常规密码本（按顺序）；includeSimple 为 true 时再追加简单密码池（去重，不落盘） */
    public synchronized List<String> candidates(boolean includeSimple) {
        if (!includeSimple) return ordered();
        LinkedHashSet<String> set = new LinkedHashSet<>(ordered());
        set.addAll(simplePasswords());
        return new ArrayList<>(set);
    }

    /** 兼容旧调用：完整候选（常规密码本 + 简单密码池） */
    public synchronized List<String> allCandidates() {
        return candidates(true);
    }

    /**
     * 首次安装/首次升级时把默认密码放进密码本。
     * 只做一次；用户自己删掉后不会强行再加回来。
     */
    public synchronized void ensureSeed(String pwd, String note) {
        if (sp.getBoolean(KEY_SEEDED, false)) return;
        add(pwd, note);
        sp.edit().putBoolean(KEY_SEEDED, true).apply();
    }

    public synchronized int shareMode() {
        return sp.getInt(KEY_SHARE_MODE, SHARE_ASK);
    }

    public synchronized String sharePassword() {
        return sp.getString(KEY_SHARE_PWD, "");
    }

    /** mode: SHARE_ASK / SHARE_PLAIN / SHARE_ENCRYPT */
    public synchronized void setShareMode(int mode, String pwd) {
        SharedPreferences.Editor e = sp.edit().putInt(KEY_SHARE_MODE, mode);
        if (mode == SHARE_ENCRYPT) e.putString(KEY_SHARE_PWD, pwd == null ? "" : pwd);
        else e.remove(KEY_SHARE_PWD);
        e.apply();
    }

    public synchronized void clearShareMode() {
        sp.edit().remove(KEY_SHARE_MODE).remove(KEY_SHARE_PWD).apply();
    }
}