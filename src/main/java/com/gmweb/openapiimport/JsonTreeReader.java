package com.gmweb.openapiimport;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 严格 JSON（RFC 8259）→ OpenApiNode。Jackson 流式默认关闭注释/非引号等宽松特性；
 * 深度、同层重复键在建树时检查并产出安全诊断（键仅以 keyDigest 出现）。
 */
final class JsonTreeReader {

    private final OpenApiParseLimits limits;
    private final JsonFactory factory;

    JsonTreeReader(OpenApiParseLimits limits) {
        this.limits = limits;
        this.factory = new JsonFactory();
    }

    OpenApiNode read(char[] content) {
        try (JsonParser parser = factory.createParser(content)) {
            JsonToken token = parser.nextToken();
            if (token == null) {
                throw new OpenApiParseException(OpenApiDiagnostic.of(
                        OpenApiErrorCode.OPENAPI_INPUT_NOT_JSON, 1, null));
            }
            OpenApiNode value = readValue(parser, token, 0, new ArrayList<>());
            // 严格单文档：首值之后只允许空白与 EOF；第二文档/垃圾/注释一律拒绝（CORE-INPUT-01）
            JsonToken trailing = parser.nextToken();
            if (trailing != null) {
                throw new OpenApiParseException(OpenApiDiagnostic.of(
                        OpenApiErrorCode.OPENAPI_INPUT_NOT_JSON,
                        parser.currentLocation().getLineNr(), null));
            }
            return value;
        } catch (IOException e) {
            throw new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_INPUT_NOT_JSON, safeLine(e), null));
        }
    }

    private OpenApiNode readValue(JsonParser parser, JsonToken token, int depth, List<String> path)
            throws IOException {
        int line = parser.currentLocation().getLineNr();
        switch (token) {
            case START_OBJECT:
                return readObject(parser, depth, path, line);
            case START_ARRAY:
                return readArray(parser, depth, path, line);
            case VALUE_STRING:
                return OpenApiNode.string(line, parser.getText());
            case VALUE_NUMBER_INT:
            case VALUE_NUMBER_FLOAT:
                return OpenApiNode.number(line, parser.getText());
            case VALUE_TRUE:
                return OpenApiNode.bool(line, "true");
            case VALUE_FALSE:
                return OpenApiNode.bool(line, "false");
            case VALUE_NULL:
                return OpenApiNode.nullNode(line);
            default:
                throw new OpenApiParseException(OpenApiDiagnostic.of(
                        OpenApiErrorCode.OPENAPI_INPUT_NOT_JSON, line, OpenApiNodePaths.join(path)));
        }
    }

    private OpenApiNode readObject(JsonParser parser, int depth, List<String> path, int line) throws IOException {
        checkDepth(depth, path, line);
        Map<String, OpenApiNode> fields = new LinkedHashMap<>();
        while (true) {
            JsonToken token = parser.nextToken();
            if (token == JsonToken.END_OBJECT) {
                return OpenApiNode.object(line, fields);
            }
            if (token != JsonToken.FIELD_NAME) {
                throw new OpenApiParseException(OpenApiDiagnostic.of(
                        OpenApiErrorCode.OPENAPI_INPUT_NOT_JSON, parser.currentLocation().getLineNr(),
                        OpenApiNodePaths.join(path)));
            }
            String key = parser.currentName();
            int entryIndex = fields.size();
            int keyLine = parser.currentLocation().getLineNr();
            if (fields.containsKey(key)) {
                String nodePath = OpenApiNodePaths.join(withSegment(path, OpenApiNodePaths.keySegment(key, entryIndex)));
                throw new OpenApiParseException(OpenApiDiagnostic.key(
                        OpenApiErrorCode.OPENAPI_PARSE_DUPLICATE_KEY, keyLine, nodePath,
                        OpenApiDigests.sha256Hex(key)));
            }
            JsonToken valueToken = parser.nextToken();
            path.add(OpenApiNodePaths.keySegment(key, entryIndex));
            OpenApiNode value = readValue(parser, valueToken, depth + 1, path);
            path.remove(path.size() - 1);
            fields.put(key, value);
        }
    }

    private OpenApiNode readArray(JsonParser parser, int depth, List<String> path, int line) throws IOException {
        checkDepth(depth, path, line);
        List<OpenApiNode> items = new ArrayList<>();
        while (true) {
            JsonToken token = parser.nextToken();
            if (token == JsonToken.END_ARRAY) {
                return OpenApiNode.array(line, items);
            }
            path.add(OpenApiNodePaths.indexSegment(items.size()));
            OpenApiNode item = readValue(parser, token, depth + 1, path);
            path.remove(path.size() - 1);
            items.add(item);
        }
    }

    private void checkDepth(int depth, List<String> path, int line) {
        if (depth >= limits.maxDepth()) {
            throw new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_PARSE_DEPTH_EXCEEDED, line, OpenApiNodePaths.join(path)));
        }
    }

    private static List<String> withSegment(List<String> path, String segment) {
        List<String> copy = new ArrayList<>(path);
        copy.add(segment);
        return copy;
    }

    private static Integer safeLine(IOException e) {
        if (e instanceof com.fasterxml.jackson.core.JsonProcessingException processing) {
            return processing.getLocation() != null ? processing.getLocation().getLineNr() : null;
        }
        return null;
    }
}
