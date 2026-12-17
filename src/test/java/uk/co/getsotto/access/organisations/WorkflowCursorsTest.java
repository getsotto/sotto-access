package uk.co.getsotto.access.organisations;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import uk.co.getsotto.access.identity.SottoIdentity;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkflowCursorsTest {
    @Test
    void cursorIsOpaqueAndBoundToItsActorOrganisationAndCollection(@TempDir Path temp) throws Exception {
        Path key = temp.resolve("keys");
        Files.writeString(key, "current=test\ntest=" + Base64.getEncoder().encodeToString(new byte[32]));
        var cursors = new WorkflowCursors(new CredentialKeys(key));
        var actor = new SottoIdentity("https://sotto.test", "viewer");
        var position = new WorkflowCursors.Position("hidden sort key", "env-secret");
        String cursor = cursors.encode(actor, "org", "catalogue", position);
        assertThat(cursor).doesNotContain("hidden", "env-secret");
        assertThat(cursors.decode(actor, "org", "catalogue", cursor)).isEqualTo(position);
        assertThatThrownBy(() -> cursors.decode(actor, "other", "catalogue", cursor))
                .isInstanceOf(WorkflowCursors.Invalid.class);
        assertThatThrownBy(() -> cursors.decode(actor, "org", "reviews", cursor))
                .isInstanceOf(WorkflowCursors.Invalid.class);
        var otherActor = new SottoIdentity(actor.issuer(), "other-viewer");
        assertThatThrownBy(() -> cursors.decode(otherActor, "org", "catalogue", cursor))
                .isInstanceOf(WorkflowCursors.Invalid.class);
        assertThatThrownBy(() -> cursors.decode(actor, "org", "catalogue", cursor + "AAAA"))
                .isInstanceOf(WorkflowCursors.Invalid.class);
    }
}
