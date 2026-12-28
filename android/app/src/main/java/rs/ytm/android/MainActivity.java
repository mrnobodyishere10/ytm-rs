package rs.ytm.android;

import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import androidx.activity.OnBackPressedCallback;

import com.google.androidgamesdk.GameActivity;

/**
 * The app's only screen: GameActivity hands the window and the keyboard to the Rust
 * library. Everything Android-specific that arrives here (deep links, shared text,
 * the Back button, SAF results, picture-in-picture) is forwarded to Rust as queued
 * events through {@link AndroidBridge}.
 */
public class MainActivity extends GameActivity {
    private boolean imeWasVisible = false;

    static {
        System.loadLibrary("ytm_rs");
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // Before super: GameActivity starts the Rust thread, and Rust asks
        // early whether boot started this launch, so the bridge and the
        // intent extras must already be in place. Neither touches views.
        AndroidBridge.init(this);
        handleIntent(getIntent());
        super.onCreate(savedInstanceState);
        markSurfaceImportantForAccessibility();
        applySafeAreaInsets();
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                AndroidBridge.enqueue("back");
            }
        });
    }

    /**
     * The AccessKit adapter injects its AccessibilityNodeProvider into
     * GameActivity's surface view; the framework only walks into a view it
     * considers important for accessibility, and a bare SurfaceView is not
     * one by default. Mark the content subtree so TalkBack reaches the
     * provider and finds the controls instead of one blank canvas.
     */
    private void markSurfaceImportantForAccessibility() {
        View content = findViewById(android.R.id.content);
        if (content == null) content = getWindow().getDecorView();
        markImportant(content);
    }

    private void markImportant(View view) {
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                markImportant(group.getChildAt(i));
            }
        }
    }

    /**
     * Edge-to-edge (targetSdk 35) without drawing under the system bars or a
     * display cutout: the content view is padded by those insets, so the Rust
     * canvas simply gets a smaller, safe rectangle. The IME inset is left
     * alone; adjustResize and GameActivity handle the keyboard.
     */
    private void applySafeAreaInsets() {
        Window window = getWindow();
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        View content = findViewById(android.R.id.content);
        if (content == null) content = window.getDecorView();
        final View target = content;
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
        } else {
            window.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
        target.setOnApplyWindowInsetsListener((view, insets) -> {
            int left, top, right, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                // No IME inset here: adjustResize already shrinks the window
                // for the keyboard, so padding for it too shrank the canvas
                // twice and left the player bar floating/clipped.
                android.graphics.Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                left = bars.left;
                top = bars.top;
                right = bars.right;
                bottom = bars.bottom;
            } else {
                left = insets.getSystemWindowInsetLeft();
                top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight();
                bottom = insets.getSystemWindowInsetBottom();
            }
            // The keyboard spends the first Back dismissing itself, so the
            // activity never sees it. Tell Rust when it goes away: a text box
            // that keeps its focus (the palette's) would otherwise ask for
            // the keyboard straight back, and Back would never reach the app.
            boolean imeVisible = Build.VERSION.SDK_INT >= 30
                    && insets.isVisible(WindowInsets.Type.ime());
            if (imeVisible != imeWasVisible) {
                android.util.Log.i("ytm-rs", "ime visible: " + imeVisible);
            }
            if (imeWasVisible && !imeVisible) {
                AndroidBridge.enqueue("ime:hidden");
            }
            imeWasVisible = imeVisible;
            view.setPadding(left, top, right, bottom);
            android.util.Log.i("ytm-rs", "safe-area insets l=" + left + " t=" + top
                    + " r=" + right + " b=" + bottom
                    + " view=" + view.getWidth() + "x" + view.getHeight());
            return insets;
        });
        target.requestApplyInsets();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        AndroidBridge.init(this);
        handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        if (intent.getBooleanExtra(AndroidBridge.EXTRA_AUTOSTART, false)) {
            AndroidBridge.noteBootLaunch();
        }
        String action = intent.getAction();
        Uri data = intent.getData();
        if (Intent.ACTION_VIEW.equals(action) && data != null
                && "aeri".equals(data.getScheme())
                && "shortcut".equals(data.getHost())) {
            // App Shortcuts / widget resume: aeri://shortcut/<name>
            AndroidBridge.enqueue("shortcut:" + data.getLastPathSegment());
        } else if (Intent.ACTION_VIEW.equals(action) && data != null) {
            AndroidBridge.enqueue("deeplink:" + data);
        } else if (Intent.ACTION_SEND.equals(action)) {
            CharSequence raw = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            String text = raw != null ? raw.toString() : null;
            if (text != null && !text.trim().isEmpty()) {
                AndroidBridge.enqueue("share:" + text.trim().replace('\n', ' '));
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        AndroidBridge.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        AndroidBridge.onRequestPermissionsResult(requestCode, grantResults);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // A Back *key* (button navigation, a hardware keyboard, an emulator's
        // injected KEYCODE_BACK) is consumed by GameActivity's native input
        // handling before it can reach the OnBackPressedDispatcher, so Rust
        // never heard it: the palette stayed open however often Back was
        // pressed, with no "back pressed" in the log at all. A predictive
        // Back gesture sends no key event and still arrives through the
        // dispatcher callback above, so taking the key here cannot double
        // it. While the keyboard is up, leave the key alone: Android spends
        // that Back dismissing the keyboard, ime:hidden tells Rust, and the
        // next Back is the app's.
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && !imeWasVisible) {
            if (event.getAction() == KeyEvent.ACTION_UP) {
                AndroidBridge.enqueue("back");
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void onBackPressed() {
        // Rust decides: close the open panel/dialog first, finish only at the root.
        AndroidBridge.enqueue("back");
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (AndroidBridge.videoPlaying) {
            AndroidBridge.enterPip();
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean inPip, Configuration newConfig) {
        super.onPictureInPictureModeChanged(inPip, newConfig);
        AndroidBridge.enqueue(inPip ? "pip:enter" : "pip:exit");
    }
}
