package io.github.temporalrift.systemtest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class ObjectiveMarksTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void rewriteUsesAnEligibleTrailingOpeningRatherThanPrintedOrder() {
        var event = JSON.createObjectNode().put("eventId", UUID.randomUUID().toString());
        var outcomes = event.putArray("outcomes");
        for (int weight : List.of(40, 40, 0, 20)) {
            outcomes.addObject()
                    .put("outcomeId", UUID.randomUUID().toString())
                    .put("openingWeight", weight)
                    .put("openingEligible", weight != 0);
        }
        var opening = TemporalRiftScenario.ActiveEvent.from(event);
        assertThat(opening.trailingOutcome()).contains(opening.outcomeIds().getLast());
        outcomes.remove(3);
        assertThat(TemporalRiftScenario.ActiveEvent.from(event).trailingOutcome())
                .isEmpty();
    }

    @Test
    void onlyAnAppliedEventInTheQualifiedEraBanksOneMarkEvenOnReplay() {
        var evaluation = JSON.readTree("""
                [{"eraNumber":1,"eventId":"target","qualified":true}]
                """);
        var applied = JSON.readTree("""
                {"eraNumber":1,"eventId":"target"}
                """);
        var other = JSON.readTree("""
                {"eraNumber":1,"eventId":"other"}
                """);
        var later = JSON.readTree("""
                {"eraNumber":2,"eventId":"target"}
                """);
        assertThat(TemporalRiftSystemIT.earnedMark(evaluation, List.of(applied, applied), 1))
                .isOne();
        assertThat(TemporalRiftSystemIT.earnedMark(evaluation, List.of(other, later), 1))
                .isZero();
        assertThat(TemporalRiftSystemIT.earnedMark(evaluation, List.of(later), 2))
                .isZero();
        var denied = JSON.readTree("""
                [{"eraNumber":1,"eventId":"target","qualified":false}]
                """);
        assertThat(TemporalRiftSystemIT.earnedMark(denied, List.of(applied), 1)).isZero();
    }

    @Test
    void historyRequiresExplicitMarksAndRejectsPrivateReasons() {
        var row = JSON.createObjectNode()
                .put("playerId", UUID.randomUUID().toString())
                .put("total", 1);
        assertThatThrownBy(() -> TemporalRiftScenario.Mark.from(row)).isInstanceOf(AssertionError.class);
        row.put("delta", 0);
        assertThat(TemporalRiftScenario.Mark.from(row).total()).isOne();
        row.put("reason", "BLOCKED");
        assertThatThrownBy(() -> TemporalRiftScenario.Mark.from(row)).isInstanceOf(AssertionError.class);
    }
}
