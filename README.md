# Hop 2.4

AirDrop-style transfers between a Mac and an Android phone. Choose between three ways: the Wi-Fi both are on, a direct link that needs no network, or Bluetooth. No internet, account or cable.

## Install

**Mac** (macOS 13 or later, Apple silicon or Intel). The app is not in this repository: it comes in `Hop-2.4.zip`, or build it as described below. With that file in Downloads, paste this into Terminal:

    cd ~/Downloads && unzip -qo Hop-2.4.zip && bash Hop-2.4/install.sh

It replaces any older copy, clears the download flag (Hop is not notarised by Apple), tests real transfers, then opens Hop. If macOS asks about the local network, incoming connections or the Downloads folder, choose Allow.

**Phone** (Android 10 or later). Click the Mac at the bottom of the Hop window and scan the code once, tap Install the Hop app, and open the file. Android asks to let Chrome install apps: allow it for this one time. The same file is `mac/web/Hop.apk` in this repository.

## Connect

Open Hop on both. They find each other on the same Wi-Fi. Click the phone on the Mac or tap the Mac on the phone, check that both show the same four digits, and allow it. This is needed once. The phone then reconnects by itself, also after a restart or a change of Wi-Fi. "Disconnect all" in the Mac settings is what makes Hop ask again.

Pick the way on either device:

| | Speed | Needs | The Mac's own Wi-Fi |
|---|---|---|---|
| **Wi-Fi** | Fast on 5 GHz, about ten times slower or more on 2.4 GHz | The same Wi-Fi on both | Stays |
| **Direct** | The fastest, 5 GHz without a router in between | Nothing | Pauses while the link is on |
| **Bluetooth** | Slow, for texts, documents and a few photos | Bluetooth on for both | Stays |


- Direct: tap it once on the phone and allow it. From then on choose Direct on either device. The phone makes its own private network and the Mac joins it. The first time, macOS may ask whether Hop can use your location: allow it, because macOS lets no app join a Wi-Fi by name without that. Hop never looks at where you are.
- A Mac has one Wi-Fi radio, so it leaves its usual Wi-Fi while the direct link is on. Hop never does that without a click. The phone ends the link soon after the last file, and the Mac goes back. A Mac that is on no Wi-Fi at all joins the phone by itself while Hop is in front.
- Bluetooth: tap it once on the phone and allow it, and allow it on the Mac. Nothing has to be paired in the system's settings. After the first time, the Mac also listens for the phone when the two share no Wi-Fi, so a tap on Bluetooth on the phone is enough. What goes over it is encrypted like the rest.
- For the very first connection without any Wi-Fi: choose Bluetooth on both.
- Not in the list (some college and office Wi-Fi hides devices from each other): choose "Type the Mac's address" in the app. If that gets no answer either, use the hotspot.

## Online, between any two devices

https://hop-mac-android.vercel.app/send works in the browser on iPhone, Android, Mac and Windows. One device shows a QR code, the other scans it, and both can send. The files go straight from one to the other over an encrypted link. The website (`website`, on Vercel) only passes on two short notes with which the two find each other, locked with a key that is in the QR code. Both need internet for that. Networks that block direct links between devices are the one thing that stops it: then use the same Wi-Fi or a hotspot.

## Use

- Phone to Mac: Photos, Files or Text in the app, or Share, then Hop, in any other app. Files land in `Downloads`. Choose another folder in Settings.
- Mac to phone: drop files or folders on the window or on Hop's Dock icon, press the blue plus, or paste with Command-V. They are saved in Downloads, in the Hop folder.
- Computers and phones without Hop: File, Send with Bluetooth File Exchange on the Mac, or Settings, Send with Android's Bluetooth on the phone. These use what each system already has.
- From Terminal: `/Applications/Hop.app/Contents/MacOS/Hop photo.jpg some-folder`.

## Good to know

- The app's link to the Mac is encrypted. The page in the phone's browser is not, so use the app on Wi-Fi you share with others.
- Interrupted transfers continue by themselves, also when Hop on the Mac is restarted.
- Sending a folder again only sends what has not arrived yet.
- Slow? The picker says so when one side is on 2.4 GHz. Choose the 5 GHz network on both, or Direct. Settings, Connection, Check shows what each side sees.
- Closing the Mac window keeps transfers going; the Dock icon brings it back. Quit Hop stops them.

## Build from source

- Mac app (`mac`, Go): Go 1.25 or later and Python 3 with Pillow. `cd mac && python3 build-mac.py icon-1024.png` makes `mac/dist/Hop.app`. The first lines of `build-mac.py` say how to sign it with a certificate of your own. `install.sh` installs a `Hop.app` that lies next to it.
- Phone app (`android`, plain Java): `android/build.sh`, see its first lines. An update must be signed with the same key as the installed app, and that key is not in this repository. The Mac app hands out the copy in `mac/web/Hop.apk`, so replace that one after a build.
- Tests: `cd mac && go test ./...` for the Mac side. `tests` runs the real phone app against the real Mac program with Robolectric. It needs its libraries in `tests/lib` and `tests/deps`, and paths set up as `run.sh` describes.

`mac/web/qrcode.js` is qrcode-generator by Kazuhiko Arase, MIT licence.
