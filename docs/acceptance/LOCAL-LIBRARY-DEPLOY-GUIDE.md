# Legado Server 本地书库部署、升级与回滚指南

本文档面向通过 Docker Compose 部署 `ghcr.io/lwhx/legado-server` 并挂载大容量本地小说目录（`/books`）的生产环境。

---

## 一、目录结构与权限设置

宿主机建议准备以下目录结构：

```text
/srv/legado/
├── docker-compose.yml
├── .env
├── data/          # 数据库、设置、封面、可重建缓存（需可写）
└── books/         # 原始小说文件（容器内只读挂载 :ro）
    ├── 玄幻小说/
    ├── 都市小说/
    └── ...
```

### 权限说明（非 root 运行）
容器内以系统非 root 用户 `legado` 运行：
- `/data`：启动脚本 `entrypoint.sh` 会自动修正属主权限，宿主机只需保证目录存在即可。
- `/books`：只读挂载，宿主机只需对其他用户开放读与遍历权限（禁止写权限）：

```bash
mkdir -p ./data ./books
chmod -R a+rX ./books
```

---

## 二、全新部署（Docker Compose）

1. 在部署目录创建 `.env`（**不要提交到 Git**）：

```bash
ADMIN_PASSWORD=your_strong_password_at_least_12_chars
```

2. 使用仓库根目录的 `compose.server.yml`（或保存为 `docker-compose.yml`）：

```yaml
services:
  legado-server:
    image: ghcr.io/lwhx/legado-server:latest
    container_name: legado-server
    restart: unless-stopped
    ports:
      - "8080:8080"
    volumes:
      - ./data:/data
      - ./books:/books:ro
    environment:
      TZ: Asia/Shanghai
      ADMIN_PASSWORD: "${ADMIN_PASSWORD}"
      LEGADO_SECURE_COOKIES: "true"
      LEGADO_BOOKS_DIR: "/books"
      JAVA_TOOL_OPTIONS: "-Xms512m -Xmx4g"
    mem_limit: 6g
    healthcheck:
      test: ["CMD-SHELL", "curl -fsS http://127.0.0.1:8080/healthz || exit 1"]
      interval: 30s
      timeout: 5s
      retries: 3
      start_period: 25s
```

3. 启动并确认健康状态：

```bash
docker compose up -d
docker compose ps
curl -s http://127.0.0.1:8080/healthz
```

4. 登录网页后台 → 点击顶部导航栏 **「本地书库」** → 点击 **「增量扫描」**（或在「书库设置」中调整并发数、解析模式、单本大小上限、自动扫描间隔等，所有业务参数保存后实时生效，无需再改 Docker Compose）。

> **兼容性提示**：未挂载 `/books` 目录时，服务仍可正常启动，原有书架、书源、WebDAV、网页上传小说等功能不受任何影响。

---

## 三、旧版本无缝升级教程（含旧版 Docker 命名卷兼容）

### 情况 A：原部署使用旧版 Docker 命名卷（`legado-data:/data`）

早期版本的 `compose.server.yml` 默认使用命名卷 `legado-data:/data`，如果直接切换为 `./data:/data` 会挂载到一个全新的空目录。提供两种安全升级方案：

- **方案 1（零迁移，直接沿用旧命名卷）**：旧版 `compose.server.yml` 声明了项目作用域命名卷 `legado-data`（Docker 实际卷名为 `<部署目录名>_legado-data`）。在**原部署目录**下直接使用内置的 `compose.legacy-volume.yml` 即可无缝挂载旧卷（若目录曾更名，先执行 `docker volume ls | grep legado-data` 查出原项目名，再加 `-p <原项目名>`）：
  ```bash
  docker compose -f compose.server.yml -f compose.legacy-volume.yml pull
  docker compose -f compose.server.yml -f compose.legacy-volume.yml up -d
  ```
- **方案 2（推荐，将命名卷一次性迁移到宿主机 `./data` 目录）**：
  ```bash
  # 1. 停止旧容器并查看实际命名卷名称（常见为 <目录名>_legado-data）
  docker compose stop
  docker volume ls | grep legado-data
  # 2. 创建宿主机目录并把命名卷内数据完整拷出（将 LEGACY_VOL 替换为上一步查到的实际卷名）
  mkdir -p ./data ./books
  LEGACY_VOL="legado-server_legado-data"
  docker run --rm -v "${LEGACY_VOL}:/from:ro" -v "$(pwd)/data":/to alpine sh -c "cp -a /from/. /to/"
  # 3. 确认 legado.sqlite 已存在后再使用新版 compose.server.yml 启动
  ls -lh ./data/legado.sqlite
  docker compose -f compose.server.yml pull
  docker compose -f compose.server.yml up -d
  ```

### 情况 B：原部署已使用宿主机目录挂载（`./data:/data`）

1. **手动额外备份一次数据目录**（推荐）：

```bash
docker compose stop
cp -a ./data/legado.sqlite ./data/legado.sqlite.manual-$(date +%Y%m%d%H%M%S).bak
```

> **强安全保障（Fail-Closed 备份）**：程序首次从旧版本 SQLite 数据库启动时，会在建表迁移前自动通过 `VACUUM INTO` 生成一致性快照备份 `legado.sqlite.pre-local-library-<timestamp>.bak`。**若备份因磁盘空间不足、目录只读或权限错误而失败，程序会立即中止自动迁移并退出，绝不破坏原有数据库。**

2. **在 `docker-compose.yml` 中增加 `./books:/books:ro` 挂载并切换镜像**：

```bash
chmod -R a+rX ./books
docker compose pull
docker compose up -d
docker compose logs -f --tail=100
```

3. **验证原有数据**：
   - 登录网页后检查「书架」「书源」「书签」「订阅」「规则」「文件」数据完整。
   - 若升级后浏览器仍显示旧版导航栏，点击右上角菜单「检查系统更新」或强制刷新（PWA Service Worker 更新）。

---

## 四、数据库备份与回滚方案

### 定期一致性备份（热备，无需停机）

```bash
sqlite3 ./data/legado.sqlite "VACUUM INTO './data/backup-$(date +%Y%m%d).sqlite';"
```

### 回滚到上一版本镜像与数据库

1. 停止当前容器：

```bash
docker compose down
```

2. 恢复升级前数据库备份（如自动生成的 `.pre-local-library-*.bak` 或手动备份）：

```bash
rm -f ./data/legado.sqlite-wal ./data/legado.sqlite-shm
cp ./data/legado.sqlite.pre-local-library-<timestamp>.bak ./data/legado.sqlite
```

3. 在 `docker-compose.yml` 中将镜像标签固定为历史版本或 Commit SHA（例如 `ghcr.io/lwhx/legado-server:sha-xxxxxxx` 或 `ghcr.io/lwhx/legado-server:0.2.1`），再启动：

```bash
docker compose up -d
```

---

## 五、反向代理（Nginx）要点

若通过 HTTPS 域名反代，确保：
- `LEGADO_SECURE_COOKIES: "true"`
- 为 SSE 进度流 `/api/local-library/tasks/stream` 与 WebSocket 保留 `proxy_buffering off;` 与 `proxy_read_timeout 3600s;`
- 若仍需通过网页上传大本小说，调整 `client_max_body_size 200m;`
