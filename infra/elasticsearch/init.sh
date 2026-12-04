#!/usr/bin/env bash
# 在 Elasticsearch 容器内创建 QaDocument 对应的知识库索引；已有索引保持原样。
set -euo pipefail

: "${ELASTIC_PASSWORD:?未配置 Elasticsearch 密码}"
index_url='http://localhost:9200/qa_knowledge_base'
curl_options=(--silent --show-error --max-time 30 --user "elastic:${ELASTIC_PASSWORD}")

# 仅在索引不存在时创建，连接或鉴权失败直接退出，避免误判为首次初始化。
status="$(curl "${curl_options[@]}" --head --output /dev/null --write-out '%{http_code}' "${index_url}")"
case "${status}" in
  200)
    printf '知识库索引已存在，保留现有数据和映射。\n'
    ;;
  404)
    curl "${curl_options[@]}" --fail-with-body --request PUT \
      --header 'Content-Type: application/json' \
      --data-binary @/opt/taxiagent/qa-knowledge-base.json "${index_url}"
    printf '\n知识库索引初始化完成。\n'
    ;;
  *)
    printf '知识库索引检查失败，HTTP 状态码：%s\n' "${status}" >&2
    exit 1
    ;;
esac
