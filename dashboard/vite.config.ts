import tailwindcss from "@tailwindcss/vite";
import react from "@vitejs/plugin-react";
import { defineConfig } from "vite";

// The api serves the built files at /dashboard/ (ADR-011). In development Vite serves them and forwards /v1 to the
// api, so the browser sees one origin and the SameSite=Strict session cookie works the same way.
export default defineConfig({
  base: "/dashboard/",
  plugins: [react(), tailwindcss()],
  resolve: { alias: { "@": decodeURIComponent(new URL("./src", import.meta.url).pathname) } },
  server: { port: 5173, proxy: { "/v1": "http://localhost:8080" } },
  build: { outDir: "dist", emptyOutDir: true },
});
