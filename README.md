# PC Control (Android)

Standalone Android app for `phone_control.py`: PIN page, then one big round on/off button.

## Build the APK on GitHub
1. Create a new GitHub repository and upload everything in this folder (keep the `.github` folder).
2. Open the **Actions** tab. The "Build APK" workflow runs on every push (or press **Run workflow**).
3. When it is green, open the run and download the **PCControl-apk** artifact (a zip containing `app-debug.apk`).
4. Copy the APK to your phone and install it (allow "Install unknown apps" for your file manager or browser).

## Use it
1. On the PC, run the updated `phone_control.py` (this version allows the app to connect).
2. Open the app, type the PC address (for example `192.168.1.20:8000`), then your PIN.
   The address is remembered; the PIN is never saved in plain text.
3. Phone and PC must be on the same Wi-Fi, or use USB tethering and enter the PC's tethering IP.

## Fingerprint
- Needs Android 10 or newer and at least one enrolled fingerprint.
- After your first PIN login the app asks "Use your fingerprint?". Say Yes and confirm with your finger.
- Next time the PIN page asks for your fingerprint automatically. Tap the fingerprint button to try again, or type the PIN as usual.
- The PIN is encrypted with a key that only works after a fingerprint check. If you add or remove a fingerprint in Android settings, the app forgets it and asks for the PIN again.
- To turn it off: long-press the small lock icon on the main screen.

## Pairing (phone and PC verify each other)
1. Make sure the new `phone_control.py` is running on the PC.
2. On the PC run `python phone_control.py --pair`. It prints a one-time code, valid for 2 minutes.
3. In the app: enter the PC address, tap **Pair this phone with your PC**, type the code.
4. From now on every request is signed by the phone and every answer is signed by the PC. A fake PC, or another phone that only knows the PIN, is rejected. A green shield appears in the app while the PC is verified.

The secret key is never sent over the network: both sides derive it from the code. The phone stores it encrypted with the Android Keystore.

Once one phone is paired, the PC refuses unpaired clients (including the plain browser page). To allow both, set `"allow_unpaired": true` in the `pairing` section of `config.json`.

### MAC address check (extra layer, on the PC)
When pairing, the PC records the phone's MAC address (read from the ARP table). In `config.json`:
`"pairing": {"mac_check": "warn"}`
- `off`: no MAC check
- `warn` (default): a changed MAC is written to the log and shown in the activity log
- `strict`: a changed or unreadable MAC is refused

Notes: a MAC can be faked and Android hides other devices' MACs from apps, so the key is the real proof of identity and the MAC is only a second check. Phones use a different private MAC per Wi-Fi network, so if you switch networks in `strict` mode, pair again. It only works when the phone and PC are on the same network.

### Commands
`python phone_control.py --pair` / `--devices` / `--unpair NAME_OR_ID`

## Automatic PC address
You don't need to type the IP any more. When the PIN page opens, the app sends a small broadcast on your network and the PC answers with its name and port. The address field fills itself in (and updates later if the PC's IP changes).
- The PC must be running the new `phone_control.py`. Run `python phone_control.py --install` once more as Administrator so Windows allows the discovery port (UDP 45454). Or allow it in the firewall by hand.
- Once your phone is paired, only the answer signed by your own PC is accepted, so another PC on the network can't be picked by mistake.
- If more than one PC answers, tap the one you want. If none answers, tap the message to retry or type the address by hand.
- It works on Wi-Fi and USB tethering. Some guest or public Wi-Fi networks block broadcasts.
- To turn it off on the PC set `"discovery": false` in `config.json`.

### If "PC not found" appears
- **USB tethering:** the app now searches every network interface, including the USB link, and also tries every address of the subnet directly. The message shows which interfaces were searched, for example `rndis0 192.168.42.129/24`. If that list does not contain the USB link, turn USB tethering off and on again, then tap the message to retry.
- **Windows firewall:** the USB tethering link usually counts as a *Public* network in Windows. Run `python phone_control.py --install` as Administrator (it opens the ports for all network types), or allow Python on Public networks. Without this, Windows silently drops the phone's search.
- **Check the PC log** (`phone_control.log`): you should see `Auto-discovery listening on UDP port 45454` at start-up and `Discovery request from phone at ...` when the phone searches. If the first line is there but the second never appears, the firewall is blocking it.
- As a last resort type the PC's address once (the PC's IP on the tethering adapter, see `ipconfig`).

### PC window
Run `python phone_control.py --gui` for a small window instead of the console: it shows the PC's addresses (for example `Ethernet 3  10.46.x.x:8000`), a one-click pairing code, the paired phones, your apps (add a program with a file picker) and the activity log. The "Phone connection" box tells you whether the phone's search ever arrived. Its button opens the Windows firewall for the phone (needs Administrator). For auto-start with the window use `python phone_control.py --install --gui`.

### Three ways the app finds the PC (all run together)
1. The phone broadcasts a search on every network interface, including the USB link.
2. The PC announces itself with outgoing broadcasts, which works even if the firewall blocks incoming searches.
3. If both fail, the phone asks every address of its subnet over HTTP (port 8000 or the last working port).

## PC: background service + window
- **Install once** (PowerShell as Administrator, in the folder with `phone_control.py`): `python phone_control.py --install`, then `schtasks /Run /TN PhoneControl` (or log off and on). From then on it starts by itself at every Windows login, hidden, as Administrator.
- **Open the window any time** (no Administrator needed): `python phone_control.py --gui`, or the "Desktop shortcut" button inside the window. If the service is running the window just attaches to it and shows its status and log; closing the window never stops the service.
- Remove it: `python phone_control.py --uninstall` (or the button in the window).
- If you run `--gui` while no service is installed, the window runs the server itself (closing it stops it). Its "Install" button moves it into the background.

## Bluetooth tethering (PAN)
1. On the phone turn on **Bluetooth tethering** (Settings > Network > Hotspot & tethering).
2. Pair the phone with the PC once in Windows (Settings > Bluetooth & devices).
3. In the PC window, card "Bluetooth": choose the phone, tick "Connect automatically…". The service then retries every ~25 s (60 s after a failure) when the phone is not connected any other way, and logs the result. "Connect now" tries immediately.
4. The app finds the PC over that link like any other (the phone's `bt-pan` interface is searched too).
If Windows refuses, do it by hand once: Control Panel > Devices and Printers > right-click the phone > Connect using > Access point.
