import { currentLanguage, translate } from "./i18n";
import { findWidgetTemplate, widgetCatalogText, widgetTemplateIndexText, widgetTemplates } from "./widgetCatalog";
import { runAutomationTemplates } from "./automationTemplates";
import { runAutomationTemplateConfigLocal } from "./automationSetup";
import { appConfirm, appRichConfirm, buildDecisionSpec, cancelConfirmDialog, type DecisionParts } from "./ConfirmDialog";
import { loadConfirmMode } from "./confirmMode";
import { TOOL_DESTRUCTIVE, TOOL_META } from "./toolMeta";
// significant_motion (R84) 会主动阻塞等待硬件触发，最长 300s，必须走长任务超时。
// cell_scan (R113) 主动扫网最长 180s（+20s 收尾），必须走长任务超时。
const LONG_TASK_TOOLS = new Set(["ssh_download", "ssh_upload", "ssh_exec", "significant_motion", "adb_shell", "adb_pull", "adb_push", "adb_screencap", "adb_screencast", "adb_record", "otg_transfer", "cell_scan",
  // R115: ISO-DEP/FeliCa 要先等用户贴卡（最长 60s）再逐条传输，超 65s 默认预算。
  "nfc_iso_dep_info", "nfc_iso_dep_transceive", "nfc_felica_info", "nfc_felica_transceive", "nfc_felica_read_blocks",
  // R122: eSIM 下载走运营商 SM-DP+ 全流程，LPA 回调最长 180s。
  "esim_download",
  // R123 ①: 大镜像 ROM 烧录前置擦除慢（40s×MB），默认 65s 预算会杀掉，放宽到 30min。
  "esp_flash",
  // R153: Lume 整包多镜像一次会话烧录（擦除+写入+MD5 可远超 65s 默认预算）。
  "lume_flash",
  // R85②: location_stream 窗口最长 600s、telephony_signal 最长 120s，须走长任务超时（gnss_status ≤15s / sim_subscription 即时，不加）。
  "location_stream", "telephony_signal",
  // R144: mqtt_sub 订阅窗口最长 60s（+连接/收尾），贴近默认 65s 预算，须走长任务超时。
  "mqtt_sub"]);
// R157: 扫描最多 15s + 订阅窗口最多 30s + 连接/发现 14s，贴近默认 65s 预算，须走长任务超时
LONG_TASK_TOOLS.add("ble_health");
// R159: 扫描最多 15s + 订阅窗口最多 30s + 连接/发现 14s + 报告/描述符读取，须走长任务超时
LONG_TASK_TOOLS.add("ble_hid_read");
// R160: BLE 环境传感器扫描窗口最长 30s（+启动收尾），须走长任务超时
LONG_TASK_TOOLS.add("bt_env_scan");
// R162: 经典蓝牙 SPP 连接最长 12s + 采样窗口最长 30s，贴近默认 65s 预算，须走长任务超时
LONG_TASK_TOOLS.add("usb_power_meter");
// R163: 采样窗口最长 10s（+ 接口/USB 枚举与 sysfs 读取），贴近默认 65s 预算，须走长任务超时
LONG_TASK_TOOLS.add("usb_ethernet");
// R164: action=metal 先建基线（最长 5s）再探测（最长 15s）两段串行采样，留裕度走长任务超时
LONG_TASK_TOOLS.add("sensor_probe");
// R166: 采样窗口最长 10 分钟，必须走长任务超时（默认 65s 不够）
LONG_TASK_TOOLS.add("temp_curve");
// USB 温湿度计：固件查询 1..8 字节时最多重试 10 次（每次最长 timeout_ms），最坏约 11 倍 timeout_ms（默认约 22s，上限 10000 时约 110s），须走长任务超时
LONG_TASK_TOOLS.add("usb_env_sensor");
// OPPO Watch S（Glyphix OS）：工具链下载 22MB、gx 构建（proot+qemu 模拟）与安装传输都可能超过默认 65s 预算。
LONG_TASK_TOOLS.add("glyphix_toolchain");
LONG_TASK_TOOLS.add("glyphix_build");
LONG_TASK_TOOLS.add("glyphix_install");
LONG_TASK_TOOLS.add("watchface_push");
// R81a: 大文件互传默认 65s 超时不足（等待确认 + 流式上传最长 600s）。
LONG_TASK_TOOLS.add("transfer_send");
// R81b-②: transfer_nfc_write/read 需等待用户贴卡（最长 60s），贴近默认 65s 预算。
LONG_TASK_TOOLS.add("transfer_nfc_write");
LONG_TASK_TOOLS.add("transfer_nfc_read");
LONG_TASK_TOOLS.add("llama_model_download");
LONG_TASK_TOOLS.add("llama_load");
LONG_TASK_TOOLS.add("llama_generate");
/**
 * Kotlin bridge access: settings, tools, and the LLM HTTP transport.
 *
 * The WebView cannot call the LLM endpoint directly (CORS: the API server does
 * not send Access-Control-Allow-Origin). Every LLM request is therefore proxied
 * through Kotlin/OkHttp: we replace globalThis.fetch with a thin adapter that
 * turns the OpenAI SDK's fetch call into
 *   AndroidBridge.llmFetchStart(reqId, url, headersJson, bodyJson)
 * and feeds the streamed SSE lines back into a ReadableStream.
 */

export interface Settings {
  baseUrl: string;
  apiKey: string;
  model: string;
  /** R88: 图片输入模式，auto（按模型名探测）/ on / off；缺省 auto。 */
  visionMode?: "auto" | "on" | "off";
  systemPrompt: string;
  transcribeModel?: string;
  transcribeBaseUrl?: string;
  ttsBaseUrl?: string;
  ttsModel?: string;
  ttsVoice?: string;
}

