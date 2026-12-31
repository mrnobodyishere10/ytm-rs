### Options and descriptions used in Settings.

extra-renderer-desc = Use { $api } (wgpu) instead of OpenGL. It takes about three times the memory and is useful if OpenGL draws incorrectly. Falls back to OpenGL if { $api } cannot start.
extra-channel-release-desc = Stable releases are ready for everyday listening. Nightly builds are experimental and may break.
extra-theme-accessible-name = Theme: { $name }
extra-built-in = Built in
extra-theme-author = by { $name }
extra-theme-source = From { $source }
extra-system-shortcuts = System-wide shortcuts
extra-system-shortcuts-desc = These work while another app is in front, or the window is minimized or in the tray.
extra-shortcut-failed = Couldn't save that shortcut
extra-shortcut-missing = No key came through. Another app may be using that shortcut, so try a different one.
extra-shortcut-hold = Hold { $keys } as well, so typing isn't taken from other apps.
extra-shortcut-occupied = Already assigned to “{ $command }”.
extra-shortcut-press = Press the new shortcut.
extra-shortcut-wait = Waiting for a key
extra-shortcuts-wayland = Wayland doesn't let apps watch for keys in the background. Use your desktop's media shortcuts to control Aeri.
extra-shortcuts-blocked = The system wouldn't let Aeri set up shortcuts.
extra-unavailable-here = Not available here
extra-shortcut-app-conflict = Another app may be using this
extra-reset = Reset
extra-shortcut-clear = Clear
extra-shortcuts-on = Use system-wide shortcuts
extra-shortcuts-focused = Only while this window is in front
extra-shortcuts-focused-desc = When another app is in front, it gets these keys instead. Show or hide the window still works.
themes-installed = Installed
themes-remove = Remove
# On an installed theme's card.
themes-update-available = Update available
themes-import = Import theme file
themes-community = Themes from the community
# The two lists of them: the most downloaded and the newest.
themes-popular = Popular
themes-new = New
themes-show-more = Show more
themes-all-installed = You already have all of these.
themes-browse = Browse all themes
themes-downloads =
    { $count ->
        [one] 1 download
       *[other] { $count } downloads
    }
themes-by-and-downloads = by { $name } · { $downloads }
# { $age }: how long a theme has been out, one of the themes-age- messages.
themes-by-and-age = by { $name } · { $age }
themes-age-today = today
themes-age-yesterday = yesterday
themes-age-days =
    { $count ->
        [one] { $count } day ago
       *[other] { $count } days ago
    }
themes-age-weeks =
    { $count ->
        [one] { $count } week ago
       *[other] { $count } weeks ago
    }
themes-age-months =
    { $count ->
        [one] { $count } month ago
       *[other] { $count } months ago
    }
themes-age-years =
    { $count ->
        [one] { $count } year ago
       *[other] { $count } years ago
    }
themes-link-install = Install this theme
themes-applied = Theme { $name } applied
themes-installed-toast = Installed { $name }
themes-updated = { $name } is up to date
themes-updated-several =
    { $count ->
        [one] { $count } theme is up to date
       *[other] { $count } themes are up to date
    }
# { $reason }: a sentence saying why, one of the themes-failed- messages.
themes-update-failed = Couldn't update { $name }. { $reason }
themes-update-failed-several =
    { $count ->
        [one] Couldn't update { $count } theme. { $reason }
       *[other] Couldn't update { $count } themes. { $reason }
    }
themes-removed = Removed { $name }
themes-remove-failed = Couldn't remove { $name }
themes-already-included = { $name } is already included
themes-failed-unreachable = Couldn't reach the theme site. Check your connection and try again.
themes-failed-no-site = Installing themes from the site isn't available yet.
themes-failed-not-found = That theme wasn't found. It may have been removed.
themes-failed-newer = This theme needs a newer version of Aeri.
themes-failed-invalid = That isn't a valid theme file.
themes-failed-save = Couldn't save the theme.
extra-android-close-background = Keep playing in the background
extra-android-close-background-desc = Back sends Aeri to the background instead of closing it. Playback keeps going and the media notification brings you back.
extra-android-boot = Start after the phone restarts
extra-android-boot-desc = Open Aeri after Android finishes booting. Off by default.
extra-android-discord-share = Share what's playing
extra-android-discord-share-desc = Discord Rich Presence needs the desktop Discord client, so on Android Aeri shares the song through the system share sheet instead. Pick Discord there to post it.
extra-android-discord-share-button = Share to Discord
extra-android-mini-pip = Picture-in-picture mini player
extra-android-mini-pip-desc = Shrink Aeri into a floating window over other apps. The mini player button in the player bar does the same.
extra-android-mini-pip-button = Enter picture-in-picture
extra-android-icon-desc = Pick the launcher icon. Android may take a moment to refresh it, and the app can briefly disappear from the launcher while it switches.
extra-android-icon-default = Default
extra-android-icon-accent = Accent
extra-android-icon-light = Light
extra-android-shortcuts-desc = On Android the headset and Bluetooth buttons, the media notification and the lock screen control playback. The shortcuts below work with a keyboard while Aeri is in front.
extra-android-renderer = Drawing
extra-android-renderer-desc = Android draws with OpenGL ES. There is no second renderer to switch to here; music videos decode with the device's MediaCodec hardware decoder where it has one.
extra-android-auto-mini-desc = Enter picture-in-picture when you leave Aeri while a song is playing.

extra-android-a11y-font = System font size
extra-android-a11y-font-desc = Aeri follows the phone's font size setting, so larger system text makes the whole interface larger. Change it in Android Settings › Accessibility.
extra-android-a11y-motion = System animations
extra-android-a11y-motion-desc = When animations are turned off in Android's accessibility settings, Aeri's transitions stay off too.
extra-android-a11y-talkback = Screen reader
extra-android-a11y-talkback-desc = TalkBack can move through Aeri control by control: swipe to move, double-tap to activate. This shows whether touch exploration is on right now.
extra-android-a11y-on = On
extra-android-a11y-off = Off
