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
        return !contested && lineup == Lineup.ERW && seat.faction() == WEAVERS;
    }

    private boolean stalls(Lineup.Seat seat) {
        return contested && seat.faction() != ERASERS && seat.equals(attacker());
    }

    Map<String, Object> plan(Lineup.Seat seat, int round, JsonNode state) {
        var plan = new LinkedHashMap<String, Object>();
        plan.put("planId", UUID.randomUUID());
        var event = state.path("activeEvents").get(eventIndex(seat));
        if (reweaves(seat)) {
            var anchor = state.path("activeEvents").get(0);
            if (round == 1) {
                plan.put("special", special("THREAD", anchor, 0));
                return plan;
            }
            if (round == 2) {
                plan.put("special", special("REWEAVE", event, 0));
                plan.put("card", card("PUSH", state, event, 0));
            }
        }
        if (round == objectiveRound(seat)) {
            switch (seat.faction()) {
                case PROPHETS -> {
                    var write = target(event, 0);
                    write.put("specialAction", "FORESIGHT");
                    write.put("foresightMode", "WRITE");
                    plan.put("special", write);
                }
                case REVISIONISTS -> {
                    plan.put("special", special("REWRITE", event, 1));
                    var swing = card("SWING", state, event, 1);
                    swing.put("sourceOutcomeId", outcome(event, 0));
                    plan.put("card", swing);
                }
                case WEAVERS -> plan.put("special", special("THREAD", event, 0));
                case ACTIVISTS -> plan.put("card", card("PUSH", state, event, 0));
                case ERASERS -> plan.put("special", special("ANNIHILATE", event, 0));
            }
        }
        if (round == 2 && stalls(seat)) {
            var disputed = state.path("activeEvents").get(rival().seatIndex());
            plan.put("card", card("STALL", state, disputed, 0));
        }
        return plan;
    }

    // Leave one seat without a move in each round so the logical clock controls closure.
    int objectiveRound(Lineup.Seat seat) {
        if (lineup.seats().getFirst().faction() == ERASERS) {
            return seat.faction() == ERASERS ? 2 : 1;
        }
        return seat.equals(lineup.seats().getLast()) ? 2 : 1;
    }

    void verifyOpening(JsonNode state) {
        var events = state.path("activeEvents");
        assertThat(events.size()).isEqualTo(lineup.seats().size());
        for (var event : events) {
            var weights = event.path("outcomes").values().stream()
                    .map(branch -> branch.path("openingWeight").asInt(-1))
                    .toList();
            assertThat(weights).isEqualTo(contested ? List.of(50, 30, 20) : List.of(50, 35, 15));
        }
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
        var instance = state.path("myHand").values().stream()
                .filter(item -> type.equals(item.path("cardType").asText()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing selected " + type));
        card.put("cardInstanceId", instance.path("cardInstanceId").asText());
        return card;
    }
}
