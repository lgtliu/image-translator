# 图片翻译服务 · 宝塔 Linux 部署说明

> 服务器：39.107.28.88（阿里云轻量，Alibaba Cloud Linux 3，2 核 / 896MB 内存 / 5GB swap，磁盘 30GB）
> 面板：https://39.107.28.88:8357 （企业版 v11.2.0，站点在「网站 → 反向代理」下，名叫 `39.107.28.88`）
> 域名：**https://www.taolu.xin**（taolu.xin 同样指向本站；IP 保留 HTTP 直连兜底）

## 一、对外地址

| 入口 | 地址 |
| --- | --- |
| 正式入口 | `https://www.taolu.xin/`（Let's Encrypt 证书，HTTP/2） |
| 裸域 | `https://taolu.xin/`（同一证书 SAN，直接可用） |
| HTTP | `http://www.taolu.xin/` → 301 跳 `https://www.taolu.xin/` |
| IP 兜底 | `http://39.107.28.88/`（不跳转，无证书告警） |
| 健康检查 | `https://www.taolu.xin/api/health` |
| 应用端口 | `127.0.0.1:18080`（只监听回环，由 Nginx 反代） |

## 二、运行时组成

| 组件 | 位置 / 说明 |
| --- | --- |
| JRE 27 | `/www/server/java27/jre`（Temurin 27.0.1.1+4 解压版，不占面板 Java 管理器） |
| 应用 jar | `/www/wwwroot/image-translator/app/app.jar`（上一版留 `app.jar.bak`） |
| 覆盖配置 | `/www/wwwroot/image-translator/config/application.properties` |
| 工作目录 | `/www/wwwroot/image-translator`（`models/`、`logs/`、`tessdata/` 按相对路径落在这里） |
| LaMa 模型 | `/www/wwwroot/image-translator/models/lama/lama-manga-dynamic-sim.onnx`（197MB，**已启用**、懒加载，代价见第六节） |
| systemd 单元 | `/etc/systemd/system/image-translator.service`（已 enable，开机自启） |
| 日志 | `logs/stdout.log`、`logs/app.log`（logrotate：50MB/日切、留 5 份） |
| Nginx 站点 | `/www/server/panel/vhost/nginx/39.107.28.88.conf`（80 跳转 + 443 反代） |
| 证书 | `/www/server/panel/vhost/cert/39.107.28.88/fullchain.pem`、`privkey.pem` |

## 三、常用运维命令

```bash
systemctl status image-translator
systemctl restart image-translator          # 换 jar 后必须重启
tail -f /www/wwwroot/image-translator/logs/stdout.log
curl -s https://www.taolu.xin/api/health
nginx -t && nginx -s reload
```

## 四、更新发布流程

在开发机项目根目录执行 `deploy/update.ps1`，等价于：

1. `.\mvnw.cmd -B clean package`（必须 JDK 27 构建，class 文件版本 71）
2. 旧 jar 先改名成 `app.jar.bak`，再上传新 jar 到 `/www/wwwroot/image-translator/app/app.jar`
3. `systemctl restart image-translator`，然后 `curl http://127.0.0.1:18080/api/health` 确认 UP

改静态资源（`static/index.html` 等）也要重新打包，资源在 jar 内。

## 五、SSL 证书与续期

- 用 acme.sh 签发（Let's Encrypt，ECC P-256，含 `www.taolu.xin` + `taolu.xin`），证书有效期至 **2027-02-26**。
- acme.sh 装在 `/root/.acme.sh`，续期命令：
  ```bash
  /root/.acme.sh/acme.sh --cron --home /root/.acme.sh
  ```
  已加 crontab：`13 3 * * * /root/.acme.sh/acme.sh --cron --home /root/.acme.sh > /dev/null`
- 续期后自动 `nginx -s reload`（`--install-cert` 时写的 reloadcmd），无需手工替换。
- 面板站点库（`/www/server/panel/data/db/site.db`）里的 `ssl_status` / `force_https` 已同步为 true，
  在面板里点「保存」不会把 443 配置冲掉。

## 六、LaMa 与内存约束（重要）

物理内存只有 **896MB**（另有 5GB swap），2 核 CPU。2026-11-28 起 **LaMa 已按要求启用**，参数为：

- JVM：`-Xms256m -Xmx448m`、SerialGC、直接内存 192MB、Metaspace 160MB；systemd
  `MemoryHigh=720M / MemoryMax=860M / MemorySwapMax=3G`。
