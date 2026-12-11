package com.gmweb.openapiimport;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 同文档 $ref 解析器：RFC 6901 指针 + 六类白名单与用途表（D06 §3.2），展开栈/去重缓存/
 * 三重预算：唯一解析次数 ≤ refMaxResolutions（缓存命中不计）；首次物化节点总数 ≤
 * refMaxMaterializedNodes；每个引用点（含缓存复用）按所附子树的逻辑展开规模计费，
 * 累计同样 ≤ refMaxMaterializedNodes——缓存不能绕过展开成本（CORE-BUDGET-01）。
 * 键保留/丢弃与 ref 用途校验由 OpenApiFieldPolicy 的结构角色统一驱动（CORE-UNKNOWN-01 /
 * CORE-REF-USE-01）：未知字段与 x- 子树整体跳过，其内部 ref 永不处理。
 * 目标门禁（CORE-REF-TARGET-02）：parse 现场与公开 resolvePointer 共用同一检查——
 * 导航保留最终结构角色，必须与引用用途所需角色一致且目标为对象，两入口无第二套规则。
 * 构造器只接收限额值对象；无 HttpClient/DNS/File/Path/数据库/凭据协作者，零 IO。
 */
public final class OpenApiRefResolver {

    /** 解析结果：替换 $ref 后的共享树 + 引用统计。 */
    public record RefResolution(OpenApiNode resolvedRoot, int refCount, int refBudgetUsed) {
    }

    private record StackEntry(String canonical, String rawRef, String sitePath) {
    }

    /** 导航结果：目标节点与其最终结构角色（供用途一致性门禁验证，不再丢弃）。 */
    private record TargetSite(OpenApiNode node, OpenApiFieldPolicy.Role role) {
    }

    private static final Pattern HOST_PORT = Pattern.compile("^[A-Za-z0-9.\\-]+(:[0-9]{1,5})?$");

    private final OpenApiParseLimits limits;
    private final Map<String, OpenApiNode> cache = new HashMap<>();
    private final Map<OpenApiNode, Long> weightMemo = new java.util.IdentityHashMap<>();
    private final Deque<StackEntry> expansionStack = new ArrayDeque<>();
    private int resolutionCount;
    private int materializedNodes;
    private long expandedSiteNodes;

    public OpenApiRefResolver(OpenApiParseLimits limits) {
        this.limits = limits;
    }

    public RefResolution resolve(OpenApiNode root) {
        OpenApiNode resolved = copy(root, root, new ArrayList<>(), OpenApiFieldPolicy.Role.DOCUMENT);
        return new RefResolution(resolved, resolutionCount, materializedNodes);
    }

    /** 定向解析单个指针（用途表、最终角色、对象形状、存在性、预算同 parse 现场规则）。 */
    public OpenApiNode resolvePointer(OpenApiNode root, String ref) {
        OpenApiPointer.Parsed parsed = OpenApiPointer.parse(ref);
        if (parsed.pointer() == null) {
            throw rejectClassification(parsed.reject(), ref, null, null);
        }
        // 公开入口与 parse 现场共用同一目标门禁（CORE-REF-TARGET-02）：
        // 所需角色由目标前缀推导，导航后再统一验证最终角色与对象形状
        OpenApiFieldPolicy.Role required = requiredTargetRole(parsed.pointer().segments());
        if (required == null) {
            throw useForbiddenDiagnostic(ref, parsed.pointer(), null, null);
        }
        TargetSite site = navigate(root, parsed.pointer(), null, null);
        return expandTarget(root, parsed.pointer(),
                checkedTarget(parsed.pointer(), site, required, null, null), null, null, required);
    }

    /** 指针目标前缀 → 用途所需的最终结构角色；非六类前缀返回 null。 */
    private static OpenApiFieldPolicy.Role requiredTargetRole(List<String> segments) {
        if (!segments.isEmpty() && segments.get(0).equals("paths")) {
            return isDirectPathsTarget(segments) ? OpenApiFieldPolicy.Role.PATH_ITEM : null;
        }
        if (segments.size() >= 2 && segments.get(0).equals("components")) {
            return switch (segments.get(1)) {
                case "schemas" -> OpenApiFieldPolicy.Role.SCHEMA;
                case "parameters" -> OpenApiFieldPolicy.Role.PARAMETER;
                case "responses" -> OpenApiFieldPolicy.Role.RESPONSE;
                case "requestBodies" -> OpenApiFieldPolicy.Role.REQUEST_BODY;
                case "securitySchemes" -> OpenApiFieldPolicy.Role.SECURITY_SCHEME;
                default -> null;
            };
        }
        return null;
    }

