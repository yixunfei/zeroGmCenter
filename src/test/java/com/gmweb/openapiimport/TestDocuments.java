package com.gmweb.openapiimport;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

/** 测试夹具与计数流助手（仅测试代码）。 */
final class TestDocuments {

    private TestDocuments() {
    }

    static final String P4_YAML = """
            openapi: 3.0.3
            info:
              title: Players
              version: "1.0"
            paths:
              /players:
                get:
                  parameters:
                    - $ref: '#/components/parameters/PageParam'
                  responses:
                    '200':
                      $ref: '#/components/responses/PlayerList'
            components:
              parameters:
                PageParam:
                  name: page
                  in: query
                  required: true
                  schema:
                    type: integer
              responses:
                PlayerList:
                  description: paged players
                  content:
                    application/json:
                      schema:
                        $ref: '#/components/schemas/PlayerPage'
              schemas:
                PlayerPage:
                  type: object
                  required: [items, has_next]
                  properties:
                    items:
                      type: array
                      items:
                        $ref: '#/components/schemas/Player'
                    has_next:
                      type: boolean
                    page:
                      type: integer
                Player:
                  type: object
                  required: [id, name]
                  properties:
                    id:
                      type: integer
                    name:
                      type: string
            """;

    /** D06 §3.2 P4 原文（含中文 description，从已接受设计逐字提取；D01 的 P4_YAML 曾把中文改写）。 */
    static final String P4_YAML_ORIGINAL = """
            openapi: 3.0.3
            info:
              title: Players
              version: "1.0"
            paths:
              /players:
                get:
                  parameters:
                    - $ref: '#/components/parameters/PageParam'
                  responses:
                    '200':
                      $ref: '#/components/responses/PlayerList'
            components:
              parameters:
                PageParam:
                  name: page
                  in: query
                  required: true
                  schema:
                    type: integer
              responses:
                PlayerList:
                  description: 分页玩家列表
                  content:
                    application/json:
                      schema:
                        $ref: '#/components/schemas/PlayerPage'
              schemas:
                PlayerPage:
                  type: object
                  required: [items, has_next]
                  properties:
                    items:
                      type: array
                      items:
                        $ref: '#/components/schemas/Player'
                    has_next:
                      type: boolean
                    page:
                      type: integer
                Player:
                  type: object
                  required: [id, name]
                  properties:
                    id:
                      type: integer
                    name:
                      type: string
            """;

    /** S0 为 string，S1…Sn 各有 a、b 两属性同时引用前一 schema 的共享引用 DAG（无循环、原始深度低）。 */
    static String sharedRefDagDoc(int depth) {
        StringBuilder s = new StringBuilder(
                "{\"openapi\":\"3.0.3\",\"paths\":{},\"components\":{\"schemas\":{");
        s.append("\"S0\":{\"type\":\"string\"}");
        for (int i = 1; i <= depth; i++) {
            String ref = "{\"$ref\":\"#/components/schemas/S" + (i - 1) + "\"}";
            s.append(",\"S").append(i).append("\":{\"type\":\"object\",\"properties\":{\"a\":")
                    .append(ref).append(",\"b\":").append(ref).append("}}");
        }
        return s.append("}}}").toString();
    }

    static final String MULTI_GET_JSON = """
            {
              "openapi": "3.0.3",
              "paths": {
                "/players": {"get": {"operationId": "listPlayers",
                  "responses": {"200": {"description": "ok"}}}},
                "/teams": {"get": {"operationId": "listTeams",
                  "responses": {"200": {"description": "ok"}}}}
              }
            }
            """;

    static final String EMPTY_PATHS_JSON = """
            {"openapi": "3.0.3", "paths": {}}
            """;

    static final String SINGLE_POST_JSON = """
            {
              "openapi": "3.0.3",
              "paths": {
                "/teams": {"post": {"operationId": "createTeam",
                  "requestBody": {"$ref": "#/components/requestBodies/TeamBody"},
                  "responses": {"201": {"description": "created"}}}}
              },
              "components": {
                "requestBodies": {"TeamBody": {"content": {"application/json": {"schema": {"type": "object"}}}}}
              }
            }
            """;

    /** 最深路径恰含 depth 个容器（含根对象）的嵌套对象 JSON。 */
    static String nestedJson(int depth) {
        int nested = depth - 1; // 根对象之外再嵌套 depth-1 层
        StringBuilder sb = new StringBuilder();
        sb.append("{\"openapi\":\"3.0.3\",\"paths\":{},\"x-nest\":");
        for (int i = 0; i < nested; i++) {
            sb.append("{\"a\":");
        }
        sb.append("1");
        for (int i = 0; i < nested; i++) {
            sb.append("}");
        }
        sb.append("}");
        return sb.toString();
    }

