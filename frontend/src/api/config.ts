// mock / real 一行切换：
//   true  —— 全部走 src/api/mock.ts（后端未就绪时页面可跑通全部交互）
//   false —— 全部走真实请求（dev 下经 vite 代理 /api → http://127.0.0.1:8090）
export const USE_MOCK = false
