package io.github.temporalrift.systemtest;

import static io.github.temporalrift.systemtest.Lineup.Faction.ACTIVISTS;
import static io.github.temporalrift.systemtest.Lineup.Faction.ERASERS;
import static io.github.temporalrift.systemtest.Lineup.Faction.PROPHETS;
import static io.github.temporalrift.systemtest.Lineup.Faction.REVISIONISTS;
import static io.github.temporalrift.systemtest.Lineup.Faction.WEAVERS;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

/** Each faction gets its own event. The contested script redirects one denial to a rival. */
record LineupTrace(Lineup lineup, boolean contested) {
    static LineupTrace requested() {
        var table = Lineup.valueOf(System.getProperty("lineup"));
        return switch (System.getProperty("trace")) {
            case "independent" -> new LineupTrace(table, false);
            case "contested" -> new LineupTrace(table, true);
            default -> throw new IllegalArgumentException("Unknown lineup trace");
        };
    }

    String mode() {
        return contested ? "contested" : "independent";
    }

    private Lineup.Seat rival() {
        return lineup.seats().stream()
                .filter(s -> s.faction() == PROPHETS || s.faction() == WEAVERS || s.faction() == ACTIVISTS)
                .findFirst()
                .orElseThrow();
    }

    private Lineup.Seat attacker() {
        // Erasers sit first when present. Otherwise the first other seat plays Stall.
        return lineup.seats().stream()
                .filter(s -> !s.equals(rival()))
                .findFirst()
                .orElseThrow();
    }

    int expectedMarks(Lineup.Seat seat) {
        return contested && seat.equals(rival()) ? 0 : 1;
    }

    int eventIndex(Lineup.Seat seat) {
        return contested && seat.faction() == ERASERS ? rival().seatIndex() : seat.seatIndex();
    }

    List<String> neededCards(Lineup.Seat seat) {
        var cards = new java.util.ArrayList<String>();
        if (seat.faction() == REVISIONISTS) {
            cards.add("SWING");
            if (cancelsMove()) {
                cards.add("NULLIFY");
            }
        }
        if (seat.faction() == ACTIVISTS || reweaves(seat)) {
            cards.add("PUSH");
        }
        if (stalls(seat)) {
            cards.add("STALL");
        }
        return cards;
    }

    boolean reweaves(Lineup.Seat seat) {
        return seat.faction() == WEAVERS && (cancelsMove() || (!contested && lineup == Lineup.ERW));
    }

    boolean cancelsMove() {
        return contested && lineup == Lineup.ERWA;
    }

    int anchorIndex(Lineup.Seat seat) {
        return cancelsMove() ? eventIndex(seat) : 0;
    }

    private boolean stalls(Lineup.Seat seat) {
        return contested && seat.faction() != ERASERS && seat.equals(attacker());
    }

    private void playLink(Map<String, Object> plan, Lineup.Seat seat, int round, JsonNode state) {
        var events = state.path("activeEvents");
        if (round == 1) {
            plan.put("special", special("THREAD", events.get(anchorIndex(seat)), 0));
        } else if (round == 2) {
            var destination = events.get(cancelsMove() ? 0 : eventIndex(seat));
            int branch = cancelsMove() ? 1 : 0;
            plan.put("special", special("REWEAVE", destination, branch));
            plan.put("card", card("PUSH", state, destination, branch));
        }
    }

