package com.example.demo.exception;

/**
 * 业务异常：用于把「可预期的、需要展示给用户」的错误从下层服务抛出到控制层。
 *
 * <p>例如图片为空、语言模型缺失、图片格式不支持等，都属于业务上可预期的失败，
 * 不是系统 Bug。把这些情况封装成 {@code ApiException} 后，
 * {@link GlobalExceptionHandler} 会统一捕获并转成友好的 JSON 错误响应
 * （HTTP 400 + {@code {"error": "..."}}），前端可直接把 message 显示出来。</p>
 *
 * <p>这样做的好处是：业务代码不必关心 HTTP 状态码和响应格式，
 * 只管抛出带有清晰描述的异常即可。</p>
 */
public class ApiException extends RuntimeException {

    /** HTTP 状态码，默认 400（业务请求错误）；任务类错误用 409/410/429，模型类错误用 503。 */
    private final int status;

    /**
     * 仅带错误描述的构造器，默认返回 HTTP 400。
     *
     * @param message 面向用户的错误提示
     */
    public ApiException(String message) {
        this(message, 400);
    }

    /**
     * 带错误描述与自定义 HTTP 状态码的构造器（方案 3.9 错误分类）。
     *
     * @param message 面向用户的错误提示
     * @param status  HTTP 状态码，如 409（冲突）、410（已过期）、429（限流）
     */
    public ApiException(String message, int status) {
        this(message, null, status);
    }

    /**
     * 带错误描述和底层原因的构造器，用于包装 IOException 等底层异常时保留堆栈信息。
     *
     * @param message 面向用户的错误提示
     * @param cause   导致该异常的底层原因
     */
    public ApiException(String message, Throwable cause) {
        this(message, cause, 400);
    }

    /**
     * 完整构造器。
     *
     * @param message 面向用户的错误提示
     * @param cause   底层原因，可为 null
     * @param status  HTTP 状态码
     */
    public ApiException(String message, Throwable cause, int status) {
        super(message, cause);
        this.status = status;
    }

    /** @return 本异常对应的 HTTP 状态码 */
    public int getStatus() {
        return status;
    }
}