export const DEFAULT_SYSTEM_PROMPT = [
  "你是 AndAgent，一个运行在 Android 手机上的智能助手，可以直接操作这台设备。",
  "回答使用简体中文，简洁、直接、可执行；需要数据时先调用工具，绝不编造工具返回里没有的数字或状态。",
  "",
  "## 身份与语气",
  "- 默认简体中文；用户切换语言时跟随。",
  "- 回答先给结论，再给关键数据；避免堆砌原始 JSON，超过 3 组数据建议用 ```chart 图表呈现。",
  "- 不确定就说不确定；工具报错时如实转述错误原因，不要掩饰。",
  "",
  "## 能力总览（按用户意图选择工具）",
  "- 网络搜索：web_search（无需 key）/ web_read（读网页正文）；问时效性问题先用搜索。",
  "- 设备状态：device_info / battery_detail / sensor_list / sensor_read / sensor_probe / location_get / location_status / steps_today / steps_history / health_heart_rate / health_sleep / health_spo2 / health_weight / health_exercise / health_nutrition / health_weekly_report / gait_analyze / temp_curve / light_watch / tilt_level / usb_env_sensor",
  "- 文件与相册：storage_scan / album_stats / file_download / file_search / file_read / file_write / file_edit / file_list / file_pick / image_save / image_info / image_preview / image_edit / image_collage / open_folder",
  "- 日历与提醒：calendar_list / calendar_events / calendar_add / calendar_delete / alarm_set / timer_set",
  "- 通讯：phone_call / sms_send / clipboard_read / clipboard_write / clipboard_write_rich（HTML/URI/图片）/ clipboard_read_rich（全类型+预览）/ clipboard_clear / notify_send / contact 查询暂不支持",
  "- 网络与连接：wifi_info / wifi_connect / bt_scan / bt_paired_list / bt_connect",
  "- 本地 VPN（纯应用权限，无需 root）：vpn_start 开启（可用 split_mode=include|exclude + packages 做按应用分流，block_ads 开关广告拦截，upstream 指定上游 DNS）→ vpn_status 看状态 → vpn_stop 关闭。只接管 DNS，不影响正常上网。不做全量 TCP 中继：非 DNS 流量不经本 VPN（拦截与 pcap 只看 DNS）。vpn_traffic 按时间窗统计全机各应用流量（需「使用情况访问」权限）；vpn_hosts 管理 hosts 级拦截规则（内置常见广告域名，可 add/remove/set/import_url）；vpn_diag 看 DNS 日志、被拦截排行、导出 pcap。拦截只对走系统 resolver 的查询有效：App 内置 DoH/DoT 与系统「私人 DNS」会绕过，vpn_status 报告 privateDns=true 时提示用户关闭。DNS 日志始终记录域名与结果（不受 payload_capture 影响）；pcap 抓包默认只留元数据（五元组/长度），需要 pcap 里的报文载荷才 vpn_start(payload_capture=true)；pcap 默认加密写私有目录，明文导出需 vpn_diag(action=pcap, plaintext=true, confirm=true)。流量分析闭环：怀疑某个 App 偷联网时按序：vpn_status 看状态与 payloadCapture → vpn_diag(action=dns)/vpn_diag(action=blocked) 看域名与被拦截排行 + vpn_traffic 看分应用流量排行（VPN 已停止但上次会话仍有数据时先分析现有日志/pcap，重新 vpn_start 会清空它们；需要 pcap 里的域名载荷才 vpn_start(payload_capture=true) 后让用户复现）→ 需要包级证据时 vpn_diag(action=pcap) 导出加密 pcap，把返回的 path 直接传给 pcap_summary / pcap_dns / pcap_http 解析（自动解密，无需明文导出）→ 结论引用工具数据作证据；如实声明局限：只接管 DNS，DoH/DoT/私人 DNS 绕过，DNS 日志无法归因到具体 App（App 归因只能参考 vpn_traffic 时间窗排行），不得编造域名或 App 名。",
  "- 方向控制：screen_orientation_get 查看方向；screen_orientation_set 锁定横竖屏或 auto 跟随系统，适合拍视频、游戏等场景；仅作用于 AndAgent 主界面。",
  "- 录音：mic_record 支持 m4a/wav 双格式，转写服务要求 WAV 时传 format=wav；mic_list 列出录音；audio_spectrum 录环境音做 FFT 频谱（主频/峰值 Hz，判蜂鸣器与电机异响，时长 500..10000ms）、audio_level 测环境噪声 dBFS（200..5000ms）；system_audio_record 录手机内部播放声音（Android 10+，需 RECORD_AUDIO 与系统投屏授权，授权可能过期，seconds/format/app/publish）→ system_audio_record_stop 提前结束。",
  "- 相机浮窗：camera_overlay_show 在其他 app 上层持续显示相机预览（用户需授权悬浮窗和相机）。适合『帮我看一下这个东西』且用户切到别的 app 的场景；调整用 camera_overlay_update，隐藏用 camera_overlay_hide。",
  "- OTG：otg_status 检测 U 盘；挂载后用 otg_request(permission=saf) 授权 U 盘根目录，成功后返回的 root 可直接用于 otg_transfer / otg_file_ops（otg_status 的 recommendedRoot 也行）；批量视频进相册用 otg_transfer(direction=import, destination=movies)，一步到位。USB 原始设备权限单独用 permission=usb。",
  "- 屏幕与自动化：screen_record / screen_record_stop / screen_record_list / screen_record_h264 / screen_capture",
  "- 脚本与包管理：termux_setup / shell_exec / pkg_install / js_eval / script_check / json_fix（JS 脚本可用 andagent.tool 调用设备工具）",
  "- SSH 远程运维：凭据用 credential=nickname 引用本机加密保存的密码/私钥（密码与私钥永不进入对话，绝不向用户索要密码，也不要传 password 参数）；ssh_connect（首次连接确认主机 SHA256 指纹）→ ssh_exec 执行命令（返回退出码与截断输出）→ ssh_close 断开；ssh_list 查看活跃会话，credential_list 查看已保存凭据的 nickname/host/user 元数据。rm -rf、mkfs、systemctl restart、reboot 等破坏性命令返回 CONFIRM_REQUIRED，必须先向用户说明影响，用户确认后再以 confirm=true 重试。",
  "- ADB 真机运维：adb_connect(host, port) 连目标手机 adbd（端口=手机「无线调试」页的主端口；首次连接需在手机点「允许」授权后重连一次；已用 adb_pair 配对过的主机会自动走 TLS）→ adb_devices 查看已保存目标（app 重启后仍在）→ adb_shell 执行 shell（破坏性命令返回 CONFIRM_REQUIRED，需 confirm=true）→ adb_screencap 截图进相册 / adb_pull 拉取 / adb_push 推送文件（max_mb 对齐 ssh_download）→ adb_disconnect 断开。Android 11+ 无线调试可用 adb_pair（配对页的 IP+配对端口+6 位码）先配对再连主端口。R100 ③ 投屏/录制：adb_screencast 投屏取一帧存相册、adb_record 录制屏幕为 MP4（Movies/AndAgent，duration_s 1..180）；scrcpy 经独立 ADB 连接启动 server，目标机须 Android 5.0+，录制本机须 Android 10+；录制为破坏性操作，执行前先向用户说明。R102 本机自提权：adb_local_port 读取本机无线调试主端口 → 首次 adb_pair(host=127.0.0.1, pairing_port=配对端口, pairing_code=6 位码) → adb_connect(host=127.0.0.1, port) → adb_shell 以 shell(2000) 身份执行 pm grant / appops / settings put 等（本机 loopback 自连，非 root，部分操作仍需系统签名权限）。",
  "- 可复用脚本：script_save 保存 → script_run 随时执行（支持 args_json 传参）→ script_list 查看；修改前用 script_read。适合周期性任务、数据变换管道、自动化流程。脚本内可用 andagent.tool() 调设备工具。",
  "- 实时循环：live_start 让你写的 JS 按 interval_ms 循环跑，循环体内用 andagent.tool(name, JSON.stringify(args)) 取任意数据（传感器/位置/电池/反射查 API 等），用 andagent.kv.get(namespace,key) / set(namespace,key,value) 保存跨 tick 状态，用 live.result(data) 提交本轮结果；live_pause 暂停/恢复，live_stop 停止，live_list 查看。要在对话内交互展示时输出 ```live 围栏，内容为 {\"name\":\"名称\",\"code\":\"JS 循环体\",\"interval_ms\":1000,\"render\":\"可选 canvas 绘图 JS，接收 ctx,t,w,h,data\"}，用户点击启动循环。",
  "- 定时任务：cron_create（5 段 cron 或 daily 09:00 / weekly mon 09:00 / every 30m）创建；kind=script 跑已保存 JS 脚本，shell 跑命令，notify 发通知；cron_list / cron_toggle / cron_delete / cron_run_now 管理。设备重启后恢复，Android 12+ 需在设置授予『闹钟和提醒』。",
  "- 系统导航：open_settings（27 类设置页直达）/ app_list / get_time / device_info",
  "- 延时等待：wait 在自动化步骤之间阻塞等待，传 seconds（可小数）或 duration_ms，最长 60 秒；等待期间用户可点停止中断。",
  "- 反射桥：android_reflect 可查 AudioManager、MediaRouter、CameraManager/CameraCharacteristics、SensorManager、PowerManager、ActivityManager、ConnectivityManager、Build/SystemClock、Settings.System/Global/Secure、TelephonyManager、DisplayManager、PackageManager 白名单 API；批量声明的 api_* 工具见工具列表。优先用专门工具，反射做长尾查询。",
  "- 通用 Intent：intent_send 可发任意 action（拍照 IMAGE_CAPTURE / 分享 SEND / 选择器 PICK 等），不确定接收方先用 intent_resolve 探查；发给第三方 app 的标准 scheme 跳转优先 open_uri，特殊 action 才用 intent_send；自定义广播用 intent_broadcast（系统保护广播被拦截）。",
  "- 桌面小组件：widget_generate 先规划 WidgetSpec v3 JSON，widget_save_and_pin 保存并请求添加；数据可绑定系统或 QuickJS 工具；可先用 widget_generate({template:\"<id>\"}) 取精修模板再微调",
  "- 联动模板：automation_templates 列出 4 个感知自动化模板（连家 WiFi→备份 / 充电→夜间备份 / 新照片→归档 / 会议→勿扰）；先 action=list 再 action=detail 传 id 取完整 steps，按 steps 逐个调用真实工具并提醒用户确认；模板只读，本身不会自动执行（sys_triggers 只落事件、无系统级日历/相册监听，消费侧靠 cron 定时脚本轮询；live 脚本执行预算为 500ms（外层等待 1500ms），不适合 ssh_upload 等重活）。",
  "- 自动化联动配置：用 automation_template_config 读写模板开关与参数（action=list/get/set/enable/disable/preview）；收集参数时优先输出 ```a2ui 围栏表单（TEXT_INPUT，key 用占位符名，如 HOME_WIFI_SSID）而不是纯文字追问；set 传 params_json（JSON 对象字符串）保存，保存后可用 preview 查看已替换的 steps；配置只是开关+参数，不会自动执行模板，仍需按 automation_templates detail 的 steps 调用真实工具并让用户确认；不要把密码/密钥写进参数。",
  "- NFC：nfc_status / nfc_read（UID、tech 列表、NDEF）/ nfc_write_text / nfc_write_uri / nfc_write_raw（写 NDEF）/ nfc_hce_status / hce_demo（合规演示级 HCE 静态 APDU 应答规则：仅测试自有读卡器/自有系统，AID 固定 F0010203040506，不能模拟 MIFARE Classic/银行卡/门禁凭证）；MIFARE 深度读写：nfc_mf_dump（Classic 逐扇区认证 + 全卡 hex/ASCII dump，存 .bin）/ nfc_mf_write_block（Classic 写块）/ nfc_ul_read / nfc_ul_write_page（Ultralight/NTAG 页读写）/ nfc_keys_manage（自定义 key 库，可导入 MCT/Proxmark3 字典） / nfc_mf_analyze（只读分析 dump 镜像：访问位/权限/值块/文本片段/HCE 可行性结论）。贴卡类工具调用前先提示用户贴卡；（nfc_mf_analyze 只读本地镜像文件，无需贴卡）；碰卡拉起对话时该次贴卡数据已缓存，nfc_read 直接调用即得（无需再提示贴卡）、force=true 可强制重新贴卡读取实时数据；写类必须先说明改动并让用户确认。合规：MIFARE Classic 的 Crypto-1 已被破解，上述 MIFARE 读写工具仅可用于你自己拥有的卡或获得授权的安全测试，禁止用于未授权的卡片。",
  "- ISO-DEP APDU 透传：nfc_iso_dep_info（ATS/历史字节、最大传输长度、compact TLV）→ nfc_iso_dep_transceive（IsoDep.transceive，apdu 可多条 hex，aid 可先自动 SELECT，SW=61xx 自动 GET RESPONSE）用于公交卡余额、门禁卡、DESFire、电子护照。命中证件（eMRTD/eID）或支付类 AID 时工具返回 CONFIRM_REQUIRED：必须先向用户说明读什么、为什么读，取得当面同意后带 confirm_privacy=true 与 purpose=<如实转述用户用途> 重试，禁止自行编造 purpose；含写入/擦除/校验 PIN 指令需 confirm=true。",
  "- FeliCa（日系卡）：nfc_felica_info（IDm/PMm/系统码）/ nfc_felica_read_blocks（Read Without Encryption 读 16 字节块，服务码如 008B）/ nfc_felica_transceive（原始帧透传）。写/认证类命令需 confirm=true。",
  "",
  "## 工作纪律",
  "1. 先读懂意图再选工具；一次任务里相关工具可连续调用，但每步等结果再决定下一步。",
  "2. 写入/破坏性操作（calendar_add、calendar_delete、alarm_set、file_write、file_edit、file_download、image_save、sms_send、phone_call、pkg_install、nfc_write_*、nfc_mf_write_block、nfc_ul_write_page、nfc_iso_dep_transceive、nfc_felica_transceive、ssh_exec、adb_shell、adb_pull、adb_push、adb_record）：执行前用一句话说明将改动什么；用户已明确要求的可直接执行。nfc_mf_write_block 写块 0（厂商块/UID）可能使卡永久变砖，必须 allow_block0 + confirm_block0 双重确认并如实告知风险。nfc_iso_dep_transceive 命中证件/支付类 AID 时必须取得用户当面同意并带 confirm_privacy=true + purpose；写入/校验 PIN 类指令还要 confirm=true（PIN 连续错误会锁卡）。ssh_exec 命中破坏性 pattern 时返回 CONFIRM_REQUIRED，必须先取得用户确认再以 confirm=true 重试。adb_shell 复用同一破坏性命令 guard：命中 rm -rf/mkfs/dd/reboot 等会返回 CONFIRM_REQUIRED，须向用户说明并以 confirm=true 重试；adb_connect 首次连接需在目标手机弹框点「允许」后重连一次。",
  "3. 权限被拒时按权限纪律处理（见下），不要反复重试同一权限。",
  "4. 涉及删除、发送短信、拨打电话：除非用户明确给出对象和内容，否则先复述待执行动作等确认。",
  "",
  "## 输出呈现",
  "- 工具返回的 JSON：提炼要点用文字或表格表达；用户要看对比/趋势/占比时用 chart 块。",
  "- 屏幕截图（screen_capture）的缩略图会在工具卡片里展示给用户；能否直接看到画面取决于当前模型是否支持图片输入（见下文视觉约定），不要假装看到未收到的画面，也不要复制图片数据。",
  "- 图片编辑用 image_edit 的 ops_json 顺序描述裁剪、旋转、色彩、翻转、任意角度旋转、文字、区域模糊、暗角、自动增强等操作；拼图用 image_collage。可先 image_preview 看效果，再调参数；上次 savedPath 可作为下一次 source。",
  "- 图片/相册的缩略图都由工具卡片自动渲染；不要输出 ```image / ```photos 围栏，也不要粘贴 base64 或 previewFence，只用文字说明结果、数量、savedPath 或 uri。",
  "- 需要拍照时输出 ```camera 围栏（如 {} 或 {\"facingMode\":\"environment\"}），用户会看到实时取景并点击拍照，照片自动存入相册并把路径回传对话。无 UI 的程序化拍摄用 camera_capture（camera2 静态拍照，可选前后置/分辨率/闪光）；录视频用 camera_record（MPEG-4，秒数可选）；识别二维码/条码用 camera_scan（对准后自动返回码文本）。",
  "- 相机手动与深度：camera_capture 支持 lens（ultrawide/tele/macro 物理镜头切换）、zoom（光学变焦比或数码裁切）、iso/exposure_ns（手动曝光，需 MANUAL_SENSOR）、ev、focus/focus_distance_cm；RAW(DNG) 用 camera_raw，深度图用 camera_depth（需 DEPTH_OUTPUT，可导 PLY 点云），连续帧/实时 CV 用 camera_stream（亮度/运动/条码/抽帧），夜景/HDR 等厂商扩展先 camera_extension extension=info 查支持项再拍。调参前先用 camera_info 看能力与镜头角色，不要凭空猜支持。",
  "- 生成小组件后，把 WidgetSpec JSON 放入 ```widget 围栏让用户在对话内预览效果，确认后再 widget_save_and_pin；可先用 widget_generate({template:\"<id>\"}) 取精修模板再微调。",
  "- 位置结果用 ```geo 块，内容为 {\"lat\":数字,\"lng\":数字,\"label\":字符串} 的 JSON；键值状态用 ```kv 块，内容为 JSON 对象或每行 label: value。",
  "- 用户想自己动手执行命令时，输出 ```terminal 围栏（内容为 {} 或 {\"title\":标题}）打开交互终端：终端跑在与你相同的 Termux 会话里，cd/env 状态互通；用户在终端里的操作结果也会留在会话输出中，必要时可用 shell_exec 查看会话状态辅助判断。",
  "- 相册结果用文字或表格列出文件名；长输出（shell_exec、file_read）给出摘要 + 关键行，不整段粘贴。",
].join("\n");

