package com.shenshang.lvxia;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * 输出记录：解压/压缩产生的文件和文件夹。
 *
 * 解压/压缩产物只记路径和时间，不复制文件；外部「用小白打开」的文件会复制到
 * 应用自己的 inbox，避免原 content:// 失效。删除记录不会动文件；要删本地文件时
 * 必须再走一次确认，并且只能删输出根目录/inbox 内的路径。
 */
public final class OutputHistory {

    private static final String PREF = "lvxia_out_history";
    private static final String KEY = "list";
    private static final String KEY_SYNCED = "sync_once_v1";
    private static final int MAX = 200;

    public static final String KIND_EXTRACT = "解压";
    public static final String KIND_COMPRESS = "压缩";
    public static final String KIND_IMPORT = "导入";

    public static class Record {
        public String id = "";
        public String kind = KIND_EXTRACT;
        public String title = "";
        public String path = "";
        public boolean dir;
        public long bytes;
        public long time;
        public List<String> paths = new ArrayList<>();

        public String displayTitle() {
            if (title != null && !title.isEmpty()) return title;
            if (path == null || path.isEmpty()) return "未命名";
            File f = new File(path);
            return f.getName();
        }

        public boolean missing() {
            for (String p : paths) {
                if (p != null && !p.isEmpty() && new File(p).exists()) return false;
            }
            return true;
        }
    }

    private final SharedPreferences sp;

