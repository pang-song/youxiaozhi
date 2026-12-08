import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// dev 代理：/api → 本地后端 8090（8080 被本机 qbittorrent-nox WebUI 占用，PM 现场裁决改 8090）
export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': new URL('./src', import.meta.url).pathname,
    },
  },
  server: {
    port: 5173,
    proxy: {
      '/api': {
        target: 'http://127.0.0.1:8090',
        changeOrigin: true,
      },
    },
  },
  // `vite preview`（静态形态）也要代理 /api，否则 dist 预览打不到后端
  preview: {
    port: 4173,
    proxy: {
      '/api': {
        target: 'http://127.0.0.1:8090',
        changeOrigin: true,
      },
    },
  },
  build: {
    outDir: 'dist',
    chunkSizeWarningLimit: 1500,
  },
})
