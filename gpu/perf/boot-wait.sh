#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later

# boot-wait.sh [ikernel options]: boots with the GPU and the frame log, brings the app to the
# front, waits until the Home Screen has drawn, wakes the panel and unlocks.
#   IRUN_TARGET=shell (default)  scripts/boot-gpu.sh boots, which takes the options
#   IRUN_TARGET=app              the app boots its own system anew: the options are in its
#                                  files/irun-kernel.args for this one boot
# The system is busy for some minutes after that (cpu.sh shows when it is quiet): rates
# measured before are low.
HERE=$(cd "$(dirname "$0")" && pwd)
S=$HERE/../../scripts
. "$HERE/../env.sh"
gpu_target
# The app comes to the front: only over the launcher or itself (the phone's owner, or another
# test, may have something else open).
if ! adb shell 'dumpsys activity activities | grep -a topResumedActivity' | grep -q -E 'dev\.irun\.panel/|launcher|Launcher'; then
  echo "boot-wait.sh: something else is in front; nothing started" >&2
  exit 1
fi
if [ "${IRUN_TARGET:-shell}" = app ]; then
  dkill
  dsh "cd $D && { [ ! -e irun-kernel.args ] || mv irun-kernel.args irun-kernel.args.kept; } && printf '%s\n' --log frames $* > irun-kernel.args && rm -f irun-kernel.log"
else
  timeout 170 bash "$S/boot-gpu.sh" --log frames "$@" 2>&1 | tail -1
fi
adb shell 'am start -n dev.irun.panel/.MainActivity >/dev/null 2>&1'
dsh "i=0; while [ \$i -lt 45 ]; do sleep 2; i=\$((i+1)); n=\$(grep -a -c 'frames:' $IOS_LOG 2>/dev/null); [ \"\${n:-0}\" -ge 8 ] && break; done; sleep 16; echo waited \$i"
if [ "${IRUN_TARGET:-shell}" = app ]; then
  dsh "cd $D && rm -f irun-kernel.args; [ ! -e irun-kernel.args.kept ] || mv irun-kernel.args.kept irun-kernel.args"
fi
bash "$S/panel.sh" wake sleep 1 swipe 0.5 0.995 0.5 0.35 0.2 sleep 2.5 key home sleep 1.5 > /dev/null 2>&1
