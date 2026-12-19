package com.sta050.localhub;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * LocalHub native Android client. Real native UI (no WebView):
 * files / clips / images / servers, talking to the LocalHub REST API.
 * Remembers several server addresses (home LAN, Tailscale, DDNS) and
 * auto-connects to the first one that answers.
 */
public class MainActivity extends Activity {

    // ---------- palette ----------
    static final int BG = 0xFFF4F6F8, CARD = 0xFFFFFFFF, PRIMARY = 0xFF2563EB,
            TEXT = 0xFF111827, MUTED = 0xFF6B7280, LINE = 0xFFE5E7EB, DANGER = 0xFFDC2626;

    static class Server {
        String name, url;
        Server(String n, String u) { name = n; url = u; }
    }

    private final ExecutorService io = Executors.newCachedThreadPool();
    private final List<Server> servers = new ArrayList<>();
    private int currentIndex = -1;
    private int tab = 0; // 0 files 1 clips 2 images 3 mine
    private FrameLayout content;
    private TextView serverChip;
    private final Button[] navBtns = new Button[4];
    private ProgressBar progress;
    private final Map<String, Bitmap> thumbCache = new HashMap<>();
    private static final int REQ_FILE = 1001, REQ_IMAGE = 1002;

    // ---------- storage ----------
    private SharedPreferences prefs() { return getSharedPreferences("localhub", MODE_PRIVATE); }

    private void loadServers() {
        servers.clear();
        try {
            JSONArray arr = new JSONArray(prefs().getString("servers", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                servers.add(new Server(o.getString("name"), o.getString("url")));
            }
        } catch (Exception ignored) {}
    }

    private void saveServers() {
        try {
            JSONArray arr = new JSONArray();
            for (Server s : servers) arr.put(new JSONObject().put("name", s.name).put("url", s.url));
            prefs().edit().putString("servers", arr.toString()).apply();
        } catch (Exception ignored) {}
    }

    private Server cur() { return currentIndex >= 0 && currentIndex < servers.size() ? servers.get(currentIndex) : null; }
    private String cookie() { Server s = cur(); return s == null ? null : prefs().getString("cookie:" + s.url, null); }

    private static String normalizeUrl(String raw) {
        String u = raw.trim();
        if (u.isEmpty()) return u;
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://" + u;
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    // ---------- tiny UI helpers ----------
    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }
    private void toast(String s) { runOnUiThread(() -> Toast.makeText(this, s, Toast.LENGTH_LONG).show()); }

    private GradientDrawable round(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private TextView tv(String s, int size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button btn(String s, boolean primary) {
        Button b = new Button(this);
        b.setText(s);
        b.setTextSize(14);
        b.setAllCaps(false);
        b.setTextColor(primary ? Color.WHITE : PRIMARY);
        b.setBackground(round(primary ? PRIMARY : 0xFFEAF0FE, 10));
        b.setPadding(dp(14), dp(6), dp(14), dp(6));
        return b;
    }

    private LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(round(CARD, 14));
        l.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(12), dp(6), dp(12), dp(6));
        l.setLayoutParams(lp);
        return l;
    }

    private void setContent(View v) {
        content.removeAllViews();
        content.addView(v, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private View emptyView(String msg) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER);
        l.addView(tv(msg, 15, MUTED, false));
        return l;
    }

    private View loadingView() {
        LinearLayout l = new LinearLayout(this);
        l.setGravity(Gravity.CENTER);
        l.addView(new ProgressBar(this));
        return l;
    }

    // ---------- lifecycle ----------
    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        loadServers();
        buildShell();
        Intent intent = getIntent();
        if (intent != null && (Intent.ACTION_SEND.equals(intent.getAction())
                || Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction()))) {
            handleShare(intent);
        } else {
            connectAuto();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (Intent.ACTION_SEND.equals(intent.getAction())
                || Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) handleShare(intent);
    }

