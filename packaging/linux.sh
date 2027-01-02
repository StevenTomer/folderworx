#!/bin/bash
# Makes the .deb, the .rpm and the portable .tar.gz in build/packages. Needs docker, dpkg-deb and internet access.
# The app is built once, with a Java and a libarchive that run on all common distributions, and is the same in all three.
set -euo pipefail
cd "$(dirname "$0")/.."
root=$PWD
cache=${FWX_CACHE:-$HOME/.cache/folderworx-build}
version=$(sed -n 's/^folderworx.version=//p' gradle.properties)
export SOURCE_DATE_EPOCH=$(git log -1 --format=%ct)
old=almalinux:8
mkdir -p "$cache" build/native/linux-x64

fetched=()
while read -r sum url; do
    f=$cache/$(basename "$url")
    [ -f "$f" ] || { curl -sSL --fail -o "$f.part" "$url"; mv "$f.part" "$f"; }
    echo "$sum  $f" | sha256sum -c --quiet
    fetched+=("$f")
done < packaging/sources.sha256
java=$cache/java-$(head -c 12 packaging/sources.sha256)
[ -d "$java" ] || { mkdir "$java.part"; tar xzf "${fetched[0]}" -C "$java.part" --strip-components=1; mv "$java.part" "$java"; }

# Takes a while, so only when something about it has changed.
native=build/native/linux-x64
mark=$(cat packaging/sources.sha256 packaging/libarchive.sh | sha256sum)
if [ "$(cat build/native/made 2>/dev/null)" != "$mark" ]; then
    only=$(mktemp -d); cp "${fetched[@]:1}" "$only"
    docker run --rm -v "$only:/src:ro" -v "$root/packaging/libarchive.sh:/build.sh:ro" -v "$root/$native:/out" $old bash /build.sh /src /out
    rm -r "$only"; echo "$mark" > build/native/made
fi

starter=build/starter/folderworx
mark=$(cat packaging/sources.sha256 packaging/linux/start.c packaging/linux.sh | sha256sum)
if [ "$(cat build/starter/made 2>/dev/null)" != "$mark" ]; then
    rm -rf build/starter; mkdir -p build/starter
    docker run --rm -v "$root/packaging/linux:/src:ro" -v "$java/include:/jni:ro" -v "$root/build/starter:/out" $old bash -euc "
        dnf -qy install gcc > /dev/null 2>&1
        gcc -O2 -Wall -Wextra -Werror -fPIE -pie -fstack-protector-strong -D_FORTIFY_SOURCE=2 -I/jni -I/jni/linux /src/start.c -o /out/folderworx -s -Wl,-z,relro,-z,now -ldl -lpthread
        chown $(id -u):$(id -g) /out/folderworx"
    echo "$mark" > build/starter/made
fi

# Gradle would keep a runtime made from another Java of the same version.
./gradlew -q -Pfolderworx.jdk="$java" :desktop:createRuntimeImage --rerun :desktop:createDistributable
app=desktop/build/compose/binaries/main/app/folderworx

stage=build/stage; out=build/packages
rm -rf $stage $out build/portable; mkdir -p $stage/usr/{bin,lib,share/{applications,metainfo,doc/folderworx/licenses,icons/hicolor/{scalable,512x512}/apps}} $out
cp -a $app $stage/usr/lib/folderworx
# Our own starter instead of jpackage's.
rm $stage/usr/lib/folderworx/{bin/folderworx,lib/libapplauncher.so}; install -m 755 $starter $stage/usr/lib/folderworx/bin/folderworx
python3 packaging/trim-icons.py $stage/usr/lib/folderworx/lib/app
# Belongs next to the other license texts, not to the program.
mv $stage/usr/lib/folderworx/lib/app/resources/licenses/* $stage/usr/share/doc/folderworx/licenses/; rmdir $stage/usr/lib/folderworx/lib/app/resources/licenses
ln -s ../lib/folderworx/bin/folderworx $stage/usr/bin/folderworx
share=$stage/usr/share
cp packaging/linux/folderworx.desktop $share/applications/
sed "s/@VERSION@/$version/; s/@DATE@/$(date -u -d @$SOURCE_DATE_EPOCH +%F)/" packaging/linux/org.folderworx.FolderWorX.metainfo.xml > $share/metainfo/org.folderworx.FolderWorX.metainfo.xml
cp desktop/src/main/resources/folderworx.svg $share/icons/hicolor/scalable/apps/
cp desktop/src/main/resources/folderworx.png $share/icons/hicolor/512x512/apps/

# Nothing may need a newer system than promised, or a library that the packages don't ask for.
own=$(find $stage -name '*.so*' -type f -printf '%f\n'); bad=
while read -r f; do
    file -b "$f" | grep -q ELF || continue
    newest=$(objdump -T "$f" | grep -oE 'GLIBC_[0-9.]+' | sort -Vu | tail -1)
    [ "$(printf '%s\nGLIBC_2.28\n' "$newest" | sort -V | tail -1)" = GLIBC_2.28 ] || bad+="$f needs $newest"$'\n'
    for l in $(objdump -p "$f" | awk '/NEEDED/ { print $2 }'); do
        # libasound is only for sound, which the app never makes.
        grep -qxE 'lib(c|m|dl|pthread|rt|z|gcc_s|stdc\+\+|X11|Xext|Xi|Xrender|Xtst|GL|fontconfig|asound)\.so\.[0-9]+|ld-linux-x86-64\.so\.2' <<< "$l" || grep -qxF "$l" <<< "$own" || bad+="$f needs $l"$'\n'
    done
done < <(find $stage -type f \( -name '*.so*' -o -path '*/bin/*' \))
[ -z "$bad" ] || { echo "$bad"; exit 1; }

# The license and notice of every library: from the library itself, or else from packaging/licenses.
docs=$share/doc/folderworx
cp LICENSE $docs/LICENSE
cp packaging/licenses/* $docs/licenses/
for j in $app/lib/app/*.jar; do
    name=$(basename "$j" .jar | sed -E 's/-[0-9a-f]{20,}$//')
    unzip -Z1 "$j" | { grep -iE '^(META-INF/)([^ ]*/)?(LICENSE|NOTICE)(\.txt|\.md)?$' || true; } | while read -r f; do
        unzip -p "$j" "$f" > $docs/licenses/tmp
        # Most are the same Apache license.
        if grep -q 'Apache License' $docs/licenses/tmp && grep -q 'END OF TERMS' $docs/licenses/tmp && ! grep -qiE 'bundled|following components' $docs/licenses/tmp; then
            [ -f $docs/licenses/Apache-2.0.txt ] || cp $docs/licenses/tmp $docs/licenses/Apache-2.0.txt
        else mv $docs/licenses/tmp "$docs/licenses/$name-$(basename "$f" | sed 's/\..*//').txt"; fi
        rm -f $docs/licenses/tmp
    done