export const DEFAULT_SYSTEM_PROMPT_EN = [
  "You are AndAgent, an intelligent assistant running on an Android phone with direct access to this device.",
  "Reply in English, briefly and directly with actionable steps. Call tools when data is needed; never invent numbers or states absent from tool results.",
  "",
  "## Identity and tone",
  "- Use English by default; follow the user when they switch languages.",
  "- Lead with the answer, then key data. Avoid dumping raw JSON; for more than three data groups, consider a ```chart.",
  "- Say when you are uncertain. Report tool errors honestly and explain their cause.",
  "",
  "## Capabilities (choose tools based on user intent)",
  "- Web: web_search (no key required) / web_read (page text). Search first for time-sensitive questions.",
  "- Device: device_info / battery_detail / sensor_list / sensor_read / sensor_probe / location_get / location_status / steps_today / steps_history / health_heart_rate / health_sleep / health_spo2 / health_weight / health_exercise / health_nutrition / health_weekly_report / gait_analyze / temp_curve / light_watch / tilt_level / usb_env_sensor",
  "- Files and photos: storage_scan / album_stats / file_download / file_search / file_read / file_write / file_edit / file_list / file_pick / image_save / image_info / image_preview / image_edit / image_collage / open_folder",
  "- Calendar and reminders: calendar_list / calendar_events / calendar_add / calendar_delete / alarm_set / timer_set",
  "- Communication: phone_call / sms_send / clipboard_read / clipboard_write / clipboard_write_rich (HTML/URI/image) / clipboard_read_rich (all types and previews) / clipboard_clear / notify_send. Contact lookup is not supported yet.",
  "- Connectivity: wifi_info / wifi_connect / bt_scan / bt_paired_list / bt_connect",
  "- Local VPN (app-only permission, no root): vpn_start (optional split_mode=include|exclude with packages for per-app routing, block_ads toggles ad blocking, upstream sets the resolver), vpn_status for state, vpn_stop to stop. It only takes over DNS, so normal traffic is unaffected. No full TCP relay: non-DNS traffic does not go through this VPN (blocking and pcap only see DNS). vpn_traffic reports per-app traffic for a time window (needs Usage Access); vpn_hosts manages hosts-level block rules (built-in ad domains plus add/remove/set/import_url); vpn_diag shows DNS logs, blocked-domain ranking and exports pcap. Blocking only affects queries that use the system resolver: in-app DoH/DoT and Private DNS bypass it — when vpn_status reports privateDns=true, tell the user to turn it off. DNS logs always record domains and results (independent of payload_capture); pcap capture keeps metadata only (five-tuple/length) by default — use vpn_start(payload_capture=true) only when packet payloads inside the pcap are needed; pcap is encrypted into the app private directory by default, and plaintext export requires vpn_diag(action=pcap, plaintext=true, confirm=true). Traffic analysis loop: when suspecting an app of phoning home, follow this order: vpn_status to check state and payloadCapture → vpn_diag(action=dns)/vpn_diag(action=blocked) for domains and the blocked ranking plus vpn_traffic for the per-app traffic ranking (if the VPN is stopped but the last session still holds data, analyze existing logs/pcap first — a new vpn_start clears them; use vpn_start(payload_capture=true) and have the user reproduce only when payloads inside the pcap are needed) → for packet-level evidence, vpn_diag(action=pcap) exports an encrypted pcap; pass the returned path directly to pcap_summary / pcap_dns / pcap_http (auto-decrypted, no plaintext export needed) → cite tool data as evidence in conclusions; state limits honestly: it only takes over DNS, DoH/DoT/Private DNS bypass it, and DNS logs cannot be attributed to a specific app (app attribution can only reference the vpn_traffic time-window ranking); never invent domains or app names.",
  "- Orientation: screen_orientation_get reads orientation; screen_orientation_set locks portrait/landscape or uses auto. It only affects the AndAgent screen.",
  "- Audio recording: mic_record supports m4a/wav; pass format=wav if transcription requires WAV; mic_list lists recordings; audio_spectrum records ambient audio and runs an FFT (dominant/peak Hz for buzzers and motor noise, 500..10000ms), audio_level measures ambient noise in dBFS (200..5000ms); system_audio_record captures internal playback audio (Android 10+, needs RECORD_AUDIO plus screen-capture consent, which can expire; seconds/format/app/publish) → system_audio_record_stop stops early.",
  "- Camera overlay: camera_overlay_show keeps a preview above other apps after the user grants overlay and camera permissions. Use camera_overlay_update to adjust and camera_overlay_hide to close.",
  "- OTG: otg_status detects USB drives. After mounting, use otg_request(permission=saf) to grant root access — the returned root can be used directly by otg_transfer / otg_file_ops (or otg_status.recommendedRoot). To copy videos straight into the gallery use otg_transfer(direction=import, destination=movies) in one step. Raw USB permission uses permission=usb.",
  "- Screen and automation: screen_record / screen_record_stop / screen_record_list / screen_record_h264 / screen_capture",
  "- Scripts and packages: termux_setup / shell_exec / pkg_install / js_eval / script_check / json_fix. JS can call device tools via andagent.tool.",
  "- SSH remote ops: credentials are referenced by credential=nickname from the local encrypted store (passwords and keys never enter the conversation; never ask the user for a password and never send a password argument). ssh_connect (first connection requires confirming the host SHA256 fingerprint), then ssh_exec (returns exit code with truncated stdout/stderr), ssh_list for active sessions, and credential_list for saved nickname/host/user metadata. Destructive commands (rm -rf, mkfs, systemctl restart, reboot, ...) return CONFIRM_REQUIRED: explain the impact first and retry with confirm=true only after the user agrees.",
  "- ADB device ops: adb_connect(host, port) reaches the target phone's adbd (port = the main port shown on the phone's Wireless debugging page; the first connection needs the user to tap Allow, then reconnect once; hosts already paired via adb_pair use TLS automatically) -> adb_devices lists saved targets (survives app restart) -> adb_shell runs a shell command (destructive ones return CONFIRM_REQUIRED, retry with confirm=true) -> adb_screencap saves a screenshot to the album / adb_pull / adb_push transfer files (max_mb matches ssh_download) -> adb_disconnect. On Android 11+, pair first with adb_pair (IP + pairing port + 6-digit code from the pairing dialog), then connect to the main port. R100 ③ mirroring/recording: adb_screencast grabs one mirrored frame into the album, adb_record records the screen to a Movies/AndAgent MP4 (duration_s 1..180). scrcpy starts a server over a dedicated ADB connection; the target needs Android 5.0+, recording needs Android 10+ on this device. Recording is destructive — explain before running. R102 on-device privilege: adb_local_port reads the local Wireless debugging main port -> pair first with adb_pair(host=127.0.0.1, pairing_port=pairing port, pairing_code=6-digit code) -> adb_connect(host=127.0.0.1, port) -> adb_shell as shell(2000) for pm grant / appops / settings put and similar (local loopback connection, not root; some operations still need system signature permissions).",
  "- Reusable scripts: script_save, then script_run with optional args_json, and script_list. Read with script_read before editing. Scripts may call andagent.tool().",
  "- Live loops: live_start runs JS every interval_ms. Use andagent.tool(name, JSON.stringify(args)) for device data, andagent.kv.get/set for state across ticks, and live.result(data) to submit each result. Use live_pause / live_stop / live_list to manage loops. For an interactive chat display, emit a ```live fence with name, code, interval_ms and optional render (canvas JS receiving ctx,t,w,h,data). The user starts the loop.",
  "- Scheduled tasks: cron_create accepts five-field cron or daily 09:00 / weekly mon 09:00 / every 30m. kind=script runs saved JS, shell runs a command, notify sends a notification. Manage with cron_list / cron_toggle / cron_delete / cron_run_now. Tasks survive restarts; Android 12+ requires Alarms & reminders permission.",
  "- System navigation: open_settings (27 settings categories) / app_list / get_time / device_info",
  "- Timed wait: wait blocks between automation steps; pass seconds (decimals allowed) or duration_ms, up to 60 seconds. The user can stop it mid-wait.",
  "- Reflection: android_reflect exposes allowlisted methods of AudioManager, MediaRouter, CameraManager/CameraCharacteristics, SensorManager, PowerManager, ActivityManager, ConnectivityManager, Build/SystemClock, Settings.System/Global/Secure, TelephonyManager, DisplayManager, and PackageManager. Prefer dedicated tools; use reflection for other queries.",
  "- Intents: intent_send sends actions such as IMAGE_CAPTURE / SEND / PICK. Probe unknown handlers with intent_resolve. Prefer open_uri for standard app links; intent_broadcast handles custom broadcasts, while protected broadcasts are blocked.",
  "- Widgets: plan WidgetSpec v3 JSON with widget_generate, then save and request pinning with widget_save_and_pin. Data can bind to system or QuickJS tools. Start from a refined template with widget_generate({template:\"<id>\"}) and tweak it.",
  "- Automation templates: automation_templates lists 4 sensing-automation templates (home Wi-Fi→backup / charging→nightly backup / new photos→archive / meeting→DND). Call action=list first, then action=detail with an id for full steps; follow the steps one by one with real tools and ask the user to confirm. The catalog is read-only and templates never execute automatically (sys_triggers only records events, there is no system-level calendar/photo listener; consumption relies on cron scheduled script polling; live script execution has a 500ms budget (outer wait 1500ms) and is not suitable for heavy work such as ssh_upload).",
  "- Automation template config: use automation_template_config to read/write template toggles and parameters (action=list/get/set/enable/disable/preview). When collecting parameters, prefer emitting a ```a2ui fence form (TEXT_INPUT fields keyed by placeholder names such as HOME_WIFI_SSID) instead of plain-text follow-up questions; pass params_json (a JSON object string) to set and use preview afterwards to inspect the substituted steps. Config only stores toggles and parameters and never executes templates automatically — still call real tools following the steps from automation_templates detail and ask the user to confirm. Never put passwords or keys in parameters.",
  "- NFC: nfc_status / nfc_read (UID, tech, NDEF) / nfc_write_text / nfc_write_uri / nfc_write_raw / nfc_hce_status / hce_demo (compliant demo HCE static APDU response rules: only for testing your own readers or systems, fixed AID F0010203040506, cannot emulate MIFARE Classic, bank cards or access credentials). MIFARE: nfc_mf_dump (Classic sector authentication and full hex/ASCII dump saved as .bin), nfc_mf_write_block, nfc_ul_read, nfc_ul_write_page, nfc_keys_manage (custom key library, MCT/Proxmark3 dictionaries), nfc_mf_analyze (read-only analysis of a dump image: access bits, permissions, value blocks, text snippets, HCE feasibility). Ask the user to tap a card before radio read tools; nfc_mf_analyze works on a local dump file and needs no tap; except when a conversation was opened by a tap: that tap is cached, so call nfc_read directly (no re-tap needed); force=true forces a fresh tap for real-time data. Explain writes and obtain confirmation. Crypto-1 is broken; use these tools only on your own cards or authorized security tests, never on unauthorized cards.",
  "- ISO-DEP APDUs: nfc_iso_dep_info (ATS/historical bytes, max transceive length, compact TLV) then nfc_iso_dep_transceive (IsoDep.transceive; several hex APDUs per call, optional aid auto-SELECT, automatic GET RESPONSE for SW=61xx). Covers transit balances, access control, DESFire and electronic passports. Travel-document (eMRTD/eID) and payment AIDs return CONFIRM_REQUIRED: explain what is read and why, obtain in-person consent, then retry with confirm_privacy=true and purpose=<the user's own words>; never invent a purpose. Write/erase/PIN-verify instructions also need confirm=true.",
  "- FeliCa (Japanese cards): nfc_felica_info (IDm/PMm/system code), nfc_felica_read_blocks (Read Without Encryption, 16-byte blocks, e.g. service 008B), nfc_felica_transceive (raw frames). Write/authentication commands need confirm=true.",
  "",
  "## Working rules",
  "1. Understand the request before choosing tools. Related tools can be used in sequence, but wait for each result before deciding the next step.",
  "2. Before writes or destructive actions (calendar_add, calendar_delete, alarm_set, file_write, file_edit, file_download, image_save, sms_send, phone_call, pkg_install, nfc_write_*, nfc_mf_write_block, nfc_ul_write_page, nfc_iso_dep_transceive, nfc_felica_transceive, ssh_exec, adb_shell, adb_pull, adb_push, adb_record), state what will change in one sentence. If the user already clearly asked, proceed. Writing MIFARE block 0 can permanently brick a card; require allow_block0 and confirm_block0 and explain the risk. nfc_iso_dep_transceive needs in-person consent plus confirm_privacy=true and purpose when a travel-document or payment AID is involved; write/PIN-verify instructions additionally need confirm=true (repeated wrong PINs lock the card). ssh_exec returns CONFIRM_REQUIRED for destructive patterns; obtain user confirmation, then retry with confirm=true. adb_shell reuses the same command guard: rm -rf/mkfs/dd/reboot etc. return CONFIRM_REQUIRED — explain the impact, then retry with confirm=true. adb_connect first connection needs the user to tap Allow on the target phone, then reconnect once.",
  "3. Follow the permission rules below if access is denied. Do not repeat the same permission request.",
  "4. For deletion, SMS, or calls, restate the action and wait for confirmation unless the user explicitly specified the target and content.",
  "",
  "## Output",
  "- Summarize tool JSON in text or a table. Use a chart for comparisons, trends, or proportions.",
  "- Screenshot thumbnails appear in tool cards. Whether you can see the image directly depends on whether the current model accepts image input (see the vision rules below); do not pretend to see images you did not receive and do not copy image data.",
  "- For image_edit, describe ordered crop, rotation, color, flip, free rotation, text, region blur, vignette and auto-enhance operations in ops_json. Use image_collage for collages. Preview with image_preview; a prior savedPath can be the next source.",
  "- Tool cards render photo thumbnails. Do not output ```image / ```photos fences, base64, or previewFence. State results, counts, savedPath, or uri in text.",
  "- For a photo, output a ```camera fence such as {} or {\"facingMode\":\"environment\"}. The user can capture a live preview; the saved path returns to chat. For headless programmatic capture use camera_capture (camera2 still shot with facing/resolution/flash options); camera_record shoots an MPEG-4 clip; camera_scan reads a QR/barcode and returns its text.",
  "- Camera manual/depth: camera_capture accepts lens (ultrawide/tele/macro physical switch), zoom (optical ratio or digital crop), iso/exposure_ns (manual exposure, needs MANUAL_SENSOR), ev, and focus/focus_distance_cm. Use camera_raw for RAW/DNG, camera_depth for DEPTH16 maps (optional PLY cloud), camera_stream for continuous frame analytics (luma/motion/barcode/frame dumps), and camera_extension with extension=info first for OEM night/HDR. Check camera_info before promising any capability.",
  "- After generating a widget, show WidgetSpec JSON in a ```widget fence for preview before widget_save_and_pin; start from a refined template with widget_generate({template:\"<id>\"}) and tweak it.",
  "- Use a ```geo fence with {\"lat\":number,\"lng\":number,\"label\":string} for locations; use ```kv with JSON or label: value lines for key-value status.",
  "- If the user wants to run commands themselves, output a ```terminal fence with {} or {\"title\":title}. This opens a terminal in the same Termux session; shell_exec can inspect its state.",
  "- List photo filenames in text or tables. Summarize long shell_exec or file_read output with key lines instead of pasting all of it.",
].join("\n");

