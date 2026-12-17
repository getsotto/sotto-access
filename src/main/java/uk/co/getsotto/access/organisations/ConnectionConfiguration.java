package uk.co.getsotto.access.organisations;

import java.io.IOException;
import java.nio.file.Path;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.support.TransactionTemplate;
import uk.co.getsotto.access.identity.SottoRegistration;
import uk.co.getsotto.access.sotto.ConnectionApi;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class ConnectionConfiguration {
    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler organisationLifecycleScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        // Each fixed delay scan occupies one worker while waiting on Sotto.
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("organisation-lifecycle-");
        return scheduler;
    }

    @Bean
    CredentialKeys credentialKeys(@Value("${access.connections.key-file}") Path keyFile) throws IOException {
        return new CredentialKeys(keyFile);
    }

    @Bean
    OrganisationConnections organisationConnections(SottoRegistration config, JdbcTemplate db, TransactionTemplate tx,
            ConnectionApi api, CredentialKeys keys, @Value("${access.cloud.policy.enabled:false}") boolean cloudPolicyEnabled) {
        return new OrganisationConnections(config.issuer().toString(), db, tx, keys, api, cloudPolicyEnabled);
    }

    @Bean
    PendingAttempts pendingAttempts(OrganisationConnections connections) { return new PendingAttempts(connections); }

    record PendingAttempts(OrganisationConnections connections) {
        @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
        void recover() { connections.retryPending(); }
    }
}
