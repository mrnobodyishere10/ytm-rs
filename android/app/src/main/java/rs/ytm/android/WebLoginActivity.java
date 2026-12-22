package rs.ytm.android;

import android.annotation.SuppressLint;
import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ProgressBar;

/**
 * Sign-in and Turnstile in an Android WebView.
 *
 * Google/Spotify: loads the same start URL the desktop sign-in window uses, waits
 * until navigation lands on the service's home page with the session cookie present,
 * then hands the cookie header (Google) or the sp_dc value (Spotify) back to Rust
 * through {@link AndroidBridge#complete(int, String)}. Note: Google may refuse
 * sign-in inside an embedded WebView; the paste-cookie flow stays as the fallback.
 *
 * Turnstile: loads the challenge page, bridges its postMessage calls through a
 * JavascriptInterface, and returns the token. The page stays hidden behind a
 * spinner until the challenge asks for interaction (or 15 s pass).
 */
public class WebLoginActivity extends ComponentActivity {
    private WebView webView;
    private ProgressBar spinner;
    private int requestId = -1;
    private String mode = "login";
    private String site = "google";
    private boolean done = false;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private static final String GOOGLE_START =
            "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fmusic.youtube.com%2F";
    private static final String GOOGLE_HOME = "https://music.youtube.com/";
    private static final String SPOTIFY_START =
            "https://accounts.spotify.com/en/login?continue=https%3A%2F%2Fopen.spotify.com%2F";
    private static final String SPOTIFY_HOME = "https://open.spotify.com/";

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mode = getIntent().getStringExtra("mode");
        if (mode == null) mode = "login";
        site = getIntent().getStringExtra("site");
        if (site == null) site = "google";
        requestId = getIntent().getIntExtra("request", -1);
        String url = getIntent().getStringExtra("url");

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (webView != null && webView.canGoBack() && "login".equals(mode)) {
                    webView.goBack();
                } else {
                    finishWith("ERROR:cancelled");
                }
            }
        });
        FrameLayout root = new FrameLayout(this);
        webView = new WebView(this);
        webView.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(webView);
        spinner = new ProgressBar(this);
        FrameLayout.LayoutParams spinnerParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        spinnerParams.gravity = android.view.Gravity.CENTER;
        spinner.setLayoutParams(spinnerParams);
        root.addView(spinner);
        setContentView(root);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        // Drop the WebView markers from the user agent; Google refuses sign-in for
        // user agents that announce an embedded WebView.
        String ua = settings.getUserAgentString();
        if (ua != null) {
            settings.setUserAgentString(ua.replace("; wv", "").replace("Version/4.0 ", ""));
        }
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int progress) {
                if (!"turnstile".equals(mode)) spinner.setVisibility(progress >= 100 ? android.view.View.GONE : android.view.View.VISIBLE);
            }
        });
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String scheme = request.getUrl() != null ? request.getUrl().getScheme() : null;
                return !("https".equals(scheme) || "http".equals(scheme) || "about".equals(scheme));
            }

            @Override
            public void onPageStarted(WebView view, String pageUrl, Bitmap favicon) {
                checkLogin(pageUrl);
                if ("turnstile".equals(mode)) injectTurnstileBridge();
            }

            @Override
            public void onPageFinished(WebView view, String pageUrl) {
                checkLogin(pageUrl);
                if ("turnstile".equals(mode)) injectTurnstileBridge();
            }
        });

        if ("turnstile".equals(mode)) {
            webView.setVisibility(android.view.View.INVISIBLE);
            webView.addJavascriptInterface(new TurnstileBridge(), "AeriTurnstile");
            // Show the page if the challenge needs a human, or after 15 s regardless.
            handler.postDelayed(this::reveal, 15_000);
            handler.postDelayed(() -> finishWith("ERROR:timed out"), 120_000);
            webView.loadUrl(url != null && !url.isEmpty()
                    ? url : "https://lyrics.api.dacubeking.com/challenge");
        } else {
            setTitle("spotify".equals(site) ? "Sign in to Spotify" : "Sign in to Google");
            webView.loadUrl("spotify".equals(site) ? SPOTIFY_START : GOOGLE_START);
        }
    }

    private void reveal() {
        spinner.setVisibility(android.view.View.GONE);
        if (webView != null) webView.setVisibility(android.view.View.VISIBLE);
    }

    private void checkLogin(String pageUrl) {
        if (done || !"login".equals(mode) || pageUrl == null) return;
        boolean spotify = "spotify".equals(site);
        String home = spotify ? SPOTIFY_HOME : GOOGLE_HOME;
        if (!pageUrl.startsWith(home)) return;
        CookieManager cookies = CookieManager.getInstance();
        cookies.flush();
        String header = cookies.getCookie(home);
        if (header == null) return;
        if (spotify) {
            String spDc = cookieValue(header, "sp_dc");
            if (spDc != null && !spDc.isEmpty()) finishWith(spDc);
        } else {
            // Merge cookies from the sibling domains the desktop flow collects.
            StringBuilder merged = new StringBuilder(header);
            for (String domain : new String[]{"https://www.youtube.com/", "https://youtube.com/",
                    "https://accounts.google.com/", "https://www.google.com/"}) {
                String extra = cookies.getCookie(domain);
                if (extra == null) continue;
                for (String pair : extra.split(";")) {
                    String trimmed = pair.trim();
                    int eq = trimmed.indexOf('=');
                    if (eq <= 0) continue;
                    String name = trimmed.substring(0, eq);
                    if (cookieValue(merged.toString(), name) == null) {
                        merged.append("; ").append(trimmed);
                    }
                }
            }
            if (cookieValue(merged.toString(), "SAPISID") != null
                    || cookieValue(merged.toString(), "__Secure-3PAPISID") != null) {
                finishWith(merged.toString());
            }
        }
    }

    private static String cookieValue(String header, String name) {
        for (String pair : header.split(";")) {
            String trimmed = pair.trim();
            int eq = trimmed.indexOf('=');
            if (eq > 0 && trimmed.substring(0, eq).equals(name)) {
                return trimmed.substring(eq + 1);
            }
        }
        return null;
    }

    private void injectTurnstileBridge() {
        // Same bridge the desktop window injects, with the JavascriptInterface
        // standing in for wry's window.ipc.
        String script = "(function(){"
                + "if(window.__aeriTurnstile)return;window.__aeriTurnstile=true;"
                + "window.addEventListener('message',function(e){"
                + "try{var d=e.data;if(d&&typeof d==='object'&&typeof d.type==='string'"
                + "&&d.type.indexOf('turnstile-')===0){"
                + "window.AeriTurnstile.post(JSON.stringify(d));}}catch(err){}});"
                + "document.addEventListener('DOMContentLoaded',function(){"
                + "var el=document.querySelector('.cf-turnstile');"
                + "if(el){el.setAttribute('data-before-interactive-callback','__aeriInteractive');}});"
                + "window.__aeriInteractive=function(){"
                + "window.AeriTurnstile.post(JSON.stringify({type:'turnstile-interactive'}));};"
                + "})();";
        webView.evaluateJavascript(script, null);
    }

    public final class TurnstileBridge {
        @JavascriptInterface
        public void post(String json) {
            handler.post(() -> {
                if (done || json == null) return;
                if (json.contains("\"turnstile-token\"")) {
                    String token = jsonString(json, "token");
                    if (token != null && !token.isEmpty()) finishWith(token);
                } else if (json.contains("\"turnstile-interactive\"")) {
                    reveal();
                } else if (json.contains("\"turnstile-error\"")) {
                    // Retryable errors get a fresh challenge after a pause, like desktop.
                    handler.postDelayed(() -> {
                        if (!done && webView != null) webView.reload();
                    }, 20_000);
                } else if (json.contains("\"turnstile-expired\"")) {
                    if (webView != null) {
                        webView.evaluateJavascript(
                                "if(window.turnstile)turnstile.reset();", null);
                    }
                }
            });
        }
    }

    private static String jsonString(String json, String key) {
        String needle = "\"" + key + "\"";
        int at = json.indexOf(needle);
        if (at < 0) return null;
        int colon = json.indexOf(':', at + needle.length());
        if (colon < 0) return null;
        int start = json.indexOf('"', colon);
        if (start < 0) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = start + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                sb.append(json.charAt(++i));
            } else if (c == '"') {
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        return null;
    }

    private void finishWith(String result) {
        if (done) return;
        done = true;
        handler.removeCallbacksAndMessages(null);
        if (requestId >= 0) AndroidBridge.complete(requestId, result);
        finish();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack() && "login".equals(mode)) {
            webView.goBack();
        } else {
            finishWith("ERROR:cancelled");
        }
    }

    @Override
    protected void onDestroy() {
        if (!done && requestId >= 0) {
            AndroidBridge.complete(requestId, "ERROR:cancelled");
        }
        handler.removeCallbacksAndMessages(null);
        if (webView != null) {
            webView.stopLoading();
            webView.removeJavascriptInterface("AeriTurnstile");
            if (webView.getParent() instanceof ViewGroup) {
                ((ViewGroup) webView.getParent()).removeView(webView);
            }
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
