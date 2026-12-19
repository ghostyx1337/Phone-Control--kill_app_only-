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
   The address is remembered, the PIN never is.
3. Phone and PC must be on the same Wi-Fi, or use USB tethering and enter the PC's tethering IP.
