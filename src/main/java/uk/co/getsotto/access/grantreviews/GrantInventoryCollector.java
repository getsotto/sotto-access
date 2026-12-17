package uk.co.getsotto.access.grantreviews;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.Member;
import uk.co.getsotto.access.sotto.ConnectionApi.InventoryGrant;

@Service
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class GrantInventoryCollector {
    private static final int MAX_ENVIRONMENTS = 10;
    private static final int MAX_GRANTS = 10_000;
    private static final int MAX_PAGES = 100;
    private static final Duration MAX_COLLECTION_TIME = Duration.ofMinutes(2);

    record EnvironmentInventory(String environment, UUID snapshot, Instant sourceTime, List<InventoryGrant> grants) {}

    private final OrganisationConnections connections;
    private final Clock clock;

    GrantInventoryCollector(OrganisationConnections connections, Clock clock) {
        this.connections = connections;
        this.clock = clock;
    }

    List<EnvironmentInventory> collect(Member owner, UUID campaign, String actor, Map<String, String> authorisations) {
        if (authorisations.isEmpty() || authorisations.size() > MAX_ENVIRONMENTS) {
            throw new IllegalArgumentException("Select between one and ten environments.");
        }
        Instant deadline = clock.instant().plus(MAX_COLLECTION_TIME);
        var inventory = new ArrayList<EnvironmentInventory>();
        int total = 0;
        for (var entry : authorisations.entrySet()) {
            var environment = collectEnvironment(owner, campaign, actor, entry.getKey(), entry.getValue(), deadline);
            total += environment.grants().size();
            if (total > MAX_GRANTS) throw incomplete();
            inventory.add(environment);
        }
        return List.copyOf(inventory);
    }

    private EnvironmentInventory collectEnvironment(Member owner, UUID campaign, String actor, String environment,
            String authorisation, Instant deadline) {
        Instant started = clock.instant();
        var recipients = new HashSet<String>();
        var cursors = new HashSet<String>();
        var grants = new ArrayList<InventoryGrant>();
        UUID snapshot = null;
        String next = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            if (!clock.instant().isBefore(deadline)) throw incomplete();
            var response = connections.inventoryPage(owner, environment, campaign, actor, authorisation, snapshot, next);
            snapshot = response.snapshot();
            for (var grant : response.grants()) {
                if (!recipients.add(grant.recipient())) throw incomplete();
                grants.add(grant);
            }
            next = response.next();
            if (next == null && clock.instant().isBefore(deadline)) {
                return new EnvironmentInventory(environment, snapshot, started, List.copyOf(grants));
            }
            if (!cursors.add(next)) throw incomplete();
        }
        throw incomplete();
    }

    private static IllegalArgumentException incomplete() {
        return new IllegalArgumentException("The inventory could not be completed. Obtain fresh Sotto authorisations and try again.");
    }
}
