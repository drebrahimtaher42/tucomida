package food.tucomida.pos;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.MimeTypeMap;
import android.webkit.URLUtil;
import android.webkit.WebView;
import android.widget.Toast;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import org.json.JSONObject;

/**
 * Saves what TuComida POS downloads into the device's Downloads folder.
 *  - http(s) links: Android's DownloadManager, with the session cookie;
 *  - blob: / data: links (CSV reports, JSON backups, etc.): read inside the page
 *    and handed over as base64.
 * Android 9 and older need the storage permission first; Android 10+ need nothing.
 */
public class TucomidaDownloads implements DownloadListener {

    private static final int REQ_STORAGE = 9101;

    private final Activity activity;
    private final WebView webView;
    private Runnable pendingAfterPermission;

    public TucomidaDownloads(Activity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;
    }

    @Override
    public void onDownloadStart(String url, String userAgent, String contentDisposition, String mimeType, long contentLength) {
        if (url == null) {
            return;
        }
        if (url.startsWith("blob:")) {
            fetchBlobInPage(url);
        } else if (url.startsWith("data:")) {
            saveDataUrl(url, null);
        } else {
            enqueueDownload(url, userAgent, contentDisposition, mimeType);
        }
    }

    private void enqueueDownload(final String url, final String userAgent, final String contentDisposition, final String mimeType) {
        withStoragePermission(() -> {
            try {
                String name = URLUtil.guessFileName(url, contentDisposition, mimeType);
                DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
                String cookies = CookieManager.getInstance().getCookie(url);
                if (cookies != null) {
                    req.addRequestHeader("Cookie", cookies);
                }
                req.addRequestHeader("User-Agent", userAgent);
                if (mimeType != null && !mimeType.isEmpty()) {
                    req.setMimeType(mimeType);
                }
                req.setTitle(name);
                req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
                DownloadManager dm = (DownloadManager) activity.getSystemService(Context.DOWNLOAD_SERVICE);
                dm.enqueue(req);
                toast(activity.getString(R.string.downloading));
            } catch (Exception e) {
                toast(activity.getString(R.string.download_failed));
            }
        });
    }

    /** blob: URLs only exist inside the page, so read the bytes there and send them back as a data URL. */
    private void fetchBlobInPage(String blobUrl) {
        String js = "(function(){var n=window.__tcDownloadName||null;window.__tcDownloadName=null;"
            + "var x=new XMLHttpRequest();x.open('GET'," + JSONObject.quote(blobUrl) + ",true);x.responseType='blob';"
            + "x.onload=function(){var r=new FileReader();r.onloadend=function(){"
            + TucomidaNative.NAME + ".saveDataUrl(String(r.result),n);};r.readAsDataURL(x.response);};"
            + "x.onerror=function(){" + TucomidaNative.NAME + ".saveDataUrl('',n);};x.send();})();";
        webView.post(() -> webView.evaluateJavascript(js, null));
    }

    /** data:[<mime>][;base64],<payload>; called from TucomidaNative on a background thread. */
    public void saveDataUrl(final String dataUrl, final String nameHint) {
        final int comma = dataUrl.indexOf(',');
        if (!dataUrl.startsWith("data:") || comma < 0) {
            toast(activity.getString(R.string.download_failed));
            return;
        }
        String header = dataUrl.substring(5, comma);
        String payload = dataUrl.substring(comma + 1);
        boolean base64 = header.endsWith(";base64");
        String mime = (base64 ? header.substring(0, header.length() - 7) : header);
        int semi = mime.indexOf(';');
        if (semi >= 0) {
            mime = mime.substring(0, semi);
        }
        if (mime.isEmpty()) {
            mime = "application/octet-stream";
        }
        final String finalMime = mime;
        final byte[] bytes;
        try {
            bytes = base64 ? Base64.decode(payload, Base64.DEFAULT) : Uri.decode(payload).getBytes("UTF-8");
        } catch (Exception e) {
            toast(activity.getString(R.string.download_failed));
            return;
        }
        final String name = fileName(nameHint, finalMime);
        withStoragePermission(() -> new Thread(() -> {
            try {
                writeToDownloads(name, finalMime, bytes);
                toast(activity.getString(R.string.saved_to_downloads, name));
            } catch (IOException e) {
                toast(activity.getString(R.string.download_failed));
            }
        }).start());
    }

    private static String fileName(String hint, String mime) {
        String ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
        if (hint != null && !hint.trim().isEmpty() && !hint.contains("/") && !hint.contains("\\") && !hint.startsWith(".")) {
            return hint.trim();
        }
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        return "tucomida-" + stamp + (ext != null ? "." + ext : "");
    }

    private void writeToDownloads(String name, String mime, byte[] bytes) throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = activity.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                throw new IOException("MediaStore insert failed");
            }
            try (OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) {
                    throw new IOException("no output stream");
                }
                out.write(bytes);
            }
        } else {
            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("cannot create Downloads");
            }
            File file = new File(dir, name);
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(bytes);
            }
            MediaScannerConnection.scanFile(activity, new String[] { file.getAbsolutePath() }, new String[] { mime }, null);
        }
    }

    private void withStoragePermission(Runnable action) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            || ContextCompat.checkSelfPermission(activity, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
            activity.runOnUiThread(action);
            return;
        }
        activity.runOnUiThread(() -> {
            pendingAfterPermission = action;
            ActivityCompat.requestPermissions(activity, new String[] { Manifest.permission.WRITE_EXTERNAL_STORAGE }, REQ_STORAGE);
        });
    }

    /** Returns true when the result was ours. */
    public boolean onPermissionResult(int requestCode, int[] grantResults) {
        if (requestCode != REQ_STORAGE) {
            return false;
        }
        Runnable action = pendingAfterPermission;
        pendingAfterPermission = null;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED && action != null) {
            action.run();
        } else {
            toast(activity.getString(R.string.storage_denied));
        }
        return true;
    }

    private void toast(final String message) {
        activity.runOnUiThread(() -> Toast.makeText(activity, message, Toast.LENGTH_LONG).show());
    }
}
