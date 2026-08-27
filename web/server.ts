/**
 * Bun dev server for the web prototype.
 *
 * Serves the static frontend (HTML / CSS / TS) from `./`. TS files
 * are transpiled on the fly with Bun's built-in Transpiler so the
 * browser gets pure JS — Bun.file() only reads, it does not
 * transform.
 *
 * Optionally proxies `/gateway/*` to `BACKEND_URL`. The prototype
 * renders fine without the proxy — backend calls only happen when
 * the user clicks "Connect".
 *
 * Module resolution: the browser's native ESM loader resolves bare
 * relative imports like `import "./router"` to `/src/router` (no
 * extension). When the path has no extension we try `.ts` first
 * (this app is TypeScript end-to-end); for everything else we serve
 * the file as-is.
 */

const PORT = Number(process.env.PORT ?? 5173);
const BACKEND_URL = (
  process.env.BACKEND_URL ?? "http://localhost:3000"
).replace(/\/$/, "");
const SERVE_DIR = import.meta.dir;

const transpiler = new Bun.Transpiler({
  loader: "ts",
  target: "browser",
});

function isBackendPath(pathname: string): boolean {
  return (
    pathname === "/health" ||
    pathname.startsWith("/gateway/") ||
    pathname.startsWith("/devices") ||
    pathname.startsWith("/api/")
  );
}

async function proxyToBackend(req: Request): Promise<Response> {
  const url = new URL(req.url);
  const target = `${BACKEND_URL}${url.pathname}${url.search}`;
  const headers = new Headers(req.headers);
  headers.delete("host");
  try {
    const upstream = await fetch(target, {
      method: req.method,
      headers,
      body:
        req.method === "GET" || req.method === "HEAD"
          ? undefined
          : await req.arrayBuffer(),
      redirect: "manual",
    });
    const responseHeaders = new Headers(upstream.headers);
    responseHeaders.set("x-anytech-proxy", "web-dev");
    return new Response(upstream.body, {
      status: upstream.status,
      headers: responseHeaders,
    });
  } catch (err) {
    return new Response(
      `Proxy error: ${(err as Error).message}\nTried to reach ${target}\n` +
        `Is the backend running on ${BACKEND_URL}?\n\n` +
        `This is OK — the web prototype renders fine without it. ` +
        `Backend calls only happen when you click Connect.\n`,
      { status: 502 },
    );
  }
}

/** Find a file under SERVE_DIR matching `relPath`, appending `.ts` when needed. */
async function findFile(
  relPath: string,
): Promise<{ file: Bun.BunFile; isTs: boolean } | null> {
  const candidates = relPath.endsWith(".ts")
    ? [relPath]
    : relPath.endsWith(".css")
      ? [relPath]
      : [relPath + ".ts", relPath];

  for (const c of candidates) {
    const file = Bun.file(`${SERVE_DIR}/${c}`);
    if (await file.exists()) {
      return { file, isTs: !c.endsWith(".css") && !c.endsWith(".js") };
    }
  }
  return null;
}

async function serveSrc(relPath: string): Promise<Response> {
  const found = await findFile(relPath);
  if (!found) return new Response(`Not found: ${relPath}`, { status: 404 });

  const noStore = { "cache-control": "no-store, must-revalidate" };

  if (relPath.endsWith(".css")) {
    return new Response(found.file, {
      headers: { "content-type": "text/css; charset=utf-8", ...noStore },
    });
  }

  // TS or extension-less module import → transpile to JS for the browser.
  const tsSource = await found.file.text();
  const js = transpiler.transformSync(tsSource);
  return new Response(js, {
    headers: { "content-type": "text/javascript; charset=utf-8", ...noStore },
  });
}

const server = Bun.serve({
  port: PORT,
  development: { hmr: true, console: true },

  async fetch(req: Request): Promise<Response> {
    const url = new URL(req.url);

    if (isBackendPath(url.pathname)) {
      return proxyToBackend(req);
    }

    if (url.pathname === "/" || url.pathname === "/index.html") {
      const html = Bun.file(`${SERVE_DIR}/index.html`);
      return new Response(html, {
        headers: {
          "content-type": "text/html; charset=utf-8",
          "cache-control": "no-store, must-revalidate",
        },
      });
    }

    if (url.pathname === "/favicon.ico") {
      const file = Bun.file(`${SERVE_DIR}/public/anytech-logo.png`);
      return new Response(file, {
        headers: { "cache-control": "no-store, must-revalidate" },
      });
    }

    if (url.pathname.startsWith("/src/")) {
      return serveSrc(url.pathname.slice("/".length));
    }

    if (url.pathname.startsWith("/public/")) {
      const file = Bun.file(`${SERVE_DIR}${url.pathname}`);
      if (await file.exists()) {
        return new Response(file, {
          headers: { "cache-control": "no-store, must-revalidate" },
        });
      }
      return new Response("Not found", { status: 404 });
    }

    return new Response("Not found", { status: 404 });
  },
});

console.log(
  `anytech-sender web prototype on http://localhost:${server.port}\n` +
    `  backend proxy → ${BACKEND_URL}  (optional — the page renders without it)\n` +
    `  TS is transpiled on the fly by Bun.Transpiler\n` +
    `  change the runtime base URL from the web utility sheet`,
);
