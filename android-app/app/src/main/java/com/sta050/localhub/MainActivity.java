package com.sta050.localhub;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * LocalHub Android shell: remembers several server addresses (home LAN,
 * Tailscale, DDNS...), probes them in order, connects to the first one
 * that answers, and shows the web UI full-screen. Also receives Android
 * share intents and uploads them to the current server.
 */
public class MainActivity extends Activity {

    private static class Server {
        String name;
        String url; // no trailing slash, e.g. http://192.168.1.10:5217
        Server(String n, String u) { name = n; url = u; }
    }

    private final ExecutorService io = Executors.newCachedThreadPool();
    private final List<Server> servers = new ArrayList<>();
    private int currentIndex = -1;
    private WebView web;
    private TextView titleView;
    private ProgressBar progress;
    private ValueCallback<Uri[]> fileCallback;
    private static final int REQ_FILE = 1001;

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

    private static String normalizeUrl(String raw) {
        String u = raw.trim();
        if (u.isEmpty()) return u;
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://" + u;
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    // ---------- lifecycle ----------
    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        loadServers();
        buildUi();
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
                || Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            handleShare(intent);
        }
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0xFF1F2937);
        bar.setPadding(dp(12), dp(6), dp(8), dp(6));

        titleView = new TextView(this);
        titleView.setText("LocalHub");
        titleView.setTextColor(0xFFFFFFFF);
        titleView.setTextSize(16);
        titleView.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bar.addView(titleView);

        Button switchBtn = new Button(this);
        switchBtn.setText("切换地址");
        switchBtn.setOnClickListener(v -> showServerPicker());
        bar.addView(switchBtn);
        root.addView(bar);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setVisibility(View.GONE);
        root.addView(progress);

        web = new WebView(this);
        web.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError err) {
                if (req.isForMainFrame()) {
                    toast("连接失败：" + err.getDescription());
                    showServerPicker();
                }
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int p) {
                progress.setVisibility(p >= 100 ? View.GONE : View.VISIBLE);
                progress.setProgress(p);
            }
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb,
                                             FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                Intent i = params.createIntent();
                i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    startActivityForResult(i, REQ_FILE);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });
        web.setDownloadListener((url, ua, disposition, mime, len) -> {
            try {
                DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
                String cookie = CookieManager.getInstance().getCookie(url);
                if (cookie != null) r.addRequestHeader("Cookie", cookie);
                r.setMimeType(mime);
                r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,
                        URLUtil.guessFileName(url, disposition, mime));
                ((DownloadManager) getSystemService(DOWNLOAD_SERVICE)).enqueue(r);
                toast("开始下载");
            } catch (Exception e) {
                toast("下载失败：" + e.getMessage());
            }
        });
        root.addView(web);
        setContentView(root);
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }
    private void toast(String s) { runOnUiThread(() -> Toast.makeText(this, s, Toast.LENGTH_LONG).show()); }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req == REQ_FILE && fileCallback != null) {
            Uri[] uris = null;
            if (result == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    uris = new Uri[n];
                    for (int i = 0; i < n; i++) uris[i] = data.getClipData().getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    uris = new Uri[]{data.getData()};
                }
            }
            fileCallback.onReceiveValue(uris);
            fileCallback = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    // ---------- connecting ----------
    private boolean probe(Server s) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(s.url + "/api/auth/status").openConnection();
            c.setConnectTimeout(2500);
            c.setReadTimeout(2500);
            c.setRequestMethod("GET");
            int code = c.getResponseCode();
            c.disconnect();
            return code == 200;
        } catch (Exception e) {
            return false;
        }
    }

    /** Try last-used first, then the rest in saved order. */
    private void connectAuto() {
        if (servers.isEmpty()) {
            showManageDialog(true);
            return;
        }
        titleView.setText("LocalHub · 连接中…");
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
                titleView.setText("LocalHub · 都连不上");
                toast("保存的地址都连不上，检查 NAS 是否开机、Tailscale 是否连接");
                showServerPicker();
            });
        });
    }

    private void connectTo(int idx) {
        currentIndex = idx;
        prefs().edit().putInt("lastIndex", idx).apply();
        Server s = servers.get(idx);
        titleView.setText("LocalHub · " + s.name);
        web.loadUrl(s.url + "/");
    }

    private void showServerPicker() {
        if (servers.isEmpty()) { showManageDialog(true); return; }
        String[] labels = new String[servers.size() + 1];
        for (int i = 0; i < servers.size(); i++) {
            Server s = servers.get(i);
            labels[i] = (i == currentIndex ? "● " : "○ ") + s.name + "\n" + s.url;
        }
        labels[servers.size()] = "⚙ 管理地址（添加 / 修改 / 删除）";
        new AlertDialog.Builder(this)
                .setTitle("选择服务器地址")
                .setItems(labels, (d, which) -> {
                    if (which == servers.size()) showManageDialog(false);
                    else connectTo(which);
                })
                .setNeutralButton("自动重连", (d, w) -> connectAuto())
                .show();
    }

    private void showManageDialog(boolean firstRun) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(16), dp(8), dp(16), dp(8));
        TextView hint = new TextView(this);
        hint.setText(firstRun
                ? "先添加你的 LocalHub 地址，可以加多个，例如：\n家里局域网  http://192.168.1.10:5217\nTailscale  http://100.101.102.103:5217\n打开 App 时会自动挑能连上的那个。"
                : "点地址可修改，长按删除。打开 App 时按顺序自动挑能连上的。");
        layout.addView(hint);
        ListView list = new ListView(this);
        List<String> rows = new ArrayList<>();
        for (Server s : servers) rows.add(s.name + "\n" + s.url);
        list.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, rows));
        list.setOnItemClickListener((p, v, pos, id) -> editServer(pos));
        list.setOnItemLongClickListener((p, v, pos, id) -> {
            new AlertDialog.Builder(this)
                    .setMessage("删除「" + servers.get(pos).name + "」？")
                    .setPositiveButton("删除", (d, w) -> {
                        servers.remove(pos);
                        saveServers();
                        showManageDialog(false);
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return true;
        });
        layout.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(220)));
        new AlertDialog.Builder(this)
                .setTitle("服务器地址")
                .setView(layout)
                .setPositiveButton("＋ 添加地址", (d, w) -> editServer(-1))
                .setNegativeButton(firstRun ? null : "关闭", null)
                .setCancelable(!firstRun || !servers.isEmpty())
                .show();
    }

    private void editServer(int pos) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(16), dp(8), dp(16), dp(8));
        EditText nameEt = new EditText(this);
        nameEt.setHint("名称，如：家里局域网 / Tailscale");
        EditText urlEt = new EditText(this);
        urlEt.setHint("地址，如：192.168.1.10:5217");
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
                    io.execute(() -> {
                        boolean ok = probe(new Server(n2, u2));
                        toast(ok ? "已保存，连接正常" : "已保存，但现在连不上（可能不在家或 Tailscale 没开）");
                    });
                    if (currentIndex < 0) connectAuto();
                    else showManageDialog(false);
                })
                .setNegativeButton("取消", (d, w) -> showManageDialog(false))
                .show();
    }

    // ---------- share intent ----------
    private void handleShare(Intent intent) {
        if (servers.isEmpty()) {
            toast("先在 App 里添加服务器地址，再分享");
            showManageDialog(true);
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
        titleView.setText("LocalHub · 正在发送…");
        io.execute(() -> {
            Server target = pickReachable();
            if (target == null) {
                toast("保存的地址都连不上，发送失败");
                runOnUiThread(this::showServerPicker);
                return;
            }
            int ok = 0, fail = 0;
            String cookie = CookieManager.getInstance().getCookie(target.url);
            if (!uris.isEmpty()) {
                for (Uri u : uris) {
                    try { uploadUri(target, u, cookie); ok++; }
                    catch (Exception e) { fail++; }
                }
            } else if (text != null && !text.trim().isEmpty()) {
                try { postClip(target, text.trim(), cookie); ok++; }
                catch (Exception e) { fail++; }
            }
            final int okF = ok, failF = fail;
            runOnUiThread(() -> {
                toast(failF == 0 ? "已发送到「" + target.name + "」"
                        : "发送完成：成功 " + okF + "，失败 " + failF
                        + "（失败可能是没登录，先在 App 里登录一次）");
                connectTo(servers.indexOf(target));
            });
        });
    }

    private Server pickReachable() {
        int last = prefs().getInt("lastIndex", 0);
        List<Integer> order = new ArrayList<>();
        if (last >= 0 && last < servers.size()) order.add(last);
        for (int i = 0; i < servers.size(); i++) if (!order.contains(i)) order.add(i);
        for (int idx : order) if (probe(servers.get(idx))) return servers.get(idx);
        return null;
    }

    private void uploadUri(Server s, Uri uri, String cookie) throws Exception {
        String name = "shared-file";
        long size = -1;
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int si = c.getColumnIndex(OpenableColumns.SIZE);
                if (ni >= 0 && c.getString(ni) != null) name = c.getString(ni);
                if (si >= 0 && !c.isNull(si)) size = c.getLong(si);
            }
        }
        String url = s.url + "/api/files/upload?name=" + URLEncoder.encode(name, "UTF-8")
                + (size > 0 ? "&size=" + size : "");
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(0);
        if (cookie != null) conn.setRequestProperty("Cookie", cookie);
        String mime = getContentResolver().getType(uri);
        conn.setRequestProperty("Content-Type", mime != null ? mime : "application/octet-stream");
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
        if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
    }

    private void postClip(Server s, String text, String cookie) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(s.url + "/api/clips").openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(10000);
        if (cookie != null) conn.setRequestProperty("Cookie", cookie);
        conn.setRequestProperty("Content-Type", "application/json");
        String body = new JSONObject().put("content", text).toString();
        try (OutputStream out = conn.getOutputStream()) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        conn.disconnect();
        if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
    }
}
