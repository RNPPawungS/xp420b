package com.rnppawungs.label;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Insets;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.Base64;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Shows the print page (index.html, shared with the website) and gives it the printer and shared files. */
@SuppressLint("MissingPermission")   // checked in connect() before any Bluetooth call
public class MainActivity extends Activity {
    // A host reserved by Google for app content: requests for it are answered below and never reach the network.
    private static final String HOST = "appassets.androidplatform.net";
    private static final int ASK_PERMISSION = 1, ASK_ENABLE = 2, ASK_FILE = 3;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Printer printer = new Printer(() -> js("rnpLost()"));
    private FrameLayout root;
    private WebView web;
    private SharedPreferences prefs;
    private ValueCallback<Uri[]> fileCallback;
    private int connectCall;          // the page's connect request being answered, 0 = none
    private boolean connectLast;
    private boolean pageReady;
    private Intent pendingShare;
    private volatile Uri shared;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})   // only our own page is ever loaded
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("printer", MODE_PRIVATE);
        root = new FrameLayout(this);
        web = new WebView(this);
        root.addView(web);
        root.setOnApplyWindowInsetsListener((v, in) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(i.left, i.top, i.right, i.bottom);
                return WindowInsets.CONSUMED;
            }
            return v.onApplyWindowInsets(in);
        });
        setContentView(root);
        colorBars();
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        web.setBackgroundColor(0);   // the page's color shows while it loads
        web.addJavascriptInterface(new Bridge(), "RNPApp");
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());
        if (state == null) pendingShare = getIntent();
        web.loadUrl("https://" + HOST + "/index.html");
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        colorBars();
    }

    /** The page's own background behind the system bars, with icons that show on it. */
    private void colorBars() {
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        int color = dark ? 0xFF1C190D : 0xFFFFD21F;
        root.setBackgroundColor(color);
        getWindow().setBackgroundDrawable(new ColorDrawable(color));
        getWindow().setStatusBarColor(color);       // these two only matter before Android 15
        getWindow().setNavigationBarColor(color);
        root.setSystemUiVisibility(dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        pendingShare = intent;
        deliverShare();
    }

    @Override
    protected void onDestroy() {
        worker.execute(printer::close);
        worker.shutdown();
        web.destroy();
        super.onDestroy();
    }

    private void js(String code) {
        runOnUiThread(() -> {
            if (!isDestroyed()) web.evaluateJavascript(code, null);
        });
    }

    private void reply(int id, boolean ok, String value) {
        js("rnpReply(" + id + "," + ok + "," + JSONObject.quote(value == null ? "" : value) + ")");
    }

    /* ---------- what the page can call ---------- */

    private final class Bridge {
        @JavascriptInterface
        public boolean hasPrinter() {
            return prefs.contains("address");
        }

        @JavascriptInterface
        public void ready() {
            runOnUiThread(() -> {
                pageReady = true;
                deliverShare();
            });
        }

        /** Answers later through rnpReply(id, ok, value). A failure without text means the user cancelled. */
        @JavascriptInterface
        public void call(int id, String what, String arg) {
            switch (what) {
                case "connect":
                    runOnUiThread(() -> {
                        if (connectCall != 0) reply(connectCall, false, "");
                        connectCall = id;
                        connectLast = arg.equals("last");
                        connect();
                    });
                    break;
                case "write":
                    run(id, () -> printer.write(Base64.decode(arg, Base64.DEFAULT)));
                    break;
                case "close":
                    run(id, printer::close);
                    break;
                default:
                    reply(id, false, "unknown call");
            }
        }
    }

    private interface Work {
        void run() throws IOException;
    }

    private void run(int id, Work w) {
        worker.execute(() -> {
            try {
                w.run();
                reply(id, true, "");
            } catch (IOException e) {
                reply(id, false, "ส่งข้อมูลไปเครื่องพิมพ์ไม่ได้");
            }
        });
    }

    /* ---------- choosing the printer ---------- */

    private void endConnect(boolean ok, String value) {
        if (connectCall != 0) reply(connectCall, ok, value);
        connectCall = 0;
    }

    /** Runs again after each thing it had to ask for: permission, then Bluetooth on, then which printer. */
    private void connect() {
        BluetoothManager m = getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = m == null ? null : m.getAdapter();
        if (adapter == null) {
            endConnect(false, "มือถือเครื่องนี้ไม่มี Bluetooth");
            return;
        }
        if (Build.VERSION.SDK_INT >= 31
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, ASK_PERMISSION);
            return;
        }
        if (!adapter.isEnabled()) {
            startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), ASK_ENABLE);
            return;
        }
        List<BluetoothDevice> found = new ArrayList<>(adapter.getBondedDevices());
        String last = prefs.getString("address", "");
        if (connectLast)
            for (BluetoothDevice d : found)
                if (d.getAddress().equals(last)) {
                    open(d);
                    return;
                }
        found.sort((a, b) -> rank(a, last) - rank(b, last));   // printers first, phones and headsets after
        String[] names = new String[found.size()];
        for (int i = 0; i < names.length; i++) names[i] = name(found.get(i));
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(names.length == 0 ? "ยังไม่มีอุปกรณ์ที่จับคู่ไว้" : "เลือกเครื่องพิมพ์")
                .setNeutralButton("จับคู่เครื่องใหม่", (d, w) -> {
                    endConnect(false, "จับคู่เครื่องพิมพ์ให้เสร็จ แล้วกลับมากดเลือกเครื่องพิมพ์อีกครั้ง");
                    startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
                })
                .setNegativeButton("ยกเลิก", (d, w) -> endConnect(false, ""))
                .setOnCancelListener(d -> endConnect(false, ""));
        if (names.length == 0) b.setMessage("เปิดเครื่องพิมพ์ แล้วกดจับคู่เครื่องใหม่ ถ้าถามรหัสให้ลอง 0000 หรือ 1234");
        else b.setItems(names, (d, w) -> open(found.get(w)));
        b.show();
    }

    private static String name(BluetoothDevice d) {
        String n = d.getName();
        return n == null || n.isEmpty() ? d.getAddress() : n;
    }

    private static int rank(BluetoothDevice d, String last) {
        String n = name(d).toLowerCase(Locale.ROOT);
        return d.getAddress().equals(last) ? 0 : n.contains("xp") || n.contains("print") ? 1 : 2;
    }

    private void open(BluetoothDevice d) {
        int id = connectCall;
        connectCall = 0;
        worker.execute(() -> {
            try {
                printer.close();
                printer.connect(d);
                prefs.edit().putString("address", d.getAddress()).apply();
                reply(id, true, name(d));
            } catch (IOException | SecurityException e) {
                reply(id, false, name(d) + "\nตรวจว่าเปิดเครื่องพิมพ์อยู่ใกล้มือถือ และไม่ได้เชื่อมต่อกับเครื่องอื่น");
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        if (code != ASK_PERMISSION || connectCall == 0) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) connect();
        else endConnect(false, "ต้องอนุญาต \"อุปกรณ์ที่อยู่ใกล้เคียง\" ให้แอปในการตั้งค่ามือถือก่อน");
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        if (code == ASK_ENABLE && connectCall != 0) {
            if (result == RESULT_OK) connect();
            else endConnect(false, "ต้องเปิด Bluetooth ก่อน");
        }
        if (code == ASK_FILE && fileCallback != null) {
            Uri u = result == RESULT_OK && data != null ? data.getData() : null;
            fileCallback.onReceiveValue(u == null ? null : new Uri[]{u});
            fileCallback = null;
        }
    }

    /* ---------- files shared from other apps ---------- */

    private void deliverShare() {
        Intent in = pendingShare;
        if (!pageReady || in == null) return;
        pendingShare = null;
        Uri u = null;
        if (Intent.ACTION_VIEW.equals(in.getAction())) u = in.getData();
        else if (Intent.ACTION_SEND.equals(in.getAction())) u = in.getParcelableExtra(Intent.EXTRA_STREAM);
        else return;
        if (u != null && "content".equals(u.getScheme())) {
            shared = u;
            String type = getContentResolver().getType(u);
            if (type == null) type = in.getType();
            js("rnpShared(" + JSONObject.quote(fileName(u)) + "," + JSONObject.quote(type == null ? "" : type) + ")");
        } else if (in.getStringExtra(Intent.EXTRA_TEXT) != null) {
            js("rnpText(" + JSONObject.quote(in.getStringExtra(Intent.EXTRA_TEXT)) + ")");
        }
    }

    private String fileName(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
        } catch (RuntimeException ignored) { }   // other apps' providers fail in many ways; the name is only shown
        return "ไฟล์ที่แชร์มา";
    }

    /* ---------- the page ---------- */

    private final class Client extends WebViewClient {
        /** Android may stop the page's process when memory is short: start the page again instead of closing the app. */
        @Override
        public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
            recreate();
            return true;
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
            Uri u = r.getUrl();
            if (!"https".equals(u.getScheme()) || !HOST.equals(u.getHost())) return null;
            try {
                if ("/index.html".equals(u.getPath()))
                    return new WebResourceResponse("text/html", "utf-8", getAssets().open("index.html"));
                if ("/shared".equals(u.getPath()) && shared != null) {
                    InputStream s = getContentResolver().openInputStream(shared);
                    if (s != null) return new WebResourceResponse("application/octet-stream", null, s);
                }
            } catch (IOException | RuntimeException ignored) { }   // answered as "not found" below
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null, new ByteArrayInputStream(new byte[0]));
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
            return !HOST.equals(r.getUrl().getHost());   // the bridge must never be open to another page
        }
    }

    private final class Chrome extends WebChromeClient {
        @Override
        public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> callback, FileChooserParams p) {
            if (fileCallback != null) fileCallback.onReceiveValue(null);
            fileCallback = callback;
            Intent pick = new Intent(Intent.ACTION_GET_CONTENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*")
                    .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/pdf", "image/*"});
            try {
                startActivityForResult(pick, ASK_FILE);
            } catch (ActivityNotFoundException e) {
                fileCallback = null;
                return false;
            }
            return true;
        }
    }
}
