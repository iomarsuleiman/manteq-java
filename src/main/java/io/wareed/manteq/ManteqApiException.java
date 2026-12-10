package io.wareed.manteq;

public final class ManteqApiException extends RuntimeException {
    private final int status;
    private final String code;
    private final String param;
    private final String requestId;
    private final Long retryAfterSeconds;

    public ManteqApiException(int status, String code, String message) {
        this(status, code, message, null, null, null);
    }

    public ManteqApiException(int status, String code, String message, String param, String requestId, Long retryAfterSeconds) {
        super(message);
        this.status = status;
        this.code = code;
        this.param = param;
        this.requestId = requestId;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public int getStatus() { return status; }
    public String getCode() { return code; }
    public String getParam() { return param; }
    public String getRequestId() { return requestId; }
    public Long getRetryAfterSeconds() { return retryAfterSeconds; }
}
