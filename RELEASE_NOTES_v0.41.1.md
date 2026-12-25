# AndAgent v0.41.1

## 中文

本版修复 ESP32-S3 内置 USB-Serial/JTAG 板（如 Lume / esp32-adb-host 2.16 板）串口打开后写入失败的问题，并让固件烧录支持单个合并镜像。

- USB 串口控制线：`usb_serial_open` 的 DTR/RTS 默认改为释放（false），CDC-ACM 打开时也不再预先拉高控制线——S3 内置 USB-JTAG 上 DTR=IO0、RTS=EN，两者同时拉高等于按住 BOOT+RESET，会把芯片按在复位里导致 bulk OUT 写入直接失败。
- 断连诊断：`usb_serial_read` / `usb_serial_write` 在设备从系统设备列表消失（被复位或重新枚举）时明确报错并提示重新打开，不再把断开伪装成「读到 0 字节」。
- 单镜像烧录路径：`esp_flash` 在 S3 内置 USB-JTAG（303A:1001）上同样走 USB-JTAG 复位序列，不再只用 classic 复位。
- 固件集解析：支持单个 `*-merged.bin` 合并镜像直接按 0x0 整包写入（仍校验 ESP 镜像头），设置页来源显示「合并镜像」；`lume_flash` / 工具描述与提示词同步说明 zip 与合并镜像。

诚实边界：以上修复基于真机会话日志的根因定位与 JVM 单测验证，真机复测仍需用户上板确认。

## English

This release fixes USB serial writes failing on ESP32-S3 boards with the built-in USB-Serial/JTAG (such as the 2.16 Lume / esp32-adb-host board) after opening the port, and adds support for flashing a single merged firmware image.

- USB serial control lines: `usb_serial_open` now defaults DTR/RTS to de-asserted (false), and the CDC-ACM port no longer asserts both lines when opening — on the S3 built-in USB-JTAG, DTR=IO0 and RTS=EN, so asserting both holds BOOT+RESET and keeps the chip in reset, making bulk OUT writes fail immediately.
- Disconnect diagnostics: `usb_serial_read` / `usb_serial_write` now report an explicit error when the device disappears from the system device list (reset or re-enumeration) instead of presenting a dead link as "0 bytes read".
- Single-image flashing: `esp_flash` now also uses the USB-JTAG reset sequence on the S3 built-in USB-JTAG (303A:1001) instead of classic reset only.
- Firmware set parsing: a single `*-merged.bin` merged image is now written at 0x0 as a full image (ESP image header still validated), with the Settings source shown as "Merged image"; `lume_flash`, tool descriptions and prompts now mention zip and merged images.

Honest boundary: the fixes are based on root-cause analysis of on-device session logs plus JVM unit tests; on-device re-verification still needs the user to flash a real board.

The downloadable APK is built by the tag-triggered Release workflow and is debug-signed for direct installation.
