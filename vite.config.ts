import { defineConfig, loadEnv } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, '.', '');
  return {
    plugins: [react()],
    server: {
      port: Number(env.VITE_DEV_PORT || 5173),
      proxy: { '/api': env.VITE_DEV_API_TARGET || 'http://127.0.0.1:8080' },
    },
    test: {
      include: ['src/**/*.{test,spec}.{js,jsx,ts,tsx}'],
    },
  };
});