    static String pathsDoc(int pathCount) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"openapi\":\"3.0.3\",\"paths\":{");
        for (int i = 0; i < pathCount; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("\"/p").append(i).append("\":{\"get\":{\"responses\":{\"200\":{\"description\":\"ok\"}}}}");
        }
        sb.append("}}");
        return sb.toString();
    }

    static String schemasDoc(int schemaCount) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"openapi\":\"3.0.3\",\"paths\":{},\"components\":{\"schemas\":{");
        for (int i = 0; i < schemaCount; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("\"S").append(i).append("\":{\"type\":\"object\"}");
        }
        sb.append("}}}");
        return sb.toString();
    }

    static String propertiesDoc(int propertyCount) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"openapi\":\"3.0.3\",\"paths\":{},\"components\":{\"schemas\":{\"Big\":{\"type\":\"object\",\"properties\":{");
        for (int i = 0; i < propertyCount; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("\"f").append(i).append("\":{\"type\":\"string\"}");
        }
        sb.append("}}}}}");
        return sb.toString();
    }

    /** 单 GET operation 带 N 个内联参数的文档（用于单 operation 参数限额）。 */
    static String paramsDoc(int paramCount) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"openapi\":\"3.0.3\",\"paths\":{\"/p\":{\"get\":{\"parameters\":[");
        for (int i = 0; i < paramCount; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"name\":\"p").append(i).append("\",\"in\":\"query\",\"schema\":{\"type\":\"string\"}}");
        }
        sb.append("],\"responses\":{\"200\":{\"description\":\"ok\"}}}}}}");
        return sb.toString();
    }

    /** components.parameters 带 N 个条目的文档（用于组件参数限额）。 */
    static String componentParametersDoc(int count) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"openapi\":\"3.0.3\",\"paths\":{},\"components\":{\"parameters\":{");
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("\"P").append(i).append("\":{\"name\":\"p").append(i)
                    .append("\",\"in\":\"query\",\"schema\":{\"type\":\"string\"}}");
        }
        sb.append("}}}");
        return sb.toString();
    }

    /** 生成一个 operations 数量超限的合法形状文档。 */
    static String operationsDoc(int operationCount) {
        int paths = (operationCount + 7) / 8;
        StringBuilder sb = new StringBuilder();
        sb.append("{\"openapi\":\"3.0.3\",\"paths\":{");
        String[] methods = {"get", "post", "put", "delete", "patch", "head", "options", "trace"};
        int added = 0;
        for (int p = 0; p < paths && added < operationCount; p++) {
            if (p > 0) {
                sb.append(',');
            }
            sb.append("\"/p").append(p).append("\":{");
            for (int m = 0; m < methods.length && added < operationCount; m++) {
                if (m > 0) {
                    sb.append(',');
                }
                sb.append('"').append(methods[m]).append("\":{\"responses\":{\"200\":{\"description\":\"ok\"}}}");
                added++;
            }
            sb.append('}');
        }
        sb.append("}}");
        return sb.toString();
    }

    /** 计数读取的字节流：记录底层流被消费的字节数。 */
    static final class CountingInputStream extends InputStream {
        private final byte[] data;
        private int position;
        private long consumedFromSource;

        CountingInputStream(byte[] data) {
            this.data = data;
        }

        @Override
        public int read() {
            if (position >= data.length) {
                return -1;
            }
            position++;
            consumedFromSource++;
            return data[position - 1] & 0xFF;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            if (position >= data.length) {
                return -1;
            }
            int wanted = Math.min(length, data.length - position);
            System.arraycopy(data, position, buffer, offset, wanted);
            position += wanted;
            consumedFromSource += wanted;
            return wanted;
        }

        long consumedFromSource() {
            return consumedFromSource;
        }

        static CountingInputStream of(String text) {
            return new CountingInputStream(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    static OpenApiDocumentSource.RawInput sourceOf(String text, OpenApiParseLimits limits) {
        return OpenApiDocumentSource.fromBytes(text.getBytes(java.nio.charset.StandardCharsets.UTF_8), limits);
    }

    static OpenApiParseResult parse(String text) {
        return parse(text, OpenApiParseLimits.defaults());
    }

    static OpenApiParseResult parse(String text, OpenApiParseLimits limits) {
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return new OpenApiDocumentParser(limits).parse(new ByteArrayInputStream(bytes));
    }

    static OpenApiParseLimits limitedBytes(int maxBytes) {
        return OpenApiParseLimits.builder().maxBytes(maxBytes).build();
    }
}
