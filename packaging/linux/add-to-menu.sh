#!/bin/sh
# Adds FolderWorX to the applications menu, for you only. With "remove", takes it out again.
here=$(cd "$(dirname "$0")" && pwd)
data=${XDG_DATA_HOME:-$HOME/.local/share}
entry=$data/applications/folderworx.desktop
icon=$data/icons/hicolor/scalable/apps/folderworx.svg
if [ "$1" = remove ]; then
    rm -f "$entry" "$icon"
    echo "FolderWorX is no longer in the menu."
else
    mkdir -p "$(dirname "$entry")" "$(dirname "$icon")"
    cp "$here/share/folderworx.svg" "$icon"
    # In this kind of file, a path in quotes needs these characters escaped twice.
    path=$(printf %s "$here/bin/folderworx" | sed 's/[\\"`$]/\\\\&/g; s/%/%%/g')
    P=$path awk '/^Exec=/ { print "Exec=\"" ENVIRON["P"] "\" %U"; next } { print }' "$here/share/folderworx.desktop" > "$entry"
    echo "FolderWorX is in the menu now. If you move this folder, run this again."
fi
command -v update-desktop-database > /dev/null && update-desktop-database -q "$data/applications" 2> /dev/null
exit 0
