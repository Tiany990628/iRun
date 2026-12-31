# The iRun name and picture

iRun's code is free software under the GNU GPL, version 3 or later ([LICENSE](LICENSE)).
The GPL is a copyright license: it lets anyone use, change and pass on the code. It gives
no right to the project's name and picture. As section 7(e) of the GPL allows, this is an
additional term on the whole of iRun: **its license grants no rights under trademark
law to the name "iRun" or to the project's picture**.

The picture is iRun's brand icon: a gradient orbit ring around a window, on black (the
app's launcher icon, its boot picture, and the website's logo). What is reserved is the
picture as a whole, as the sign of this project.

## What you may do

- Say what your work is and where it comes from: "based on iRun", "a fork of iRun",
  "works with iRun".
- Pass on the project's own releases unchanged, with their name and icon, and build an
  unchanged tagged release from its source and pass that on under the same name.
- Write about the project, review it, teach with it, and show its name and picture when
  you do.

## What you may not do

- Put the name or the picture on a changed version: a fork, a build with other code, a
  repackaged app. Give it a name and an icon of its own.
- Use a name or a picture so close to iRun's that people would take your work for the
  project's, or say or suggest that the project made, tested or endorses your work.
- Publish a changed version under the app's Android package name, `dev.irun.panel`.
  Android takes the package name as the app's identity: an app with the same name can
  install as an update over the project's own.

## A fork, in practice

Change, before you publish anything built from changed code:

| What | Where |
| --- | --- |
| the app's name | `android:label` in `app/AndroidManifest.xml`, the strings that name the app in `app/res/values*/strings.xml` |
| the package name | `applicationId` and `namespace` in `app/build.gradle.kts`, and the Java package `dev.irun.panel` |
| the icon and the boot picture | `app/res/mipmap-*/ic_launcher*.png`, `app/res/drawable-nodpi/irun_boot.png`, `app/src/dev/irun/panel/BootAnimation.java` |

Questions about using the name or the picture: open an issue.

iOS and iPhone are trademarks of Apple Inc.; Android is a trademark of Google LLC. iRun
is not affiliated with or endorsed by Apple or Google.
