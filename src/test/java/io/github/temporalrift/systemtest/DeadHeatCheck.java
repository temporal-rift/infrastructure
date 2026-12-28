package io.github.temporalrift.systemtest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

/** Make the two highest weights tie in round three, then replay the public resolution choices. */
enum DeadHeatCheck {
    BROKEN(false, "PUSH"),
    BALANCED(false, "STABILIZE", "DETONATE"),
    OUTNUMBERED(true, "STABILIZE", "DETONATE", "DETONATE"),
    UNOPPOSED_TIE(true);

    private static final int ERA = 2;
    private final boolean cascades;
    private final List<String> reactions;

    DeadHeatCheck(boolean cascades, String... reactions) {
        this.cascades = cascades;
        this.reactions = List.of(reactions);
    }

    static Optional<DeadHeatCheck> forTrace(LineupTrace trace) {
        return switch (trace.lineup()) {
            case ERW -> Optional.of(BROKEN).filter(check -> trace.contested());
            case EPW -> Optional.of(BALANCED).filter(check -> trace.contested());
            case EPRW -> Optional.of(trace.contested() ? OUTNUMBERED : UNOPPOSED_TIE);
            default -> Optional.empty();
        };
    }

    String verify(TemporalRiftScenario scenario, UUID gameId, List<Actor> players) {
        selectHands(scenario, gameId, players);
        var event = collide(scenario, gameId, players);
        for (int i = 0; i < players.size(); i++) {
            var player = players.get(i);
            var view = scenario.awaitPlayerStateBody(
                    player,
                    gameId,
                    state -> state.path("eraNumber").asInt() == ERA
                            && state.path("phaseContext").path("paradoxOpen").asBoolean()
                            && state.hasNonNull("myEligibleResolutionCards"),
                    "reactive Dead Heat");
            verifyTie(view, event);
            scenario.as(player)
                    .resolveParadox(gameId, ERA, reaction(i, view, event))
                    .assertStatus(202);
        }
        var id = UUID.fromString(event.required("eventId").asText());
        for (var player : players) {
            var history = scenario.awaitGameHistory(
                    player,
                    gameId,
                    game -> game.era(ERA)
                            .filter(era ->
                                    era.outcomes().size() + era.cascadedEvents().size() == players.size())
                            .isPresent(),
                    "all second-era events settled");
            verifyHistory(history.era(ERA).orElseThrow(), id);
            var next = scenario.awaitPlayerStateBody(
                    player,
                    gameId,
                    state -> state.path("eraNumber").asInt() == ERA + 1
                            && state.path("activeEvents").size() == players.size(),
                    "third-era draw");
            var carried = next.path("activeEvents").values().stream()
                    .filter(card ->
                            "CASCADED".equals(card.path("carryOverState").asText()))
                    .map(card -> card.required("title"))
                    .toList();
            if (cascades) {
                assertThat(carried).containsExactly(event.required("title"));
            } else {
                assertThat(carried).isEmpty();
            }
        }
        return " · Dead Heat " + name() + (cascades ? " cascaded" : " drawn");
    }

    private static void selectHands(TemporalRiftScenario scenario, UUID gameId, List<Actor> players) {
        for (var player : players) {
            var state = scenario.awaitPlayerStateBody(
                    player,
                    gameId,
                    view -> view.path("eraNumber").asInt() == ERA && view.hasNonNull("pendingHandSelection"),
                    "second offer");
            var offer = state.path("pendingHandSelection");
            var cards = offer.path("cards");
            var selected = new LinkedHashSet<UUID>();
            selected.add(cardId(cards, "COLLIDE"));
            selected.add(cardId(cards, "PUSH"));
            int count = offer.required("requiredSelectionCount").asInt();
            for (var card : cards) {
                if (selected.size() == count) {
                    break;
                }
                selected.add(UUID.fromString(card.required("cardInstanceId").asText()));
            }
            scenario.as(player).selectHand(gameId, ERA, List.copyOf(selected)).assertStatus(202);
        }
    }

    private static JsonNode collide(TemporalRiftScenario scenario, UUID gameId, List<Actor> players) {
        for (int round : List.of(1, 2, 3)) {
            for (var player : players) {
                var state = scenario.awaitPlayerStateBody(
                        player,
                        gameId,
                        view -> view.path("eraNumber").asInt() == ERA
                                && ("ACTION_ROUND_" + round)
                                        .equals(view.path("phase").asText())
                                && view.path("activeEvents").size() == players.size(),
                        "quiet opening before COLLIDE");
                if (round == 3 && player.equals(players.getLast())) {
                    var event = state.path("activeEvents").get(0);
                    var card = Map.of(
                            "cardInstanceId",
                            cardId(state.path("myHand"), "COLLIDE"),
                            "targetEventId",
                            event.required("eventId").asText(),
                            "sourceOutcomeId",
                            LineupTrace.outcome(event, 0),
                            "targetOutcomeId",
                            LineupTrace.outcome(event, 1));
                    scenario.as(player)
                            .submitPlan(gameId, ERA, round, Map.of("planId", UUID.randomUUID(), "card", card))
                            .assertStatus(202);
                    return event;
                }
                scenario.as(player)
                        .lockPlan(gameId, ERA, round, UUID.randomUUID())
                        .assertStatus(202);
            }
        }
        throw new AssertionError("Missing COLLIDE actor");
    }

    private static UUID cardId(JsonNode cards, String type) {
        return cards.values().stream()
                .filter(card -> type.equals(card.path("cardType").asText()))
                .map(card -> UUID.fromString(card.required("cardInstanceId").asText()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing " + type));
    }

    private static void verifyTie(JsonNode view, JsonNode event) {
        var paradoxes = view.path("phaseContext").path("paradoxes");
        assertThat(paradoxes.size()).isOne();
        var tie = paradoxes.get(0);
        assertThat(tie.path("type").asText()).isEqualTo("DEAD_HEAT");
        assertThat(tie.path("affectedEventId")).isEqualTo(event.required("eventId"));
        assertThat(tie.path("affectedOutcomeIds").values().stream()
                        .map(JsonNode::asText)
                        .toList())
                .containsExactlyInAnyOrder(LineupTrace.outcome(event, 0), LineupTrace.outcome(event, 1));
    }

    private Map<String, Object> reaction(int seat, JsonNode view, JsonNode event) {
        if (seat >= reactions.size()) {
            return Map.of("actionType", "PASS");
        }
        return Map.of(
                "actionType",
                "CARD",
                "cardInstanceId",
                cardId(view.path("myEligibleResolutionCards"), reactions.get(seat)),
                "targetEventId",
                event.required("eventId").asText(),
                "targetOutcomeId",
                LineupTrace.outcome(event, 0));
    }

    private void verifyHistory(TemporalRiftScenario.EraHistory era, UUID eventId) {
        assertThat(era.paradoxesCascaded()).isEqualTo(cascades ? 1 : 0);
        var draws = era.outcomes().stream()
                .filter(outcome -> eventId.equals(outcome.eventId()))
                .toList();
        if (cascades) {
            assertThat(draws).isEmpty();
            assertThat(era.cascadedEvents())
                    .extracting(TemporalRiftScenario.CascadedEvent::eventId)
                    .containsExactly(eventId);
        } else {
            assertThat(era.cascadedEvents()).isEmpty();
            assertThat(draws).hasSize(1);
        }
    }
}
