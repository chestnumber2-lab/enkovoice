# EN⇄KO Voice

Two-way voice translator. Pick a direction at the top:
- **English → 한국어**: speak English, hear Korean
- **한국어 → English**: speak Korean, hear English

- Listens with the phone's speech recogniser (English uses your phone's variant, e.g. en-IN; Korean uses ko-KR)
- Translates on the phone with Google ML Kit. Needs internet once to download the ~30 MB Korean pack, then it works offline
- Reads the translation aloud with the phone's text-to-speech, with adjustable speed
- **Camera mode (Lens-style):** point the camera at Korean text (signs, menus, labels) and the English is painted over it live. Capture to freeze, pick a photo from the gallery, tap the screen to see the original, "Text" lists everything to copy or hear
- Type-to-translate box, "Speak again" and "Copy" buttons

## Download
Latest APK: https://github.com/chestnumber2-lab/enkovoice/releases/latest/download/EnKoVoice.apk
(rebuilt by GitHub Actions on every push to `main`; signed with a fixed key so updates install over the old app)

## Get the APK without Android Studio (GitHub, free)
1. Create a new GitHub repository and upload everything in this folder (keep the `.github` folder).
2. Open the **Actions** tab. The "Build APK" workflow starts by itself (or click **Run workflow**).
3. After about 5 minutes, open the finished run and download **EnKoVoice-apk** from Artifacts.
4. Unzip it, copy `app-debug.apk` to the phone and install it (allow "Install unknown apps").

## Or build with Android Studio
Open this folder in Android Studio, wait for Gradle sync, press Run.

## Phone requirements
- Android 7.0 or newer
- Google app (for speech recognition)
- A Korean text-to-speech voice. If missing, the app shows an **Install** button (or: Settings → Text-to-speech → Speech Services by Google → Install voice data → Korean)
