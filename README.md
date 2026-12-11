# lmstv — headless SlimProto player for Android TV

Modules
- `slimproto/`  pure-Kotlin protocol + client (no Android deps, unit-tested)
- `cli/`        desktop harness with a fake audio sink: test against real LMS, no emulator
- `app/`        Android TV app: foreground service + Media3 ExoPlayer backend, no UI yet

Status: written without a compiler. Expect small build fixes.

## 0. One-off
    gradle wrapper --gradle-version 8.9      # or just open in Android Studio

## 1. Desktop test (do this first)
    ./gradlew :slimproto:test
    ./gradlew :cli:run --args="<lms-ip>"
Player "LMS TV (cli)" should appear in the LMS web UI. Press play on it and watch the log.

LMS debug logging: Settings > Advanced > Logging, set to debug:
`network.protocol.slimproto`, `player.streaming`, `player.source`.

## 2. Android TV emulator (Linux)
    sudo apt install qemu-kvm && sudo adduser $USER kvm   # then re-login; check: kvm-ok
    sdkmanager "emulator" "platform-tools" "system-images;android-34;google_apis;x86_64"
Easiest: Android Studio > Device Manager > Create Device > TV > "Television (1080p)" >
pick an Android TV x86_64 system image.
    ./gradlew :app:installDebug
    adb shell am start -n lmstv.app/.MainActivity --es server <lms-ip>
    adb logcat -s lmstv
Emulator is NATed: reaching LMS on your LAN works; 10.0.2.2 = the host machine.

## 3. Real device (Shield Pro)
Developer options > USB/Network debugging, then:
    adb connect <shield-ip>:5555
    ./gradlew :app:installDebug
    adb shell am start -n lmstv.app/.MainActivity --es server <lms-ip>
