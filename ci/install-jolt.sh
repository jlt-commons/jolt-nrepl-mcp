#!/usr/bin/env bash
# Install a jolt release for a target and put it on the job's PATH.
# Usage: ci/install-jolt.sh v0.8.15 x86_64-linux
set -euo pipefail
ver="$1"
target="$2"
case "$ver" in
  v*) ;;
  *) ver="v$ver" ;;
esac
dest="$HOME/.jolt-dist"
mkdir -p "$dest"
base="https://github.com/jolt-lang/jolt/releases/download/${ver}/jolt-${ver}-${target}"
case "$target" in
  *windows)
    curl -fsSL -o jolt.zip "${base}.zip"
    # Git Bash on the Windows runners has no unzip, but the image has 7-Zip
    if command -v unzip >/dev/null; then
      unzip -q jolt.zip -d "$dest"
    else
      7z x -y -o"$(cygpath -w "$dest")" jolt.zip >/dev/null
    fi
    exe=$(find "$dest" -name jolt.exe | head -1) ;;
  *)
    curl -fsSL -o jolt.tar.gz "${base}.tar.gz"
    tar xzf jolt.tar.gz -C "$dest"
    exe=$(find "$dest" -name jolt -type f -perm -u+x | head -1) ;;
esac
[ -n "$exe" ] || { echo "no jolt binary in the ${ver} ${target} archive"; exit 1; }
dir=$(dirname "$exe")
# GITHUB_PATH takes a Windows path, which an MSYS2 shell has to convert to
if command -v cygpath >/dev/null; then dir=$(cygpath -w "$dir"); fi
echo "$dir" >> "$GITHUB_PATH"
"$exe" --version
