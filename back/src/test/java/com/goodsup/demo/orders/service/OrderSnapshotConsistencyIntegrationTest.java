package com.goodsup.demo.orders.service;

import com.goodsup.demo.common.AbstractConcurrencyIntegrationTest;
import com.goodsup.demo.goods.domain.GoodsFunding;
import com.goodsup.demo.goods.domain.GoodsFundingRepository;
import com.goodsup.demo.orders.domain.OrdersRepository;
import com.goodsup.demo.orders.dto.request.ParticipateGoodsFundingRequest;
import com.goodsup.demo.payment.domain.OutboxEventRepository;
import com.goodsup.demo.payment.domain.enums.PaymentMethod;
import com.goodsup.demo.payment.domain.PaymentRepository;
import com.goodsup.demo.user.domain.User;
import com.goodsup.demo.user.domain.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 적대적 시나리오: participateGoodsFunding은 getUser(일관된 읽기)로 REPEATABLE READ 스냅샷을 먼저 만든 뒤
 * 락 읽기(findByIdForUpdate)로 대기한다. 락 획득 후의 일관된 읽기(sum, findAllByGoodsFundingId)가
 * 락 대기 중 커밋된 다른 트랜잭션의 주문을 못 보는지 확인한다.
 * 기록: docs/experiments/adversarial-test-log-order.md
 */
class OrderSnapshotConsistencyIntegrationTest extends AbstractConcurrencyIntegrationTest {

    @Autowired private UserRepository userRepository;
    @Autowired private GoodsFundingRepository goodsFundingRepository;
    @Autowired private OrdersRepository ordersRepository;
    @Autowired private OrderService orderService;
    @Autowired private PaymentRepository paymentRepository;
    @Autowired private OutboxEventRepository outboxEventRepository;

    @AfterEach
    void cleanUp() {
        paymentRepository.deleteAllInBatch();
        outboxEventRepository.deleteAllInBatch();
        ordersRepository.deleteAllInBatch();
        goodsFundingRepository.deleteAllInBatch();
        userRepository.deleteAllInBatch();
    }

    @Test
    void 같은_사용자가_동시에_여러_번_요청해도_인당_한도를_넘지_않는다() throws InterruptedException {
        Long goodsFundingId = newFunding(100, 1);
        Long userId = newUser("same-user");

        int successCount = runConcurrently(10, i -> userId, goodsFundingId);

        assertThat(successCount).isEqualTo(1);
        assertThat(ordersRepository.count()).isEqualTo(1);
    }

    @Test
    void 목표_달성_시_outbox_이벤트가_한_건_기록되고_Payment는_참여_트랜잭션에서_만들지_않는다() throws InterruptedException {
        int target = 30;
        Long goodsFundingId = newFunding(target, 1);
        List<Long> userIds = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            userIds.add(newUser("p" + i));
        }

        runConcurrently(100, userIds::get, goodsFundingId);

        assertThat(ordersRepository.count()).isEqualTo(target);
        assertThat(outboxEventRepository.count()).isEqualTo(1);
        assertThat(paymentRepository.count()).isZero(); // ADR-0008: 릴레이가 생성
    }

    private Long newFunding(int target, int maxPerUser) {
        User host = userRepository.saveAndFlush(User.builder()
                .email("host@snapshot-test.com").password("password").nickname("host").build());
        return goodsFundingRepository.saveAndFlush(GoodsFunding.builder()
                .host(host).title("스냅샷 테스트").description("설명").price(1000)
                .targetQuantity(target).maxQuantityPerUser(maxPerUser)
                .deadlineAt(LocalDateTime.now().plusDays(1)).build()).getId();
    }

    private Long newUser(String name) {
        return userRepository.saveAndFlush(User.builder()
                .email(name + "@snapshot-test.com").password("password").nickname(name).build()).getId();
    }

    private int runConcurrently(int requests, java.util.function.IntFunction<Long> userIdOf, Long goodsFundingId)
            throws InterruptedException {
        ExecutorService executor = Executors.newFixedThreadPool(Math.min(requests, 30));
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(requests);
        AtomicInteger success = new AtomicInteger();
        for (int i = 0; i < requests; i++) {
            Long userId = userIdOf.apply(i);
            executor.submit(() -> {
                try {
                    start.await();
                    orderService.participateGoodsFunding(userId, goodsFundingId,
                            new ParticipateGoodsFundingRequest(1, PaymentMethod.CARD));
                    success.incrementAndGet();
                } catch (Exception ignored) {
                    // 정상 거절은 무시한다.
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();
        executor.shutdown();
        return success.get();
    }
}
