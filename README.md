# Phone Screen Share

Shows your Android phone screen in a web browser on your laptop. No Developer options, no cable, no software on the laptop.

## Get the APK (GitHub builds it for you)

1. Create a free account at github.com and click **New repository** (name it `PhoneScreenShare`, public or private).
2. Click **uploading an existing file**, then drag in everything from this folder (including the `.github` folder). Click **Commit changes**.
3. Open the **Actions** tab. A "Build APK" run starts by itself; wait about 3-5 minutes for the green tick.
   (If asked, click "I understand my workflows, go ahead and enable them".)
4. Open the repository's **Releases** (right-hand side) and download **ScreenShare.apk**.
   You can do this directly on the phone.

## Install on the phone

Open the downloaded APK and allow "Install unknown apps" for your browser/file manager when asked.

## Use it

1. Connect the phone and laptop to the **same Wi-Fi** (or connect the laptop to the phone's hotspot).
2. Open **Screen Share** on the phone and tap **Start sharing**, then allow screen capture.
3. The app shows an address like `http://192.168.1.23:8080`. Type it into any browser on the laptop.
4. Tap **Stop sharing** (or the Stop button in the notification) when done.

## Notes

- Anyone on the same network who knows the address can watch while sharing is on. Don't use public Wi-Fi.
- No audio, and apps that block screenshots (banking apps, some video apps) show black.
- To make the picture sharper or faster, change `TARGET_WIDTH` / `JPEG_QUALITY` in `ScreenService.java`.
