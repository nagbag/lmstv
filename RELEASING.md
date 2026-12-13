# Releasing lmstv to GitHub

Run everything from the root build shell, in the project folder:
`cd /home/will/Documents/android-tv-lms-client/lmstv`

## One-time setup

1. Make a GitHub account at https://github.com/signup if you don't have one.
2. On github.com click **New repository**: name `lmstv`, **Public**, no README / .gitignore / licence. Public is what lets the TV download releases without a password.
3. Install tools and log in:
   ```
   apt install -y git gh
   git config --global user.name "Will"
   git config --global user.email "you@example.com"
   gh auth login        # GitHub.com > HTTPS > Yes > Login with a web browser
   ```
4. First push (replace nagbag with your GitHub username):
   ```
   git init -b main
   git add .
   git status           # check no build/, .jks or keystore.properties in the list
   git commit -m "Initial commit"
   git remote add origin https://github.com/nagbag/lmstv.git
   git push -u origin main
   ```
5. Make the release signing key. Keep it OUTSIDE the project and back it up (USB stick / password manager).
   If you lose it, the Shield can't install updates and you'd have to uninstall and reinstall.
   ```
   keytool -genkeypair -v -keystore /home/will/lmstv-release.jks -alias lmstv -keyalg RSA -keysize 2048 -validity 10000
   ```
   Pick a password, then fill in the questions (anything is fine).
6. Tell Gradle about it (this file is git-ignored):
   ```
   cat > keystore.properties <<'EOP'
   storeFile=/home/will/lmstv-release.jks
   storePassword=YOUR_PASSWORD
   keyAlias=lmstv
   keyPassword=YOUR_PASSWORD
   EOP
   ```

## Every release

1. In `app/build.gradle.kts`, bump `versionCode` by 1 and set `versionName` (e.g. 4 / "0.4" -> 5 / "0.5").
2. Build, commit, tag and publish:
   ```
   V=0.4
   ./gradlew :app:assembleRelease
   git add . && git commit -m "v$V" && git push
   gh release create "v$V" app/build/outputs/apk/release/app-release.apk --title "v$V" --notes "What changed"
   ```
3. Check it at https://github.com/nagbag/lmstv/releases

## Notes
- Release builds are signed with your key, debug builds (installDebug) with a throwaway key.
  Android won't update one over the other: `adb uninstall lmstv.app` before switching.
- Only ever put release builds on the Shield.

## Phone player (lmstv.phone)

A separate app for Android phones, built from the same engine. It doesn't touch the TV's updates:
it goes out as a GitHub *pre-release*, which the TV updater ignores (it only looks at the latest
full release).

1. In `phone/build.gradle.kts`, bump `versionCode` by 1 and set `versionName`.
2. Build and publish:
   ```
   P=0.1
   ./gradlew :phone:assembleRelease
   cp phone/build/outputs/apk/release/phone-release.apk /tmp/lmstv-phone-$P.apk
   gh release create "phone-v$P" /tmp/lmstv-phone-$P.apk --prerelease --title "Phone player $P" --notes "What changed"
   ```
3. On the phone, open https://github.com/nagbag/lmstv/releases/download/phone-v$P/lmstv-phone-$P.apk
   and install it (allow the browser to install apps when asked). Updates install over the top
   as long as they're signed with the same key.
   From 0.3 on the phone updates itself: Updates > Check for update (it also checks when opened).
   It takes the highest `phone-vX` tag that has an .apk attached; the tag must match versionName.
