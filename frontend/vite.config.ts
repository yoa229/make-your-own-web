import { defineConfig } from "vite";
import vue from "@vitejs/plugin-vue";
import { fileURLToPath, URL } from "node:url";

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      "@": fileURLToPath(new URL("./src", import.meta.url))
    }
  },
  server: {
    port: 5173,
    strictPort: true,
    proxy: {
      "/api": "http://127.0.0.1:8080",
      "/s/": "http://127.0.0.1:8080"
    }
  },
  build: {
    // 前端不再打进后端 jar，产物由 Nginx 直接托管
    outDir: "dist",
    emptyOutDir: true
  }
});