    // ---- 主文档遍历：重建对象（按角色丢弃未知/x- 子树），遇 ref 现场解析 ----

    private OpenApiNode copy(OpenApiNode root, OpenApiNode node, List<String> path,
                             OpenApiFieldPolicy.Role role) {
        if (node.isArray()) {
            return copyArray(root, node, path, role);
        }
        if (!node.isObject()) {
            return node; // 标量不可变，原样共享
        }
        return copyObject(root, node, path, role);
    }

    private OpenApiNode copyObject(OpenApiNode root, OpenApiNode node, List<String> path,
                                   OpenApiFieldPolicy.Role role) {
        OpenApiNode refValue = node.field("$ref");
        if (refValue != null && refValue.isString()) {
            return resolveRefSite(root, refValue, path, role);
        }
        Map<String, OpenApiNode> fields = new LinkedHashMap<>();
        int entryIndex = 0;
        for (Map.Entry<String, OpenApiNode> entry : node.fields().entrySet()) {
            String key = entry.getKey();
            String segment = OpenApiNodePaths.keySegment(key, entryIndex);
            entryIndex++;
            if (OpenApiFieldPolicy.disposition(role, key) == OpenApiFieldPolicy.Disposition.IGNORED) {
                continue; // 未知字段与 x- 子树整体跳过：不处理其 ref，不进入解析视图
            }
            path.add(segment);
            OpenApiNode value = copy(root, entry.getValue(), path, OpenApiFieldPolicy.childRole(role, key));
            path.remove(path.size() - 1);
            fields.put(key, value);
        }
        return OpenApiNode.object(node.line(), fields);
    }

    private OpenApiNode copyArray(OpenApiNode root, OpenApiNode node, List<String> path,
                                  OpenApiFieldPolicy.Role role) {
        List<OpenApiNode> items = new ArrayList<>(node.itemCount());
        for (int i = 0; i < node.itemCount(); i++) {
            path.add(OpenApiNodePaths.indexSegment(i));
            items.add(copy(root, node.items().get(i), path, role));
            path.remove(path.size() - 1);
        }
        return OpenApiNode.array(node.line(), items);
    }

    // ---- ref 现场：分类/用途表/目标存在与形状/栈与预算 ----

    private OpenApiNode resolveRefSite(OpenApiNode root, OpenApiNode refValue, List<String> path,
                                       OpenApiFieldPolicy.Role role) {
        String nodePath = OpenApiNodePaths.join(path);
        int line = refValue.line();
        String ref = refValue.scalarText();
        OpenApiPointer.Parsed parsed;
        try {
            parsed = OpenApiPointer.parse(ref);
        } catch (OpenApiParseException e) {
            throw reemitWithLocation(e, nodePath, line);
        }
        if (parsed.pointer() == null) {
            throw rejectClassification(parsed.reject(), ref, nodePath, line);
        }
        // 用途校验（CORE-REF-USE-01）：携带语法类别，按 D06 六类用途表校验目标容器
        String allowed = OpenApiFieldPolicy.allowedRefContainer(role);
        if (allowed == null || !targetMatchesUse(parsed.pointer().segments(), allowed)) {
            throw useForbiddenDiagnostic(ref, parsed.pointer(), nodePath, line);
        }
        // 目标导航携带结构角色，最终角色不再丢弃（CORE-REF-TARGET-02）
        TargetSite site = navigate(root, parsed.pointer(), nodePath, line);
        return expandTarget(root, parsed.pointer(),
                checkedTarget(parsed.pointer(), site, role, nodePath, line), nodePath, line, role);
    }

    /**
     * 目标前缀必须与引用用途所需的六类容器一致；paths 用途进一步要求直接 path item
     * 目标（CORE-REF-TARGET-02，与公开 resolvePointer 的 requiredTargetRole 同一判定）。
     */
    private static boolean targetMatchesUse(List<String> segments, String allowedContainer) {
        if (allowedContainer.equals("paths")) {
            return isDirectPathsTarget(segments);
        }
        return segments.size() >= 3 && segments.get(0).equals("components")
                && segments.get(1).equals(allowedContainer);
    }

