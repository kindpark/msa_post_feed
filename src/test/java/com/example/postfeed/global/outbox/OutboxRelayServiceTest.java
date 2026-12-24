package com.example.postfeed.global.outbox;

import com.example.postfeed.global.event.EventMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OutboxRelayServiceTest {
    @InjectMocks
    OutboxRelayService relayService;
    @Mock
    OutboxRepository outboxRepository;
    @Mock
    RabbitTemplate rabbitTemplate;

    @Spy // 4. 실제 객체로 동작하면서 필요시 주입되도록 설정 (writeValueAsString 정상 실행용)
    ObjectMapper objectMapper = new ObjectMapper();
    @InjectMocks
    OutboxRelayService outboxRelayService;

    // 실패해야함
    @Test
    void outboxLateLoad(){
        Outbox row = new Outbox(
                "1",
                "like.created",
                objectMapper.writeValueAsString(EventMessage.ofPostLike(
                        1L, 1L, 2L
                )));
        // JPA @GeneratedValue 대신 테스트용 ID 주입
        ReflectionTestUtils.setField(row, "id", 1L);

        when(outboxRepository.findTop100ByStatusOrderByIdAsc("pending"))
                .thenReturn(List.of(row));

        doThrow(new AmqpConnectException(new java.net.ConnectException()))
                .when(rabbitTemplate).convertAndSend(anyString(),
                        anyString(), any(Object.class), any(CorrelationData.class));

        for(int i = 0; i < 15; i++){
            relayService.processPendingEvents();
        }
        assertThat(row.getStatus()).isEqualTo("pending");
    }

    @Test
    void breakJson(){

        String validJson = objectMapper.writeValueAsString(EventMessage.ofPostLike(
                        1L, 1L, 2L
                ));
        String brokenJson = validJson.substring(0, validJson.length() - 1);
        Outbox row = new Outbox(
                "1",
                "like.created",
                brokenJson);
        // JPA @GeneratedValue 대신 테스트용 ID 주입
        ReflectionTestUtils.setField(row, "id", 1L);

        when(outboxRepository.findTop100ByStatusOrderByIdAsc("pending"))
                .thenReturn(List.of(row));
        // when: 발송기 1회 실행 (기존에 있던 연결 실패 stub은 삭제)
        outboxRelayService.processPendingEvents();
        assertThat(row.getStatus()).isEqualTo("failed");
    }
    //
    @Test
    void returned() throws Exception{
        // 반송(returned) = 브로커는 메시지를 받았지만(ack) 라우팅 키에 묶인 큐가 없어 되돌려 보낸 것.
        // 큐 설정을 사람이 고쳐야 하므로 영구 실패로 정했다 → 한 번 만에 failed 가 돼야 한다.
        // 지금 코드는 일시 실패와 똑같이 세서 pending(1/10) 이 되므로 이 테스트는 실패해야 정상이다.

        // given: 정상 JSON 을 가진 pending 행 하나 (JSON 은 통과해야 convertAndSend 까지 간다)
        Outbox row = new Outbox(
                "1",
                "like.created",
                objectMapper.writeValueAsString(EventMessage.ofPostLike(
                        1L, 1L, 2L
                )));
        // DB 가 없으니 @GeneratedValue 대신 id 를 직접 넣는다
        ReflectionTestUtils.setField(row, "id", 1L);

        // given: 발송기가 DB 에서 pending 행을 찾으면 위의 행을 돌려준다
        when(outboxRepository.findTop100ByStatusOrderByIdAsc("pending"))
                .thenReturn(List.of(row));

        // given: 브로커가 할 일을 테스트가 대신 한다.
        // CorrelationData 는 서비스 안에서 new 로 만들어지므로 테스트에서 만들 수 없다.
        // 손댈 기회는 convertAndSend 가 불리는 순간뿐이라 doThrow 가 아닌 doAnswer 로 끼어든다.
        doAnswer(invocation -> {
            // convertAndSend(exchange, routingKey, message, correlationData) 의 4번째 인자 (0부터 세서 3)
            CorrelationData cd = invocation.getArgument(3);
            // 반송 정보. 서비스는 getReturned() 가 null 인지만 보므로 값은 아무거나 괜찮다 (312 = NO_ROUTE)
            ReturnedMessage returnedMessage = new ReturnedMessage(
                    new Message(new byte[0]),
                    312,
                    "NO_ROUTE",
                    "exchange",
                    "like.created"
                    );
            // ① 반송 표시를 먼저: 서비스는 future 를 기다린 "다음에" getReturned() 를 확인하므로
            //    confirm 보다 먼저 넣어 둬야 확인 시점에 반드시 채워져 있다
            cd.setReturned(returnedMessage);
            // ② 브로커 응답(confirm) 완료. 진짜 RabbitMQ 도 반송된 메시지에 ack 를 준다.
            //    이걸 안 하면 서비스의 getFuture().get(3초) 가 타임아웃으로 끝나 다른 이유로 실패한다
            cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            // convertAndSend 는 void 라 돌려줄 값이 없다
            return null;
        }).when(rabbitTemplate).convertAndSend(
                // 컴파일러는 인자 "타입"으로 오버로드를 고른다.
                // (String, String, Object, CorrelationData) 여야 서비스가 실제로 부르는 메서드에 stub 이 걸린다
                anyString(),
                // 전에는 여기가 Optional 이었다. Optional 은 String 이 아니라서
                // (String, Object, MessagePostProcessor, CorrelationData) 쪽 오버로드가 골라져
                // 서비스가 부르지 않는 메서드에 stub 이 걸렸다 → future 가 안 끝나 3초 타임아웃
                anyString(),
                // 이 줄은 우연히 동작한다. any() 가 matcher 를 하나 기록하고 null 을 돌려주고,
                // Mockito 는 넘어온 값(빈 Optional)이 아니라 기록된 matcher 개수(4개)를 보고 판단한다.
                // 3번째 인자는 원래 Object 라 any() 만 써도 같다
                Optional.ofNullable(any()),
                any(CorrelationData.class)
        );

        // when: 발송기 1회 실행 (영구 실패는 한 번 만에 판정돼야 하므로 반복하지 않는다)
        outboxRelayService.processPendingEvents();

        // then: 반송은 영구 실패 → failed
        assertThat(row.getStatus()).isEqualTo("failed");
    }

    @Test
    void 모르는_예외는_일시_실패로_보고_pending_을_유지한다() {
        // 영구 실패는 확실히 아는 것(JSON 깨짐, 반송)만. 나머지는 전부 일시 실패 (2026-12-01 결정).
        // 브로커 재시작 중에는 연결 실패가 아닌 다른 AmqpException 이 날 수 있는데,
        // 그걸 영구로 보내면 과제 1 에서 막은 "유실" 이 다른 길로 다시 생긴다
        Outbox row = new Outbox(
                "1",
                "like.created",
                objectMapper.writeValueAsString(EventMessage.ofPostLike(1L, 1L, 2L)));
        ReflectionTestUtils.setField(row, "id", 1L);
        when(outboxRepository.findTop100ByStatusOrderByIdAsc("pending"))
                .thenReturn(List.of(row));
        doThrow(new IllegalStateException("예상 못 한 오류"))
                .when(rabbitTemplate).convertAndSend(anyString(),
                        anyString(), any(Object.class), any(CorrelationData.class));

        for (int i = 0; i < 15; i++) {
            relayService.processPendingEvents();
        }

        assertThat(row.getStatus()).isEqualTo("pending");
        assertThat(row.getAttempts()).isEqualTo(15);
    }

    @Test
    void nack_은_일시_실패로_보고_pending_을_유지한다() {
        // nack = 브로커가 지금은 못 받는다(자원 부족 등). 브로커가 회복되면 보낼 수 있으므로 일시 실패
        Outbox row = new Outbox(
                "1",
                "like.created",
                objectMapper.writeValueAsString(EventMessage.ofPostLike(1L, 1L, 2L)));
        ReflectionTestUtils.setField(row, "id", 1L);
        when(outboxRepository.findTop100ByStatusOrderByIdAsc("pending"))
                .thenReturn(List.of(row));
        // returned 테스트와 같은 방식. 반송 표시 없이 confirm 만 nack(false) 으로 완료한다
        doAnswer(invocation -> {
            CorrelationData cd = invocation.getArgument(3);
            cd.getFuture().complete(new CorrelationData.Confirm(false, "test nack"));
            return null;
        }).when(rabbitTemplate).convertAndSend(anyString(),
                anyString(), any(Object.class), any(CorrelationData.class));

        for (int i = 0; i < 15; i++) {
            relayService.processPendingEvents();
        }

        assertThat(row.getStatus()).isEqualTo("pending");
    }

    @Test
    void 오래_끊기면_경고는_한_번만_복구되면_해제() {
        // 발송기 전체의 상태(첫 실패 시각, 경고했는지)를 본다. 시각은 Clock 으로 움직인다
        Outbox row = new Outbox(
                "1",
                "like.created",
                objectMapper.writeValueAsString(EventMessage.ofPostLike(1L, 1L, 2L)));
        ReflectionTestUtils.setField(row, "id", 1L);
        when(outboxRepository.findTop100ByStatusOrderByIdAsc("pending"))
                .thenReturn(List.of(row));
        doThrow(new AmqpConnectException(new java.net.ConnectException()))
                .when(rabbitTemplate).convertAndSend(anyString(),
                        anyString(), any(Object.class), any(CorrelationData.class));
        Instant start = Instant.parse("2026-12-01T00:00:00Z");

        // 끊긴 지 얼마 안 됨 → 경고 없음
        relayService.clock = Clock.fixed(start, ZoneOffset.UTC);
        relayService.processPendingEvents();
        assertThat(relayService.isOutageWarned()).isFalse();

        // 기준(1분)을 넘김 → 경고. 그 뒤로 계속 실패해도 경고 상태는 그대로 (다시 찍지 않는다)
        relayService.clock = Clock.fixed(start.plus(OutboxRelayService.OUTAGE_WARN_AFTER).plusSeconds(1), ZoneOffset.UTC);
        relayService.processPendingEvents();
        assertThat(relayService.isOutageWarned()).isTrue();
        relayService.processPendingEvents();
        assertThat(relayService.isOutageWarned()).isTrue();
        assertThat(row.getStatus()).isEqualTo("pending");

        // 브로커가 살아나 발송 성공 → 경고 해제, 행은 sent
        doAnswer(invocation -> {
            CorrelationData cd = invocation.getArgument(3);
            cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbitTemplate).convertAndSend(anyString(),
                anyString(), any(Object.class), any(CorrelationData.class));
        relayService.processPendingEvents();
        assertThat(relayService.isOutageWarned()).isFalse();
        assertThat(row.getStatus()).isEqualTo("sent");
    }

    @Test
    void 오래_보낼_것이_없다가_처음_실패하면_바로_경고하지_않는다() {
        // 장애 시간은 "마지막 성공"이 아니라 "첫 실패"부터 잰다.
        // 마지막 성공부터 재면, 보낼 이벤트가 없던 3시간까지 장애로 보고 첫 실패에 바로 경고한다
        Outbox sentRow = pendingRow(1L);
        Outbox failingRow = pendingRow(2L);
        when(outboxRepository.findTop100ByStatusOrderByIdAsc("pending"))
                .thenReturn(List.of(sentRow))
                .thenReturn(List.of(failingRow));
        // 첫 발송만 성공하고, 그 뒤로는 브로커에 연결되지 않는다
        doAnswer(invocation -> {
            CorrelationData cd = invocation.getArgument(3);
            cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).doThrow(new AmqpConnectException(new java.net.ConnectException()))
                .when(rabbitTemplate).convertAndSend(anyString(),
                        anyString(), any(Object.class), any(CorrelationData.class));

        // 01:00 발송 성공
        Instant success = Instant.parse("2026-12-01T01:00:00Z");
        relayService.clock = Clock.fixed(success, ZoneOffset.UTC);
        relayService.processPendingEvents();
        assertThat(sentRow.getStatus()).isEqualTo("sent");

        // 04:00 첫 실패 → 방금 끊겼으므로 경고 없음
        Instant firstFailure = success.plus(Duration.ofHours(3));
        relayService.clock = Clock.fixed(firstFailure, ZoneOffset.UTC);
        relayService.processPendingEvents();
        assertThat(failingRow.getAttempts()).isEqualTo(1);
        assertThat(relayService.isOutageWarned()).isFalse();

        // 첫 실패부터 기준(1분)을 넘김 → 경고
        relayService.clock = Clock.fixed(firstFailure.plus(OutboxRelayService.OUTAGE_WARN_AFTER).plusSeconds(1), ZoneOffset.UTC);
        relayService.processPendingEvents();
        assertThat(relayService.isOutageWarned()).isTrue();
        assertThat(failingRow.getStatus()).isEqualTo("pending");
    }

    private Outbox pendingRow(Long id) {
        Outbox row = new Outbox(
                String.valueOf(id),
                "like.created",
                objectMapper.writeValueAsString(EventMessage.ofPostLike(1L, 1L, 2L)));
        ReflectionTestUtils.setField(row, "id", id);
        return row;
    }
}
