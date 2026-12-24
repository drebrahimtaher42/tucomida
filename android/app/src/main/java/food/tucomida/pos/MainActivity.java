package food.tucomida.pos;

import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.TextView;
import androidx.activity.OnBackPressedCallback;
import androidx.coordinatorlayout.widget.CoordinatorLayout;
import androidx.core.graphics.Insets;
import androidx.core.splashscreen.SplashScreen;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import com.getcapacitor.BridgeActivity;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * TuComida POS: thin Capacitor Android shell around https://tucomida-pos.web.app
 * for Cashier and Owner panels, with native Xprinter BLE thermal printing.
 */
public class MainActivity extends BridgeActivity {

    private TucomidaDownloads downloads;
    private TucomidaBlePrinter blePrinter;
    private TucomidaAlerts alerts;
    private boolean lastStaffPanelActive = false;

    /** Set by TucomidaWebViewClient when the first page has drawn, so the splash can fade out. */
    static volatile boolean firstPageShown = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        SplashScreen splash = SplashScreen.installSplashScreen(this);
        final long started = SystemClock.uptimeMillis();
        firstPageShown = false;
        splash.setKeepOnScreenCondition(() -> !firstPageShown && SystemClock.uptimeMillis() - started < 4000);
        splash.setOnExitAnimationListener(view -> view.getView().animate()
            .alpha(0f).setDuration(250).withEndAction(view::remove).start());

        super.onCreate(savedInstanceState);
        if (bridge == null) {
            return;
        }

        final WebView webView = bridge.getWebView();
        downloads = new TucomidaDownloads(this, webView);
        blePrinter = new TucomidaBlePrinter(this, webView);
        alerts = new TucomidaAlerts(this, webView);

        // App feel: no pinch zoom, no overscroll glow, TuComida green behind pages while loading.
        WebSettings settings = webView.getSettings();
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setBackgroundColor(Color.parseColor("#28661A"));

        // Register native JS bridges before loading the first URL.
        webView.addJavascriptInterface(new TucomidaNative(this, webView, downloads, alerts), TucomidaNative.NAME);
        webView.addJavascriptInterface(blePrinter, TucomidaBlePrinter.NAME);
        webView.setDownloadListener((DownloadListener) downloads);

