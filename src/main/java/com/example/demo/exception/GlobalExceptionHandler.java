package com.example.demo.exception;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 全局异常处理器。
 *
 * <p>{@code @RestControllerAdvice} 是一个全局增强注解，它拦截所有控制器抛出的异常，
 * 在这里统一转换成结构一致的 JSON 响应。前端因此总能读到 {@code error} 字段，
 * 不必到处写 try/catch 来处理后端的 500 错误页面。</p>
 *
 * <p>本类按异常的「具体程度」分别处理：</p>
 * <ol>
 *   <li>{@link ApiException}：业务异常，返回 400 + 具体原因；</li>
 *   <li>{@link MaxUploadSizeExceededException}：图片超过配置上限，返回 413；</li>
 *   <li>{@link NoResourceFoundException}：请求的静态资源不存在（如浏览器自动探测的
 *       favicon.ico），属正常现象，安静返回 404，不刷异常堆栈；</li>
 *   <li>兜底的 {@link Exception}：未预料的系统错误，记录完整堆栈后返回 500。</li>
 * </ol>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * 处理业务异常。这类异常的消息本身就是给用户看的提示，直接透传。
     *
     * <p>状态码由异常自身携带（方案 3.9 错误分类）：文件类默认 400、
     * 任务类 409/410/429、模型类 503，未识别的码兜底为 400。</p>
     *
     * @param e 业务异常
     * @return 按异常携带状态码返回，响应体含 error 字段
     */
    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> handleApi(ApiException e) {
        HttpStatus status = HttpStatus.resolve(e.getStatus());
        if (status == null) {
            status = HttpStatus.BAD_REQUEST;
        }
        return response(status, e.getMessage());
    }

    /**
     * 处理上传文件超限异常。
     *
     * <p>该异常由 Spring 的 multipart 解析器在请求体超过
     * {@code spring.servlet.multipart.max-file-size} 时抛出。
     * 这里把原始的英文技术描述替换成明确的中文提示，并给出 10MB 的限制值。</p>
     *
     * @param e 上传超限异常
     * @return HTTP 413 Payload Too Large
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, Object>> handleTooLarge(MaxUploadSizeExceededException e) {
        return response(HttpStatus.PAYLOAD_TOO_LARGE, "图片过大，请上传 10MB 以内的图片");
    }

    /**
     * 处理静态资源不存在的异常。
     *
     * <p>浏览器会自动请求 {@code /favicon.ico} 等固定路径，静态目录没有该文件时
     * Spring 会抛出本异常。这是正常现象而非系统错误：安静返回 404 即可，
     * 不必像兜底异常那样记录完整堆栈污染日志。</p>
     *
     * @param e 静态资源不存在异常
     * @return HTTP 404，响应体含 error 字段
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> handleNoResource(NoResourceFoundException e) {
        log.debug("静态资源不存在: {}", e.getResourcePath());
        return response(HttpStatus.NOT_FOUND, "资源不存在");
    }

    /**
     * 兜底处理所有未分类异常。
     *
     * <p>这类异常通常是程序 Bug 或环境问题（例如 JNA 加载原生库失败）。
     * 服务端必须记录完整堆栈便于排查，但返回给客户端时只带简短描述，
     * 避免暴露内部实现细节。</p>
     *
     * @param e 任意未处理的异常
     * @return HTTP 500
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleOther(Exception e) {
        log.error("未处理异常", e);
        return response(HttpStatus.INTERNAL_SERVER_ERROR, "服务异常: " + e.getMessage());
    }

    /**
     * 构造统一格式的错误响应体。
     *
     * <p>使用 {@link LinkedHashMap} 而非 HashMap，是为了让 JSON 中字段顺序稳定，
     * 便于调试和日志阅读。目前只有一个 error 字段，但结构上易于后续扩展
     * （如增加 code、timestamp 等）。</p>
     *
     * @param status  要返回的 HTTP 状态码
     * @param message 错误信息
     * @return 装配好的 ResponseEntity
     */
    private ResponseEntity<Map<String, Object>> response(HttpStatus status, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", message);
        return ResponseEntity.status(status).body(body);
    }
}
