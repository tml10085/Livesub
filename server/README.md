# Livesub 服务器

一个很小的中转服务器。用户不用自己申请百炼 API Key：App 填**服务器地址**和**账号令牌**，服务器用你的百炼 Key 连通义千问，并且按秒计时。

```
手机 App ──(账号令牌)──▶ Livesub 服务器 ──(你的百炼 Key)──▶ 通义千问同传
                         · 检查令牌、时长、到期日
                         · 按连接时长计时，用完自动断开
                         · 一个账号同时只能开 1 路
```

- 一个程序文件加一个数据库文件（SQLite）。不需要 GPU，最便宜的云服务器就够用。
- 接口路径和百炼一样，App 那边只是换了地址和 Key。
- 第一版**没有自助注册和在线付款**：用户付款后，由你用命令新建账号，再把令牌发给对方。适合先找一小批用户试用。

## 计时规则

- **同传**：从连上算到断开，每 10 秒记一次，最后不足 1 秒按 1 秒算。剩余不到 5 分钟时，字幕条上会提醒一次。用完后立刻断开，App 提示“翻译时长已用完”。
- **临时译文**（「通义千问 + 本地原文」里的蓝字翻译）：不计时长，只限速（每个账号平均每秒 2 次），而且只在这个账号正在同传时可用，防止令牌被拿去当翻译接口用。
- **同一个账号同时只能开 1 路**：在另一台手机上开始翻译，原来那台会停下，并提示“这个账号在别处开始了翻译”。这样也能处理手机换网络时，旧连接没断干净的情况。
- 你自己的百炼账户欠费或 Key 失效时，用户只会看到“服务暂时不可用”，原始错误记在服务器日志里。

## 一、买服务器

推荐**阿里云轻量应用服务器**：

- 地域选**华北 2（北京）**，和通义千问在同一个地方，延迟最低。
- 配置选 2 核 2G 或 2 核 4G 就够；系统选 **Ubuntu 24.04**。
- 在控制台的「防火墙」里放行 **80、443** 端口。备案期间要测试的话，再放行 **8080**。

## 二、域名和备案

在国内服务器上用域名，必须先做 **ICP 备案**（在阿里云控制台「备案」里提交，一般要 1～3 周）。买完服务器就可以开始办。

备案期间可以先用 `http://服务器IP:8080` 测试（见下面第四步）。**http 不加密，只适合你自己测试**；正式给用户用之前，一定要换成备案过的域名和 HTTPS。

## 三、安装

以下命令都在服务器上以 root 执行。

**1. 放上程序**

GitHub 的 Releases 里有编译好的 `livesub-server-linux-amd64`（改动服务器代码并合并到 main 后自动生成，标签是 `server-编号`）。服务器上下载 GitHub 可能很慢，也可以先下到自己电脑上，再传到服务器：

```bash
# 在自己电脑上
scp livesub-server-linux-amd64 root@服务器IP:/usr/local/bin/livesub-server
```

也可以自己编译（需要 Go 1.24）：在仓库的 `server/` 目录运行 `CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -o livesub-server .`。

**2. 建用户和目录、填 Key**

```bash
chmod +x /usr/local/bin/livesub-server
useradd --system --home /var/lib/livesub --shell /usr/sbin/nologin livesub
mkdir -p /var/lib/livesub /etc/livesub
chown livesub:livesub /var/lib/livesub

# 把 deploy/server.env.example 的内容写进去，填上百炼 API Key
nano /etc/livesub/server.env
chmod 600 /etc/livesub/server.env
```

**3. 启动服务**

```bash
# 把 deploy/livesub-server.service 的内容写进去
nano /etc/systemd/system/livesub-server.service
systemctl daemon-reload
systemctl enable --now livesub-server
systemctl status livesub-server        # 看到 active (running) 就好了
journalctl -u livesub-server -f        # 实时看日志
```

**4. 备案前测试**：在 `/etc/livesub/server.env` 里把 `LIVESUB_LISTEN` 改成 `0.0.0.0:8080`，再运行 `systemctl restart livesub-server`。App 里的服务器地址填 `http://服务器IP:8080`。

**5. 备案下来以后加 HTTPS**：

```bash
apt install -y caddy
# 把 deploy/Caddyfile 的内容写进去，域名换成你的
nano /etc/caddy/Caddyfile
systemctl reload caddy
```

然后把 `LIVESUB_LISTEN` 改回 `127.0.0.1:8080`，重启服务，并在防火墙里关掉 8080。App 里的服务器地址填你的域名，例如 `livesub.example.com`。Caddy 会自动申请和续期证书。

