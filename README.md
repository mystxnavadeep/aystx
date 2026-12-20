# <img src="docs/icon.svg" width="40" height="40" align="absmiddle" alt=""> aystx

Dual-backend Android screen-control assistant (`com.aystx.com`) supporting **ChatGPT Pro (Skydive)** and **Sarvam GLM-5.3 Flash (Hybrid Accessibility Agent)**, based on [Joyride](https://github.com/fundotinc/joyride).

**[Download Latest APK](https://github.com/mystxnavadeep/aystx/releases/latest)**

You’ll need an ARM64 phone running **Android 13 or later** (SDK 33+), plus either a ChatGPT Pro account with Skydive access or a Sarvam Token Factory API key.

## How to use

1. Install `aystx.apk` from [Releases](https://github.com/mystxnavadeep/aystx/releases).
2. Choose your AI backend: sign in with ChatGPT or tap **Use Sarvam GLM-5.3 Flash** to enter your Sarvam Token Factory API key.
3. Tap **Enable app access**, then turn on **aystx Controls** in Android’s Accessibility settings.
4. Tap **Start**.

On Samsung Galaxy, go to **Accessibility → Installed apps → aystx Controls** and turn on the top switch.

To launch from Quick Settings, open the **•••** menu, choose **Add to Quick Settings**, and confirm. Tap the **aystx** tile to start a session. When it shows **Active**, tap it again to stop sharing.

To add a home screen widget, open the **•••** menu and choose **Add Widget to Home**.

## Develop

Use JDK 21, Android SDK 37, Build Tools 37.0.0 or 36.0.0, and Node 24+. Set `JAVA_HOME` and `ANDROID_HOME`.

For a debug build (`com.aystx.com.debug`), run `./gradlew assembleDebug` and install `app/build/outputs/apk/debug/app-debug.apk`.
Look for **aystx Dev** and **aystx Controls (Dev)** when testing alongside the release app.

```sh
./gradlew testDebugUnitTest lintRelease
node --test tests/*.test.mjs
./gradlew connectedDebugAndroidTest  # Set ANDROID_SERIAL first
```

The [device benchmark](docs/benchmark.md) runs locally without an account.

## Release & CI

GitHub Actions (`.github/workflows/release.yml`) automatically runs unit tests, Node tests, Android lint, builds the signed release APK (`com.aystx.com`), verifies alignment and signature, and publishes `aystx.apk` + `aystx.apk.sha256` to GitHub Releases on pushes to `main` and `v*` tags.

To sign releases with your own keystore instead of the CI fallback key, configure these repository secrets:

- `SIGNING_KEYSTORE_BASE64`: Base64-encoded `.p12` / `.jks` keystore
- `SIGNING_STORE_PASSWORD`: Keystore password
- `SIGNING_KEY_ALIAS`: Key alias
- `SIGNING_KEY_PASSWORD`: Key password (optional if same as store password)

---

[MIT License](LICENSE). Based on Joyride by [fun.inc](https://fun.inc/). Not affiliated with OpenAI or Google.
