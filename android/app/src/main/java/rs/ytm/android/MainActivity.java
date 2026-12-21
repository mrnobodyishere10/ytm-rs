package rs.ytm.android;

import com.google.androidgamesdk.GameActivity;

/** The app's only screen: GameActivity hands the window and the keyboard to the Rust library. */
public class MainActivity extends GameActivity {
    static {
        System.loadLibrary("ytm_rs");
    }
}
