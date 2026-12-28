package io.github.temporalrift.systemtest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

/** Build a real lineage in EPW before contesting the third link. */
record TapestryCheck(TemporalRiftScenario scenario, UUID gameId, List<Actor> players) {
    void verify() {
        playEra(2);
        var defended = playEra(3);
        for (var player : players) {
            var state = scenario.awaitPlayerStateBody(
                    player,
                    gameId,
                    view -> view.path("eraNumber").asInt() == 4
                            && view.path("weaverConnection").path("eraNumber").asInt() == 4,
                    "opening after Tapestry");
            var links = state.path("weaverConnection").path("activeLinks");
            assertThat(links.size()).isEqualTo(3);
            assertThat(links.get(2).path("eventId")).isEqualTo(defended.required("eventId"));
            assertThat(links.get(2).path("outcomeId").asText()).isEqualTo(LineupTrace.outcome(defended, 0));
            var history = scenario.awaitScoreHistory(
                    player, gameId, ledger -> ledger.eras().size() == 3, "marks after protection");
            assertThat(history.eras().getLast().marks())
                    .containsExactly(
                            new TemporalRiftScenario.Mark(players.getFirst().playerId(), 0, 1),
                            new TemporalRiftScenario.Mark(players.get(1).playerId(), 0, 1),
                            new TemporalRiftScenario.Mark(players.getLast().playerId(), 1, 3));
            verifyEvaluation(player, state, defended);
        }
    }

    private void verifyEvaluation(Actor player, JsonNode state, JsonNode defended) {
        var evaluations = state.path("myObjectiveEvaluations").values().stream()
                .filter(row -> row.path("eraNumber").asInt() == 3)
                .toList();
        if (player.equals(players.get(1))) {
            assertThat(evaluations).isEmpty();
            return;
        }
        assertThat(evaluations).hasSize(1);
        var row = evaluations.getFirst();
        assertThat(row.path("playerId").asText()).isEqualTo(player.playerId().toString());
        assertThat(row.path("eventId")).isEqualTo(defended.required("eventId"));
        assertThat(row.path("reason").asText()).isEqualTo(player.equals(players.getFirst()) ? "BLOCKED" : "QUALIFIED");
    }

    private JsonNode playEra(int era) {
        for (var player : players) {
            var state = scenario.awaitPlayerStateBody(
                    player,
                    gameId,
                    view -> view.path("eraNumber").asInt() == era && view.hasNonNull("pendingHandSelection"),
                    "hand before link " + era);
            var offer = state.path("pendingHandSelection");
            var ids = offer.path("cards").values().stream()
                    .limit(offer.required("requiredSelectionCount").asInt())
                    .map(card -> UUID.fromString(card.required("cardInstanceId").asText()))
                    .toList();
            scenario.as(player).selectHand(gameId, era, ids).assertStatus(202);
        }
        var target = successor(era);
        for (int round : List.of(1, 2, 3)) {
            for (var player : players) {
                scenario.awaitPlayerStateBody(
                        player,
                        gameId,
                        view -> view.path("eraNumber").asInt() == era
                                && ("ACTION_ROUND_" + round)
                                        .equals(view.path("phase").asText()),
                        "link " + era + " round " + round);
                if (era == 2 && round == 3 && player.equals(players.getFirst())) {
                    var rejected = submit(player, era, round, targeted("ANNIHILATE", target))
                            .assertStatus(422);
                    assertThat(rejected.body().path("slot").asText()).isEqualTo("SPECIAL");
                    assertThat(rejected.body().path("code").asText()).isEqualTo("422-12");
                }
                submit(player, era, round, action(player, era, round, target)).assertStatus(202);
            }
        }
        return target;
    }

    private JsonNode successor(int era) {
        var state = scenario.awaitPlayerStateBody(
                players.getLast(),
                gameId,
                view -> view.path("weaverConnection").path("eraNumber").asInt() == era
                        && view.path("activeEvents").size() == players.size(),
                "successor choices");
        var connection = state.path("weaverConnection");
        assertThat(connection.path("activeLinks").size()).isEqualTo(era - 1);
        var matches = connection.path("openingMatchingEventIds").values();
        return state.path("activeEvents").values().stream()
                .filter(event -> matches.contains(event.required("eventId")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing legal successor in era " + era));
    }

    private Map<String, String> action(Actor player, int era, int round, JsonNode event) {
        if (player.equals(players.getLast()) && round == 1) {
            return targeted("THREAD", event);
        }
        if (era == 3 && round == 2) {
            if (player.equals(players.getLast())) {
                return Map.of("specialAction", "TAPESTRY");
            }
            if (player.equals(players.getFirst())) {
                return targeted("ANNIHILATE", event);
            }
        }
        return Map.of();
    }

    private static Map<String, String> targeted(String action, JsonNode event) {
        return Map.of(
                "specialAction",
                action,
                "targetEventId",
                event.required("eventId").asText(),
                "targetOutcomeId",
                LineupTrace.outcome(event, 0));
    }

    private JsonHttpClient.Response submit(Actor player, int era, int round, Map<String, String> action) {
        var session = scenario.as(player);
        if (action.isEmpty()) {
            return session.lockPlan(gameId, era, round, UUID.randomUUID());
        }
        return session.submitPlan(gameId, era, round, Map.of("planId", UUID.randomUUID(), "special", action));
    }
}
