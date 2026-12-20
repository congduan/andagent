import { act, cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  AssistantRuntimeProvider,
  MessagePrimitive,
  ThreadPrimitive,
  useExternalStoreRuntime,
  type ThreadMessageLike,
} from "@assistant-ui/react";
import { MarkdownText } from "./Markdown";
import { translate } from "./i18n";

function TestMarkdown({ text }: { text: string }) {
  const messages: ThreadMessageLike[] = [
    {
      id: "m-1",
      role: "assistant",
      content: [{ type: "text", text }],
      status: { type: "complete", reason: "stop" },
    },
  ];
  const runtime = useExternalStoreRuntime({
    messages,
    convertMessage: (m) => m,
    onNew: async () => {},
  });
  return (
    <AssistantRuntimeProvider runtime={runtime}>
      <ThreadPrimitive.Root>
        <ThreadPrimitive.Messages
          components={{
            UserMessage: () => null,
            AssistantMessage: () => (
              <MessagePrimitive.Root>
                <MessagePrimitive.Parts components={{ Text: MarkdownText }} />
              </MessagePrimitive.Root>
            ),
          }}
        />
      </ThreadPrimitive.Root>
    </AssistantRuntimeProvider>
  );
}

beforeEach(() => {
  vi.useFakeTimers();
});

afterEach(() => {
  cleanup();
  vi.useRealTimers();
  vi.restoreAllMocks();
});

describe("Markdown CodeBlock copy timer lifecycle", () => {
  it("re-clicking copy resets the 1400ms timer instead of clearing early", async () => {
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, "clipboard", {
      configurable: true,
      value: { writeText },
    });

    render(<TestMarkdown text={"```js\nconst a = 1;\n```"} />);
    const btn = screen.getByRole("button");
    expect(btn.textContent).toBe(translate("copy"));

    await act(async () => {
      fireEvent.click(btn);
      await Promise.resolve();
    });
    expect(btn.textContent).toBe(translate("copied"));

    // 1000ms later, click copy again: timer should reset for another 1400ms
    await act(async () => {
      vi.advanceTimersByTime(1000);
    });
    await act(async () => {
      fireEvent.click(btn);
      await Promise.resolve();
    });
    expect(btn.textContent).toBe(translate("copied"));

    // 500ms after 2nd click (1500ms after 1st click): must STILL say copied
    await act(async () => {
      vi.advanceTimersByTime(500);
    });
    expect(btn.textContent).toBe(translate("copied"));

    // After full 1400ms from 2nd click: resets to copy
    await act(async () => {
      vi.advanceTimersByTime(900);
    });
    expect(btn.textContent).toBe(translate("copy"));
  });

  it("clears pending copy timer on unmount", async () => {
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, "clipboard", {
      configurable: true,
      value: { writeText },
    });

    const { unmount } = render(<TestMarkdown text={"```ts\nconst b = 2;\n```"} />);
    const btn = screen.getByRole("button");

    await act(async () => {
      fireEvent.click(btn);
      await Promise.resolve();
    });
    expect(btn.textContent).toBe(translate("copied"));
    expect(vi.getTimerCount()).toBeGreaterThan(0);

    unmount();
    expect(vi.getTimerCount()).toBe(0);
  });

  it("does not schedule a copy timer if clipboard resolves after unmount", async () => {
    let resolveCopy!: () => void;
    const writeText = vi.fn(
      () =>
        new Promise<void>((resolve) => {
          resolveCopy = resolve;
        }),
    );
    Object.defineProperty(navigator, "clipboard", {
      configurable: true,
      value: { writeText },
    });

    const { unmount } = render(<TestMarkdown text={"```py\nx = 1\n```"} />);
    const btn = screen.getByRole("button");

    fireEvent.click(btn);
    unmount();

    await act(async () => {
      resolveCopy();
      await Promise.resolve();
    });
    expect(vi.getTimerCount()).toBe(0);
  });
});
