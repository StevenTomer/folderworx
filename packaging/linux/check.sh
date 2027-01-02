#!/bin/bash
# Installs the .deb in a clean Debian, and starts and closes the app there as root and as somebody else. Needs docker.
set -euo pipefail
cd "$(dirname "$0")/../.."
docker run --rm -i -v "$PWD/build/packages:/p:ro" debian:12 bash -s <<'IN'
set -u
{ apt-get -qq update && apt-get -qq install -y /p/folderworx_*_amd64.deb xvfb openbox wmctrl; } > /tmp/log 2>&1 || { tail /tmp/log; exit 1; }
useradd -m u; export DISPLAY=:9 LC_ALL=; unset LANG; folder="Grüße 漢"; mkdir "/srv/$folder"
Xvfb :9 > /dev/null 2>&1 & sleep 1; openbox > /dev/null 2>&1 & sleep 1
bad=0
try() {
    local who=$1; shift; "$@" folderworx "/srv/$folder" > /tmp/out 2>&1 & local p=$!
    for i in $(seq 80); do LC_ALL=C.UTF-8 wmctrl -l | grep -q "$folder.*FolderWorX$" && break; sleep .25; done
    if [ "$i" = 80 ]; then echo "Failed: no window as $who"; cat /tmp/out; kill -9 $p; bad=1; return; fi
    sleep 1; LC_ALL=C.UTF-8 wmctrl -c FolderWorX; (sleep 15; kill -9 $p) 2> /dev/null & wait $p; local code=$?
    if [ $code = 0 ]; then echo "ok: starts and closes as $who"; else echo "Failed: ended with $code as $who"; cat /tmp/out; bad=1; fi
}
try root env
try "root with LC_ALL=C" env LC_ALL=C
try "a user" setpriv --reuid u --regid u --clear-groups env HOME=/home/u
exit $bad
IN
