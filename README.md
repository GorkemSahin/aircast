<p align="center"><img src="art/icon.svg" width="120" alt="AirCast icon"></p>

# AirCast: AirPlay 2 receiver for Android TV, for iPhone and Mac

AirCast is a free, open source AirPlay 2 receiver for Android TV and Google TV.
It shows the screen of an iPhone or a Mac on your TV, with sound, at up to 1080p and 60 frames a second.
It also plays videos you send with the **AirPlay button**, for example from Photos.
You need no Apple TV, no app on the iPhone, no cable, no account and no cloud.

- **Works with what the iPhone already has.** Open Screen Mirroring, or tap the AirPlay button of a video, and choose your TV.
- **Smooth.** Each frame stays on the TV as long as it did on the phone, so 60 fps video plays without repeating judder.
- **Sound in sync.** Sound is timed to the picture, and lost Wi-Fi packets are skipped quickly.
- **Light.** The TV's video chip does the decoding (MediaCodec). Only upright HDR videos up to 720p are decoded by the processor, because the chip cannot turn them.
- **Stays at home.** AirCast has no account and no server. Mirroring stays inside your network. For a video that is in iCloud, the phone gives the TV a link and the TV gets it from Apple. The TV can be seen only while AirCast is open.

## What works

| | |
|---|---|
| iPhone screen mirroring | Yes, 1080p up to 60 fps, with sound. Tested with iOS 27 |
| Mac screen mirroring | Yes, 1080p up to 60 fps, with sound. Tested with macOS 27 on an M1 MacBook Air |
| AirPlay button in Photos on iPhone and Mac | Yes, wide and upright videos, with sound, pause and seeking |
| Upright HDR (10-bit HEVC) videos | Yes, up to 720p at 30 fps. Larger ones lie on their side on Android 9, and are turned by the graphics chip on newer versions |
| One window of a Mac, or the TV as an extra screen | Yes. Tested with macOS 27. VLC in full screen does not work as a window, see [Questions](#questions) |
| iPad | Not tested |
| AirPlay button in YouTube | No. Its videos have an address that only the phone can open |
| AirPlay button in other apps (Safari) | Not tested |
| Delay when mirroring | About 0.4 to 0.6 seconds. Good for video and photos, too much for games |
| Music only, without the screen | No |
| Netflix, Disney+ and other protected video | No |
| Mirroring in 4K, HDR or HEVC | No |

It was made for a TCL TV with Android 9 and a Realtek chip. It also runs on an XGIMI projector with Android 14 (model WM03H), tested with test videos and a test stream. Other Android TV and Google TV devices with Android 9 or later may work but are not tested.

> **There is no PIN.** While AirCast is open, anyone on your home network can show their screen or a video on the TV. Close it when you are done.

## Mirror your iPhone to Android TV

1. Connect the iPhone and the TV to the same home network.
2. Open **AirCast** on the TV.
3. On the iPhone, open **Control Center** and tap **Screen Mirroring** (two rectangles).
4. Choose your TV. It has the name from its own settings, for example "Living Room TV".

To see a video on the whole TV, turn the phone sideways and play it full screen.

## Mirror your Mac to Android TV

1. Open **AirCast** on the TV.
2. On the Mac, open **Control Center**, then **Screen Mirroring**, and choose your TV.

For a Mac there is also [MacCast](https://github.com/GorkemSahin/maccast), which has its own Mac app and a faster mode.

## Play a video with the AirPlay button

1. Open **AirCast** on the TV.
2. Open a video, for example in Photos, and tap or click the **AirPlay** button. On an iPhone it can be in the share menu.
3. Choose your TV. It gets the video itself, so it plays in its own quality.

If the network is too slow, the video waits and goes on when there is enough again. If the network drops out, it goes on where it was, unless nothing comes for a minute.

## The TV's remote control

| Button | While a video plays |
|---|---|
| OK, or play and pause | Pauses and plays |
| Left and right | Jumps 10 seconds. Hold it to go on |
| Back | Ends the video or the mirroring. Press it again to close AirCast |

## Two phones at once

The last one to start gets the screen. The one before is disconnected.

## Build

There is no ready-made download yet. The scripts are for macOS. You need a JDK, `adb`, and the Android SDK (build tools and one platform).

1. Get the source code of four things and unpack them into these folders:

   | Folder | What | Version used |
   |---|---|---|
   | `third_party/ndk/android-ndk-r27d` | [Android NDK](https://developer.android.com/ndk/downloads) | r27d |
   | `third_party/openssl` | [OpenSSL](https://github.com/openssl/openssl/releases) | 3.5.10 |
   | `third_party/libplist` | [libplist](https://github.com/libimobiledevice/libplist/releases), release archive | 2.9.1 |
   | `third_party/ffmpeg` | [FFmpeg](https://ffmpeg.org/download.html), used for its HEVC decoder only | 9.1 |

2. Build:
   ```bash
   ./build-deps.sh          # once. Adds one file to the FFmpeg source
   ./tv/build-native.sh     # once, and after changes in tv/native or third_party/uxplay
   ./tv/build.sh            # makes AirCast.apk
   ```
   This builds for 32-bit ARM, which is what many Android TVs use, even with a 64-bit chip. For a 64-bit system, add `arm64-v8a` to the first two commands. That build is not tested.

3. Turn on network debugging on the TV and install:
   ```bash
   adb connect TV_ADDRESS:5555
   adb install -r AirCast.apk
   ```
4. Turn network debugging off again.

## How it works

| Step | How |
|---|---|
| Find the TV | Bonjour, through Android's own service discovery |
| Talk AirPlay 2 | `Ap2Server.java`: pairing without a PIN, an encrypted connection, a play queue for videos |
| Mirroring | `Ap2Mirror.java`: opens the encrypted picture and sound |
| Answer FairPlay's setup | [UxPlay](https://github.com/FDH2/UxPlay)'s code, in C |
| Decode the picture | Hardware MediaCodec. FFmpeg for upright 10-bit HEVC |
| Decode the sound | MediaCodec, AAC-ELD for mirroring |
| Show | Frames are planned in whole screen refreshes. Mirroring has a 200 ms buffer against Wi-Fi stalls |

## Why AirPlay to Android TV stutters, and what fixed it

These were measured on the TV above. They may help if you write something similar.

- **The stream does not say its frame rate.** Neither the iPhone nor the Mac writes it into the H.264 header (SPS). The TV's Realtek decoder then switched back and forth between 30 and 60 fps. `Sps.java` adds the timing fields, and the switching stopped.
- **The iPhone does not promise that frames come in order.** So the decoder held about 6 frames back instead of 3. `Sps.java` adds that promise to the header. Together with a limit on the delay, this cut the delay from 1.3 to 0.45 seconds in a replay of a real session.
- **The phone sends only when the screen changes.** A pause is not a fault. The clock must not take it as one.
- **One lost sound packet could stop all sound for 2.8 seconds.** An iPhone may answer a request for a lost packet with an empty one, and waiting for it stops everything after it. AirCast skips sound whose time has passed.
- **MediaCodec's `onFrameRendered` can be one refresh late.** On this TV that happens when no new frame follows. It showed 6% wrong frames where `dumpsys SurfaceFlinger --latency` showed 0.2%.
- **Android's MediaPlayer can be seconds wrong.** With trimmed iPhone videos its clock jumped 2 to 3 seconds ahead at the start, so sound and picture came apart. AirCast has its own player, which reads the trim marks (edit lists) itself.
- **A receiver must say it is a TV.** Without `at=1` in its Bonjour record, an AirPlay 2 receiver with an unknown model name is taken for a loudspeaker.
- **Android 14 can refuse the name.** Its service discovery wants a name that no other service of the device has, even of another kind, and the TV remote service already has the device's name. No error reaches the app. AirCast adds a space at the end that is not seen.
- **The video layer may not turn a picture, and not say so.** The projector's layer takes `KEY_ROTATION` without an error and shows the picture lying and squeezed. A screenshot looks right, because the graphics chip draws it. Only the log of the display hardware tells. AirCast lets the graphics chip turn the picture.
- **A decoder can fail now and then.** The projector's decoders sometimes break at the start of a video that plays well the next time. They may give an error, or take every picture and give none back. AirCast tries again, up to two times. While mirroring it cannot, because the phone cannot be asked to begin again. It ends the session and says so.
- **The display service of Android can crash.** On the projector it did so while it cleared away the pictures of an earlier video, and Android's screen started anew. On Android 14 and later AirCast gives every video a new layer, so that old pictures are not in the way. Taking screenshots while a video plays may also set it off there.
- **Some devices call an iPhone's HDR video Dolby Vision and have no decoder for it.** It is HEVC with extra notes. AirCast plays it as HEVC.

## Questions

**Does it work on Fire TV, Xiaomi, Sony, Philips or another projector?** It may, if the device has Android 9 or later. It is not tested there.

**The iPhone does not see the TV.** Check that AirCast is open on the TV and that both are on the same network. Guest networks often keep devices apart.

**A video app shows a black picture.** The video is protected. AirCast cannot show it.

**The TV says that the picture is empty.** The Mac is connected but sends only black. Choose a window or the entire screen in its Screen Mirroring menu. Protected videos always stay black.

**I share a VLC window, and it turns black in full screen.** VLC hides its window and opens a new one for full screen, so the Mac has nothing left to share. The sound goes on. Share the entire screen, or use the TV as an extra screen. AirCast cannot change this.

**The AirPlay button of an app does not work.** It is tested with Photos on iPhone and Mac. Try Screen Mirroring instead, and please open an issue.

**Is it real AirPlay 2?** It speaks the AirPlay 2 protocol for video and screen mirroring. Playing music in several rooms at once is not supported.

## Measure

Start AirCast with a trace, mirror something, then read the trace:

```bash
adb shell am start -n local.aircast/.MainActivity --ez trace true
mkdir -p traces
tools/pull.sh TV_ADDRESS
```

It says what the phone sent, how late it came, and how evenly the TV showed it. The trace holds times and sizes only, no picture or sound. Start AirCast with `--ez trace false` to turn it off.

`tools/replay.sh` plays a test stream with a recorded trace's timing, so you can test without a phone.

## Türkçe

AirCast, iPhone veya Mac ekranını kablosuz olarak Android TV'ye yansıtan ücretsiz ve açık kaynaklı bir AirPlay 2 alıcısıdır. Fotoğraflar'daki bir videoyu AirPlay düğmesiyle de TV'de oynatır. Apple TV gerekmez. TV'de AirCast'i aç, iPhone'da **Denetim Merkezi → Ekran Yansıtma**'ya ya da videonun AirPlay düğmesine dokun ve TV'ni seç. Ses de TV'den gelir. Netflix gibi korumalı videolar görünmez.

## License and thanks

[GPL-3.0](LICENSE), because AirCast contains [UxPlay](https://github.com/FDH2/UxPlay) 1.73.7 (`third_party/uxplay`), which is under the same license. One file of it is changed, `lib/raop_buffer.c`, and the change is marked there. UxPlay builds on RPiPlay, shairplay and playfair. Thanks to everyone who worked out the protocol.

If you build AirCast, the app also contains parts of [FFmpeg](https://ffmpeg.org) (LGPL-2.1 or later) in a library of its own, `libsoftvideo.so`, and of [OpenSSL](https://www.openssl.org) (Apache-2.0) and [libplist](https://github.com/libimobiledevice/libplist) (LGPL-2.1 or later). Their source is not in this repository. The file added to FFmpeg is in `tv/native/soft/ffmpeg`.

AirCast is not made or approved by Apple. AirPlay, iPhone, iPad, Mac and Apple TV are trademarks of Apple Inc. Android TV and Google TV are trademarks of Google LLC.
