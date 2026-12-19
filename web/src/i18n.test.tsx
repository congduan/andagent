import { beforeEach, describe, expect, it } from "vitest";
import { act, fireEvent, render, screen } from "@testing-library/react";
import { setLanguageMode, useI18n } from "./i18n";

function Probe() {
  const { t, mode, language } = useI18n();
  return (
    <div>
      <button type="button" onClick={() => setLanguageMode("en")}>en</button>
      <button type="button" onClick={() => setLanguageMode("zh")}>zh</button>
      <span data-testid="value">{language}|{mode}|{t("settings")}</span>
    </div>
  );
}

beforeEach(() => {
  localStorage.clear();
});

describe("useI18n language switch", () => {
  it("re-renders when the language changes", () => {
    render(<Probe />);
    const before = screen.getByTestId("value").textContent;
    act(() => {
      fireEvent.click(screen.getByText("en"));
    });
    const after = screen.getByTestId("value").textContent;
    expect(after).not.toBe(before);
    expect(after?.startsWith("en|en|")).toBe(true);
  });
});
