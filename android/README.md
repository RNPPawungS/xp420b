# RNP Label for Android

An Android 10+ app around `../index.html`, the same print page as the website. The build copies that file, so a change to
the page needs a new APK to reach the app.

The app adds what a web page cannot do: it talks to the XP-420B over Bluetooth serial by itself, remembers the printer,
and appears in the Share menu for PDF, pictures and text. It has no internet permission.

## Build

Needs JDK 17+ and the Android SDK (platform 35).

    ./gradlew assembleRelease

Set `RNP_KEYSTORE` (path) and `RNP_KEYSTORE_PASSWORD` to sign the APK. The key is not in this repository. Android only
installs an update over the old app when it is signed with the same key. Raise `versionCode` for every release.
