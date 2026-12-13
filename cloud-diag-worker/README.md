# 背屏诊断服务

用户确认后，手机客户端将脱敏报告发到 Worker。管理员凭短码和口令查看，报告 7 天后过期。短码可在群内分享，管理员口令只保存在 Cloudflare Secret 和管理员的密码管理器中。

## 五分钟部署

准备好 Node.js 22+、Cloudflare 账号与已接入 Cloudflare DNS 的域名。在主仓执行以下命令。

```sh
cd cloud-diag-worker
npm test
npx wrangler@4 login
npx wrangler@4 kv namespace create DIAG_KV
```

1. 将返回的命名空间 ID 填到 `wrangler.toml` 的 `id`。保留绑定名 `DIAG_KV`。
2. 用密码管理器生成随机长口令。运行 `npx wrangler@4 secret put ADMIN_TOKEN` 并按提示输入口令，首次部署如提示创建 Worker，选择创建。随后运行 `npm run deploy`。缺少口令时服务会拒绝读取。
3. 在 Cloudflare 控制台进入 Workers & Pages → xiaomi-rear-pet-diag → Settings → Domains & Routes，添加 Custom Domain，例如 `diag.example.com`。等证书生效后打开 `https://diag.example.com/health`，确认返回 ok。在目标地区的移动网络实测直连，实际可达性取决于线路。
4. 将两端 `DiagUploader.DEFAULT_UPLOAD_ENDPOINT` 设为 `https://diag.example.com/api/v1/reports` 并重新构建。测试时也可在应用首选项设置 `diag_upload_endpoint`。保留空值时，上传按钮会提供完整文本复制。
5. 手动上传一份测试报告，打开 `https://diag.example.com/r/RP-XXXXXX`，替换为实际短码后输入口令。JSON 接口为 `GET /api/v1/reports/RP-XXXXXX`，支持 `Authorization: Bearer <口令>` 或 `X-Admin-Token` 请求头。KV 写入后可能需要稍候才能跨区域读取。

## 运维

`npm run dev` 可启动本地服务，本地口令放在已忽略的 `.dev.vars`。报告上限为解压后 128 KiB。限流按 UTC 整点和来源 IP 的哈希分组，每小时 15 次，格式错误的 JSON 也计入次数。KV 最终一致，限流和短码查重在并发时有误差。高流量场景建议在 Cloudflare 边缘额外设置限流。报告包含设备型号、应用包名及窗口信息，请限制管理员范围。
