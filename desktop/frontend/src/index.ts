import { serve } from "bun";
import index from "./index.html";

// The Go server's default listen address (see defaultAddr in ../main.go).
// Point PIXELSENTINEL_BACKEND elsewhere if you run it with --addr.
const GO_BACKEND = process.env.PIXELSENTINEL_BACKEND ?? "http://localhost:7421";

const server = serve({
  routes: {
    // Proxy all /api/* requests to the Go backend
    "/api/*": async (req) => {
      const url = new URL(req.url);
      const target = `${GO_BACKEND}${url.pathname}${url.search}`;
      return fetch(target, {
        method: req.method,
        headers: req.headers,
        body: req.body,
      });
    },

    // Serve index.html for all unmatched routes (SPA fallback)
    "/*": index,
  },

  development: process.env.NODE_ENV !== "production" && {
    hmr: true,
    console: true,
  },
});

console.log(`Server running at ${server.url}`);
