# AndAgent v0.41.2

## 中文

本版修复固件烧录完成后板子不会自动重启的问题（真机实测：烧完要手动按 RESET）。

- 收尾复位不再依赖 `FLASH_END(reboot=true)`：ROM 模式下该命令本就不承担重启（对照 esptool 的 ROM 分支不发 flash_finish），stub 模式只保留每镜像的 `FLASH_END(reboot=false)`；新固件的启动统一由硬复位拉 EN 完成。
- ESP32-S3 内置 USB-Serial/JTAG（303A:1001，或本次实际走 USB-JTAG 复位）使用 USB 场景专用硬复位：RTS 保持 200ms → 释放 → 再等 200ms，让芯片出复位并重新枚举（对照 esptool `HardReset(uses_usb=True)`）。此前沿用 classic 100ms 短脉冲，真机上不足以稳定触发重启。
- 单镜像 `esp_flash` 路径同步按 vidPid 使用该复位变体。

诚实边界：修复依据真机反馈与 esptool 复位实现对照，并补了 JVM 单测；真机自动重启仍待用户按新包烧录确认。

## English

This release fixes boards not rebooting automatically after a firmware flash (on-device report: a manual RESET was needed).

- The closing reset no longer relies on `FLASH_END(reboot=true)`: the ROM path does not use flash_finish for rebooting (matching esptool's ROM branch), and the stub path keeps only the per-image `FLASH_END(reboot=false)`; booting the new firmware is done by a hard reset on EN.
- ESP32-S3 built-in USB-Serial/JTAG (303A:1001, or when the USB-JTAG reset strategy was actually used) now uses the USB-specific hard reset: hold RTS for 200ms, release, then wait 200ms so the chip leaves reset and re-enumerates (matching esptool's `HardReset(uses_usb=True)`). The previous classic 100ms pulse was not reliable on this peripheral.
- The single-image `esp_flash` path picks the same reset variant from vidPid.

Honest boundary: the fix is based on the on-device report and esptool's reset implementation, with new JVM unit tests; on-device auto-reboot verification still needs a flash with this build.

The downloadable APK is built by the tag-triggered Release workflow and is debug-signed for direct installation.
