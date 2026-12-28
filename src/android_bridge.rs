//! Rust side of the Android Java bridge (`android/.../AndroidBridge.java`).
//!
//! On Android this calls the Java static methods over JNI: playback service and
//! MediaSession state, audio focus, SAF file picking, WebView sign-in, the
//! Keystore vault, multicast lock, system proxy and deep-link/share/Back events
//! (queued in Java, polled here once a frame).
//!
//! Everywhere else the same functions exist and do nothing, so callers need no
//! `cfg` of their own beyond choosing when to call them.

#[cfg(target_os = "android")]
mod imp {
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::{Mutex, OnceLock};

    use base64::Engine;
    use jni::objects::{GlobalRef, JClass, JObject, JString, JValue};
    use jni::{JNIEnv, JavaVM};

    static VM: OnceLock<usize> = OnceLock::new();
    static ACTIVITY: Mutex<Option<usize>> = Mutex::new(None);
    static VIDEO_PLAYING: AtomicBool = AtomicBool::new(false);
    /// Wakes the UI for a frame; set once the egui context exists. Java's
    /// `enqueue` calls `nativeWake` below so a Back press or media button is
    /// handled at once instead of waiting for a frame an idle app never draws.
    static WAKE: Mutex<Option<std::sync::Arc<dyn Fn() + Send + Sync>>> = Mutex::new(None);

    pub fn set_wake(wake: std::sync::Arc<dyn Fn() + Send + Sync>) {
        *WAKE.lock().unwrap() = Some(wake);
    }

    /// Rouse the native event loop itself, for wakes that did not come through
    /// Java: the audio thread's track-ended, the backend's answers. A repaint
    /// request alone does not necessarily wake winit's Android loop while the
    /// activity is backgrounded, so a song that ended with the app put away
    /// sat silent until it was opened again — the next song never started.
    pub fn wake_app() {
        if let Some(waker) = APP_WAKER.lock().unwrap().as_ref() {
            waker.wake();
        }
    }

