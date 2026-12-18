# DM Unsend Helper (personal-use Android accessibility app)

Unsends YOUR OWN messages in the Instagram chat you have open, one at a time, by operating the
visible screen (long-press -> Unsend), then checks each message really disappeared.
No Instagram API, no passwords/tokens. It can only see the Instagram app.
Automating Instagram's screen is against Instagram's terms: use at your own risk.

## Build the APK (pick one)

### A) No Android Studio: GitHub builds it for you
1. Create a free GitHub account and a new (private is fine) repository.
2. Upload everything in this folder, including the `.github` folder (Add file -> Upload files, drag the contents in).
3. Open the repo's Actions tab -> "Build APK" -> Run workflow (it also runs on every upload). Wait for the green tick (~5 min).
4. Open the finished run -> Artifacts -> download `DmUnsendHelper-debug-apk`, unzip it to get `app-debug.apk`.
5. Copy the APK to your phone and install it (allow "install unknown apps" when asked).
If the run fails, open it, copy the red error text and send it to Claude.

### B) Android Studio
File -> Open this folder -> let it sync -> Build -> Build APK(s).

## Turn it on
1. Open the app, tap "Open Accessibility settings", find DM Unsend Helper and switch it on.
   Android 13+: if the switch is greyed out, go to Settings -> Apps -> DM Unsend Helper -> three dots -> "Allow restricted settings", then try again.
2. Open the Instagram chat. A dark bar (Start / Stop / X) appears at the top.
3. FIRST RUN: use a test chat with 3-4 of your messages. Press Start and watch it.

## Built-in limits (top of UnsendService.kt)
- 40 confirmed unsends per run, 100 per day, fixed 4 s pause after each.
- Stops by itself after 3 failed/unverified attempts in a row (Unsend may have stopped working).
- Never touches rows that are clipped or hidden behind the message box.
- Report of the last run is shown in the app's main screen.
