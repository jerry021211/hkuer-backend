# HKUloop (`hkuloop.com`) 生产部署指南

适用于 **中国香港轻量应用服务器（推荐 2C4G，Ubuntu 22.04/24.04 LTS）**，免 ICP 备案，香港与内地均可直连访问。

---

## 1. 购买域名与 DNS 解析
1. 在 Cloudflare Registrar / Porkbun / Spaceship 注册 `hkuloop.com`。
2. 推荐使用 Cloudflare 托管 DNS，添加两条 **A 记录** 指向你的香港服务器公网 IP：
   - `@` (`hkuloop.com`) → `<你的服务器IP>`（**关闭代理 / 灰云 DNS Only**，避免免费版 Cloudflare 绕道美西拖慢内地访问）
   - `www` (`www.hkuloop.com`) → `<你的服务器IP>`（灰云 DNS Only）

---

## 2. 服务器基础环境安装（Ubuntu）
```bash
sudo apt update && sudo apt install -y openjdk-21-jre-headless mysql-server redis-server rabbitmq-server nginx certbot python3-certbot-nginx

# 建议为 2C4G 主机挂 2G Swap 防内存峰值
sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile && sudo mkswap /swapfile && sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab

# 创建运行用户与目录
sudo useradd -r -s /usr/sbin/nologin hkuloop
sudo mkdir -p /opt/hkuloop/backend /opt/hkuloop/frontend /etc/hkuloop /var/log/hkuloop /var/www/certbot
sudo chown -R hkuloop:hkuloop /opt/hkuloop /var/log/hkuloop
```

### 初始化 MySQL 数据库
```sql
CREATE DATABASE hkuloop_prod CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE USER 'hkuloop'@'127.0.0.1' IDENTIFIED BY '你的强密码';
GRANT ALL PRIVILEGES ON hkuloop_prod.* TO 'hkuloop'@'127.0.0.1';
FLUSH PRIVILEGES;
```
> 后端启动时 Flyway 会自动执行 `V001`–`V017` 全量建表与索引迁移。

---

## 3. 配置后端与部署 JAR
1. 本地打包后端（JDK 21）：
   ```powershell
   mvn -DskipTests clean package
   ```
   将 `target/hkuer-0.0.1-SNAPSHOT.jar` 上传到服务器 `/opt/hkuloop/backend/hkuer.jar`。
2. 复制 `deploy/application-prod.properties.example` 到 `/etc/hkuloop/application-prod.properties`，填写真实数据库、Redis、RabbitMQ、JWT 密钥（`openssl rand -base64 48`）及阿里云密钥，并限制权限：
   ```bash
   sudo chmod 600 /etc/hkuloop/application-prod.properties
   sudo chown hkuloop:hkuloop /etc/hkuloop/application-prod.properties
   ```
3. 安装并启动 systemd 服务：
   ```bash
   sudo cp deploy/hkuloop-backend.service /etc/systemd/system/
   sudo systemctl daemon-reload
   sudo systemctl enable --now hkuloop-backend
   sudo journalctl -u hkuloop-backend -f
   ```

---

## 4. 部署前端与配置 HTTPS
1. 本地打包前端：
   ```powershell
   npm ci && npm run build
   ```
   将 `dist/` 目录上传到 `/opt/hkuloop/frontend/dist`。
2. 先用 Certbot 申请免费 TLS 证书：
   ```bash
   sudo certbot certonly --nginx -d hkuloop.com -d www.hkuloop.com
   ```
3. 放入 Nginx 配置并重载：
   ```bash
   sudo cp deploy/nginx-hkuloop.conf /etc/nginx/sites-available/hkuloop.conf
   sudo ln -sf /etc/nginx/sites-available/hkuloop.conf /etc/nginx/sites-enabled/hkuloop.conf
   sudo rm -f /etc/nginx/sites-enabled/default
   sudo nginx -t && sudo systemctl reload nginx
   ```

---

## 5. 上线冒烟验收清单
1. 访问 `http://hkuloop.com` 和 `https://www.hkuloop.com`，确认均 301 跳转到 `https://hkuloop.com` 且绿锁有效。
2. 注册新账号（收到 `HKUloop 注册验证码` 邮件）→ 登录 → 刷新页面保持登录状态 → 核对浏览器 `mesh_access_token`、`mesh_refresh_token`、`XSRF-TOKEN` 均有 `Secure` 属性。
3. 发帖 → 审核通过 → 点赞/收藏/评论 → 刷新页面计数即时更新。
4. 私信发起、收发消息、未读角标亮起与已读清零。
5. 管理员账号进入 `https://hkuloop.com/admin` 验证治理功能正常。
6. 访问任意不存在路径（如 `https://hkuloop.com/nope`），确认显示 404 引导页而非白屏。
