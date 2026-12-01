import { createServer } from "node:http";
import { readFile } from "node:fs/promises";
const files = new Map([
  ["/", ["index.html", "text/html; charset=utf-8"]],
  ["/app.js", ["app.js", "text/javascript; charset=utf-8"]],
  ["/styles.css", ["styles.css", "text/css; charset=utf-8"]],
]);
createServer(async (request, response) => {
  const file = files.get(
    new URL(request.url, "http://127.0.0.1:4322").pathname,
  );
  if (!file) {
    response.writeHead(404).end();
    return;
  }
  try {
    response.writeHead(200, { "content-type": file[1] });
    response.end(
      await readFile(
        new URL(`../../apps/desktop/ui/${file[0]}`, import.meta.url),
      ),
    );
  } catch {
    response.writeHead(500).end();
  }
}).listen(4322, "127.0.0.1");
