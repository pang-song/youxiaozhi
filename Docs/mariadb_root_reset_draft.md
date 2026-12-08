# MariaDB root 免密重置（课程 demo 环境）

> 状态：draft / 待执行
> 目标机：本机 MariaDB 13.0.2（systemd 服务 `mariadb`，datadir `/var/lib/mysql`，socket `/run/mysqld/mysqld.sock`）
> 注意：以下命令需要 sudo，由你执行；我不自行提权。

---

## 0. 先选目标状态

| 方案 | root 认证方式 | 我能否直接连 | 安全性 | 建议 |
|---|---|---|---|---|
| **A（推荐）** | root 走 `unix_socket`（`sudo mariadb` 免密） | 用专用 `knowcache` 用户连 | 好 | ✅ |
| B | root 空密码，允许 TCP `127.0.0.1` | 可以 | 差（本机任意进程可拿 root） | 仅当你坚持 |

方案 A 已经能满足开发：我拿到 `knowcache` 用户的库级全部权限，建表/改表/导入/查询都够；root 只留给你做系统级操作。

---

## 1. 备份（先做，30 秒）

```bash
sudo systemctl stop mariadb
sudo cp -a /var/lib/mysql "/var/lib/mysql.bak.$(date +%F-%H%M)"
sudo systemctl start mariadb
```

`/var/lib/mysql` 通常几百 MB，磁盘够。

---

## 2. 进入 skip-grant-tables（两种方案共用）

```bash
sudo systemctl stop mariadb

# 仅本地 socket，不开 TCP；跳过权限表
sudo mariadbd --user=mysql --skip-grant-tables --skip-networking \
  --socket=/run/mysqld/mysqld.sock \
  --pid-file=/run/mysqld/mysqld-reset.pid &

sleep 3
sudo mariadb --socket=/run/mysqld/mysqld.sock -uroot
```

看到 `MariaDB [(none)]>` 即成功。

> 如果提示 socket 不存在：确认 `/run/mysqld` 存在且属主是 mysql：
> `sudo install -d -o mysql -g mysql /run/mysqld`
>
> 如果 3306 还被旧进程占用：`sudo ss -ltnp | grep 3306` 确认服务真的停了。

---

## 3. 方案 A：root 改 unix_socket + 建应用用户

在 `mariadb>` 里执行：

```sql
FLUSH PRIVILEGES;

-- root 只允许本机 root 系统用户通过 socket 登录
ALTER USER 'root'@'localhost' IDENTIFIED VIA unix_socket;

-- 应用库与用户（密码自己换掉）
CREATE DATABASE IF NOT EXISTS knowcache
  CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE USER IF NOT EXISTS 'knowcache'@'localhost' IDENTIFIED BY '换成你的密码';
CREATE USER IF NOT EXISTS 'knowcache'@'127.0.0.1' IDENTIFIED BY '换成你的密码';

GRANT ALL PRIVILEGES ON knowcache.* TO 'knowcache'@'localhost';
GRANT ALL PRIVILEGES ON knowcache.* TO 'knowcache'@'127.0.0.1';

FLUSH PRIVILEGES;
```

退出并关掉临时实例：

```bash
sudo mariadb-admin --socket=/run/mysqld/mysqld.sock shutdown
# 若没退出：
# sudo pkill -f 'mariadbd.*skip-grant-tables'

sudo systemctl start mariadb
```

验证：

```bash
sudo mariadb -e "SELECT User,Host,plugin FROM mysql.user WHERE User IN ('root','knowcache');"
mariadb -h127.0.0.1 -uknowcache -p'你的密码' -e "SELECT 1; SHOW DATABASES;"
```

`root` 的 plugin 应为 `unix_socket`；`knowcache` 应为 `mysql_native_password`（或 `ed25519`，取决于你的配置）。

---

## 4. 方案 B：root 空密码 + TCP（仅在需要时）

重复第 2 步进入 skip-grant-tables，然后：

```sql
FLUSH PRIVILEGES;
ALTER USER 'root'@'localhost' IDENTIFIED BY '';
FLUSH PRIVILEGES;
```

退出、关临时实例、启动服务，验证：

```bash
mariadb -h127.0.0.1 -uroot -e "SELECT 1;"
```

安全边界（必须做）：
- 确认只监听本机：`/etc/my.cnf.d/server.cnf` 里 `bind-address=127.0.0.1`（当前是注释状态，默认也是 localhost；显式写上更稳）；
- 不要把 3306 暴露到局域网；
- 这只是 demo 机，别在这台机器上放真实数据。

```bash
grep -n 'bind-address' /etc/my.cnf.d/server.cnf
# 如需修改：
# sudo sed -i 's/^#bind-address=.*/bind-address=127.0.0.1/' /etc/my.cnf.d/server.cnf
# sudo systemctl restart mariadb
```

---

## 5. 回滚

如果改坏了：

```bash
sudo systemctl stop mariadb
sudo rm -rf /var/lib/mysql
sudo mv /var/lib/mysql.bak.YYYY-MM-DD-HHMM /var/lib/mysql
sudo systemctl start mariadb
```

---

## 6. 我这边需要的信息

方案 A 只需要你告诉我：`knowcache` 用户的密码（我写进 `.env`，`.env` 进 `.gitignore`）。
方案 B 则不需要密码，我直接 `-h127.0.0.1 -uroot` 连接。

拿到后我会立刻：
1. 执行 `deploy/sql/01_schema.sql`（含 `VECTOR(1024)` 与 `VECTOR INDEX`）；
2. 用 `--limit=2000` 导入 Redis 文档子集；
3. 跑一条 SQL 验证向量检索与 FULLTEXT 都走索引。

---

## 7. 关于 "为什么不用 SQLite"

你的 KISS 直觉是对的，但对**这个**项目不划算：

| 维度 | MariaDB 13（现状） | SQLite + sqlite-vec |
|---|---|---|
| 安装 | 已装、已跑 | 要装扩展原生库 + JDBC 加载扩展 |
| 向量索引 | 原生 HNSW（`VECTOR INDEX`） | `vec0` 虚拟表，扩展；ANN 能力弱于 HNSW |
| 全文检索 | 内置 `FULLTEXT` | FTS5（需编译选项，通常有） |
| 23k×1024 检索 | 已验证走索引 | 可用，但需自己管扩展与向量序列化 |
| 并发 | 多连接读写 | 单写者，演示够用 |
| 与需求文档 | "MySQL 8" 近似 | 偏离较大 |
| JdbcTemplate（spring-jdbc） | 标准 JDBC，无方言依赖 | 同样可用，SQL 手写 |

结论：**这个项目继续用 MariaDB**——它已经在跑，向量和全文都验证过了，换成 SQLite 反而多一个原生扩展和一个 JDBC 加载环节。
SQLite 更适合"没有向量检索需求"的小工具；以后单机小项目要存结构化数据，SQLite 确实是首选。
