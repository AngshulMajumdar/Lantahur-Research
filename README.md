# Lantahur & Lantyr

Two Android messengers with encrypted chats and AI-generated previews on the locked screen. Choose where previews are generated. Both apps require an ARM64 phone running Android 12 or later.

[Android download page](https://angshulmajumdar.github.io/Lantahur-Research/) · [Illustrated setup guide](https://github.com/AngshulMajumdar/Lantahur-Research/releases/latest/download/Android-Guide.pdf) · [Checksums](https://github.com/AngshulMajumdar/Lantahur-Research/releases/latest/download/SHA256SUMS.txt) · [Release history](https://github.com/AngshulMajumdar/Lantahur-Research/releases)

| App | How previews work | First setup |
| --- | --- | --- |
| [Lantahur.apk](https://github.com/AngshulMajumdar/Lantahur-Research/releases/latest/download/Lantahur.apk) | Gemma runs on each phone. Previews may differ and work offline once setup finishes. | Download the 3.49 GB model over Wi-Fi or mobile data. |
| [Lantyr.apk](https://github.com/AngshulMajumdar/Lantahur-Research/releases/latest/download/Lantyr.apk) | The service generates a shared preview. Saved previews remain available offline. | No model download. Creating new previews requires internet access. |

## Install or update

Open the signed APK and choose **Update** if Android offers it. Keep the existing installation to retain local messages, keys and downloaded models. If the signature does not match, stop and check the download. Uninstalling erases local data.

1. Choose **Add contact** on each phone. Enter a name and authenticate.
2. On one phone, select **Get a code**. On the other, enter the eight digits and select **Connect** within five minutes.
3. Hold the chat title and authenticate to read original messages. Select **Lock** or leave the chat to return to previews.
4. To reconnect after reinstalling, open the retained chat on the other phone, unlock it and choose **⋮ → Re-pair → Continue**. Pairing again does not restore deleted history.

For a group, choose **Create or join group**. Issue one invitation code at a time and wait for each member to join.

## Privacy and limitations

Generated previews can be inaccurate. The recipient sees a warning on messages sent while locked. Lantyr sends fictional context, anonymous speaker roles, reply cues and language to its preview service, which uses Groq. Original chat text and attachments are excluded from preview requests. The relay can observe delivery metadata and group membership. Group messaging relies on the server's key directory and has different trust assumptions from one-to-one messaging. Neither app has undergone an independent security audit.

## Development

Open [Lantahur](apps/lantahur) or [Lantyr](apps/lantyr) as an independent Android project. Each contains the Gradle configuration, app sources, Robolectric tests and signed-package checks for its own build. Use JDK 17 or a compatible newer JDK, Gradle 9.4.1 and Android SDK 36 with Build Tools 36.0.0. From the project directory, run

```sh
gradle :app:assembleRelease :app:testDebugUnitTest
```

The release output is unsigned. Signing credentials and hosted service secrets stay outside Git. The [maintenance guide](MAINTAINING.md) covers release verification, publication and updates. The [earlier prototype and its experimental relay](https://github.com/AngshulMajumdar/Lantahur-Research/tree/674859071503f1421164001c5419328e7248fb70) remain in Git history.
