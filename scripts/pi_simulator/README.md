# IOOI 情绪蛋 — 树莓派（Linux）Python 设备模拟器

零第三方依赖（纯 Python 3 标准库），既可在 **树莓派 Raspberry Pi OS（Linux）** 直接运行，也可在本地 Windows 开发机联调 Java 后端。

## 快速联调步骤（Step 1.4 双认证验证）

先启动本地基础设施与 Java 后端（默认 `http://127.0.0.1:18080`；树莓派局域网联调时加 `--base-url http://<电脑局域网IP>:18080`）：

```bash
# 1. 探活检查 DB 与 Redis 状态
python3 scripts/pi_simulator/egg_client.py health

# 2. 注册并登录用户（JWT 自动保存到 ~/.iooi_egg_state.json）
python3 scripts/pi_simulator/egg_client.py register --username alice --password secret123
python3 scripts/pi_simulator/egg_client.py login --username alice --password secret123

# 3. 绑定树莓派情绪蛋（201 Created + Cache-Control: no-store，明文 egg_... 自动落盘且 Linux 下设为 0600）
python3 scripts/pi_simulator/egg_client.py bind --name "树莓派书桌情绪蛋"

# 4. 查看设备状态（应返回 revoked: false）
python3 scripts/pi_simulator/egg_client.py status

# 5. 双认证越权验证：用设备 Token 访问用户路由，应识别为 ROLE_DEVICE 并拦截返回 403
python3 scripts/pi_simulator/egg_client.py verify-auth

# 6. 撤销设备凭证（204 No Content），再次验证应立刻变为 401 UNAUTHORIZED
python3 scripts/pi_simulator/egg_client.py revoke
python3 scripts/pi_simulator/egg_client.py verify-auth
```

> 完成 Step 1.5 与 Step 2.3 后，可直接上报情绪或发起多轮陪伴对话：
> ```bash
> # 情绪上报（幂等 & 冲突测试）
> python3 scripts/pi_simulator/egg_client.py upload --event-id evt-pi-001 --text "树莓派上线测试" --emotion happy
>
> # 实时陪伴对话（无 LLM_API_KEY 自动用零成本 Stub，配置 DeepSeek Key 后立刻接入真大模型！）
> python3 scripts/pi_simulator/egg_client.py chat --text "今天写代码好累呀，但终于跑通了" --emotion sad
> python3 scripts/pi_simulator/egg_client.py chat --text "对了，我最近几天情绪怎么样？" --emotion neutral
> ```
