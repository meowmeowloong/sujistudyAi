import { defineConfig } from 'vitest/config';
import react from '@vitejs/plugin-react';

export default defineConfig({
  plugins: [react()],
  resolve: {
    // Keep the workspace path consistent when Windows exposes it under a mapped drive.
    preserveSymlinks: true,
  },
  server: {
    port: 5173,
    proxy: { '/api': 'http://127.0.0.1:8080' },
  },
  build: {
    rollupOptions: {
      output: {
        manualChunks(id) {
          const path = id.replaceAll('\\', '/');
          if (path.includes('/node_modules/markmap-')) return 'markmap';
          if (path.includes('/node_modules/d3-') || path.includes('/node_modules/d3/')) return 'd3-vendor';
          if (path.includes('/node_modules/katex/')) return 'katex';
          if (path.includes('/node_modules/echarts/lib/chart/')) return 'echarts-chart';
          if (path.includes('/node_modules/echarts/lib/component/')) return 'echarts-component';
          if (path.includes('/node_modules/echarts/lib/coord/')) return 'echarts-coord';
          if (path.includes('/node_modules/echarts/')) return 'echarts-core';
          if (path.includes('/node_modules/zrender/')) return 'zrender';
          if (path.includes('/node_modules/lodash/')) return 'lodash';
          if (path.includes('/node_modules/pptx-preview/')) return 'pptx-preview';
          if (path.includes('/node_modules/jszip/')) return 'jszip';
          if (path.includes('/node_modules/react/')) return 'react-vendor';
          if (path.includes('/node_modules/react-dom/')) return 'react-vendor';
          if (path.includes('/node_modules/scheduler/')) return 'react-vendor';
          if (path.includes('/node_modules/lucide-react/')) return 'icons';
          if (path.includes('/node_modules/react-markdown/')) return 'markdown';
          if (path.includes('/node_modules/remark-')) return 'markdown';
          if (path.includes('/node_modules/rehype-')) return 'markdown';
          if (path.includes('/node_modules/micromark')) return 'markdown';
          if (path.includes('/node_modules/mdast-')) return 'markdown';
          if (path.includes('/node_modules/hast-')) return 'markdown';
          if (path.includes('/node_modules/unified/')) return 'markdown';
          if (path.includes('/node_modules/unist-')) return 'markdown';
          if (path.includes('/node_modules/vfile')) return 'markdown';
          if (path.includes('/node_modules/property-information/')) return 'markdown';
          if (path.includes('/node_modules/comma-separated-tokens/')) return 'markdown';
          if (path.includes('/node_modules/space-separated-tokens/')) return 'markdown';
        },
      },
    },
  },
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/test/setup.ts'],
  },
});
