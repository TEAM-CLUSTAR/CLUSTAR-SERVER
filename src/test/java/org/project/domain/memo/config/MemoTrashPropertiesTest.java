package org.project.domain.memo.config;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class MemoTrashPropertiesTest {

    @Test
    void remainingDaysRoundsUpUntilExpiry() {
        MemoTrashProperties properties = new MemoTrashProperties();
        properties.setRetentionDays(7);
        LocalDateTime deleted = LocalDateTime.of(2026, 1, 1, 10, 30);
        LocalDateTime expiry = deleted.plusDays(7);

        assertThat(properties.remainingDays(deleted, deleted)).isEqualTo(7);
        assertThat(properties.remainingDays(deleted, deleted.plusDays(1))).isEqualTo(6);
        assertThat(properties.remainingDays(deleted, expiry.minusNanos(1))).isEqualTo(1);
        assertThat(properties.remainingDays(deleted, expiry)).isZero();
        assertThat(properties.remainingDays(deleted, expiry.plusDays(2))).isZero();
        assertThat(properties.remainingDays(null, expiry)).isNull();
    }
}
