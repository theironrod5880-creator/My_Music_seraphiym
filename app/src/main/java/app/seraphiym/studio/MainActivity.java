package app.seraphiym.studio;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.BatteryManager;
import android.os.StatFs;
import android.os.SystemClock;
import android.os.Build;
import android.content.Context;
import android.content.IntentFilter;
import android.app.ActivityManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.*;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import org.json.JSONObject;
public class MainActivity extends Activity {
    private WebView webView; private ValueCallback<Uri[]> fileCallback;
    // A pick that outlives the page: if Android destroys this activity while the
    // file picker is open, the stored callback dies with the old instance and the
    // picked file would vanish silently. The pending flag survives in the saved
    // state so the pick can still be recovered into the editor.
    private boolean filePickPending = false;
    private boolean pageReady = false;
    private String pendingPickedDataUrl = null;
    private String pendingPickedKind = null;
    private String pendingPickedName = null;
    private static final long RECOVER_MAX_BYTES = 8L * 1024L * 1024L;
    public class Saver {
        @JavascriptInterface public void saveBase64(String name, String b64) {
            try {
                byte[] data = Base64.decode(b64, Base64.DEFAULT);
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(MediaStore.Downloads.MIME_TYPE, name.endsWith(".webm") ? "video/webm" : "application/octet-stream");
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                OutputStream os = getContentResolver().openOutputStream(uri);
                os.write(data); os.close();
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "Saved to Downloads: " + name, Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "Save failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }
    }


    public class ShareBridge {
        @JavascriptInterface public void shareText(String title, String text, String url) {
            try {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_SUBJECT, title);
                i.putExtra(Intent.EXTRA_TEXT, text + "\n" + url);
                startActivity(Intent.createChooser(i, title));
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "Share failed: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }
    }
    public class SystemBridge {
        @JavascriptInterface public String getSystemInfo() {
            try {
                Intent batt = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                int level = batt != null ? batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) : -1;
                int scale = batt != null ? batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100) : 100;
                int status = batt != null ? batt.getIntExtra(BatteryManager.EXTRA_STATUS, -1) : -1;
                int pct = scale > 0 ? (int)(100f * level / scale) : -1;
                boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;
                StatFs fs = new StatFs(getFilesDir().getAbsolutePath());
                long free = fs.getAvailableBytes(); long total = fs.getTotalBytes();
                ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo(); am.getMemoryInfo(mi);
                String net = "offline";
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                Network n = cm.getActiveNetwork();
                if (n != null) { NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                    if (nc != null) { if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) net = "Wi-Fi"; else if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) net = "Mobile data"; else net = "Connected"; } }
                return "{\"model\":\"" + Build.MODEL + "\",\"maker\":\"" + Build.MANUFACTURER + "\",\"android\":\"" + Build.VERSION.RELEASE + "\",\"sdk\":" + Build.VERSION.SDK_INT + ",\"battery\":" + pct + ",\"charging\":" + charging + ",\"storageFree\":" + free + ",\"storageTotal\":" + total + ",\"ramFree\":" + mi.availMem + ",\"ramTotal\":" + mi.totalMem + ",\"cores\":" + Runtime.getRuntime().availableProcessors() + ",\"network\":\"" + net + "\",\"uptimeMs\":" + SystemClock.elapsedRealtime() + "}";
            } catch (Exception e) { return "{\"error\":\"" + e.getMessage() + "\"}"; }
        }
    }
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (b != null) filePickPending = b.getBoolean("filePickPending", false);
        webView = new WebView(this); setContentView(webView);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true); s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false); s.setAllowFileAccess(true);
        webView.addJavascriptInterface(new Saver(), "AndroidSaver");
        webView.addJavascriptInterface(new SystemBridge(), "AndroidSystem");
        webView.addJavascriptInterface(new ShareBridge(), "AndroidShare");
        webView.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                pageReady = true;
                deliverPendingPickedMedia();
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override public void onPermissionRequest(PermissionRequest req) { req.grant(req.getResources()); }
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                // A previous pick that was never answered must be cancelled first:
                // an unresolved callback can leave later taps on a file input dead.
                if (fileCallback != null) { fileCallback.onReceiveValue(null); fileCallback = null; }
                fileCallback = cb;
                filePickPending = true;
                Intent intent = null;
                try { intent = p.createIntent(); } catch (Exception ignored) {}
                if (intent == null) {
                    // Fallback picker honouring what the page asked for.
                    intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    String[] types = p.getAcceptTypes();
                    if (types != null && types.length == 1 && types[0] != null && !types[0].isEmpty()) intent.setType(types[0]);
                    else {
                        intent.setType("*/*");
                        if (types != null && types.length > 1) intent.putExtra(Intent.EXTRA_MIME_TYPES, types);
                    }
                    if (p.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
                try { startActivityForResult(Intent.createChooser(intent, "Choose a photo, video, or audio file"), 42); }
                catch (Exception e) {
                    fileCallback = null;
                    filePickPending = false;
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "Could not open the file picker.", Toast.LENGTH_LONG).show());
                    return false;
                }
                return true;
            }
        });
        webView.loadUrl("file:///android_asset/index.html?v=53");
    }
    @Override protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean("filePickPending", fileCallback != null || filePickPending);
    }
    private void deliverPendingPickedMedia() {
        if (!pageReady || pendingPickedDataUrl == null || webView == null) return;
        final String js = "window.receivePickedMedia && window.receivePickedMedia("
            + JSONObject.quote(pendingPickedDataUrl) + ","
            + JSONObject.quote(pendingPickedKind == null ? "image" : pendingPickedKind) + ","
            + JSONObject.quote(pendingPickedName == null ? "" : pendingPickedName) + ");";
        pendingPickedDataUrl = null; pendingPickedKind = null; pendingPickedName = null;
        runOnUiThread(() -> { try { webView.evaluateJavascript(js, null); } catch (Exception ignored) {} });
    }
    private void recoverPickedMedia(Uri uri) {
        // The activity was recreated while the picker was open, so the stored
        // callback is gone. The result intent still carries the read grant, so
        // read the picked file here and hand it to the page once it loads.
        String kind = "image", name = "", mime = null;
        try { mime = getContentResolver().getType(uri); } catch (Exception ignored) {}
        if (mime != null) {
            if (mime.startsWith("video/")) kind = "video";
            else if (mime.startsWith("audio/")) kind = "audio";
            else if (!mime.startsWith("image/")) kind = "image";
        }
        try {
            String path = uri.getLastPathSegment();
            if (path != null) name = path;
        } catch (Exception ignored) {}
        try {
            if (kind.equals("image")) {
                // Downscale like the page does, so the recovered photo stays small.
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                InputStream is0 = getContentResolver().openInputStream(uri);
                BitmapFactory.decodeStream(is0, null, o);
                if (is0 != null) is0.close();
                int w = o.outWidth > 0 ? o.outWidth : 720, h = o.outHeight > 0 ? o.outHeight : 720;
                int sample = 1;
                while (Math.max(w, h) / sample > 720) sample *= 2;
                BitmapFactory.Options o2 = new BitmapFactory.Options();
                o2.inSampleSize = sample;
                InputStream is = getContentResolver().openInputStream(uri);
                Bitmap bmp = BitmapFactory.decodeStream(is, null, o2);
                if (is != null) is.close();
                if (bmp == null) throw new Exception("could not read image");
                int bw = bmp.getWidth(), bh = bmp.getHeight();
                float scale = Math.min(1f, 720f / Math.max(bw, bh));
                Bitmap small = Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(bw * scale)), Math.max(1, Math.round(bh * scale)), true);
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                small.compress(Bitmap.CompressFormat.JPEG, 82, baos);
                pendingPickedDataUrl = "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                pendingPickedKind = "image";
                pendingPickedName = name;
                if (small != bmp) small.recycle();
                bmp.recycle();
            } else {
                // Video/audio: pass the file through, capped so a long clip cannot
                // flood the page with a giant data URL.
                InputStream in = getContentResolver().openInputStream(uri);
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                long total = 0;
                int n;
                boolean tooBig = false;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > RECOVER_MAX_BYTES) { tooBig = true; break; }
                    baos.write(buf, 0, n);
                }
                in.close();
                if (tooBig) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "That file is too large to attach after reopening — please pick it again.", Toast.LENGTH_LONG).show());
                    return;
                }
                String mt = mime != null ? mime : (kind.equals("video") ? "video/mp4" : "audio/mpeg");
                pendingPickedDataUrl = "data:" + mt + ";base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                pendingPickedKind = kind;
                pendingPickedName = name;
            }
            runOnUiThread(() -> Toast.makeText(MainActivity.this, "File attached.", Toast.LENGTH_SHORT).show());
            deliverPendingPickedMedia();
        } catch (Exception e) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this, "That file could not be read — please pick it again.", Toast.LENGTH_LONG).show());
        }
    }
    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != 42) return;
        if (fileCallback != null) {
            Uri[] result = WebChromeClient.FileChooserParams.parseResult(res, data);
            fileCallback.onReceiveValue(result);
            fileCallback = null;
            filePickPending = false;
            if (result == null || result.length == 0) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "No file chosen — tap Media and pick a photo, video, or audio file.", Toast.LENGTH_SHORT).show());
            }
            return;
        }
        // No live callback: the activity was recreated while the picker was open.
        if (filePickPending) {
            filePickPending = false;
            if (res == RESULT_OK && data != null) {
                Uri[] result = WebChromeClient.FileChooserParams.parseResult(res, data);
                if (result != null && result.length > 0 && result[0] != null) {
                    recoverPickedMedia(result[0]);
                    return;
                }
            }
            runOnUiThread(() -> Toast.makeText(MainActivity.this, "No file chosen — tap Media and pick a photo, video, or audio file.", Toast.LENGTH_SHORT).show());
        }
    }
    @Override public void onBackPressed() { if (webView.canGoBack()) webView.goBack(); else super.onBackPressed(); }
}
