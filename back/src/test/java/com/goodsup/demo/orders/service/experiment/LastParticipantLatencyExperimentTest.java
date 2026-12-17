package com.goodsup.demo.orders.service.experiment;

import com.goodsup.demo.common.AbstractConcurrencyIntegrationTest;
import com.goodsup.demo.goods.domain.GoodsFunding;
import com.goodsup.demo.goods.domain.GoodsFundingRepository;
import com.goodsup.demo.notification.domain.NotificationRepository;
import com.goodsup.demo.orders.domain.OrdersRepository;
import com.goodsup.demo.orders.dto.request.ParticipateGoodsFundingRequest;
import com.goodsup.demo.orders.service.OrderService;
import com.goodsup.demo.payment.domain.OutboxEventRepository;
import com.goodsup.demo.payment.domain.enums.PaymentMethod;
import com.goodsup.demo.payment.domain.PaymentRepository;
import com.goodsup.demo.user.domain.User;
import com.goodsup.demo.user.domain.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * ADR-0008 실험 1: 목표 수량 N별 "마지막 참여 요청"의 응답 시간(= 공구 락 점유 시간의 상한).
 * 순차 실행이며 동시성은 없다(마지막 요청 한 건의 비용만 본다). 같은 테스트를 변경 전/후 커밋에서 돌려 비교한다.
 *
 * 실행: LATENCY_EXPERIMENT=true ./gradlew test --tests '*LastParticipantLatencyExperimentTest' -i
 * 로컬 MySQL Testcontainers 기준 상대 비교이며 절대값은 프로덕션 근거로 쓰지 않는다.
 */
@Slf4j
@EnabledIfEnvironmentVariable(named = "LATENCY_EXPERIMENT", matches = "true")
class LastParticipantLatencyExperimentTest extends AbstractConcurrencyIntegrationTest {

    private static final int[] TARGETS = {10, 100, 500};
    private static final int TRIALS = 5;

    @Autowired private UserRepository userRepository;
    @Autowired private GoodsFundingRepository goodsFundingRepository;
    @Autowired private OrdersRepository ordersRepository;
    @Autowired private PaymentRepository paymentRepository;
    @Autowired private OutboxEventRepository outboxEventRepository;
    @Autowired private NotificationRepository notificationRepository;
    @Autowired private OrderService orderService;

    @AfterEach
    void cleanUp() {
        clearFundingData();
        userRepository.deleteAllInBatch();
    }

    private void clearFundingData() {
        notificationRepository.deleteAllInBatch();
        paymentRepository.deleteAllInBatch();
        outboxEventRepository.deleteAllInBatch();
        ordersRepository.deleteAllInBatch();
        goodsFundingRepository.deleteAllInBatch();
    }

    @Test
    void 목표_수량별_마지막_참여_요청_응답시간을_측정한다() {
        User host = userRepository.saveAndFlush(
                User.builder().email("host@latency.com").password("password").nickname("host").build());
        int maxTarget = TARGETS[TARGETS.length - 1];
        List<User> users = new ArrayList<>();
        for (int i = 0; i < maxTarget; i++) {
            users.add(User.builder().email("u" + i + "@latency.com").password("password").nickname("u" + i).build());
        }
        users = userRepository.saveAllAndFlush(users);

        runTrial(host, users, 10); // 워밍업(JIT·커넥션 풀). 결과는 버린다.
        clearFundingData();

        for (int target : TARGETS) {
            List<Double> lastMillis = new ArrayList<>();
            List<Double> otherAvgMillis = new ArrayList<>();
            for (int trial = 0; trial < TRIALS; trial++) {
                double[] result = runTrial(host, users, target);
                lastMillis.add(result[0]);
                otherAvgMillis.add(result[1]);
                clearFundingData();
            }
            log.info("[LATENCY] N={} 마지막 참여 ms: median={} min={} max={} | 그 외 참여 평균 ms(trial 평균)={}",
                    target, fmt(median(lastMillis)), fmt(Collections.min(lastMillis)), fmt(Collections.max(lastMillis)),
                    fmt(otherAvgMillis.stream().mapToDouble(Double::doubleValue).average().orElse(0)));
        }
    }

    /** @return [마지막 참여 요청 ms, 그 앞 N-1건의 평균 ms] */
    private double[] runTrial(User host, List<User> users, int target) {
        GoodsFunding funding = goodsFundingRepository.saveAndFlush(GoodsFunding.builder()
                .host(host).title("지연 측정").description("설명").price(1000)
                .targetQuantity(target).maxQuantityPerUser(1)
                .deadlineAt(LocalDateTime.now().plusDays(30)).build());

        long othersNanos = 0;
        for (int i = 0; i < target - 1; i++) {
            long start = System.nanoTime();
            orderService.participateGoodsFunding(users.get(i).getId(), funding.getId(),
                    new ParticipateGoodsFundingRequest(1, PaymentMethod.CARD));
            othersNanos += System.nanoTime() - start;
        }
        long start = System.nanoTime();
        orderService.participateGoodsFunding(users.get(target - 1).getId(), funding.getId(),
                new ParticipateGoodsFundingRequest(1, PaymentMethod.CARD));
        long lastNanos = System.nanoTime() - start;

        double othersAvg = target > 1 ? othersNanos / 1_000_000.0 / (target - 1) : 0;
        return new double[]{lastNanos / 1_000_000.0, othersAvg};
    }

    private static double median(List<Double> values) {
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        return sorted.get(sorted.size() / 2);
    }

    private static String fmt(double value) {
        return String.format("%.1f", value);
    }
}
