# Maintaining the Android releases

Maintain both Android projects on the same main branch. Keep each package name, signing certificate, and private storage layout stable. Increase the internal Android version code for each update. Use the display name Release and the filenames Lantahur.apk and Lantyr.apk.

## Check both builds

Build each project independently using the commands in the README. After signing each aligned APK with the existing offline signing key, put the Android build tools on PATH and run these commands from the corresponding project directory with TEST_APK set to the absolute path of that signed file.

```sh
python3 checks/verify-standalone.py "$TEST_APK"
gradle -I checks/standalone-release.gradle :app:testDebugUnitTest
apksigner verify --verbose --print-certs "$TEST_APK"
```

Compare the signer with the preceding release. The current SHA-256 certificate fingerprint for both packages is `dde2de8dbe4fdc53bc0514fd9df21de21c2040d028014335ea124c643a9fa106`. The release checks use the compiled JVM classes and signed APK resources. They do not exercise physical-device installation, biometric hardware, native inference, or the live preview provider.

## Publish together

1. Verify both signed APKs and publish them on the [download site](https://lantahur-research-download.nativesequoia64.chatgpt.site/). Keep credentials and APKs out of the Git tree.
2. Place the current guide in `docs/downloads`. From a directory containing the three approved files, run `sha256sum Lantahur.apk Lantyr.apk Android-Guide.pdf`. Save that output as `docs/downloads/SHA256SUMS.txt`. Confirm the download sizes on the page.
3. Commit both source projects and the checksum change together. The Android release workflow runs on checksum changes on main. It verifies both downloads against the committed digests, creates a release tagged with the commit prefix, and downloads the assets again to check them. A mismatch stops publication before the release is created. If a transfer fails, inspect the run and any existing draft before retrying.
4. Confirm that both GitHub Pages buttons and the guide open correctly. The Pages source is the docs directory on main. The alternate site remains available during release changes. Check retained history, groups, re-pairing, previews and relocking on real devices before making hardware compatibility claims.
