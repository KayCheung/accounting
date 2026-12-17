package com.kltb.accounting.core.infrastructure.messaging;

/**
 * 终止本次消费尝试。
 * <p>
 * 基类写入失败回执并返回 CONSUME_SUCCESS，不再重投，也不触发账务回滚。
 * 是否记账：否。
 */
public class TerminalConsumeException extends RuntimeException {

    private final String errorCode;

    public TerminalConsumeException(String errorCode, String message) {
        super(message);
        this.errorCode = errorCode == null ? "" : errorCode;
    }

    public String getErrorCode() {
        return errorCode;
    }
}
