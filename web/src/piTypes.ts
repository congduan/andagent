// pi bundle 模块类型（原 agent.ts 内部定义，R93 收口抽出；接入 pi-agent-core 后合并其导出）。
export type PiModule = typeof import("@mariozechner/pi-ai") &
  typeof import("@mariozechner/pi-agent-core");
