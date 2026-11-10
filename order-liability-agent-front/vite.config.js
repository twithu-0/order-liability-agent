import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// Vite 配置：只启用 Vue 插件，开发服务器固定 5173 端口
export default defineConfig({
  plugins: [vue()],
  server: {
    host: '127.0.0.1',
    port: 5179
  }
})
