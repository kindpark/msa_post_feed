package com.example.postfeed.global.common.outbox;

/**
 * 브로커만 살아나면 보낼 수 있는 실패 (일시 실패). 지금은 nack 에만 쓴다.
 * 발송기는 NonRetryableOutboxException 이 아닌 예외를 모두 일시 실패로 보므로,
 * 이 예외는 분류를 위해서가 아니라 "nack 이었다" 는 이유를 로그에 남기려고 둔다.
 */
public class RetryableOutboxException extends RuntimeException {
    public RetryableOutboxException(String message) {
        super(message);
    }
}