    /// `AndroidBridge.nativeWake`: an event was just queued in Java.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_rs_ytm_android_AndroidBridge_nativeWake(
        _env: jni::JNIEnv,
        _class: jni::objects::JClass,
    ) {
        let wake = WAKE.lock().unwrap().clone();
        if let Some(wake) = wake {
            wake();
        }
        if let Some(waker) = APP_WAKER.lock().unwrap().as_ref() {
            waker.wake();
        }
    }
    static CLASS: OnceLock<GlobalRef> = OnceLock::new();

    /// Wakes the native event loop itself. `request_repaint` alone does not
    /// necessarily rouse winit's Android loop from idle, so a queued Back
    /// press could still sit unhandled until the next touch.
    static APP_WAKER: Mutex<Option<android_activity::AndroidAppWaker>> = Mutex::new(None);

    pub fn init(app: &android_activity::AndroidApp) {
        let _ = VM.set(app.vm_as_ptr() as usize);
        *ACTIVITY.lock().unwrap() = Some(app.activity_as_ptr() as usize);
        *APP_WAKER.lock().unwrap() = Some(app.create_waker());
    }

    fn vm() -> Option<JavaVM> {
        let ptr = *VM.get()? as *mut jni::sys::JavaVM;
        // SAFETY: the pointer android-activity handed us at startup; it stays
        // valid for the life of the process.
        unsafe { JavaVM::from_raw(ptr) }.ok()
    }

    fn bridge_class(env: &mut JNIEnv) -> Option<JClass<'static>> {
        if let Some(class) = CLASS.get() {
            // SAFETY: a global reference we own for the life of the process.
            return Some(unsafe { JClass::from_raw(class.as_obj().as_raw()) });
        }
        // find_class on a native thread uses the system class loader and cannot
        // see app classes; go through the activity's class loader instead.
        let activity_ptr = (*ACTIVITY.lock().unwrap())? as jni::sys::jobject;
        // SAFETY: a JNI global reference owned by android-activity; never freed here.
        let activity = unsafe { JObject::from_raw(activity_ptr) };
        let class_obj = match env.call_method(&activity, "getClass", "()Ljava/lang/Class;", &[]).and_then(|v| v.l()) { Ok(v) => v, Err(_) => { let _ = env.exception_clear(); return None; } };
        let loader = env
            .call_method(&class_obj, "getClassLoader", "()Ljava/lang/ClassLoader;", &[])
            .ok()?
            .l()
            .ok()?;
        let name = env.new_string("rs.ytm.android.AndroidBridge").ok()?;
        let name_obj: JObject = name.into();
        let loaded = env
            .call_method(&loader, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;", &[JValue::Object(&name_obj)])
            .ok()?
            .l()
            .ok()?;
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_clear();
            return None;
        }
        let global = env.new_global_ref(&loaded).ok()?;
        let _ = CLASS.set(global);
        let class = CLASS.get()?;
        // SAFETY: as above.
        Some(unsafe { JClass::from_raw(class.as_obj().as_raw()) })
    }

    enum Arg<'a> {
        Str(&'a str),
        Bool(bool),
        Int(i32),
        Long(i64),
        Bytes(&'a [u8]),
    }

    fn with_env<T>(f: impl FnOnce(&mut JNIEnv) -> Option<T>) -> Option<T> {
        let vm = vm()?;
        let (mut env, _attached) = match vm.get_env() {
            Ok(env) => (env, None),
            Err(_) => {
                let attached = vm.attach_current_thread().ok()?;
                // SAFETY: the guard lives until the end of this function.
                let env = unsafe { JNIEnv::from_raw(attached.get_raw()) }.ok()?;
                (env, Some(attached))
            }
        };
        // The UI thread never returns to Java, so local refs must not pile up.
        let result = env.with_local_frame(32, |env| Ok::<Option<T>, jni::errors::Error>(f(env)));
        match result {
            Ok(value) => value,
            Err(_) => {
                let _ = env.exception_clear();
                None
            }
        }
    }

    fn build_values<'local, 'a>(env: &mut JNIEnv<'local>, args: &[Arg], objects: &'a mut Vec<JObject<'local>>) -> Option<Vec<JValue<'local, 'a>>> {
        objects.reserve(args.len());
        for arg in args {
            match arg {
                Arg::Str(text) => match env.new_string(text) {
                    Ok(value) => objects.push(value.into()),
                    Err(_) => {
                        let _ = env.exception_clear();
                        return None;
                    }
                },
                Arg::Bytes(bytes) => match env.byte_array_from_slice(bytes) {
                    Ok(value) => objects.push(value.into()),
                    Err(_) => {
                        let _ = env.exception_clear();
                        return None;
                    }
                },
                _ => {}
            }
        }
        let mut object_iter = objects.iter();
        let mut values = Vec::with_capacity(args.len());
        for arg in args {
            match arg {
                Arg::Str(_) | Arg::Bytes(_) => values.push(JValue::Object(object_iter.next()?)),
                Arg::Bool(b) => values.push(JValue::Bool(if *b { 1 } else { 0 })),
                Arg::Int(i) => values.push(JValue::Int(*i)),
                Arg::Long(i) => values.push(JValue::Long(*i)),
            }
        }
        Some(values)
    }

    fn call<T>(name: &str, sig: &str, args: &[Arg], extract: impl FnOnce(jni::objects::JValueOwned<'_>) -> Option<T>) -> Option<T> {
        with_env(|env| {
            let class = bridge_class(env)?;
            let mut objects = Vec::new();
            let values = build_values(env, args, &mut objects)?;
            let result = env.call_static_method(&class, name, sig, &values);
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_describe();
                let _ = env.exception_clear();
                return None;
            }
            extract(result.ok()?)
        })
    }

    fn call_void(name: &str, sig: &str, args: &[Arg]) {
        let _ = call(name, sig, args, |_| Some(()));
    }

    fn call_bool(name: &str, sig: &str, args: &[Arg]) -> bool {
        call(name, sig, args, |v| v.z().ok()).unwrap_or(false)
    }

    fn call_int(name: &str, sig: &str, args: &[Arg]) -> Option<i32> {
        call(name, sig, args, |v| v.i().ok())
    }

    fn call_string(name: &str, sig: &str, args: &[Arg]) -> Option<String> {
        with_env(|env| {
            let class = bridge_class(env)?;
            let mut objects = Vec::new();
            let values = build_values(env, args, &mut objects)?;
            let result = env.call_static_method(&class, name, sig, &values);
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_describe();
                let _ = env.exception_clear();
                return None;
            }
            let object = result.ok()?.l().ok()?;
            if object.is_null() {
                return None;
            }
            let jstring = JString::from(object);
            let text = match env.get_string(&jstring) {
                Ok(text) => text,
                Err(_) => {
                    let _ = env.exception_clear();
                    return None;
                }
            };
            Some(text.to_string_lossy().into_owned())
        })
    }

    fn call_bytes(name: &str, sig: &str, args: &[Arg]) -> Option<Vec<u8>> {
        with_env(|env| {
            let class = bridge_class(env)?;
            let mut objects = Vec::new();
            let values = build_values(env, args, &mut objects)?;
            let result = env.call_static_method(&class, name, sig, &values);
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_describe();
                let _ = env.exception_clear();
                return None;
            }
            let object = result.ok()?.l().ok()?;
            if object.is_null() {
                return None;
            }
            let array = jni::objects::JByteArray::from(object);
            env.convert_byte_array(&array).ok()
        })
    }

    fn await_result(id: i32, timeout_ms: i32) -> Option<String> {
        let text = call_string("awaitResult", "(II)Ljava/lang/String;", &[Arg::Int(id), Arg::Int(timeout_ms)])?;
        if text.is_empty() { None } else { Some(text) }
    }

    pub fn poll_events() -> Vec<String> {
        match call_string("pollEvents", "()Ljava/lang/String;", &[]) {
            Some(text) if !text.is_empty() => text.lines().map(str::to_owned).collect(),
            _ => Vec::new(),
        }
    }

    pub fn open_url(url: &str) -> bool {
        call_bool("openUrl", "(Ljava/lang/String;)Z", &[Arg::Str(url)])
    }

    pub fn share_text(text: &str) -> bool {
        call_bool("shareText", "(Ljava/lang/String;)Z", &[Arg::Str(text)])
    }

    /// Share what's playing through the Android share sheet ("Title — Artist"
    /// plus the link), the honest equivalent of desktop Discord Rich
    /// Presence: its local IPC pipe has no Android counterpart, so the
    /// listener picks Discord in the sheet. False when there is nothing to
    /// share or no activity to show the sheet from.
    pub fn share_now_playing(title: &str, artist: &str, url: &str) -> bool {
        call_bool(
            "shareNowPlaying",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Z",
            &[Arg::Str(title), Arg::Str(artist), Arg::Str(url)],
        )
    }

    pub fn toast(message: &str) {
        call_void("toast", "(Ljava/lang/String;)V", &[Arg::Str(message)]);
    }

    pub fn finish_activity() {
        call_void("finishActivity", "()V", &[]);
    }

    pub fn move_to_back() {
        call_void("moveToBack", "()V", &[]);
    }

    pub fn set_keep_screen_on(on: bool) {
        call_void("setKeepScreenOn", "(Z)V", &[Arg::Bool(on)]);
    }

    pub fn set_video_playing(playing: bool) {
        if VIDEO_PLAYING.swap(playing, Ordering::Relaxed) != playing {
            call_void("setVideoPlaying", "(Z)V", &[Arg::Bool(playing)]);
        }
    }

    pub fn enter_pip() -> bool {
        call_bool("enterPip", "()Z", &[])
    }

    pub fn request_notification_permission() {
        call_void("requestNotificationPermission", "()V", &[]);
    }

    /// Show the named launcher icon ("default", "light" or "accent") by
    /// switching activity-aliases. False for an unknown name.
    pub fn set_app_icon(name: &str) -> bool {
        call_bool("setAppIcon", "(Ljava/lang/String;)Z", &[Arg::Str(name)])
    }

    /// The launcher icon now showing: "default", "light" or "accent".
    pub fn get_app_icon() -> String {
        call_string("getAppIcon", "()Ljava/lang/String;", &[]).unwrap_or_else(|| "default".to_owned())
    }

    /// "Open when you sign in" on Android: store the choice BootReceiver
    /// reads after a reboot. False when Java could not store it.
    pub fn set_boot_start(on: bool) -> bool {
        call_bool("setBootStart", "(Z)Z", &[Arg::Bool(on)])
    }

    /// The stored boot-start choice; off until the user turns it on.
    pub fn boot_start() -> bool {
        call_bool("bootStart", "()Z", &[])
    }

    /// Whether BootReceiver started this launch (the `autostart` extra).
    pub fn was_boot_launched() -> bool {
        call_bool("wasBootLaunched", "()Z", &[])
    }

    /// Record a microphone sample for Recognize and wait for it. Blocks for
    /// the recording (plus however long the permission dialog takes), so call
    /// it from a worker thread, never the UI thread.
    ///
    /// On success, the path of a WAV file in the cache dir: 16 kHz, mono,
    /// 16-bit little-endian PCM behind a plain 44-byte RIFF header, holding
    /// `seconds` of audio (clamped to 1..=30). The caller owns the file and
    /// should delete it when done.
    ///
    /// On failure, a short code: "permission-denied", "busy" (a capture is
    /// already running), "no-activity", "unsupported", "record-init",
    /// "record-start", "record-read", "no-audio", "cache-unavailable",
    /// "capture-failed", "bridge-unavailable" or "timeout".
    pub fn request_mic_sample(seconds: u32) -> Result<PathBuf, String> {
        let seconds = seconds.clamp(1, 30);
        let Some(id) = call_int("startMicCapture", "(I)I", &[Arg::Int(seconds as i32)]) else {
            return Err("bridge-unavailable".to_owned());
        };
        // The permission dialog is part of the wait on first use.
        match await_result(id, (seconds as i32 + 120) * 1000) {
            Some(text) => match text.strip_prefix("ERROR:") {
                Some(code) => Err(code.to_owned()),
                None => Ok(PathBuf::from(text)),
            },
            None => Err("timeout".to_owned()),
        }
    }

    pub fn system_proxy() -> Option<String> {
        call_string("systemProxy", "()Ljava/lang/String;", &[]).filter(|s| !s.is_empty())
    }

    pub fn accessibility_info() -> Option<super::AccessibilityInfo> {
        call_string("accessibilityInfo", "()Ljava/lang/String;", &[]).as_deref().and_then(super::AccessibilityInfo::parse)
    }

    /// Whether the connection in use is metered (mobile data, a metered hotspot),
    /// as Android itself reports it: streaming takes the quality picked for it.
    pub fn network_metered() -> bool {
        call_bool("networkMetered", "()Z", &[])
    }

    pub fn set_playback(title: &str, artist: &str, album: &str, cover: &str, playing: bool, position_ms: i64, duration_ms: i64) {
        let encoded = format!(
            "{title}\u{1f}{artist}\u{1f}{album}\u{1f}{cover}\u{1f}{}\u{1f}{position_ms}\u{1f}{duration_ms}",
            if playing { 1 } else { 0 }
        );
        call_void("setPlayback", "(Ljava/lang/String;)V", &[Arg::Str(&encoded)]);
    }

    pub fn stop_playback() {
        call_void("stopPlayback", "()V", &[]);
    }

    /// The Android Auto browse catalog, encoded by `ui::android_auto` and
    /// kept on the Java side so the car can browse before Rust has run.
    pub fn set_browse_catalog(encoded: &str) {
        call_void("setBrowseCatalog", "(Ljava/lang/String;)V", &[Arg::Str(encoded)]);
    }

    pub fn acquire_multicast() -> bool {
        call_bool("acquireMulticast", "()Z", &[])
    }

    pub fn release_multicast() {
        call_void("releaseMulticast", "()V", &[]);
    }

    /// The device's H.264 decoder, "name (hardware|software)", or empty.
    pub fn video_codec_name() -> String {
        call_string("videoCodecName", "()Ljava/lang/String;", &[]).unwrap_or_default()
    }

    /// Start the hardware H.264 decoder; `csd` is SPS/PPS in Annex B.
    pub fn video_codec_start(width: i32, height: i32, csd: &[u8]) -> bool {
        call_bool("videoCodecStart", "(II[B)Z", &[Arg::Int(width), Arg::Int(height), Arg::Bytes(csd)])
    }

    /// Feed one Annex B sample; the frames it frees, length-prefixed
    /// records of width, height, pts in microseconds and packed I420.
    pub fn video_codec_decode(annex_b: &[u8], pts_us: i64) -> Option<Vec<u8>> {
        call_bytes("videoCodecDecode", "([BJ)[B", &[Arg::Bytes(annex_b), Arg::Long(pts_us)])
    }

    pub fn video_codec_stop() {
        call_void("videoCodecStop", "()V", &[]);
    }

    pub fn keystore_encrypt(plain: &[u8]) -> Option<Vec<u8>> {
        let encoded = base64::engine::general_purpose::STANDARD.encode(plain);
        let sealed = call_string("keystoreEncrypt", "(Ljava/lang/String;)Ljava/lang/String;", &[Arg::Str(&encoded)])?;
        if sealed.is_empty() {
            return None;
        }
        base64::engine::general_purpose::STANDARD.decode(sealed).ok()
    }

    pub fn keystore_decrypt(sealed: &[u8]) -> Option<Vec<u8>> {
        let encoded = base64::engine::general_purpose::STANDARD.encode(sealed);
        let plain = call_string("keystoreDecrypt", "(Ljava/lang/String;)Ljava/lang/String;", &[Arg::Str(&encoded)])?;
        if plain.is_empty() {
            return None;
        }
        base64::engine::general_purpose::STANDARD.decode(plain).ok()
    }

    pub fn start_login(site: &str) -> Option<String> {
        let id = call_int("startLogin", "(Ljava/lang/String;)I", &[Arg::Str(site)])?;
        await_result(id, 600_000)
    }

    pub fn start_turnstile(url: &str) -> Option<String> {
        let id = call_int("startTurnstile", "(Ljava/lang/String;)I", &[Arg::Str(url)])?;
        await_result(id, 130_000)
    }

    pub fn clear_web_data() {
        call_void("clearWebData", "()V", &[]);
    }

    pub fn pick_files(extensions: &[String], multiple: bool) -> Vec<PathBuf> {
        let csv = extensions.join(",");
        let Some(id) = call_int("pickFiles", "(Ljava/lang/String;Z)I", &[Arg::Str(&csv), Arg::Bool(multiple)]) else {
            return Vec::new();
        };
        match await_result(id, 600_000) {
            Some(text) => text.lines().filter(|l| !l.is_empty()).map(PathBuf::from).collect(),
            None => Vec::new(),
        }
    }

    pub fn create_document(file_name: &str, mime: &str) -> Option<String> {
        let id = call_int(
            "createDocument",
            "(Ljava/lang/String;Ljava/lang/String;)I",
            &[Arg::Str(file_name), Arg::Str(mime)],
        )?;
        await_result(id, 600_000)
    }

    pub fn copy_to_uri(uri: &str, path: &std::path::Path) -> bool {
        call_bool(
            "copyToUri",
            "(Ljava/lang/String;Ljava/lang/String;)Z",
            &[Arg::Str(uri), Arg::Str(&path.to_string_lossy())],
        )
    }

    pub fn pick_folder() -> Option<String> {
        let id = call_int("pickFolder", "()I", &[])?;
        await_result(id, 600_000)
    }

    pub fn chosen_folder() -> String {
        call_string("chosenFolder", "()Ljava/lang/String;", &[]).unwrap_or_default()
    }

    pub fn publish_download(path: &std::path::Path, display_name: &str, mime: &str) -> bool {
        let path = path.to_string_lossy();
        let media = call_string(
            "publishToMediaStore",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
            &[Arg::Str(&path), Arg::Str(display_name), Arg::Str(mime)],
        )
        .is_some_and(|s| !s.is_empty());
        let mirrored = call_bool(
            "mirrorToChosenFolder",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Z",
            &[Arg::Str(&path), Arg::Str(display_name), Arg::Str(mime)],
        );
        media || mirrored
    }

    /// Delete a download's published copies (MediaStore Music/Aeri and the
    /// chosen-folder mirror) when the download itself is deleted.
    pub fn unpublish_download(display_name: &str) -> bool {
        call_bool(
            "deletePublishedDownload",
            "(Ljava/lang/String;)Z",
            &[Arg::Str(display_name)],
        )
    }

    pub fn open_downloads_folder() -> bool {
        call_bool("openDownloadsFolder", "()Z", &[])
    }

    pub fn external_music_dir() -> Option<PathBuf> {
        call_string("externalMusicDir", "()Ljava/lang/String;", &[])
            .filter(|s| !s.is_empty())
            .map(PathBuf::from)
    }

    pub fn cache_dir() -> Option<PathBuf> {
        call_string("cacheDir", "()Ljava/lang/String;", &[])
            .filter(|s| !s.is_empty())
            .map(PathBuf::from)
    }

    /// This build's versionCode (the CI run number in the android-<n> tags).
    pub fn app_version_code() -> i32 {
        call_int("appVersionCode", "()I", &[]).unwrap_or(0)
    }

    /// Hand a downloaded update APK to the system installer.
    pub fn install_apk(path: &std::path::Path) -> bool {
        let path = path.to_string_lossy();
        call_bool("installApk", "(Ljava/lang/String;)Z", &[Arg::Str(&path)])
    }
}

