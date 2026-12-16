import { reactRouter } from "@react-router/dev/vite";
import tailwindcss from "@tailwindcss/vite";
import { defineConfig } from "vite";
import tsconfigPaths from "vite-tsconfig-paths";
import svgr from "vite-plugin-svgr";

// Where /api goes in `pnpm dev` and `vite preview`: the phone's server by default, the e2e mock
// server (e2e/mock-server.mjs) when RIKKAHUB_API_ORIGIN says so.
const apiProxy = {
  "/api": {
    target: process.env.RIKKAHUB_API_ORIGIN ?? "http://localhost:8080",
    changeOrigin: true,
  },
};

export default defineConfig({
  plugins: [tailwindcss(), reactRouter(), tsconfigPaths(), svgr()],
  server: {
    proxy: apiProxy,
  },
  preview: {
    proxy: apiProxy,
  },
});
