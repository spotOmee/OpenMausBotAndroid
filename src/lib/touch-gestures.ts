import type { MouseEvent as ReactMouseEvent, TouchEvent as ReactTouchEvent } from "react";

export interface LongPressOptions {
  delayMs?: number;
  moveThresholdPx?: number;
}

export interface LongPressPoint {
  clientX: number;
  clientY: number;
  currentTarget: HTMLElement;
}

export interface TouchContextEvent {
  clientX: number;
  clientY: number;
  currentTarget: HTMLElement;
  preventDefault: () => void;
  stopPropagation: () => void;
}

export interface TouchContextMenuHandlers {
  onContextMenu?: (event: ReactMouseEvent<HTMLElement>) => void;
  onTouchStart?: (event: ReactTouchEvent<HTMLElement>) => void;
  onTouchMove?: (event: ReactTouchEvent<HTMLElement>) => void;
  onTouchEnd?: (event: ReactTouchEvent<HTMLElement>) => void;
  onTouchCancel?: () => void;
}

export function isCoarsePointer(): boolean {
  if (typeof window === "undefined" || typeof window.matchMedia !== "function") return false;
  return window.matchMedia("(pointer: coarse)").matches || window.matchMedia("(hover: none)").matches;
}

/**
 * Triggers `onLongPress` when a finger stays down for `delayMs` without scrolling
 * past `moveThresholdPx`. Suppresses the follow-up synthetic click after a long-press.
 */
export function longPressHandlers(
  onLongPress: (point: LongPressPoint) => void,
  options: LongPressOptions = {},
): {
  onTouchStart: (event: ReactTouchEvent<HTMLElement>) => void;
  onTouchMove: (event: ReactTouchEvent<HTMLElement>) => void;
  onTouchEnd: (event: ReactTouchEvent<HTMLElement>) => void;
  onTouchCancel: () => void;
} {
  const delayMs = options.delayMs ?? 480;
  const moveThresholdPx = options.moveThresholdPx ?? 10;
  let timer: ReturnType<typeof setTimeout> | null = null;
  let startX = 0;
  let startY = 0;
  let fired = false;

  const cancel = () => {
    if (timer !== null) {
      clearTimeout(timer);
      timer = null;
    }
  };

  return {
    onTouchStart(event) {
      if (event.touches.length !== 1) {
        cancel();
        return;
      }
      const touch = event.touches[0]!;
      const target = event.currentTarget;
      startX = touch.clientX;
      startY = touch.clientY;
      fired = false;
      cancel();
      timer = setTimeout(() => {
        timer = null;
        fired = true;
        onLongPress({ clientX: startX, clientY: startY, currentTarget: target });
      }, delayMs);
    },
    onTouchMove(event) {
      if (timer === null || event.touches.length !== 1) return;
      const touch = event.touches[0]!;
      if (Math.hypot(touch.clientX - startX, touch.clientY - startY) > moveThresholdPx) {
        cancel();
      }
    },
    onTouchEnd(event) {
      cancel();
      if (fired) {
        fired = false;
        event.preventDefault();
      }
    },
    onTouchCancel() {
      cancel();
      fired = false;
    },
  };
}

/**
 * Combines standard desktop `onContextMenu` with touch long-press so context menus
 * open consistently via mouse right-click or touchscreen hold.
 */
export function touchContextMenuProps(
  onOpen: ((event: TouchContextEvent) => void) | undefined,
  options?: LongPressOptions,
): TouchContextMenuHandlers;
export function touchContextMenuProps<T extends HTMLElement>(
  onOpen: ((event: ReactMouseEvent<T>) => void) | undefined,
  options?: LongPressOptions,
): TouchContextMenuHandlers;
export function touchContextMenuProps(
  onOpen: ((event: never) => void) | undefined,
  options: LongPressOptions = {},
): TouchContextMenuHandlers {
  if (!onOpen) return {};
  const open = onOpen as (event: TouchContextEvent) => void;
  const touch = longPressHandlers(
    ({ clientX, clientY, currentTarget }) => {
      open({
        clientX,
        clientY,
        currentTarget,
        preventDefault: () => {},
        stopPropagation: () => {},
      });
    },
    options,
  );
  return {
    onContextMenu: onOpen as unknown as (event: ReactMouseEvent<HTMLElement>) => void,
    ...touch,
  };
}
