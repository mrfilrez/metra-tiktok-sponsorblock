package app.morphe.extension.tiktok.adskip;

import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static app.morphe.extension.tiktok.adskip.AdPublication.State.*;

public class AdPublicationTest {
    @Test public void matchingSomeoneElsesSoundDoesNotClaimAuthorship() {
        AdPublication match = new AdPublication(LOCAL, 0).synced(false, 24);
        assertEquals(MATCHED, match.state);
        assertEquals(24, match.number);
    }

    @Test public void numberIsNotProofOfApproval() {
        AdPublication pending = AdPublication.response(201, true, false, 147);
        assertEquals(REVIEW, pending.state);
        assertEquals(147, pending.number);
        AdPublication approved = pending.synced(false, 147);
        assertEquals(PUBLIC, approved.state);
        AdPublication hidden = approved.synced(true, 0);
        assertEquals(HIDDEN, hidden.state);
        assertEquals(147, hidden.number);
    }

    @Test public void duplicateKeepsExistingNumberAndLabelAcrossSync() {
        AdPublication duplicate = AdPublication.response(200, false, true, 87).synced(false, 87);
        assertEquals(DUPLICATE, duplicate.state);
        assertEquals(87, duplicate.number);
    }

    @Test public void distinguishesRejectedAndHiddenFromPublished() {
        assertEquals(REJECTED, AdPublication.response(400, false, false, 0).state);
        assertEquals(HIDDEN, AdPublication.response(409, false, false, 0).state);
        assertEquals(PUBLIC, AdPublication.response(201, false, false, 1).state);
        assertEquals(UNKNOWN, AdPublication.response(200, false, false, 0).state);
    }
}
