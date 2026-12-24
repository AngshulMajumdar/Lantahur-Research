# Lantahur

**Android research prototype for encrypted messaging and locally generated alternative dialogue**

[Project page and APK](https://angshulmajumdar.github.io/Lantahur-Research/) · [Release 0.5.1](https://github.com/AngshulMajumdar/Lantahur-Research/releases/tag/v0.5.1) · [Test records](results/) · [Build instructions](#build-and-reproduce)

Lantahur investigates whether a small on-device language model can maintain a coherent alternative conversation as speakers alternate, change topics and reply to earlier messages. The authenticated view displays the original thread. The locked view displays a separate conversation. The prototype uses synthetic test data and has had no independent security audit.

## Try the pilot

Download the signed ARM64 APK from the [project page](https://angshulmajumdar.github.io/Lantahur-Research/). Android 12 or later is required. Allow about 7 GB free. First launch schedules a 3.49 GB Gemma 4 E4B download over mobile data or Wi-Fi. Lab provides progress and a pause button. Model loading and inference run locally.

The release installs separately from earlier debug builds. Long-press a message and authenticate to reach the one-phone check. It needs no invitation. A live conversation requires two distinct, unused invitations from the same relay. The APK does not include public registration or access to a shared inbox. Compare the full identity codes through a trusted channel before accepting a pairing. Use only synthetic conversations.

## Research design

1. **Message transport.** Two Android clients use libsignal with an application-specific pairing procedure and an HTTPS mailbox. A separate restricted sending path lets a locked device send a message. The recipient sees an unverified-sender warning and can decide whether to reply. The warning describes authentication state and cannot identify who held the device.
2. **Temporal context.** The selector divides the exchange into blocks of 20 turns. Within a block it considers up to 15 earlier positions, retains up to five recent positions and allows up to three additional positions. An explicit reply can cross a block boundary. The selector uses lexical overlap, speaker changes and reply cues.
3. **Local generation.** The client constructs a prompt from selected alternative lines, turn roles and dialogue cues. Original messages inform selection locally. The model receives generated conversation history. Locked-mode unverified text is isolated from the model context. The pilot supports English, Bengali, Hindi, Benglish and Hinglish.
4. **Evaluation.** Tests exercise message delivery, replay handling, filter decisions and explicit replies across a reset. The protocol tests and generated-text tests are separate.

| Experiment | Observed result | Scope |
| --- | --- | --- |
| Encrypted message exchange | 194 packets, two session restorations per peer | Desktop JVM, libsignal |
| Temporal selection | 18,915 cases and 194 prompt checks | Synthetic input including a distinctive test string |
| Local inference | Nine of nine turns passed the output filter | Desktop CPU, three language settings, turns 20–22 |
| Storage and transport | Seven mailbox and 18 relay tests passed | Disposable local services |
| Download recovery | Interrupted transfer resumed at the saved byte | Simulated Android networking |

The desktop inference record comes from the 0.4 integration run with the same model and temporal selector. The small sample measures filter acceptance only. Coherence over long conversations, false acceptance of sensitive outputs, device memory, physical biometrics, real cellular transfers and battery use remain open questions.

## Limits and data handling

The pilot supports one contact and 194 user messages. Model output can be inappropriate or inconsistent. This work makes no guarantee of plausible deniability, anonymity or protection against device inspection. The alternative dialogue and some selection metadata are stored outside the encrypted thread. The relay can observe timing, sizes and enrollment information. Model files come directly from their distribution host. The project website has no role in chat transport.

## Build and reproduce

Use JDK 17, Gradle 9.4.1, Android SDK platform 36 and Build Tools 36.0.0. Set ANDROID_HOME and JAVA_HOME for the installed SDK and JDK. The build produces an unsigned APK. Release signing material is excluded.

```bash
gradle :app:assembleRelease
```

For Linux checks, use Python 3.12, OpenSSL, the same JDK and a Gradle distribution with GRADLE_HOME set to its root. Build once first so the libsignal dependency is present. The test harness validates the downloaded JSON jar against its pinned digest.

```bash
python3 -m venv .venv
source .venv/bin/activate
python3 -m pip install -r relay/requirements.txt
mkdir -p build
export JSON_JAR="$PWD/build/json.jar"
curl -fL https://repo.maven.apache.org/maven2/org/json/json/20250517/json-20250517.jar -o "$JSON_JAR"
bash checks/run.sh
```

The optional CPU experiment requires litert-lm-api 0.21.0 and [the pinned LiteRT model](https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/blob/b36a48015f01c40eb6f973fc4dd3b7e67d1f734e/gemma-4-E4B-it.litertlm). The probe checks its SHA-256 and reports timings and gate decisions without printing conversation text.

```bash
python3 -m pip install litert-lm-api==0.21.0
bash checks/temporal/host.sh /absolute/path/to/gemma-4-E4B-it.litertlm 3 4 0
```

## Repository guide

- [Android client](app/src/main/java/dev/lantahur/lab/) includes the temporal selector, output checks, thread storage, pairing, sender warnings and resumable downloads.
- [Checks](checks/) and [network simulations](mobile/) contain synthetic fixtures and test drivers.
- [Relay](relay/) is a loopback test implementation. The hosted infrastructure and deployment credentials are separate.
- [Pages](docs/) contains the static download page and [APK checksum](docs/SHA256SUMS.txt).

## Dependencies

Versions are pinned in [the app build file](app/build.gradle.kts). The app uses [libsignal](https://github.com/signalapp/libsignal) (AGPL-3.0), [Tink](https://github.com/tink-crypto/tink-java), [Bouncy Castle](https://www.bouncycastle.org/) and [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM). Model weights are fetched separately. See the upstream repositories for their licenses and notices. Lantahur is an independent research prototype.