        // Inject navigator.bluetooth polyfill before page scripts execute (so bt-printer.js sees it immediately).
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            Set<String> allowedOrigins = new HashSet<>(Arrays.asList(
                "https://" + TucomidaWebViewClient.HOST,
                "https://" + TucomidaWebViewClient.AUTH_HOST
            ));
            try {
                WebViewCompat.addDocumentStartJavaScript(webView, TucomidaNative.DOCUMENT_START_SCRIPT, allowedOrigins);
            } catch (Exception ignored) {}
        }

        // Floating "تبديل الدور" pill shown on the login screen.
        final TextView roleSwitchBtn = new TextView(this);
        roleSwitchBtn.setText(R.string.switch_role);
        roleSwitchBtn.setTextColor(Color.parseColor("#E1A93B"));
        roleSwitchBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        roleSwitchBtn.setTypeface(roleSwitchBtn.getTypeface(), Typeface.BOLD);
        roleSwitchBtn.setSingleLine(true);
        roleSwitchBtn.setGravity(Gravity.CENTER);
        roleSwitchBtn.setBackgroundResource(R.drawable.bg_role_switch);
        roleSwitchBtn.setPadding(dp(14), dp(7), dp(14), dp(7));
        roleSwitchBtn.setMinHeight(dp(36));
        roleSwitchBtn.setElevation(dp(4));
        roleSwitchBtn.setClickable(true);
        roleSwitchBtn.setFocusable(true);
        roleSwitchBtn.setVisibility(View.GONE);

        ViewGroup parent = (ViewGroup) webView.getParent();
        if (parent != null) {
            ViewGroup.MarginLayoutParams btnLp;
            if (parent instanceof CoordinatorLayout) {
                CoordinatorLayout.LayoutParams clp = new CoordinatorLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                clp.gravity = Gravity.TOP | Gravity.END;
                btnLp = clp;
            } else {
                FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                flp.gravity = Gravity.TOP | Gravity.END;
                btnLp = flp;
            }
            btnLp.topMargin = dp(12);
            btnLp.setMarginEnd(dp(14));
            parent.addView(roleSwitchBtn, btnLp);
        }

        final TucomidaWebViewClient webViewClient = new TucomidaWebViewClient(
            bridge,
            url -> runOnUiThread(() -> {
                roleSwitchBtn.setVisibility(TucomidaWebViewClient.isLoginUrl(url) ? View.VISIBLE : View.GONE);
                boolean staffNow = TucomidaWebViewClient.isStaffPanelUrl(url);
                if (staffNow != lastStaffPanelActive) {
                    lastStaffPanelActive = staffNow;
                    if (alerts != null) {
                        alerts.setStaffPanelActive(staffNow);
                    }
                }
            })
        );
        bridge.setWebViewClient(webViewClient);
        roleSwitchBtn.setOnClickListener(v -> webViewClient.openRoleChooser(webView));

        // Start on the saved panel (/cashier/ or /owner/), or on the local role chooser on first launch.
        String home = TucomidaWebViewClient.homeUrl(this);
        webView.loadUrl(home != null ? home : TucomidaWebViewClient.LOCAL + "index.html");

        // Back button navigation.
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                String current = webView.getUrl();
                if (TucomidaWebViewClient.isChooserUrl(current)) {
                    finish();
                } else if (TucomidaWebViewClient.isLoginUrl(current) || TucomidaWebViewClient.isOfflineUrl(current)) {
                    webViewClient.openRoleChooser(webView);
                } else if (webView.canGoBack()) {
                    webView.goBack();
                } else {
                    finish();
                }
            }
        });

        // Android 15 edge-to-edge: keep WebView clear of status bar, gesture bar, and IME keyboard.
        ViewCompat.setOnApplyWindowInsetsListener(webView, (v, windowInsets) -> {
            Insets bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime());
            ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) v.getLayoutParams();
            lp.leftMargin = bars.left;
            lp.topMargin = bars.top;
            lp.rightMargin = bars.right;
            lp.bottomMargin = Math.max(bars.bottom, ime.bottom);
            v.setLayoutParams(lp);
            ViewGroup.MarginLayoutParams btnLp = (ViewGroup.MarginLayoutParams) roleSwitchBtn.getLayoutParams();
            if (btnLp != null) {
                btnLp.topMargin = bars.top + dp(12);
                btnLp.rightMargin = bars.right + dp(14);
                btnLp.leftMargin = bars.left + dp(14);
                roleSwitchBtn.setLayoutParams(btnLp);
            }
            return WindowInsetsCompat.CONSUMED;
        });
        ViewCompat.requestApplyInsets(webView);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    public void onResume() {
        super.onResume();
        if (bridge != null && bridge.getWebView() != null) {
            bridge.getWebView().resumeTimers();
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();
        // Keep WebView timers alive while background order monitoring runs with screen off.
        if (alerts != null && alerts.isMonitoringActive() && bridge != null && bridge.getWebView() != null) {
            bridge.getWebView().resumeTimers();
        }
    }

    @Override
    public void onDestroy() {
        if (alerts != null) {
            alerts.destroy();
        }
        if (blePrinter != null) {
            blePrinter.destroy();
        }
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (downloads != null && downloads.onPermissionResult(requestCode, grantResults)) {
            return;
        }
        if (blePrinter != null && blePrinter.onPermissionResult(requestCode, grantResults)) {
            return;
        }
        if (alerts != null && alerts.onPermissionResult(requestCode, grantResults)) {
            return;
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }
}
