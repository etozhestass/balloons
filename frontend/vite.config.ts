/// <reference types="node" />

import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import { resolve } from 'node:path';

const counterSource = resolve(import.meta.dirname, '../counter/frontend/src');

// https://vite.dev/config/
export default defineConfig({
  plugins: [react()],
  resolve: {
    alias: { '@counter': counterSource },
    // The embedded station uses the host application's React and language context.
    dedupe: ['react', 'react-dom', 'i18next', 'react-i18next'],
  },
  server: {
    fs: { allow: ['.', counterSource] },
    proxy: {
      '/api': {
        target: process.env.BACKEND_URL ?? 'http://localhost:8001',
        changeOrigin: true,
      },
      '/api/balloons': {
        target: process.env.BACKEND_URL ?? 'ws://localhost:8001',
        ws: true,
      },
    },
  },
});
