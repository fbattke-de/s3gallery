#!/bin/sh
# Builds app/libs/rclonecore.aar, the embedded rclone. Needs Go, a JDK, ANDROID_HOME and an NDK.
# Usage: s3/build-aar.sh [targets], default android/arm64
set -e
cd "$(dirname "$0")"
mkdir -p ../app/libs .bin
export GOFLAGS="$GOFLAGS -buildvcs=false" # fails when a parent folder belongs to another version control system
GOBIN="$PWD/.bin" go install golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind
PATH="$PWD/.bin:$PATH" gomobile bind -target "${1:-android/arm64}" -androidapi 26 -trimpath \
    -ldflags '-s -w' -javapkg org.fossify.gallery -o ../app/libs/rclonecore.aar ./mobile