#[cfg(not(target_os = "android"))]
mod imp {
    use std::path::PathBuf;

    pub fn poll_events() -> Vec<String> {
        Vec::new()
    }
    pub fn set_wake(_wake: std::sync::Arc<dyn Fn() + Send + Sync>) {}
    pub fn wake_app() {}
    pub fn open_url(_url: &str) -> bool {
        false
    }
    pub fn share_text(_text: &str) -> bool {
        false
    }
    pub fn share_now_playing(_title: &str, _artist: &str, _url: &str) -> bool {
        false
    }
    pub fn toast(_message: &str) {}
    pub fn finish_activity() {}
    pub fn move_to_back() {}
    pub fn set_keep_screen_on(_on: bool) {}
    pub fn set_video_playing(_playing: bool) {}
    pub fn enter_pip() -> bool {
        false
    }
    pub fn request_notification_permission() {}
    pub fn set_app_icon(_name: &str) -> bool {
        false
    }
    pub fn get_app_icon() -> String {
        "default".to_owned()
    }
    pub fn set_boot_start(_on: bool) -> bool {
        false
    }
    pub fn boot_start() -> bool {
        false
    }
    pub fn was_boot_launched() -> bool {
        false
    }
    pub fn request_mic_sample(_seconds: u32) -> Result<PathBuf, String> {
        Err("unsupported".to_owned())
    }
    pub fn system_proxy() -> Option<String> {
        None
    }
    pub fn accessibility_info() -> Option<super::AccessibilityInfo> {
        None
    }
    pub fn network_metered() -> bool {
        false
    }
    pub fn set_playback(_title: &str, _artist: &str, _album: &str, _cover: &str, _playing: bool, _position_ms: i64, _duration_ms: i64) {}
    pub fn stop_playback() {}
    pub fn set_browse_catalog(_encoded: &str) {}
    pub fn acquire_multicast() -> bool {
        false
    }
    pub fn release_multicast() {}
    pub fn video_codec_name() -> String {
        String::new()
    }
    pub fn video_codec_start(_width: i32, _height: i32, _csd: &[u8]) -> bool {
        false
    }
    pub fn video_codec_decode(_annex_b: &[u8], _pts_us: i64) -> Option<Vec<u8>> {
        None
    }
    pub fn video_codec_stop() {}
    pub fn keystore_encrypt(_plain: &[u8]) -> Option<Vec<u8>> {
        None
    }
    pub fn keystore_decrypt(_sealed: &[u8]) -> Option<Vec<u8>> {
        None
    }
    pub fn start_login(_site: &str) -> Option<String> {
        None
    }
    pub fn start_turnstile(_url: &str) -> Option<String> {
        None
    }
    pub fn clear_web_data() {}
    pub fn pick_files(_extensions: &[String], _multiple: bool) -> Vec<PathBuf> {
        Vec::new()
    }
    pub fn create_document(_file_name: &str, _mime: &str) -> Option<String> {
        None
    }
    pub fn copy_to_uri(_uri: &str, _path: &std::path::Path) -> bool {
        false
    }
    pub fn pick_folder() -> Option<String> {
        None
    }
    pub fn chosen_folder() -> String {
        String::new()
    }
    pub fn publish_download(_path: &std::path::Path, _display_name: &str, _mime: &str) -> bool {
        false
    }
    pub fn unpublish_download(_display_name: &str) -> bool {
        false
    }
    pub fn open_downloads_folder() -> bool {
        false
    }
    pub fn external_music_dir() -> Option<PathBuf> {
        None
    }
    pub fn cache_dir() -> Option<PathBuf> {
        None
    }
    pub fn app_version_code() -> i32 {
        0
    }
    pub fn install_apk(_path: &std::path::Path) -> bool {
        false
    }
}


