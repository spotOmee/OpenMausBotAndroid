import { afterEach, describe, expect, it, vi } from "vitest";
import { longPressHandlers, touchContextMenuProps } from "./touch-gestures";

describe("touch gesture helpers", () => {
  afterEach(() => {
    vi.useRealTimers();
  });

  it("opens context menu after touch hold and cancels when finger moves", () => {
    vi.useFakeTimers();
    const opened: Array<{ x: number; y: number }> = [];
    const props = touchContextMenuProps((event) => {
      opened.push({ x: event.clientX, y: event.clientY });
    });

    const el = {} as HTMLElement;
    props.onTouchStart?.({
      touches: [{ clientX: 100, clientY: 200 }],
      currentTarget: el,
    } as unknown as React.TouchEvent<HTMLElement>);
    vi.advanceTimersByTime(500);
    expect(opened).toEqual([{ x: 100, y: 200 }]);

    // Movement over threshold cancels the hold timer.
    props.onTouchStart?.({
      touches: [{ clientX: 50, clientY: 50 }],
      currentTarget: el,
    } as unknown as React.TouchEvent<HTMLElement>);
    props.onTouchMove?.({
      touches: [{ clientX: 80, clientY: 50 }],
      currentTarget: el,
    } as unknown as React.TouchEvent<HTMLElement>);
    vi.advanceTimersByTime(600);
    expect(opened).toHaveLength(1);
  });

  it("prevents follow-up click on touchend only when long-press fired", () => {
    vi.useFakeTimers();
    let count = 0;
    const handlers = longPressHandlers(() => { count += 1; }, { delayMs: 400 });
    const preventDefault = vi.fn();
    handlers.onTouchStart({ touches: [{ clientX: 10, clientY: 10 }], currentTarget: {} as HTMLElement } as unknown as React.TouchEvent<HTMLElement>);
    vi.advanceTimersByTime(450);
    handlers.onTouchEnd({ preventDefault } as unknown as React.TouchEvent<HTMLElement>);
    expect(count).toBe(1);
    expect(preventDefault).toHaveBeenCalledTimes(1);
  });
});
