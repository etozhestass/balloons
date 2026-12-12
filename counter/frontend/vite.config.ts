/// <reference types="node" />

import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// https://vite.dev/config/
export default defineConfig({
  plugins: [react()],
  server: {
    port: 5174,
    proxy: {
      '/api': {
        target: process.env.BACKEND_URL ?? 'http://localhost:8002',
        changeOrigin: true,
      },
    },
  },
});
