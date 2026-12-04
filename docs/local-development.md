# TaxiAgent 本地启动

使用 Docker Desktop、Python 3.9+、Java 21 和 Maven。四个服务由根目录的 `compose.yaml` 管理，Spring Boot 在宿主机运行。所有命令在所选 Git 工作区根目录执行。2026-11-04 已恢复本地四个服务、保留数据升级现有库并重新启动新版后端。

## 地址与数据

| 服务 | 本机地址 | 数据库 / 用户 |
| --- | --- | --- |
| MySQL 8.0 | `127.0.0.1:13306` | `taxi_agent` / `taxi_agent` |
| Redis 7 | `127.0.0.1:16379` | DB 0，启用密码与 AOF |
| MongoDB 7 | `127.0.0.1:17017` | `taxi_agent` / `taxi_agent`，认证库同名 |
| Elasticsearch 8.18.8 + IK | `http://127.0.0.1:19200` | `qa_knowledge_base` / `elastic` |
| 应用 | `http://127.0.0.1:8080` | Spring profile：`local` |
| 独立前端 | `http://127.0.0.1:5173` | Python 固定代理到 Java 8080 |

Compose 项目名为 `taxiagent-local`，数据保存在同名前缀的独立 Docker 数据卷中。关闭服务不会删除数据。四个服务总内存上限为 4.5 GiB，应用另需约 1 GiB。

## 首次准备

生成随机凭据和本地 Spring 配置：

```bash
python3 scripts/prepare-local.py
```

脚本生成 `.env.local` 与 `src/main/resources/application-local.yaml`，两者均被 Git 忽略。再次运行会复用 `.env.local` 中的密码。已有数据卷时应保留该文件，否则新密码不会自动改写数据库账号密码。

`local` profile 覆盖四个基础服务及应用监听地址。模型、天气、高德与邮件凭据放在 Git 忽略的私有配置中；本轮使用 `.local/application-runtime.yaml`，通过 `spring.config.additional-location` 显式载入。仓库里的 `application.yaml` 仍保留示例凭据，不能直接用来调用外部服务。当前分类模型由 `chat.routing.model` 配置，默认 `qwen-plus`。

2026-10-08 至 09 的历史外部接入实测与 2026-11-04 的数据库、业务、原文检索及前端联调分别对应不同代码基线，不要混用两轮结果。修改打包内的配置后，需要重新打包并重启已有 JAR。

下载与 Elasticsearch 完全同版本的 IK 插件，再校验 Compose：

```bash
curl -fL --retry 3 -o infra/elasticsearch/elasticsearch-analysis-ik-8.18.8.zip https://release.infinilabs.com/analysis-ik/stable/elasticsearch-analysis-ik-8.18.8.zip
docker compose --env-file .env.local config --quiet
```

本轮 WSL 的 `docker` shim 不可用，实际使用 Docker Desktop 的 `docker.exe` 执行上述 Compose 命令。只操作 `taxiagent-local` 项目及其独立端口，不影响宿主机同类服务或其他 Compose 项目。

插件包被 Git 忽略。Docker 构建从本地包安装插件，`QaDocument` 中的 `ik_smart` 和 1024 维向量因此可以按原设计使用。

## 启动与初始化

```bash
docker compose --env-file .env.local up -d --build --wait --wait-timeout 900
docker compose --env-file .env.local exec -T elasticsearch bash /opt/taxiagent/init.sh
mvn spring-boot:run -Dspring-boot.run.profiles=local
```

MySQL 仅在空数据卷首次启动时执行 `init.sql` 和 `bus_citycode.sql`，当前脚本分别创建 28 张业务表与 1 张城市代码表。MongoDB 同样仅首次创建业务账号与 `order_routes` 集合。Elasticsearch 初始化脚本创建缺失的 FAQ 索引；原文片段索引由应用构建组件校验或建立，需要相应权限。

