<h1 align="center">
  <img alt="Icon" width="75" src="img/icons/web/icon-192.png">
  <br>
  JamesDSP Player
  <br>
</h1>
<h4 align="center">Standalone JamesDSP player for local music & EEL2-script playback</h4>
<p align="center">
  <a href="https://github.com/micsthepick/JamesDSPPlayer">
    <img alt="Repository" src="https://img.shields.io/github/v/release/micsthepick/JamesDSPPlayer?label=release">
  </a>
  <a href="https://github.com/micsthepick/JamesDSPPlayer/blob/master/LICENSE">
    <img alt="License" src="https://img.shields.io/badge/license-GPL--3.0-blue.svg">
  </a>
  <a href="https://github.com/micsthepick/JamesDSPPlayer/actions/workflows/build.yml">
    <img alt="GitHub Workflow Status" src="https://img.shields.io/github/actions/workflow/status/micsthepick/JamesDSPPlayer/build.yml">
  </a>
</p>
<p align="center">
  <a href="#features">Features</a> •
  <a href="#installation">Installation</a> •
  <a href="#building">Building</a> •
  <a href="#credits">Credits</a>
</p>

## Features
* Play local music files directly on your device, without any external app
* Apply JamesDSP effects to the local playback pipeline
* EEL2 script support for fine-grained per-track control (no full pipeline / DSP profile support — EEL2 only)
* Album scanning, caching, seek and pause
* Built on the F-Droid-friendly player flavor (no Firebase / Google Services dependency)

## Installation
Download the latest signed APKs for your device (universal, arm64-v8a, armeabi-v7a, x86, x86_64) from the [Releases](https://github.com/micsthepick/JamesDSPPlayer/releases) page, or build from source (see below).

## Building
Requirements: JDK 17, Android SDK (compileSdk 35, build-tools 35.0.0), NDK 29.

```bash
./gradlew assemblePlayerFdroidRelease
```

The APKs are written to the `app/build/outputs/apk/playerFdroid/release` directory (split per ABI, plus a universal APK).

## Credits
* JamesDSP Player is forked from [RootlessJamesDSP](https://github.com/ThePBone/RootlessJamesDSP) by [Tim Schneeberger (ThePBone)](https://github.com/ThePBone)
* JamesDSP core — [James Fung (@james34602)](https://github.com/james34602) ([JamesDSPManager](https://github.com/james34602/JamesDSPManager))

## License
[GPL-3.0](LICENSE)
