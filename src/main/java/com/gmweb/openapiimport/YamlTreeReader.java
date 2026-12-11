package com.gmweb.openapiimport;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.composer.Composer;
import org.yaml.snakeyaml.composer.ComposerException;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeId;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.parser.ParserImpl;
import org.yaml.snakeyaml.reader.StreamReader;
import org.yaml.snakeyaml.resolver.Resolver;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * YAML 1.2 安全子集 → OpenApiNode：禁合并键、禁自定义 tag、禁别名循环、仅单文档、
 * 同层重复键拒绝；节点物化受引用预算约束（限制 alias 重用导致的展开资源增长）。
 * 不使用任何会处理远程 ref 的通用解析器行为——本类只产出内存树。
 */
final class YamlTreeReader {

    private final OpenApiParseLimits limits;

    YamlTreeReader(OpenApiParseLimits limits) {
        this.limits = limits;
    }

    OpenApiNode read(char[] content) {
        Node composed = compose(content);
        if (composed == null) {
            // 空文档 / 纯空白 / 仅注释：稳定安全诊断，而非未受控 NPE（CORE-INPUT-01）
            throw new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_INPUT_NOT_YAML, 1, null));
        }
        Materializer materializer = new Materializer();
        return materializer.materialize(composed, 0, new ArrayList<>(), new HashSet<>());
    }

    private Node compose(char[] content) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(true); // 重复键由物化器检查，以获得 keyDigest 与行号
        options.setNestingDepthLimit(limits.maxDepth());
        options.setCodePointLimit(Math.max(limits.maxBytes(), 16));
        options.setMaxAliasesForCollections(50);
        options.setAllowRecursiveKeys(false);
        try {
            ParserImpl parser = new ParserImpl(new StreamReader(new StringReader(new String(content))), options);
            Composer composer = new Composer(parser, new Yaml12CoreResolver(), options);
            return composer.getSingleNode();
        } catch (ComposerException e) {
            throw classifyComposerFailure(e);
        } catch (MarkedYAMLException e) {
            if (String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT).contains("tag")) {
                // 显式自定义 tag（如 !!python/object）在组合阶段拒绝
                throw new OpenApiParseException(OpenApiDiagnostic.of(
                        OpenApiErrorCode.OPENAPI_SHAPE_INVALID, lineOf(e), null));
            }
            throw new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_INPUT_NOT_YAML, lineOf(e), null));
        } catch (YAMLException e) {
            throw classifyYamlFailure(e);
        }
    }

    private OpenApiParseException classifyComposerFailure(YAMLException e) {
        String message = String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT);
        if (message.contains("single document")) {
            return new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_MULTI_DOC, null, null));
        }
        if (message.contains("aliases")) {
            return new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_REF_BUDGET_EXCEEDED, null, null));
        }
        if (message.contains("tag")) {
            // 自定义全局 tag（如 !!python/object）在组合阶段拒绝
            return new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_SHAPE_INVALID, null, null));
        }
        return new OpenApiParseException(OpenApiDiagnostic.of(
                OpenApiErrorCode.OPENAPI_INPUT_NOT_YAML, null, null));
    }

    private OpenApiParseException classifyYamlFailure(YAMLException e) {
        String message = String.valueOf(e.getMessage());
        if (message.contains("single document")) {
            return new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_MULTI_DOC, null, null));
        }
        if (message.contains("aliases")) {
            return new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_REF_BUDGET_EXCEEDED, null, null));
        }
        if (message.toLowerCase(java.util.Locale.ROOT).contains("tag")) {
            // 自定义 tag 在组合阶段被拒绝（TagInspector / 不允许的全局 tag）
            return new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_SHAPE_INVALID, null, null));
        }
        return new OpenApiParseException(OpenApiDiagnostic.of(
                OpenApiErrorCode.OPENAPI_INPUT_NOT_YAML, null, null));
    }

    private static Integer lineOf(MarkedYAMLException e) {
        return e.getProblemMark() != null ? e.getProblemMark().getLine() + 1 : null;
    }

    /**
     * YAML 1.2 核心隐式类型（局部安全子集，CORE-YAML12-01）：
     * yes/no/on/off 为字符串（1.1 布尔废黜）、true/false 布尔、数值按 1.2 核心正则
     * （含 0o/0x 与 .inf/.nan）、空/null/~ 为 null、时间戳等 1.1 额外类型不再隐式解析。
     * 永不返回 MERGE：合并键保持普通标量并由物化器拒绝；引号标量 implicit=false → 字符串。
     * 不改动全局解析器，仅作用于本文档组合。
     */
    private static final class Yaml12CoreResolver extends Resolver {

        private static final java.util.regex.Pattern NULL =
                java.util.regex.Pattern.compile("^(~|null|Null|NULL)$");
        private static final java.util.regex.Pattern EMPTY = java.util.regex.Pattern.compile("^$");
        private static final java.util.regex.Pattern BOOL =
                java.util.regex.Pattern.compile("^(true|True|TRUE|false|False|FALSE)$");
        private static final java.util.regex.Pattern INT =
                java.util.regex.Pattern.compile("^[-+]?[0-9]+$|^0o[0-7]+$|^0x[0-9a-fA-F]+$");
        private static final java.util.regex.Pattern FLOAT = java.util.regex.Pattern.compile(
                "^[-+]?([0-9]+(\\.[0-9]*)?|\\.[0-9]+)([eE][-+]?[0-9]+)?$|^[-+]?\\.(inf|Inf|INF)$|^\\.(nan|NaN|NAN)$");

        @Override
        public Tag resolve(NodeId kind, String value, boolean implicit) {
            if (kind != NodeId.scalar) {
                // Composer 对集合节点同样走 resolver：序列/映射保持标准集合 tag
                return kind == NodeId.sequence ? Tag.SEQ : Tag.MAP;
            }
            if (!implicit) {
                return Tag.STR;
            }
            if (EMPTY.matcher(value).matches() || NULL.matcher(value).matches()) {
                return Tag.NULL;
            }
            if (BOOL.matcher(value).matches()) {
                return Tag.BOOL;
            }
            if (INT.matcher(value).matches()) {
                return Tag.INT;
            }
            if (FLOAT.matcher(value).matches()) {
                return Tag.FLOAT;
            }
            return Tag.STR;
        }
    }

    private final class Materializer {

        private int materializedNodes;

        private OpenApiNode materialize(Node node, int depth, List<String> path, Set<Node> visiting) {
            if (depth >= limits.maxDepth()) {
                throw new OpenApiParseException(OpenApiDiagnostic.of(
                        OpenApiErrorCode.OPENAPI_PARSE_DEPTH_EXCEEDED, lineOf(node),
                        OpenApiNodePaths.join(path)));
            }
            if (visiting.contains(node)) {
                throw new OpenApiParseException(OpenApiDiagnostic.of(
                        OpenApiErrorCode.OPENAPI_REF_CYCLE, lineOf(node), OpenApiNodePaths.join(path)));
            }
            if (++materializedNodes > limits.refMaxMaterializedNodes()) {
                throw new OpenApiParseException(OpenApiDiagnostic.of(
                        OpenApiErrorCode.OPENAPI_REF_BUDGET_EXCEEDED, lineOf(node),
                        OpenApiNodePaths.join(path)));
            }
            NodeId id = node.getNodeId();
            if (id == NodeId.scalar) {
                return scalarNode((ScalarNode) node, path);
            }
            if (id == NodeId.sequence) {
                return sequenceNode((SequenceNode) node, depth, path, visiting);
            }
            if (id == NodeId.mapping) {
                return mappingNode((MappingNode) node, depth, path, visiting);
            }
            throw new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_SHAPE_INVALID, lineOf(node), OpenApiNodePaths.join(path)));
        }

        private OpenApiNode scalarNode(ScalarNode node, List<String> path) {
            Tag tag = node.getTag();
            String value = node.getValue();
            if (Tag.BOOL.equals(tag)) {
                return OpenApiNode.bool(lineOf(node), value);
            }
            if (Tag.INT.equals(tag) || Tag.FLOAT.equals(tag)) {
                return OpenApiNode.number(lineOf(node), value);
            }
            if (Tag.NULL.equals(tag)) {
                return OpenApiNode.nullNode(lineOf(node));
            }
            if (Tag.STR.equals(tag)) {
                return OpenApiNode.string(lineOf(node), value);
            }
            throw new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_SHAPE_INVALID, lineOf(node), OpenApiNodePaths.join(path)));
        }

        private OpenApiNode sequenceNode(SequenceNode node, int depth, List<String> path, Set<Node> visiting) {
            if (!Tag.SEQ.equals(node.getTag())) {
                throw new OpenApiParseException(OpenApiDiagnostic.of(
                        OpenApiErrorCode.OPENAPI_SHAPE_INVALID, lineOf(node), OpenApiNodePaths.join(path)));
            }
            visiting.add(node);
            List<OpenApiNode> items = new ArrayList<>();
            try {
                for (Node child : node.getValue()) {
                    path.add(OpenApiNodePaths.indexSegment(items.size()));
                    items.add(materialize(child, depth + 1, path, visiting));
                    path.remove(path.size() - 1);
                }
            } finally {
                visiting.remove(node);
            }
            return OpenApiNode.array(lineOf(node), items);
        }

        private OpenApiNode mappingNode(MappingNode node, int depth, List<String> path, Set<Node> visiting) {
            if (!Tag.MAP.equals(node.getTag())) {
                throw new OpenApiParseException(OpenApiDiagnostic.of(
                        OpenApiErrorCode.OPENAPI_SHAPE_INVALID, lineOf(node), OpenApiNodePaths.join(path)));
            }
            visiting.add(node);
            Map<String, OpenApiNode> fields = new LinkedHashMap<>();
            Set<String> keyDigests = new HashSet<>();
            try {
                Iterator<NodeTuple> tuples = node.getValue().iterator();
                while (tuples.hasNext()) {
                    NodeTuple tuple = tuples.next();
                    String key = scalarKey(tuple.getKeyNode(), path, fields.size());
                    int entryIndex = fields.size();
                    String nodePath = OpenApiNodePaths.join(with(path, OpenApiNodePaths.keySegment(key, entryIndex)));
                    String keyDigest = OpenApiDigests.sha256Hex(key);
                    if (key.equals("<<")) {
                        throw new OpenApiParseException(OpenApiDiagnostic.key(
                                OpenApiErrorCode.OPENAPI_SHAPE_INVALID, lineOf(tuple.getKeyNode()), nodePath, keyDigest));
                    }
                    if (!keyDigests.add(keyDigest)) {
                        throw new OpenApiParseException(OpenApiDiagnostic.key(
                                OpenApiErrorCode.OPENAPI_PARSE_DUPLICATE_KEY,
                                lineOf(tuple.getKeyNode()), nodePath, keyDigest));
                    }
                    path.add(OpenApiNodePaths.keySegment(key, entryIndex));
                    OpenApiNode value = materialize(tuple.getValueNode(), depth + 1, path, visiting);
                    path.remove(path.size() - 1);
                    fields.put(key, value);
                }
            } finally {
                visiting.remove(node);
            }
            return OpenApiNode.object(lineOf(node), fields);
        }

        private String scalarKey(Node keyNode, List<String> path, int entryIndex) {
            if (!(keyNode instanceof ScalarNode scalar)) {
                throw new OpenApiParseException(OpenApiDiagnostic.of(
                        OpenApiErrorCode.OPENAPI_SHAPE_INVALID, lineOf(keyNode),
                        OpenApiNodePaths.join(with(path, OpenApiNodePaths.keySegment("?", entryIndex)))));
            }
            Tag tag = scalar.getTag();
            if (!Tag.STR.equals(tag) && !Tag.INT.equals(tag) && !Tag.BOOL.equals(tag)
                    && !Tag.NULL.equals(tag) && !Tag.FLOAT.equals(tag)) {
                throw new OpenApiParseException(OpenApiDiagnostic.of(
                        OpenApiErrorCode.OPENAPI_SHAPE_INVALID, lineOf(keyNode),
                        OpenApiNodePaths.join(with(path, OpenApiNodePaths.keySegment("?", entryIndex)))));
            }
            return scalar.getValue();
        }
    }

    private static List<String> with(List<String> path, String segment) {
        List<String> copy = new ArrayList<>(path);
        copy.add(segment);
        return copy;
    }

    private static Integer lineOf(Node node) {
        return node.getStartMark() != null ? node.getStartMark().getLine() + 1 : null;
    }
}
