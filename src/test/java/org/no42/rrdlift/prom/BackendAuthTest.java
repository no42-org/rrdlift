/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.prom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class BackendAuthTest {

    @Test
    void noneSendsNoHeader() {
        assertThat(BackendAuth.NONE.header()).isNull();
    }

    @Test
    void bearerHeader() {
        assertThat(BackendAuth.bearer("abc.def").header()).isEqualTo("Bearer abc.def");
    }

    @Test
    void basicHeaderIsBase64OfUserColonPassword() {
        assertThat(BackendAuth.basic("u", "p").header()).isEqualTo("Basic dTpw");
    }

    @Test
    void toStringHidesTheSecret() {
        assertThat(BackendAuth.bearer("s3cr3t").toString()).doesNotContain("s3cr3t");
        assertThat(BackendAuth.basic("alice", "s3cr3t").toString()).doesNotContain("s3cr3t").contains("alice");
    }

    @Test
    void rejectsBlankSecrets() {
        assertThatThrownBy(() -> BackendAuth.bearer(" ")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty");
        assertThatThrownBy(() -> BackendAuth.basic("u", "")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty");
    }

    @Test
    void rejectsSecretsThatCannotTravelInAHeaderWithoutEchoingThem() {
        for (String bad : new String[] {"s3cr3t\nX", "s3cr3t\r", "s3cr3t\u0000", "s3cr3t-tökén", "s3cr3t x"}) {
            assertThatThrownBy(() -> BackendAuth.bearer(bad)).isInstanceOf(IllegalArgumentException.class)
                    .message().doesNotContain("s3cr3t");
        }
        for (String bad : new String[] {"s3cr3t\nX", "s3cr3t\r", "s3cr3t\u0000"}) {
            assertThatThrownBy(() -> BackendAuth.basic("u", bad)).isInstanceOf(IllegalArgumentException.class)
                    .message().doesNotContain("s3cr3t");
        }
    }

    @Test
    void basicPasswordIsEncodedAsUtf8() {
        assertThat(BackendAuth.basic("u", "ö").header()).isEqualTo("Basic dTrDtg==");
    }

    @Test
    void basicPasswordMayContainSpacesAndColons() {
        assertThat(BackendAuth.basic("u", "a b:c").header()).isEqualTo("Basic dTphIGI6Yw==");
    }

    @Test
    void rejectsUserWithColonOrControlCharacters() {
        assertThatThrownBy(() -> BackendAuth.basic("a:b", "p")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(":");
        assertThatThrownBy(() -> BackendAuth.basic("a\nb", "p")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackendAuth.basic("", "p")).isInstanceOf(IllegalArgumentException.class);
    }
}
