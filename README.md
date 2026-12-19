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
