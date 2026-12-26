# AndAgent v0.42.0

## 中文

本版是三刀功能合集：桌面小组件模板库、本机 ADB 自提权、感知自动化联动模板（目录 + 配置 + 设置页）。

### 1. 桌面小组件模板库（R89②-③）
- 新增 10 个精修内置模板（`assets/widget/templates.json`）与结构化 `assets/widget/catalog.json`，`widget_generate` 支持 `template=<id>` 直接取模板再微调，并支持 `validate_only` 只校验不落盘。
- 模板参数与数据源在目录里显式列出，模型无需凭印象拼 WidgetSpec v3。

### 2. 本机 loopback ADB 自提权（R102）
- 新增工具 `adb_local_port`：读取本机无线调试端口与 ADB 状态，给出分步引导（`adb_pair` → `adb_connect(127.0.0.1)` → `adb_shell`），端口越界或读不到时如实判不可用，不伪造端口。
- 移除死代码 `PrivilegeRouter`（Shizuku 已下线，零消费方）。

### 3. 感知自动化联动模板（R119 全量）
- 只读目录工具 `automation_templates`：4 个开箱模板（连家 WiFi→SSH 备份 / 充电→夜间备份 / 新照片→归档 / 会议→自动勿扰），含触发条件、步骤、所需权限与诚实边界。
- 配置工具 `automation_template_config`：`list / get / set / enable / disable / preview`，把开关与占位符参数存到本机 KV（命名空间 `automation_templates`），`preview` 可看替换后的步骤。
- 设置页新增「自动化联动」入口：模板开关、触发条件可视化、步骤/权限展示、参数表单与缺参提示。
- 系统提示词引导模型用 ```a2ui 表单收集参数（而不是纯文字追问），并明确禁止把密码、密钥、令牌写进参数。

诚实边界：联动模板只保存开关与参数，**不会自动执行**，也不会自动创建 cron 或脚本；没有系统级日历/相册监听，触发消费仍靠 `sys_triggers` 事件 + cron 定时脚本轮询；真正执行仍需按 steps 逐项调用工具并让用户确认。

## English

This release bundles three features: a widget template library, local ADB self-elevation, and sensing-automation templates (catalog + config + settings page).

### 1. Widget template library (R89②-③)
- Ten refined built-in templates (`assets/widget/templates.json`) plus a structured `assets/widget/catalog.json`; `widget_generate` accepts `template=<id>` to start from a template and tweak it, and supports `validate_only`.

### 2. Local loopback ADB self-elevation (R102)
- New `adb_local_port` tool reads the on-device wireless debugging port and ADB state and returns step-by-step guidance (`adb_pair` → `adb_connect(127.0.0.1)` → `adb_shell`); out-of-range or unreadable ports are reported as unavailable rather than invented.
- Removed the dead `PrivilegeRouter` code (Shizuku was removed earlier and had no consumers).

### 3. Sensing-automation templates (R119 complete)
- Read-only catalog `automation_templates`: four out-of-the-box templates (home Wi-Fi→SSH backup / charging→nightly backup / new photos→archive / meeting→auto DND) with triggers, steps, required permissions and honest boundaries.
- Config tool `automation_template_config`: `list / get / set / enable / disable / preview`, storing toggles and placeholder parameters in local KV (namespace `automation_templates`); `preview` shows the substituted steps.
- New settings page section "Automation templates": toggles, trigger visualization, steps/permissions, parameter form with missing-parameter hints.
- System prompts now ask the model to collect parameters with a ```a2ui form and forbid putting passwords, keys or tokens into parameters.

Honest boundaries: templates only store toggles and parameters and **never execute automatically**; no cron jobs or scripts are created. There is no system-level calendar or photo listener — event consumption still relies on `sys_triggers` events plus cron-script polling, and running a template still requires calling its steps one by one with user confirmation.

The downloadable APK is built by the tag-triggered Release workflow and is debug-signed for direct installation.
