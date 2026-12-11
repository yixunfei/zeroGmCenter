package com.gmweb.openapiimport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gmweb.datasource.DataAccessService;
import com.gmweb.datasource.DataContract.Field;
import com.gmweb.datasource.http.HttpResourcePaths;
import com.gmweb.model.DataSource;
import com.gmweb.routing.Dataset;
import com.gmweb.routing.DatasetBinding;
import com.gmweb.routing.DatasetCatalogService;
import com.gmweb.routing.RoutingContextService;
import com.gmweb.routing.RoutingContract.BindingForm;
import com.gmweb.routing.RoutingContract.BindingView;
import com.gmweb.routing.RoutingContract.DatasetForm;
import com.gmweb.security.TenantContext;
import com.gmweb.datasource.DataConnectionService;
import java.io.IOException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * preview 端点编排（D06 §13 切片 B / §6.1–6.2）：重传文档每次重新完整解析（不采信前端或
 * 上一次请求的解析结果）→ 鉴权子集 → operationKey 重定位（NOT_FOUND/MISMATCH 拆分）→
 * path 模板参数替换与最终路径复验 → 200 响应根 schema 行数组定位（单一确定性候选或人工
 * itemsField 选择，多候选不任选第一个）→ 行 schema 映射候选（OpenApiSchemaMapper，
 * physical=行字段如 id，而非外壳字段）→ 分页建议（OpenApiPaginationAdvisor，取响应根）→
 * 人工确认集核对 → MAPPING_PENDING | REGISTERED_CAPABLE。分页表单数值在窄化为 int/long 前
 * 做精确整数性与可表示范围检查，再交既有分页 record 做业务域校验（H03-OPENAPI-PREVIEW-
 * NUMBER-01）；路径字面值替换后复用 {@link HttpResourcePaths} 单一规则复验最终路径
 * （H03-OPENAPI-PREVIEW-PATH-01）。服务与映射器均无共享遍历状态，跨请求/跨租户并发
 * 调用互不可见（H03-OPENAPI-PREVIEW-ISOLATION-01）。零网络、零 DNS、零文件系统、零持久化、零事务；成功响应零审计，失败恰一条
 * OPENAPI_IMPORT_REJECTED{stage:"preview"}（REQUIRES_NEW）。响应/日志/审计零原文：
 * operation 只以 method+digest+idPresent 表示，诊断只含固定码+序数 nodePath+keyDigest。
 */
@Service
public class OpenApiImportService {

    private static final Pattern PATH_TEMPLATE = Pattern.compile("\\{([^{}]*)}");
    private static final Set<String> SLOTS = Set.of("PAGED", "OFFSET", "CURSOR");
    private static final List<String> BUDGET_KEYS =
            List.of("maxRequests", "maxRows", "maxBytes", "maxDurationMs");
    private static final Map<String, Set<String>> SLOT_FIELDS = Map.of(
            "PAGED", Set.of("itemsField", "hasNextField", "pageEchoField", "pageParam",
                    "pageSizeParam", "pageSize", "maxRequests", "maxRows", "maxBytes", "maxDurationMs"),
            "OFFSET", Set.of("itemsField", "hasNextField", "offsetEchoField", "offsetParam",
                    "limitParam", "limit", "maxRequests", "maxRows", "maxBytes", "maxDurationMs"),
            "CURSOR", Set.of("itemsField", "hasNextField", "nextCursorField", "cursorParam",
                    "pageSizeParam", "pageSize", "maxRequests", "maxRows", "maxBytes", "maxDurationMs"));

    /** 行数组定位遍历的有界限额（与分页建议遍历同口径：有界即止，不在此重复拒绝）。 */
    private static final int MAX_ROW_ARRAYS = 200;
    private static final int MAX_ROW_ARRAY_DEPTH = 16;

    /**
     * 行数组地址可寻址性（H03-OPENAPI-PREVIEW-ROWS-01）：与既有分页 record 的 DOT_PATH
     * 同源语义——每段 [A-Za-z0-9_-]{1,64}、总长 ≤128。原始单键含点（如字面 "data.rows"）
     * 在运行期 HttpResponses.resolve 按点分段逐层读取时不可达，不能伪装成多级路径；
     * 不可寻址键及其整棵子树不参与定位/建议，绝不靠文档顺序先到先得消解碰撞。
     */
    private static final String DOT_SEGMENT = "[A-Za-z0-9_-]{1,64}";
    private static final int MAX_DOT_PATH_LENGTH = 128;

    private final OpenApiParseLimits limits;
    private final OpenApiImportAudit audit;
    private final ObjectMapper mapper;
    private final DataConnectionService connections;
    private final DataAccessService access;
    private final RoutingContextService scopes;
    private final DatasetCatalogService catalog;
    private final OpenApiImportCommitService commit;
    private final OpenApiAuthMapper auth = new OpenApiAuthMapper();
    private final OpenApiSchemaMapper schemaMapper = new OpenApiSchemaMapper();
    private final OpenApiPaginationAdvisor paginationAdvisor = new OpenApiPaginationAdvisor();

    @Autowired
    public OpenApiImportService(OpenApiParseLimits limits, OpenApiImportAudit audit, ObjectMapper mapper,
                                DataConnectionService connections, DataAccessService access,
                                RoutingContextService scopes, DatasetCatalogService catalog,
                                OpenApiImportCommitService commit) {
        this.limits = limits;
        this.audit = audit;
        this.mapper = mapper;
        this.connections = connections;
        this.access = access;
        this.scopes = scopes;
        this.catalog = catalog;
        this.commit = commit;
    }

    /** 测试与无提交依赖的构造：submit 依赖由 Spring 注入，隔离测试不经过 submit。 */
    public OpenApiImportService(OpenApiParseLimits limits, OpenApiImportAudit audit, ObjectMapper mapper) {
        this(limits, audit, mapper, null, null, null, null, null);
    }

    public OpenApiPreviewContract.OpenApiPreviewResponse preview(MultipartFile document, Long dataSourceId,
            Long dataSourceConfigVersion, String operationKey, String operationId,
            String pathParamValuesJson, String selectionsJson, String operator) throws IOException {
        OpenApiDocumentSource.RawInput input = readInput(document, operator, "preview");
        OpenApiParseResult result = parseDocument(operator, input, "preview");
        OpenApiPreviewContract.PreviewAuditContext context = new OpenApiPreviewContract.PreviewAuditContext(
                null, null, null, dataSourceId, dataSourceConfigVersion);
        requireConnectionParams(operator, input, dataSourceId, dataSourceConfigVersion, context);
        requireGlobalAuth(operator, input, result, "preview");
        OpenApiOperationIndex.OperationEntry entry = locateOperation(operator, input, result,
                operationKey, operationId, context);
        OpenApiPreviewContract.PreviewAuditContext located = new OpenApiPreviewContract.PreviewAuditContext(
                entry.method(), OpenApiDigests.sha256Hex(operationKey), operationId != null,
                dataSourceId, dataSourceConfigVersion);
        Map<String, String> pathParams = parsePathParams(operator, input, pathParamValuesJson, located, "preview");
        requirePathParams(operator, input, entry, pathParams, located, "preview");
        ResponseRoot root = responseRoot(entry);
        Selections selections = parseSelections(operator, input, selectionsJson, located);
        RowSelection rows = mapRows(operator, input, root, selections, located, "preview");
        OpenApiPaginationAdvisor.Hints hints = paginationAdvisor.advise(entry.node(), root.schema());
        Set<String> confirmed = confirmMappings(operator, input, selections.selections(),
                rows.candidates(), located);
        List<OpenApiPreviewContract.OpenApiPreviewMissing> missing =
                computeMissing(rows, confirmed, selections);
        String status = missing.isEmpty() ? "REGISTERED_CAPABLE" : "MAPPING_PENDING";
        return new OpenApiPreviewContract.OpenApiPreviewResponse(status, input.documentSha256(),
                locatedOperationRef(entry, operationKey, operationId), rows.candidates(),
                new OpenApiPreviewContract.OpenApiPaginationHints(
                        hints.paramCandidates(), hints.responseFieldCandidates()), missing);
    }

