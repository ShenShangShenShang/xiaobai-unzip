package com.shenshang.lvxia;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 密码本：本地保存常用密码，解压时按顺序自动轮询。
 * 桌面版免费工具只能存一条密码，这里是多条 —— 手机版保留这个核心卖点。
 */
public class PasswordBook {

    private static final String PREF = "lvxia_pwd";
    private static final String KEY = "list";

    public static class Item {
        public String pwd;
        public String note;
        Item(String p, String n) { pwd = p; note = n; }
    }

    private final SharedPreferences sp;

    public PasswordBook(Context ctx) {
        sp = ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public synchronized List<Item> load() {
        List<Item> out = new ArrayList<>();
        String raw = sp.getString(KEY, "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                out.add(new Item(o.optString("p", ""), o.optString("n", "")));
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
                arr.put(o);
            } catch (Exception ignored) { }
        }
        sp.edit().putString(KEY, arr.toString()).apply();
    }

    /** 最近用过的排前面 */
    public synchronized void add(String pwd, String note) {
        if (pwd == null || pwd.isEmpty()) return;
        List<Item> items = load();
        for (int i = items.size() - 1; i >= 0; i--) {
            if (items.get(i).pwd.equals(pwd)) items.remove(i);
        }
        items.add(0, new Item(pwd, note));
        save(items);
    }

    public synchronized void remove(int index) {
        List<Item> items = load();
        if (index >= 0 && index < items.size()) {
            items.remove(index);
            save(items);
        }
    }

    public synchronized void clear() {
        save(new ArrayList<>());
    }

    /** 去重后的密码序列，供引擎轮询 */
    public synchronized List<String> ordered() {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (Item it : load()) {
            if (it.pwd != null && !it.pwd.isEmpty()) set.add(it.pwd);
        }
        return new ArrayList<>(set);
    }

    public synchronized void hit(String pwd) {
        add(pwd, "");
    }
}