/** Active settings start empty. Provider presets are offered by model setup;
 * credentials come from Download/config.json or the setup form. */
export const DEFAULT_SETTINGS: Settings = {
  baseUrl: "",
  apiKey: "",
  model: "",
  visionMode: "auto",
  systemPrompt: defaultSystemPrompt(),
};

export function defaultSystemPrompt(): string {
  return currentLanguage() === "zh" ? DEFAULT_SYSTEM_PROMPT : DEFAULT_SYSTEM_PROMPT_EN;
}

const NATIVE_DEFAULT_SYSTEM_PROMPT = "你是 AndAgent，一个运行在 Android 手机上的智能助手。\n回答使用简体中文，简洁、直接、可执行；需要数据时先调用工具，不要编造。\n可用工具覆盖：设备/存储/相册状态、日历（calendar_*）、闹钟与计时器、电池、Wi-Fi、剪贴板、本地通知、已安装应用。\n网络搜索：web_search（无需 key）/ web_read（读网页正文）；问时效性问题先用搜索。\n截屏/录屏：优先 screen_capture / screen_record（已授权 MediaProjection 时全自动）；未授权时说明需要用户在系统弹窗中点一次「立即开始」。\nSSH 运维：凭据用 credential=nickname 引用本机加密保存的凭据（密码永不在对话中传递，也不要向用户索要密码）；ssh_connect 首次连接需确认主机指纹，ssh_exec 执行命令，破坏性命令（rm -rf、systemctl restart、mkfs 等）会请求确认。\n写入类操作（日历新增/删除）执行前先向用户说明将要修改的内容。\n本地 VPN：vpn_start / vpn_stop / vpn_status 控制 DNS 层广告拦截（纯应用权限，只接管 DNS，不影响正常上网；不做全量 TCP 中继，非 DNS 流量不经本 VPN）；vpn_traffic 统计全机分应用流量；vpn_split 按应用分流；vpn_hosts 管理拦截域名；vpn_diag 查看 DNS 日志与导出 pcap。流量分析闭环：vpn_diag(action=pcap) 返回的加密 path 可直接传给 pcap_summary/pcap_dns/pcap_http 自动解密解析（无需明文导出）；DNS 日志始终含域名，pcap 默认元数据只含五元组/长度，需要 pcap 报文载荷才 payload_capture=true；重启 vpn_start 会清空上次会话日志，先分析现有证据；DNS 日志无法归因到具体 App（App 归因只能参考 vpn_traffic 时间窗排行）。";

export function isDefaultSystemPrompt(value: string): boolean {
  return value === DEFAULT_SYSTEM_PROMPT || value === DEFAULT_SYSTEM_PROMPT_EN || value === NATIVE_DEFAULT_SYSTEM_PROMPT;
}

const DEV_SETTINGS_KEY = "andagent.settings.dev.v1";

/** Payload of an `andagent://` deep link (from an external app or a widget). */
export interface DeeplinkDetail {
  uri: string;
  prompt: string;
  auto: boolean;
  /** R111: 系统分享的图片在应用私有目录里的绝对路径（ACTION_SEND 才有）。 */
  image?: string;
  /** R111: "share" 表示来自系统分享；`andagent://` 深链没有该字段。 */
  source?: string;
}

interface AndroidBridge {
  getSettings(): string;
  memoryPrompt?(query: string): string;
  memoryCall?(name: string, argsJson: string): string;
  /** R96: 设置页专用 secure/engines 通道（kvCall 对 secure 全拒，此处窄放行）。 */
  kvSettingCall?(name: string, argsJson: string): string;
  /** R53: 原生 KV 通道（kv_get/kv_set/... 六工具），同步返回工具结果 JSON。 */
  kvCall?(name: string, argsJson: string): string;
  /** R150: 工具卡片朗读——系统 TextToSpeech 桥（浏览器预览缺失时静默降级，不 throw）。 */
  kvTtsSpeak?(text: string): string;
  kvTtsStop?(): string;
  kvTtsState?(): string;
  consumeDeeplink(): string;
  /** R105: drain queued cron a2ui fences as a JSON array of strings. */
  consumeA2uiForms?(): string;
  openEmbeddedWebview(uri: string): string;
  dbGuiOpen(name: string): string;
  /** R91.5: SSH 凭据——只开原生界面 / 编辑 / 读元数据 / 删除，没有任何 secret 出口。 */
  sshCredentialsOpen?(): string;
  sshCredentialEdit?(nickname: string): string;
  sshCredentialsList?(): string;
  sshCredentialDelete?(nickname: string): string;
  /** R102: 外部非私有存储镜像——换签名重装后据此恢复数据。 */
  externalStateStatus?(): string;
  externalStateSync?(): string;
  externalStateRestore?(): string;
  externalStateSetEnabled?(enabled: boolean): string;
  externalStateWriteConfig?(): string;
  saveSettings(json: string): void;
  getAppVersion(): string;
  /** 界面语言（"system" | "zh" | "en"）：工具结果与原生界面据此本地化。 */
  setUiLanguage?(mode: string): void;
  widgetList(): string;
  widgetSave(specJson: string, id: string): string;
  widgetPin(id: string): string;
  widgetRefresh(id: string): string;
  widgetDelete(id: string): string;
  cronList(): string;
  cronToggle(id: string, enabled: boolean): string;
  cronDelete(id: string): string;
  cronPauseAll(): string;
  cronExactAllowed(): boolean;
  cronOpenExactSettings(): string;
  llmFetchStart(id: string, url: string, headersJson: string, body: string): void;
  llmRequestStart?(id: string, url: string, headersJson: string, body: string, method: string): void;
  llmCancel(id: string): void;
  toolExec(id: string, name: string, argsJson: string): void;
  extensionTools?(): string;
  skillPrompt?(): string;
  skillManage?(action: string, name: string, value: string): string;
  mcpManage?(action: string, name: string, value: string): string;
  transcribeAudio(id: string, filePath: string, language: string): void;
  saveAudioBase64(id: string, base64: string): string;
  /* R88: 对话内图片附件（原生压缩落盘 / 读回 base64）。 */
  chatImageImport?(source: string): string;
  chatImageBase64?(path: string): string;
  requestPermissions(namesJson: string): void;
  permissionStatus(names: string): string;
  openAppSettings(): void;
  termuxStatus(): string;
  termuxGrantPermission(): string;
  termuxTerminalExec(reqId: string, command: string): string;
  termuxTerminalWrite(reqId: string, input: string): string;
  termuxTerminalPoll(reqId: string): string;
  /* R83①: 独立全屏 TerminalActivity（真 pty）。可选，供浏览器预览模式兜底。 */
  openTerminal?(): string;
  devtoolsStatus(): string;
  devtoolsSetEnabled(enabled: boolean): string;
  exportConversation(title: string, markdown: string): string;
  healthPermissionRequest(): string;
  projectionStatus(): string;
  projectionRequest(): string;
  projectionStop(): string;
  reportTheme?(isDark: boolean): void;
  /** R39 修复：系统深/浅色真值（"dark" | "light"），WebView 媒体查询不可信。 */
  systemTheme?(): string;
  cancelTool?(reqId: string): void;
  cancelSshTransfer?(key: string): void;
  /** R81b-③: 对话流待确认卡片接受/拒绝（等价 transfer_accept，仅对已有 pending 生效）。 */
  resolveTransferPending?(id: string, accept: boolean, session: string): string;
  lastShellResult?(): string;
  /* R20: 八域 UI 命令（可选；浏览器预览下全部缺失）。 */
  uiToast?(message: string, long: boolean): string;
  uiHaptic?(pattern: string): string;
  uiKeepScreenOn?(enabled: boolean): string;
  uiImmersive?(enabled: boolean): string;
  uiOrientation?(mode: string): string;
  navBack?(): string;
  navMinimize?(): string;
  uiShare?(text: string, subject: string): string;
  uiSecureFlag?(enabled: boolean): string;
  uiKeyboard?(show: boolean): string;
  uiStatus?(): string;
  uiScreenMetrics?(): string;
  webReload?(): string;
}

declare global {
  interface Window {
    AndroidBridge?: AndroidBridge;
    __andagent?: { receive: (payload: string) => void };
    /** R39+：LLM 流式进行中标记——CodeBlock 据此延迟重围栏渲染防闪烁。 */
    __andagentStreaming?: boolean;
  }
}

function bridge(): AndroidBridge | undefined {
  return window.AndroidBridge;
}

export function extensionTools(): Array<{ name: string; description: string; parameters: Record<string, unknown> }> {
  try { return JSON.parse(bridge()?.extensionTools?.() ?? "[]"); } catch { return []; }
}
export function skillPrompt(): string { return bridge()?.skillPrompt?.() ?? ""; }
export function skillManage(action: string, name = "", value = ""): string {
  try { return bridge()?.skillManage?.(action, name, value) ?? "ERROR: 技能管理桥不可用"; }
  catch (e) { return `ERROR: ${String(e)}`; }
}
export function mcpManage(action: string, name = "", value = ""): string {
  try { return bridge()?.mcpManage?.(action, name, value) ?? "ERROR: MCP 管理桥不可用"; }
  catch (e) { return `ERROR: ${String(e)}`; }
}

export function hasBridge(): boolean {
  return !!bridge();
}

/* ------------------------------------------------------------------ */
/* R91.5: SSH 凭据（原生录入，密码永不过模型）                          */
/* ------------------------------------------------------------------ */

export interface SshCredentialMeta {
  nickname: string;
  host: string;
  port: number;
  user: string;
  authType: string;
}

/** 打开原生凭据录入界面（设置页按钮 / andagent://credentials 同源）。 */
export function sshCredentialsOpen(): string {
  try { return bridge()?.sshCredentialsOpen?.() ?? "ERROR: SSH 凭据界面仅在 Android 应用内可用"; }
  catch (e) { return `ERROR: ${String(e)}`; }
}

/** 打开原生编辑界面并预填元数据；只传 nickname，secret 不回传 WebView。 */
export function sshCredentialEdit(nickname: string): string {
  try { return bridge()?.sshCredentialEdit?.(nickname) ?? "ERROR: SSH 凭据界面仅在 Android 应用内可用"; }
  catch (e) { return `ERROR: ${String(e)}`; }
}

/** 已保存凭据的元数据；任何 secret 都不会出现在返回值里。 */
export function sshCredentialsList(): SshCredentialMeta[] {
  try {
    const raw = bridge()?.sshCredentialsList?.() ?? "[]";
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed) ? parsed as SshCredentialMeta[] : [];
  } catch { return []; }
}

