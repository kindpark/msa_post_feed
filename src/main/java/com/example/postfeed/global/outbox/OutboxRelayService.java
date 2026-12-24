package com.example.postfeed.global.outbox;

import com.example.postfeed.global.common.outbox.NonRetryableOutboxException;
import com.example.postfeed.global.common.outbox.RetryableOutboxException;
import com.example.postfeed.global.config.RabbitMQConfig;
import com.example.postfeed.global.event.EventMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * [Outbox 2단계: 발송기(relay)]
 * outbox 테이블에서 아직 안 보낸(pending) 행을 꺼내 RabbitMQ 로 보내고, 보낸 행은 sent 로 표시한다.
 * 누가 이벤트를 건네주는 게 아니라, 스스로 2초마다 DB 를 보고 일을 찾는다.
 *
 * 전달 보장: "최소 한 번" (at-least-once)
 *  - RabbitMQ 로 보낸 직후, sent 표시를 저장하기 전에 서버가 죽으면 그 행은 pending 으로 남아
 *    다음에 한 번 더 보내진다. 그래서 받는 쪽은 같은 이벤트가 두 번 와도 괜찮아야 한다
 *    (알림 서비스: event_id unique / X·탈퇴 정리: 두 번 지워도 결과가 같음).
 *
 * 실패 분류 (2026-12-01 결정, API_SPEC §9.3): "확실히 아는 것만 영구, 나머지는 전부 일시"
 *  - 영구 실패: JSON 깨짐, 반송(returned) → NonRetryableOutboxException → 바로 failed.
 *    failed 행은 사람이 원인을 고친 뒤 status 를 pending 으로 되돌리면 다시 보내진다.
 *  - 일시 실패: 그 밖의 전부 (연결 실패, 확인 응답 타임아웃, nack, 모르는 예외) → pending 그대로, 몇 번이든 다시 보낸다.
 *    브로커가 오래 죽어도 이벤트를 잃지 않는다. 대신 "오래 끊겼다"는 경고를 한 번 남긴다.
 *  - 대가: 모르는 예외가 사실 영구적인 문제라면 그 행은 계속 재시도된다. attempts 가 비정상적으로 큰 행을 찾아 확인한다.
 */
@Slf4j
@Service
@EnableScheduling
@RequiredArgsConstructor
public class OutboxRelayService {
    // 첫 실패 이후 이만큼 일시 실패만 이어지면 경고를 한 번 남긴다
    static final Duration OUTAGE_WARN_AFTER = Duration.ofMinutes(1);

    private final RabbitTemplate rabbitTemplate;
    private final OutboxRepository outboxRepository;
    private final ObjectMapper objectMapper;

    // 경고 판단에 쓰는 시계. 테스트에서 시각을 바꿀 수 있게 필드로 둔다
    Clock clock = Clock.systemUTC();
    // 발송기 전체의 상태 (행마다가 아니다). @Scheduled 는 한 스레드에서 순서대로 돌므로 동기화가 필요 없다.
    // 이번에 끊기기 시작한 시각(첫 일시 실패). null 이면 지금은 끊긴 상태가 아니다.
    // 실패할 때 비어 있으면 넣고, 성공하면 비운다. 마지막 성공부터 재면
    // 보낼 이벤트가 없던 시간까지 장애 시간에 들어가므로 첫 실패부터 잰다
    private Instant firstFailureAt;
    private boolean outageWarned = false;

