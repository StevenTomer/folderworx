#!/bin/bash
# Makes the Windows installer and the portable .zip in build/packages. Runs on Linux; needs docker and internet access.
set -euo pipefail
cd "$(dirname "$0")/.."
root=$PWD
cache=${FWX_CACHE:-$HOME/.cache/folderworx-build}
version=$(sed -n 's/^folderworx.version=//p' gradle.properties)
export SOURCE_DATE_EPOCH=$(git log -1 --format=%ct)
native=build/native/windows-x64; w=build/windows
mkdir -p "$cache" $native build/packages

fetch() {
    while read -r sum url; do
        f=$cache/$(basename "$url")
        [ -f "$f" ] || { curl -sSL --fail -o "$f.part" "$url"; mv "$f.part" "$f"; }
        echo "$sum  $f" | sha256sum -c --quiet
        echo "$f"
    done < "$1"
}
mapfile -t shared < <(fetch packaging/sources.sha256); mapfile -t own < <(fetch packaging/windows/sources.sha256)
[ ${#shared[@]} = 8 ] && [ ${#own[@]} = 1 ]
java=$cache/java-$(head -c 12 packaging/sources.sha256)
[ -d "$java" ] || { mkdir "$java.part"; tar xzf "${shared[0]}" -C "$java.part" --strip-components=1; mv "$java.part" "$java"; }
winjava=$cache/winjava-$(head -c 12 packaging/windows/sources.sha256)
[ -d "$winjava" ] || { rm -rf "$winjava.part"; unzip -q "${own[0]}" -d "$winjava.part"; mv "$winjava.part"/* "$winjava"; rmdir "$winjava.part"; }
tools=$(docker build -q - < packaging/windows/tools.Dockerfile)

mark=$(cat packaging/sources.sha256 packaging/windows/libarchive.sh packaging/windows/tools.Dockerfile | sha256sum)
if [ "$(cat build/native/made-windows 2>/dev/null)" != "$mark" ]; then
    only=$(mktemp -d); cp "${shared[@]:1}" "$only"; rm "$only"/mbedtls-*
    docker run --rm -v "$only:/src:ro" -v "$root/packaging/windows:/w:ro" -v "$root/$native:/out" "$tools" bash /w/libarchive.sh /src /out
    rm -r "$only"; echo "$mark" > build/native/made-windows
fi

./gradlew -q -Pfolderworx.jdk="$java" :desktop:createDistributable :desktop:drawingLibrary
app=desktop/build/compose/binaries/main/app/folderworx
rm -rf $w; mkdir -p $w
out=$w/folderworx-$version; mkdir -p $out/share/licenses
python3 packaging/windows/jars.py $app/lib/app $out/app desktop/build/drawing
python3 packaging/trim-icons.py $out/app
mkdir $out/app/resources; cp $native/archive.dll $out/app/resources/
modules=$(sed -n 's/^MODULES="\(.*\)"$/\1/p' $app/lib/runtime/release | tr ' ' ,)
"$java/bin/jlink" --module-path "$winjava/jmods" --add-modules "$modules" --strip-debug --no-header-files --no-man-pages --compress zip-6 --output $out/runtime
rm -f $out/runtime/bin/{java,javaw,keytool,rmiregistry,kinit,klist,ktab,jrunscript}.exe

{ printf '%s\n' "-Djava.class.path=$(cat $out/app/classpath)" '-Dcompose.application.resources.dir=$HOME\app\resources' '-Dcompose.application.configure.swing.globals=true' \
    "-Dfolderworx.version=$version" '-Dskiko.library.path=$HOME\app' '-Djna.boot.library.path=$HOME\app' '-Djna.nosys=true' '-Xmx1g'; } > $out/app/options.txt
rm $out/app/classpath

# The same texts as in the Linux packages, which are checked there.
cp LICENSE $out/share/; cp packaging/licenses/* $native/licenses/* $out/share/licenses/
for j in $out/app/*.jar; do
    name=$(basename "$j" .jar | sed -E 's/-[0-9a-f]{20,}$//')
    unzip -Z1 "$j" | { grep -iE '^(META-INF/)([^ ]*/)?(LICENSE|NOTICE)(\.txt|\.md)?$' || true; } | while read -r f; do
        unzip -p "$j" "$f" > $w/text
        if grep -q 'Apache License' $w/text && grep -q 'END OF TERMS' $w/text && ! grep -qiE 'bundled|following components' $w/text; then
            [ -f $out/share/licenses/Apache-2.0.txt ] || cp $w/text $out/share/licenses/Apache-2.0.txt
        else cp $w/text "$out/share/licenses/$name-$(basename "$f" | sed 's/\..*//').txt"; fi
    done
done
{ echo "FolderWorX is free software under the GNU General Public License, version 3, see LICENSE."
  echo "Its source code: https://github.com/StevenTomer/folderworx"
  echo; echo "It contains these libraries. Their licenses are in the folder \"licenses\"; where a library has no file"
  echo "of its own there, its license is the Apache License 2.0. The Java runtime's are in runtime\\legal."; echo
  for j in $out/app/*.jar; do basename "$j" .jar | sed -E 's/-[0-9a-f]{20,}$//'; done | grep -vxE 'core|desktop|ui-desktop' | sort -u; } | sed 's/$/\r/' > $out/share/copyright.txt
printf 'FolderWorX %s for Windows\r\n\r\nStart it with FolderWorX.exe. Nothing has to be installed.\r\nIf Windows asks whether it may use the network, allow it. Otherwise your phone or tablet can not connect to this PC.\r\nIts settings are in %%APPDATA%%\\FolderWorX and %%LOCALAPPDATA%%\\FolderWorX.\r\n' $version > $out/README.txt

numbers=${version//./,},0
docker run --rm -u "$(id -u):$(id -g)" -e HOME=/tmp -e SOURCE_DATE_EPOCH -v "$root:/p:ro" -v "$root/$w:/o" -v "$winjava/include:/jni:ro" "$tools" bash -euc "
    cd /tmp; H=x86_64-w64-mingw32ucrt
    for s in 16 20 24 32 40 48 64 256; do rsvg-convert -w \$s -h \$s /p/desktop/src/main/resources/folderworx.svg -o \$s.png; done
    icotool -c -o folderworx.ico 16.png 20.png 24.png 32.png 40.png 48.png 64.png --raw=256.png
    cp /p/packaging/windows/start.* .
    \$H-windres -DVERSION_NUMBERS=$numbers '-DVERSION_TEXT=\\\"$version\\\"' start.rc -o start.res.o
    \$H-gcc -O2 -Wall -Wextra -municode -mwindows -static -fstack-protector-strong -D_WIN32_WINNT=0x0A00 -I/jni -I/jni/win32 start.c start.res.o -o FolderWorX.exe -lole32 -lshell32 -Wl,--dynamicbase,--nxcompat,--high-entropy-va,--no-insert-timestamp
    \$H-objdump -p FolderWorX.exe | sed -n 's/.*DLL Name: //p' > needs
    if grep -vixE '(kernel32|advapi32|shell32|ole32|user32|api-ms-win-crt-.*)\.dll' needs; then echo 'not on every Windows'; exit 1; fi
    \$H-strip FolderWorX.exe; cp FolderWorX.exe /o/folderworx-$version/; cp folderworx.ico /o/folderworx-$version/share/"
find $out -exec touch -hd @$SOURCE_DATE_EPOCH {} +
zip=build/packages/folderworx-$version-windows-x64.zip setup=folderworx-$version-windows-x64-setup.exe
rm -f $zip build/packages/$setup
(cd $w && find folderworx-$version | LC_ALL=C sort | TZ=UTC zip -q -X -9 -@ "$root/$zip") & z=$!
[ -n "${FWX_ONLY_ZIP:-}" ] || docker run --rm -u "$(id -u):$(id -g)" -e SOURCE_DATE_EPOCH -v "$root:/p:ro" -v "$root/$w:/o" "$tools" makensis -V2 -DVERSION=$version -DSTAGE=/o/folderworx-$version -DSIZE="$(du -sk $out | cut -f1)" -DOUT=/o/$setup /p/packaging/windows/installer.nsi
wait $z
[ -n "${FWX_ONLY_ZIP:-}" ] || mv $w/$setup build/packages/
ls -la build/packages
