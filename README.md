# Hop 3.1

AirDrop-style transfers between a Mac and an Android phone, or between two Android phones. With or without a Wi-Fi in common, and with no internet, account or cable. Hop finds what is nearby and picks the fastest way by itself.

## Install

**Mac** (macOS 13 or later, Apple silicon or Intel). The app is not in this repository: it comes in `Hop-3.1.zip`, or build it as described below. With that file in Downloads, paste this into Terminal:

    cd ~/Downloads && unzip -qo Hop-3.1.zip && bash Hop-3.1/install.sh

It replaces any older copy, clears the download flag (Hop is not notarised by Apple), tests real transfers, then opens Hop. If macOS asks about the local network, incoming connections or the Downloads folder, choose Allow.

**Phone** (Android 10 or later). From a phone that has Hop: Settings, Give Hop to another phone. From the Mac: Click the Mac at the bottom of the Hop window and scan the code once, tap Install the Hop app, and open the file. Android asks to let Chrome install apps: allow it for this one time. The same file is `mac/web/Hop.apk` in this repository.

## Connect

Open Hop on both. They find each other on the same Wi-Fi, or over Bluetooth without one. Tap the other device, check that both show the same four digits, and allow it. This is needed once. From then on they connect by themselves, also after a restart or a change of Wi-Fi.

On its first start the phone app asks for two things, once: finding devices nearby, and notifications. On the Mac, click "Let Hop use Bluetooth" once if you want it to find the phone without a shared Wi-Fi. If Wi-Fi or Bluetooth is off on the phone, Hop shows a switch for it. Android does not let an app turn them on without that tap.

Hop starts with whatever is there and moves to something faster while the files are on their way:

| | Speed | Between phone and Mac | Between two phones |
|---|---|---|---|
| **Same Wi-Fi** | Fast on 5 GHz, about ten times slower or more on 2.4 GHz | By itself | By itself |
| **Private Wi-Fi** | The fastest, 5 GHz without a router in between | After a click, because the Mac leaves its own Wi-Fi meanwhile. By itself when the Mac is on no Wi-Fi | By itself |
| **Bluetooth** | Slow, for texts, documents and a few photos | By itself when the two share no Wi-Fi | By itself, until the private Wi-Fi is there |

- To always use one way, click the small label with the current way, on either device, and choose it. "Automatic" goes back.
- A Mac has one Wi-Fi radio, so it leaves its usual Wi-Fi while the private one is on. Hop never does that without a click. The phone ends the link soon after the last file, and the Mac goes back. The first time, macOS may ask whether Hop can use your location: allow it, because macOS lets no app join a Wi-Fi by name without that. Hop never looks at where you are.
- Nothing has to be paired in the system's Bluetooth settings, and what goes over it is encrypted like the rest.
- Not in the list (some college and office Wi-Fi hides devices from each other): turn on Bluetooth on both, or choose "Type the Mac's address" in the app. If that gets no answer either, use the hotspot.
- To remove a device: Settings, Your devices on the phone. "Disconnect all" in the Mac settings makes every phone ask again.

## Someone without Hop

Show them a code: "Guest Code" at the top of the Mac window, or the QR button at the top of the phone app. They scan it with their camera and choose files in the browser, on iPhone, Android or a computer, with nothing to install. You can send files back to them in the same place. What they send is saved like everything else. The page offers them Hop itself too. The code stops working when you close it.

This uses the same encrypted link as the online version below, so both need internet to find each other. Without internet, the Mac can show a code for its own Wi-Fi instead ("No internet? Use this Wi-Fi only"). That one is not encrypted, so use it on a Wi-Fi you trust.

## Online, between any two devices

https://hop-mac-android.vercel.app/send works in the browser on iPhone, Android, Mac and Windows. One device shows a QR code, the other scans it, and both can send. The files go straight from one to the other over an encrypted link. The website (`website`, on Vercel) only passes on two short notes with which the two find each other, locked with a key that is in the QR code. Both need internet for that. Networks that block direct links between devices are the one thing that stops it: then use the same Wi-Fi or a hotspot.

## Use

- From the phone: Photos, Files or Text in the app, or Share, then Hop, in any other app. With more than one device around, Hop asks which one. On the Mac files land in `Downloads`, or another folder you choose in Settings. On a phone they are in Downloads, in the Hop folder.
- Mac to phone: drop files or folders on the window or on Hop's Dock icon, press the blue plus, or paste with Command-V. They are saved in Downloads, in the Hop folder.
- Computers and phones without Hop: File, Send with Bluetooth File Exchange on the Mac, or Settings, Send with Android's Bluetooth on the phone. These use what each system already has.
- From Terminal: `/Applications/Hop.app/Contents/MacOS/Hop photo.jpg some-folder`.

## Good to know

- Everything between the apps is encrypted. The page in the phone's browser is not, so use the app on Wi-Fi you share with others.
- Interrupted transfers continue by themselves, also when Hop on the Mac is restarted.
- Two phones on the same 5 GHz Wi-Fi leave the router out for a big transfer, because through it everything goes over the air twice. If that turns out slower, Hop goes back to the Wi-Fi.
- Many small files travel together, in either direction, so a folder of photos is about as quick as one big file.
- Sending a folder again only sends what has not arrived yet.
- Slow? The label under the device name says when one side is on 2.4 GHz. Choose the 5 GHz network on both, or Direct. Settings, Connection, Check shows what each side sees.
- Closing the Mac window keeps transfers going; the Dock icon brings it back. Quit Hop stops them.

## Build from source

- Mac app (`mac`, Go): Go 1.25 or later and Python 3 with Pillow. `cd mac && python3 build-mac.py icon-1024.png` makes `mac/dist/Hop.app`. The first lines of `build-mac.py` say how to sign it with a certificate of your own. `install.sh` installs a `Hop.app` that lies next to it.
- Phone app (`android`, plain Java): `android/build.sh`, see its first lines. An update must be signed with the same key as the installed app, and that key is not in this repository. The Mac app hands out the copy in `mac/web/Hop.apk`, so replace that one after a build.
- Tests: `cd mac && go test ./...` for the Mac side. `tests` runs the real phone app against the real Mac program with Robolectric. It needs its libraries in `tests/lib` and `tests/deps`, and paths set up as `run.sh` describes. `tests/duo.sh` runs two phones against each other, with stand-ins for Bluetooth and the private Wi-Fi. `online.js` (two browsers), `guest.js` (a browser and the Mac program) and `phoneguest.js` (a browser and the phone's guest screen) need Playwright. `direct` and `blue` need the stand-in `link/networksetup` in `/usr/sbin`, `join-wifi` and `leave-wifi` in `/tmp`, and `go test -c -o /tmp/bluewin` from `mac`.
- After a change to `website/public/send.html` or `website/public/app`, run `go generate` in `mac`: the Mac app carries a copy.

`mac/web/qrcode.js` is qrcode-generator by Kazuhiko Arase, MIT licence.
