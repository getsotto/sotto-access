package uk.co.getsotto.access.grantreviews;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.Member;
import uk.co.getsotto.access.sotto.ConnectionApi.InventoryGrant;
import uk.co.getsotto.access.sotto.ConnectionApi.InventoryPage;

class GrantInventoryCollectorTest {
    private final OrganisationConnections connections = mock(OrganisationConnections.class);
    private final Member owner = new Member("https://sotto.test", "team", UUID.randomUUID(), null);
    private final UUID campaign = UUID.randomUUID();
    private final UUID snapshot = UUID.randomUUID();
    private final Instant now = Instant.parse("2026-12-17T12:00:00Z");
    private final GrantInventoryCollector collector = new GrantInventoryCollector(connections, Clock.fixed(now, ZoneOffset.UTC));
    private final InventoryGrant first = new InventoryGrant("member-a", 1, 1);
    private final InventoryGrant second = new InventoryGrant("member-b", 2, 1);

    @Test
    void returnsScopedEvidenceOnlyAfterTheLastPage() {
        when(connections.inventoryPage(owner, "dev", campaign, "owner", "token", null, null))
                .thenReturn(new InventoryPage(snapshot, List.of(first), "next"));
        when(connections.inventoryPage(owner, "dev", campaign, "owner", "token", snapshot, "next"))
                .thenReturn(new InventoryPage(snapshot, List.of(second), null));

        assertThat(collector.collect(owner, campaign, "owner", Map.of("dev", "token")))
                .containsExactly(new GrantInventoryCollector.EnvironmentInventory("dev", snapshot, now, List.of(first, second)));
    }

    @Test
    void rejectsDuplicateEntriesAndAnUnavailableContinuation() {
        when(connections.inventoryPage(owner, "dev", campaign, "owner", "token", null, null))
                .thenReturn(new InventoryPage(snapshot, List.of(first), "next"));
        when(connections.inventoryPage(owner, "dev", campaign, "owner", "token", snapshot, "next"))
                .thenReturn(new InventoryPage(snapshot, List.of(first), null))
                .thenThrow(new OrganisationConnections.MetadataUnavailable());

        assertThatThrownBy(() -> collector.collect(owner, campaign, "owner", Map.of("dev", "token")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> collector.collect(owner, campaign, "owner", Map.of("dev", "token")))
                .isInstanceOf(OrganisationConnections.MetadataUnavailable.class);
    }
}
