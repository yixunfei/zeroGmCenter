package com.gmweb.openapiimport;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

/**
 * 导入边界局部异常映射（§3.1 传输纪律）：multipart 解析失败发生在 handler 选择之前，
 * 控制器局部 @ExceptionHandler 不可达；本 advice 仅覆盖 multipart 专属异常类型——当前
 * 全仓唯一 multipart 端点是 /parse，故对其他端点行为零改变。servlet 上限拒绝映射为
 * 400 VALIDATION_ERROR（不回显上传文件名/请求原文），不落入通用 500。
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice
public class OpenApiImportErrorAdvice {

    @ExceptionHandler({MaxUploadSizeExceededException.class, MultipartException.class,
            MissingServletRequestPartException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    com.gmweb.web.ApiResponse<Void> multipartBoundary(Exception ex) {
        // 上传边界拒绝发生在文档完整读取前：摘要缺省；可能先于方法授权，不读未授权文档/不写审计
        return OpenApiImportController.rejectedEnvelope();
    }
}
