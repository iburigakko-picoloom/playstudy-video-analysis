package jp.playstudy.apk;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.AssetFileDescriptor;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.ConsoleMessage;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebResourceError;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebSettings;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.util.Log;

import androidx.webkit.WebViewAssetLoader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.FileInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class MainActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String ORIGIN = "https://" + HOST;
    private static final int PICK_VIDEO = 1001;
    private static final int PICK_WEB_FILE = 1002;
    private static final Pattern RANGE = Pattern.compile("bytes=(\\d+)-(\\d*)");
    private WebView webView;
    private WebViewAssetLoader assetLoader;
    private LocalMediaServer mediaServer;
    private ValueCallback<Uri[]> webFileCallback;
    private String pendingRelinkId = "";
    private final ExecutorService metadataExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService indexExecutor = Executors.newSingleThreadExecutor();
    private volatile FrameTimes frameTimes;
    private MediaMetadataRetriever previewDecoder;
    private String previewSource;
    private final android.util.LruCache<Integer, byte[]> previewCache =
            new android.util.LruCache<Integer, byte[]>(3 * 1024 * 1024) {
                @Override protected int sizeOf(Integer key, byte[] value) { return value.length; }
            };

    private synchronized void closePreviewDecoder() {
        previewCache.evictAll();
        if (previewDecoder != null) {
            try { previewDecoder.release(); } catch (Exception ignored) { }
        }
        previewDecoder = null;
        previewSource = null;
    }

    // WebView calls this on a loader thread. Only explicitly registered videos are readable.
    private synchronized WebResourceResponse previewFrame(Uri url) {
        FrameTimes times = frameTimes;
        if (isDestroyed() || times == null || times.pts.length == 0 ||
                !times.id.equals(url.getLastPathSegment())) return errorResponse(404);
        String uri = getPreferences(MODE_PRIVATE).getString("media:" + times.id, null);
        if (uri == null) return errorResponse(404);
        Bitmap frame = null;
        try {
            double seconds = Double.parseDouble(url.getQueryParameter("at"));
            if (!Double.isFinite(seconds) || seconds < 0) return errorResponse(400);
            int index = times.indexAt(seconds);
            if (!uri.equals(previewSource)) {
                closePreviewDecoder();
                previewDecoder = new MediaMetadataRetriever();
                previewDecoder.setDataSource(this, Uri.parse(uri));
                previewSource = uri;
            }
            byte[] bytes = previewCache.get(index);
            if (bytes == null) {
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    try { frame = previewDecoder.getFrameAtIndex(index); }
                    catch (RuntimeException unsupportedIndex) {
                        Log.d("PlayStudy", "Using presentation time for frame extraction");
                    }
                }
                if (frame == null) frame = previewDecoder.getFrameAtTime(times.pts[index], MediaMetadataRetriever.OPTION_CLOSEST);
                if (frame == null) return errorResponse(404);
                int largest = Math.max(frame.getWidth(), frame.getHeight());
                if (largest > 1440) {
                    Bitmap scaled = Bitmap.createScaledBitmap(frame,
                            Math.max(1, frame.getWidth() * 1440 / largest),
                            Math.max(1, frame.getHeight() * 1440 / largest), true);
                    frame.recycle();
                    frame = scaled;
                }
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                if (!frame.compress(Bitmap.CompressFormat.JPEG, 88, buffer)) return errorResponse(500);
                bytes = buffer.toByteArray();
                previewCache.put(index, bytes);
            }
            return new WebResourceResponse("image/jpeg", null, 200, "OK",
                    java.util.Collections.singletonMap("Cache-Control","no-store"), new ByteArrayInputStream(bytes));
        } catch (Exception error) {
            Log.w("PlayStudy", "Could not extract requested frame", error);
            return errorResponse(500);
        } finally {
            if (frame != null) frame.recycle();
        }
    }
    private volatile String indexKey = "";

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        assetLoader = new WebViewAssetLoader.Builder()
                .setDomain(HOST)
                .addPathHandler("/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();
        try { mediaServer = new LocalMediaServer(this); }
        catch (IOException error) { Log.e("PlayStudy", "Could not start local media server", error); }
        webView = new WebView(this);
        webView.setBackgroundColor(Color.BLACK);
        webView.getSettings().setJavaScriptEnabled(true);
        webView.getSettings().setDomStorageEnabled(true);
        webView.getSettings().setDatabaseEnabled(true);
        webView.getSettings().setAllowFileAccess(false);
        // Only previously selected content URIs are allowed by shouldInterceptRequest.
        webView.getSettings().setAllowContentAccess(true);
        webView.getSettings().setMediaPlaybackRequiresUserGesture(false);
        // The loopback media server is local to this device, but uses HTTP.
        webView.getSettings().setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        webView.addJavascriptInterface(new NativeBridge(), "PlayStudyNative");
        webView.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if (mediaServer != null && mediaServer.accepts(url)) return null;
                if ("content".equals(url.getScheme())
                        && getPreferences(MODE_PRIVATE).getAll().containsValue(url.toString())) return null;
                if (!"https".equals(url.getScheme()) || !HOST.equals(url.getHost())) {
                    if ("blob".equals(url.getScheme()) || "data".equals(url.getScheme())) return null;
                    return errorResponse(403);
                }
                String path = url.getPath();
                if (path != null && path.startsWith("/frame-preview/")) return previewFrame(url);
                if (path != null && path.startsWith("/native-media/")) {
                    Log.d("PlayStudy", "Media request " + request.getMethod() + " " + path);
                    String range = null;
                    for (Map.Entry<String, String> header : request.getRequestHeaders().entrySet()) {
                        if ("range".equalsIgnoreCase(header.getKey())) range = header.getValue();
                    }
                    return mediaResponse(path.substring("/native-media/".length()), range);
                }
                WebResourceResponse response = assetLoader.shouldInterceptRequest(url);
                return response != null ? response : errorResponse(404);
            }

            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                Log.w("PlayStudy", "Web resource error: " + request.getUrl() + " " + error.getDescription());
            }

            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if ("https".equals(url.getScheme()) && HOST.equals(url.getHost())) return false;
                if (request.isForMainFrame() && ("https".equals(url.getScheme()) || "http".equals(url.getScheme()))) {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, url)); } catch (Exception ignored) { }
                }
                return true;
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onConsoleMessage(ConsoleMessage message) {
                Log.d("PlayStudy", "JS " + message.messageLevel() + ": " + message.message());
                return true;
            }
            @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (webFileCallback != null) webFileCallback.onReceiveValue(null);
                webFileCallback = callback;
                try {
                    Intent intent = params.createIntent();
                    startActivityForResult(intent, PICK_WEB_FILE);
                } catch (Exception error) {
                    webFileCallback = null;
                    callback.onReceiveValue(null);
                }
                return true;
            }
        });
        attachSafeWebView();
        webView.loadUrl(ORIGIN + "/playstudy/index.html");
    }

    private void attachSafeWebView() {
        if (android.os.Build.VERSION.SDK_INT < 30) {
            // These versions already fit the content view inside the system bars.
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                WindowManager.LayoutParams params = getWindow().getAttributes();
                params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER;
                getWindow().setAttributes(params);
            }
            setContentView(webView);
            return;
        }
        getWindow().setDecorFitsSystemWindows(false);
        WindowManager.LayoutParams params = getWindow().getAttributes();
        params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        getWindow().setAttributes(params);
        FrameLayout viewport = new FrameLayout(this);
        viewport.setBackgroundColor(Color.BLACK);
        viewport.addView(webView, new FrameLayout.LayoutParams(-1, -1));
        viewport.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets edges = insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            android.graphics.Insets keyboard = insets.getInsets(WindowInsets.Type.ime());
            int bottom = Math.max(edges.bottom, keyboard.bottom);
            view.setPadding(edges.left, edges.top, edges.right, bottom);
            // The WebView has been resized. Pass only the remaining insets to its CSS viewport.
            return insets.inset(edges.left, edges.top, edges.right, bottom);
        });
        setContentView(viewport);
        viewport.requestApplyInsets();
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
    }

    @Override public void onBackPressed() {
        webView.evaluateJavascript("(function(){const d=document.querySelector('dialog[open]');if(d){d.close();return 'handled'}if(state.screen==='researchDetail'){route('research');return 'handled'}if(state.screen!=='library'){route('library');return 'handled'}return 'exit'})()",
                result -> { if ("\"exit\"".equals(result)) finish(); });
    }

    @Override protected void onDestroy() {
        closePreviewDecoder();
        indexKey = "";
        indexExecutor.shutdownNow();
        metadataExecutor.shutdownNow();
        if (mediaServer != null) mediaServer.close();
        webView.removeJavascriptInterface("PlayStudyNative");
        webView.destroy();
        super.onDestroy();
    }

    private final class NativeBridge {
        @JavascriptInterface public boolean hasFramePreview() { return true; }
        @JavascriptInterface public synchronized void prepareFrames(String id) {
            String uri = getPreferences(MODE_PRIVATE).getString("media:" + id, null);
            if (uri == null) return;
            String key = id + "\n" + uri;
            if (key.equals(indexKey)) return;
            indexKey = key;
            frameTimes = null;
            indexExecutor.execute(() -> {
                FrameTimes result;
                try {
                    result = FrameTimes.read(MainActivity.this, id, Uri.parse(uri), () -> !key.equals(indexKey));
                } catch (Exception error) {
                    result = new FrameTimes(id, new long[0]);
                }
                synchronized (this) {
                    if (key.equals(indexKey)) frameTimes = result;
                }
            });
        }

        @JavascriptInterface public double adjacentFrame(String id, double seconds, int direction, double duration) {
            FrameTimes times = frameTimes;
            if (times == null || !times.id.equals(id)) return -1;
            if (times.pts.length == 0) return -2;
            return times.step(seconds, direction < 0 ? -1 : 1, duration);
        }
        @JavascriptInterface public void pickVideos(String relinkId) {
            runOnUiThread(() -> {
                pendingRelinkId = relinkId == null ? "" : relinkId;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("video/*");
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, pendingRelinkId.isEmpty());
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                try { startActivityForResult(intent, PICK_VIDEO); }
                catch (Exception error) { pendingRelinkId = ""; }
            });
        }

        @JavascriptInterface public String mediaUrl(String id) {
            return mediaServer == null ? "" : mediaServer.urlFor(id);
        }

        @JavascriptInterface public String contentUrl(String id) {
            String uri = getPreferences(MODE_PRIVATE).getString("media:" + id, null);
            return uri == null ? "" : uri;
        }

        @JavascriptInterface public void setPlayerOrientation(boolean player) {
            runOnUiThread(() -> setRequestedOrientation(player
                    ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED));
        }

        @JavascriptInterface public boolean hasMedia(String id) {
            if (mediaServer == null) return false;
            String uri = getPreferences(MODE_PRIVATE).getString("media:" + id, null);
            if (uri == null) return false;
            try {
                getContentResolver().openAssetFileDescriptor(Uri.parse(uri), "r").close();
                return true;
            } catch (Exception error) {
                return false;
            }
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK_WEB_FILE) {
            if (webFileCallback != null) {
                webFileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data));
                webFileCallback = null;
            }
            return;
        }
        if (requestCode != PICK_VIDEO) return;
        final String relinkId = pendingRelinkId;
        pendingRelinkId = "";
        if (resultCode != RESULT_OK || data == null) return;
        JSONArray items = new JSONArray();
        if (data.getClipData() != null) {
            for (int index = 0; index < data.getClipData().getItemCount(); index++) {
                addPickedVideo(items, data.getClipData().getItemAt(index).getUri(), relinkId);
                if (!relinkId.isEmpty()) break;
            }
        } else if (data.getData() != null) {
            addPickedVideo(items, data.getData(), relinkId);
        }
        if (items.length() > 0) {
            webView.evaluateJavascript("window.playStudyNativeFilesSelected(" + items + "," + JSONObject.quote(relinkId) + ")", result -> {
                for (int index = 0; index < items.length(); index++) {
                    JSONObject item = items.optJSONObject(index);
                    if (item == null) continue;
                    String id = item.optString("id");
                    String uri = getPreferences(MODE_PRIVATE).getString("media:" + id, null);
                    if (uri != null) metadataExecutor.execute(() -> loadVideoMetadata(id, Uri.parse(uri)));
                }
            });
        } else {
            webView.evaluateJavascript("toast('動画を参照できません。ファイルアプリから選んでください')", null);
        }
    }

    private void loadVideoMetadata(String id, Uri uri) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        JSONObject result = new JSONObject();
        try {
            result.put("id", id);
            retriever.setDataSource(this, uri);
            String duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (duration != null) result.put("durationSeconds", Long.parseLong(duration) / 1000.0);
            Bitmap frame;
            if (android.os.Build.VERSION.SDK_INT >= 27) {
                int width = 480;
                String w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                String h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                int height = 270;
                if (w != null && h != null && Integer.parseInt(w) > 0) {
                    height = Math.max(1, Math.round(480f * Integer.parseInt(h) / Integer.parseInt(w)));
                }
                frame = retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, width, height);
            } else {
                frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            if (frame != null) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                frame.compress(Bitmap.CompressFormat.JPEG, 70, output);
                frame.recycle();
                result.put("poster", "data:image/jpeg;base64," + Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP));
            }
        } catch (Exception error) {
            android.util.Log.w("PlayStudy", "Could not read video metadata", error);
        } finally {
            try { retriever.release(); } catch (Exception ignored) { }
        }
        runOnUiThread(() -> {
            if (!isFinishing() && !isDestroyed()) {
                webView.evaluateJavascript("window.playStudyNativeMetadata?.(" + result + ")", null);
            }
        });
    }

    private void addPickedVideo(JSONArray items, Uri uri, String relinkId) {
        try {
            boolean persistent = true;
            try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
            catch (SecurityException error) {
                // Some document providers allow this selection but not a durable grant.
                persistent = false;
                Log.w("PlayStudy", "Video provider did not grant persistent access: " + uri);
            }
            try (AssetFileDescriptor ignored = getContentResolver().openAssetFileDescriptor(uri, "r")) {
                if (ignored == null) throw new IOException("Selected video cannot be opened");
            }
            String id = relinkId.isEmpty() ? "v-" + UUID.randomUUID() : relinkId;
            String name = "動画";
            String type = getContentResolver().getType(uri);
            try (Cursor cursor = getContentResolver().query(uri,
                    new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) name = cursor.getString(0);
            }
            getPreferences(MODE_PRIVATE).edit().putString("media:" + id, uri.toString()).apply();
            JSONObject item = new JSONObject();
            item.put("id", id);
            item.put("name", name == null ? "動画" : name);
            item.put("type", type == null ? "video/mp4" : type);
            item.put("persistent", persistent);
            items.put(item);
        } catch (Exception error) {
            Log.w("PlayStudy", "Selected video cannot be opened: " + uri, error);
        }
    }

    private WebResourceResponse mediaResponse(String id, String rangeHeader) {
        String rawUri = getPreferences(MODE_PRIVATE).getString("media:" + id, null);
        if (rawUri == null) return errorResponse(404);
        try {
            Uri uri = Uri.parse(rawUri);
            AssetFileDescriptor descriptor = getContentResolver().openAssetFileDescriptor(uri, "r");
            if (descriptor == null) return errorResponse(404);
            long length = descriptor.getLength();
            if (length < 0) {
                try (Cursor cursor = getContentResolver().query(uri,
                        new String[]{OpenableColumns.SIZE}, null, null, null)) {
                    if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) length = cursor.getLong(0);
                }
            }
            long start = 0;
            long end = length > 0 ? length - 1 : -1;
            boolean partial = rangeHeader != null;
            if (partial) {
                Matcher match = RANGE.matcher(rangeHeader.trim());
                if (!match.matches() || length <= 0) { descriptor.close(); return errorResponse(416); }
                start = Long.parseLong(match.group(1));
                if (!match.group(2).isEmpty()) end = Math.min(end, Long.parseLong(match.group(2)));
                if (start >= length || end < start) { descriptor.close(); return errorResponse(416); }
            }
            InputStream input = new FileInputStream(descriptor.getFileDescriptor());
            long skip = descriptor.getStartOffset() + start;
            while (skip > 0) {
                long skipped = input.skip(skip);
                if (skipped <= 0) {
                    if (input.read() == -1) throw new IOException("Unable to seek to video range");
                    skipped = 1;
                }
                skip -= skipped;
            }
            long remaining = length > 0 ? end - start + 1 : Long.MAX_VALUE;
            InputStream stream = new FilterInputStream(input) {
                long left = remaining;
                @Override public int read() throws IOException {
                    if (left <= 0) return -1;
                    int result = super.read();
                    if (result >= 0) left--;
                    return result;
                }
                @Override public int read(byte[] buffer, int offset, int count) throws IOException {
                    if (left <= 0) return -1;
                    int result = super.read(buffer, offset, (int) Math.min(count, left));
                    if (result > 0) left -= result;
                    return result;
                }
                @Override public void close() throws IOException {
                    try { super.close(); } finally { descriptor.close(); }
                }
            };
            Map<String, String> headers = new HashMap<>();
            headers.put("Accept-Ranges", "bytes");
            headers.put("Cache-Control", "no-store");
            if (length > 0) headers.put("Content-Length", String.valueOf(remaining));
            if (partial) headers.put("Content-Range", "bytes " + start + "-" + end + "/" + length);
            String mime = getContentResolver().getType(uri);
            headers.put("Content-Type", mime == null ? "video/mp4" : mime);
            Log.d("PlayStudy", "Media response " + (partial ? 206 : 200) + " length=" + length + " range=" + rangeHeader);
            return new WebResourceResponse(mime == null ? "video/mp4" : mime, null,
                    partial ? 206 : 200, partial ? "Partial Content" : "OK", headers, stream);
        } catch (Exception error) {
            Log.w("PlayStudy", "Media response failed for " + id, error);
            return errorResponse(404);
        }
    }

    private static WebResourceResponse errorResponse(int code) {
        return new WebResourceResponse("text/plain", "UTF-8", code,
                code == 416 ? "Range Not Satisfiable" : code == 403 ? "Forbidden" : "Not Found",
                new HashMap<>(), new ByteArrayInputStream(new byte[0]));
    }
}
