<p align="center"><img src="art/icon.svg" width="120" alt="AirCast icon"></p>

# AirCast: AirPlay screen mirroring from iPhone and Mac to Android TV at 60 fps

AirCast is a free, open source AirPlay receiver for Android TV and Google TV.
It shows the screen of an iPhone or a Mac on your TV, with sound, at up to 1080p and 60 frames a second.
You need no Apple TV, no app on the iPhone, no cable, no account and no cloud.

- **Works with what the iPhone already has.** Open Screen Mirroring and choose your TV.
- **Smooth.** Each frame stays on the TV as long as it did on the phone, so 60 fps video plays without repeating judder.
- **Sound in sync.** Sound is timed to the picture, and lost Wi-Fi packets are skipped quickly.
- **Light.** The TV's video chip does the decoding (MediaCodec).
- **Stays at home.** Nothing leaves your network. The TV can be seen only while AirCast is open.

## What works

| | |
|---|---|
| iPhone screen mirroring | Yes, 1080p up to 60 fps, with sound. Tested with iOS 27 |
| Mac screen mirroring | Yes, 1080p up to 60 fps, with sound. Tested with macOS 27 on an M1 MacBook Air |
| iPad | Not tested |
| Delay | About 0.4 to 0.6 seconds. Good for video and photos, too much for games |
| AirPlay button inside an app (Photos, YouTube, Safari) | No. Mirror the whole screen instead |
| Music only, without the screen | No |
| Netflix, Disney+ and other protected video | No |
| 4K, HDR, HEVC | No |

It was made for and tested on one TV: a TCL with Android 9 and a Realtek chip. Other Android TV and Google TV devices with Android 8 or later may work but are not tested.

> **There is no PIN.** While AirCast is open, anyone on your home network can show their screen on the TV. Close it when you are done.

## Mirror your iPhone to Android TV

1. Connect the iPhone and the TV to the same home network.
2. Open **AirCast** on the TV.
3. On the iPhone, open **Control Center** and tap **Screen Mirroring** (two rectangles).
4. Choose your TV.

To see a video on the whole TV, turn the phone sideways and play it full screen.

## Mirror your Mac to Android TV

1. Open **AirCast** on the TV.
2. On the Mac, open **Control Center**, then **Screen Mirroring**, and choose your TV.

For a Mac there is also [MacCast](https://github.com/GorkemSahin/maccast), which has its own Mac app, an encrypted stream and a faster mode.

## Build

There is no ready-made download yet. The scripts are for macOS. You need a JDK, `adb`, and the Android SDK (build tools and one platform).

1. Get the source code of three things and unpack them into these folders:

   | Folder | What | Version used |
   |---|---|---|
   | `third_party/ndk/android-ndk-r27d` | [Android NDK](https://developer.android.com/ndk/downloads) | r27d |
   | `third_party/openssl` | [OpenSSL](https://github.com/openssl/openssl/releases) | 3.5.10 |
   | `third_party/libplist` | [libplist](https://github.com/libimobiledevice/libplist/releases), release archive | 2.9.1 |

2. Build:
   ```bash
   ./build-deps.sh          # once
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
| Talk AirPlay | The protocol part of [UxPlay](https://github.com/FDH2/UxPlay), in C |
| Decode the picture | Hardware MediaCodec, H.264 |
| Decode the sound | MediaCodec, AAC-ELD |
| Show | Frames are planned in whole screen refreshes, with a 200 ms buffer against Wi-Fi stalls |

## Why AirPlay to Android TV stutters, and what fixed it

These were measured on the TV above. They may help if you write something similar.

- **The stream does not say its frame rate.** Neither the iPhone nor the Mac writes it into the H.264 header (SPS). The TV's Realtek decoder then switched back and forth between 30 and 60 fps. `Sps.java` adds the timing fields, and the switching stopped.
- **The iPhone does not promise that frames come in order.** So the decoder held about 6 frames back instead of 3. `Sps.java` adds that promise to the header. Together with a limit on the delay, this cut the delay from 1.3 to 0.45 seconds in a replay of a real session.
- **The phone sends only when the screen changes.** A pause is not a fault. The clock must not take it as one.
- **One lost sound packet could stop all sound for 2.8 seconds.** An iPhone may answer a request for a lost packet with an empty one, and UxPlay waits until its buffer is full. AirCast waits 0.26 seconds, and skips sound whose time has passed.
- **MediaCodec's `onFrameRendered` can be one refresh late.** On this TV that happens when no new frame follows. It showed 6% wrong frames where `dumpsys SurfaceFlinger --latency` showed 0.2%.

## Questions

**Does it work on Fire TV, Xiaomi, Sony, Philips or a projector?** It may, if the device has Android 8 or later. It is not tested there.

**The iPhone does not see the TV.** Check that AirCast is open on the TV and that both are on the same network. Guest networks often keep devices apart.

**A video app shows a black picture.** The video is protected. AirCast cannot show it.

**The AirPlay button in Photos or in another app says "could not connect".** That button sends the video itself, not the screen. AirCast only supports Screen Mirroring.

**Is it a replacement for AirPlay 2?** No. It uses the older AirPlay screen mirroring protocol, which current iPhones and Macs still speak.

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

AirCast, iPhone veya Mac ekranını kablosuz olarak Android TV'ye yansıtan ücretsiz ve açık kaynaklı bir uygulamadır. Apple TV gerekmez. TV'de AirCast'i aç, iPhone'da **Denetim Merkezi → Ekran Yansıtma**'ya dokun ve TV'ni seç. Ses de TV'den gelir. Netflix gibi korumalı videolar görünmez.

## License and thanks

[GPL-3.0](LICENSE), because AirCast contains [UxPlay](https://github.com/FDH2/UxPlay) 1.73.7 (`third_party/uxplay`), which is under the same license. One file of it is changed, `lib/raop_buffer.c`, and the change is marked there. UxPlay builds on RPiPlay, shairplay and playfair. Thanks to everyone who worked out the protocol.

AirCast is not made or approved by Apple. AirPlay, iPhone, iPad, Mac and Apple TV are trademarks of Apple Inc. Android TV and Google TV are trademarks of Google LLC.