    Map<String, Object> plan(Lineup.Seat seat, int round, JsonNode state) {
        var plan = new LinkedHashMap<String, Object>();
        plan.put("planId", UUID.randomUUID());
        var event = state.path("activeEvents").get(eventIndex(seat));
        if (reweaves(seat)) {
            playLink(plan, seat, round, state);
            return plan;
        }
        if (round == 2 && cancelsMove() && seat.faction() == REVISIONISTS) {
            var target = Map.of("playerId", rival().playerId().toString(), "slot", "SPECIAL");
            plan.put("card", Map.of("cardInstanceId", instanceId("NULLIFY", state), "nullifyTargets", List.of(target)));
        }
        if (round == objectiveRound(seat)) {
            switch (seat.faction()) {
                case PROPHETS -> {
                    var write = target(event, 0);
                    write.put("specialAction", "FORESIGHT");
                    write.put("foresightMode", reserves(seat) ? "WRITE_AND_PREVIEW" : "WRITE");
                    plan.put("special", write);
                }
                case REVISIONISTS -> {
                    plan.put("special", special("REWRITE", event, 1));
                    var swing = card("SWING", state, event, 1);
                    swing.put("sourceOutcomeId", outcome(event, 0));
                    plan.put("card", swing);
                }
                case WEAVERS -> plan.put("special", special("THREAD", event, 0));
                case ACTIVISTS -> {
                    var push = card("PUSH", state, event, 0);
                    if (thresholdCampaign()) {
                        assertThat(state.path("myHand").values())
                                .filteredOn(c -> push.get("cardInstanceId")
                                        .equals(c.path("cardInstanceId").asText()))
                                .singleElement()
                                .satisfies(c ->
                                        assertThat(c.path("grade").asText()).isEqualTo("I"));
                    }
                    plan.put("card", push);
                }
                case ERASERS -> plan.put("special", special("ANNIHILATE", event, 0));
            }
        }
        if (round == 2 && stalls(seat)) {
            var disputed = state.path("activeEvents").get(rival().seatIndex());
            plan.put("card", card("STALL", state, disputed, 0));
        }
        if (round == 2 && targetsErasedDestination(seat)) {
            var destination = state.path("activeEvents").get(rival().seatIndex());
            plan.put("special", special("REWEAVE", destination, 0));
        }
        return plan;
    }

    boolean targetsErasedDestination(Lineup.Seat seat) {
        return contested && lineup == Lineup.EPW && seat.faction() == WEAVERS;
    }

    boolean reserves(Lineup.Seat seat) {
        return seat.faction() == PROPHETS && lineup == (contested ? Lineup.PRWA : Lineup.PWA);
    }

    // Leave one seat without a move in each round so the logical clock controls closure.
    int objectiveRound(Lineup.Seat seat) {
        if (lineup.seats().getFirst().faction() == ERASERS) {
            return seat.faction() == ERASERS ? 2 : 1;
        }
        return seat.equals(lineup.seats().getLast()) ? 2 : 1;
    }

    boolean thresholdCampaign() {
        return lineup == Lineup.EWA && !contested;
    }

    void verifyOpening(JsonNode state) {
        var events = state.path("activeEvents");
        assertThat(events.size()).isEqualTo(lineup.seats().size());
        var expected = contested ? List.of(50, 30, 20) : List.of(50, 35, 15);
        if (thresholdCampaign()) {
            expected = List.of(40, 35, 25);
            verifyCampaign(state);
        }
        for (var event : events) {
            var weights = event.path("outcomes").values().stream()
                    .map(branch -> branch.path("openingWeight").asInt(-1))
                    .toList();
            assertThat(weights).isEqualTo(expected);
        }
    }

    private void verifyCampaign(JsonNode state) {
        var activist = lineup.seats().getLast();
        var event = state.path("activeEvents").get(eventIndex(activist));
        var declarations = state.path("declarations");
        assertThat(declarations.size()).isOne();
        var rally = declarations.get(0);
        assertThat(rally.path("playerId").asText())
                .isEqualTo(activist.playerId().toString());
        assertThat(rally.path("mode").asText()).isEqualTo("RALLY");
        assertThat(rally.path("targetEventId")).isEqualTo(event.required("eventId"));
        assertThat(rally.path("targetOutcomeId").asText()).isEqualTo(outcome(event, 0));
        assertThat(rally.path("openingWeight").asInt()).isEqualTo(40);
        assertThat(rally.path("qualifyingWeight").asInt()).isEqualTo(50);
    }

    static String outcome(JsonNode event, int index) {
        return event.path("outcomes").get(index).path("outcomeId").asText();
    }

    private static Map<String, String> target(JsonNode event, int index) {
        var target = new LinkedHashMap<String, String>();
        target.put("targetEventId", event.path("eventId").asText());
        target.put("targetOutcomeId", outcome(event, index));
        return target;
    }

    private static Map<String, String> special(String type, JsonNode event, int index) {
        var special = target(event, index);
        special.put("specialAction", type);
        return special;
    }

    private static Map<String, String> card(String type, JsonNode state, JsonNode event, int index) {
        var card = target(event, index);
        card.put("cardInstanceId", instanceId(type, state));
        return card;
    }

    private static String instanceId(String type, JsonNode state) {
        return state.path("myHand").values().stream()
                .filter(item -> type.equals(item.path("cardType").asText()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing selected " + type))
                .path("cardInstanceId")
                .asText();
    }
}
