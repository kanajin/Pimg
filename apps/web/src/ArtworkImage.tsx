import { useEffect, useRef, useState } from "react";
import { apiResponse } from "./api";

// Limit both pending network bodies and decodes; unmounted requests leave the queue.
let active = 0;
const queue = new Set<() => void>();
async function limited(signal: AbortSignal, action: () => Promise<void>) {
  await new Promise<void>((resolve, reject) => {
    const abort = () => {
      queue.delete(start);
      reject(new DOMException("Aborted", "AbortError"));
    };
    const start = () => {
      signal.removeEventListener("abort", abort);
      if (signal.aborted) return abort();
      active++;
      resolve();
    };
    signal.addEventListener("abort", abort, { once: true });
    if (signal.aborted) abort();
    else if (active < 2) start();
    else queue.add(start);
  });
  try {
    await action();
  } finally {
    active--;
    const next = queue.values().next().value;
    if (next) {
      queue.delete(next);
      next();
    }
  }
}

async function thumbnail(source: string, signal: AbortSignal) {
  const response = await apiResponse(source.slice(4), { signal });
  const maximum = 1024 * 1024;
  const reader = response.body?.getReader();
  if (!reader) throw new Error("缩略图响应为空");
  const parts: Uint8Array<ArrayBuffer>[] = [];
  let size = 0;
  try {
    if (Number(response.headers.get("Content-Length")) > maximum)
      throw new Error("缩略图响应超过限制");
    for (;;) {
      if (signal.aborted) throw new DOMException("Aborted", "AbortError");
      const chunk = await reader.read();
      if (chunk.done) break;
      size += chunk.value.length;
      if (size > maximum) throw new Error("缩略图响应超过限制");
      parts.push(chunk.value.slice());
    }
    return new Blob(parts, {
      type: response.headers.get("Content-Type") ?? "image/jpeg",
    });
  } catch (error) {
    await reader.cancel().catch(() => {});
    throw error;
  } finally {
    reader.releaseLock();
  }
}

export function ArtworkImage({
  source,
  onError,
}: {
  source: string;
  onError: () => void;
}) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const error = useRef(onError);
  const [native, setNative] = useState(
    () => typeof createImageBitmap !== "function",
  );
  useEffect(() => {
    error.current = onError;
  }, [onError]);
  useEffect(() => {
    const element = canvas.current;
    if (!element || native) return;
    const context = element.getContext("2d");
    if (!context) {
      setNative(true);
      return;
    }
    const controller = new AbortController();
    const { signal } = controller;
    // Nonzero geometry also permits visibility observation after StrictMode reattachment.
    element.width = 1;
    element.height = 1;
    element.dataset.artworkState = "loading";
    async function load() {
      try {
        await limited(signal, async () => {
          const blob = await thumbnail(source, signal);
          if (signal.aborted) return;
          // The server thumbnail endpoint supplies validated JPEGs bounded to 480px.
          const bitmap = await createImageBitmap(blob);
          try {
            if (signal.aborted) return;
            if (bitmap.width > 480 || bitmap.height > 480)
              throw new Error("缩略图尺寸超过约定");
            element!.width = bitmap.width;
            element!.height = bitmap.height;
            context!.drawImage(bitmap, 0, 0);
            element!.dataset.artworkState = "ready";
          } finally {
            bitmap.close();
          }
        });
      } catch {
        if (!signal.aborted) error.current();
      }
    }
    const observer = new IntersectionObserver(
      (entries) => {
        if (entries.some((entry) => entry.isIntersecting)) {
          observer.disconnect();
          void load();
        }
      },
      { rootMargin: "200px" },
    );
    // A clipped card can be visible while its initial 1px canvas center is not.
    observer.observe(element.parentElement ?? element);
    return () => {
      observer.disconnect();
      controller.abort();
      element.width = 0;
      element.height = 0;
    };
  }, [source, native]);
  return native ? (
    <img
      loading="lazy"
      draggable={false}
      decoding="async"
      src={source}
      alt=""
      onError={onError}
    />
  ) : (
    <canvas ref={canvas} aria-hidden="true" draggable={false} />
  );
}
