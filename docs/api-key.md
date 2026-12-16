# Livesub 获取 API Key 教程

Livesub 的「本地」方式不用 Key，下载模型就能用。
「云端 AI」要填你自己的 API Key，费用从你自己的账户里扣，Livesub 不经手。

先决定用哪家：

| 你在哪 | 推荐翻译方式 | 需要的 Key |
|---|---|---|
| 中国大陆 | 通义千问 | 阿里云百炼（北京） |
| 海外 | Gemini + 通义千问（最快最准） | Gemini + 阿里云百炼（新加坡） |
| 海外，只想填一个 | Gemini 或 通义千问 | 对应的一个 |

> Gemini 在中国大陆、香港不提供服务，大陆用户直接用通义千问。

---

## 一、阿里云百炼（通义千问）

### 中国大陆用户：北京地域

1. **注册阿里云账号**
   打开 <https://bailian.console.aliyun.com/>，用手机号注册并登录。
   第一次使用会提示完成**实名认证**、**开通百炼服务**，按页面提示做完。

2. **进入 API Key 页面**
   直接打开：<https://bailian.console.aliyun.com/cn-beijing/model/settings/api-key>
   确认页面上的地域是 **华北2（北京）**。

3. **创建 API Key**
   在「按量付费」那一栏点 **创建API-KEY**（不是上面的 Token Plan）：

   ![百炼 API Key 页面](images/bailian-api-key.png)

   弹窗里保持默认：
   - 归属账号：阿里云账号（主账号）
   - 归属业务空间：默认业务空间
   - 权限：全部

   点 **确定**。

4. **马上复制 Key**
   完整的 Key 以 `sk-` 开头，**只显示这一次**，关掉弹窗后就只能看到打码的版本。
   复制下来存好（例如发到自己的备忘录）。丢了也没关系，再建一个就行。

5. **填进 Livesub**
   打开 Livesub →「翻译服务与 Key」→ 阿里云百炼：
   - 把 Key 粘贴进去；
   - **地域**选「中国大陆（北京）」；
   - 模型选 Qwen3.8。

### 海外用户：新加坡地域

1. 打开 <https://modelstudio.console.alibabacloud.com/>，注册阿里云国际站账号并登录，按页面提示开通 Model Studio。
2. 打开 API Key 页面：<https://modelstudio.console.alibabacloud.com/ap-southeast-1/settings/api-key>
   右上角地域选 **Singapore**。
3. 点 **Create API Key** → 保持默认 → **OK**。
4. 马上复制以 `sk-` 开头的完整 Key（只显示一次）。
5. Livesub 里**地域**选「国际（新加坡）」，粘贴 Key。

### 只想用免费额度？打开「免费额度用完即停」

新用户每个模型有一份免费额度（一般 100 万 Token，90 天有效，只限北京或新加坡地域）。
**免费额度用完或过期后，会自动转成按量付费，从阿里云账户扣钱，余额不够还会欠费。**
这个开关默认是关的，不想被扣钱就手动打开：

1. 打开百炼控制台的「免费额度」页：
   - 北京：<https://bailian.console.aliyun.com/cn-beijing/costing-balance/free-quota>
   - 新加坡：<https://modelstudio.console.alibabacloud.com/ap-southeast-1/costing-balance/free-quota>
2. 对照下图：
   - **①** 先把右下角的「10 条/页」改成「100 条/页」（模型有两百多个，这样只剩三页左右）；
   - **②** 再点右边的「批量设置」。

   ![免费额度页：① 改每页条数，② 点批量设置](images/bailian-free-quota-1.png)

3. 对照下图：
   - **③** 勾选表头「模型 Code」左边的方框，选中这一页的所有模型；
   - **④** 再点上方的「批量开启」。

   ![③ 勾选本页全部模型，④ 点批量开启](images/bailian-free-quota-2.png)

4. 翻到下一页，重复 ③④。**每一页都要做一次**，直到最后一页。
5. 全部做完后点 **退出批量操作**。随便翻几页，确认「用完即停」那一列都是蓝色的开关、状态是「已开启」。
   至少确认 Livesub 用的两个模型打开了：`qwen3.8-livetranslate-flash-realtime` 和 `qwen-mt-flash`（可以在左上角搜索框输入模型名查找）。

   ![qwen3.8-livetranslate-flash-realtime 已开启用完即停](images/bailian-free-quota-3.png)

注意：
- 额度已经用完或过期的模型开不了，所以要趁还有额度的时候开。
- 设置生效需要一点时间；手机 App 里不能设，要用电脑浏览器。

打开后额度一用完，Livesub 会连不上，不会扣钱。想继续用就关掉开关、给账户充值。

### 常见问题

- **连不上 / 提示 Key 无效**：最常见的原因是地域选错。北京的 Key 只能配北京，新加坡的 Key 只能配新加坡，不能混用。
- **提示没有额度 / 欠费**：到百炼控制台看免费额度是否用完、账户是否有余额。打开了「免费额度用完即停」的话，额度用完就会这样。
- **Key 会过期吗**：不会，除非你自己删掉。
- **Key 泄露了怎么办**：在 API Key 页面删掉旧的，新建一个换上。不要把 Key 发到群里或截图发帖。

---

## 二、Gemini（Google）

适合海外用户。需要一个 Google 账号。

1. **打开 Google AI Studio**
   <https://aistudio.google.com/apikey>，用 Google 账号登录。
   第一次进入要同意服务条款，Google 会自动帮你建好一个项目。

2. **创建 Key**
   左边选 **API Keys**，点右上角 **Create API key**。如果让你选项目，选默认那个就行。

   ![Google AI Studio API Keys 页面](images/gemini-api-key.png)

3. **复制 Key**
   复制生成的 Key，存好。

4. **填进 Livesub**
   打开 Livesub →「翻译服务与 Key」→ Gemini，粘贴 Key。

### 常见问题

- **页面打不开 / 提示所在地区不支持**：你所在的国家或地区不在 Gemini 的服务范围（例如中国大陆、香港），请改用通义千问。
- **提示没有权限创建 Key**：换一个自己的 Google 个人账号试试，公司或学校账号可能被管理员限制。
- **是免费的吗**：只要不在 AI Studio 里设置结算（Billing），这个 Key 就是免费层，不会扣钱。免费层的内容 Google 可能用来改进产品；介意的话可以开通付费，付费层不会。
- **额度用完**：免费层有速率上限，超了要等恢复，或在 AI Studio 里开通付费。

---

## 三、填好之后

1. 回到 Livesub 首页，选「云端 AI」和对应的翻译方式。
2. 点「开始翻译」，按提示允许悬浮窗、录音、通知、录屏。
3. 打开视频 App 播放，字幕就会出现。

字幕没出来时，打开「保存运行日志」再试一次，日志里会写明是 Key 错了、地域不对还是额度用完。
