#!/bin/sh
# Records the export and find-jumps foreground-service walkthroughs. Runs with an emulator already booted.
PKG=com.tithebarnsoftware.sjslomo
mkdir -p demo
adb shell settings put global hide_error_dialogs 1
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS
for mode in export detect; do
  adb shell am force-stop $PKG
  adb shell rm -f /data/local/tmp/fgs_raw.mp4
  (adb shell 'date +%s%3N > /data/local/tmp/rec_start.txt; exec screenrecord --time-limit 179 --bit-rate 6000000 /data/local/tmp/fgs_raw.mp4' &)
  sleep 3
  adb pull /data/local/tmp/rec_start.txt demo/start_$mode.txt
  adb shell am instrument -w -e class app.videoslowmo.ForegroundServiceDemoTest -e fgs $mode $PKG.test/androidx.test.runner.AndroidJUnitRunner | tee demo/instrument_$mode.txt
  adb shell pkill -l SIGINT screenrecord || true
  sleep 5
  adb pull /data/local/tmp/fgs_raw.mp4 demo/raw_$mode.mp4 || true
  adb pull /sdcard/Android/data/$PKG/files/fgs_stages_$mode.txt demo/stages_$mode.txt || true
done
