/**
 * R119② 必修⑥: 显式 Unicode White_Space 集合的 trim（不含 U+FEFF）。
 * 与 Kotlin AutomationSetupRules.trimWs 字符集逐项一致。
 */
function isWhitespaceCode(code: number): boolean {
  return (
    code === 0x0009 ||
    code === 0x000a ||
    code === 0x000b ||
    code === 0x000c ||
    code === 0x000d ||
    code === 0x0020 ||
    code === 0x0085 ||
    code === 0x00a0 ||
    code === 0x1680 ||
    (code >= 0x2000 && code <= 0x200a) ||
    code === 0x2028 ||
    code === 0x2029 ||
    code === 0x202f ||
    code === 0x205f ||
    code === 0x3000
  );
}

export function trimWs(s: string): string {
  let start = 0;
  let end = s.length;
  while (start < end && isWhitespaceCode(s.charCodeAt(start))) start++;
  while (end > start && isWhitespaceCode(s.charCodeAt(end - 1))) end--;
  return s.slice(start, end);
}
