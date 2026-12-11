package com.gmweb.openapiimport;

import com.gmweb.routing.Dataset;
import com.gmweb.routing.DatasetBinding;
import com.gmweb.routing.DatasetBindingRepository;
import com.gmweb.routing.DatasetCatalogService;
import com.gmweb.routing.DatasetRepository;
import com.gmweb.routing.RoutingContract.BindingForm;
import com.gmweb.routing.RoutingContract.DatasetForm;
import com.gmweb.routing.RoutingJson;
import com.gmweb.security.TenantContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * CREATE_NEW 单事务 facade（D06 §4.2 路径 B）：只在调用方完成游戏边界、metadata 与
 * validateDatasetForm/validateMappingCore 之后打开事务。事务内只做 key 查重、
 * dataset+binding 插入与 {@code OPENAPI_IMPORT_SUBMITTED}；不做网络、不复制游戏边界。
 * 并发同 key 由既有 {@code uq_dataset_key} 兜底，恰一成功。
 */
@Service
public class OpenApiImportCommitService {

    private final DatasetRepository datasets;
    private final DatasetBindingRepository bindings;
    private final RoutingJson json;
    private final OpenApiImportAudit audit;
    private final TransactionTemplate transaction;

    public OpenApiImportCommitService(DatasetRepository datasets, DatasetBindingRepository bindings,
                                      RoutingJson json, OpenApiImportAudit audit, TransactionTemplate transaction) {
        this.datasets = datasets;
        this.bindings = bindings;
        this.json = json;
        this.audit = audit;
        this.transaction = transaction;
    }

    public record CommitResult(long datasetId, long bindingId, long bindingVersion) {
    }

    public CommitResult commit(DatasetForm form, BindingForm binding, String operator,
                               String documentSha256, Integer documentBytes,
                               OpenApiPreviewContract.PreviewAuditContext context) {
        try {
            return transaction.execute(status -> {
                long tenant = TenantContext.require();
                if (datasets.existsByTenantIdAndGameIdAndKey(tenant, form.gameId(), form.key())) {
                    throw new IllegalArgumentException("该游戏内已存在同名数据集标识");
                }
                Dataset dataset = new Dataset();
                dataset.setTenantId(tenant);
                dataset.setGameId(form.gameId());
                dataset.setKey(form.key());
                dataset.setName(form.name());
                dataset.setFieldsJson(json.write(form.fields()));
                Dataset saved = datasets.saveAndFlush(dataset);
                DatasetBinding row = new DatasetBinding();
                row.setTenantId(tenant);
                row.setDatasetId(saved.getId());
                row.setDataSourceId(binding.dataSourceId());
                row.setName(binding.name());
                row.setDefinitionJson(json.write(binding));
                row.setEnabled(binding.enabled());
                DatasetBinding savedBinding = bindings.saveAndFlush(row);
                audit.submittedInCurrentTransaction(operator, documentSha256, documentBytes, context,
                        "CREATE", null, saved.getId());
                return new CommitResult(saved.getId(), savedBinding.getId(), savedBinding.getVersion());
            });
        } catch (DataIntegrityViolationException duplicate) {
            throw new IllegalArgumentException("该游戏内已存在同名数据集标识");
        }
    }

}
