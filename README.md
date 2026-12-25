# fruscio-launcher
App that acts as a launcher and updater for Fruscio. Setting this app as your launcher on the tablet will automatically keep updated the Fruscio Reader and start it as the only main app on the device

## How it works

- Set as HOME. With Fruscio installed, HOME opens it at once.
- At most every 6 hours it reads the latest GitHub release of
  [fruscio](https://github.com/backsofangels/fruscio) (pre-releases are ignored) and downloads a newer
  APK in the background. It checks the release's SHA-256, the package name and the signing key, moves
  it into an Android install session and deletes the file. Fruscio is never uninstalled.
- A notification says it is ready, also while reading. Tapping it, or the next HOME, offers it:
  **Update** installs it, **Later** asks again after 24 hours.
- A background job repeats the check every 6 hours, as soon as there is a network.
- If Fruscio closes 3 times within seconds of starting, the launcher stops and shows an error screen
  with a button to the settings.
- Without Fruscio it downloads it on screen and offers to install it.

The launcher updates itself the same way from its own
[releases](https://github.com/backsofangels/fruscio-launcher/releases): the APK must be signed with
the same key as the installed one. The release workflow takes `versionName` from the tag.

Fruscio's settings have a row that opens the launcher's own (action
`com.fruscio.launcher.action.SETTINGS`): installed versions and a manual update check, which also
brings back updates that were put off.

Android asks to confirm each install and needs installs from unknown sources allowed.

## Build

    ./gradlew test assembleDebug