    public OutputHistory(Context ctx) {
        sp = ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public synchronized List<Record> load() {
        List<Record> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(sp.getString(KEY, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Record r = new Record();
                r.id = o.optString("id", "");
                r.kind = o.optString("kind", KIND_EXTRACT);
                r.title = o.optString("title", "");
                r.path = o.optString("path", "");
                r.dir = o.optBoolean("dir", false);
                r.bytes = o.optLong("bytes", 0);
                r.time = o.optLong("time", 0);
                JSONArray ps = o.optJSONArray("paths");
                if (ps != null) {
                    for (int j = 0; j < ps.length(); j++) {
                        String p = ps.optString(j, "");
                        if (!p.isEmpty()) r.paths.add(p);
                    }
                }
                if (r.paths.isEmpty() && !r.path.isEmpty()) r.paths.add(r.path);
                if (r.id.isEmpty()) r.id = idFor(r.path);
                out.add(r);
            }
        } catch (Exception ignored) { }
        Collections.sort(out, (a, b) -> Long.compare(b.time, a.time));
        return out;
    }

    public synchronized void save(List<Record> items) {
        JSONArray arr = new JSONArray();
        if (items != null) {
            for (Record r : items) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", r.id);
                    o.put("kind", r.kind);
                    o.put("title", r.title);
                    o.put("path", r.path);
                    o.put("dir", r.dir);
                    o.put("bytes", r.bytes);
                    o.put("time", r.time);
                    JSONArray ps = new JSONArray();
                    for (String p : r.paths) ps.put(p);
                    o.put("paths", ps);
                    arr.put(o);
                } catch (Exception ignored) { }
            }
        }
        sp.edit().putString(KEY, arr.toString()).apply();
    }

    public synchronized void add(Record r) {
        if (r == null) return;
        if (r.id == null || r.id.isEmpty()) r.id = UUID.randomUUID().toString();
        if (r.time <= 0) r.time = System.currentTimeMillis();
        if (r.paths.isEmpty() && r.path != null && !r.path.isEmpty()) r.paths.add(r.path);
        List<Record> items = load();
        // 同一条路径重复记录时，新记录覆盖旧记录，避免列表里出现两份
        for (int i = items.size() - 1; i >= 0; i--) {
            if (samePaths(items.get(i), r)) items.remove(i);
        }
        items.add(0, r);
        if (items.size() > MAX) items = new ArrayList<>(items.subList(0, MAX));
        save(items);
    }

    public synchronized void remove(String id) {
        if (id == null) return;
        List<Record> items = load();
        for (int i = items.size() - 1; i >= 0; i--) {
            if (id.equals(items.get(i).id)) items.remove(i);
        }
        save(items);
    }

    public synchronized Record find(String id) {
        for (Record r : load()) if (id.equals(r.id)) return r;
        return null;
    }

    public synchronized void clear() {
        save(new ArrayList<>());
    }

    /** 首次打开时把输出目录里已经存在的产物补进历史，免得升级后看不到旧文件。 */
    public synchronized void syncFrom(File root) {
        if (sp.getBoolean(KEY_SYNCED, false)) return;
        if (root == null || !root.isDirectory()) return;
        List<Record> items = load();
        File[] kids = root.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (f.isDirectory()) {
                Record r = new Record();
                r.id = "disk:" + f.getAbsolutePath();
                r.kind = KIND_EXTRACT;
                r.title = f.getName();
                r.path = f.getAbsolutePath();
                r.dir = true;
                r.bytes = 0;
                r.time = f.lastModified();
                r.paths.add(r.path);
                if (!containsPath(items, r.path)) items.add(0, r);
            } else if (Util.looksArchive(f.getName()) || Util.isVolumePart(f.getName())) {
                List<File> group = groupVolumes(f);
                if (group.isEmpty()) group.add(f);
                Record r = new Record();
                r.id = "disk:" + group.get(0).getAbsolutePath();
                r.kind = KIND_COMPRESS;
                r.title = group.get(0).getName();
                r.path = group.get(0).getAbsolutePath();
                r.dir = false;
                r.bytes = 0;
                r.time = group.get(0).lastModified();
                for (File g : group) {
                    r.bytes += g.length();
                    r.paths.add(g.getAbsolutePath());
                }
                if (!containsPath(items, r.path)) items.add(0, r);
            }
        }
        Collections.sort(items, (a, b) -> Long.compare(b.time, a.time));
        if (items.size() > MAX) items = new ArrayList<>(items.subList(0, MAX));
        save(items);
        sp.edit().putBoolean(KEY_SYNCED, true).apply();
    }

    public static Record extract(String archiveName, List<File> outputs, long bytes) {
        Record r = new Record();
        r.kind = KIND_EXTRACT;
        List<File> use = outputs == null ? new ArrayList<>() : outputs;
        if (use.isEmpty()) return null;
        r.title = use.size() == 1 ? use.get(0).getName() : use.get(0).getName() + "等" + use.size() + "项";
        r.dir = use.size() == 1 && use.get(0).isDirectory();
        r.path = use.get(0).getAbsolutePath();
        r.bytes = bytes;
        r.time = System.currentTimeMillis();
        for (File f : use) if (f != null) r.paths.add(f.getAbsolutePath());
        return r;
    }

    public static Record compress(String base, List<File> files, long bytes) {
        if (files == null || files.isEmpty()) return null;
        Record r = new Record();
        r.kind = KIND_COMPRESS;
        r.title = base == null || base.isEmpty() ? files.get(0).getName() : base;
        r.path = files.get(0).getAbsolutePath();
        r.dir = false;
        r.bytes = bytes;
        r.time = System.currentTimeMillis();
        for (File f : files) if (f != null) r.paths.add(f.getAbsolutePath());
        return r;
    }

    /** 从别的 App「用小白打开」进来的文件，复制到应用自己的 inbox 后记一条。 */
    public static Record imported(File copy, String originalName, long bytes) {
        if (copy == null || !copy.exists()) return null;
        Record r = new Record();
        r.kind = KIND_IMPORT;
        r.title = originalName == null || originalName.isEmpty() ? copy.getName() : originalName;
        r.path = copy.getAbsolutePath();
        r.dir = false;
        r.bytes = bytes > 0 ? bytes : copy.length();
        r.time = System.currentTimeMillis();
        r.paths.add(r.path);
        return r;
    }

    /** 加密分享命名：原名_日期_密码_[神殇(拼音)NB]；普通分享：原名_日期_分享 */
    public static String shareName(String base, boolean encrypt, String date) {
        String b = base == null ? "" : base.replaceAll("[\\\\/:*?\"<>|]", "_");
        b = b.replace("[", "").replace("]", "").replace("\n", " ").trim();
        if (b.length() > 48) b = b.substring(0, 48);
        if (b.isEmpty()) b = "分享";
        if (encrypt) return b + "_" + date + "_密码_[神殇(拼音)NB]";
        return b + "_" + date + "_分享";
    }

    /** 只允许删输出根目录内的东西，且不允许直接删根目录本身。 */
    public static boolean canDelete(File root, File target) {
        if (root == null || target == null) return false;
        try {
            String rootPath = root.getCanonicalPath();
            String path = target.getCanonicalPath();
            return path.startsWith(rootPath + File.separator);
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean samePaths(Record a, Record b) {
        for (String p : a.paths) for (String q : b.paths) if (p.equals(q)) return true;
        return false;
    }

    private static boolean containsPath(List<Record> items, String path) {
        for (Record r : items) for (String p : r.paths) if (p.equals(path)) return true;
        return false;
    }

    private static String idFor(String path) {
        return "path:" + (path == null ? "" : Integer.toHexString(path.hashCode()));
    }

    private static List<File> groupVolumes(File first) {
        List<File> out = new ArrayList<>();
        String name = first.getName().toLowerCase();
        if (!name.matches(".*\\.\\d{3}$")) {
            out.add(first);
            return out;
        }
        String p = first.getAbsolutePath();
        String base = p.substring(0, p.length() - 3);
        for (int i = 1; i <= 999; i++) {
            File f = new File(String.format(java.util.Locale.US, "%s%03d", base, i));
            if (!f.isFile()) break;
            out.add(f);
        }
        if (out.isEmpty()) out.add(first);
        return out;
    }
}
