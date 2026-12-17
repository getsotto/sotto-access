package uk.co.getsotto.access.organisations;

import java.util.Base64;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import uk.co.getsotto.access.identity.SottoIdentity;

@Component
@ConditionalOnProperty(name = {"access.connections.enabled", "access.workflow-api.enabled"}, havingValue = "true")
public class WorkflowCursors {
    private static final UUID CURSOR_PURPOSE = new UUID(0, 0);
    private final CredentialKeys keys;

    public record Position(String sortKey, String id) {}
    public static final class Invalid extends RuntimeException {}

    WorkflowCursors(CredentialKeys keys) { this.keys = keys; }

    public String encode(SottoIdentity actor, String org, String collection, Position position) {
        // The issuer namespace separates cursors from persisted connection credentials.
        var sealed = keys.seal("workflow-cursor-v1:" + actor.issuer(), scope(actor, org, collection), CURSOR_PURPOSE,
                position.sortKey() + "\0" + position.id());
        return sealed.keyId() + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(sealed.bytes());
    }

    public Position decode(SottoIdentity actor, String org, String collection, String cursor) {
        if (cursor == null) return null;
        if (cursor.length() > 1024 || !cursor.matches("[A-Za-z0-9_]{1,64}\\.[A-Za-z0-9_-]+")) throw new Invalid();
        var parts = cursor.split("\\.", 2);
        try {
            var sealed = new CredentialKeys.Sealed(parts[0], Base64.getUrlDecoder().decode(parts[1]));
            String value = keys.open("workflow-cursor-v1:" + actor.issuer(), scope(actor, org, collection), CURSOR_PURPOSE, sealed);
            int separator = value.indexOf('\0');
            if (separator <= 0 || separator == value.length() - 1) throw new Invalid();
            return new Position(value.substring(0, separator), value.substring(separator + 1));
        } catch (IllegalArgumentException | CredentialKeys.KeyUnavailable failure) {
            throw new Invalid();
        }
    }

    private static String scope(SottoIdentity actor, String org, String collection) {
        return String.join("\n", actor.userId(), org, collection);
    }
}
