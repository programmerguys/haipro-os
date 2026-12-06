Taku OS emulator for Windows x86_64
===================================

This folder is a development image of Taku OS (lineage_taku_emu_x86_64-cp2a-userdebug) for the
Android Emulator on 64-bit Intel/AMD Windows PCs. It is not for physical phones.

Requirements
------------
1. Windows 10/11 x64 with CPU virtualization (Intel VT-x or AMD-V/SVM) enabled in BIOS/UEFI.
2. Windows Hypervisor Platform. In an Administrator PowerShell:
       Enable-WindowsOptionalFeature -Online -FeatureName HypervisorPlatform -All
   then reboot. (The Android Emulator hypervisor driver, AEHD, also works.)
3. Android Studio, or the command-line SDK, with "Android Emulator" and
   "Android SDK Platform-Tools" installed. Default location: %LOCALAPPDATA%\Android\Sdk.
   No Android system image download is needed; this folder is the system image.
4. Python 3.8 or newer (for example: winget install Python.Python.3.12).
5. At least 8 GB host RAM (16 GB recommended) and about 20 GB free disk.

Start
-----
Extract the whole ZIP to a short path such as C:\Taku\ and double-click Start-Taku.cmd,
or from PowerShell in this folder:

    .\Start-Taku.cmd
    .\Start-Taku.cmd -Gpu swiftshader_indirect     # if the window is black or the GPU is rejected
    .\Start-Taku.cmd -RamMB 3072 -Cores 2          # smaller hosts

Defaults: 4 vCPU, 4096 MiB RAM, host GPU, console port 5590 (adb serial emulator-5590).
The script checks the emulator, acceleration (emulator -accel-check) and Python, verifies every
image hash, creates a dedicated AVD under %LOCALAPPDATA%\Taku\Emulator\avds and waits for boot.
Run it again to restart the same instance with its data. Moving this folder, or a new image,
creates a new AVD with fresh data. Use the explicit serial: adb -s emulator-5590 ...

Scope of this image
-------------------
images.json lists "omittedArm64OnlyModules". Those components ship ARM64-only native code and
are not in the x86_64 image yet:
  - Google services/apps (no Play Store, GMS or Pixel Weather)
  - Taku input method (the stock Lineage keyboard is used)
  - Taku audio engine and speech models (no Live Talk, voice input or translation)
  - On-device Codex runtime (agent tasks that need it cannot run on-device)
The Taku framework, SystemUI island, home/assistant, lock screen, Taku Surf and the Agent app
are included. SHA256SUMS lists the hash of every file in this folder.