    private static final List<OpenApiParseContract.OpenApiParseError> SUBMIT_SHAPE_ERROR =
            List.of(OpenApiParseContract.OpenApiParseError.ofCode("VALIDATION_ERROR"));
    private static final List<OpenApiParseContract.OpenApiParseError> SUBMIT_STATE_ERROR =
            List.of(OpenApiParseContract.OpenApiParseError.ofCode("INVALID_STATE"));

    /** submit 表单载荷（INPUT-01）：CREATE_NEW 携带 dataset form；两条路径都携带 binding form。 */
    private record SubmitForms(boolean createNew, DatasetForm datasetForm, BindingForm binding) {
    }

    /** submit 目标解析结果（步骤 2–5）：EXISTING 数据集与复验用远端连接身份。 */
    private record SubmitTarget(Dataset existingDataset, long remoteConnectionId) {
    }

    /**
     * submit 编排（D06 §6.5 切片 C）。每次重新读取上传文档并完整 parse/resolve/preview，
     * 不采信前端候选、旧 preview、operationId 或文档摘要。职责按 {@link #parseSubmitForms}
     * （DTO 形态与 Bean Validation 等价约束）、{@link #resolveSubmitTarget}（数据源/归属/
     * 游戏边界/版本，零网络）、文档重定位（PATH-01/MAPPING-01）、{@link #fetchMetadataOnce}
     * （NETWORK-01 恰一次）、{@link #validateMappingStage} 与 {@link #commitByMode} 拆分。
     */
    public BindingView submit(MultipartFile document, Long dataSourceId, Long dataSourceConfigVersion,
                              String operationKey, String operationId, String pathParamValuesJson,
                              String datasetMode, Long datasetId, Long bindingId, Long bindingVersion,
                              String datasetJson, String bindingJson, String operator) throws IOException {
        SubmitForms forms = parseSubmitForms(dataSourceId, dataSourceConfigVersion, operationKey,
                datasetMode, datasetId, bindingId, bindingVersion, datasetJson, bindingJson, operator);
        SubmitTarget target = resolveSubmitTarget(forms, dataSourceId, dataSourceConfigVersion,
                datasetId, bindingId, operator);
        // 步骤 1–5 均已通过后才读取上传文档；未授权与形态错误由控制器在此之前拒绝。
        OpenApiDocumentSource.RawInput input = readInput(document, operator, "submit");
        OpenApiParseResult result = parseDocument(operator, input, "submit");
        OpenApiPreviewContract.PreviewAuditContext context = new OpenApiPreviewContract.PreviewAuditContext(
                null, null, null, dataSourceId, dataSourceConfigVersion);
        requireGlobalAuth(operator, input, result, "submit");
        OpenApiOperationIndex.OperationEntry entry = locateOperation(operator, input, result,
                operationKey, operationId, context, "submit");
        OpenApiPreviewContract.PreviewAuditContext located = new OpenApiPreviewContract.PreviewAuditContext(
                entry.method(), OpenApiDigests.sha256Hex(operationKey), operationId != null,
                dataSourceId, dataSourceConfigVersion);
        Map<String, String> pathParams = parsePathParams(operator, input, pathParamValuesJson, located, "submit");
        String finalPath = requirePathParams(operator, input, entry, pathParams, located, "submit");
        requireObjectMatchesFinalPath(operator, input, finalPath, forms.binding().object(), located);
        ResponseRoot root = responseRoot(entry);
        RowSelection rows = mapRows(operator, input, root,
                new Selections(new OpenApiPreviewContract.PreviewSelections(List.of(), null),
                        itemsNode(forms.binding())), located, "submit");
        if (!rows.rowArrayLocated() || rows.itemsFieldMismatch()) {
            throw submitReject(operator, input.documentSha256(), input.size(),
                    List.of(OpenApiParseContract.OpenApiParseError.ofCode(
                            "OPENAPI_ITEMS_FIELD_REQUIRED")), "submit", located);
        }
        OpenApiPaginationAdvisor.Hints hints = paginationAdvisor.advise(entry.node(), root.schema());
        requireConfirmed(operator, input, forms.binding(), rows.candidates(), hints, located);
        requireConnectionUnchanged(operator, dataSourceId, dataSourceConfigVersion,
                target.remoteConnectionId(), located);
        List<Field> metadata = fetchMetadataOnce(operator, input, dataSourceId, forms.binding(), located);
        validateMappingStage(operator, input, forms, target, metadata, located);
        return commitByMode(operator, input, forms, target, bindingId, bindingVersion, metadata, located);
    }

    /**
     * 步骤 1（INPUT-01）：multipart dataset/binding JSON 形态与 Bean Validation 等价约束。
     * 坏 JSON、record 构造异常（分页四预算边界由既有紧凑构造器承载，不重复实现）与空
     * name/长度越界一律映射 400 FAILED/errors（stage=submit），绝不 500 或落库；非
     * catch-all——仅覆盖 Jackson 解析与已声明的形态/约束拒绝。
     */
    private SubmitForms parseSubmitForms(Long dataSourceId, Long dataSourceConfigVersion, String operationKey,
            String datasetMode, Long datasetId, Long bindingId, Long bindingVersion,
            String datasetJson, String bindingJson, String operator) {
        OpenApiPreviewContract.PreviewAuditContext context = new OpenApiPreviewContract.PreviewAuditContext(
                null, null, null, dataSourceId, dataSourceConfigVersion);
        if (dataSourceId == null || dataSourceConfigVersion == null || operationKey == null
                || operationKey.isBlank() || datasetMode == null || bindingJson == null
                || bindingJson.isBlank()
                || !"CREATE_NEW".equals(datasetMode) && !"EXISTING".equals(datasetMode)
                || "CREATE_NEW".equals(datasetMode) && datasetJson == null) {
            // D06 §6.2：选择字段缺失 → OPENAPI_OPERATION_NOT_SELECTED；其余形态 → VALIDATION_ERROR。
            List<OpenApiParseContract.OpenApiParseError> selection = List.of(
                    OpenApiParseContract.OpenApiParseError.ofCode(
                            operationKey == null || operationKey.isBlank()
                                    ? "OPENAPI_OPERATION_NOT_SELECTED" : "VALIDATION_ERROR"));
            throw submitReject(operator, null, null, selection, "submit", context);
        }
        boolean createNew = "CREATE_NEW".equals(datasetMode);
        try {
            DatasetForm datasetForm = createNew ? mapper.readValue(datasetJson, DatasetForm.class) : null;
            BindingForm bindingForm = mapper.readValue(bindingJson, BindingForm.class);
            requireSubmitShapes(createNew, datasetId, bindingId, bindingVersion, datasetForm, bindingForm, dataSourceId);
            if (createNew) {
                catalog.validateDatasetForm(datasetForm); // 与 create 同一实现的字段规则（§4.3）
            }
            return new SubmitForms(createNew, datasetForm, bindingForm);
        } catch (IOException | IllegalArgumentException invalid) {
            // INPUT-01：坏 JSON 与 record 构造异常安全映射 400 FAILED，固定码不回显原文。
            throw submitReject(operator, null, null, SUBMIT_SHAPE_ERROR, "submit", context);
        }
    }

    /** id/模式形态检查 + BindingForm/DatasetForm 注解等价校验（不echo用户输入）。 */
    private void requireSubmitShapes(boolean createNew, Long datasetId, Long bindingId, Long bindingVersion,
            DatasetForm datasetForm, BindingForm form, Long dataSourceId) {
        boolean shaped = form != null && form.dataSourceId() == dataSourceId
                && (createNew || datasetId != null)
                && (!createNew || (bindingId == null && bindingVersion == null))
                && (createNew || (bindingId == null) == (bindingVersion == null))
                && bindingFormShaped(form);
        if (createNew) {
            shaped = shaped && datasetFormShaped(datasetForm);
        }
        if (!shaped) {
            throw new IllegalArgumentException("submit form invalid");
        }
    }