- 入口图降采样：长边 1400 / 4MP；并发闸门 1 个、排队 2 个；任务队列 1 worker。
- OCR tiny 档（内置 jar），Tess4J 关闭。
- LaMa：`lama.enabled=true`、懒加载、`lama.max-side=512`、`gate=true`。

**实测代价（重要）**：

- 纯色/简单背景：不进 LaMa，仍然 **13~25 秒**出图（OCR 5s + 云端翻译 8~20s + 色块擦除）。
- 复杂照片背景：要加载 197MB 模型并做 ONNX 推理。实测一张 1254×1254 详情图（13 个擦除区域）
  **擦除一步就耗时 7 分 46 秒**，全程 8 分钟以上，期间 swap 涨到 2GB、iowait 80%。
- `max-side` 从 1024 降到 768 再到 512 是为了压时间/内存，代价是照片纹理还原精度下降。
- 堆不能太小：`-Xmx256m` 时这张图直接 `OutOfMemoryError: Java heap space`，448m 才够跑完。
- nginx 的 `proxy_read_timeout=600s`，单张超过 10 分钟会 504；并发闸门是 1，跑图期间再上传会排队。

**想换回快速模式（擦除降级为色块）只需两步**：

```bash
sed -i 's/image-translation.lama.enabled=true/image-translation.lama.enabled=false/' \
  /www/wwwroot/image-translator/config/application.properties
systemctl restart image-translator
```

**根治办法**：这台轻量服务器升到 4GB 内存（2 核以上），JVM 改 `-Xms1g -Xmx2g`，
`lama.max-side` 回到 1024，单张可压到 1 分钟级且不再疯狂 swap。

## 七、历史变更（2026-11-28）

## 七、历史变更（2026-11-28）

- 已按要求删除 aishiping 项目：`/www/aishiping`（3.2GB）、`/opt/aishiping-edge`、`/www/wwwroot/taolu.xin`、
  三个 systemd 单元（`aishiping.service`、`aishiping-caddy.service`、`aishiping-frps.service`）全部移除；
  443（Caddy）、8080（IOPaint）、8077（FastAPI）、7000（frps）端口已释放。
- 配置备份留在服务器 `/root/backup-20261128/`（systemd 单元、Caddyfile、frps.toml、旧 vhost、site.db）。
- **注意**：frps 一起删了，家里那台机器如果还在用 frp 连回这台服务器（原 aishiping 的边缘隧道），
  现在连不通了，frpc 会一直重试；需要的话得重新装 frp。
- 面板里的站点名仍是 `39.107.28.88`（宝塔按首次添加时的主域名命名），域名表已改为
  `www.taolu.xin`、`taolu.xin`、`39.107.28.88` 三个，访问不受影响；只是列表里显示的名字不是域名。

## 八、其他踩过的坑

- **中文字体**：服务器原本无 CJK 字体，译文渲染成方框，已装 `google-noto-sans-cjk-ttc-fonts`。
- **端口 8080**：原本被 IOPaint 占用，现在随 aishiping 一起释放；应用仍固定在 18080，避免和以后的东西撞。
- **上传体积**：Nginx 全局 `client_max_body_size 50m`，应用侧限 10MB。
- **构建**：`mvnw.cmd` 需 `JAVA_HOME` 指向 JDK 27（本机 `C:\Users\ligua\.jdks\openjdk-27.0.1.1`）；
  项目根要有 `logs/` 目录（pom 里 `-Xlog:gc*:file=logs/gc.log` 缺目录会启动失败）；
  `java -jar` 时 pom 里的 jvmArguments 不生效，以 systemd 里的参数为准。
- **GitHub 下载**：GitHub 直连约 20KB/s，JDK 与 acme.sh 都走 `https://ghfast.top/` 代理下载。

## 九、2026-11-30 迁到新服务器 8.163.89.253（旧机已过期释放）

### 机器与入口

