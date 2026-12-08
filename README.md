# WebWrap

Android app with two home-screen icons: **Console** (console.charbelnasr.com) and
**Portfolio** (owner.charbelnasr.com). Each opens its site full screen in a WebView.

## Updates

On launch the app checks the latest GitHub Release. If its tag (`v<versionCode>`) is newer than
the installed build, it offers to download and install the attached APK.

To ship an update:

1. Bump `versionCode` (and `versionName`) in `app/build.gradle.kts`.
2. Build: `JAVA_HOME=C:\Android\jdk-17.0.21.1+2` then `gradlew.bat assembleDebug`.
3. `gh release create v<versionCode> app/build/outputs/apk/debug/app-debug.apk#webwrap.apk`

Build on the same PC each time: updates only install when signed with the same debug key.

## Change the sites

Edit `app/src/main/res/values/strings.xml` and ship an update.