done
{ echo "FolderWorX is free software under the GNU General Public License, version 3, see LICENSE."
  echo "Its source code: https://github.com/StevenTomer/folderworx"
  echo; echo "It contains these libraries. Their licenses are in the folder \"licenses\"; where a library has no file"
  echo "of its own there, its license is the Apache License 2.0. The Java runtime's are in lib/runtime/legal."; echo
  for j in $app/lib/app/*.jar; do basename "$j" .jar | sed -E 's/-[0-9a-f]{20,}$//'; done | grep -vxE 'core|desktop|ui-desktop' | sort -u; } > $docs/copyright
find $stage -type d -exec chmod 755 {} +; find $stage -type f ! -perm -u+x -exec chmod 644 {} +; find $stage -type f -perm -u+x -exec chmod 755 {} +
find $stage -exec touch -hd @$SOURCE_DATE_EPOCH {} +

deb() {
    local d=build/deb; rm -rf $d; cp -a $stage $d; mkdir $d/DEBIAN
    sed "s/@VERSION@/$version/; s/@SIZE@/$(du -sk $stage | cut -f1)/" packaging/linux/control > $d/DEBIAN/control
    (cd $d && find usr -type f -print0 | sort -z | xargs -0 md5sum > DEBIAN/md5sums)
    dpkg-deb --root-owner-group -Zxz --build $d $out/folderworx_${version}_amd64.deb > /dev/null; rm -r $d
}
rpm() {
    docker run --rm -e SOURCE_DATE_EPOCH -v "$root:/w:ro" -v "$root/$out:/out" $old bash -ec "
        dnf -qy install rpm-build > /dev/null 2>&1
        rpmbuild -bb --quiet --define 'version $version' --define 'stage /w/$stage' --define '_rpmdir /tmp/r' --define '_buildhost folderworx' /w/packaging/linux/folderworx.spec
        install -o $(id -u) -g $(id -g) -m 644 /tmp/r/x86_64/*.rpm /out/"
}
portable() {
    local p=build/portable/folderworx-$version; mkdir -p $p/share
    cp -a $stage/usr/lib/folderworx/. $p/; cp -a $docs/. $p/share/
    cp packaging/linux/folderworx.desktop desktop/src/main/resources/folderworx.svg $p/share/
    install -m 755 packaging/linux/add-to-menu.sh $p/
    printf 'FolderWorX %s for Linux\n\nStart it with bin/folderworx. Nothing has to be installed.\nadd-to-menu.sh puts it into your applications menu, "add-to-menu.sh remove" takes it out again.\nTo remove FolderWorX, delete this folder. Its settings are in ~/.config/folderworx and ~/.local/share/folderworx.\n' $version > $p/README.txt
    tar -C build/portable --sort=name --owner=0 --group=0 --numeric-owner -cf - folderworx-$version | gzip -9n > $out/folderworx-$version-linux-x64.tar.gz
}
deb & a=$!; rpm & b=$!; portable & c=$!
wait $a; wait $b; wait $c
(cd $out && sha256sum * > SHA256SUMS && ls -la && cat SHA256SUMS)