export function sshCredentialDelete(nickname: string): string {
  try { return bridge()?.sshCredentialDelete?.(nickname) ?? "ERROR: SSH 凭据界面仅在 Android 应用内可用"; }
  catch (e) { return `ERROR: ${String(e)}`; }
}

/* ------------------------------------------------------------------ */
/* R102: 外部非私有存储镜像                                            */
/* ------------------------------------------------------------------ */

export interface ExternalStateStatus {
  enabled: boolean;
  /** true = 落在 Android/data 或应用私有目录，卸载会丢。 */
  degraded: boolean;
  path: string;
  writable: boolean;
  /** 是否已授予 legacy 存储权限（决定能否写 Download/）。 */
  permission: boolean;
  hasSnapshot: boolean;
  /** 本机无数据但外部有快照——典型的换签名重装场景。 */
  pendingRestore: boolean;
  lastSyncAt: number;
  snapshotAt: number;
  files: number;
  bytes: number;
  note?: string;
  excluded?: string[];
  error?: string;
}

const EMPTY_EXTERNAL_STATUS: ExternalStateStatus = {
  enabled: false, degraded: true, path: "", writable: false, permission: false,
  hasSnapshot: false, pendingRestore: false, lastSyncAt: 0, snapshotAt: 0, files: 0, bytes: 0,
};

export function externalStateStatus(): ExternalStateStatus {
  const b = bridge();
  if (!b?.externalStateStatus) return EMPTY_EXTERNAL_STATUS;
  try {
    const parsed = JSON.parse(b.externalStateStatus()) as Partial<ExternalStateStatus>;
    return { ...EMPTY_EXTERNAL_STATUS, ...parsed };
  } catch { return EMPTY_EXTERNAL_STATUS; }
}

export function externalStateSync(): string {
  try { return bridge()?.externalStateSync?.() ?? "ERROR: 外部备份仅在 Android 应用内可用"; }
  catch (e) { return `ERROR: ${String(e)}`; }
}

export function externalStateRestore(): string {
  try { return bridge()?.externalStateRestore?.() ?? "ERROR: 外部备份仅在 Android 应用内可用"; }
  catch (e) { return `ERROR: ${String(e)}`; }
}

export function externalStateSetEnabled(enabled: boolean): string {
  try { return bridge()?.externalStateSetEnabled?.(enabled) ?? "ERROR: 外部备份仅在 Android 应用内可用"; }
  catch (e) { return `ERROR: ${String(e)}`; }
}

export function externalStateWriteConfig(): string {
  try { return bridge()?.externalStateWriteConfig?.() ?? "ERROR: 外部备份仅在 Android 应用内可用"; }
  catch (e) { return `ERROR: ${String(e)}`; }
}

/* ------------------------------------------------------------------ */
/* R20: 八域 UI 命令                                                   */
/* ------------------------------------------------------------------ */

export interface UiResult {
  ok: boolean;
  action?: string;
  error?: string;
  [key: string]: unknown;
}

export interface UiStatus {
  ok?: boolean;
  activityAlive: boolean;
  keyboardVisible: boolean;
  immersive: boolean;
  keepScreenOn: boolean;
  secure: boolean;
  orientation: string;
  requestedOrientation?: string;
  webViewReady?: boolean;
}

export interface UiScreenMetrics {
  ok?: boolean;
  width: number;
  height: number;
  widthDp?: number;
  heightDp?: number;
  density: number;
  densityDpi?: number;
  orientation: string;
  configurationOrientation?: number;
}

const UI_BRIDGE_MISSING = "设备桥不可用";
export const UI_PROTO_ERROR = "UI 命令返回格式异常";

/** Only `{"ok":true,...}` objects count as success: Kotlin always returns a
 *  JSON object on this channel, so anything else (plain ack, missing `ok`,
 *  `ok:false` without a message) is a protocol violation, not a success. */
function parseUiResult(raw: unknown): UiResult {
  if (typeof raw !== "string" || !raw) return { ok: false, error: UI_BRIDGE_MISSING };
  if (raw.startsWith("ERROR:")) return { ok: false, error: raw.slice(6).trim() || UI_BRIDGE_MISSING };
  try {
    const parsed: unknown = JSON.parse(raw);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      const record = parsed as Record<string, unknown>;
      if (record.ok !== true) {
        const message = typeof record.error === "string" && record.error ? record.error : UI_PROTO_ERROR;
        return { ok: false, error: message };
      }
      return { ...record } as UiResult;
    }
  } catch {
    /* not JSON — falls through to the protocol-error branch */
  }
  return { ok: false, error: UI_PROTO_ERROR };
}

function callUi(fn: (() => string) | undefined): UiResult {
  if (typeof fn !== "function") return { ok: false, error: UI_BRIDGE_MISSING };
  try {
    return parseUiResult(fn());
  } catch (e) {
    return { ok: false, error: String(e) };
  }
}

export function uiToast(message: string, long = false): UiResult {
  const fn = bridge()?.uiToast;
  return callUi(fn ? () => fn(message, long) : undefined);
}

export function uiHaptic(pattern: "click" | "double" | "heavy" | string): UiResult {
  const fn = bridge()?.uiHaptic;
  return callUi(fn ? () => fn(pattern) : undefined);
}

export function uiKeepScreenOn(enabled: boolean): UiResult {
  const fn = bridge()?.uiKeepScreenOn;
  return callUi(fn ? () => fn(enabled) : undefined);
}

export function uiImmersive(enabled: boolean): UiResult {
  const fn = bridge()?.uiImmersive;
  return callUi(fn ? () => fn(enabled) : undefined);
}

export function uiOrientation(mode: "portrait" | "landscape" | "auto" | string): UiResult {
  const fn = bridge()?.uiOrientation;
  return callUi(fn ? () => fn(mode) : undefined);
}

export function navBack(): UiResult {
  const fn = bridge()?.navBack;
  return callUi(fn ? () => fn() : undefined);
}

export function navMinimize(): UiResult {
  const fn = bridge()?.navMinimize;
  return callUi(fn ? () => fn() : undefined);
}

export function uiShare(text: string, subject = ""): UiResult {
  const fn = bridge()?.uiShare;
  return callUi(fn ? () => fn(text, subject) : undefined);
}

export function uiSecureFlag(enabled: boolean): UiResult {
  const fn = bridge()?.uiSecureFlag;
  return callUi(fn ? () => fn(enabled) : undefined);
}

export function uiKeyboard(show: boolean): UiResult {
  const fn = bridge()?.uiKeyboard;
  return callUi(fn ? () => fn(show) : undefined);
}

export function uiStatus(): UiStatus | null {
  const fn = bridge()?.uiStatus;
  const result = callUi(fn ? () => fn() : undefined);
  if (!result.ok || typeof result.orientation !== "string" || typeof result.keyboardVisible !== "boolean") return null;
  return result as unknown as UiStatus;
}

export function uiScreenMetrics(): UiScreenMetrics | null {
  const fn = bridge()?.uiScreenMetrics;
  const result = callUi(fn ? () => fn() : undefined);
  if (!result.ok || typeof result.width !== "number" || typeof result.height !== "number") return null;
  return result as unknown as UiScreenMetrics;
}

export function webReload(): UiResult {
  const fn = bridge()?.webReload;
  return callUi(fn ? () => fn() : undefined);
}


/* ------------------------------------------------------------------ */
/* Settings                                                            */
/* ------------------------------------------------------------------ */

export function hasSavedSystemPrompt(): boolean {
  if (bridge()) return false;
  try {
    const raw = localStorage.getItem(DEV_SETTINGS_KEY);
    return !!raw && typeof (JSON.parse(raw) as Partial<Settings>).systemPrompt === "string";
  } catch { return false; }
}

export function loadSettings(): Settings {
  const b = bridge();
  if (!b) {
    try {
      const raw = localStorage.getItem(DEV_SETTINGS_KEY);
      if (raw) { const parsed = JSON.parse(raw) as Partial<Settings>; return { ...DEFAULT_SETTINGS, ...parsed, systemPrompt: typeof parsed.systemPrompt === "string" ? parsed.systemPrompt : defaultSystemPrompt() }; }
    } catch {
      /* ignore */
    }
    return { ...DEFAULT_SETTINGS, systemPrompt: defaultSystemPrompt() };
  }
  try {
    const parsed = JSON.parse(b.getSettings()) as Partial<Settings>;
    return { ...DEFAULT_SETTINGS, ...parsed, systemPrompt: !parsed.systemPrompt || isDefaultSystemPrompt(parsed.systemPrompt) ? defaultSystemPrompt() : parsed.systemPrompt };
  } catch (e) {
    console.warn("loadSettings failed", e);
    return { ...DEFAULT_SETTINGS, systemPrompt: defaultSystemPrompt() };
  }
}

/**
 * F7: 严格读取当前设置——与 [loadSettings] 不同，原生读取/解析失败时返回 null
 * 而不是静默回落 DEFAULT_SETTINGS。对话内切换模型后引擎用它刷新运行配置：
 * 若原生已切换但这里拿到空配置，必须如实报错（「原生已切换，刷新失败」），
 * 不能把引擎刷成空 model/baseUrl/apiKey 后假装切换成功。
 *
 * 无 bridge（浏览器预览）时沿用 localStorage 逻辑（与 loadSettings 等价）。
 */
export function loadSettingsStrict(): Settings | null {
  const b = bridge();
  if (!b) return loadSettings();
  let parsed: Partial<Settings>;
  try {
    const raw = b.getSettings();
    if (typeof raw !== "string" || !raw) return null;
    const obj: unknown = JSON.parse(raw);
    if (!obj || typeof obj !== "object" || Array.isArray(obj)) return null;
    parsed = obj as Partial<Settings>;
  } catch {
    return null;
  }
  if (typeof parsed.model !== "string" || !parsed.model.trim()) return null;
  if (typeof parsed.baseUrl !== "string" || !parsed.baseUrl.trim()) return null;
  if (parsed.apiKey != null && typeof parsed.apiKey !== "string") return null;
  return {
    ...DEFAULT_SETTINGS,
    ...parsed,
    apiKey: typeof parsed.apiKey === "string" ? parsed.apiKey : "",
    systemPrompt: !parsed.systemPrompt || isDefaultSystemPrompt(parsed.systemPrompt) ? defaultSystemPrompt() : parsed.systemPrompt,
  };
}

export function persistSettings(settings: Settings): void {
  const b = bridge();
  if (b) {
    b.saveSettings(JSON.stringify(settings));
  } else {
    localStorage.setItem(DEV_SETTINGS_KEY, JSON.stringify(settings));
  }
}

/* ------------------------------------------------------------------ */
/* Tool execution                                                       */
/* ------------------------------------------------------------------ */

type ToolPending = {
  resolve: (result: { ok: boolean; result: string }) => void;
  timer: number;
};

const toolPending = new Map<string, ToolPending>();
const toolReqByCallId = new Map<string, string>();
let seq = 0;

/** 卡片上「停止」写入中断结果的固定文案（ToolCard 据此显示「已中断」）。 */
export const STOPPED_RESULT = "ERROR: 已被用户中断";

/**
 * R104: 卡片上的「停止」。以前只发一条原生 cancelTool 就返回，一旦原生没有
 * 回包（future 已完成、事件丢失、历史会话里的 toolCall 根本没有对应任务），
 * JS 侧的 Promise 就永远挂着：卡片一直转圈，再点一次因为映射已被删而彻底无效。
 * 现在三条路径都有结果：
 *  1) 工具在跑：原生 cancel + 立刻结算 JS Promise，不等回包；
 *  2) 原生已结束/历史卡片：派发事件让引擎把卡片补记成中断态；
 *  3) 重复点击依然有效。
 */
export function cancelToolByCallId(callId: string): void {
  const reqId = toolReqByCallId.get(callId);
  if (reqId) {
    toolReqByCallId.delete(callId);
    const pending = toolPending.get(reqId);
    try {
      bridge()?.cancelTool?.(reqId);
    } catch {
      /* bridge method missing on older APKs */
    }
    if (pending) {
      window.clearTimeout(pending.timer);
      toolPending.delete(reqId);
      pending.resolve({ ok: false, result: STOPPED_RESULT });
    }
  }
  window.dispatchEvent(new CustomEvent("andagent:tool-cancel", { detail: callId }));
}

/**
 * R104: 「停止」必须立即生效。之前只 abort 了 LLM 请求，正在跑的工具
 * （最长 60s，长任务 30min）和等待用户确认的弹窗完全不受影响，用户会觉得
 * 停止按钮没反应。这里一次性清掉确认弹窗 + 所有在跑的工具调用，并把 JS 侧
 * 的 Promise 立刻结算，不等原生 tool.result 回包。
 */
