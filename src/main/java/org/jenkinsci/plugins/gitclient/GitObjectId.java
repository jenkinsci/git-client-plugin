package org.jenkinsci.plugins.gitclient;

import java.io.Serial;
import java.io.Serializable;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * A complete Git object ID that does not depend on JGit's SHA-1 representation.
 *
 * @param name the hexadecimal SHA-1 or SHA-256 object ID, normalized to lowercase
 */
public record GitObjectId(String name) implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L;

    private static final Pattern OBJECT_ID = Pattern.compile("(?:[0-9a-fA-F]{40}|[0-9a-fA-F]{64})");

    public GitObjectId {
        if (name == null || !OBJECT_ID.matcher(name).matches()) {
            throw new IllegalArgumentException("Git object ID must contain 40 or 64 hexadecimal characters");
        }
        name = name.toLowerCase(Locale.ROOT);
    }
}
