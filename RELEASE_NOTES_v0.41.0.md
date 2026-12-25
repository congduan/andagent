# AndAgent v0.41.0

## 中文

本版新增 R153 Lume（ESP32-S3）整包固件烧录：设置页入口、本地固件文件选择与两个 AI 工具，补齐 USB-JTAG 复位接线与多镜像单会话烧录（真机首次烧录仍待用户实测）。

- 设置页「Lume 固件烧录」：用系统文件选择器多选本地固件文件（或单个 zip），先显示镜像清单/偏移/大小/来源，再授权 USB 并一次烧完；仅应用镜像时给出醒目提示。
- 固件集解析：支持 `flash_args`、按文件名推断的 4 件套、单个板型 zip、单个 `lume.bin` 应用镜像；校验 ESP 镜像与分区表文件头、大小上限与区间重叠，防止误刷错误文件。
- 两个新工具：`lume_firmware_inspect`（只读解析，输出清单/偏移/大小/SHA-256）与 `lume_flash`（破坏性，自己打开 USB 设备、无需 `usb_serial_open`，支持绝对路径与 `file_pick` 的 `content://` URI）。
- USB 复位与多镜像流程：对内置 USB-Serial/JTAG 的 ESP32-S3 自动使用与其匹配的复位序列（修复此前只走 classic 复位的问题），无复位先 SYNC、失败才复位；一个连接内写入全部镜像，不中途复位，逐镜像 MD5 校验，结束硬复位；同时支持 stub 高速加载器与 ROM 降级。

诚实边界：协议实现对照公开规范与既有代码核对，并补了 JVM 协议单测，但本机没有真机回环，复位时序、真实 ROM 响应与 OTG 供电仍待用户首次真机烧录实测。

## English

This release adds R153 full Lume (ESP32-S3) firmware flashing: a Settings entry, local firmware file selection, and two AI tools, together with USB-JTAG reset wiring and single-session multi-image flashing (first real-device flash still awaits user verification).

- Settings "Lume firmware flash": pick local firmware files (or a single zip) with the system file picker, review the image list/offsets/sizes/source, then grant USB permission and flash all images in one go; app-image-only sets get a prominent warning.
- Firmware set parsing: supports `flash_args`, inferred 4-file sets, single board zips, and a single `lume.bin` app image; validates ESP image and partition-table headers, size limits, and interval overlaps to avoid flashing wrong files.
- Two new tools: `lume_firmware_inspect` (read-only, returns image list/offsets/sizes/SHA-256) and `lume_flash` (destructive, opens the USB device itself with no `usb_serial_open` required, accepts absolute paths and `file_pick` `content://` URIs).
- Reset and multi-image flow: ESP32-S3 boards with built-in USB-Serial/JTAG now use the matching reset sequence (fixing the previous classic-only path); tries SYNC without reset first, then resets if needed; writes all images in one session without intermediate resets, verifies each image with MD5, and hard-resets at the end; supports both the stub loader and ROM fallback.

Honest boundary: the protocol was checked against public specifications and existing code and covered by JVM protocol tests, but there is no real-device loopback on this machine — reset timing, real ROM responses, and OTG power still need a first on-device flash by the user.

The downloadable APK is built by the tag-triggered Release workflow and is debug-signed for direct installation.
