package uk.co.getsotto.access.identity;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import uk.co.getsotto.access.requests.WorkflowReadBudget;

@Configuration(proxyBeanMethods = false)
class WorkflowApiSecurity {
    @Bean
    @Order(1)
    SecurityFilterChain workflowApi(HttpSecurity http,
            @Value("${access.workflow-api.enabled:false}") boolean workflow,
            @Value("${access.connections.enabled:false}") boolean connections) {
        http.securityMatcher("/api/workflow/**")
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(routes -> routes.anyRequest().permitAll());
        if (workflow && connections) http.addFilterBefore(new WorkflowReadBudget(), AuthorizationFilter.class);
        return http.build();
    }
}
