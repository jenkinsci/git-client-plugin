package org.jenkinsci.plugins.gitclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.Locale;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class GitObjectIdTest {
    @ParameterizedTest
    @ValueSource(ints = {40, 64})
    void normalizesAndSerializesCompleteIds(int length) throws Exception {
        String name = "abcdef01".repeat(length / 8);
        GitObjectId id = new GitObjectId(name.toUpperCase(Locale.ROOT));
        assertEquals(new GitObjectId(name), id);

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
            output.writeObject(id);
        }
        try (ObjectInputStream input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            assertEquals(id, input.readObject());
        }
        assertNotEquals(id, new GitObjectId(name.substring(0, length - 1) + "2"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"HEAD", "abcd", "g", " ", "\n", "\uff11\uff12\uff13\uff14"})
    void rejectsInvalidIds(String name) {
        assertThrows(IllegalArgumentException.class, () -> new GitObjectId(name));
    }

    @ParameterizedTest
    @ValueSource(ints = {39, 41, 63, 65})
    void rejectsInvalidLengths(int length) {
        assertThrows(IllegalArgumentException.class, () -> new GitObjectId("a".repeat(length)));
    }

    @ParameterizedTest
    @ValueSource(ints = {40, 64})
    void rejectsNonHexadecimalCharactersAtValidLengths(int length) {
        String prefix = "a".repeat(length - 1);
        for (String suffix : new String[] {"g", " ", "\n", "\uff11"}) {
            assertThrows(IllegalArgumentException.class, () -> new GitObjectId(prefix + suffix));
        }
    }
}
