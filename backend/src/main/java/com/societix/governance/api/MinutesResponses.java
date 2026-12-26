package com.societix.governance.api;

import com.societix.governance.domain.Minutes;
import com.societix.governance.domain.MinutesRevision;
import com.societix.governance.internal.MinutesService;
import com.societix.platform.paging.CursorPage;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Response bodies of meeting minutes (SOC-168). */
final class MinutesResponses {

    private MinutesResponses() {}

    record RevisionResponse(
            UUID id,
            long revision,
            MinutesRevision.Source source,
            String bodyMarkdown,
            String note,
            UUID createdBy,
            Instant createdAt) {

        static RevisionResponse from(MinutesRevision revision) {
            return new RevisionResponse(revision.id(), revision.number(), revision.source(), revision.bodyMarkdown(),
                    revision.note(), revision.createdBy(), revision.createdAt());
        }
    }

    record RevisionList(List<RevisionResponse> items, String nextCursor) {
        static RevisionList from(CursorPage<MinutesRevision> page) {
            return new RevisionList(page.items().stream().map(RevisionResponse::from).toList(), page.nextCursor());
        }
    }

    /** The latest circulation; it stays while a newer revision waits to be circulated again. */
    record CirculationResponse(long revision, UUID noticeId, UUID circulatedBy, Instant circulatedAt, int count) {
        static CirculationResponse from(Minutes.Circulation circulation) {
            return circulation == null ? null : new CirculationResponse(circulation.revision(), circulation.noticeId(),
                    circulation.circulatedBy(), circulation.circulatedAt(), circulation.count());
        }
    }

    /** The confirmation; {@code documentId} is the MINUTES document whose version 1 is the PDF. */
    record ConfirmationResponse(
            long revision,
            UUID confirmingMeetingId,
            UUID confirmedBy,
            Instant confirmedAt,
            String textSha256,
            UUID documentId,
            UUID documentVersionId,
            UUID pdfFileId,
            String pdfSha256) {

        static ConfirmationResponse from(Minutes.Confirmation confirmation) {
            return confirmation == null ? null : new ConfirmationResponse(confirmation.revision(),
                    confirmation.confirmingMeetingId(), confirmation.confirmedBy(), confirmation.confirmedAt(),
                    confirmation.textSha256(), confirmation.documentId(), confirmation.documentVersionId(),
                    confirmation.pdfFileId(), confirmation.pdfSha256());
        }
    }

    record MinutesResponse(
            UUID id,
            UUID meetingId,
            Minutes.Status status,
            long version,
            RevisionResponse current,
            CirculationResponse circulation,
            ConfirmationResponse confirmation,
            UUID createdBy,
            Instant createdAt,
            Instant updatedAt) {

        static MinutesResponse from(MinutesService.View view) {
            Minutes minutes = view.minutes();
            return new MinutesResponse(minutes.id(), minutes.meetingId(), minutes.status(), minutes.version(),
                    RevisionResponse.from(view.current()), CirculationResponse.from(minutes.circulation()),
                    ConfirmationResponse.from(minutes.confirmation()), minutes.createdBy(), minutes.createdAt(),
                    minutes.updatedAt());
        }
    }
}
