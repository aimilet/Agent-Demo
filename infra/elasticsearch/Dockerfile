# 提供与 Java 客户端版本一致的 Elasticsearch，以及 QaDocument 所需的 IK 分词器。
FROM docker.elastic.co/elasticsearch/elasticsearch:8.18.8

COPY elasticsearch-analysis-ik-8.18.8.zip /tmp/elasticsearch-analysis-ik-8.18.8.zip
RUN bin/elasticsearch-plugin install --batch file:///tmp/elasticsearch-analysis-ik-8.18.8.zip
