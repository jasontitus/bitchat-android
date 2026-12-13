#!/usr/bin/env bash
# Prepare the Linux builder from the paired repository and checksum-pinned archives.
set -euo pipefail
dest=${1:?expected staging directory}
swarm=${2:-"$(dirname "$0")/../../../localswarm"}
mkdir -p "$dest/localswarm" "$dest/ndk"
(
    cd "$swarm"
    git ls-files -z peer-go LICENSE NOTICE android/app/src/main/java/com/localswarm/app/SwarmNsd.kt |
        tar --null -T - -cf -
) | tar -xf - -C "$dest/localswarm"
(
    cd "$dest/localswarm"
    digest=$(find . -type f -printf '%P\0' | LC_ALL=C sort -z | xargs -0 sha256sum | sha256sum)
    [[ "$digest" == 'ddec14eec49c05b8a0f59ae6bd077ad39c184888d696178ef24770cc7de6f74f  -' ]] &&
        [[ -z "$(find . -type l -print -quit)" ]] || { echo 'LocalSwarm inputs differ from the reviewed source' >&2; exit 1; }
)
fetch_archive() {
    local archive="$dest/${1##*/}"
    if [[ ! -f "$archive" ]]; then
        curl -fsSL --retry 3 "$1" -o "$archive"
    fi
    echo "$2  $archive" | sha256sum -c -
}
fetch_archive https://dl.google.com/go/go1.26.12.linux-amd64.tar.gz 625e6b3f7170876645a980a9c5813c1bba8b3182ba2d06f002b8dcbb599b9f1f
fetch_archive https://dl.google.com/android/repository/android-ndk-r28c-linux.zip dfb20d396df28ca02a8c708314b814a4d961dc9074f9a161932746f815aa552f
tar -xf "$dest/go1.26.12.linux-amd64.tar.gz" -C "$dest"
unzip -q "$dest/android-ndk-r28c-linux.zip" -d "$dest/ndk"
