#!/bin/sh
# Runs LayoutTest on the booted emulator and pulls its screenshots into ./screenshots.
NAME=$1
PKG=com.tithebarnsoftware.sjslomo
mkdir -p screenshots
adb shell wm size
adb shell settings put global hide_error_dialogs 1
./gradlew connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=app.videoslowmo.LayoutTest \
  -Pandroid.testInstrumentationRunnerArguments.profile=$NAME \
  -Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true --stacktrace || touch screenshots/tests-failed
adb pull /sdcard/Android/data/$PKG/files/layout/. screenshots/ || true