/// The phone's accessibility settings, read through the Java bridge so the UI
/// honors them like a native app's would.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct AccessibilityInfo {
    /// System font size scale (1.0 is the phone's default).
    pub font_scale: f32,
    /// Animator duration scale; 0 means the listener turned animations off.
    pub animator_scale: f32,
    /// TalkBack-style touch exploration is on.
    pub touch_exploration: bool,
}

impl AccessibilityInfo {
    /// Parse the bridge's "fontScale;animatorScale;touchExploration".
    pub fn parse(text: &str) -> Option<Self> {
        let mut parts = text.split(';');
        let font_scale: f32 = parts.next()?.trim().parse().ok()?;
        let animator_scale: f32 = parts.next()?.trim().parse().ok()?;
        let touch_exploration = parts.next()?.trim() == "1";
        if !(font_scale.is_finite() && animator_scale.is_finite()) {
            return None;
        }
        Some(Self { font_scale, animator_scale, touch_exploration })
    }

    /// The UI zoom the system font size asks for. Below-default sizes keep the
    /// app's own layout (shrinking touch targets helps nobody), and the top is
    /// capped where a phone layout still fits its bottom navigation.
    pub fn zoom(&self) -> f32 {
        self.font_scale.clamp(1.0, 1.6)
    }