    /** BindingForm 注解等价校验（INPUT-01）：@NotBlank/@Size 与 @Valid 列表元素逐项检查。 */
    private static boolean bindingFormShaped(BindingForm form) {
        if (form == null || blank(form.name()) || form.name().length() > 160
                || (form.namespace() != null && form.namespace().length() > 128)
                || blank(form.object()) || form.object().length() > 200
                || form.mapping() == null || form.mapping().isEmpty() || form.mapping().size() > 100
                || form.fixedFilters() == null || form.fixedFilters().size() > 15
                || form.scopeColumns() == null || form.scopeColumns().size() > 6
                || form.distribution() == null) {
            return false;
        }
        for (var mapping : form.mapping()) {
            if (mapping == null || blank(mapping.logical()) || blank(mapping.physical())) {
                return false;
            }
        }
        for (var filter : form.fixedFilters()) {
            if (filter == null || blank(filter.field()) || filter.operator() == null) {
                return false;
            }
        }
        for (var column : form.scopeColumns()) {
            if (column == null || column.value() == null || blank(column.field())) {
                return false;
            }
        }
        return true;
    }

    /** DatasetForm 注解等价校验（INPUT-01）：key 模式、name 长度、字段数量 1–100、gameId 正数。 */
    private static boolean datasetFormShaped(DatasetForm form) {
        return form != null && form.gameId() > 0
                && form.key() != null && form.key().matches("[a-zA-Z][a-zA-Z0-9_.-]{0,79}")
                && !blank(form.name()) && form.name().length() <= 160
                && form.fields() != null && !form.fields().isEmpty() && form.fields().size() <= 100;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * 步骤 2–5（零网络）：数据源 enabled/type、A1 绑定归属、游戏边界（CREATE_NEW 走
     * stage=game）、configVersion 与远端连接身份。授权后进入 submit 的每次拒绝恰一条
     * 独立事务失败审计（AUDIT-01）；409 语义保持全局 INVALID_STATE 映射。
     */
    private SubmitTarget resolveSubmitTarget(SubmitForms forms, Long dataSourceId,
            Long dataSourceConfigVersion, Long datasetId, Long bindingId, String operator) {
        OpenApiPreviewContract.PreviewAuditContext context = new OpenApiPreviewContract.PreviewAuditContext(
                null, null, null, dataSourceId, dataSourceConfigVersion);
        try {
            DataSource source = connections.require(dataSourceId);
            if (!source.isEnabled()) {
                throw new IllegalStateException("数据源已停用");
            }
            if (!"HTTP_JSON".equals(source.getDatabaseType())) {
                throw new IllegalArgumentException("仅支持 HTTP_JSON 数据源");
            }
            Dataset existingDataset = null;
            if (forms.createNew()) {
                requireGameBoundary(operator, forms.datasetForm().gameId(), context);
            } else {
                if (bindingId != null) {
                    DatasetBinding current = catalog.requireBinding(bindingId);
                    if (current.getDatasetId() != datasetId || current.getDataSourceId() != dataSourceId) {
                        throw new IllegalArgumentException("绑定不属于所选数据集或数据源");
                    }
                }
                existingDataset = catalog.require(datasetId); // 内含 scopes.game 游戏边界
            }
            if (source.getConfigVersion() != dataSourceConfigVersion) {
                throw new IllegalStateException("数据源配置版本已变化");
            }
            Long remoteConnectionId = source.getConnectionId();
            if (remoteConnectionId == null) {
                throw new IllegalStateException("数据源连接身份已变化");
            }
            return new SubmitTarget(existingDataset, remoteConnectionId);
        } catch (IllegalStateException conflict) { // 409：独立事务审计后原样抛出保持状态码
            audit.submitRejected(operator, null, null, SUBMIT_STATE_ERROR, "submit", context);
            throw conflict;
        } catch (IllegalArgumentException rejected) { // 400：类型/归属/数据集解析
            audit.submitRejected(operator, null, null, SUBMIT_SHAPE_ERROR, "submit", context);
            throw rejected;
        }
    }

    /** CREATE_NEW 第 0 步（D06 §6.5 步骤 3b）：与 create:31-32 同一实现的游戏边界，stage=game。 */
    private void requireGameBoundary(String operator, long gameId,
            OpenApiPreviewContract.PreviewAuditContext context) {
        try {
            scopes.game(gameId);
        } catch (IllegalArgumentException boundary) {
            throw submitReject(operator, null, null, SUBMIT_SHAPE_ERROR, "game", context);
        }
    }

    /**
     * PATH-01：服务端以选中 operation 模板 + pathParamValues 重算最终资源路径
     * （{@link HttpResourcePaths} 同一实现），并核对登记 binding.object 的实际目标；
     * 模板参数缺失/非法与 object 错配均在 metadata 网络之前拒绝。
     */
    private void requireObjectMatchesFinalPath(String operator, OpenApiDocumentSource.RawInput input,
            String finalPath, String registeredObject, OpenApiPreviewContract.PreviewAuditContext context) {
        if (!finalPath.equals(registeredObject)) {
            throw submitReject(operator, input.documentSha256(), input.size(),
                    List.of(OpenApiParseContract.OpenApiParseError.ofCode(
                            "OPENAPI_OPERATION_OBJECT_MISMATCH")), "submit", context);
        }
    }

    /** 步骤 4/5 复验（确认集之后、metadata 之前）：连接身份/configVersion 漂移 → 409。 */
    private void requireConnectionUnchanged(String operator, Long dataSourceId, Long dataSourceConfigVersion,
            Long remoteConnectionId, OpenApiPreviewContract.PreviewAuditContext context) {
        try {
            DataSource fresh = connections.require(dataSourceId);
            if (!remoteConnectionId.equals(fresh.getConnectionId())
                    || fresh.getConfigVersion() != dataSourceConfigVersion) {
                throw new IllegalStateException("数据源连接身份已变化");
            }
        } catch (IllegalStateException conflict) {
            audit.submitRejected(operator, null, null, SUBMIT_STATE_ERROR, "submit", context);
            throw conflict;
        } catch (IllegalArgumentException rejected) {
            audit.submitRejected(operator, null, null, SUBMIT_SHAPE_ERROR, "submit", context);
            throw rejected;
        }
    }

    /** 步骤 6（NETWORK-01）：metadata 恰一次、事务外；失败零业务事务、独立失败审计（stage=metadata）。 */
    private List<Field> fetchMetadataOnce(String operator, OpenApiDocumentSource.RawInput input,
            Long dataSourceId, BindingForm binding, OpenApiPreviewContract.PreviewAuditContext context) {
        try {
            return access.fields(dataSourceId, binding.namespace(), binding.object());
        } catch (RuntimeException failure) {
            List<OpenApiParseContract.OpenApiParseError> errors = List.of(
                    OpenApiParseContract.OpenApiParseError.ofCode("NETWORK_ERROR"));
            audit.submitRejected(operator, input.documentSha256(), input.size(), errors, "metadata", context);
            throw new OpenApiImportRejection(input.documentSha256(), input.size(), errors, null);
        }
    }

    /** 步骤 7：与 create/saveBinding 相同的字段与映射校验，事务外（stage=mapping）。 */
    private void validateMappingStage(String operator, OpenApiDocumentSource.RawInput input, SubmitForms forms,
            SubmitTarget target, List<Field> metadata, OpenApiPreviewContract.PreviewAuditContext context) {
        try {
            if (forms.createNew()) {
                catalog.validateMappingCore(forms.datasetForm().fields(), forms.binding(), metadata);
            } else {
                catalog.validateMappingCore(target.existingDataset(), forms.binding(), metadata);
            }
        } catch (IllegalArgumentException invalid) {
            List<OpenApiParseContract.OpenApiParseError> errors = List.of(
                    OpenApiParseContract.OpenApiParseError.ofCode("VALIDATION_ERROR"));
            audit.submitRejected(operator, input.documentSha256(), input.size(), errors, "mapping", context);
            throw new OpenApiImportRejection(input.documentSha256(), input.size(), errors, null);
        }
    }

    /**
     * 步骤 8–9。路径 A 复用 {@link DatasetCatalogService#saveBindingWithMetadata}——锁、
     * bindingVersion 乐观锁、路由引用限制与事务审计原样生效，且传入步骤 6 已获取的
     * metadata，禁止第二次远端读取（NETWORK-01）；路径 B 由 commit 单事务提交。
     * 事务拒绝（A1 陈旧版本 409、路由引用限制 400、B key 查重 400）均恰一条
     * 独立事务失败审计（stage=transaction，AUDIT-01）。
     */
    private BindingView commitByMode(String operator, OpenApiDocumentSource.RawInput input, SubmitForms forms,
            SubmitTarget target, Long bindingId, Long bindingVersion, List<Field> metadata,
            OpenApiPreviewContract.PreviewAuditContext located) {
        if (target.existingDataset() != null) {
            BindingForm binding = forms.binding();
            BindingForm versioned = new BindingForm(target.existingDataset().getId(), binding.dataSourceId(),
                    binding.name(), binding.namespace(), binding.object(), binding.mapping(),
                    binding.fixedFilters(), binding.scopeColumns(), binding.distribution(),
                    binding.enabled(), bindingVersion == null ? binding.version() : bindingVersion,
                    binding.httpPagination(), binding.httpOffsetPagination(),
                    binding.httpCursorPagination());
            try {
                BindingView view = catalog.saveBindingWithMetadata(bindingId, versioned, operator, metadata);
                audit.submittedAfterBinding(operator, input.documentSha256(), input.size(), located,
                        bindingId == null ? "CREATE" : "UPDATE", bindingId == null ? null : view.id(),
                        target.existingDataset().getId());
                return view;
            } catch (IllegalStateException conflict) { // A1 陈旧绑定版本 → 409 保持
                audit.submitRejected(operator, input.documentSha256(), input.size(), SUBMIT_STATE_ERROR,
                        "transaction", located);
                throw conflict;
            } catch (IllegalArgumentException rejected) { // 路由引用限制等 → 400 保持
                audit.submitRejected(operator, input.documentSha256(), input.size(), SUBMIT_SHAPE_ERROR,
                        "transaction", located);
                throw rejected;
            }
        }
        try {
            OpenApiImportCommitService.CommitResult committed = commit.commit(
                    forms.datasetForm(), forms.binding(), operator, input.documentSha256(), input.size(), located);
            return catalog.view(catalog.requireBinding(committed.bindingId()));
        } catch (IllegalArgumentException duplicate) {
            audit.submitRejected(operator, input.documentSha256(), input.size(), SUBMIT_SHAPE_ERROR,
                    "transaction", located);
            throw new OpenApiImportRejection(input.documentSha256(), input.size(), SUBMIT_SHAPE_ERROR, null);
        }
    }

    private JsonNode itemsNode(BindingForm binding) {
        String items = itemsField(binding);
        if (items == null) {
            return null;
        }
        return mapper.createObjectNode().put("itemsField", items);
    }

    private static String itemsField(BindingForm binding) {
        if (binding.httpPagination() != null) {
            return binding.httpPagination().itemsField();
        }
        if (binding.httpOffsetPagination() != null) {
            return binding.httpOffsetPagination().itemsField();
        }
        if (binding.httpCursorPagination() != null) {
            return binding.httpCursorPagination().itemsField();
        }
        return null;
    }

    /** 人工确认集：mapping 与候选双向核对（MAPPING-01）——候选漏映射与候选外 physical 均
     *  拒绝；恰一分页槽、结束字段与四预算来自请求而非旧 preview。 */
    private void requireConfirmed(String operator, OpenApiDocumentSource.RawInput input,
                                  BindingForm binding, List<OpenApiPreviewContract.OpenApiMappingCandidate> candidates,
                                  OpenApiPaginationAdvisor.Hints hints,
                                  OpenApiPreviewContract.PreviewAuditContext context) {
        Set<String> mapped = new HashSet<>();
        Set<String> physicals = new HashSet<>();
        for (OpenApiPreviewContract.OpenApiMappingCandidate candidate : candidates) {
            physicals.add(candidate.physical());
        }
        if (binding.mapping() != null) {
            for (var mapping : binding.mapping()) {
                if (mapping != null && mapping.physical() != null) {
                    mapped.add(mapping.physical());
                }
            }
        }
        // MAPPING-01：mapping.physical 必须双向属于本次重解析候选值域——保留全部候选再追加
        // 伪造字段（物理名恰好存在且类型匹配）不能通过；固定码，在网络与写入前拒绝。
        if (binding.mapping() != null) {
            for (var mapping : binding.mapping()) {
                if (mapping != null && mapping.physical() != null
                        && !physicals.contains(mapping.physical())) {
                    throw submitReject(operator, input.documentSha256(), input.size(),
                            List.of(OpenApiParseContract.OpenApiParseError.ofCode(
                                    "OPENAPI_MAPPING_NOT_IN_CANDIDATES")), "submit", context);
                }
            }
        }
        for (OpenApiPreviewContract.OpenApiMappingCandidate candidate : candidates) {
            if (!mapped.contains(candidate.physical())) {
                throw submitReject(operator, input.documentSha256(), input.size(),
                        List.of(OpenApiParseContract.OpenApiParseError.ofCode(
                                "OPENAPI_MAPPING_INCOMPLETE")), "submit", context);
            }
        }
        int slots = (binding.httpPagination() == null ? 0 : 1)
                + (binding.httpOffsetPagination() == null ? 0 : 1)
                + (binding.httpCursorPagination() == null ? 0 : 1);
        if (slots != 1 || itemsField(binding) == null || itemsField(binding).isBlank()) {
            throw submitReject(operator, input.documentSha256(), input.size(),
                    List.of(OpenApiParseContract.OpenApiParseError.ofCode(
                            "OPENAPI_PAGINATION_SLOT_REQUIRED")), "submit", context);
        }
        boolean endConfirmed = binding.httpPagination() != null && binding.httpPagination().hasNextField() != null
                || binding.httpOffsetPagination() != null && binding.httpOffsetPagination().hasNextField() != null
                || binding.httpCursorPagination() != null && binding.httpCursorPagination().nextCursorField() != null;
        if (!endConfirmed && hints != null && !hints.responseFieldCandidates().isEmpty()) {
            throw submitReject(operator, input.documentSha256(), input.size(),
                    List.of(OpenApiParseContract.OpenApiParseError.ofCode(
                            "OPENAPI_END_FIELD_REQUIRED")), "submit", context);
        }
    }

    // ---- 输入与解析（与 parse 同一实现，不复制 parser） ----

    private OpenApiDocumentSource.RawInput readInput(MultipartFile document, String operator, String stage)
            throws IOException {
        try {
            return OpenApiDocumentSource.fromStream(document.getInputStream(), limits);
        } catch (OpenApiParseException e) {
            throw rejectAt(stage, operator, null,
                    List.of(OpenApiParseService.parseError(e.diagnostic(), limits)), null);
        }
    }

    private OpenApiParseResult parseDocument(String operator, OpenApiDocumentSource.RawInput input,
            String stage) {
        try {
            return new OpenApiDocumentParser(limits).parse(input.rawBytes());
        } catch (OpenApiParseException e) {
            throw rejectAt(stage, operator, input,
                    List.of(OpenApiParseService.parseError(e.diagnostic(), limits)), null);
        }
    }

    /** 请求参数完整性：dataSourceId/dataSourceConfigVersion 必填（§二）。 */
    private void requireConnectionParams(String operator, OpenApiDocumentSource.RawInput input,
            Long dataSourceId, Long dataSourceConfigVersion,
            OpenApiPreviewContract.PreviewAuditContext context) {
        if (dataSourceId == null || dataSourceConfigVersion == null) {
            throw reject(operator, input,
                    List.of(OpenApiParseContract.OpenApiParseError.ofCode("VALIDATION_ERROR")), context);
        }
    }

    private void requireGlobalAuth(String operator, OpenApiDocumentSource.RawInput input,
            OpenApiParseResult result, String stage) {
        OpenApiAuthMapper auth = new OpenApiAuthMapper();
        Map<String, OpenApiAuthMapper.SchemeProjection> schemes = auth.extractSchemes(result.resolvedRoot());
        OpenApiAuthMapper.RequirementFailure failure =
                auth.evaluate(result.resolvedRoot().field("security"), schemes, "document");
        if (failure != null) {
            throw rejectAt(stage, operator, input, List.of(OpenApiParseContract.OpenApiParseError.of(
                    failure.code(), failure.nodePath(), failure.keyDigest())), null);
        }
    }

    // ---- operation 选择（D06 §6.2：NOT_FOUND 与 MISMATCH 严格拆分） ----

    private OpenApiOperationIndex.OperationEntry locateOperation(String operator,
            OpenApiDocumentSource.RawInput input, OpenApiParseResult result, String operationKey,
            String operationId, OpenApiPreviewContract.PreviewAuditContext context) {
        return locateOperation(operator, input, result, operationKey, operationId, context, "preview");
    }

    private OpenApiOperationIndex.OperationEntry locateOperation(String operator,
            OpenApiDocumentSource.RawInput input, OpenApiParseResult result, String operationKey,
            String operationId, OpenApiPreviewContract.PreviewAuditContext context, String stage) {
        if (operationKey == null || operationKey.isBlank()) {
            throw rejectAt(stage, operator, input, List.of(OpenApiParseContract.OpenApiParseError
                    .ofCode("OPENAPI_OPERATION_NOT_SELECTED")), context);
        }
        OpenApiAuthMapper auth = new OpenApiAuthMapper();
        Map<String, OpenApiAuthMapper.SchemeProjection> schemes = auth.extractSchemes(result.resolvedRoot());
        OpenApiPreviewContract.PreviewAuditContext declared =
                declaredContext(operationKey, operationId, context);
        OpenApiOperationIndex.OperationEntry entry = result.index().find(operationKey);
        if (entry == null) {
            throw rejectAt(stage, operator, input, List.of(OpenApiParseContract.OpenApiParseError
                    .ofCode("OPENAPI_OPERATION_NOT_FOUND")), declared);
        }
        if (!"GET".equals(entry.method())) {
            throw rejectAt(stage, operator, input, List.of(OpenApiParseContract.OpenApiParseError
                    .ofCode("VALIDATION_ERROR")), declared);
        }
        String declaredId = entry.operationIdPresent()
                ? entry.node().field("operationId").scalarText() : null;
        boolean mismatch = declaredId != null
                ? (operationId == null || !operationId.equals(declaredId))
                : operationId != null;
        if (mismatch) {
            throw rejectAt(stage, operator, input, List.of(OpenApiParseContract.OpenApiParseError
                    .ofCode("OPENAPI_OPERATION_MISMATCH")), declared);
        }
        OpenApiAuthMapper.RequirementFailure security = auth.evaluate(
                operationRequirements(entry.node(), result.resolvedRoot()), schemes, entry.nodePath());
        if (security != null) {
            throw rejectAt(stage, operator, input, List.of(OpenApiParseContract.OpenApiParseError.of(
                    security.code(), security.nodePath(), security.keyDigest())), declared);
        }
        return entry;
    }

    private OpenApiImportRejection rejectAt(String stage, String operator, OpenApiDocumentSource.RawInput input,
            List<OpenApiParseContract.OpenApiParseError> errors,
            OpenApiPreviewContract.PreviewAuditContext context) {
        if ("submit".equals(stage)) {
            return submitReject(operator, input == null ? null : input.documentSha256(),
                    input == null ? null : input.size(), errors, "submit", context);
        }
        return reject(operator, input, errors, context);
    }

    /** 已定位 operation 上下文中的 stage 感知拒绝：submit 链路走 submitRejected（AUDIT-01）。 */
    private OpenApiImportRejection rejectLocatedAt(String stage, String operator,
            OpenApiDocumentSource.RawInput input, List<OpenApiParseContract.OpenApiParseError> errors,
            OpenApiPreviewContract.PreviewAuditContext context) {
        if ("submit".equals(stage)) {
            return submitReject(operator, input == null ? null : input.documentSha256(),
                    input == null ? null : input.size(), errors, "submit", context);
        }
        return rejectLocated(operator, input, errors, context);
    }

    private static OpenApiNode operationRequirements(OpenApiNode operation, OpenApiNode resolvedRoot) {
        OpenApiNode operationSecurity = operation.field("security");
        return operationSecurity != null ? operationSecurity : resolvedRoot.field("security");
    }

    /** 声明 key 存在时的审计上下文：三字段由声明 key 确定性计算，与定位成败无关（§9.1）。 */
    private static OpenApiPreviewContract.PreviewAuditContext declaredContext(String operationKey,
            String operationId, OpenApiPreviewContract.PreviewAuditContext context) {
        return new OpenApiPreviewContract.PreviewAuditContext(
                methodPrefix(operationKey), OpenApiDigests.sha256Hex(operationKey), operationId != null,
                context.dataSourceId(), context.dataSourceConfigVersion());
    }

    private static String methodPrefix(String operationKey) {
        int space = operationKey.indexOf(' ');
        String prefix = space > 0 ? operationKey.substring(0, space) : operationKey;
        String upper = prefix.toUpperCase(Locale.ROOT);
        return OpenApiSyntax.HTTP_METHODS.contains(upper.toLowerCase(Locale.ROOT)) ? upper : null;
    }

    private static OpenApiPreviewContract.OpenApiOperationRef locatedOperationRef(
            OpenApiOperationIndex.OperationEntry entry, String operationKey, String operationId) {
        return new OpenApiPreviewContract.OpenApiOperationRef(entry.method(),
                OpenApiDigests.sha256Hex(operationKey), operationId != null);
    }

    // ---- path 模板参数（§3.3：固定字面值 + 既有路径值规则） ----

    private Map<String, String> parsePathParams(String operator, OpenApiDocumentSource.RawInput input,
            String pathParamValuesJson, OpenApiPreviewContract.PreviewAuditContext context, String stage) {
        if (pathParamValuesJson == null || pathParamValuesJson.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode root = mapper.readTree(pathParamValuesJson);
            if (!root.isObject()) {
                throw malformedPathParams();
            }
            Map<String, String> values = new LinkedHashMap<>();
            root.fields().forEachRemaining(e -> {
                if (!e.getValue().isTextual()) {
                    throw malformedPathParams();
                }
                values.put(e.getKey(), e.getValue().asText());
            });
            return values;
        } catch (IllegalArgumentException | IOException e) {
            throw rejectLocatedAt(stage, operator, input, List.of(OpenApiParseContract.OpenApiParseError
                    .ofCode("VALIDATION_ERROR")), context);
        }
    }

    private static IllegalArgumentException malformedPathParams() {
        return new IllegalArgumentException("pathParamValues must be an object of string literals");
    }

    /** 服务端重算的最终资源路径：模板全替换 + 既有路径单一规则（PATH-01）。 */
    private String requirePathParams(String operator, OpenApiDocumentSource.RawInput input,
            OpenApiOperationIndex.OperationEntry entry, Map<String, String> values,
            OpenApiPreviewContract.PreviewAuditContext context, String stage) {
        String path = entry.operationKey().substring(entry.method().length() + 1);
        Matcher template = PATH_TEMPLATE.matcher(path);
        StringBuilder substituted = new StringBuilder();
        int last = 0;
        while (template.find()) {
            String name = template.group(1);
            String value = values.get(name);
            if (value == null || value.isBlank()) {
                throw rejectLocatedAt(stage, operator, input, List.of(OpenApiParseContract.OpenApiParseError
                        .ofCode("OPENAPI_OPERATION_PATH_PARAM_MISSING")), context);
            }
            substituted.append(path, last, template.start()).append(value);
            last = template.end();
        }
        substituted.append(path, last, path.length());
        // 完整替换后的最终路径复用既有资源路径单一规则（H03-OPENAPI-PREVIEW-PATH-01）：
        // #、反斜杠、?、%、空白、..、// 及相邻片段拼接才出现的禁用形式全部拒绝；残留花括号
        // （参数值携带模板字符）同样 fail closed。不自动编码/删除字符，不改变操作者输入。
        String finalPath = substituted.toString();
        if (finalPath.indexOf('{') >= 0 || finalPath.indexOf('}') >= 0
                || finalPath.contains("//") || !isValidResourcePath(finalPath)) {
            throw rejectLocatedAt(stage, operator, input, List.of(OpenApiParseContract.OpenApiParseError
                    .ofCode("VALIDATION_ERROR")), context);
        }
        return finalPath;
    }

    private static boolean isValidResourcePath(String path) {
        try {
            HttpResourcePaths.requireValidPath(path);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // ---- 行数组定位与行 schema 映射（H03-OPENAPI-PREVIEW-ROWS-01） ----

    /** 200 JSON 响应根 schema 及其序数 nodePath；无 200 schema 时 schema 为 null。 */
    private record ResponseRoot(OpenApiNode schema, String nodePath) {
    }

    /** 可定位的行数组候选：dotPath、元素 object schema 与其在响应根下的序数 nodePath。 */
    private record RowArray(String dotPath, OpenApiNode elementSchema, String nodePath) {
    }

    /**
     * 行映射结果：candidates 为选定行数组元素 object 展开的行字段（如 id，非外壳字段）；
     * rowArrayLocated 表示本次是否定位并映射了行 schema；itemsFieldMismatch 表示表单
     * itemsField 未命中本文档任何可定位行数组。
     */
    private record RowSelection(List<OpenApiPreviewContract.OpenApiMappingCandidate> candidates,
                                boolean rowArrayLocated, boolean itemsFieldMismatch) {
    }

    private ResponseRoot responseRoot(OpenApiOperationIndex.OperationEntry entry) {
        OpenApiNode responses = entry.node().field("responses");
        int statusIndex = indexOfKey(responses, "200");
        OpenApiNode ok = responses != null && responses.isObject() ? responses.fields().get("200") : null;
        OpenApiNode content = ok != null && ok.isObject() ? ok.field("content") : null;
        OpenApiNode mediaType = content != null && content.isObject() ? jsonMediaType(content) : null;
        OpenApiNode schema = mediaType == null ? null : mediaType.field("schema");
        if (schema == null) {
            return new ResponseRoot(null, null); // 无 200 schema：零行映射，缺口面承接
        }
        int mediaIndex = jsonMediaTypeIndex(content);
        String baseNodePath = entry.nodePath() + ".responses[" + statusIndex + "].content["
                + mediaIndex + "].schema";
        return new ResponseRoot(schema, baseNodePath);
    }

    /**
     * 从响应根定位行数组：嵌套 object 属性展开为点路径（如 data.rows），数组属性当且仅当
     * 其 items 为 object schema（type object 或含 properties/allOf）时构成行数组候选。
     * 只有 DOT_PATH 可寻址的属性参与定位（H03-OPENAPI-PREVIEW-ROWS-01：原始单键含点等
     * 不可寻址键整棵子树排除，不伪装成嵌套位置）；oneOf/anyOf/allOf 属性不参与定位
     * （fail closed：不定位即缺口）。有界遍历不拒绝。
     */
    private List<RowArray> locateRowArrays(OpenApiNode rootSchema, String rootNodePath) {
        List<RowArray> found = new ArrayList<>();
        collectRowArrays(rootSchema, "", rootNodePath, found, 1);
        return found;
    }

    private void collectRowArrays(OpenApiNode schema, String path, String nodePath,
            List<RowArray> found, int depth) {
        if (depth > MAX_ROW_ARRAY_DEPTH || found.size() >= MAX_ROW_ARRAYS) {
            return;
        }
        OpenApiNode properties = schema.field("properties");
        if (properties == null || !properties.isObject()) {
            return;
        }
        int index = 0;
        for (Map.Entry<String, OpenApiNode> entry : properties.fields().entrySet()) {
            if (found.size() >= MAX_ROW_ARRAYS) {
                return;
            }
            String name = entry.getKey();
            OpenApiNode property = entry.getValue();
            String childNodePath = nodePath + ".properties[" + index + "]";
            if (property != null && property.isObject() && isAddressableDotPath(name, path)) {
                String dotPath = path.isEmpty() ? name : path + "." + name;
                String type = looseType(property);
                if ("array".equals(type) && isRowElement(property.field("items"))) {
                    found.add(new RowArray(dotPath, property.field("items"), childNodePath + ".items"));
                } else if ("object".equals(type)
                        && !(property.field("additionalProperties") != null
                                && property.field("additionalProperties").isObject())) {
                    collectRowArrays(property, dotPath, childNodePath, found, depth + 1);
                }
            }
            index++;
        }
    }

    /**
     * DOT_PATH 可寻址性：新增段必须匹配单段字符集，且累计总长 ≤128；否则该键与其子树
     * 在运行期按点分段读取时不可达，整棵排除（缺口面承接，不回退外壳映射）。
     */
    private static boolean isAddressableDotPath(String name, String path) {
        if (!name.matches(DOT_SEGMENT)) {
            return false;
        }
        int total = path.isEmpty() ? name.length() : path.length() + 1 + name.length();
        return total <= MAX_DOT_PATH_LENGTH;
    }

    /** 只读类型判定（不抛拒绝）：oneOf/anyOf/allOf 与动态 keys 不参与定位，返回 null 跳过。 */
    private static String looseType(OpenApiNode schema) {
        if (schema.field("oneOf") != null || schema.field("anyOf") != null
                || schema.field("allOf") != null) {
            return null;
        }
        OpenApiNode type = schema.field("type");
        if (type != null && type.isString()) {
            return type.scalarText();
        }
        return isObjectStructure(schema) ? "object" : null;
    }

    /** 行数组元素判定：items 为 object schema（显式 type object 或含 properties/allOf 结构）。 */
    private static boolean isRowElement(OpenApiNode items) {
        if (items == null || !items.isObject()) {
            return false;
        }
        OpenApiNode type = items.field("type");
        if (type != null && type.isString()) {
            return "object".equals(type.scalarText());
        }
        return isObjectStructure(items);
    }

    private static boolean isObjectStructure(OpenApiNode schema) {
        OpenApiNode properties = schema.field("properties");
        boolean hasProperties = properties != null && properties.isObject() && properties.fieldCount() > 0;
        OpenApiNode allOf = schema.field("allOf");
        boolean hasAllOf = allOf != null && allOf.isArray() && allOf.itemCount() > 0;
        return hasProperties || hasAllOf;
    }

    /**
     * 选定行数组并映射行 schema：表单 itemsField 命中候选时以该选择重算（多候选不任选
     * 第一个）；无表单选择时仅唯一候选可先展示确定性候选（不构成 itemsField 已确认）；
     * 无可定位/歧义/零行字段时零候选，由缺口面承接，绝不以外壳字段或空集冒充完整映射。
     */
    private RowSelection mapRows(String operator, OpenApiDocumentSource.RawInput input,
            ResponseRoot root, Selections selections,
            OpenApiPreviewContract.PreviewAuditContext context, String stage) {
        if (root.schema() == null) {
            return new RowSelection(List.of(), false, false);
        }
        List<RowArray> rowArrays = locateRowArrays(root.schema(), root.nodePath());
        String formItemsField = selections.form() != null ? text(selections.form(), "itemsField") : null;
        RowArray selected = null;
        boolean mismatch = false;
        if (formItemsField != null) {
            for (RowArray candidate : rowArrays) {
                if (candidate.dotPath().equals(formItemsField)) {
                    selected = candidate;
                    break;
                }
            }
            if (selected == null) {
                mismatch = true;
                if (rowArrays.size() == 1) {
                    selected = rowArrays.get(0); // 展示确定性候选；缺口已记录，不得 REGISTERED_CAPABLE
                }
            }
        } else if (rowArrays.size() == 1) {
            selected = rowArrays.get(0); // 单一明确行数组：展示候选；REGISTERED_CAPABLE 仍需表单确认
        }
        if (selected == null) {
            return new RowSelection(List.of(), false, mismatch);
        }
        try {
            List<OpenApiPreviewContract.OpenApiMappingCandidate> candidates = new ArrayList<>();
            for (OpenApiSchemaMapper.Candidate candidate : schemaMapper.map(selected.elementSchema(),
                    root.nodePath() + selected.nodePath())) {
                candidates.add(new OpenApiPreviewContract.OpenApiMappingCandidate(candidate.physical(),
                        candidate.logical(), candidate.valueType(), candidate.nullable(),
                        candidate.enumValues(), candidate.enumValueCount()));
            }
            return new RowSelection(candidates, true, mismatch);
        } catch (OpenApiSchemaMapper.MappingRejectException e) {
            OpenApiSchemaMapper.MappingFailure failure = e.failure();
            throw rejectLocatedAt(stage, operator, input, List.of(OpenApiParseContract.OpenApiParseError.of(
                    failure.code(), failure.nodePath(), failure.keyDigest())), context);
        }
    }

    private static int indexOfKey(OpenApiNode object, String key) {
        if (object == null || !object.isObject()) {
            return -1;
        }
        int index = 0;
        for (String candidate : object.fields().keySet()) {
            if (candidate.equals(key)) {
                return index;
            }
            index++;
        }
        return -1;
    }

    /** 媒体类型选择：精确 application/json 优先，否则文档序首个含 json 的键。 */
    private static OpenApiNode jsonMediaType(OpenApiNode content) {
        int index = jsonMediaTypeIndex(content);
        return index < 0 ? null : List.copyOf(content.fields().values()).get(index);
    }

    private static int jsonMediaTypeIndex(OpenApiNode content) {
        int exact = -1;
        int firstJson = -1;
        int index = 0;
        for (String key : content.fields().keySet()) {
            if ("application/json".equals(key)) {
                exact = index;
            }
            if (firstJson < 0 && key.toLowerCase(Locale.ROOT).contains("json")) {
                firstJson = index;
            }
            index++;
        }
        return exact >= 0 ? exact : firstJson;
    }

    /** selections 载荷：确认集 + 分页槽位 + 分页表单（服务端从 JSON part 解析）。 */
    private record Selections(OpenApiPreviewContract.PreviewSelections selections, JsonNode form) {
    }

    private Selections parseSelections(String operator, OpenApiDocumentSource.RawInput input,
            String selectionsJson, OpenApiPreviewContract.PreviewAuditContext context) {
        if (selectionsJson == null || selectionsJson.isBlank()) {
            return new Selections(new OpenApiPreviewContract.PreviewSelections(List.of(), null), null);
        }
        try {
            JsonNode root = mapper.readTree(selectionsJson);
            if (!root.isObject()) {
                throw malformedSelections();
            }
            List<OpenApiPreviewContract.MappingSelection> mappings = new ArrayList<>();
            JsonNode mappingsNode = root.path("mappings");
            if (!mappingsNode.isMissingNode() && !mappingsNode.isArray()) {
                throw malformedSelections();
            }
            if (mappingsNode.isArray()) {
                for (JsonNode item : mappingsNode) {
                    if (!item.isObject() || !item.path("physical").isTextual()
                            || !item.path("logical").isTextual()) {
                        throw malformedSelections();
                    }
                    mappings.add(new OpenApiPreviewContract.MappingSelection(
                            item.path("physical").asText(), item.path("logical").asText()));
                }
            }
            JsonNode slot = root.path("paginationSlot");
            JsonNode form = root.path("paginationForm");
            String slotValue = slot.isTextual() ? slot.asText() : null;
            return new Selections(new OpenApiPreviewContract.PreviewSelections(mappings, slotValue),
                    form.isObject() ? form : null);
        } catch (IllegalArgumentException | IOException e) {
            throw rejectLocated(operator, input, List.of(OpenApiParseContract.OpenApiParseError.ofCode("VALIDATION_ERROR")), context);
        }
    }

    private static IllegalArgumentException malformedSelections() {
        return new IllegalArgumentException("selections shape invalid");
    }

    /** 候选值域核对（§6.2/N18 前置）与 logical 命名校验；越界/非法/重复 fail closed。 */
    private Set<String> confirmMappings(String operator, OpenApiDocumentSource.RawInput input,
            OpenApiPreviewContract.PreviewSelections selections,
            List<OpenApiPreviewContract.OpenApiMappingCandidate> candidates,
            OpenApiPreviewContract.PreviewAuditContext context) {
        Set<String> physicals = new HashSet<>();
        for (OpenApiPreviewContract.OpenApiMappingCandidate candidate : candidates) {
            physicals.add(candidate.physical());
        }
        Set<String> confirmed = new HashSet<>();
        Set<String> logicalNames = new HashSet<>();
        for (OpenApiPreviewContract.MappingSelection selection : selections.mappings()) {
            if (!physicals.contains(selection.physical())) {
                throw rejectLocated(operator, input, List.of(OpenApiParseContract.OpenApiParseError
                        .ofCode("OPENAPI_MAPPING_NOT_IN_CANDIDATES")), context);
            }
            if (!isValidDotPath(selection.logical())) {
                throw rejectLocated(operator, input, List.of(OpenApiParseContract.OpenApiParseError
                        .ofCode("OPENAPI_MAPPING_NAME_INVALID")), context);
            }
            if (!logicalNames.add(selection.logical()) || !confirmed.add(selection.physical())) {
                throw rejectLocated(operator, input, List.of(OpenApiParseContract.OpenApiParseError
                        .ofCode("OPENAPI_MAPPING_NAME_DUP")), context);
            }
        }
        return confirmed;
    }

    private static boolean isValidDotPath(String logical) {
        for (String segment : logical.split("\\.", -1)) {
            if (!segment.matches("[A-Za-z0-9_-]{1,64}")) {
                return false;
            }
        }
        return logical.length() <= 128;
    }

    // ---- 缺口清单与 REGISTERED_CAPABLE 判定（§3.6：四类缺口，零默认预算） ----

    private List<OpenApiPreviewContract.OpenApiPreviewMissing> computeMissing(
            RowSelection rows, Set<String> confirmed, Selections selections) {
        List<OpenApiPreviewContract.OpenApiPreviewMissing> missing = new ArrayList<>();
        if (rows.candidates().isEmpty()) {
            // 零可用行字段不可 REGISTERED_CAPABLE：未定位/歧义行数组或行 schema 无可映射字段
            missing.add(new OpenApiPreviewContract.OpenApiPreviewMissing("MAPPING",
                    rows.rowArrayLocated()
                            ? "no usable row field candidates from the selected row schema"
                            : "no unique row array (array of object) locatable from the response"));
        } else if (confirmed.size() < rows.candidates().size()) {
            missing.add(new OpenApiPreviewContract.OpenApiPreviewMissing("MAPPING",
                    confirmed.size() + " of " + rows.candidates().size() + " mapping candidates confirmed"));
        }
        if (rows.itemsFieldMismatch()) {
            missing.add(new OpenApiPreviewContract.OpenApiPreviewMissing("PAGINATION_FORM",
                    "pagination form itemsField does not address a locatable row array of this document"));
        }
        String slot = selections.selections().paginationSlot();
        if (slot == null || !SLOTS.contains(slot)) {
            missing.add(new OpenApiPreviewContract.OpenApiPreviewMissing("PAGINATION_SLOT",
                    "exactly one pagination slot (PAGED/OFFSET/CURSOR) must be confirmed"));
            return missing;
        }
        return formMissing(missing, slot, selections.form());
    }

    private List<OpenApiPreviewContract.OpenApiPreviewMissing> formMissing(
            List<OpenApiPreviewContract.OpenApiPreviewMissing> missing, String slot, JsonNode form) {
        if (form == null) {
            missing.add(new OpenApiPreviewContract.OpenApiPreviewMissing("PAGINATION_FORM",
                    "pagination form must be provided for the confirmed slot"));
            return missing;
        }
        Set<String> allowed = SLOT_FIELDS.get(slot);
        for (String key : iterable(form.fieldNames())) {
            if (!allowed.contains(key)) {
                missing.add(new OpenApiPreviewContract.OpenApiPreviewMissing("PAGINATION_FORM",
                        "pagination form contains fields outside the confirmed slot contract"));
                return missing;
            }
        }
        int budgetCount = 0;
        for (String key : BUDGET_KEYS) {
            if (longOf(form, key) != null) {
                budgetCount++;
            }
        }
        if (budgetCount < BUDGET_KEYS.size()) {
            missing.add(new OpenApiPreviewContract.OpenApiPreviewMissing("BUDGET",
                    (BUDGET_KEYS.size() - budgetCount) + " of 4 pagination budgets missing or invalid"));
            return missing;
        }
        if (!buildForm(slot, form)) {
            missing.add(new OpenApiPreviewContract.OpenApiPreviewMissing("PAGINATION_FORM",
                    "pagination form fields are incomplete or invalid for the confirmed slot"));
        }
        return missing;
    }

    /**
     * 用既有分页 record 复验表单（不改契约、不提供默认预算）；构造失败即表单缺口。
     * 数值在窄化为 int/long 前先做精确整数性与可表示范围检查（H03-OPENAPI-PREVIEW-
     * NUMBER-01）：小数、超出 int/long 范围的巨大整数一律无效，绝不截断/回绕/取默认值。
     */
    private boolean buildForm(String slot, JsonNode form) {
        Integer size = "OFFSET".equals(slot) ? intOf(form, "limit") : intOf(form, "pageSize");
        Long maxRequests = longOf(form, "maxRequests");
        Long maxRows = longOf(form, "maxRows");
        Long maxBytes = longOf(form, "maxBytes");
        Long maxDurationMs = longOf(form, "maxDurationMs");
        if (size == null || maxRequests == null || maxRows == null || maxBytes == null
                || maxDurationMs == null) {
            return false;
        }
        try {
            switch (slot) {
                case "PAGED" -> new com.gmweb.datasource.DataContract.HttpPagination(
                        text(form, "itemsField"), text(form, "hasNextField"), text(form, "pageEchoField"),
                        text(form, "pageParam"), text(form, "pageSizeParam"), size,
                        maxRequests, maxRows, maxBytes, maxDurationMs);
                case "OFFSET" -> new com.gmweb.datasource.DataContract.HttpOffsetPagination(
                        text(form, "itemsField"), text(form, "hasNextField"), text(form, "offsetEchoField"),
                        text(form, "offsetParam"), text(form, "limitParam"), size,
                        maxRequests, maxRows, maxBytes, maxDurationMs);
                default -> new com.gmweb.datasource.DataContract.HttpCursorPagination(
                        text(form, "itemsField"), text(form, "hasNextField"), text(form, "nextCursorField"),
                        text(form, "cursorParam"), text(form, "pageSizeParam"), size,
                        maxRequests, maxRows, maxBytes, maxDurationMs);
            }
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** 精确整数性：JSON 整数（int/long/BigInteger）或无符号十进制数字串；小数与浮点无效。 */
    private static boolean isExactIntegral(JsonNode value) {
        if (value.isNumber()) {
            return value.isIntegralNumber();
        }
        return value.isTextual() && value.asText().matches("[0-9]+");
    }

    private static String text(JsonNode form, String key) {
        JsonNode value = form.path(key);
        return value.isTextual() ? value.asText() : null;
    }

    private static BigInteger bigIntegerOf(JsonNode value) {
        return value.isNumber() ? value.bigIntegerValue() : new BigInteger(value.asText());
    }

    /** int 可表示范围内的精确整数才返回值；越界/小数/非法一律 null（不截断不回绕）。 */
    private static Integer intOf(JsonNode form, String key) {
        JsonNode value = form.path(key);
        if (!isExactIntegral(value)) {
            return null;
        }
        BigInteger parsed = bigIntegerOf(value);
        return parsed.bitLength() <= 31 ? parsed.intValue() : null;
    }

    /** long 可表示范围内的精确整数才返回值；越界/小数/非法一律 null（不截断不回绕）。 */
    private static Long longOf(JsonNode form, String key) {
        JsonNode value = form.path(key);
        if (!isExactIntegral(value)) {
            return null;
        }
        BigInteger parsed = bigIntegerOf(value);
        return parsed.bitLength() <= 63 ? parsed.longValue() : null;
    }

    private static Iterable<String> iterable(Iterator<String> iterator) {
        return () -> iterator;
    }

    // ---- 拒绝路径：恰一条 REJECTED{stage:"preview"}，再抛安全拒绝 ----

    private OpenApiImportRejection reject(String operator, OpenApiDocumentSource.RawInput input,
            List<OpenApiParseContract.OpenApiParseError> errors,
            OpenApiPreviewContract.PreviewAuditContext context) {
        return reject(operator, input == null ? null : input.documentSha256(),
                input == null ? null : input.size(), errors, context);
    }

    /** 定位成功后的拒绝：FAILED 信封 operation 三字段非空（§6.1 定位成功时非空）。 */
    private OpenApiImportRejection rejectLocated(String operator, OpenApiDocumentSource.RawInput input,
            List<OpenApiParseContract.OpenApiParseError> errors,
            OpenApiPreviewContract.PreviewAuditContext context) {
        return rejectLocated(operator, input == null ? null : input.documentSha256(),
                input == null ? null : input.size(), errors, context);
    }

    private OpenApiImportRejection rejectLocated(String operator, String documentSha256,
            Integer documentBytes, List<OpenApiParseContract.OpenApiParseError> errors,
            OpenApiPreviewContract.PreviewAuditContext context) {
        audit.previewRejected(operator, documentSha256, documentBytes, errors, context);
        OpenApiPreviewContract.OpenApiOperationRef operation = context == null
                || context.operationDigest() == null ? null
                        : new OpenApiPreviewContract.OpenApiOperationRef(context.operationMethod(),
                                context.operationDigest(), context.operationIdPresent());
        return new OpenApiImportRejection(documentSha256, documentBytes, errors, operation);
    }

    private OpenApiImportRejection reject(String operator, String documentSha256, Integer documentBytes,
            List<OpenApiParseContract.OpenApiParseError> errors,
            OpenApiPreviewContract.PreviewAuditContext context) {
        audit.previewRejected(operator, documentSha256, documentBytes, errors, context);
        // 定位失败（NOT_FOUND/MISMATCH）/早期失败的响应 operation 为 null（§6.1）；审计三字段由 context 承载
        return new OpenApiImportRejection(documentSha256, documentBytes, errors, null);
    }

    /** submit 拒绝：stage 为 submit，审计走 OPENAPI_IMPORT_REJECTED 且不记原文。 */
    private OpenApiImportRejection submitReject(String operator, String documentSha256, Integer documentBytes,
            List<OpenApiParseContract.OpenApiParseError> errors, String stage,
            OpenApiPreviewContract.PreviewAuditContext context) {
        audit.submitRejected(operator, documentSha256, documentBytes, errors, stage, context);
        OpenApiPreviewContract.OpenApiOperationRef operation = context == null
                || context.operationDigest() == null ? null
                        : new OpenApiPreviewContract.OpenApiOperationRef(context.operationMethod(),
                                context.operationDigest(), context.operationIdPresent());
        return new OpenApiImportRejection(documentSha256, documentBytes, errors, operation);
    }
}
