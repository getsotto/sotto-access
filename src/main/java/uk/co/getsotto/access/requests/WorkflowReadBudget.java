package uk.co.getsotto.access.requests;

import java.io.IOException;
import java.util.concurrent.Semaphore;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/** Keep workflow traffic from monopolising the upstream and database capacity shared with the browser. */
public final class WorkflowReadBudget extends OncePerRequestFilter {
    private static final int MAX_CONCURRENT_READS = 8;
    private static final int MAX_CONCURRENT_ACTIONS = 2;
    private final Semaphore actions = new Semaphore(MAX_CONCURRENT_ACTIONS);
    private final Semaphore reads = new Semaphore(MAX_CONCURRENT_READS);

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // Leave capacity for reads used to recover uncertain action responses.
        var budget = "POST".equals(request.getMethod()) ? actions : reads;
        if (!budget.tryAcquire()) {
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write("{\"error\":\"unavailable\"}");
            return;
        }
        try {
            chain.doFilter(request, response);
        } finally {
            budget.release();
        }
    }
}
