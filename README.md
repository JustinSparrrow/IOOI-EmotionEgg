# IOOI 情绪蛋

面向青少年的情绪陪伴硬件与数据平台。团队首版原型获 2024 中美青年创客大赛国际级二等奖、厦门分赛区一等奖。

当前后端分支以 [emotion_database](emotion_database/README.md) 为工作目录。服务支持模拟设备、WebSocket 对话、用户授权记忆和异步情绪日报，默认使用模拟模型。

```sh
cd emotion_database
# 首次运行时按后端 README 创建 .env 并设置 JWT_SECRET
docker compose up -d --build
go run ./cmd/simulator -ws
```

- [后端安装与接口](emotion_database/README.md)
- [改造路线](emotion_database/docs/backend-roadmap.md)
- [智能体与模型适配](emotion_database/docs/agent.md)
- [长连接、异步队列与压测](emotion_database/docs/realtime.md)
- [原有 Web 前端](emotional_egg/public/)
