import { useCallback, useRef } from "react";

export function useMediaPlayer<T extends HTMLMediaElement>(source?: string) {
  const player = useRef<T | null>(null);
  const attachPlayer = useCallback(
    (element: T | null) => {
      if (!element || !source) return;
      player.current = element;
      // Restore the source on reattachment, including React StrictMode replay.
      element.src = source;
      return () => {
        player.current = null;
        element.pause();
        element.removeAttribute("src");
        element.load();
      };
    },
    [source],
  );
  return { player, attachPlayer };
}