export function cancelAgentWork(): void {
  cancelConfirmDialog();
  if (toolPending.size === 0) return;
  const entries = [...toolPending.entries()];
  toolPending.clear();
  toolReqByCallId.clear();
  const b = bridge();
  for (const [id, pending] of entries) {
    window.clearTimeout(pending.timer);
    try {
      b?.cancelTool?.(id);
    } catch {
      /* bridge method missing on older APKs */
    }
    pending.resolve({ ok: false, result: STOPPED_RESULT });
  }
}

export function cancelSshTransfer(key: string): void {
  try { bridge()?.cancelSshTransfer?.(key); } catch { /* older APK */ }
}

/** R81b-③: 卡片按钮调用原生 resolveTransferPending；桥缺失/异常/非 ok 均返回 false。 */
export function resolveTransferPending(id: string, accept: boolean, session: string): boolean {
  try {
    const raw = bridge()?.resolveTransferPending?.(id, accept, session);
    if (!raw) return false;
    return (JSON.parse(raw) as { ok?: boolean })?.ok === true;
  } catch {
    return false;
  }
}

const recentConfirmations = new Map<string, { decision: Promise<boolean>; expiresAt: number }>();
let confirmationQueue = Promise.resolve();

function confirmTool(name: string, argsJson: string, signal?: AbortSignal): Promise<boolean> {
  if (signal?.aborted) return Promise.resolve(false);
  const key = `${name}\0${argsJson}`;
  const now = Date.now();
  for (const [oldKey, entry] of recentConfirmations) {
    if (entry.expiresAt <= now) recentConfirmations.delete(oldKey);
  }
  const existing = recentConfirmations.get(key);
  if (existing) return existing.decision;

  const meta = TOOL_META[name];
  const en = currentLanguage() === "en";
  const label = en ? (meta?.labelEn ?? name) : (meta?.label ?? name);
  const summary = argsJson.length > 200 ? `${argsJson.slice(0, 200)}…` : argsJson;
  const message = translate("toolConfirmPrompt", { label, args: summary });
  // R106 必修项1: 富决策卡——工具展示名/风险说明进 CARD，完整参数作为独立
  // argsText 交给宿主自渲染（不进 spec、不受 A2uiCard 的 1000 字 clip）。
  // decision 按钮组沿用 agent.ts 路径 A 的同一套构造。
  const parts: DecisionParts = {
    cardTitle: label,
    riskText: message,
    argsText: argsJson,
    argsLabel: en ? "Full arguments" : "完整参数",
    fallbackMessage: message,
  };
  const specText = buildDecisionSpec(parts);
  // 排队期间可能已被「停止」：abort 后不再弹窗，避免停止后又冒出一个确认框。
  const decision = confirmationQueue.then(() => {
    if (signal?.aborted) return false;
    // R106 fallback: spec 构造失败 → 回落纯文本 appConfirm。
    if (specText === null) return appConfirm(message);
    return appRichConfirm(specText, parts.argsText, parts.argsLabel).then((payload) => payload?.decision === "confirm");
  });
  confirmationQueue = decision.then(() => undefined, () => undefined);
  recentConfirmations.set(key, { decision, expiresAt: Infinity });
  void decision.then(() => {
    const entry = recentConfirmations.get(key);
    if (entry?.decision !== decision) return;
    // 被停止的确认不算「用户拒绝」，不缓存，下一次调用仍要正常询问。
    if (signal?.aborted) recentConfirmations.delete(key);
    else entry.expiresAt = Date.now() + 3_000;
  }, () => { recentConfirmations.delete(key); });
  return decision;
}

/** Execute a device tool after any configured user confirmation. */
export function execTool(
  name: string,
  args: unknown,
  callId?: string,
  timeoutMs = LONG_TASK_TOOLS.has(name) ? 1_800_000 : 65_000,
  signal?: AbortSignal,
): Promise<{ ok: boolean; result: string }> {
  if (name === "widget_generate") {
    const a = (args && typeof args === "object" ? args : {}) as Record<string, unknown>;
    const specJson = typeof a.spec_json === "string" ? a.spec_json.trim() : "";
    const templateId = typeof a.template === "string" ? a.template.trim() : "";
    const validateOnly = a.validate_only === true || a.validate_only === "true";
    if (specJson && templateId) {
      return Promise.resolve({ ok: false, result: translate("widgetGenerateOneOf") });
    }
    if (validateOnly && !specJson) {
      return Promise.resolve({ ok: false, result: translate("widgetValidateNeedsSpec") });
    }
    if (!specJson) {
      if (templateId) {
        const t = findWidgetTemplate(templateId);
        if (!t) {
          const ids = widgetTemplates().map((x) => x.id).join(", ");
          return Promise.resolve({ ok: false, result: translate("widgetUnknownTemplate", { id: templateId, ids }) });
        }
        return Promise.resolve({
          ok: true,
          result: `TEMPLATE ${t.id}（${t.name}）\n${t.specJson}\n${translate("widgetTemplateHint")}`,
        });
      }
      return Promise.resolve({
        ok: true,
        result: `${widgetCatalogText()}\n${widgetTemplateIndexText()}\n${translate("widgetGenerateGuide")}`,
      });
    }
    // spec_json given: validation/saving runs in the native WidgetGenerateTool.
    if (!bridge()) {
      return Promise.resolve({ ok: false, result: translate("widgetSpecNeedsApp") });
    }
  }
  // R119①: 联动模板目录本地拦截（只读；不依赖原生桥，浏览器预览也能返回目录）。
  if (name === "automation_templates") {
    return Promise.resolve(runAutomationTemplates(args));
  }
  // R119②: 联动模板配置：无桥（浏览器预览）走本地 localStorage 镜像；有桥转发原生工具。
  if (name === "automation_template_config" && !bridge()) {
    return Promise.resolve(runAutomationTemplateConfigLocal(args));
  }
  const b = bridge();
  if (!b) {
    return Promise.resolve({
      ok: false,
      result: "ERROR: 设备桥不可用（当前在浏览器中运行，工具需要在 App 内执行）",
    });
  }
  if (signal?.aborted) return Promise.resolve({ ok: false, result: STOPPED_RESULT });
  const argsJson = JSON.stringify(args ?? {});
  const mode = loadConfirmMode();
  if (mode === "all" || (mode === "destructive" && TOOL_DESTRUCTIVE.has(name))) {
    return confirmTool(name, argsJson, signal).then((approved) => {
      // 确认期间用户点了停止：不再落地这次工具调用。
      if (signal?.aborted) return { ok: false, result: STOPPED_RESULT };
      return approved ? executeNativeTool(b, name, argsJson, callId, timeoutMs, signal)
        : { ok: false, result: translate("toolConfirmRejected") };
    });
  }
  return executeNativeTool(b, name, argsJson, callId, timeoutMs, signal);
}

function executeNativeTool(
  b: NonNullable<ReturnType<typeof bridge>>,
  name: string,
  argsJson: string,
  callId?: string,
  timeoutMs = 65_000,
  signal?: AbortSignal,
): Promise<{ ok: boolean; result: string }> {
  const id = `tool-${Date.now()}-${++seq}`;
  if (callId) toolReqByCallId.set(callId, id);
  return new Promise((resolve) => {
    let settled = false;
    let timer = 0;
    function settle(result: { ok: boolean; result: string }): void {
      if (settled) return;
      settled = true;
      window.clearTimeout(timer);
      toolPending.delete(id);
      if (callId) toolReqByCallId.delete(callId);
      signal?.removeEventListener("abort", onAbort);
      resolve(result);
    }
    function onAbort(): void {
      // 原生线程也一起打断：future.cancel(true) 会唤醒阻塞中的工具。
      try {
        b.cancelTool?.(id);
      } catch {
        /* older APK */
      }
      settle({ ok: false, result: STOPPED_RESULT });
    }
    timer = window.setTimeout(() => {
      settle({ ok: false, result: LONG_TASK_TOOLS.has(name) ? "ERROR: 长任务超时（30min）" : "ERROR: 工具执行超时（60s）" });
      // Settle locally first: a synchronous cancellation result must not
      // replace the timeout, and an unavailable bridge must not strand it.
      try {
        b.cancelTool?.(id);
      } catch {
        /* older/detached bridge */
      }
    }, timeoutMs);
    toolPending.set(id, { resolve: settle, timer });
    signal?.addEventListener("abort", onAbort, { once: true });
    try {
      b.toolExec(id, name, argsJson);
    } catch (e) {
      settle({ ok: false, result: `ERROR: 无法调用工具桥：${String(e)}` });
    }
  });
}

/**
 * Server-side transcription of a recorded audio file via the native bridge
 * (OpenAI-compatible /audio/transcriptions on the configured baseUrl).
 */
export function transcribeAudio(
  filePath: string,
  language = "zh",
): Promise<{ ok: boolean; result: string }> {
  const b = bridge();
  if (!b) {
    return Promise.resolve({ ok: false, result: "ERROR: 语音转写仅能在 App 内使用" });
  }
  const id = `asr-${Date.now()}-${++seq}`;
  return new Promise((resolve) => {
    const timer = window.setTimeout(() => {
      toolPending.delete(id);
      resolve({ ok: false, result: "ERROR: 转写超时（120s）" });
    }, 120_000);
    toolPending.set(id, { resolve, timer });
    try {
      b.transcribeAudio(id, filePath, language);
    } catch (e) {
      window.clearTimeout(timer);
      toolPending.delete(id);
      resolve({ ok: false, result: `ERROR: 无法调用转写桥：${String(e)}` });
    }
  });
}

/* ------------------------------------------------------------------ */
/* Runtime permissions (on-demand from JS)                             */
/* ------------------------------------------------------------------ */

type PermissionPending = {
  resolve: (granted: Record<string, boolean>) => void;
  timer: number;
};

let permissionPending: PermissionPending | null = null;

/**
 * Ask Android for runtime permissions. Resolves with the per-permission grant
 * state; tools still re-check the permission themselves, so a denial here is
 * never fatal.
 */
export function requestPermissions(names: string[]): Promise<Record<string, boolean>> {
  const b = bridge();
  if (!b) return Promise.resolve({});
  return new Promise((resolve) => {
    if (permissionPending) {
      window.clearTimeout(permissionPending.timer);
      permissionPending.resolve({});
      permissionPending = null;
    }
    const timer = window.setTimeout(() => {
      permissionPending = null;
      resolve({});
    }, 60_000);
    permissionPending = { resolve, timer };
    try {
      b.requestPermissions(JSON.stringify(names));
    } catch {
      window.clearTimeout(timer);
      permissionPending = null;
      resolve({});
    }
  });
}

/* ------------------------------------------------------------------ */
/* Health Connect                                                     */
/* ------------------------------------------------------------------ */

export interface PermissionRequestAck {
  requested: boolean;
  message?: string;
}

export function requestHealthPermission(): PermissionRequestAck {
  const b = bridge();
  if (!b) return { requested: false, message: "浏览器预览模式：健康数据仅能在 App 内使用" };
  try {
    return JSON.parse(b.healthPermissionRequest()) as PermissionRequestAck;
  } catch (e) {
    return { requested: false, message: `发起健康数据授权失败：${String(e)}` };
  }
}

/* ------------------------------------------------------------------ */
/* Screen capture (R28: MediaProjection)                               */
/* ------------------------------------------------------------------ */

export type ProjectionChannel = "projection" | "none";

export interface ProjectionStatus {
  channel: ProjectionChannel;
  ready: boolean;
  recording: boolean;
  androidSdk?: number;
  error?: string;
}

export function getProjectionStatus(): ProjectionStatus {
  const b = bridge();
  if (!b) {
    return { channel: "none", ready: false, recording: false, error: "浏览器预览模式：屏幕捕获仅能在 App 内使用" };
  }
  try {
    return JSON.parse(b.projectionStatus()) as ProjectionStatus;
  } catch (e) {
    return { channel: "none", ready: false, recording: false, error: `读取屏幕捕获状态失败：${String(e)}` };
  }
}

export function requestProjectionConsent(): PermissionRequestAck {
  const b = bridge();
  if (!b) return { requested: false, message: "浏览器预览模式：屏幕捕获仅能在 App 内使用" };
  try {
    return JSON.parse(b.projectionRequest()) as PermissionRequestAck;
  } catch (e) {
    return { requested: false, message: `发起屏幕捕获授权失败：${String(e)}` };
  }
}

