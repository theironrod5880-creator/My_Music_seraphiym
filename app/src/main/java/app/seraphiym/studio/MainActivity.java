package app.seraphiym.studio;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.WallpaperManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.StatFs;
import android.os.SystemClock;
import android.media.RingtoneManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.Toast;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.UUID;
import android.database.Cursor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.io.OutputStream;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.File;
import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends Activity {
    private WebView webView;
    private final String bridgeToken = UUID.randomUUID().toString();
    private volatile String transferCode = "";
    private ValueCallback<Uri[]> fileCallback;
    private volatile String receivedSource = "";
    private volatile String transferStatus = "idle";
    private ServerSocket wifiServer;
    private BluetoothServerSocket bluetoothServer;
    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private volatile String screenCaptureBase64 = "";
    private volatile String screenCaptureStatus = "idle";
    private Uri storageTreeUri;
    private volatile String storageScanStatus = "idle";
    private volatile String storageScanResult = "{}";
    // My Music media-pick recovery: a pick that outlives the page if Android
    // destroys this activity while the file picker is open.
    private boolean filePickPending = false;
    private boolean pageReady = false;
    private String pendingPickedDataUrl = null;
    private String pendingPickedKind = null;
    private String pendingPickedName = null;
    private static final long RECOVER_MAX_BYTES = 32L * 1024L * 1024L;
    // 6.13 share-receive / install / SAF state.
    private String pendingSharedJs = null;
    private String currentPageUrl = "";
    private File pendingInstallFile = null;

    public class Saver {
        @JavascriptInterface
        public void saveBase64(String name, String b64) { saveBase64(bridgeToken, name, b64); }
        @JavascriptInterface
        public void saveBase64(String token, String name, String b64) { if (!bridgeAllowed(token)) return;
            try {
                byte[] data = Base64.decode(b64, Base64.DEFAULT);
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(MediaStore.Downloads.MIME_TYPE, mimeFor(name));
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) throw new IllegalStateException("Downloads entry could not be created");
                try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                    if (os == null) throw new IllegalStateException("Downloads file could not be opened");
                    os.write(data);
                }
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "Saved to Downloads: " + name, Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "Save failed: " + safe(e.getMessage()), Toast.LENGTH_LONG).show());
            }
        }

        private String mimeFor(String name) {
            String n = name == null ? "" : name.toLowerCase();
            if (n.endsWith(".png")) return "image/png";
            if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
            if (n.endsWith(".webm")) return "video/webm";
            if (n.endsWith(".mp4")) return "video/mp4";
            if (n.endsWith(".mp3")) return "audio/mpeg";
            if (n.endsWith(".wav")) return "audio/wav";
            if (n.endsWith(".epub")) return "application/epub+zip";
            if (n.endsWith(".json")) return "application/json";
            if (n.endsWith(".txt") || n.endsWith(".md")) return "text/plain";
            return "application/octet-stream";
        }
    }



    public class ExternalBridge {
        @JavascriptInterface
        public void openExternal(String url) {
            if (url == null || url.trim().isEmpty()) return;
            String u = url.trim();
            if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://" + u;
            final String target = u;
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(target));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(Intent.createChooser(i, "Open in"));
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "Could not open: " + safe(e.getMessage()), Toast.LENGTH_LONG).show());
                }
            });
        }
    }

    public class ShareBridge {
        // 6.13: real file sharing out through SeraphiymFileProvider.
        @JavascriptInterface public String shareFile(String token, String name, String type, String b64) {
            if (!bridgeAllowed(token)) return "blocked";
            try {
                File f = writeBridgeFile("shared", name, Base64.decode(b64 == null ? "" : b64, Base64.DEFAULT));
                Uri uri = SeraphiymFileProvider.uriFor("shared", f.getName());
                String mime = (type == null || type.isEmpty()) ? mimeForName(f.getName()) : type;
                runOnUiThread(() -> {
                    try {
                        Intent i = new Intent(Intent.ACTION_SEND);
                        i.setType(mime);
                        i.putExtra(Intent.EXTRA_STREAM, uri);
                        i.putExtra(Intent.EXTRA_SUBJECT, f.getName());
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(Intent.createChooser(i, "Share " + f.getName()));
                    } catch (Exception e) {
                        Toast.makeText(MainActivity.this, "Share failed: " + safe(e.getMessage()), Toast.LENGTH_LONG).show();
                    }
                });
                return "sheet-opened";
            } catch (Exception e) { return "error: " + safe(e.getMessage()); }
        }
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

    public class RingtoneBridge {
        @JavascriptInterface
        public String setRingtone(String token, String name, String b64) { if (!bridgeAllowed(token)) return "blocked";
            try {
                byte[] data = Base64.decode(b64, Base64.DEFAULT);
                String safeName = (name == null || name.trim().isEmpty()) ? "Seraphiym Ringtone" : name.trim();
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Audio.Media.DISPLAY_NAME, safeName + ".wav");
                cv.put(MediaStore.Audio.Media.TITLE, safeName);
                cv.put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav");
                cv.put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_RINGTONES);
                cv.put(MediaStore.Audio.Media.IS_RINGTONE, true);
                cv.put(MediaStore.Audio.Media.IS_NOTIFICATION, false);
                cv.put(MediaStore.Audio.Media.IS_ALARM, false);
                if (Build.VERSION.SDK_INT >= 29) cv.put(MediaStore.Audio.Media.IS_PENDING, 1);
                Uri uri = getContentResolver().insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) throw new IllegalStateException("Ringtone entry could not be created");
                try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                    if (os == null) throw new IllegalStateException("Ringtone file could not be opened");
                    os.write(data);
                }
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues done = new ContentValues();
                    done.put(MediaStore.Audio.Media.IS_PENDING, 0);
                    getContentResolver().update(uri, done, null, null);
                }
                if (Build.VERSION.SDK_INT < 23 || Settings.System.canWrite(MainActivity.this)) {
                    RingtoneManager.setActualDefaultRingtoneUri(MainActivity.this, RingtoneManager.TYPE_RINGTONE, uri);
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "Ringtone set: " + safeName, Toast.LENGTH_LONG).show());
                    return "set";
                } else {
                    runOnUiThread(() -> {
                        Toast.makeText(MainActivity.this, "Ringtone saved. Allow modify system settings to set it.", Toast.LENGTH_LONG).show();
                        Intent intent = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + getPackageName()));
                        startActivity(intent);
                    });
                    return "permission";
                }
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "Ringtone failed: " + safe(e.getMessage()), Toast.LENGTH_LONG).show());
                return "error: " + safe(e.getMessage());
            }
        }
    }

    public class WallpaperBridge {
        @JavascriptInterface
        public void setWallpaper(String token, String b64) { if (!bridgeAllowed(token)) return;
            try {
                byte[] data = Base64.decode(b64, Base64.DEFAULT);
                Bitmap bitmap = BitmapFactory.decodeByteArray(data, 0, data.length);
                if (bitmap == null) throw new IllegalStateException("Picture could not be read");
                WallpaperManager.getInstance(MainActivity.this).setBitmap(bitmap);
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "Phone wallpaper set", Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "Wallpaper failed: " + safe(e.getMessage()), Toast.LENGTH_LONG).show());
            }
        }
    }

    public class TransferBridge {
        @JavascriptInterface
        public String getWifiAddress() {
            try {
                Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
                while (interfaces.hasMoreElements()) {
                    NetworkInterface ni = interfaces.nextElement();
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    Enumeration<InetAddress> addrs = ni.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        InetAddress addr = addrs.nextElement();
                        if (!addr.isLoopbackAddress() && addr.getHostAddress() != null && addr.getHostAddress().indexOf(':') < 0) return addr.getHostAddress();
                    }
                }
            } catch (Exception ignored) {}
            return "";
        }

        @JavascriptInterface
        public String startWifiReceive(String token) { if (!bridgeAllowed(token)) return "blocked"; transferCode = String.valueOf(100000 + (int)(Math.random() * 900000));
            stopWifiReceive();
            transferStatus = "wifi-listening";
            new Thread(() -> {
                try {
                    wifiServer = new ServerSocket(8765);
                    wifiServer.setSoTimeout(120000);
                    Socket socket = wifiServer.accept();
                    socket.setSoTimeout(10000);
                    BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                    StringBuilder raw = new StringBuilder();
                    char[] buf = new char[4096];
                    int n;
                    while ((n = reader.read(buf)) != -1) {
                        raw.append(buf, 0, n);
                        if (raw.length() > 200000) break;
                    }
                    String rawText = raw.toString();
                    boolean codeOk = rawText.contains("code=" + transferCode) || rawText.contains("X-Seraphiym-Code: " + transferCode);
                    if (!codeOk) {
                        transferStatus = "wifi-rejected";
                        OutputStream reject = socket.getOutputStream();
                        reject.write("HTTP/1.1 403 Forbidden\r\nContent-Type: text/plain\r\n\r\nCode required".getBytes(StandardCharsets.UTF_8));
                        reject.flush();
                        socket.close();
                        return;
                    }
                    String body = rawText;
                    int split = body.indexOf("\r\n\r\n");
                    if (split >= 0) body = body.substring(split + 4);
                    if (body.contains("text=")) {
                        int start = body.indexOf("text=") + 5;
                        int end = body.indexOf('&', start);
                        body = URLDecoder.decode(end >= 0 ? body.substring(start, end) : body.substring(start), "UTF-8");
                    }
                    receivedSource = body.trim();
                    transferStatus = "wifi-received";
                    OutputStream os = socket.getOutputStream();
                    os.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\nSeraphiym source received".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    socket.close();
                } catch (Exception e) {
                    transferStatus = "wifi-error: " + safe(e.getMessage());
                } finally {
                    stopWifiReceive();
                }
            }).start();
            String ip = getWifiAddress();
            return (ip.isEmpty() ? "http://phone-ip:8765/source" : "http://" + ip + ":8765/source") + " code " + transferCode;
        }

        @JavascriptInterface
        public void stopWifiReceive() {
            try { if (wifiServer != null) wifiServer.close(); } catch (Exception ignored) {}
            wifiServer = null;
        }

        @JavascriptInterface
        public String openBluetoothPairing(String token) { if (!bridgeAllowed(token)) return "blocked";
            if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN}, 21));
                return "permission-requested";
            }
            runOnUiThread(() -> startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)));
            return "pairing-opened";
        }

        @JavascriptInterface
        public String startBluetoothReceive(String token) { if (!bridgeAllowed(token)) return "blocked";
            if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN}, 21));
                return "permission-requested";
            }
            BluetoothManager manager = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = manager != null ? manager.getAdapter() : BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled()) return "bluetooth-off";
            transferStatus = "bluetooth-listening";
            new Thread(() -> {
                try {
                    bluetoothServer = adapter.listenUsingRfcommWithServiceRecord("SeraphiymSource", UUID.fromString("00001101-0000-1000-8000-00805F9B34FB"));
                    BluetoothSocket socket = bluetoothServer.accept(120000);
                    InputStream is = socket.getInputStream();
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        out.write(buf, 0, n);
                        if (out.size() > 200000) break;
                    }
                    receivedSource = out.toString("UTF-8").trim();
                    transferStatus = "bluetooth-received";
                    socket.close();
                } catch (Exception e) {
                    transferStatus = "bluetooth-error: " + safe(e.getMessage());
                } finally {
                    try { if (bluetoothServer != null) bluetoothServer.close(); } catch (Exception ignored) {}
                    bluetoothServer = null;
                }
            }).start();
            return "bluetooth-listening";
        }

        @JavascriptInterface
        public String getReceivedSource(String token) { if (!bridgeAllowed(token)) return "";
            String value = receivedSource;
            receivedSource = "";
            return value;
        }

        @JavascriptInterface
        public String getTransferStatus() { return transferStatus; }
    }

    public class ScreenshareBridge {
        @JavascriptInterface
        public String startScreenshare(String token) { if (!bridgeAllowed(token)) return "blocked";
            screenCaptureStatus = "requested";
            runOnUiThread(() -> {
                MediaProjectionManager manager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                startActivityForResult(manager.createScreenCaptureIntent(), 44);
            });
            return "requested";
        }

        @JavascriptInterface
        public String getScreenCapture(String token) { if (!bridgeAllowed(token)) return "";
            String value = screenCaptureBase64;
            screenCaptureBase64 = "";
            return value;
        }

        @JavascriptInterface
        public String getScreenStatus() { return screenCaptureStatus; }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 42) {
            if (fileCallback != null) {
                Uri[] result = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                fileCallback.onReceiveValue(result);
                fileCallback = null;
                filePickPending = false;
                if (result == null || result.length == 0) {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this, "No file chosen — tap Media and pick a photo, video, or audio file.", Toast.LENGTH_SHORT).show());
                }
                return;
            }
            if (filePickPending) {
                filePickPending = false;
                if (resultCode == RESULT_OK && data != null) {
                    Uri[] result = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                    if (result != null && result.length > 0 && result[0] != null) { recoverPickedMedia(result[0]); return; }
                }
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "No file chosen — tap Media and pick a photo, video, or audio file.", Toast.LENGTH_SHORT).show());
            }
            return;
        }
        if (requestCode == 46) {
            // 6.10 voice typing result (system recognizer UI)
            java.util.ArrayList<String> heard = (data == null) ? null
                : data.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS);
            if (resultCode == RESULT_OK && heard != null && !heard.isEmpty()) {
                voiceResultToJs(heard.get(0), "");
            } else if (resultCode == RESULT_CANCELED) {
                voiceResultToJs("", "cancelled — nothing typed");
            } else {
                voiceResultToJs("", "the recognizer returned no words");
            }
            return;
        }
        if (requestCode == 45) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                storageTreeUri = data.getData();
                int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                try { getContentResolver().takePersistableUriPermission(storageTreeUri, flags); } catch (Exception ignored) {}
                storageScanStatus = "permission-granted";
                deliverJs("window.FileManager && FileManager.folderPicked && FileManager.folderPicked("
                    + JSONObject.quote(storageTreeUri.toString()) + ");");
            } else {
                storageScanStatus = "permission-denied";
                deliverJs("window.FileManager && FileManager.folderPicked && FileManager.folderPicked('');");
            }
            return;
        }
        if (requestCode == 47) {
            // 6.13: back from install-unknown-apps settings.
            File f = pendingInstallFile; pendingInstallFile = null;
            if (f != null) {
                if (Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls()) {
                    launchInstaller(f);
                } else {
                    runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        "Installs are still not allowed for Seraphiym — nothing was installed. "
                        + "The APK is kept in the File Manager inbox.",
                        Toast.LENGTH_LONG).show());
                }
            }
            return;
        }
        if (requestCode == 48) {
            // 6.13: SAF multi-pick result.
            if (resultCode == RESULT_OK && data != null) {
                java.util.List<Uri> uris = new ArrayList<>();
                if (data.getClipData() != null) {
                    for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                        Uri u = data.getClipData().getItemAt(i).getUri();
                        if (u != null) uris.add(u);
                    }
                } else if (data.getData() != null) uris.add(data.getData());
                if (!uris.isEmpty()) { receiveUris(uris, null, null); return; }
            }
            runOnUiThread(() -> Toast.makeText(MainActivity.this,
                "No file chosen.", Toast.LENGTH_SHORT).show());
            return;
        }
        if (requestCode == 44) {
            if (resultCode != RESULT_OK || data == null) {
                screenCaptureStatus = "denied";
                return;
            }
            try {
                MediaProjectionManager manager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                mediaProjection = manager.getMediaProjection(resultCode, data);
                DisplayMetrics metrics = new DisplayMetrics();
                getWindowManager().getDefaultDisplay().getMetrics(metrics);
                int width = Math.max(320, metrics.widthPixels / 2);
                int height = Math.max(480, metrics.heightPixels / 2);
                imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
                virtualDisplay = mediaProjection.createVirtualDisplay("SeraphiymScreenshare", width, height, metrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, imageReader.getSurface(), null, null);
                screenCaptureStatus = "capturing";
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    try {
                        Image image = imageReader.acquireLatestImage();
                        if (image == null) {
                            screenCaptureStatus = "no-frame";
                            return;
                        }
                        Image.Plane plane = image.getPlanes()[0];
                        ByteBuffer buffer = plane.getBuffer();
                        int pixelStride = plane.getPixelStride();
                        int rowStride = plane.getRowStride();
                        int rowPadding = rowStride - pixelStride * width;
                        Bitmap bitmap = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888);
                        bitmap.copyPixelsFromBuffer(buffer);
                        Bitmap cropped = Bitmap.createBitmap(bitmap, 0, 0, width, height);
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        cropped.compress(Bitmap.CompressFormat.JPEG, 82, out);
                        screenCaptureBase64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
                        screenCaptureStatus = "ready";
                        image.close();
                    } catch (Exception e) {
                        screenCaptureStatus = "error: " + safe(e.getMessage());
                    } finally {
                        try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Exception ignored) {}
                        try { if (imageReader != null) imageReader.close(); } catch (Exception ignored) {}
                        try { if (mediaProjection != null) mediaProjection.stop(); } catch (Exception ignored) {}
                    }
                }, 900);
            } catch (Exception e) {
                screenCaptureStatus = "error: " + safe(e.getMessage());
            }
        }
    }

    public class LocalSourcesBridge {
        private File sourceDir() {
            File dir = new File(getFilesDir(), "seraphiym-sources");
            if (!dir.exists()) dir.mkdirs();
            return dir;
        }
        private String cleanId(String id) {
            String value = id == null ? "source" : id.replaceAll("[^A-Za-z0-9_-]", "-");
            return value.isEmpty() ? "source" : value;
        }
        private long usedBytes(File dir) {
            long total = 0;
            File[] files = dir.listFiles();
            if (files == null) return 0;
            for (File f : files) total += f.isDirectory() ? usedBytes(f) : f.length();
            return total;
        }
        private int sourceCount(File dir) {
            int count = 0;
            File[] files = dir.listFiles();
            if (files == null) return 0;
            for (File f : files) if (f.getName().endsWith(".json")) count++;
            return count;
        }
        @JavascriptInterface
        public String quotaInfo(String token) {
            if (!bridgeAllowed(token)) return "{}";
            File dir = sourceDir();
            long limit = 2147483648L;
            long used = usedBytes(dir);
            long deviceFree = 0;
            try { deviceFree = new StatFs(getFilesDir().getAbsolutePath()).getAvailableBytes(); } catch (Exception ignored) {}
            return "{\"used\":" + used + ",\"limit\":" + limit + ",\"free\":" + Math.max(0, limit - used) + ",\"count\":" + sourceCount(dir) + ",\"deviceFree\":" + deviceFree + "}";
        }
        @JavascriptInterface
        public String saveSource(String token, String id, String title, String tags, String text) {
            if (!bridgeAllowed(token)) return "blocked";
            try {
                File dir = sourceDir();
                File file = new File(dir, cleanId(id) + ".json");
                String body = "{\"id\":\"" + json(cleanId(id)) + "\",\"title\":\"" + json(title) + "\",\"tags\":\"" + json(tags) + "\",\"text\":\"" + json(text) + "\",\"updated\":" + System.currentTimeMillis() + "}";
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                long existing = file.exists() ? file.length() : 0;
                if (usedBytes(dir) - existing + bytes.length > 2147483648L) return "quota-full";
                try (FileOutputStream out = new FileOutputStream(file)) { out.write(bytes); }
                return "saved";
            } catch (Exception e) { return "error: " + safe(e.getMessage()); }
        }
        @JavascriptInterface
        public String saveMedia(String token, String id, String name, String b64) {
            if (!bridgeAllowed(token)) return "blocked";
            try {
                File dir = sourceDir();
                byte[] bytes = Base64.decode(b64 == null ? "" : b64, Base64.DEFAULT);
                File media = new File(dir, cleanId(id) + ".bin");
                long existing = media.exists() ? media.length() : 0;
                if (usedBytes(dir) - existing + bytes.length > 2147483648L) return "quota-full";
                try (FileOutputStream out = new FileOutputStream(media)) { out.write(bytes); }
                return saveSource(token, id, name, "media local", "Media source saved in 2 GB local source storage: " + name);
            } catch (Exception e) { return "error: " + safe(e.getMessage()); }
        }
        @JavascriptInterface
        public String listSources(String token) {
            if (!bridgeAllowed(token)) return "[]";
            try {
                File dir = sourceDir();
                File[] files = dir.listFiles();
                if (files == null) return "[]";
                java.util.Arrays.sort(files, (a,b) -> Long.compare(b.lastModified(), a.lastModified()));
                StringBuilder out = new StringBuilder("[");
                boolean first = true;
                for (File f : files) {
                    if (!f.getName().endsWith(".json")) continue;
                    byte[] bytes = new byte[(int) f.length()];
                    try (FileInputStream in = new FileInputStream(f)) { int read = in.read(bytes); if (read < 0) continue; }
                    if (!first) out.append(",");
                    out.append(new String(bytes, StandardCharsets.UTF_8));
                    first = false;
                }
                out.append("]");
                return out.toString();
            } catch (Exception e) { return "[]"; }
        }
        @JavascriptInterface
        public String deleteSource(String token, String id) {
            if (!bridgeAllowed(token)) return "blocked";
            try {
                File dir = sourceDir();
                new File(dir, cleanId(id) + ".json").delete();
                new File(dir, cleanId(id) + ".bin").delete();
                return "deleted";
            } catch (Exception e) { return "error: " + safe(e.getMessage()); }
        }
    }

    public class StorageBridge {
        @JavascriptInterface
        public String requestStoragePermission(String token) { if (!bridgeAllowed(token)) return "blocked";
            runOnUiThread(() -> {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                startActivityForResult(intent, 45);
            });
            storageScanStatus = "permission-requested";
            return "permission-requested";
        }

        @JavascriptInterface
        public String pickFolder(String token) { return new FilesBridge().pickFolder(token); }

        @JavascriptInterface
        public String getStoragePermission(String token) { if (!bridgeAllowed(token)) return "blocked";
            return storageTreeUri == null ? "none" : storageTreeUri.toString();
        }

        @JavascriptInterface
        public String startStorageScan(String token) { if (!bridgeAllowed(token)) return "blocked";
            if (storageTreeUri == null) {
                storageScanStatus = "permission-needed";
                return "permission-needed";
            }
            storageScanStatus = "scanning";
            new Thread(() -> {
                try {
                    List<String[]> files = new ArrayList<>();
                    String rootId = DocumentsContract.getTreeDocumentId(storageTreeUri);
                    scanTree(rootId, rootId, 0, files);
                    Map<String, Integer> seen = new HashMap<>();
                    int ledger = 0;
                    int library = 0;
                    int audio = 0;
                    int video = 0;
                    int duplicates = 0;
                    StringBuilder out = new StringBuilder();
                    out.append("{\"permission\":true,\"total\":").append(files.size()).append(",\"files\":[");
                    for (int i = 0; i < files.size(); i++) {
                        String[] f = files.get(i);
                        String category = categoryFor(f[1], f[2]);
                        if ("ledger".equals(category)) ledger++;
                        if ("library".equals(category)) library++;
                        if ("audio".equals(category)) audio++;
                        if ("video".equals(category)) video++;
                        String key = normalizeName(f[1]) + ":" + f[3];
                        int count = seen.containsKey(key) ? seen.get(key) + 1 : 1;
                        seen.put(key, count);
                        boolean duplicate = count > 1;
                        if (duplicate) duplicates++;
                        if (i > 0) out.append(",");
                        out.append("{\"documentId\":\"").append(json(f[0])).append("\",\"parentId\":\"").append(json(f[4])).append("\",\"name\":\"").append(json(f[1])).append("\",\"mime\":\"").append(json(f[2])).append("\",\"size\":").append(f[3]).append(",\"category\":\"").append(category).append("\",\"duplicate\":").append(duplicate).append("}");
                    }
                    out.append("],\"ledger\":").append(ledger).append(",\"library\":").append(library).append(",\"audio\":").append(audio).append(",\"video\":").append(video).append(",\"duplicates\":").append(duplicates).append("}");
                    storageScanResult = out.toString();
                    storageScanStatus = "ready";
                } catch (Exception e) {
                    storageScanStatus = "error: " + safe(e.getMessage());
                    storageScanResult = "{}";
                }
            }).start();
            return "scanning";
        }

        @JavascriptInterface
        public String getStorageScanStatus() { return storageScanStatus; }

        @JavascriptInterface
        public String getStorageScanResult(String token) { return bridgeAllowed(token) ? storageScanResult : "{}"; }

        @JavascriptInterface
        public String deleteDocument(String token, String documentId) { if (!bridgeAllowed(token)) return "blocked";
            if (storageTreeUri == null) return "permission-needed";
            try {
                Uri docUri = DocumentsContract.buildDocumentUriUsingTree(storageTreeUri, documentId);
                boolean ok = DocumentsContract.deleteDocument(getContentResolver(), docUri);
                return ok ? "deleted" : "failed";
            } catch (Exception e) {
                return "error: " + safe(e.getMessage());
            }
        }

        @JavascriptInterface
        public String organizeDocument(String token, String documentId, String parentId, String category) { if (!bridgeAllowed(token)) return "blocked";
            if (storageTreeUri == null) return "permission-needed";
            try {
                String folderName = "ledger".equals(category) ? "Seraphiym Ledger" : "Seraphiym Library";
                String rootId = DocumentsContract.getTreeDocumentId(storageTreeUri);
                String folderId = findOrCreateFolder(rootId, folderName);
                Uri docUri = DocumentsContract.buildDocumentUriUsingTree(storageTreeUri, documentId);
                Uri parentUri = DocumentsContract.buildDocumentUriUsingTree(storageTreeUri, parentId);
                Uri targetUri = DocumentsContract.buildDocumentUriUsingTree(storageTreeUri, folderId);
                Uri moved = DocumentsContract.moveDocument(getContentResolver(), docUri, parentUri, targetUri);
                return moved == null ? "failed" : "organized";
            } catch (Exception e) {
                return "error: " + safe(e.getMessage());
            }
        }

        private void scanTree(String documentId, String parentId, int depth, List<String[]> files) {
            if (depth > 6 || files.size() >= 500) return;
            Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(storageTreeUri, documentId);
            String[] projection = new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE};
            Cursor cursor = null;
            try {
                cursor = getContentResolver().query(childrenUri, projection, null, null, null);
                if (cursor == null) return;
                while (cursor.moveToNext()) {
                    String id = cursor.getString(0);
                    String name = cursor.getString(1);
                    String mime = cursor.getString(2);
                    long size = cursor.isNull(3) ? 0 : cursor.getLong(3);
                    if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                        scanTree(id, id, depth + 1, files);
                    } else if (isMaterial(name, mime)) {
                        files.add(new String[]{id, name == null ? "" : name, mime == null ? "" : mime, String.valueOf(size), documentId});
                    }
                    if (files.size() >= 500) break;
                }
            } finally {
                if (cursor != null) cursor.close();
            }
        }

        private String findOrCreateFolder(String rootId, String folderName) throws Exception {
            Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(storageTreeUri, rootId);
            String[] projection = new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE};
            Cursor cursor = null;
            try {
                cursor = getContentResolver().query(childrenUri, projection, null, null, null);
                if (cursor != null) {
                    while (cursor.moveToNext()) {
                        if (folderName.equals(cursor.getString(1)) && DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(2))) return cursor.getString(0);
                    }
                }
            } finally {
                if (cursor != null) cursor.close();
            }
            Uri rootUri = DocumentsContract.buildDocumentUriUsingTree(storageTreeUri, rootId);
            Uri created = DocumentsContract.createDocument(getContentResolver(), rootUri, DocumentsContract.Document.MIME_TYPE_DIR, folderName);
            return DocumentsContract.getDocumentId(created);
        }

        private boolean isMaterial(String name, String mime) {
            String n = name == null ? "" : name.toLowerCase();
            String m = mime == null ? "" : mime.toLowerCase();
            return n.endsWith(".txt") || n.endsWith(".md") || n.endsWith(".html") || n.endsWith(".htm") || n.endsWith(".json") || n.endsWith(".epub") || n.endsWith(".pdf") || n.endsWith(".csv") || m.startsWith("text/") || m.contains("json") || m.contains("epub") || m.contains("pdf")
                || m.startsWith("audio/") || m.startsWith("video/")
                || n.endsWith(".mp3") || n.endsWith(".wav") || n.endsWith(".m4a") || n.endsWith(".aac") || n.endsWith(".ogg") || n.endsWith(".flac") || n.endsWith(".opus")
                || n.endsWith(".mp4") || n.endsWith(".webm") || n.endsWith(".mov") || n.endsWith(".mkv") || n.endsWith(".avi") || n.endsWith(".3gp");
        }

        private String categoryFor(String name, String mime) {
            String n = name == null ? "" : name.toLowerCase();
            String m = mime == null ? "" : mime.toLowerCase();
            if (m.startsWith("audio/") || n.endsWith(".mp3") || n.endsWith(".wav") || n.endsWith(".m4a") || n.endsWith(".aac") || n.endsWith(".ogg") || n.endsWith(".flac") || n.endsWith(".opus")) return "audio";
            if (m.startsWith("video/") || n.endsWith(".mp4") || n.endsWith(".webm") || n.endsWith(".mov") || n.endsWith(".mkv") || n.endsWith(".avi") || n.endsWith(".3gp")) return "video";
            if (n.contains("ledger") || n.contains("vault") || n.contains("block") || n.contains("seraphiym") || n.contains("bryar") || n.contains("briar")) return "ledger";
            return "library";
        }

        @JavascriptInterface
        public String readMediaDataUrl(String token, String documentId) { if (!bridgeAllowed(token)) return "blocked";
            if (storageTreeUri == null) return "permission-needed";
            try {
                Uri docUri = DocumentsContract.buildDocumentUriUsingTree(storageTreeUri, documentId);
                String mime = getContentResolver().getType(docUri);
                if (mime == null || mime.isEmpty()) mime = "application/octet-stream";
                java.io.InputStream in = getContentResolver().openInputStream(docUri);
                if (in == null) return "error: no stream";
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192]; int n; long total = 0;
                while ((n = in.read(buf)) > 0) { total += n; if (total > 25 * 1024 * 1024) { in.close(); return "too-large"; } out.write(buf, 0, n); }
                in.close();
                return "data:" + mime + ";base64," + android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP);
            } catch (Exception e) {
                return "error: " + safe(e.getMessage());
            }
        }

        private String normalizeName(String name) {
            String n = name == null ? "" : name.toLowerCase().trim();
            n = n.replaceAll("\\s*\\(\\d+\\)(?=\\.[^.]+$)", "");
            n = n.replaceAll("\\s+copy(?=\\.[^.]+$)", "");
            return n;
        }
    }

    // 6.13: APK install prompt. Android guards installs per app; we ask
    // through Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, then hand the APK
    // to Android's own installer. Nothing installs silently.
    public class InstallBridge {
        @JavascriptInterface public boolean canInstall() {
            return Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls();
        }
        @JavascriptInterface public String requestInstallPermission(String token) {
            if (!bridgeAllowed(token)) return "blocked";
            if (canInstall()) return "granted";
            runOnUiThread(() -> openInstallSettings());
            return "requested";
        }
        @JavascriptInterface public String installApk(String token, String name, String b64) {
            if (!bridgeAllowed(token)) return "blocked";
            try {
                String safeName = sanitizeFileName(name, "app.apk");
                if (!safeName.toLowerCase().endsWith(".apk")) safeName += ".apk";
                File f = writeBridgeFile("inbox", safeName,
                        Base64.decode(b64 == null ? "" : b64, Base64.DEFAULT));
                if (!canInstall()) {
                    pendingInstallFile = f;
                    runOnUiThread(() -> {
                        Toast.makeText(MainActivity.this,
                            "Allow Seraphiym to install apps, then the installer opens.",
                            Toast.LENGTH_LONG).show();
                        openInstallSettings();
                    });
                    return "permission-requested";
                }
                runOnUiThread(() -> launchInstaller(f));
                return "installer-opened";
            } catch (Exception e) { return "error: " + safe(e.getMessage()); }
        }
    }

    // 6.13: SAF pickers. ACTION_OPEN_DOCUMENT (files, multi) and
    // ACTION_OPEN_DOCUMENT_TREE (folder) beside the WebView file chooser.
    // Picked files ride the same copy-to-inbox + receiveShared door as shares.
    public class FilesBridge {
        @JavascriptInterface public String pickFiles(String token) {
            if (!bridgeAllowed(token)) return "blocked";
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                        "audio/*", "video/*", "image/*", "text/*",
                        "application/json", "application/vnd.android.package-archive"});
                    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivityForResult(i, 48);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Could not open the file picker: "
                        + safe(e.getMessage()), Toast.LENGTH_LONG).show();
                }
            });
            return "picker-opened";
        }
        @JavascriptInterface public String pickFolder(String token) {
            if (!bridgeAllowed(token)) return "blocked";
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                    startActivityForResult(i, 45);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Could not open the folder picker: "
                        + safe(e.getMessage()), Toast.LENGTH_LONG).show();
                }
            });
            storageScanStatus = "permission-requested";
            return "picker-opened";
        }
    }

    public class Permissions {
        @JavascriptInterface
        public String requestMic(String token) { if (!bridgeAllowed(token)) return "blocked";
            if (Build.VERSION.SDK_INT < 23) return "granted";
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return "granted";
            runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 7));
            return "requested";
        }

        @JavascriptInterface
        public boolean micGranted() {
            return Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        }

        @JavascriptInterface
        public String requestCamera(String token) { if (!bridgeAllowed(token)) return "blocked";
            if (Build.VERSION.SDK_INT < 23) return "granted";
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) return "granted";
            runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO}, 8));
            return "requested";
        }

        @JavascriptInterface
        public boolean cameraGranted() {
            return Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        }
    }

    public class SystemBridge {
        @JavascriptInterface
        public String getSystemInfo() { return getSystemInfo(bridgeToken); }
        @JavascriptInterface
        public String getSystemInfo(String token) { if (!bridgeAllowed(token)) return "{}";
            try {
                Intent batt = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                int level = batt != null ? batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) : -1;
                int scale = batt != null ? batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100) : 100;
                int status = batt != null ? batt.getIntExtra(BatteryManager.EXTRA_STATUS, -1) : -1;
                int pct = scale > 0 ? (int) (100f * level / scale) : -1;
                boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;

                StatFs fs = new StatFs(getFilesDir().getAbsolutePath());
                long free = fs.getAvailableBytes();
                long total = fs.getTotalBytes();

                ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);

                String net = "offline";
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                Network n = cm.getActiveNetwork();
                if (n != null) {
                    NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                    if (nc != null) {
                        if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) net = "Wi-Fi";
                        else if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) net = "Mobile data";
                        else net = "Connected";
                    }
                }

                return "{"
                        + "\"model\":\"" + json(Build.MODEL) + "\","
                        + "\"maker\":\"" + json(Build.MANUFACTURER) + "\","
                        + "\"android\":\"" + json(Build.VERSION.RELEASE) + "\","
                        + "\"sdk\":" + Build.VERSION.SDK_INT + ","
                        + "\"battery\":" + pct + ","
                        + "\"charging\":" + charging + ","
                        + "\"storageFree\":" + free + ","
                        + "\"storageTotal\":" + total + ","
                        + "\"ramFree\":" + mi.availMem + ","
                        + "\"ramTotal\":" + mi.totalMem + ","
                        + "\"cores\":" + Runtime.getRuntime().availableProcessors() + ","
                        + "\"network\":\"" + json(net) + "\","
                        + "\"uptimeMs\":" + SystemClock.elapsedRealtime()
                        + "}";
            } catch (Exception e) {
                return "{\"error\":\"" + json(safe(e.getMessage())) + "\"}";
            }
        }
    }


    // Bryar online: the page's own AI calls, made natively because some
    // providers refuse browser (CORS) calls from a file:// page. Token-gated
    // like every other bridge (token only ever injected into our asset pages),
    // https only, fixed header whitelist, size caps. The user's key travels
    // in the header the page built, straight to that provider, nowhere else;
    // nothing here is logged or stored.
    public class AiHttpBridge {
        @JavascriptInterface
        public void postJson(String token, String id, String url, String headersJson, String body) {
            if (!bridgeAllowed(token) || id == null || !id.matches("[A-Za-z0-9]{1,40}")) return;
            new Thread(() -> {
                int status = 0; String out = "";
                javax.net.ssl.HttpsURLConnection c = null;
                try {
                    if (url == null || !url.toLowerCase().startsWith("https://")) throw new Exception("https only");
                    if (body == null || body.length() > 524288) throw new Exception("request too large");
                    c = (javax.net.ssl.HttpsURLConnection) new java.net.URL(url).openConnection();
                    c.setRequestMethod("POST");
                    c.setConnectTimeout(20000); c.setReadTimeout(110000);
                    c.setDoOutput(true); c.setInstanceFollowRedirects(false);
                    JSONObject h = new JSONObject(headersJson == null ? "{}" : headersJson);
                    String[] allowed = {"Content-Type", "Authorization", "x-api-key", "x-goog-api-key",
                        "anthropic-version", "anthropic-dangerous-direct-browser-access"};
                    for (String name : allowed) if (h.has(name)) c.setRequestProperty(name, h.optString(name));
                    try (OutputStream os = c.getOutputStream()) { os.write(body.getBytes(StandardCharsets.UTF_8)); }
                    status = c.getResponseCode();
                    InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
                    if (in != null) {
                        ByteArrayOutputStream buf = new ByteArrayOutputStream();
                        byte[] chunk = new byte[8192]; int n;
                        while ((n = in.read(chunk)) > 0 && buf.size() < 2097152) buf.write(chunk, 0, n);
                        in.close(); out = buf.toString("UTF-8");
                    }
                } catch (Exception e) {
                    status = 0;
                    try { out = new JSONObject().put("message", String.valueOf(e.getMessage())).toString(); }
                    catch (Exception ignored) { out = ""; }
                } finally { if (c != null) c.disconnect(); }
                String result;
                try { result = new JSONObject().put("status", status).put("body", out).toString(); }
                catch (Exception e) { result = "{\"status\":0,\"body\":\"\"}"; }
                final String js = "window.__aiNativeDone && window.__aiNativeDone("
                    + JSONObject.quote(id) + "," + JSONObject.quote(result) + ");";
                runOnUiThread(() -> { if (webView != null) webView.evaluateJavascript(js, null); });
            }).start();
        }

        // "Find my models": one https GET (Google's models list), same
        // token gate and header whitelist. The key rides in a header the
        // page built, never in the URL; nothing is logged or stored.
        @JavascriptInterface
        public void getJson(String token, String id, String url, String headersJson) {
            if (!bridgeAllowed(token) || id == null || !id.matches("[A-Za-z0-9]{1,40}")) return;
            new Thread(() -> {
                int status = 0; String out = "";
                javax.net.ssl.HttpsURLConnection c = null;
                try {
                    if (url == null || !url.toLowerCase().startsWith("https://")) throw new Exception("https only");
                    c = (javax.net.ssl.HttpsURLConnection) new java.net.URL(url).openConnection();
                    c.setRequestMethod("GET");
                    c.setConnectTimeout(20000); c.setReadTimeout(60000);
                    c.setInstanceFollowRedirects(false);
                    JSONObject h = new JSONObject(headersJson == null ? "{}" : headersJson);
                    String[] allowed = {"Content-Type", "Authorization", "x-api-key", "x-goog-api-key",
                        "anthropic-version", "anthropic-dangerous-direct-browser-access"};
                    for (String name : allowed) if (h.has(name)) c.setRequestProperty(name, h.optString(name));
                    status = c.getResponseCode();
                    InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
                    if (in != null) {
                        ByteArrayOutputStream buf = new ByteArrayOutputStream();
                        byte[] chunk = new byte[8192]; int n;
                        while ((n = in.read(chunk)) > 0 && buf.size() < 2097152) buf.write(chunk, 0, n);
                        in.close(); out = buf.toString("UTF-8");
                    }
                } catch (Exception e) {
                    status = 0;
                    try { out = new JSONObject().put("message", String.valueOf(e.getMessage())).toString(); }
                    catch (Exception ignored) { out = ""; }
                } finally { if (c != null) c.disconnect(); }
                String result;
                try { result = new JSONObject().put("status", status).put("body", out).toString(); }
                catch (Exception e) { result = "{\"status\":0,\"body\":\"\"}"; }
                final String js = "window.__aiNativeDone && window.__aiNativeDone("
                    + JSONObject.quote(id) + "," + JSONObject.quote(result) + ");";
                runOnUiThread(() -> { if (webView != null) webView.evaluateJavascript(js, null); });
            }).start();
        }
    }

    // 6.10 voice typing + audible Bryar (the ruling, 2026-12-11). Voice typing uses
    // the system RecognizerIntent UI, so the app itself never holds the mic
    // for it; speech is the phone's own TextToSpeech device voice.
    private android.speech.tts.TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private volatile String ttsStatus = "not-started";
    private volatile String ttsPending = null;
    private volatile float ttsRate = 1.0f;
    private volatile float ttsPitch = 1.0f;

    private void voiceResultToJs(String text, String error) {
        final String js = "window.__wfVoiceResult&&window.__wfVoiceResult("
            + JSONObject.quote(text == null ? "" : text) + ","
            + JSONObject.quote(error == null ? "" : error) + ");";
        runOnUiThread(() -> { if (webView != null) webView.evaluateJavascript(js, null); });
    }

    public class SpeechBridge {
        @JavascriptInterface
        public String startVoiceTyping(String token) {
            if (!bridgeAllowed(token)) return "blocked";
            Intent intent = new Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT,
                "Speak — it types where you were writing");
            intent.putExtra(android.speech.RecognizerIntent.EXTRA_MAX_RESULTS, 1);
            if (intent.resolveActivity(getPackageManager()) == null) {
                return "unavailable: no speech recognizer on this phone";
            }
            runOnUiThread(() -> {
                try { startActivityForResult(intent, 46); }
                catch (Exception e) { voiceResultToJs("", "could not open voice typing: " + safe(e.getMessage())); }
            });
            return "listening";
        }

        @JavascriptInterface
        public String speak(String token, String text, double rate, double pitch) {
            if (!bridgeAllowed(token)) return "blocked";
            if (text == null || text.trim().isEmpty()) return "nothing to say";
            ttsRate = (float) Math.max(0.5, Math.min(2.0, rate));
            ttsPitch = (float) Math.max(0.5, Math.min(2.0, pitch));
            final String say = text.length() > 3500 ? text.substring(0, 3500) : text;
            runOnUiThread(() -> {
                if (tts == null) {
                    ttsStatus = "starting";
                    ttsPending = say;
                    tts = new android.speech.tts.TextToSpeech(MainActivity.this, status -> {
                        if (status == android.speech.tts.TextToSpeech.SUCCESS && tts != null) {
                            int lang = tts.setLanguage(java.util.Locale.getDefault());
                            if (lang == android.speech.tts.TextToSpeech.LANG_MISSING_DATA
                                    || lang == android.speech.tts.TextToSpeech.LANG_NOT_SUPPORTED) {
                                ttsStatus = "unavailable: phone voice has no data for this language";
                                ttsPending = null;
                                return;
                            }
                            ttsReady = true;
                            ttsStatus = "ready";
                            if (ttsPending != null) { String p = ttsPending; ttsPending = null; speakNow(p); }
                        } else {
                            ttsStatus = "unavailable: no text-to-speech engine on this phone";
                            ttsPending = null;
                        }
                    });
                } else if (ttsReady) {
                    speakNow(say);
                } else if ("starting".equals(ttsStatus)) {
                    ttsPending = say;
                }
            });
            return ttsStatus;
        }

        private void speakNow(String text) {
            if (tts == null || !ttsReady) return;
            tts.setSpeechRate(ttsRate);
            tts.setPitch(ttsPitch);
            tts.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "bryar");
        }

        @JavascriptInterface
        public void stopSpeaking(String token) {
            if (!bridgeAllowed(token)) return;
            ttsPending = null;
            runOnUiThread(() -> { if (tts != null) tts.stop(); });
        }

        @JavascriptInterface
        public boolean isSpeaking(String token) {
            return bridgeAllowed(token) && tts != null && ttsReady && tts.isSpeaking();
        }

        @JavascriptInterface
        public String speechStatus(String token) {
            return bridgeAllowed(token) ? ttsStatus : "blocked";
        }
    }

    private boolean bridgeAllowed(String token) { return token != null && token.equals(bridgeToken); }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) filePickPending = savedInstanceState.getBoolean("filePickPending", false);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setTitle("");
        if (getActionBar() != null) getActionBar().hide();

        webView = new WebView(this);
        webView.setFitsSystemWindows(true);
        webView.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(), insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        setContentView(webView);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setSafeBrowsingEnabled(true);
        // 6.14 fit: honour the pages' width=device-width viewport, cap
        // system large-font zoom so layout never runs wider than the
        // phone, and disable pinch zoom (a stuck zoom clipped the
        // right edge in Earl's 2026-12-11 screenshot).
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(false);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        float fontScale = getResources().getConfiguration().fontScale;
        s.setTextZoom(Math.min(115, Math.max(100, Math.round(fontScale * 100))));
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);

        webView.addJavascriptInterface(new Saver(), "AndroidSaver");
        webView.addJavascriptInterface(new SystemBridge(), "AndroidSystem");
        webView.addJavascriptInterface(new Permissions(), "AndroidPermissions");
        webView.addJavascriptInterface(new RingtoneBridge(), "AndroidRingtone");
        webView.addJavascriptInterface(new WallpaperBridge(), "AndroidWallpaper");
        webView.addJavascriptInterface(new TransferBridge(), "AndroidTransfer");
        webView.addJavascriptInterface(new ScreenshareBridge(), "AndroidScreenshare");
        webView.addJavascriptInterface(new StorageBridge(), "AndroidStorage");
        webView.addJavascriptInterface(new LocalSourcesBridge(), "AndroidLocalSources");
        webView.addJavascriptInterface(new ShareBridge(), "AndroidShare");
        webView.addJavascriptInterface(new ExternalBridge(), "AndroidExternal");
        webView.addJavascriptInterface(new AiHttpBridge(), "AndroidAi");
        webView.addJavascriptInterface(new SpeechBridge(), "AndroidSpeech");
        webView.addJavascriptInterface(new InstallBridge(), "AndroidInstall");
        webView.addJavascriptInterface(new FilesBridge(), "AndroidFiles");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String url = request.getUrl() != null ? request.getUrl().toString() : "";
                if (!request.isForMainFrame()) return false;
                if (url.startsWith("file:///android_asset/") || url.equals("about:blank")) return false;
                if (url.startsWith("https://") || url.startsWith("http://")) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) {}
                }
                return true;
            }
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                pageReady = true;
                currentPageUrl = url == null ? "" : url;
                deliverPendingPickedMedia();
                if (url != null && (url.startsWith("file:///android_asset/index.html") || url.startsWith("file:///android_asset/studio.html"))) {
                    view.evaluateJavascript("window.__seraphiymBridgeToken='" + bridgeToken + "';", null);
                }
                deliverPendingShared();
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                boolean micGranted = Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
                boolean cameraGranted = Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
                boolean needsCamera = false;
                boolean needsMic = false;
                for (String resource : request.getResources()) {
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)) needsCamera = true;
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) needsMic = true;
                }
                if ((!needsCamera || cameraGranted) && (!needsMic || micGranted)) {
                    request.grant(request.getResources());
                } else {
                    // 6.13: ask only for what the page actually needs.
                    java.util.List<String> need = new ArrayList<>();
                    if (needsMic && !micGranted) need.add(Manifest.permission.RECORD_AUDIO);
                    if (needsCamera && !cameraGranted) need.add(Manifest.permission.CAMERA);
                    if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 8);
                    request.deny();
                }
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) { fileCallback.onReceiveValue(null); fileCallback = null; }
                fileCallback = callback;
                filePickPending = true;
                Intent intent = null;
                try { intent = params.createIntent(); } catch (Exception ignored) {}
                if (intent == null) {
                    intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    String[] types = params.getAcceptTypes();
                    if (types != null && types.length == 1 && types[0] != null && !types[0].isEmpty()) intent.setType(types[0]);
                    else {
                        intent.setType("*/*");
                        if (types != null && types.length > 1) intent.putExtra(Intent.EXTRA_MIME_TYPES, types);
                    }
                    if (params.getMode() == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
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

        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        webView.clearCache(true);
        boolean sharedIn = isShareIntent(getIntent());
        if (!handleOAuthIntent(getIntent())) webView.loadUrl("file:///android_asset/index.html?v=614");
        if (sharedIn) handleShareIntent(getIntent());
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
        String kind = "image", name = "", mime = null;
        try { mime = getContentResolver().getType(uri); } catch (Exception ignored) {}
        if (mime != null) {
            if (mime.startsWith("video/")) kind = "video";
            else if (mime.startsWith("audio/")) kind = "audio";
        }
        try { String path = uri.getLastPathSegment(); if (path != null) name = path; } catch (Exception ignored) {}
        try {
            if (kind.equals("image")) {
                BitmapFactory.Options o = new BitmapFactory.Options(); o.inJustDecodeBounds = true;
                InputStream is0 = getContentResolver().openInputStream(uri);
                BitmapFactory.decodeStream(is0, null, o); if (is0 != null) is0.close();
                int w = o.outWidth > 0 ? o.outWidth : 720, h = o.outHeight > 0 ? o.outHeight : 720;
                int sample = 1; while (Math.max(w, h) / sample > 720) sample *= 2;
                BitmapFactory.Options o2 = new BitmapFactory.Options(); o2.inSampleSize = sample;
                InputStream is = getContentResolver().openInputStream(uri);
                Bitmap bmp = BitmapFactory.decodeStream(is, null, o2); if (is != null) is.close();
                if (bmp == null) throw new Exception("could not read image");
                float scale = Math.min(1f, 720f / Math.max(bmp.getWidth(), bmp.getHeight()));
                Bitmap small = Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(bmp.getWidth() * scale)), Math.max(1, Math.round(bmp.getHeight() * scale)), true);
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                small.compress(Bitmap.CompressFormat.JPEG, 82, baos);
                pendingPickedDataUrl = "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                pendingPickedKind = "image"; pendingPickedName = name;
                if (small != bmp) small.recycle(); bmp.recycle();
            } else {
                InputStream in = getContentResolver().openInputStream(uri);
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192]; long total = 0; int n; boolean tooBig = false;
                while ((n = in.read(buf)) != -1) { total += n; if (total > RECOVER_MAX_BYTES) { tooBig = true; break; } baos.write(buf, 0, n); }
                in.close();
                if (tooBig) { runOnUiThread(() -> Toast.makeText(MainActivity.this, "That file is too large to attach after reopening — please pick it again.", Toast.LENGTH_LONG).show()); return; }
                String mt = mime != null ? mime : (kind.equals("video") ? "video/mp4" : "audio/mpeg");
                pendingPickedDataUrl = "data:" + mt + ";base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                pendingPickedKind = kind; pendingPickedName = name;
            }
            runOnUiThread(() -> Toast.makeText(MainActivity.this, "File attached.", Toast.LENGTH_SHORT).show());
            deliverPendingPickedMedia();
        } catch (Exception e) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this, "That file could not be read — please pick it again.", Toast.LENGTH_LONG).show());
        }
    }
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (handleOAuthIntent(intent)) return;
        if (isShareIntent(intent)) {
            // FileManager lives on index.html; go there first if needed.
            if (!currentPageUrl.startsWith("file:///android_asset/index.html")) {
                pageReady = false;
                webView.loadUrl("file:///android_asset/index.html?v=614");
            }
            handleShareIntent(intent);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 7 || requestCode == 8) {
            boolean mic = Build.VERSION.SDK_INT < 23
                || checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
            deliverJs("window.__seraphiymMicGranted && window.__seraphiymMicGranted(" + mic + ");");
            runOnUiThread(() -> Toast.makeText(MainActivity.this,
                mic ? "Microphone allowed for Seraphiym."
                    : "Microphone not allowed — voice typing stays off, typing still works.",
                Toast.LENGTH_SHORT).show());
        }
    }

    // ---- 6.13 share-receive / install helpers ----
    private boolean isShareIntent(Intent intent) {
        if (intent == null) return false;
        String a = intent.getAction();
        if (Intent.ACTION_SEND.equals(a) || Intent.ACTION_SEND_MULTIPLE.equals(a)) return true;
        if (Intent.ACTION_VIEW.equals(a)) {
            Uri d = intent.getData();
            return d != null && ("content".equals(d.getScheme()) || "file".equals(d.getScheme()));
        }
        return false;
    }

    private void handleShareIntent(Intent intent) {
        try {
            java.util.List<Uri> uris = new ArrayList<>();
            String action = intent.getAction();
            if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
                ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (list != null) uris.addAll(list);
            } else if (Intent.ACTION_SEND.equals(action)) {
                Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
                if (u != null) uris.add(u);
            } else if (Intent.ACTION_VIEW.equals(action)) {
                if (intent.getData() != null) uris.add(intent.getData());
            }
            String text = intent.getStringExtra(Intent.EXTRA_TEXT);
            String subject = intent.getStringExtra(Intent.EXTRA_SUBJECT);
            if (uris.isEmpty() && (text == null || text.isEmpty())) return;
            receiveUris(uris, text, subject);
        } catch (Exception e) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this,
                "That share could not be received: " + safe(e.getMessage()), Toast.LENGTH_LONG).show());
        }
    }

    // Copy each Uri into filesDir/inbox (the share grant is temporary), then
    // hand the page {name,type,dataUrl} / {name,type,text} via receiveShared.
    private void receiveUris(final java.util.List<Uri> uris, final String text, final String subject) {
        new Thread(() -> {
            JSONArray arr = new JSONArray();
            int kept = 0;
            try {
                for (Uri uri : uris) {
                    if (uri == null) continue;
                    String mime = null;
                    try { mime = getContentResolver().getType(uri); } catch (Exception ignored) {}
                    String name = displayName(uri);
                    if (name == null || name.isEmpty()) name = "shared-file" + extForMime(mime);
                    name = sanitizeFileName(name, "shared-file" + extForMime(mime));
                    File inbox = new File(getFilesDir(), "inbox");
                    if (!inbox.exists()) inbox.mkdirs();
                    File dest = uniqueFile(inbox, name);
                    long total = 0; boolean tooBig = false;
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    try (InputStream in = getContentResolver().openInputStream(uri);
                         FileOutputStream out = new FileOutputStream(dest)) {
                        if (in == null) throw new Exception("could not open " + name);
                        byte[] buf = new byte[8192]; int n;
                        while ((n = in.read(buf)) != -1) {
                            total += n; out.write(buf, 0, n);
                            if (total <= RECOVER_MAX_BYTES) baos.write(buf, 0, n);
                            else tooBig = true;
                        }
                    }
                    kept++;
                    JSONObject o = new JSONObject();
                    o.put("name", dest.getName());
                    o.put("type", mime == null ? mimeForName(dest.getName()) : mime);
                    if (tooBig) {
                        o.put("text", dest.getName() + " is " + total + " bytes — too large to hand "
                            + "to the page in one piece, so it is kept in Seraphiym's inbox folder "
                            + "on this phone instead. Pick it with Pick files to work with it here.");
                        o.put("name", dest.getName() + ".note.txt");
                        o.put("type", "text/plain");
                    } else {
                        o.put("dataUrl", "data:" + (mime == null ? "application/octet-stream" : mime)
                            + ";base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP));
                    }
                    arr.put(o);
                }
                if (text != null && !text.isEmpty()) {
                    JSONObject o = new JSONObject();
                    String name = (subject == null || subject.trim().isEmpty())
                        ? "shared-text.txt" : sanitizeFileName(subject.trim(), "shared-text.txt");
                    if (!name.toLowerCase().endsWith(".txt")) name += ".txt";
                    o.put("name", name); o.put("type", "text/plain"); o.put("text", text);
                    arr.put(o); kept++;
                }
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this,
                    "A shared file could not be received: " + safe(e.getMessage()),
                    Toast.LENGTH_LONG).show());
            }
            if (arr.length() == 0) return;
            final String js = "window.FileManager && FileManager.receiveShared(" + arr.toString() + ");";
            final int count = kept;
            runOnUiThread(() -> {
                Toast.makeText(MainActivity.this,
                    "Received " + count + " item(s) into Seraphiym File Manager.",
                    Toast.LENGTH_SHORT).show();
                if (pageReady && currentPageUrl.startsWith("file:///android_asset/index.html")) {
                    webView.evaluateJavascript(js, null);
                } else {
                    pendingSharedJs = js;
                    if (!currentPageUrl.startsWith("file:///android_asset/index.html") && webView != null) {
                        pageReady = false;
                        webView.loadUrl("file:///android_asset/index.html?v=614");
                    }
                }
            });
        }).start();
    }

    private void deliverPendingShared() {
        if (!pageReady || pendingSharedJs == null || webView == null) return;
        if (!currentPageUrl.startsWith("file:///android_asset/index.html")) return;
        final String js = pendingSharedJs; pendingSharedJs = null;
        runOnUiThread(() -> { try { webView.evaluateJavascript(js, null); } catch (Exception ignored) {} });
    }

    private void deliverJs(final String js) {
        runOnUiThread(() -> {
            try { if (webView != null && pageReady) webView.evaluateJavascript(js, null); }
            catch (Exception ignored) {}
        });
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) return c.getString(i);
            }
        } catch (Exception ignored) {}
        try { return uri.getLastPathSegment(); } catch (Exception ignored) { return null; }
    }

    private static String sanitizeFileName(String name, String fallback) {
        String n = name == null ? "" : name.trim();
        int slash = Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\'));
        if (slash >= 0) n = n.substring(slash + 1);
        n = n.replaceAll("[\\x00-\\x1F]", "").trim();
        if (n.isEmpty() || n.equals(".") || n.equals("..")) return fallback;
        if (n.length() > 120) n = n.substring(n.length() - 120);
        return n;
    }

    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            f = new File(dir, stem + " (" + i + ")" + ext);
            if (!f.exists()) return f;
        }
        return new File(dir, System.currentTimeMillis() + "-" + name);
    }

    private File writeBridgeFile(String root, String name, byte[] data) throws Exception {
        File dir = new File(getFilesDir(), root);
        if (!dir.exists()) dir.mkdirs();
        File f = new File(dir, sanitizeFileName(name, "shared-file"));
        try (FileOutputStream out = new FileOutputStream(f)) { out.write(data); }
        return f;
    }

    private static String mimeForName(String name) {
        String n = name == null ? "" : name.toLowerCase();
        if (n.endsWith(".apk")) return "application/vnd.android.package-archive";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".wav")) return "audio/wav";
        if (n.endsWith(".m4a")) return "audio/mp4";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".txt") || n.endsWith(".md")) return "text/plain";
        return "application/octet-stream";
    }

    private static String extForMime(String mime) {
        if (mime == null) return "";
        if (mime.equals("application/vnd.android.package-archive")) return ".apk";
        if (mime.equals("application/json")) return ".json";
        if (mime.startsWith("audio/")) return ".mp3";
        if (mime.startsWith("video/")) return ".mp4";
        if (mime.startsWith("image/")) return ".jpg";
        if (mime.startsWith("text/")) return ".txt";
        return "";
    }

    private void openInstallSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName()));
            startActivityForResult(i, 47);
        } catch (Exception e) {
            Toast.makeText(MainActivity.this,
                "Could not open install settings: " + safe(e.getMessage())
                + " — Settings, Apps, Special access, Install unknown apps.",
                Toast.LENGTH_LONG).show();
        }
    }

    private void launchInstaller(File apk) {
        try {
            Uri uri = SeraphiymFileProvider.uriFor("inbox", apk.getName());
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(MainActivity.this,
                "Android's installer could not open: " + safe(e.getMessage()),
                Toast.LENGTH_LONG).show();
        }
    }
    private boolean handleOAuthIntent(Intent intent) {
        try {
            Uri data = intent != null ? intent.getData() : null;
            if (data != null && "seraphiym".equals(data.getScheme()) && "auth".equals(data.getHost())) {
                String payload = data.getQueryParameter("oauth");
                if (payload != null && !payload.isEmpty() && webView != null) {
                    webView.loadUrl("file:///android_asset/index.html?v=614#oauth=" + Uri.encode(payload));
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }
    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String json(String value) {
        return safe(value).replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