已有数据卷不会因为 SQL 文件更新而自动升级，须按 [九个迁移脚本](context-memory.md#数据迁移与验证) 的顺序执行尚未应用的部分；新库使用最新 init.sql 后，不再重复执行这些迁移。缺少必需表或状态版本种子时，应用启动检查会失败。

业务迁移前先只读核对司机是否持有多笔状态 20/30/40 的未结束订单，处理历史冲突后统一切换所有业务写实例。迁移为已有状态 10/20/50 的订单保存一次立即核对待办，工作器按实际锚点重新计算截止，详见 [业务迁移](business-consistency.md#部署迁移)。本轮旧库用户、订单和工单均为空，已先备份，再依用户批准执行九个脚本；29 张表和原有 694 条城市代码均已核对。当前本地库不再重复执行这些迁移。

Docker Desktop 首次初始化 MySQL 可能需要数分钟，因此预留最多 15 分钟等待。已完成初始化的数据卷在下次启动时会直接复用。在 IDEA 中启动时，将运行配置的 Active profiles 设为 `local`。

也可构建 JAR 后启动：

```bash
mvn -DskipTests package
java -Xms128m -Xmx1g -jar target/TaxiAgent-0.0.1-SNAPSHOT.jar --spring.profiles.active=local
```

本轮实际运行命令还载入外部服务私有配置：

```bash
java -Xms128m -Xmx1g -jar target/TaxiAgent-0.0.1-SNAPSHOT.jar --spring.profiles.active=local --spring.config.additional-location=file:.local/application-runtime.yaml
```

更新已运行的 JAR 时，先核对 `.local/application.pid` 对应的应用并优雅停止，再打包；等待 Maven 明确成功且 JAR 校验通过后才启动，避免运行中的归档被覆盖。Python 前端代理和数据库可以继续运行。

JAR 会包含构建时的本地配置，应保留在当前机器，不作为包含凭据的文件提交或分发。

## 使用前端

后端启动后打开 <http://127.0.0.1:8080/>，根路径提供出行与管理工作台。静态资源在 `src/main/resources/static/`，与 Java 一起打包。

独立开发时可以运行：

```bash
python3 frontend/server.py
```

打开 <http://127.0.0.1:5173>，默认代理到 `http://127.0.0.1:8080`。普通用户支持用户名/邮箱及验证码登录；司机、客服、管理员填写用户名并选择对应入口。后台账号需要由管理员创建。功能与前端回归边界见[前端说明](../frontend/README.md)。

本轮已初始化 `local_admin`、`local_user`、`local_support`、`local_driver`；用户名、密码和用户号保存在本机 Git 忽略文件 `.local/validation-accounts.json`，未写入公开文档。界面中分别选择管理员、普通用户、客服、司机入口。

## 检查与停止

```bash
docker compose --env-file .env.local ps
curl 'http://127.0.0.1:8080/auth/username/available?username=local_probe'
```

根路径 `/` 是工作台入口。用户名可用性接口正常返回表示 HTTP 与 Redis 链路可用；各服务的 Compose 健康检查负责验证数据库连接。前端静态页面加载成功只证明资源可访问，业务功能仍需登录和真实服务联调。

当前本机数据库已由旧版 11 张表升级为 28 张业务表加 1 张城市代码表，694 条城市代码保留。升级前备份为 `.local/taxi_agent_before_upgrade_20261104.sql.gz`，审核清单与迁移结果分别在 `.local/database-upgrade-review.json`、`.local/database-migration-results.json`。这些文件、验收账号及运行日志都由 Git 忽略。应用使用 `.local/application.log` / `.local/application.pid`，前端使用 `.local/frontend.pid`；进程是否仍存在以本机状态为准。

前台启动的应用使用 `Ctrl+C` 停止；基础服务使用以下命令停止，数据卷保留：

```bash
docker compose --env-file .env.local stop
```

## 配置依据

- [MySQL 官方镜像：账号与首次初始化](https://github.com/docker-library/docs/blob/master/mysql/README.md)
- [MongoDB 官方镜像：认证与首次初始化](https://github.com/docker-library/docs/blob/master/mongo/README.md)
- [Elasticsearch 8.18 Docker 配置](https://www.elastic.co/guide/en/elasticsearch/reference/8.18/docker.html)
- [IK 官方安装说明：插件版本须匹配 Elasticsearch](https://github.com/infinilabs/analysis-ik)
