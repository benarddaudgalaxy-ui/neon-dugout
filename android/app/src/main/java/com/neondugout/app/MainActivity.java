package com.neondugout.app;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.content.ActivityNotFoundException;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.webkit.WebViewAssetLoader;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Neon Dugout: the hub page runs in a WebView served from the app's own assets, so every tool
 * works offline. Files you pick come from the normal Android file picker; files the tools make
 * are saved to Download/Neon Dugout. The player list update reads GitHub Pages over the internet.
 */
public class MainActivity extends Activity {

    private static final String START_URL = "https://appassets.androidplatform.net/assets/www/index.html";
    private static final String HOST = "appassets.androidplatform.net";
    private static final int REQ_FILES = 11;

    private WebView web;
    private WebViewAssetLoader assets;
    private ValueCallback<Uri[]> pending;
    private final Map<Integer, Out> outs = Collections.synchronizedMap(new HashMap<>());
    private final AtomicInteger ids = new AtomicInteger(1);

    /* Downloads made by any tool (also inside the hub's frames) go through window.NDApp. */
    private static final String SHIM =
        "(function(){if(window.__ndShim)return;window.__ndShim=1;var A=window.NDApp;if(!A)return;" +
        // Keep long jobs running in the background / screen off. setTimeout(0) yields get throttled
        // to ~1/sec when the page is hidden; reroute them through a MessageChannel (not throttled) so
        // loops keep full speed, and ask the app to hold a wake lock + foreground service while hidden.
        "var _mc=new MessageChannel(),_yq=[];_mc.port1.onmessage=function(){var f=_yq.shift();if(f)f()};" +
        "var _keeping=false,_busyT=0,_startT=0;" +
        "function _keep(on){if(on===_keeping)return;_keeping=on;try{if(A&&A.keepAwake)A.keepAwake(on)}catch(e){}}" +
        // Start the keep-alive once work has run continuously for ~0.6s, WHILE still foreground (Android
        // 12+ forbids starting a foreground service from the background). It then persists when hidden.
        "function _mark(){var n=Date.now();if(n-_busyT>800)_startT=n;_busyT=n;if(!_keeping&&n-_startT>=600)_keep(true)}" +
        "window.NDYIELD=function(){_mark();return new Promise(function(r){_yq.push(r);_mc.port2.postMessage(0)})};" +
        "var _st=window.setTimeout;" +
        "window.setTimeout=function(fn,delay){if(typeof fn==='function'&&(delay|0)<=0){_mark();if(document.hidden){_yq.push(fn);_mc.port2.postMessage(0);return 0}}return _st.apply(window,arguments)};" +
        "_st(function tk(){if(_keeping&&Date.now()-_busyT>6000)_keep(false);_st(tk,3000)},3000);" +
        "function send(href,name){fetch(href).then(function(r){return r.blob()}).then(function(b){" +
        " var id=A.fileStart(name||'download',b.type||'application/octet-stream');var CH=393216,o=0;" +
        " (function next(){if(o>=b.size){A.fileEnd(id);return}var s=b.slice(o,o+CH);o+=CH;var fr=new FileReader();" +
        "  fr.onload=function(){var u=fr.result;A.fileChunk(id,u.slice(u.indexOf(',')+1));next()};fr.readAsDataURL(s)})()" +
        "}).catch(function(e){A.toast('Could not save '+name+': '+e.message)})}" +
        "window.DUGOUT_SAVE=function(blob,name){send(URL.createObjectURL(blob),name);return true};" +
        "function grab(a){var h=a.getAttribute('href')||'';if(a.hasAttribute('download')&&/^(blob:|data:)/.test(h)){send(a.href,a.getAttribute('download')||'download');return true}return false}" +
        "var c=HTMLAnchorElement.prototype.click;HTMLAnchorElement.prototype.click=function(){if(grab(this))return;return c.apply(this,arguments)};" +
        "document.addEventListener('click',function(e){var a=e.target&&e.target.closest&&e.target.closest('a[download]');if(a&&grab(a)){e.preventDefault();e.stopPropagation()}},true);" +
        "})();";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        assets = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#04050B"));
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        // Live mode talks to PPSSPP on this phone (ws://127.0.0.1), which needs this from an https page.
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        web.addJavascriptInterface(new Bridge(), "NDApp");
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(web, SHIM, Collections.singleton("*"));
        }

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return assets.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (HOST.equals(u.getHost())) return false;
                // other web pages (help links, GitHub) open in the normal browser
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (ActivityNotFoundException ignored) { }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // older WebViews without document-start scripts: add the download helper here
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    view.evaluateJavascript(SHIM + ";document.querySelectorAll('iframe').forEach(function(f){try{f.contentWindow.eval(" + JSONObject.quote(SHIM) + ")}catch(e){}})", null);
                }
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (pending != null) pending.onReceiveValue(null);
                pending = callback;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*"); // PSP files (.OLD, .cpk, .SFO) have no proper type, so show everything
                if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    startActivityForResult(Intent.createChooser(i, "Pick file"), REQ_FILES);
                } catch (ActivityNotFoundException e) {
                    pending = null;
                    return false;
                }
                return true;
            }
        });

        // Android 9 and older need the storage permission to save into Download
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 12);
        }
        // Android 13+: ask for notification permission so the background-work notice can show
        // (the foreground service still runs even if this is denied).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 13);
        }
        if (savedInstanceState != null) web.restoreState(savedInstanceState);
        else web.loadUrl(START_URL);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_FILES || pending == null) return;
        Uri[] res = null;
        if (resultCode == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                int n = data.getClipData().getItemCount();
                res = new Uri[n];
                for (int k = 0; k < n; k++) res[k] = data.getClipData().getItemAt(k).getUri();
            } else if (data.getData() != null) {
                res = new Uri[]{data.getData()};
            }
        }
        pending.onReceiveValue(res);
        pending = null;
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    /* Back closes the open tool first (the hub keeps its own history), then leaves the app. */
    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        web.destroy();
        super.onDestroy();
    }

    private static String clean(String s) {
        if (s == null) return "download";
        String c = s.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        while (c.startsWith(".")) c = c.substring(1);
        return c.isEmpty() ? "download" : c;
    }

    private void toast(final String t) {
        runOnUiThread(() -> Toast.makeText(MainActivity.this, t, Toast.LENGTH_LONG).show());
    }

    private static class Out {
        String name;
        OutputStream os;
        Uri uri;
        File file;
        long size;
    }

    private class Bridge {
        @JavascriptInterface
        public boolean isApp() { return true; }

        @JavascriptInterface
        public void toast(String t) { MainActivity.this.toast(t); }

        /** Hold (on=true) or release (on=false) the background keep-alive: foreground service + wake lock. */
        @JavascriptInterface
        public void keepAwake(final boolean on) {
            runOnUiThread(() -> {
                Intent i = new Intent(MainActivity.this, KeepAliveService.class);
                try {
                    if (on) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i);
                        else startService(i);
                    } else {
                        stopService(i);
                    }
                } catch (Exception ignored) { }
            });
        }

        /** Starts a file in Download/Neon Dugout and returns its id. */
        @JavascriptInterface
        public int fileStart(String name, String mime) {
            int id = ids.getAndIncrement();
            Out o = new Out();
            o.name = clean(name);
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.Downloads.DISPLAY_NAME, o.name);
                    v.put(MediaStore.Downloads.MIME_TYPE, mime == null || mime.isEmpty() ? "application/octet-stream" : mime);
                    v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Neon Dugout");
                    v.put(MediaStore.Downloads.IS_PENDING, 1);
                    o.uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    o.os = getContentResolver().openOutputStream(o.uri);
                } else {
                    File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Neon Dugout");
                    dir.mkdirs();
                    File f = new File(dir, o.name);
                    String base = o.name, ext = "";
                    int dot = base.lastIndexOf('.');
                    if (dot > 0) { ext = base.substring(dot); base = base.substring(0, dot); }
                    for (int k = 1; f.exists(); k++) f = new File(dir, base + " (" + k + ")" + ext);
                    o.file = f;
                    o.os = new FileOutputStream(f);
                }
                outs.put(id, o);
            } catch (Exception e) {
                MainActivity.this.toast("Could not save " + o.name + ": " + e.getMessage());
            }
            return id;
        }

        @JavascriptInterface
        public void fileChunk(int id, String b64) {
            Out o = outs.get(id);
            if (o == null || o.os == null) return;
            try {
                byte[] b = Base64.decode(b64, Base64.DEFAULT);
                o.os.write(b);
                o.size += b.length;
            } catch (Exception e) {
                MainActivity.this.toast("Saving failed: " + e.getMessage());
            }
        }

        @JavascriptInterface
        public void fileEnd(int id) {
            Out o = outs.remove(id);
            if (o == null || o.os == null) return;
            try {
                o.os.close();
                if (o.uri != null) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.Downloads.IS_PENDING, 0);
                    getContentResolver().update(o.uri, v, null, null);
                }
                MainActivity.this.toast("Saved to Download/Neon Dugout: " + (o.file != null ? o.file.getName() : o.name));
            } catch (Exception e) {
                MainActivity.this.toast("Saving failed: " + e.getMessage());
            }
        }
    }
}
