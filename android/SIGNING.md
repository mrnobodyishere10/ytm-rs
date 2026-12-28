# Signing the Android build

Every APK this branch publishes today is **debug-signed**. That is fine for
testing on your own phone, and it is also a one-way door to plan around:

- Android only installs an update over an app signed with the **same key**.
  The first release-signed build therefore cannot replace a debug-signed
  install: the debug build must be uninstalled first, which deletes its
  data (sign-in, settings, downloads index). After that one switch, every
  later release-signed build updates in place, including through the
  in-app updater.
- Whoever holds the release key can sign builds that update the app on
  every phone that installed it. Losing the key means no update can ever
  replace the installed app again; a new key means a new install for
  everyone. Treat the keystore file and its passwords like the app itself.

## What is already wired

`android/app/build.gradle` signs the release build from the environment,
never from the repo:

| Variable | Meaning |
| --- | --- |
| `ANDROID_KEYSTORE` | Path to the keystore file |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore password |
| `ANDROID_KEY_ALIAS` | Key alias inside the keystore |
| `ANDROID_KEY_PASSWORD` | Key password |

The `apk` CI job already reads `ANDROID_KEYSTORE_PASSWORD`,
`ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD` from GitHub Actions
secrets, and builds `assembleRelease` instead of the debug build when a
keystore file is present at `ANDROID_KEYSTORE`. The release notes then say
"Release-signed" instead of "Debug-signed".

## The one missing step: getting the keystore into CI

A keystore is a binary file, so it cannot live in the repo (and must not).
The standard path is one more secret, `ANDROID_KEYSTORE_BASE64`, holding
the keystore base64-encoded, decoded by the workflow into a temporary
file. Add this step to the `apk` job in `.github/workflows/android.yml`,
before **Build the APK**, and change that step's `ANDROID_KEYSTORE` env
to the decoded path:

```yaml
      - name: Decode the release keystore
        env:
          ANDROID_KEYSTORE_BASE64: ${{ secrets.ANDROID_KEYSTORE_BASE64 }}
        run: |
          if [ -n "$ANDROID_KEYSTORE_BASE64" ]; then
            printf '%s' "$ANDROID_KEYSTORE_BASE64" | base64 -d > "$RUNNER_TEMP/release.keystore"
            chmod 600 "$RUNNER_TEMP/release.keystore"
            echo "ANDROID_KEYSTORE=$RUNNER_TEMP/release.keystore" >> "$GITHUB_ENV"
          fi
```

and in **Build the APK**, drop the `ANDROID_KEYSTORE:` env line (the
decoded path now arrives through `$GITHUB_ENV`). With no secret set, the
step does nothing and CI keeps publishing debug builds, exactly as today.

## Creating the key (owner's decision, owner's machine)

The key must be created and kept by the app's owner — not generated in
CI, not committed, not shared in chat. On any machine with a JDK:

```sh
keytool -genkeypair -v \
  -keystore aeri-release.keystore \
  -alias aeri \
  -keyalg RSA -keysize 4096 -validity 10000
```

Then, in the fork's **Settings › Secrets and variables › Actions**, add:

- `ANDROID_KEYSTORE_BASE64` — `base64 -w0 aeri-release.keystore`
- `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` (`aeri`),
  `ANDROID_KEY_PASSWORD`

Keep an offline backup of the keystore file and both passwords (for
example in a password manager). GitHub secrets cannot be read back; they
are a copy for CI, not the backup.

## Verifying a signed build

The first run after the secrets are set should log `signed release build`
in the `apk` job and publish notes saying "Release-signed". On the phone,
uninstall the debug build once, install the release build, and confirm
the next published build updates it in place.
