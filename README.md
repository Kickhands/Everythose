# Everythose

Instant file search for Android, inspired by Everything on Windows, plus a small PC app that shares one folder with your phone over Wi-Fi, paired with a QR code.

## Download

Get the latest version from the **[Releases page](https://github.com/Kickhands/Everythose/releases/latest)**:

- **`Everythose.apk`**: the phone app (Android 11 or newer). Open it on your phone to install.
- **`everythose-desktop.exe`**: the PC app for Windows. No installer, just run it.

Install steps are on the release page.

## Screenshots

<p>
  <img src="docs/screenshots/mobile-home.png" width="200" alt="Home screen with storage card, folders and starred files" />
  <img src="docs/screenshots/mobile-search.png" width="200" alt="Instant search for holiday ext:mp4" />
  <img src="docs/screenshots/mobile-actions.png" width="200" alt="Long-press menu: open, star, share, rename, move, delete" />
  <img src="docs/screenshots/mobile-search-dark.png" width="200" alt="Search results in dark mode" />
</p>

<img src="docs/screenshots/desktop-dashboard.png" width="820" alt="Desktop dashboard with QR code, pairing code, shared folder and paired phones" />

## Android app (`android/`)

- Finds any file on the phone as you type: the whole storage is indexed once, then searched in memory (a few milliseconds for 30,000+ files).
- Search filters: `ext:pdf`, `size:>10mb`, `folder:`, `file:`, `"exact phrase"`, `!exclude`, `/part/of/path`, `hidden:`.
- Light file manager: browse folders, open, share, rename, move, new folder, delete (always asks first), star files.
- Select several files at once: long-press one, choose select, tap the others, then share, star, move, delete or hide them together.
- Pull down on any list to refresh it.
- Send files to your PC: long-press a file (or select several) and choose send to pc, or pick "send to pc" in any app's share menu. They land in the Inbox folder on the PC.
- Secret folder: move files into it and open it with a 6-digit PIN. It lives in the app's private storage, so other apps and file managers can't see it, and it never shows up in search. Screenshots are blocked while it's open.
- Settings: choose light, dark, or the same theme as your phone; check for updates; link to the source code.
- Updates itself: checks GitHub Releases twice a day and installs a new version over the old one (Android asks you to confirm). Your stars, settings and secret folder are kept.
- Home screen with storage usage, folder shortcuts, starred and recent files.
- Black, white and grey design that follows the phone's light/dark mode.
- Tiny: under 200 KB, no libraries beyond the Android framework. Android 11 or newer.

Build:

```powershell
cd android
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat assembleRelease
```

The APK is written to `android/app/build/outputs/apk/release/app-release.apk`, signed with your own debug key. Published releases are built with `android/release.ps1`, which signs with the project's release key (not in this repository).

## PC app (`desktop/`)

- Shares one chosen folder with paired phones. Phones can never change or delete anything in it.
- Can receive files from phones into an `Inbox` folder. This is off until you turn it on in the dashboard, and existing files are never overwritten.
- Pair by scanning a QR code or typing the address and a 6-digit code (one-time, expires after 10 minutes).
- Phones can search, browse, download, and stream video and audio with seeking.
- Pause sharing or remove a phone at any time from the dashboard in your browser.
- One Go executable, no installer.

Build and run:

```powershell
cd desktop
go build -trimpath -ldflags "-s -w" -o everythose-desktop.exe .
.\everythose-desktop.exe -folder "D:\Shared"
```

Allow it on **Private networks** when Windows asks about the firewall. The phone and PC must be on the same Wi-Fi.
