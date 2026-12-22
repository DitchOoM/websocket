#!/usr/bin/env bash
# Wait until the Android emulator is really usable: booted (sys.boot_completed == 1) AND the
# package manager answers. The emulator-runner action returns once the boot flag is set, but the
# package manager can still be starting, and `am instrument` then fails with "Can't find service:
# package". A readiness poll, not a deadline: it keeps going while the device exists (the workflow's
# timeout-minutes is the outer bound) and fails as soon as the emulator is gone.
set -u
adb wait-for-device
until [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ] \
  && adb shell pm path android 2>/dev/null | grep -q '^package:'; do
  adb get-state >/dev/null 2>&1 || { echo "emulator went away before it was ready" >&2; exit 1; }
  sleep 1
done
echo "emulator ready"
