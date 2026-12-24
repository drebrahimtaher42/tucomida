package food.tucomida.pos;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.net.Uri;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import com.getcapacitor.Bridge;
import com.getcapacitor.BridgeWebViewClient;
import java.util.List;
import java.util.Locale;

/**
 * Capacitor's client plus:
 *  - network failures on main-frame loads show www/offline.html (with the failed URL);
 *  - remembers whether this device uses /cashier/ or /owner/;
 *  - routes tel:, mailto:, whatsapp:, intent:, and external hosts to system apps;
 *  - injects TucomidaNative.PAGE_SCRIPT on every page load.
 */
public class TucomidaWebViewClient extends BridgeWebViewClient {

    public interface UrlChangeListener {
        void onUrlChanged(String url);
    }

    public static final String LOCAL = "file:///android_asset/public/";
    public static final String HOST = "tucomida-pos.web.app";
    public static final String AUTH_HOST = "tucomida-pos.firebaseapp.com";
    public static final String PORTAL = "https://" + HOST + "/";

    private static final String PREFS_NAME = "tucomida";
    private static final String PREF_PANEL = "panel";

    private final UrlChangeListener urlChangeListener;
    private boolean clearHistoryOnNextLoad = false;

    public TucomidaWebViewClient(Bridge bridge, UrlChangeListener urlChangeListener) {
        super(bridge);
        this.urlChangeListener = urlChangeListener;
    }

    private void notifyUrl(String url) {
        if (urlChangeListener != null) {
            urlChangeListener.onUrlChanged(url);
        }
    }

    @Override
    public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
        super.onReceivedError(view, request, error);
        if (!request.isForMainFrame()) {
            return;
        }
        int code = error.getErrorCode();
        boolean network = code == WebViewClient.ERROR_HOST_LOOKUP
            || code == WebViewClient.ERROR_CONNECT
            || code == WebViewClient.ERROR_TIMEOUT
            || code == WebViewClient.ERROR_IO;
        Uri failed = request.getUrl();
        if (!network || isLocalPage(failed)) {
            return;
        }
        String home = homeUrl(view.getContext());
        String page = LOCAL + "offline.html?u=" + Uri.encode(failed.toString())
            + (home != null ? "&home=" + Uri.encode(home) : "");
        notifyUrl(page);
        view.loadUrl(page);
    }

    private static boolean isLocalPage(Uri uri) {
        return uri != null && uri.toString().startsWith(LOCAL);
    }

    private static boolean isInternalHost(Uri uri) {
        if (uri == null || uri.getHost() == null) {
            return false;
        }
        String host = uri.getHost().toLowerCase(Locale.US);
        return HOST.equals(host) || AUTH_HOST.equals(host);
    }

    private static boolean isExternalScheme(Uri uri) {
        if (uri == null || uri.getScheme() == null) {
            return false;
        }
        String scheme = uri.getScheme().toLowerCase(Locale.US);
        return "tel".equals(scheme)
            || "mailto".equals(scheme)
            || "whatsapp".equals(scheme)
            || "intent".equals(scheme)
            || "sms".equals(scheme);
    }

    @Override
    public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
        Uri uri = request.getUrl();
        if (isLocalPage(uri)) {
            return false; // chooser <-> offline page stay inside the app
        }
        if (isExternalScheme(uri) || (uri != null && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) && !isInternalHost(uri))) {
            openExternalIntent(view.getContext(), uri);
            return true;
        }
        return super.shouldOverrideUrlLoading(view, request);
    }

    private static void openExternalIntent(Context context, Uri uri) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(context, context.getString(R.string.external_app_missing), Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(context, context.getString(R.string.external_app_missing), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
        if (isLocalPage(request.getUrl())) {
            return null; // let the WebView read bundled APK assets directly
        }
        return super.shouldInterceptRequest(view, request);
    }

    public static String homeUrl(Context context) {
        String panel = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(PREF_PANEL, null);
        return panel == null ? null : PORTAL + panel;
    }

    public static void clearPanel(Context context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().remove(PREF_PANEL).apply();
    }

    public static boolean isLoginUrl(String url) {
        if (url == null) {
            return false;
        }
        Uri uri = Uri.parse(url);
        if (!HOST.equalsIgnoreCase(uri.getHost())) {
            return false;
        }
        List<String> segs = uri.getPathSegments();
        return !segs.isEmpty() && "login".equalsIgnoreCase(segs.get(0));
    }

    public static boolean isStaffPanelUrl(String url) {
        if (url == null) {
            return false;
        }
        Uri uri = Uri.parse(url);
        if (!HOST.equalsIgnoreCase(uri.getHost())) {
            return false;
        }
        List<String> segs = uri.getPathSegments();
        if (segs.isEmpty()) {
            return false;
        }
        String first = segs.get(0).toLowerCase(Locale.US);
        return "cashier".equals(first) || "owner".equals(first);
    }

    public static boolean isChooserUrl(String url) {
        if (url == null) {
            return false;
        }
        String chooser = LOCAL + "index.html";
        return url.equals(chooser) || url.startsWith(chooser + "?") || url.startsWith(chooser + "#");
    }

    public static boolean isOfflineUrl(String url) {
        if (url == null) {
            return false;
        }
        String offline = LOCAL + "offline.html";
        return url.equals(offline) || url.startsWith(offline + "?") || url.startsWith(offline + "#");
    }

    public void openRoleChooser(WebView view) {
        view.stopLoading();
        clearPanel(view.getContext());
        clearHistoryOnNextLoad = true;
        String chooser = LOCAL + "index.html";
        notifyUrl(chooser);
        view.loadUrl(chooser);
    }

    private static void rememberPanel(Context context, String url) {
        if (url == null) {
            return;
        }
        Uri uri = Uri.parse(url);
        if (!HOST.equalsIgnoreCase(uri.getHost()) || uri.getPathSegments().isEmpty()) {
            return;
        }
        String first = uri.getPathSegments().get(0).toLowerCase(Locale.US);
        if ("cashier".equals(first) || "owner".equals(first)) {
            String value = first + "/";
            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            if (!value.equals(prefs.getString(PREF_PANEL, null))) {
                prefs.edit().putString(PREF_PANEL, value).apply();
            }
        }
    }

    @Override
    public void onPageStarted(WebView view, String url, Bitmap favicon) {
        super.onPageStarted(view, url, favicon);
        notifyUrl(url);
    }

    @Override
    public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
        super.doUpdateVisitedHistory(view, url, isReload);
        rememberPanel(view.getContext(), url);
        notifyUrl(url);
    }

    @Override
    public void onPageFinished(WebView view, String url) {
        super.onPageFinished(view, url);
        MainActivity.firstPageShown = true;
        rememberPanel(view.getContext(), url);
        if (clearHistoryOnNextLoad && isChooserUrl(url)) {
            clearHistoryOnNextLoad = false;
            view.clearHistory();
        }
        notifyUrl(url);
        view.evaluateJavascript(TucomidaNative.PAGE_SCRIPT, null);
    }
}