    /**
     * 直接 paths 目标门禁（CORE-REF-TARGET-02 残余修复）：paths 指针解码后必须恰为
     * 两段，且第二段由现有 PATHS 策略认可（以 "/" 开始的路径条目键）。数组元素继承的
     * PATH_ITEM 角色不等于指针为直接 path item——三段及以上（get/responses/200、
     * parameters/0、数组元素 /0）与非法第二段一律拒绝，不通过深入导航获得准入；
     * 不复制角色表，复用 OpenApiFieldPolicy 的唯一规则源。
     */
    private static boolean isDirectPathsTarget(List<String> segments) {
        return segments.size() == 2 && segments.get(0).equals("paths")
                && OpenApiFieldPolicy.disposition(OpenApiFieldPolicy.Role.PATHS, segments.get(1))
                        != OpenApiFieldPolicy.Disposition.IGNORED;
    }

    private OpenApiNode expandTarget(OpenApiNode root, OpenApiPointer pointer, OpenApiNode target,
                                     String nodePath, Integer line, OpenApiFieldPolicy.Role role) {
        String canonical = pointer.canonical();
        if (containsCanonical(canonical)) {
            throw cycleDiagnostic(pointer.rawRef(), nodePath, line);
        }
        OpenApiNode expanded = cache.get(canonical);
        if (expanded == null) {
            resolutionCount++;
            if (resolutionCount > limits.refMaxResolutions()) {
                throw new OpenApiParseException(OpenApiDiagnostic.ref(
                        OpenApiErrorCode.OPENAPI_REF_BUDGET_EXCEEDED, line, nodePath, null,
                        OpenApiDigests.sha256Hex(pointer.rawRef()), "other"));
            }
            expansionStack.push(new StackEntry(canonical, pointer.rawRef(),
                    nodePath == null ? "" : nodePath));
            try {
                expanded = expandSubtree(root, target, new ArrayList<>(), role);
            } finally {
                expansionStack.pop();
            }
            cache.put(canonical, expanded);
        }
        // 缓存命中同样按所附子树的逻辑展开规模计费，且在附加（复制/遍历）之前生效；
        // 记忆化 DFS 逐节点饱和，避免无界递归放大与整数溢出（CORE-BUDGET-01）
        chargeExpansion(logicalWeight(expanded), nodePath, line);
        return expanded;
    }

    /** 逻辑展开规模：共享子树的逻辑节点数（记忆化 DFS，逐节点饱和到预算+1）。 */
    private long logicalWeight(OpenApiNode node) {
        long cap = (long) limits.refMaxMaterializedNodes() + 1;
        Long known = weightMemo.get(node);
        if (known != null) {
            return known;
        }
        long weight = 1;
        if (node.isObject()) {
            for (OpenApiNode child : node.fields().values()) {
                weight += logicalWeight(child);
            }
        } else if (node.isArray()) {
            for (OpenApiNode child : node.items()) {
                weight += logicalWeight(child);
            }
        }
        if (weight > cap) {
            weight = cap;
        }
        weightMemo.put(node, weight);
        return weight;
    }

