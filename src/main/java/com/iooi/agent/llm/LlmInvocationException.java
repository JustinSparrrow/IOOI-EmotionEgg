package com.iooi.agent.llm;

/**
 * 大模型调用异常：携带标准化降级原因码（{@code reason}），供可靠性状态机精准落库 {@code agent_runs}。
 *
 * <p>标准原因码：
 * <ul>
 *   <li>{@code timeout}：模型响应超时</li>
 *   <li>{@code invalid_output}：模型返回空内容或无法解析为合法 JSON 契约</li>
 *   <li>{@code provider_error}：上游 API 5xx / 限流 / 网络故障</li>
 * </ul>
 */
public class LlmInvocationException extends RuntimeException {

    public static final String REASON_TIMEOUT = "timeout";
    public static final String REASON_INVALID_OUTPUT = "invalid_output";
    public static final String REASON_PROVIDER_ERROR = "provider_error";

    private final String reason;

    public LlmInvocationException(String reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public String getReason() {
        return reason;
    }
}
