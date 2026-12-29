# AstroDX Custom Non-Root Plugin (`com.Reflektone.AstroDX.narika.custom`)

Standalone, zero-root, zero-Frida APK plugin & patcher for AstroDX Android (`arm64-v8a`), enabling:

- **Native 60fps Space UI + Multi-Source Chart Adapter** (`127.0.0.1:8787` in-APK local server):
  - **Majdata.net** (cached exact pagination, search, high-res covers, summary stats)
  - **SAOP Archive (`adxdls.saop.cc`)** (full catalog, alias search index, mirror fallback, optional PV/BGA)
  - **ADXC Community (`adxc.saop.cc`)** (discovery, search, download plans)
  - **Combined ALL Sources** + **Official Space**
  - Hidden per-origin Chromium `WebView` sessions with on-demand human verification dialog when Cloudflare challenges occur (strictly no automated CAPTCHA bypass).
- **Rich Chart Detail Dialog**:
  - Replaces blind 1-tap downloading with high-res cover, difficulty chips, remote metadata/file sizes, optional PV/BGA toggle, and live streaming byte-level progress bar (`MB / MB · MB/s`).
  - Clean ASCII-safe level folder names (`Majdata_<id>_<slug>`, `SAOP_<id>_<slug>`, `ADXC_<id>_<slug>`) so Unity `ImageLoader` (`bg.png`) and `VideoPlayer` (`pv.mp4`) work reliably even for CJK/Japanese song titles.
  - Automatic grouping into native AstroDX Collections (`Majdata.net`, `SAOP 谱库`, `ADXC 社区`).
  - Local install detection with **`↻ 强制覆盖更新`** (force overwrite update) and **`🗑 删除本地`** (local delete).
- **Audio + Visual Offset Calibration Wizard**:
  - Accessible via a floating **`⏱ 延迟校准向导`** pill visible only inside AstroDX's Settings screen.
  - 3-step workflow: Audio calibration (120 BPM low-latency 48kHz PCM metronome), Visual calibration (muted expanding ring), and Live Sync Verify with `±5ms / ±10ms` fine-tuning.
  - Writes directly to `Settings.Default.Judgement` + `settings.json` and immediately reloads `SettingsScreen.listing`.
- **Side-by-Side Package Renaming**:
  - Zero-`apktool` lossless binary patcher for both `AndroidManifest.xml` (AXML string pool + FileProvider authority) and `resources.arsc` (`ResTable_package.name`), defaulting to `com.Reflektone.AstroDX.narika.custom`.

## Local Build

Requirements: JDK 17 (`javac`, `keytool`), Android SDK (`ANDROID_HOME` with `platforms/android-*`, `build-tools/*`, `ndk/*`), Python 3.10+.

```bash
python3 apk-plugin/build_and_patch_apk.py \
  --base-apk /path/to/2.2.0.0023.apk \
  --out-apk ./AstroDX-custom-signed.apk \
  --package-name com.Reflektone.AstroDX.narika.custom \
  --keystore /path/to/release.jks \
  --key-alias myalias \
  --store-pass "$KEYSTORE_PASSWORD" \
  --key-pass "$KEY_PASSWORD"
```

## Automated Nightly Releases (GitHub Actions)

See [`.github/workflows/nightly-custom-apk.yml`](../.github/workflows/nightly-custom-apk.yml).
Configure these repository secrets for consistent release signing:

| Secret | Description |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | Base64-encoded JKS/PKCS12 signing keystore |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore password |
| `ANDROID_KEY_ALIAS` | Signing key alias |
| `ANDROID_KEY_PASSWORD` | Key password |
