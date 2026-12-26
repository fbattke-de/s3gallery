# S3 Gallery

A fork of [Fossify Gallery](https://github.com/FossifyOrg/Gallery) for Android that also shows a photo library stored on
S3, encrypted with [rclone](https://rclone.org) crypt. No server is needed: the phone reads from the bucket and decrypts
the photos itself.

This is an unofficial fork, not made or supported by the Fossify project. Please report problems with it here, not there.

## What is different from Fossify Gallery

- The S3 library appears as a folder next to the albums on the phone, with the same subfolders as on the computer.
- Thumbnails are kept on the phone, so browsing stays fast. Photos are loaded when you open them, videos are streamed.
- Search also finds S3 photos by folder and place.
- Sharing, copying and "Open with" download the original first.
- The S3 library is read-only: the app never changes or deletes anything on S3.
- The app needs the internet permission, which Fossify Gallery does not have. It is only used for the S3 library.

Everything else works as in the original, see [its README](README.fossify.md).

## Set up

1. On your computer, create the index with [s3gallery-index](https://github.com/fbattke-de/s3gallery-index) and upload
   the library with `rclone sync`.
2. Copy your `rclone.conf` to the phone, ideally one with a read-only S3 key.
3. In the app, open Settings, then "S3 library", import the file and choose the crypt remote.
4. Delete the copied `rclone.conf` from the phone's storage. The app keeps its own copy in its private storage and
   leaves it out of exported settings.

## Build

You need a JDK, the Android SDK and NDK (with `ANDROID_HOME` set), and [Go](https://go.dev/dl/) 1.27.5 or newer.

    s3/build-aar.sh                    # the part of rclone inside the app
    ./gradlew assembleFossDebug

This builds for 64-bit ARM phones (Android 8 or newer). The S3 code is in `s3/` and
`app/src/main/kotlin/org/fossify/gallery/s3/`.

## License

[GPL-3.0](LICENSE), like Fossify Gallery. Contains [rclone](https://github.com/rclone/rclone) (MIT).
