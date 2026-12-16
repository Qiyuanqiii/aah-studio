#!/usr/bin/env bash
set -euo pipefail
umask 077
root="$1"
here="$(cd -- "$(dirname -- "$0")" && pwd)"
mkdir -p "$root"
while read -r algo expected dest base url; do
  [[ -n "$algo" && "$algo" != \#* ]] || continue
  [[ "$algo" == sha1 || "$algo" == sha256 ]]
  [[ "$url" == https://dl.google.com/android/repository/* || "$url" == https://github.com/adoptium/temurin17-binaries/releases/download/* ]]
  work="$(mktemp -d "$root/input.XXXXXXXX")"
  archive="$work/archive"
  curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
    --tlsv1.2 --connect-timeout 15 --max-time 300 --retry 2 --output "$archive" "$url"
  printf '%s  %s\n' "$expected" "$archive" | "${algo}sum" --check --status
  printf '%s verified (%s)\n' "$dest" "$algo"
  mkdir -p "$(dirname -- "$root/$dest")"
  if [[ "$base" == TAR ]]; then
    mkdir -p "$root/$dest"
    tar -xf "$archive" --strip-components=1 -C "$root/$dest"
  else
    unzip -q "$archive" -d "$work/expanded"
    test -d "$work/expanded/$base"
    mv "$work/expanded/$base" "$root/$dest"
  fi
  rm -rf -- "$work"
done < "$here/toolchain.lock"
grep -Eq '^Pkg.Revision *= *36.0.0' "$root/sdk/build-tools/36.0.0/source.properties"
grep -Fx 'Pkg.Revision=37.0.4' "$root/sdk/platform-tools/source.properties"
grep -Fx 'Pkg.Revision = 27.3.13750724' "$root/sdk/ndk/27.3.13750724/source.properties"
grep -Fx 'Pkg.Revision=37.3.10' "$root/sdk/emulator/source.properties"
grep -Fx 'AndroidVersion.ApiLevel=30' "$root/sdk/system-images/android-30/default/x86_64/source.properties"
grep -Fx 'SystemImage.Abi=x86_64' "$root/sdk/system-images/android-30/default/x86_64/source.properties"
