import { defineConfig } from "vite";

export default defineConfig({
  base: "/t/",
  build: {
    outDir: "dist",
    assetsDir: "assets",
    emptyOutDir: true,
    target: "es2022",
    sourcemap: false,
    cssCodeSplit: false,
  },
  server: {
    host: "127.0.0.1",
    port: 5173,
  },
});