    /// Whether the listener turned animations off system-wide.
    pub fn reduce_motion(&self) -> bool {
        self.animator_scale <= 0.0
    }
}

#[cfg(test)]
mod accessibility_tests {
    use super::AccessibilityInfo;

    #[test]
    fn parses_the_bridge_string() {
        let info = AccessibilityInfo::parse("1.3;0.0;1").unwrap();
        assert_eq!(info.font_scale, 1.3);
        assert!(info.reduce_motion());
        assert!(info.touch_exploration);
        assert_eq!(AccessibilityInfo::parse(""), None);
        assert_eq!(AccessibilityInfo::parse("1.0;1.0"), None);
        assert_eq!(AccessibilityInfo::parse("NaN;1.0;0"), None);
    }

    #[test]
    fn zoom_follows_font_size_within_phone_limits() {
        let at = |font_scale| AccessibilityInfo { font_scale, animator_scale: 1.0, touch_exploration: false }.zoom();
        assert_eq!(at(0.85), 1.0);
        assert_eq!(at(1.0), 1.0);
        assert_eq!(at(1.3), 1.3);
        assert_eq!(at(2.0), 1.6);
    }
}

pub use imp::*;

#[cfg(target_os = "android")]
pub fn init(app: &android_activity::AndroidApp) {
    imp::init(app);
}
