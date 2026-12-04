#!/usr/bin/env python3
"""生成 Compose 与 Spring local profile 共用的本地凭据，不改动 application.yaml 中的外部服务配置。"""

from pathlib import Path
import re
import secrets


ROOT = Path(__file__).resolve().parents[1]
ENV_FILE = ROOT / ".env.local"
PROFILE_FILE = ROOT / "src/main/resources/application-local.yaml"
SECRET_NAMES = (
    "MYSQL_ROOT_PASSWORD",
    "MYSQL_PASSWORD",
    "REDIS_PASSWORD",
    "MONGO_INITDB_ROOT_PASSWORD",
    "TAXI_MONGO_PASSWORD",
    "ELASTIC_PASSWORD",
)


def write_private_file(path: Path, content: str) -> None:
    """写入 Git 忽略的 UTF-8 配置，并拒绝通过符号链接覆盖其他文件。"""
    if path.is_symlink():
        raise ValueError(f"拒绝写入符号链接：{path.name}")
    with path.open("w", encoding="utf-8", newline="\n") as output:
        output.write(content)
    path.chmod(0o600)


def load_or_create_secrets() -> dict[str, str]:
    """复用已有密码；严格校验本地文件，避免重新生成密码导致持久化数据库无法登录。"""
    if ENV_FILE.is_symlink():
        raise ValueError(".env.local 不能是符号链接")
    if not ENV_FILE.exists():
        if PROFILE_FILE.exists():
            raise ValueError("已有 application-local.yaml，但缺少 .env.local；请先核对已有数据库凭据")
        values = {name: secrets.token_hex(24) for name in SECRET_NAMES}
        content = "# 本机数据库凭据，由 scripts/prepare-local.py 生成；禁止提交。\n"
        content += "".join(f"{name}={values[name]}\n" for name in SECRET_NAMES)
        write_private_file(ENV_FILE, content)
        return values

    if ENV_FILE.stat().st_size > 4096:
        raise ValueError(".env.local 超出允许长度")
    values = {}
    for line in ENV_FILE.read_text(encoding="utf-8").splitlines():
        if not line or line.startswith("#"):
            continue
        name, separator, value = line.partition("=")
        if separator != "=" or name not in SECRET_NAMES or name in values:
            raise ValueError(".env.local 含未知、重复或格式错误的配置项")
        if re.fullmatch(r"[a-f0-9]{48}", value) is None:
            raise ValueError(f"{name} 必须为生成的 48 位十六进制密码")
        values[name] = value
    if set(values) != set(SECRET_NAMES):
        raise ValueError(".env.local 缺少数据库凭据")
    return values


def main() -> None:
    """将四个本地服务的地址和凭据写入独立 profile，供 Maven 或 JAR 启动时加载。"""
    values = load_or_create_secrets()
    profile = f"""# 本机基础设施配置，由 scripts/prepare-local.py 生成；禁止提交。
# 通过 --spring.profiles.active=local 加载，与 application.yaml 合并。
spring:
  datasource:
    url: "jdbc:mysql://127.0.0.1:13306/taxi_agent?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&useSSL=false"
    username: taxi_agent
    password: "{values['MYSQL_PASSWORD']}"
  elasticsearch:
    uris: http://127.0.0.1:19200
    username: elastic
    password: "{values['ELASTIC_PASSWORD']}"
  data:
    redis:
      host: 127.0.0.1
      port: 16379
      password: "{values['REDIS_PASSWORD']}"
      database: 0
    mongodb:
      uri: "mongodb://taxi_agent:{values['TAXI_MONGO_PASSWORD']}@127.0.0.1:17017/taxi_agent?authSource=taxi_agent"
server:
  address: 127.0.0.1
  port: 8080
"""
    write_private_file(PROFILE_FILE, profile)
    print("本地配置已就绪：.env.local、src/main/resources/application-local.yaml（密码不输出）。")


if __name__ == "__main__":
    main()