    private void buildShell() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(CARD);
        bar.setPadding(dp(16), dp(10), dp(12), dp(10));
        TextView title = tv("LocalHub", 20, TEXT, true);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bar.addView(title);
        serverChip = tv("未连接", 13, PRIMARY, true);
        serverChip.setBackground(round(0xFFEAF0FE, 16));
        serverChip.setPadding(dp(12), dp(6), dp(12), dp(6));
        serverChip.setOnClickListener(v -> showServerPicker());
        bar.addView(serverChip);
        root.addView(bar);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setVisibility(View.GONE);
        root.addView(progress);

        content = new FrameLayout(this);
        content.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(content);

        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setBackgroundColor(CARD);
        nav.setPadding(dp(8), dp(6), dp(8), dp(10));
        String[] labels = {"文件", "剪贴板", "图床", "我的"};
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            Button b = new Button(this);
            b.setText(labels[i]);
            b.setTextSize(15);
            b.setAllCaps(false);
            b.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            b.setOnClickListener(v -> { tab = idx; renderTab(); });
            navBtns[i] = b;
            nav.addView(b);
        }
        root.addView(nav);
        setContentView(root);
        renderNav();
    }

    private void renderNav() {
        for (int i = 0; i < 4; i++) {
            navBtns[i].setTextColor(i == tab ? PRIMARY : MUTED);
            navBtns[i].setTypeface(i == tab ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            navBtns[i].setBackground(round(i == tab ? 0xFFEAF0FE : CARD, 12));
        }
    }

    private void renderTab() {
        renderNav();
        if (cur() == null) { showMine(); return; }
        switch (tab) {
            case 0: showFiles(""); break;
            case 1: showClips(""); break;
            case 2: showImages(); break;
            default: showMine(); break;
        }
    }

    // ---------- HTTP ----------
    static class Resp {
        int code; String body; String setCookie;
        Resp(int c, String b, String sc) { code = c; body = b; setCookie = sc; }
    }

    private Resp http(String method, String path, String jsonBody) throws Exception {
        Server s = cur();
        if (s == null) throw new Exception("未连接服务器");
        HttpURLConnection c = (HttpURLConnection) new URL(s.url + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(6000);
        c.setReadTimeout(20000);
        String ck = cookie();
        if (ck != null) c.setRequestProperty("Cookie", ck);
        if (jsonBody != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream out = c.getOutputStream()) {
                out.write(jsonBody.getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = c.getResponseCode();
        String setCookie = c.getHeaderField("Set-Cookie");
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String body = "";
        if (in != null) {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
            }
            body = sb.toString();
        }
        c.disconnect();
        if (setCookie != null && setCookie.contains("=")) {
            String pair = setCookie.split(";")[0];
            prefs().edit().putString("cookie:" + s.url, pair).apply();
        }
        return new Resp(code, body, setCookie);
    }

    private JSONArray fetchItems(String path) throws Exception {
        Resp r = http("GET", path, null);
        if (r.code == 401) { runOnUiThread(this::showLogin); throw new Exception("需要登录"); }
        if (r.code != 200) throw new Exception("HTTP " + r.code);
        return new JSONObject(r.body).getJSONArray("items");
    }

    private boolean probe(Server s) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(s.url + "/api/auth/status").openConnection();
            c.setConnectTimeout(2500);
            c.setReadTimeout(2500);
            int code = c.getResponseCode();
            c.disconnect();
            return code == 200;
        } catch (Exception e) { return false; }
    }

    private void connectAuto() {
        if (servers.isEmpty()) { tab = 3; renderNav(); showMine(); return; }
        serverChip.setText("连接中…");
        setContent(loadingView());
        io.execute(() -> {
            int last = prefs().getInt("lastIndex", 0);
            List<Integer> order = new ArrayList<>();
            if (last >= 0 && last < servers.size()) order.add(last);
            for (int i = 0; i < servers.size(); i++) if (!order.contains(i)) order.add(i);
            for (int idx : order) {
                if (probe(servers.get(idx))) {
                    runOnUiThread(() -> connectTo(idx));
                    return;
                }
            }
            runOnUiThread(() -> {
                serverChip.setText("未连接");
                setContent(emptyView("保存的地址都连不上\n检查 NAS 是否开机、Tailscale 是否连接"));
            });
        });
    }

    private void connectTo(int idx) {
        currentIndex = idx;
        prefs().edit().putInt("lastIndex", idx).apply();
        serverChip.setText(servers.get(idx).name + " ▾");
        renderTab();
    }

    private void showLogin() {
        EditText et = new EditText(this);
        et.setHint("访问口令");
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        new AlertDialog.Builder(this)
                .setTitle("需要登录 · " + (cur() == null ? "" : cur().name))
                .setView(et)
                .setPositiveButton("登录", (d, w) -> {
                    String pw = et.getText().toString();
                    io.execute(() -> {
                        try {
                            Resp r = http("POST", "/api/auth/login",
                                    new JSONObject().put("password", pw).toString());
                            if (r.code == 200) { toast("登录成功"); runOnUiThread(this::renderTab); }
                            else toast("口令不对或尝试太多次");
                        } catch (Exception e) { toast("登录失败：" + e.getMessage()); }
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------- formatting ----------
    private static String fmtSize(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(Locale.US, "%.1f KB", n / 1024.0);
        if (n < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", n / 1048576.0);
        return String.format(Locale.US, "%.2f GB", n / 1073741824.0);
    }

    private static String fmtTime(long ms) {
        return new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(new Date(ms));
    }

    private LinearLayout headerRow(String title, String actionLabel, Runnable action) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(12), dp(12), dp(4));
        TextView t = tv(title, 18, TEXT, true);
        t.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(t);
        if (actionLabel != null) {
            Button b = btn(actionLabel, true);
            b.setOnClickListener(v -> action.run());
            row.addView(b);
        }
        return row;
    }

    private EditText searchBox(String hint, java.util.function.Consumer<String> onSearch) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setSingleLine(true);
        et.setBackground(round(CARD, 12));
        et.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(12), dp(6), dp(12), dp(6));
        et.setLayoutParams(lp);
        et.setOnEditorActionListener((v, actionId, event) -> {
            onSearch.accept(et.getText().toString().trim());
            return true;
        });
        return et;
    }

    // ---------- files ----------
    private void showFiles(String query) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.addView(headerRow("文件快传", "＋ 上传", () -> pickFiles(REQ_FILE)));
        root.addView(searchBox("搜索文件，回车确认", this::showFiles));
        ListView list = new ListView(this);
        list.setDivider(null);
        list.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(list);
        setContent(root);
        io.execute(() -> {
            try {
                String path = "/api/files" + (query.isEmpty() ? "" :
                        "?search=" + URLEncoder.encode(query, "UTF-8"));
                JSONArray items = fetchItems(path);
                runOnUiThread(() -> {
                    if (items.length() == 0) { list.setAdapter(null); toast("还没有文件，点右上角上传"); }
                    list.setAdapter(new JsonAdapter(items, (item, parent) -> fileRow(item)));
                });
            } catch (Exception e) { toast("加载失败：" + e.getMessage()); }
        });
    }

    private View fileRow(JSONObject item) {
        LinearLayout c = card();
        String name = item.optString("name", "文件");
        TextView nameTv = tv(name, 16, TEXT, true);
        nameTv.setMaxLines(2);
        c.addView(nameTv);
        c.addView(tv(fmtSize(item.optLong("size")) + " · " + fmtTime(item.optLong("created_at"))
                + (item.optString("device").isEmpty() ? "" : " · " + item.optString("device")), 13, MUTED, false));
        LinearLayout ops = new LinearLayout(this);
        ops.setOrientation(LinearLayout.HORIZONTAL);
        ops.setPadding(0, dp(8), 0, 0);
        Button dl = btn("下载", true);
        dl.setOnClickListener(v -> downloadFile(item));
        Button share = btn("分享", false);
        share.setOnClickListener(v -> createShare("file", item.optLong("id"), name));
        Button del = btn("删除", false);
        del.setTextColor(DANGER);
        del.setOnClickListener(v -> confirmDelete("删除文件「" + name + "」？",
                "/api/files/" + item.optLong("id"), () -> showFiles("")));
        ops.addView(dl); ops.addView(spacer()); ops.addView(share); ops.addView(spacer()); ops.addView(del);
        c.addView(ops);
        return c;
    }

    private View spacer() {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(8), 1));
        return v;
    }

    private void downloadFile(JSONObject item) {
        try {
            String url = cur().url + "/api/files/" + item.optLong("id") + "/download";
            DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
            String ck = cookie();
            if (ck != null) r.addRequestHeader("Cookie", ck);
            r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,
                    item.optString("name", "download"));
            ((DownloadManager) getSystemService(DOWNLOAD_SERVICE)).enqueue(r);
            toast("开始下载到「下载」目录");
        } catch (Exception e) { toast("下载失败：" + e.getMessage()); }
    }

    // ---------- clips ----------
    private void showClips(String query) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.addView(headerRow("剪贴板", "＋ 新建", this::newClip));
        root.addView(searchBox("搜索文本，回车确认", this::showClips));
        ListView list = new ListView(this);
        list.setDivider(null);
        list.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(list);
        setContent(root);
        io.execute(() -> {
            try {
                String path = "/api/clips" + (query.isEmpty() ? "" :
                        "?search=" + URLEncoder.encode(query, "UTF-8"));
                JSONArray items = fetchItems(path);
                runOnUiThread(() -> list.setAdapter(new JsonAdapter(items, (item, parent) -> clipRow(item))));
            } catch (Exception e) { toast("加载失败：" + e.getMessage()); }
        });
    }

    private View clipRow(JSONObject item) {
        LinearLayout c = card();
        String content = item.optString("content", "");
        TextView body = tv(content, 15, TEXT, false);
        body.setMaxLines(6);
        c.addView(body);
        String meta = fmtTime(item.optLong("created_at"));
        if (item.optBoolean("pinned")) meta = "📌 " + meta;
        if (item.optBoolean("favorite")) meta = "★ " + meta;
        c.addView(tv(meta, 13, MUTED, false));
        LinearLayout ops = new LinearLayout(this);
        ops.setOrientation(LinearLayout.HORIZONTAL);
        ops.setPadding(0, dp(8), 0, 0);
        Button copy = btn("复制", true);
        copy.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("LocalHub", content));
            toast("已复制");
        });
        Button share = btn("分享", false);
        share.setOnClickListener(v -> createShare("clip", item.optLong("id"), "文本"));
        Button del = btn("删除", false);
        del.setTextColor(DANGER);
        del.setOnClickListener(v -> confirmDelete("删除这条文本？",
                "/api/clips/" + item.optLong("id"), () -> showClips("")));
        ops.addView(copy); ops.addView(spacer()); ops.addView(share); ops.addView(spacer()); ops.addView(del);
        c.addView(ops);
        c.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setMessage(content)
                .setPositiveButton("复制", (d, w) -> copy.performClick())
                .setNegativeButton("关闭", null)
                .show());
        return c;
    }

    private void newClip() {
        EditText et = new EditText(this);
        et.setHint("输入或粘贴文本");
        et.setMinLines(4);
        et.setGravity(Gravity.TOP);
        new AlertDialog.Builder(this)
                .setTitle("新建剪贴板文本")
                .setView(et)
                .setPositiveButton("发送", (d, w) -> {
                    String text = et.getText().toString();
                    if (text.trim().isEmpty()) return;
                    io.execute(() -> {
                        try {
                            Resp r = http("POST", "/api/clips",
                                    new JSONObject().put("content", text).toString());
                            if (r.code == 201 || r.code == 200) {
                                toast("已发送");
                                runOnUiThread(() -> showClips(""));
                            } else if (r.code == 401) runOnUiThread(this::showLogin);
                            else toast("发送失败 HTTP " + r.code);
                        } catch (Exception e) { toast("发送失败：" + e.getMessage()); }
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------- images ----------
    private void showImages() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.addView(headerRow("图床", "＋ 上传图片", () -> pickFiles(REQ_IMAGE)));
        GridView grid = new GridView(this);
        grid.setNumColumns(3);
        grid.setHorizontalSpacing(dp(6));
        grid.setVerticalSpacing(dp(6));
        grid.setPadding(dp(12), dp(6), dp(12), dp(12));
        grid.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(grid);
        setContent(root);
        io.execute(() -> {
            try {
                JSONArray items = fetchItems("/api/images?limit=200");
                runOnUiThread(() -> grid.setAdapter(new JsonAdapter(items, (item, parent) -> imageCell(item))));
            } catch (Exception e) { toast("加载失败：" + e.getMessage()); }
        });
    }

    private View imageCell(JSONObject item) {
        FrameLayout cell = new FrameLayout(this);
        int size = (getResources().getDisplayMetrics().widthPixels - dp(36)) / 3;
        cell.setLayoutParams(new GridView.LayoutParams(size, size));
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setBackground(round(0xFFE5E7EB, 10));
        cell.addView(iv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        String token = item.optString("public_token", "");
        String path = item.optInt("has_thumb") == 1
                ? "/api/images/" + item.optLong("id") + "/thumb"
                : "/api/images/" + item.optLong("id") + "/raw?t=" + token;
        loadBitmap(path, iv);
        cell.setOnClickListener(v -> imageActions(item));
        return cell;
    }

    private void loadBitmap(String path, ImageView iv) {
        Bitmap cached = thumbCache.get(path);
        if (cached != null) { iv.setImageBitmap(cached); return; }
        io.execute(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(cur().url + path).openConnection();
                c.setConnectTimeout(6000);
                c.setReadTimeout(20000);
                String ck = cookie();
                if (ck != null) c.setRequestProperty("Cookie", ck);
                try (InputStream in = c.getInputStream()) {
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inSampleSize = 2;
                    Bitmap bmp = BitmapFactory.decodeStream(in, null, opts);
                    if (bmp != null) {
                        thumbCache.put(path, bmp);
                        runOnUiThread(() -> iv.setImageBitmap(bmp));
                    }
                }
                c.disconnect();
            } catch (Exception ignored) {}
        });
    }

    private void imageActions(JSONObject item) {
        String name = item.optString("name", "图片");
        String rawUrl = cur().url + "/api/images/" + item.optLong("id")
                + "/raw?t=" + item.optString("public_token", "");
        String[] ops = {"查看大图", "复制直链", "复制 Markdown", "创建分享链接", "删除"};
        new AlertDialog.Builder(this)
                .setTitle(name)
                .setItems(ops, (d, which) -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    switch (which) {
                        case 0:
                            ImageView big = new ImageView(this);
                            big.setAdjustViewBounds(true);
                            loadBitmap("/api/images/" + item.optLong("id") + "/raw?t="
                                    + item.optString("public_token", ""), big);
                            ScrollView sv = new ScrollView(this);
                            sv.addView(big);
                            new AlertDialog.Builder(this).setView(sv)
                                    .setPositiveButton("关闭", null).show();
                            break;
                        case 1:
                            cm.setPrimaryClip(ClipData.newPlainText("LocalHub", rawUrl));
                            toast("直链已复制");
                            break;
                        case 2:
                            cm.setPrimaryClip(ClipData.newPlainText("LocalHub",
                                    "![" + name + "](" + rawUrl + ")"));
                            toast("Markdown 已复制");
                            break;
                        case 3:
                            createShare("image", item.optLong("id"), name);
                            break;
                        case 4:
                            confirmDelete("删除图片「" + name + "」？",
                                    "/api/images/" + item.optLong("id"), this::showImages);
                            break;
                    }
                })
                .show();
    }

    // ---------- shared ops ----------
    private void confirmDelete(String msg, String path, Runnable after) {
        new AlertDialog.Builder(this)
                .setMessage(msg)
                .setPositiveButton("删除", (d, w) -> io.execute(() -> {
                    try {
                        Resp r = http("DELETE", path, null);
                        if (r.code == 200) { toast("已删除"); runOnUiThread(after); }
                        else toast("删除失败 HTTP " + r.code);
                    } catch (Exception e) { toast("删除失败：" + e.getMessage()); }
                }))
                .setNegativeButton("取消", null)
                .show();
    }

    private void createShare(String type, long id, String name) {
        String[] labels = {"7 天有效", "1 天有效", "1 小时有效", "永久有效", "阅后即焚"};
        String[] values = {"7d", "24h", "1h", "forever", "burn"};
        new AlertDialog.Builder(this)
                .setTitle("分享「" + name + "」")
                .setItems(labels, (d, which) -> io.execute(() -> {
                    try {
                        JSONObject body = new JSONObject()
                                .put("target_type", type)
                                .put("target_id", id);
                        if (values[which].equals("burn")) {
                            body.put("expiry", "forever").put("burn_after_read", true);
                        } else {
                            body.put("expiry", values[which]);
                        }
                        Resp r = http("POST", "/api/share", body.toString());
                        if (r.code == 201 || r.code == 200) {
                            String url = cur().url + new JSONObject(r.body).optString("url");
                            runOnUiThread(() -> {
                                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                                cm.setPrimaryClip(ClipData.newPlainText("LocalHub", url));
                                new AlertDialog.Builder(this)
                                        .setTitle("分享链接已复制")
                                        .setMessage(url)
                                        .setPositiveButton("好", null)
                                        .show();
                            });
                        } else toast("创建分享失败 HTTP " + r.code + " " + r.body);
                    } catch (Exception e) { toast("创建分享失败：" + e.getMessage()); }
                }))
                .show();
    }

    private interface RowFactory { View make(JSONObject item, ViewGroup parent); }

    private class JsonAdapter extends BaseAdapter {
        private final JSONArray items;
        private final RowFactory factory;
        JsonAdapter(JSONArray items, RowFactory factory) { this.items = items; this.factory = factory; }
        public int getCount() { return items.length(); }
        public Object getItem(int pos) { return items.optJSONObject(pos); }
        public long getItemId(int pos) { return pos; }
        public View getView(int pos, View convert, ViewGroup parent) {
            return factory.make(items.optJSONObject(pos), parent);
        }
    }

    // ---------- mine / servers ----------
    private void showMine() {
        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(0, dp(8), 0, dp(16));
        root.addView(headerRow("我的", null, null));

        LinearLayout status = card();
        status.addView(tv(cur() == null ? "未连接服务器" : "已连接：" + cur().name, 16, TEXT, true));
        if (cur() != null) status.addView(tv(cur().url, 13, MUTED, false));
        root.addView(status);

        root.addView(headerRow("服务器地址", "＋ 添加", () -> editServer(-1)));
        if (servers.isEmpty()) {
            LinearLayout hint = card();
            hint.addView(tv("先添加你的 LocalHub 地址，可以加多个，例如：\n家里局域网  192.168.1.103:5217\nTailscale  100.101.102.103:5217\n打开 App 时会自动挑能连上的那个。", 14, MUTED, false));
            root.addView(hint);
        }
        for (int i = 0; i < servers.size(); i++) {
            final int idx = i;
            Server s = servers.get(i);
            LinearLayout c = card();
            c.addView(tv((idx == currentIndex ? "● " : "○ ") + s.name, 16, TEXT, true));
            c.addView(tv(s.url, 13, MUTED, false));
            LinearLayout ops = new LinearLayout(this);
            ops.setOrientation(LinearLayout.HORIZONTAL);
            ops.setPadding(0, dp(8), 0, 0);
            Button connect = btn(idx == currentIndex ? "已连接" : "连接", idx != currentIndex);
            connect.setOnClickListener(v -> connectTo(idx));
            Button edit = btn("修改", false);
            edit.setOnClickListener(v -> editServer(idx));
            Button del = btn("删除", false);
            del.setTextColor(DANGER);
            del.setOnClickListener(v -> new AlertDialog.Builder(this)
                    .setMessage("删除地址「" + s.name + "」？")
                    .setPositiveButton("删除", (d, w) -> {
                        servers.remove(idx);
                        if (currentIndex == idx) currentIndex = -1;
                        saveServers();
                        showMine();
                    })
                    .setNegativeButton("取消", null)
                    .show());
            ops.addView(connect); ops.addView(spacer()); ops.addView(edit); ops.addView(spacer()); ops.addView(del);
            c.addView(ops);
            root.addView(c);
        }

        LinearLayout about = card();
        about.addView(tv("LocalHub 原生版", 15, TEXT, true));
        about.addView(tv("文件、剪贴板、图床都是原生界面。系统分享里选 LocalHub 可直接上传到当前服务器。", 13, MUTED, false));
        root.addView(about);

        sv.addView(root);
        setContent(sv);
    }

    private void showServerPicker() {
        if (servers.isEmpty()) { tab = 3; renderNav(); showMine(); return; }
        String[] labels = new String[servers.size() + 1];
        for (int i = 0; i < servers.size(); i++) {
            labels[i] = (i == currentIndex ? "● " : "○ ") + servers.get(i).name + "\n" + servers.get(i).url;
        }
        labels[servers.size()] = "⚙ 管理地址";
        new AlertDialog.Builder(this)
                .setTitle("选择服务器地址")
                .setItems(labels, (d, which) -> {
                    if (which == servers.size()) { tab = 3; renderNav(); showMine(); }
                    else connectTo(which);
                })
                .setNeutralButton("自动重连", (d, w) -> connectAuto())
                .show();
    }

    private void editServer(int pos) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(16), dp(8), dp(16), dp(8));
        EditText nameEt = new EditText(this);
        nameEt.setHint("名称，如：飞牛nas / Tailscale");
        EditText urlEt = new EditText(this);
        urlEt.setHint("地址，如：192.168.1.103:5217");
        if (pos >= 0) {
            nameEt.setText(servers.get(pos).name);
            urlEt.setText(servers.get(pos).url);
        }
        layout.addView(nameEt);
        layout.addView(urlEt);
        new AlertDialog.Builder(this)
                .setTitle(pos >= 0 ? "修改地址" : "添加地址")
                .setView(layout)
                .setPositiveButton("保存", (d, w) -> {
                    String name = nameEt.getText().toString().trim();
                    String url = normalizeUrl(urlEt.getText().toString());
                    if (url.isEmpty() || url.equals("http://")) { toast("地址不能为空"); return; }
                    if (name.isEmpty()) name = url;
                    if (pos >= 0) servers.set(pos, new Server(name, url));
                    else servers.add(new Server(name, url));
                    saveServers();
                    final String n2 = name, u2 = url;
                    io.execute(() -> toast(probe(new Server(n2, u2))
                            ? "已保存，连接正常" : "已保存，但现在连不上"));
                    if (currentIndex < 0) connectAuto();
                    else showMine();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------- upload ----------
    private void pickFiles(int req) {
        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
        i.setType(req == REQ_IMAGE ? "image/*" : "*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        try { startActivityForResult(Intent.createChooser(i, "选择文件"), req); }
        catch (Exception e) { toast("打不开文件选择器"); }
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (result != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++)
                uris.add(data.getClipData().getItemAt(i).getUri());
        } else if (data.getData() != null) uris.add(data.getData());
        if (!uris.isEmpty()) uploadUris(uris, req == REQ_IMAGE);
    }

    private void uploadUris(List<Uri> uris, boolean asImage) {
        if (cur() == null) { toast("先连接服务器"); return; }
        progress.setVisibility(View.VISIBLE);
        progress.setIndeterminate(true);
        io.execute(() -> {
            int ok = 0, fail = 0;
            for (Uri u : uris) {
                try { uploadOne(u, asImage); ok++; }
                catch (Exception e) { fail++; }
            }
            final int okF = ok, failF = fail;
            runOnUiThread(() -> {
                progress.setVisibility(View.GONE);
                toast(failF == 0 ? "上传完成 " + okF + " 个"
                        : "上传完成：成功 " + okF + "，失败 " + failF);
                renderTab();
            });
        });
    }

    private void uploadOne(Uri uri, boolean asImage) throws Exception {
        String name = "upload-file";
        long size = -1;
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int si = c.getColumnIndex(OpenableColumns.SIZE);
                if (ni >= 0 && c.getString(ni) != null) name = c.getString(ni);
                if (si >= 0 && !c.isNull(si)) size = c.getLong(si);
            }
        }
        String mime = getContentResolver().getType(uri);
        if (mime == null) mime = "application/octet-stream";
        boolean image = asImage && mime.startsWith("image/");
        String path = (image ? "/api/images/upload?name=" : "/api/files/upload?name=")
                + URLEncoder.encode(name, "UTF-8") + (size > 0 ? "&size=" + size : "");
        HttpURLConnection conn = (HttpURLConnection) new URL(cur().url + path).openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(0);
        String ck = cookie();
        if (ck != null) conn.setRequestProperty("Cookie", ck);
        conn.setRequestProperty("Content-Type", mime);
        if (size > 0) conn.setFixedLengthStreamingMode(size);
        else conn.setChunkedStreamingMode(0);
        try (InputStream in = getContentResolver().openInputStream(uri);
             OutputStream out = conn.getOutputStream()) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        int code = conn.getResponseCode();
        conn.disconnect();
        if (code == 401) { runOnUiThread(this::showLogin); throw new Exception("需要登录"); }
        if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
    }

    // ---------- share intent ----------
    private void handleShare(Intent intent) {
        if (servers.isEmpty()) {
            toast("先在 App 里添加服务器地址，再分享");
            tab = 3; renderNav(); showMine();
            return;
        }
        List<Uri> uris = new ArrayList<>();
        String text = intent.getStringExtra(Intent.EXTRA_TEXT);
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) uris.add(u);
        } else {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) uris.addAll(list);
        }
        serverChip.setText("发送中…");
        io.execute(() -> {
            int last = prefs().getInt("lastIndex", 0);
            List<Integer> order = new ArrayList<>();
            if (last >= 0 && last < servers.size()) order.add(last);
            for (int i = 0; i < servers.size(); i++) if (!order.contains(i)) order.add(i);
            int found = -1;
            for (int idx : order) if (probe(servers.get(idx))) { found = idx; break; }
            if (found < 0) {
                toast("保存的地址都连不上，发送失败");
                runOnUiThread(this::connectAuto);
                return;
            }
            currentIndex = found;
            try {
                if (!uris.isEmpty()) {
                    for (Uri u : uris) uploadOne(u, false);
                    toast("已发送到「" + cur().name + "」");
                } else if (text != null && !text.trim().isEmpty()) {
                    Resp r = http("POST", "/api/clips",
                            new JSONObject().put("content", text.trim()).toString());
                    if (r.code >= 300) throw new Exception("HTTP " + r.code);
                    toast("已发送到「" + cur().name + "」");
                }
            } catch (Exception e) {
                toast("发送失败：" + e.getMessage());
            }
            final int f = found;
            runOnUiThread(() -> connectTo(f));
        });
    }
}