| 项 | 值 |
| --- | --- |
| IP | `8.163.89.253`（阿里云 ECS，Alibaba Cloud Linux 3，2 vCPU / **1.8GB 物理内存** / 1GB swap / 40GB 盘） |
| 面板 | `https://8.163.89.253:1314/login`（宝塔 9.2.0，**只开 HTTPS**，原 8888 已关闭；用 http 访问会连接重置） |
| SSH | `ssh -i C:\Users\ligua\.ssh\bt_hupl root@8.163.89.253`（已授权 `doubao-deploy` 公钥） |
| 正式入口 | `https://www.taolu.xin/`、`https://taolu.xin/`（新机 acme.sh 签发并托管，Let's Encrypt ECC，SAN 含两域名，当前有效期至 2027-02-28，自动续期） |
| IP 兜底 | `http://8.163.89.253/`（不跳转，无证书告警） |
| 应用 | `127.0.0.1:18080`，systemd 单元 `image-translator.service`（已 enable） |

### 与新机相关的路径

- 应用目录 `/www/wwwroot/image-translator/`（`app/app.jar`、`config/application.properties`、`models/`、`logs/`、`data/apikey/`、`acme/`）
- JRE 27 `/www/server/java27/jre`（Temurin 27.0.1.1+4，经 ghfast 下载）
- Nginx 站点 `/www/server/panel/vhost/nginx/taolu.xin.conf`（80 域名跳 HTTPS + 80 IP 直连 + 443 反代）
- 证书 `/www/server/panel/vhost/cert/taolu.xin/{fullchain,privkey}.pem`（acme.sh 签发并安装，旧机证书备份在 `/root/backup-cert-20261130`）
- **注意**：站点是手工写入 Nginx 的，没有在宝塔「网站」里建记录，所以面板网站列表是空的；站点本身正常。

### JVM 参数（比旧机宽）

```text
-Xms320m -Xmx640m -XX:MaxMetaspaceSize=160m -XX:MaxDirectMemorySize=160m -XX:+UseSerialGC
MemoryHigh=1300M  MemoryMax=1600M  MemorySwapMax=1500M
```

（1G 堆时 RSS 涨到 1.35GB、整机只剩 167MB 可用；收到 640m 后空闲内存回到 1GB 左右，
实测普通商品图翻译正常，LaMa 见下方实测记录。）

`lama.max-side` 仍保持 512（CPU 还是 2 核，调大只会更慢），`lama.enabled=true`。

### DNS 与证书（2026-11-30 已收尾）

- 域名解析已在阿里云云解析里清理：`www.taolu.xin` 与 `taolu.xin` **只剩 `8.163.89.253` 一条 A 记录**。
- 旧机 39.107.28.88 已到期释放，无需再登录或处理。
- 新机已用 acme.sh 正式签发证书（webroot 模式，ECC-256，SAN 含两域名），
  当前有效期 **2026-11-30 → 2027-02-28**，并已 `--install-cert` 到
  `/www/server/panel/vhost/cert/taolu.xin/`，reloadcmd 为 `nginx -s reload`。
- 自动续期：acme.sh 已装 cron（`32 3,9,15,21 * * * acme.sh --cron`），到期前会自动续并 reload。
  手动检查：`/root/.acme.sh/acme.sh --cron --home /root/.acme.sh --force`（不加 --force 只跑到期任务）。
- 旧机证书备份留在 `/root/backup-cert-20261130/`。

### 发布

`deploy/update.ps1` 默认只更新新机：

```powershell
.\deploy\update.ps1                     # 8.163.89.253
```

脚本会构建、校验远端 MD5、备份旧 jar、重启并轮询 `/api/health`。

### Open API 管理令牌

`apikey.admin-token` 写在 8.163.89.253 的
`config/application.properties` 里，调用管理接口需带 `X-Admin-Token` 头：

```bash
curl -H "X-Admin-Token: <token>" https://www.taolu.xin/api/admin/keys
```

### 备案号展示（2026-11-30）

首页页脚已按备案要求展示 **湘ICP备2026052228号**，并链接工信部备案系统：

```html
<footer class="foot">
  <div>AI 图片翻译 · 译文由 AI 生成，请自行校对关键信息</div>
  <div class="beian"><a href="https://beian.miit.gov.cn/" target="_blank" rel="noopener noreferrer">湘ICP备2026052228号</a></div>
</footer>
```

源码位置 `src/main/resources/static/index.html`（约 647 行），改完必须重新打包发布（静态资源在 jar 内）。
`deploy/update.ps1` 已加发布前自检：扫描 jar 内所有 `.class`，发现 `Unresolved compilation` 直接拒发
（IDE 增量编译可能产出这种“能打包、一启动就崩”的类）。

