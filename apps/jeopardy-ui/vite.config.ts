import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig({
  plugins: [react()],
  build: {
    rollupOptions: {
      output: {
        manualChunks(id: string) {
          const normalized = id.replace(/\\/g, '/');
          if (!normalized.includes('/node_modules/')) {
            return undefined;
          }
          if (
            normalized.includes('/node_modules/react/') ||
            normalized.includes('/node_modules/react-dom/') ||
            normalized.includes('/node_modules/scheduler/')
          ) {
            return 'vendor-react';
          }
          if (normalized.includes('/node_modules/lucide-react/')) {
            return 'vendor-icons';
          }
          return undefined;
        },
      },
    },
  },
  server: {
    port: 5173,
    proxy: {
      '/api': {
        target: process.env.JEOPARDY_API_URL ?? 'http://localhost:8083',
        changeOrigin: true,
        ws: false,
        // The console refuses cross-site writes (spec 005, FR-003): present the dev server's calls as same-origin.
        headers: { Origin: process.env.JEOPARDY_API_URL ?? 'http://localhost:8083' },
      },
      '/actuator': {
        target: process.env.JEOPARDY_API_URL ?? 'http://localhost:8083',
        changeOrigin: true,
      },
    },
  },
});