    private void chargeExpansion(long weight, String nodePath, Integer line) {
        expandedSiteNodes += weight;
        if (expandedSiteNodes > limits.refMaxMaterializedNodes()) {
            throw new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_REF_BUDGET_EXCEEDED, line,
                    nodePath == null || nodePath.isEmpty() ? null : nodePath));
        }
    }

    // ---- 目标子树物化：计节点预算，嵌套 ref 递归展开，未知字段同规则跳过 ----

    private OpenApiNode expandSubtree(OpenApiNode root, OpenApiNode node, List<String> path,
                                      OpenApiFieldPolicy.Role role) {
        if (++materializedNodes > limits.refMaxMaterializedNodes()) {
            throw new OpenApiParseException(OpenApiDiagnostic.of(
                    OpenApiErrorCode.OPENAPI_REF_BUDGET_EXCEEDED, null, OpenApiNodePaths.join(path)));
        }
        if (node.isArray()) {
            return expandArray(root, node, path, role);
        }
        if (!node.isObject()) {
            return node;
        }
        return expandObject(root, node, path, role);
    }

    private OpenApiNode expandObject(OpenApiNode root, OpenApiNode node, List<String> path,
                                     OpenApiFieldPolicy.Role role) {
        OpenApiNode refValue = node.field("$ref");
        if (refValue != null && refValue.isString()) {
            return resolveRefSite(root, refValue, path, role); // 目标子树内的嵌套 ref：同规则递归
        }
        Map<String, OpenApiNode> fields = new LinkedHashMap<>();
        int entryIndex = 0;
        for (Map.Entry<String, OpenApiNode> entry : node.fields().entrySet()) {
            String key = entry.getKey();
            String segment = OpenApiNodePaths.keySegment(key, entryIndex);
            entryIndex++;
            if (OpenApiFieldPolicy.disposition(role, key) == OpenApiFieldPolicy.Disposition.IGNORED) {
                continue;
            }
            path.add(segment);
            OpenApiNode value = expandSubtree(root, entry.getValue(), path,
                    OpenApiFieldPolicy.childRole(role, key));
            path.remove(path.size() - 1);
            fields.put(key, value);
        }
        return OpenApiNode.object(node.line(), fields);
    }

    private OpenApiNode expandArray(OpenApiNode root, OpenApiNode node, List<String> path,
                                    OpenApiFieldPolicy.Role role) {
        List<OpenApiNode> items = new ArrayList<>(node.itemCount());
        for (int i = 0; i < node.itemCount(); i++) {
            path.add(OpenApiNodePaths.indexSegment(i));
            items.add(expandSubtree(root, node.items().get(i), path, role));
            path.remove(path.size() - 1);
        }
        return OpenApiNode.array(node.line(), items);
    }

    // ---- 指针分类与用途表拒绝 ----

    private OpenApiParseException useForbiddenDiagnostic(String ref, OpenApiPointer pointer,
                                                         String nodePath, Integer line) {
        return new OpenApiParseException(OpenApiDiagnostic.ref(
                OpenApiErrorCode.OPENAPI_REF_TARGET_FORBIDDEN, line, nodePath, null,
                OpenApiDigests.sha256Hex(ref),
                OpenApiPointer.targetClassOf(pointer.segments())));
    }

    /**
     * 目标门禁（CORE-REF-TARGET-02）：parse 现场与公开 resolvePointer 共用同一检查。
     * 导航所得最终结构角色必须等于用途所需角色，且目标必须是对象——
     * operation 子树、SCHEMA_PROPERTIES 字典、其他容器与标量都不得冒充所需对象；
     * 合法嵌套 SCHEMA（properties 成员、items 等）继续支持。
     */
    private OpenApiNode checkedTarget(OpenApiPointer pointer, TargetSite site,
                                      OpenApiFieldPolicy.Role required,
                                      String nodePath, Integer line) {
        if (site.role() != required || !site.node().isObject()) {
            throw useForbiddenDiagnostic(pointer.rawRef(), pointer, nodePath, line);
        }
        return site.node();
    }

    private TargetSite navigate(OpenApiNode root, OpenApiPointer pointer, String nodePath, Integer line) {
        OpenApiNode current = root;
        // 目标导航携带结构角色并复用 OpenApiFieldPolicy：跨入 IGNORED 子树的目标不能被
        // 重新解释为合法 pathItem/schema（REF-TARGET-01，与 parse 视图过滤同源同规则）
        OpenApiFieldPolicy.Role role = OpenApiFieldPolicy.Role.DOCUMENT;
        for (String segment : pointer.segments()) {
            if (current.isObject()) {
                if (OpenApiFieldPolicy.disposition(role, segment)
                        == OpenApiFieldPolicy.Disposition.IGNORED) {
                    throw useForbiddenDiagnostic(pointer.rawRef(), pointer, nodePath, line);
                }
                current = current.fields().get(segment);
                role = OpenApiFieldPolicy.childRole(role, segment);
            } else if (current.isArray() && segment.matches("[0-9]+")) {
                // 数组下标有界解析（CORE-REF-INDEX-01）：数组长度为 int，超过 9 位十进制
                // 数字的下标必然越界，直接沿下方缺失目标分支返回 OPENAPI_REF_UNRESOLVED，
                // 不触发 Integer.parseInt 溢出异常，异常原文与输入下标零暴露
                Integer index = boundedArrayIndex(segment);
                current = index != null && index < current.itemCount()
                        ? current.items().get(index) : null;
            } else {
                current = null;
            }
            if (current == null) {
                throw new OpenApiParseException(OpenApiDiagnostic.ref(
                        OpenApiErrorCode.OPENAPI_REF_UNRESOLVED, line, nodePath, null,
                        OpenApiDigests.sha256Hex(pointer.rawRef()),
                        OpenApiPointer.targetClassOf(pointer.segments())));
            }
        }
        return new TargetSite(current, role);
    }

    /**
     * 有界数组下标（CORE-REF-INDEX-01）：itemCount 为 int，超过 9 位十进制数字的下标
     * 必然超出任何可寻址范围，返回 null 沿缺失目标分支处理；≤9 位时 Integer.parseInt
     * 不可能溢出。不使用无界 BigInteger，也不以通用 catch 吞异常。
     */
    private static Integer boundedArrayIndex(String segment) {
        return segment.length() <= 9 ? Integer.valueOf(segment) : null;
    }

    private OpenApiParseException rejectClassification(OpenApiPointer.Reject reject, String ref,
                                                       String nodePath, Integer line) {
        String refDigest = OpenApiDigests.sha256Hex(ref);
        return switch (reject) {
            case REMOTE -> new OpenApiParseException(OpenApiDiagnostic.ref(
                    OpenApiErrorCode.OPENAPI_REF_REMOTE, line, nodePath,
                    sanitizeRemote(ref), refDigest, "other"));
            case FILE_SCHEME -> new OpenApiParseException(OpenApiDiagnostic.ref(
                    OpenApiErrorCode.OPENAPI_REF_FILE_SCHEME, line, nodePath, null, refDigest, "other"));
            case EXTERNAL -> new OpenApiParseException(OpenApiDiagnostic.ref(
                    OpenApiErrorCode.OPENAPI_REF_EXTERNAL, line, nodePath, null, refDigest, "other"));
            case BAD_ESCAPE -> new OpenApiParseException(OpenApiDiagnostic.ref(
                    OpenApiErrorCode.OPENAPI_REF_BAD_ESCAPE, line, nodePath, null, refDigest, "other"));
        };
    }

    private OpenApiParseException cycleDiagnostic(String rawRef, String nodePath, Integer line) {
        // 环仅以序数 nodePath 序列 + 重复指针 refDigest 表达（§9.1 规则 4），指针原文零出现
        List<StackEntry> oldestFirst = new ArrayList<>(expansionStack);
        java.util.Collections.reverse(oldestFirst);
        int start = 0;
        String canonical = canonicalOfRaw(rawRef);
        for (int i = 0; i < oldestFirst.size(); i++) {
            if (oldestFirst.get(i).canonical().equals(canonical)) {
                start = i;
                break;
            }
        }
        StringBuilder ring = new StringBuilder();
        for (int i = start; i < oldestFirst.size(); i++) {
            appendRingEntry(ring, oldestFirst.get(i).sitePath());
        }
        appendRingEntry(ring, nodePath == null ? "" : nodePath);
        return new OpenApiParseException(OpenApiDiagnostic.ref(
                OpenApiErrorCode.OPENAPI_REF_CYCLE, line, ring.toString(), null,
                OpenApiDigests.sha256Hex(rawRef), "other"));
    }

    private static void appendRingEntry(StringBuilder ring, String sitePath) {
        if (ring.length() > 0) {
            ring.append(" -> ");
        }
        ring.append(sitePath.isEmpty() ? "document" : sitePath);
    }

    private String canonicalOfRaw(String rawRef) {
        OpenApiPointer.Parsed parsed = OpenApiPointer.parse(rawRef);
        return parsed.pointer() != null ? parsed.pointer().canonical() : rawRef;
    }

    private boolean containsCanonical(String canonical) {
        for (StackEntry entry : expansionStack) {
            if (entry.canonical().equals(canonical)) {
                return true;
            }
        }
        return false;
    }

    private OpenApiParseException reemitWithLocation(OpenApiParseException e, String nodePath, int line) {
        if (e.diagnostic().code() == OpenApiErrorCode.OPENAPI_REF_BAD_ESCAPE) {
            return new OpenApiParseException(OpenApiDiagnostic.ref(
                    OpenApiErrorCode.OPENAPI_REF_BAD_ESCAPE, line, nodePath, null,
                    e.diagnostic().refDigest(), "other"));
        }
        return e;
    }

    // ---- 远程 ref 脱敏：仅 scheme://host[:port]，其余全删（§9.1 规则 1） ----

    static String sanitizeRemote(String ref) {
        String scheme = OpenApiSyntax.schemeOf(ref);
        if (scheme == null) {
            return null;
        }
        int authorityStart = scheme.length() + 3; // "://" 之后
        if (ref.length() < authorityStart || ref.charAt(scheme.length()) != ':'
                || ref.charAt(scheme.length() + 1) != '/' || ref.charAt(scheme.length() + 2) != '/') {
            return null;
        }
        int end = authorityStart;
        while (end < ref.length() && "/?#".indexOf(ref.charAt(end)) < 0) {
            end++;
        }
        String authority = ref.substring(authorityStart, end);
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            authority = authority.substring(at + 1); // 删除 userinfo
        }
        if (!HOST_PORT.matcher(authority).matches() || authority.isEmpty()) {
            return null; // 不能安全解析时只留 refDigest
        }
        return scheme + "://" + authority;
    }
}
