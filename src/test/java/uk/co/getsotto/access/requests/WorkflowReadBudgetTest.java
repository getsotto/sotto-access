package uk.co.getsotto.access.requests;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class WorkflowReadBudgetTest {
    @Test
    void occupiedActionSlotsLeaveIndependentReadCapacity() throws Exception {
        var budget = new WorkflowReadBudget();
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var holdAction = (java.util.concurrent.Callable<Void>) () -> {
                budget.doFilter(new MockHttpServletRequest("POST", "/api/workflow/v1/requests/a/actions"),
                        new MockHttpServletResponse(), (request, response) -> {
                            entered.countDown();
                            try {
                                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new AssertionError(interrupted);
                            }
                        });
                return null;
            };
            var first = workers.submit(holdAction);
            var second = workers.submit(holdAction);
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                var excess = new MockHttpServletResponse();
                budget.doFilter(new MockHttpServletRequest("POST", "/api/workflow/v1/requests/a/actions"),
                        excess, (request, response) -> { throw new AssertionError("excess action admitted"); });
                assertThat(excess.getStatus()).isEqualTo(503);
                var read = new MockHttpServletResponse();
                budget.doFilter(new MockHttpServletRequest("GET", "/api/workflow/v1/requests/a"),
                        read, (request, response) -> read.setStatus(204));
                assertThat(read.getStatus()).isEqualTo(204);
            } finally {
                release.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
        }
    }
}