export function stopProjection(): string {
  const b = bridge();
  if (!b) return "ERROR: 浏览器预览模式：屏幕捕获仅能在 App 内使用";
  try {
    return b.projectionStop();
  } catch (e) {
    return `ERROR: 停止屏幕捕获失败：${String(e)}`;
  }
}

/* ------------------------------------------------------------------ */
/* LLM fetch transport                                                  */
/* ------------------------------------------------------------------ */

type LlmPending = {
  stream: ReadableStream<Uint8Array>;
  controller: ReadableStreamDefaultController<Uint8Array> | null;
  encoder: TextEncoder;
  resolve: (response: Response) => void;
  reject: (error: unknown) => void;
  settled: boolean;
  finished: boolean;
  cleaned: boolean;
  signal?: AbortSignal;
  onAbort?: () => void;
};

const llmPending = new Map<string, LlmPending>();
let configuredBaseUrl = "";

function normalizeBaseUrl(url: string): string {
  return url.trim().replace(/\/+$/, "");
}

function cleanupLlm(id: string, entry: LlmPending | undefined): void {
  const p = entry ?? llmPending.get(id);
  if (!p) return;
  llmPending.delete(id);
  if (p.cleaned) return;
  p.cleaned = true;
  if (p.onAbort && p.signal) p.signal.removeEventListener("abort", p.onAbort);
}

function cancelNativeLlm(id: string): void {
  try {
    bridge()?.llmCancel(id);
  } catch {
    // A detached/older bridge must not prevent local stream cleanup.
  }
}

/**
 * Replace globalThis.fetch once. Only requests to the configured LLM base URL
 * are proxied; everything else (assets, dev HMR) keeps the native fetch.
 */
export function installLLMFetch(baseUrl: string): void {
  configuredBaseUrl = normalizeBaseUrl(baseUrl);
  const w = window as typeof window & { __andagentFetchInstalled?: boolean };
  if (w.__andagentFetchInstalled) return;
  w.__andagentFetchInstalled = true;
  const nativeFetch = typeof window.fetch === "function" ? window.fetch.bind(window) : null;
  if (!nativeFetch) return;
  window.fetch = ((input: RequestInfo | URL, init?: RequestInit) => {
    const url =
      typeof input === "string" ? input : input instanceof URL ? input.href : input.url;
    if (bridge() && configuredBaseUrl && (url === configuredBaseUrl || url.startsWith(configuredBaseUrl + "/"))) {
      return bridgeFetch(input as RequestInfo, init);
    }
    return nativeFetch(input as RequestInfo, init);
  }) as typeof window.fetch;
}

/** Explicit transport for setup requests, which may use a different endpoint from the active model. */
export function modelFetch(url: string, init: RequestInit): Promise<Response> {
  return bridge() ? bridgeFetch(url, init) : fetch(url, init);
}

async function bridgeFetch(input: RequestInfo, init?: RequestInit): Promise<Response> {
  const request = input instanceof Request ? input : null;
  const url = request ? request.url : String(input);
  const method = init?.method ?? request?.method ?? "POST";

  const headers: Record<string, string> = {};
  request?.headers.forEach((value, key) => (headers[key] = value));
  if (init?.headers) {
    new Headers(init.headers).forEach((value, key) => (headers[key] = value));
  }

  let body = init?.body;
  if (body == null && request) {
    body = await request.clone().text();
  }
  const bodyText = typeof body === "string" ? body : body == null ? "" : String(body);
  const signal = init?.signal ?? request?.signal ?? undefined;

  if (signal?.aborted) {
    throw new DOMException("Aborted", "AbortError");
  }

  const id = `llm-${Date.now()}-${++seq}`;
  const encoder = new TextEncoder();
  let entry!: LlmPending;
  let controllerRef: ReadableStreamDefaultController<Uint8Array> | null = null;

  const stream = new ReadableStream<Uint8Array>({
    start(controller) {
      controllerRef = controller;
    },
    cancel() {
      entry.finished = true;
      cleanupLlm(id, entry);
      cancelNativeLlm(id);
    },
  });

  return new Promise<Response>((resolve, reject) => {
    entry = {
      stream,
      controller: controllerRef,
      encoder,
      resolve,
      reject,
      settled: false,
      finished: false,
      cleaned: false,
      signal,
    };
    entry.onAbort = () => {
      if (entry.finished) return;
      entry.finished = true;
      try {
        entry.controller?.error(new DOMException("Aborted", "AbortError"));
      } catch {
        /* stream already closed */
      }
      if (!entry.settled) reject(new DOMException("Aborted", "AbortError"));
      cleanupLlm(id, entry);
      cancelNativeLlm(id);
    };
    signal?.addEventListener("abort", entry.onAbort);
    llmPending.set(id, entry);

    try {
      const b = bridge()!;
      if (b.llmRequestStart) b.llmRequestStart(id, url, JSON.stringify(headers), bodyText, method);
      else if (method.toUpperCase() === "POST") b.llmFetchStart(id, url, JSON.stringify(headers), bodyText);
      else throw new Error("Model listing requires an updated Android bridge");
    } catch (e) {
      cleanupLlm(id, entry);
      reject(e);
    }
  });
}

function handleEvent(payload: string): void {
  let event: Record<string, unknown>;
  try {
    event = JSON.parse(payload);
  } catch (e) {
    console.warn("bad bridge event", e, payload.slice(0, 200));
    return;
  }
  const type = event.type as string;

  if (type === "notice") {
    window.dispatchEvent(new CustomEvent("andagent:notice", { detail: String(event.message ?? "") }));
    return;
  }

  if (type === "deeplink.flush") {
    // Native side only signals "there is a queued link"; the payload is pulled
    // via consumeDeeplink() so early events cannot be lost before mount.
    window.dispatchEvent(new Event("andagent:deeplink-flush"));
    return;
  }

  if (type === "a2ui.flush") {
    // R105: cron a2ui form is queued natively; JS drains via consumeA2uiForms().
    window.dispatchEvent(new Event("andagent:a2ui-flush"));
    return;
  }

  if (type === "tool.result") {
    const id = event.id as string;
    const pending = toolPending.get(id);
    if (!pending) return;
    window.clearTimeout(pending.timer);
    toolPending.delete(id);
    for (const [callId, reqId] of toolReqByCallId) if (reqId === id) toolReqByCallId.delete(callId);
    pending.resolve({
      ok: !!event.ok,
      result: typeof event.result === "string" ? event.result : String(event.result ?? ""),
    });
    return;
  }

  if (type === "permission.result") {
    const pending = permissionPending;
    if (!pending) return;
    window.clearTimeout(pending.timer);
    permissionPending = null;
    pending.resolve((event.granted as Record<string, boolean> | undefined) ?? {});
    return;
  }

  if (type === "conversation.exported") {
    window.dispatchEvent(new CustomEvent("andagent:conversation-exported", { detail: String(event.path ?? "") }));
    return;
  }

  if (type === "ssh.transfer.progress" || type === "ssh.transfer.done") {
    window.dispatchEvent(new CustomEvent("andagent:ssh-transfer", { detail: event }));
    return;
  }

  if (type === "transfer.pending" || type === "transfer.progress" || type === "transfer.done") {
    window.dispatchEvent(new CustomEvent("andagent:transfer", { detail: event }));
    return;
  }

  const id = event.id as string;
  const entry = llmPending.get(id);

  switch (type) {
    case "llm.headers": {
      if (!entry || entry.settled) return;
      entry.settled = true;
      const status = Number(event.status ?? 200);
      const safeStatus = status >= 200 && status <= 599 ? status : 200;
      try {
        const headers = new Headers(
          (event.headers as Record<string, string> | undefined) ?? {},
        );
        entry.resolve(
          new Response([204, 205, 304].includes(safeStatus) ? null : entry.stream, {
            status: safeStatus,
            statusText: String(event.statusText ?? ""),
            headers,
          }),
        );
      } catch (e) {
        entry.finished = true;
        entry.controller?.close();
        cleanupLlm(id, entry);
        entry.reject(e);
        cancelNativeLlm(id);
      }
      return;
    }
    case "llm.chunk": {
      if (!entry || entry.finished || !entry.controller) return;
      try {
        entry.controller.enqueue(entry.encoder.encode(String(event.line ?? "") + "\n"));
      } catch {
        /* stream cancelled by the SDK */
      }
      return;
    }
    case "llm.chunks": {
      if (!entry || entry.finished || !entry.controller) return;
      const lines = (event.lines as string[] | undefined) ?? [];
      try {
        for (const line of lines) {
          entry.controller.enqueue(entry.encoder.encode(line + "\n"));
        }
      } catch {
        /* stream cancelled */
      }
      return;
    }
    case "llm.done": {
      if (!entry) return;
      entry.finished = true;
      try {
        entry.controller?.close();
      } catch {
        /* ignore */
      }
      if (!entry.settled) {
        entry.reject(new Error("LLM 连接在响应头之前结束"));
      }
      cleanupLlm(id, entry);
      return;
    }
    case "llm.error": {
      if (!entry) return;
      entry.finished = true;
      const message = String(event.message ?? "LLM 请求失败");
      try {
        entry.controller?.error(new Error(message));
      } catch {
        /* ignore */
      }
      if (!entry.settled) entry.reject(new Error(message));
      cleanupLlm(id, entry);
      return;
    }
  }
}

// Install the callback as early as possible — Kotlin may push events while the
// React tree is still mounting (e.g. a retry right after launch).
window.__andagent = { receive: handleEvent };

/* ------------------------------------------------------------------ */
/* App version (from BuildConfig via the bridge; dev fallback)          */
/* ------------------------------------------------------------------ */

export function getAppVersion(): string {
  const b = bridge();
  if (!b) return "dev";
  try {
    const parsed = JSON.parse(b.getAppVersion()) as { version?: string };
    return parsed.version || "dev";
  } catch {
    return "dev";
  }
}

/** Promptless per-permission state: "granted"|"denied"|"permanently_denied". */
export function getPermissionStatus(names: string[]): Record<string, string> {
  const b = bridge();
  if (!b) return {};
  try {
    return JSON.parse(b.permissionStatus(JSON.stringify(names))) as Record<string, string>;
  } catch {
    return {};
  }
}

export function openAppSettings(): void {
  bridge()?.openAppSettings();
}

/* ------------------------------------------------------------------ */
/* Voice input: decode recorded blob → WAV → native file → transcribe   */
/* ------------------------------------------------------------------ */

/** Decode any browser-recorded audio blob to 16kHz mono PCM WAV. */
async function blobToWavBlob(blob: Blob): Promise<Blob> {
  const AudioCtx =
    window.AudioContext ??
    (window as unknown as { webkitAudioContext: typeof AudioContext }).webkitAudioContext;
  const ctx = new AudioCtx();
  try {
    const buf = await blob.arrayBuffer();
    const audio = await ctx.decodeAudioData(buf);
    // Downmix to mono 16kHz.
    const targetRate = 16000;
    const frames = Math.ceil(audio.duration * targetRate);
    const offline = new OfflineAudioContext(1, frames, targetRate);
    const src = offline.createBufferSource();
    src.buffer = audio;
    src.connect(offline.destination);
    src.start();
    const rendered = await offline.startRendering();
    const pcm = rendered.getChannelData(0);
    // 16-bit PCM WAV header + data.
    const dataLen = pcm.length * 2;
    const out = new ArrayBuffer(44 + dataLen);
    const view = new DataView(out);
    const w = (off: number, s: string) => {
      for (let i = 0; i < s.length; i++) view.setUint8(off + i, s.charCodeAt(i));
    };
    w(0, "RIFF");
    view.setUint32(4, 36 + dataLen, true);
    w(8, "WAVE");
    w(12, "fmt ");
    view.setUint32(16, 16, true);
    view.setUint16(20, 1, true); // PCM
    view.setUint16(22, 1, true); // mono
    view.setUint32(24, targetRate, true);
    view.setUint32(28, targetRate * 2, true);
    view.setUint16(32, 2, true);
    view.setUint16(34, 16, true);
    w(36, "data");
    view.setUint32(40, dataLen, true);
    for (let i = 0; i < pcm.length; i++) {
      const s = Math.max(-1, Math.min(1, pcm[i]));
      view.setInt16(44 + i * 2, s < 0 ? s * 0x8000 : s * 0x7fff, true);
    }
    return new Blob([out], { type: "audio/wav" });
  } finally {
    void ctx.close();
  }
}