## 四、管理账号

在服务器上运行。先切到程序用的数据库，这样每条命令都不用加 `-db`：

```bash
export LIVESUB_DB=/var/lib/livesub/livesub.db
alias ls-admin='sudo -u livesub -E livesub-server'
```

| 要做的事 | 命令 |
| --- | --- |
| 新建账号：10 小时，30 天后到期 | `ls-admin user add -name 小明 -hours 10 -days 30` |
| 看所有账号 | `ls-admin user list` |
| 加 5 小时 | `ls-admin user hours -id 1 -hours 5` |
| 每月续费：已用清零，给 10 小时，再用 30 天 | `ls-admin user renew -id 1 -hours 10 -days 30` |
| 停用（正在进行的翻译 10 秒内停下） | `ls-admin user disable -id 1` |
| 恢复 | `ls-admin user enable -id 1` |
| 令牌泄露了，换一个新的 | `ls-admin user token -id 1` |
| 最近 14 天每天用了多少 | `ls-admin stats` |

新建账号时会打印令牌（`ls_` 开头），**只显示这一次**，数据库里只存它的哈希。发给用户就行；丢了就用 `user token` 换一个新的。

## 五、App 里怎么填

「翻译服务与 Key」→ 阿里云百炼这一栏：

1. 「地域」选 **Livesub 服务器**；
2. 填服务器地址（`livesub.example.com`，测试时填 `http://IP:8080`）；
3. Key 那一栏填账号令牌；
4. 点「查询剩余时长」，能看到剩余小时数就说明连通了。

「通义千问 + 本地原文」和「Gemini + 通义千问」都可以用（后者的 Gemini 仍要用户自己的 Key）。

## 六、对账和安全

- **对账**：`ls-admin stats` 里的“同传时长”应该和百炼控制台账单里的音频时长差不多。如果账单明显更多，说明有用量没经过计时，要查一下。
- **单独的 Key**：在百炼控制台给服务器单独建一个 API Key，不要和自己测试用的共用。泄露了可以单独作废。
- **花费上限**：在阿里云「费用」里设好余额预警。
- **备份**：数据库只有一个文件。可以每天备份一次：`sqlite3 /var/lib/livesub/livesub.db ".backup /root/livesub-$(date +%F).db"`（先 `apt install -y sqlite3`）。
- **限流**：百炼的每分钟请求上限是按整个阿里云账号算的，所有用户共用。用户多了以后，留意日志里有没有 429。

## 七、环境变量

| 变量 | 默认 | 说明 |
| --- | --- | --- |
| `LIVESUB_DASHSCOPE_KEY` | （必填） | 百炼 API Key |
| `LIVESUB_LISTEN` | `127.0.0.1:8080` | 监听地址 |
| `LIVESUB_DB` | `livesub.db` | 数据库文件 |
| `LIVESUB_UPSTREAM` | `https://dashscope.aliyuncs.com` | 百炼地址（新加坡用 `https://dashscope-intl.aliyuncs.com`） |
| `LIVESUB_MAX_SESSIONS` | `1` | 每个账号同时几路 |
| `LIVESUB_REALTIME_MODELS` | qwen3.8 和 qwen3.5 同传 | 允许的同传模型，逗号分隔 |
| `LIVESUB_CHAT_MODELS` | `qwen-mt-flash` | 允许的文字翻译模型 |

## 代码

| 文件 | 作用 |
| --- | --- |
| `main.go` | 命令行：启动服务、管理账号、统计 |
| `server.go` | 设置、鉴权、错误码、每个账号正在进行的翻译 |
| `relay.go` | 同传中转：两边转发、计时、时长用完断开、心跳检测手机是否断线 |
| `chat.go` | 临时译文的文字翻译转发和限速 |
| `store.go` | SQLite：账号、每次翻译的记录、文字翻译次数 |
| `server_test.go` | 用假的百炼服务器测试以上功能（`go test ./...`） |

App 认得的错误码都以 `Livesub` 开头（见 `server.go`），App 会把 message 直接显示给用户。

## 下一步可以做的

- 手机号登录和在线付款（需要短信服务和微信支付或支付宝商户号，一般要个体工商户或公司资质）。
- App 里内置服务器地址（`Prefs.DEFAULT_RELAY_URL`），用户只需要登录。
- 「本地原文 + 文字翻译」的便宜档：只上传文字，不上传声音。
