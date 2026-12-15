package com.societix.governance.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TicketStatusTest {

    @Test
    void openAndInProgressAreTheOpenItemsAHandoverCarries() {
        assertThat(TicketStatus.OPEN.isOpen()).isTrue();
        assertThat(TicketStatus.IN_PROGRESS.isOpen()).isTrue();
        assertThat(TicketStatus.RESOLVED.isOpen()).isFalse();
        assertThat(TicketStatus.CLOSED.isOpen()).isFalse();
    }

    @Test
    void resolvedTicketsCanBeReopenedButClosedTicketsNeverChange() {
        assertThat(TicketStatus.OPEN.canMoveTo(TicketStatus.IN_PROGRESS)).isTrue();
        assertThat(TicketStatus.IN_PROGRESS.canMoveTo(TicketStatus.RESOLVED)).isTrue();
        assertThat(TicketStatus.RESOLVED.canMoveTo(TicketStatus.IN_PROGRESS)).isTrue();
        assertThat(TicketStatus.RESOLVED.canMoveTo(TicketStatus.OPEN)).isFalse();
        for (TicketStatus next : TicketStatus.values()) {
            assertThat(TicketStatus.CLOSED.canMoveTo(next)).isFalse();
        }
    }
}
