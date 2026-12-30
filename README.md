# a6000-remote

A web remote control for the **Sony A6000 (ILCE-6000)** that runs *inside* the camera. Install the app, open it on the
camera and use any phone, tablet or computer browser on the same network: live view, shooting, settings and photo
gallery. Nothing to install on the phone, no cloud, no account.

The page is available in **English and Spanish** (button in the header). The camera screen follows the language set in
the camera menu.

![The web remote in a desktop browser: live view, shooting controls and focus settings](docs/web-desktop.jpg)

| On the camera | QR code to open the remote |
| --- | --- |
| ![Camera screen with the address of the remote over the live view](docs/camera-screen.jpg) | ![Camera screen with a QR code and the address](docs/camera-connect.jpg) |

<img src="docs/web-phone.png" width="300" alt="Color recipes and white balance on a phone, with the dark theme">

## What it does

- **Live view** at about 20-25 fps, over a WebSocket that never queues more than two frames, so a slow network lowers
  the frame rate instead of adding delay. Histogram, full screen and focus magnifier.
- **Shooting** with or without autofocus, power zoom, burst, bracketing and the camera's 2 s / 10 s self-timer, with a
  countdown you can cancel. A photo is only reported as saved once the file is on the card.
- **Touch focus**: tap the image to focus there.
- **Settings**: exposure mode, aperture, shutter speed, EV, ISO, metering, white balance, creative style, picture
  effects, DRO, HDR, focus modes, file format and size. Options the camera would ignore are hidden.
- **Color recipes** for the JPEG, plus fine tuning of color, contrast, saturation and sharpness.
- **Interval timer** and **focus stacking** by points. [`stack.py`](stack.py) merges a stacking series on the computer.
- **Gallery**: browse, download, rotate and delete photos.
- **Own Wi-Fi network**: without a router, the camera creates its own network and shows a QR code to join it.

## Requirements

- A Sony A6000. It is the only model this has been tested on.
- To install the first time: a USB cable and [Sony-PMCA-RE](https://github.com/ma1co/Sony-PMCA-RE).
- Only if you want to build it yourself: JDK 17 or later and the Android SDK (platform 34).

> [!WARNING]
> This is an unofficial project, not affiliated with Sony. It runs custom software on the camera and uses
> undocumented interfaces. Use it at your own risk.

## Install

You do not need to build anything: every [release](https://github.com/alexwing/a6000-remote/releases/latest) includes the
APK.

### 1. Download

1. The app: `a6000-remote-1.2.apk` from the [latest release](https://github.com/alexwing/a6000-remote/releases/latest).
2. The USB installer: `pmca-gui` for Windows or macOS from the
   [Sony-PMCA-RE releases](https://github.com/ma1co/Sony-PMCA-RE/releases/latest). On Linux, follow
   [its instructions](https://github.com/ma1co/Sony-PMCA-RE#linux).

### 2. Install it over USB

1. Turn the camera on with a charged battery and connect it by USB. If the computer does not find it, set MENU → Setup →
   USB Connection to **MTP** or **Mass Storage**.
2. Open `pmca-gui` and go to the **Install app** tab.
3. Choose **Select an apk**, press **Open apk...** and pick the file you downloaded.
4. Press **Install selected app** and wait for it to finish before unplugging the camera.

From the command line, with `pmca-console`:

```bash
pmca-console install -f a6000-remote-1.2.apk
```

### 3. Open it

1. Set up Wi-Fi on the camera (MENU → Wireless → Access Point Settings).
2. Open **a6000 Remote** from the camera's application list.
3. Open the address shown on the camera screen, such as `http://<camera ip>:8080`, or press **Fn** for a QR code.

Away from home, press **Fn** and then the center button: the camera creates its own network and shows the QR codes.
That network has no Internet, so many phones keep using mobile data and the remote does not load: turn off mobile data,
and if the phone asks, choose to stay connected.
**MENU** closes the app.

### Updating over Wi-Fi

While the app is open it starts ADB on port 5555, so later versions do not need the cable. The script needs `adb`,
`curl` and Bash (Git Bash on Windows; it uses `cygpath`), and
[OpenMemories: Tweak](https://github.com/ma1co/OpenMemories-Tweak) installed on the camera:

```bash
./install.sh <camera ip> a6000-remote-1.2.apk
```

## Building from source

```bash
git clone https://github.com/alexwing/a6000-remote.git
cd a6000-remote
./gradlew assembleDebug
```

Set `ANDROID_HOME`, or create a `local.properties` file with `sdk.dir=<path to the SDK>`. The result is
`app/build/outputs/apk/debug/app-debug.apk`.

Install it with `pmca-console install -f <apk>` or with `install.sh`, which uses this file by default. A build of your own
is signed with your own key, so the camera will not install it over the release: uninstall the app first.

## Merging a focus stacking series

Needs Python 3, [Pillow](https://python-pillow.org) and [Hugin](https://hugin.sourceforge.io):

```bash
python stack.py --camera http://<camera ip>:8080
```

It takes the latest series from the camera and leaves the result in `stacked/`. See `python stack.py --help` to choose
the photos or use a folder on the computer.

## Security

**There is no password.** While the app is open, anyone on the same network can see the live view, take, download and
delete photos, and connect to the camera over ADB. Use it only on networks you trust, or on the camera's own network,
which is protected with WPA2. Requests coming from other websites are rejected, but that is not authentication.

## API

The page uses a small HTTP API you can also call yourself. Routes that change something need `POST` and the header
`X-A6000-Remote: 1`; parameters go in the query string.

```bash
curl http://<camera ip>:8080/api/status
curl -X POST -H "X-A6000-Remote: 1" "http://<camera ip>:8080/api/shoot?af=1"
curl "http://<camera ip>:8080/api/photos?limit=20&offset=0"
```

Other programs can open the live view as MJPEG at `/stream.mjpg`. All routes are in
[`RemoteServer.java`](app/src/main/java/com/example/a6000remote/RemoteServer.java).

## Good to know about the camera

- An app cannot move the A6000's focus motor, so focus stacking uses autofocus on each point.
- Decoding full 24 MP images on the camera can run it out of memory; the browser does that work.

## Credits

Built on the work of [ma1co](https://github.com/ma1co) and the OpenMemories project. See
[THIRD_PARTY.md](THIRD_PARTY.md).

## License

[MIT](LICENSE). The third-party components keep their own licenses, listed in
[THIRD_PARTY.md](THIRD_PARTY.md).
