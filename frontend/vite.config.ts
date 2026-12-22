import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import tailwindcss from '@tailwindcss/vite';

export default defineConfig({
  plugins: [react(), tailwindcss()],
  build: {
    rollupOptions: {
      // Cap concurrent file reads so container/BuildKit environments with low ulimit -n avoid EMFILE on lucide-react.
      maxParallelFileOps: 5,
    },
  },
  server: {
    host: '0.0.0.0',
    port: 5173,
    proxy: {
      ...(process.env.VITE_QUANT_PEER_BACKEND ? {
        '/api/peer/quant': {
          target: process.env.VITE_QUANT_PEER_BACKEND,
          changeOrigin: true,
          rewrite: (path: string) => path.replace(/^\/api\/peer\/quant/, '/api/quant'),
        },
      } : {}),
      '/api': {
        target: process.env.VITE_BACKEND_URL ?? 'http://127.0.0.1:8080',
        changeOrigin: true,
      },
    },
  },
});