    // 반복문 전체에 트랜젝션을 걸면, 중간의 행에 에러가 났을때 앞의 행들도
    // 롤백이 되어 다시 전송되기에
    // 매 반복문마다 트랜젝션을 줄수 없는 노릇이라..
    //  → 보충: 이 메서드에는 @Transactional 이 없지만, 아래 outboxRepository.save(...) 한 번 한 번이
    //    각자 자기 트랜잭션으로 바로 커밋된다 (JpaRepository 의 save 는 기본으로 @Transactional).
    //    그래서 "행마다 따로 커밋"이 이미 되고 있다. 50번째 행이 실패해도 1~49번째의 sent 표시는 남는다.
    //
    // fixedDelay = 2000: "이전 실행이 끝나고 나서" 2초 뒤에 다시 실행한다.
    //  (fixedRate 는 시작 시각 기준이라, 한 번이 오래 걸리면 다음 실행과 겹칠 수 있다)
    //  메서드에 파라미터가 있으면 스케줄러가 부를 수 없으므로 파라미터 없이 둔다.
    @Scheduled(fixedDelay = 2000)
    public void processPendingEvents() {
        // 1) 안 보낸 행을 오래된 순(id 오름차순)으로 최대 100개 꺼낸다.
        //    메서드 이름이 곧 쿼리: where status = ? order by id asc limit 100
        //    이 조회에 맞춰 엔티티에 (status, id) 인덱스를 걸어 두었다.
        //    한 번에 100개로 자르는 이유: 밀린 행이 많아도 한 주기가 너무 길어지지 않게. 남은 건 다음 주기에
        List<Outbox> pendingEvents = outboxRepository.findTop100ByStatusOrderByIdAsc("pending");

        for (Outbox outbox : pendingEvents) {
            try {
                // 2) 저장해 둔 JSON 문자열(payload)을 다시 EventMessage 객체로 읽는다.
                //    문자열을 그대로 convertAndSend 에 넣으면 JSON 변환기가 문자열을 한 번 더 감싸
                //    "\"{...}\"" 처럼 나가고, 받는 쪽이 EventMessage 로 읽지 못한다. 그래서 객체로 되돌려 보낸다
                EventMessage message = readPayload(outbox);

                // 3) RabbitMQ 로 전송. 라우팅 키 = 이벤트 type (예: "user.deleted")
                CorrelationData correlationData = new CorrelationData(outbox.getEventId());
                rabbitTemplate.convertAndSend(RabbitMQConfig.EXCHANGE_NAME, outbox.getType(), message, correlationData);
                // 브로커의 확인 응답(publisher confirm)을 기다린다
                CorrelationData.Confirm confirm = correlationData.getFuture().get(3, TimeUnit.SECONDS);

                if (!confirm.ack()) {
                    // nack: 브로커가 지금은 못 받는다 (자원 부족 등) → 나중에 다시
                    throw new RetryableOutboxException("RabbitMQ 브로커 Nack 응답 : " + confirm.reason());
                }
                if (correlationData.getReturned() != null) {
                    // 반송: 라우팅 키에 묶인 큐가 없다 → 사람이 큐 설정을 고쳐야 한다
                    throw new NonRetryableOutboxException("RabbitMQ 큐 라우팅 실패 (Returned) - routingKey: " + outbox.getType());
                }

                // 보냈으면 sent 로 바꾸고 저장(이 save 가 바로 커밋된다)
                // 다음 주기의 조회(status = pending)에는 더 이상 안 잡힌다 → 다시 보내지 않는다
                outbox.markAsSent();
                outboxRepository.save(outbox);
                onSuccess();
            } catch (InterruptedException e) {
                // 서버가 꺼지는 중이라는 신호. 표시를 되살리고 반복문을 멈춘다
                // (멈추지 않으면 꺼지는 중에도 남은 행을 보내고, sent 표시를 못 할 수 있다)
                Thread.currentThread().interrupt();
                break;
            } catch (NonRetryableOutboxException e) {
                // 영구 실패: 확실히 아는 것만 (JSON 깨짐, 반송). 사람이 고쳐야 하므로 바로 failed
                outbox.increaseAttempts();
                outbox.markAsFailed();
                log.error("아웃박스 이벤트 발행 영구 실패 - id: {}, type: {}, error: {}",
                        outbox.getId(), outbox.getType(), e.getMessage(), e);
                save(outbox);
            } catch (Exception e) {
                // 일시 실패: 그 밖의 전부 (연결 실패, 확인 응답 타임아웃, nack, 모르는 예외).
                // 상태는 pending 그대로, 시도 횟수만 기록 → 다음 주기에 다시 시도된다
                outbox.increaseAttempts();
                log.debug("아웃박스 이벤트 발행 일시 실패 ({}번째) - id: {}, error: {}",
                        outbox.getAttempts(), outbox.getId(), e.toString());
                save(outbox);
                onTransientFailure(e);
            }
        }
    }

    private EventMessage readPayload(Outbox outbox) {
        try {
            EventMessage message = objectMapper.readValue(outbox.getPayload(), EventMessage.class);
            // payload 가 JSON "null" 이면 예외 없이 null 이 온다
            if (message == null) {
                throw new NonRetryableOutboxException("JSON 파싱 에러: payload 가 null");
            }
            return message;
        } catch (JacksonException e) {
            throw new NonRetryableOutboxException("JSON 파싱 에러", e);
        }
    }

    private void onSuccess() {
        if (outageWarned) {
            long downSeconds = (firstFailureAt != null)
                    ? Duration.between(firstFailureAt, clock.instant()).toSeconds()
                    : 0L;
            log.info("아웃박스 발행 복구됨 - 끊긴 시간: {}초", downSeconds);
            outageWarned = false;
        }
        firstFailureAt = null;
    }

    private void onTransientFailure(Exception e) {
        Instant now = clock.instant();
        if(firstFailureAt == null){
            firstFailureAt = now;
        }
        Duration down = Duration.between(firstFailureAt, now);
        if (!outageWarned && down.compareTo(OUTAGE_WARN_AFTER) >= 0) {
            // 행마다·주기마다가 아니라 끊긴 동안 한 번만. 복구되면 onSuccess 가 "복구됨" 을 한 번 남긴다
            log.warn("아웃박스 발행이 {}초째 실패 중입니다. RabbitMQ 상태를 확인하세요. 마지막 오류: {}",
                    down.toSeconds(), e.toString());
            outageWarned = true;
        }
    }

    // 실패 상태·시도 횟수도 즉시 커밋한다. 이 save 까지 실패하면(DB 장애) 로그만 남기고 다음 행으로 넘어간다.
    // DB 에는 이전 상태가 그대로 있으므로 다음 주기에 다시 시도된다
    private void save(Outbox outbox) {
        try {
            outboxRepository.save(outbox);
        } catch (Exception dbEx) {
            log.error("아웃박스 실패 상태 업데이트 중 DB 오류 발생 - id: {}", outbox.getId(), dbEx);
        }
    }

    // 테스트에서 경고 상태를 확인할 때 쓴다
    boolean isOutageWarned() {
        return outageWarned;
    }
}