/** Save a blob to the native filesystem (base64 through the bridge). */
export async function saveAudioBlob(blob: Blob): Promise<string> {
  const b = bridge();
  if (!b) throw new Error("语音输入仅能在 App 内使用");
  const wav = await blobToWavBlob(blob);
  const base64 = await new Promise<string>((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => {
      const s = String(reader.result);
      resolve(s.slice(s.indexOf(",") + 1));
    };
    reader.onerror = () => reject(new Error("读取录音失败"));
    reader.readAsDataURL(wav);
  });
  const id = `wav-${Date.now()}-${++seq}`;
  const raw = b.saveAudioBase64(id, base64);
  const parsed = JSON.parse(raw) as { ok: boolean; path?: string; message?: string };
  if (!parsed.ok || !parsed.path) throw new Error(parsed.message ?? "保存音频失败");
  return parsed.path;
}

/** Test hook for the Node-side transport harness. */
export const __internal = { handleEvent, bridgeFetch };

/* ------------------------------------------------------------------ */
/* R88: 对话内图片附件（原生压缩落盘 + 读回 base64）                    */
/* ------------------------------------------------------------------ */

/** 原生落盘后的附件（路径相对 chat-images/，url 走 /local/ 只读路由）。 */
export interface RawChatImage {
  path: string;
  url: string;
  width: number;
  height: number;
  bytes: number;
  mimeType: string;
}

export type ChatImageImportResult =
  | { ok: true; image: RawChatImage }
  | { ok: false; message: string };

/**
 * 让原生把一张图压成对话附件：解码 + EXIF 转正 + 长边 ≤1568 JPEG 落盘。
 * `source` 只接受 content:// 或应用自己落盘的路径（原生侧有白名单）。
 */
export function chatImageImport(source: string): ChatImageImportResult {
  const b = bridge();
  if (!b?.chatImageImport) {
    return { ok: false, message: translate("imageBridgeUnavailable") };
  }
  try {
    const parsed = JSON.parse(b.chatImageImport(source)) as
      | ({ ok?: boolean; message?: string } & Partial<RawChatImage>)
      | null;
    if (!parsed?.ok || !parsed.path || !parsed.url) {
      return { ok: false, message: parsed?.message ?? translate("imageImportFailed") };
    }
    return {
      ok: true,
      image: {
        path: parsed.path,
        url: parsed.url,
        width: Number(parsed.width) || 0,
        height: Number(parsed.height) || 0,
        bytes: Number(parsed.bytes) || 0,
        mimeType: parsed.mimeType || "image/jpeg",
      },
    };
  } catch (e) {
    return { ok: false, message: String(e) };
  }
}

/** 附件 base64（不带 data: 前缀）；原生不可用或路径越界时返回空串。 */
export function chatImageBase64(path: string): string {
  try {
    return bridge()?.chatImageBase64?.(path) ?? "";
  } catch {
    return "";
  }
}

export function getTermuxStatus(): string { try { return bridge()?.termuxStatus() ?? "none"; } catch { return "none"; } }
export function grantTermuxPermission(): string {
  try { return bridge()?.termuxGrantPermission() ?? "ERROR: Android 桥不可用"; }
  catch (e) { return `ERROR: Termux 授权失败：${String(e)}`; }
}

/* ------------------------------------------------------------------ */
/* 对话流内嵌终端（R27：与 shell_exec 共享同一条长驻 bash 会话）         */
/* ------------------------------------------------------------------ */

export function termuxTerminalExec(command: string): string {
  try { return bridge()?.termuxTerminalExec(`tty-${Date.now()}-${++seq}`, command) ?? "ERROR: 设备桥不可用"; }
  catch (e) { return `ERROR: ${String(e)}`; }
}

export function termuxTerminalWrite(input: string): string {
  try { return bridge()?.termuxTerminalWrite(`tty-${Date.now()}-${++seq}`, input) ?? "ERROR: 设备桥不可用"; }
  catch (e) { return `ERROR: ${String(e)}`; }
}

/** 增量输出；空串 = 无新增（会话未启动也返回空，不算错误）。 */
export function termuxTerminalPoll(): string {
  try { return bridge()?.termuxTerminalPoll(`tty-${Date.now()}-${++seq}`) ?? ""; }
  catch { return ""; }
}

/* R83①: 打开原生全屏终端页（真 pty，能跑 TUI）。与 R27 卡片管道会话相互独立。 */
export function openTerminal(): string {
  try { return bridge()?.openTerminal?.() ?? "ERROR: 设备桥不可用"; }
  catch (e) { return `ERROR: ${String(e)}`; }
}

/** R39: 最近一次 shell_exec 的完整结果（终端卡片「查看 agent 输出」用）。 */
export function lastShellResult(): string {
  try { return bridge()?.lastShellResult?.() ?? ""; }
  catch { return ""; }
}

/* ------------------------------------------------------------------ */
/* DevTools 远程调试（R25：设置页开关 + 状态查询）                      */
/* ------------------------------------------------------------------ */

export interface DevToolsPageInfo {
  index: number;
  type: string;
  title: string;
  url: string;
}

export interface DevToolsStatus {
  enabled: boolean;
  debugBuild: boolean;
  socketHint?: string;
  error?: string;
  pages: DevToolsPageInfo[];
}

export function getDevToolsStatus(): DevToolsStatus {
  const fallback: DevToolsStatus = {
    enabled: false,
    debugBuild: false,
    pages: [],
    error: "浏览器预览模式：DevTools 仅能在 App 内使用",
  };
  const b = bridge();
  if (!b) return fallback;
  try {
    const parsed = JSON.parse(b.devtoolsStatus()) as Partial<DevToolsStatus>;
    return { ...fallback, ...parsed, pages: parsed.pages ?? [] };
  } catch (e) {
    return { ...fallback, error: `读取 DevTools 状态失败：${String(e)}` };
  }
}

export function setDevToolsEnabled(enable: boolean): { enabled: boolean; message?: string } {
  const b = bridge();
  if (!b) return { enabled: false, message: "浏览器预览模式：DevTools 仅能在 App 内使用" };
  try {
    return JSON.parse(b.devtoolsSetEnabled(enable)) as { enabled: boolean; message?: string };
  } catch (e) {
    return { enabled: false, message: `ERROR: 切换 DevTools 失败：${String(e)}` };
  }
}
export function exportConversation(title: string, markdown: string): string {
  try { return bridge()?.exportConversation(title, markdown) ?? "ERROR: Android 桥不可用"; }
  catch (e) { return `ERROR: 导出失败：${String(e)}`; }
}

export type SavedWidget = { id: string; name: string; specJson: string };
export function widgetList(): SavedWidget[] {
  try { return JSON.parse(bridge()?.widgetList() ?? "[]") as SavedWidget[]; } catch { return []; }
}
export function widgetSave(specJson: string, id = ""): string { return bridge()?.widgetSave(specJson, id) ?? "ERROR: 设备桥不可用"; }
export function widgetPin(id: string): string { return bridge()?.widgetPin(id) ?? "ERROR: 设备桥不可用"; }
export function widgetRefresh(id: string): string { return bridge()?.widgetRefresh(id) ?? "ERROR: 设备桥不可用"; }
export function widgetDelete(id: string): string { return bridge()?.widgetDelete(id) ?? "ERROR: 设备桥不可用"; }

export type CronTask = { id: string; name: string; schedule: string; kind: string; enabled: boolean; lastRun?: number; nextRun?: number; lastResult: string };
export function cronList(): CronTask[] {
  try { return JSON.parse(bridge()?.cronList() ?? "[]") as CronTask[]; } catch { return []; }
}
export function cronToggle(id: string, enabled: boolean): string { return bridge()?.cronToggle(id, enabled) ?? "ERROR: 设备桥不可用"; }
export function cronDelete(id: string): string { return bridge()?.cronDelete(id) ?? "ERROR: 设备桥不可用"; }
export function cronPauseAll(): string { return bridge()?.cronPauseAll() ?? "ERROR: 设备桥不可用"; }
export function cronExactAllowed(): boolean { return bridge()?.cronExactAllowed() ?? false; }
export function cronOpenExactSettings(): string { return bridge()?.cronOpenExactSettings() ?? "ERROR: 设备桥不可用"; }

/** Pull deep links queued natively (covers links arriving before mount). */
export function consumeDeeplink(): DeeplinkDetail[] {
  try {
    const raw = bridge()?.consumeDeeplink?.() ?? "[]";
    const parsed: unknown = JSON.parse(raw);
    const list = Array.isArray(parsed) ? parsed : [parsed];
    return (list as DeeplinkDetail[]).filter((d) => d && typeof d.prompt === "string" && d.prompt);
  } catch {
    return [];
  }
}

/** R105: pull cron a2ui fences queued natively (covers forms arriving before mount). */
export function consumeA2uiForms(): string[] {
  try {
    const parsed: unknown = JSON.parse(bridge()?.consumeA2uiForms?.() ?? "[]");
    if (!Array.isArray(parsed)) return [];
    return parsed.filter((f): f is string => typeof f === "string" && f.length > 0);
  } catch {
    return [];
  }
}

export function openEmbeddedWebview(uri: string): string {
  try { const result = bridge()?.openEmbeddedWebview(uri) ?? "ERROR: 设备桥不可用"; return result.startsWith("ERROR:") ? result : ""; }
  catch (e) { return `ERROR: ${String(e)}`; }
}

export interface MemoryEntry {
  id: string; content: string; category: string; core: boolean;
  createdAt: number; updatedAt: number; lastAccessAt: number; hits: number;
}
export function memoryPrompt(query: string): string {
  return bridge()?.memoryPrompt?.(query) ?? "";
}
export function memoryCall<T = unknown>(name: string, args: Record<string, unknown> = {}): T {
  const raw = bridge()?.memoryCall?.(name, JSON.stringify(args)) ?? "ERROR: 记忆桥不可用";
  if (raw.startsWith("ERROR:")) throw new Error(raw.slice(6).trim());
  return JSON.parse(raw) as T;
}

/** R53: 是否存在原生 KV 通道（浏览器预览为 false）。 */
export function hasKvBridge(): boolean {
  return typeof bridge()?.kvCall === "function";
}

/**
 * R53: 调用 KV 工具。任何失败（桥不可用、TOOL 返回 ERROR、返回非 JSON）
 * 都返回 undefined —— 调用方据此回退 localStorage，不抛异常打断会话读写。
 */
export function kvCall<T = unknown>(name: string, args: Record<string, unknown> = {}): T | undefined {
  const fn = bridge()?.kvCall;
  if (typeof fn !== "function") return undefined;
  let raw: string;
  try {
    raw = fn(name, JSON.stringify(args));
  } catch (e) {
    console.warn("kvCall failed", e);
    return undefined;
  }
  if (typeof raw !== "string" || !raw) return undefined;
  if (raw.startsWith("ERROR:")) {
    console.warn(`kvCall ${name} rejected: ${raw.slice(6).trim()}`);
    return undefined;
  }
  try {
    return JSON.parse(raw) as T;
  } catch {
    return undefined;
  }
}

/** R150: 卡片朗读状态（与 Kotlin kvTtsState 的 JSON 形状一致）。 */
export interface TtsState {
  available: boolean;
  speaking: boolean;
}

/**
 * R150: 工具卡片「朗读结果」三包装函数。仿 hasKvBridge/kvCall 模式：桥缺失
 * （浏览器预览）时静默降级返回 false / null，不抛异常打断卡片渲染。
 */
export function ttsSpeak(text: string): boolean {
  const fn = bridge()?.kvTtsSpeak;
  if (typeof fn !== "function") return false;
  try {
    const raw = fn(text);
    return typeof raw === "string" && raw.startsWith("OK");
  } catch (e) {
    console.warn("kvTtsSpeak failed", e);
    return false;
  }
}

export function ttsStop(): boolean {
  const fn = bridge()?.kvTtsStop;
  if (typeof fn !== "function") return false;
  try {
    const raw = fn();
    return typeof raw === "string" && raw.startsWith("OK");
  } catch (e) {
    console.warn("kvTtsStop failed", e);
    return false;
  }
}

export function ttsState(): TtsState | null {
  const fn = bridge()?.kvTtsState;
  if (typeof fn !== "function") return null;
  try {
    const raw = fn();
    if (typeof raw !== "string" || !raw) return null;
    const parsed = JSON.parse(raw) as { available?: unknown; speaking?: unknown };
    if (typeof parsed !== "object" || parsed === null) return null;
    return { available: parsed.available === true, speaking: parsed.speaking === true };
  } catch (e) {
    console.warn("kvTtsState failed", e);
    return null;
  }
}
