package io.github.temporalrift.systemtest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class ObjectiveRoundIT {

    private final TemporalRiftScenario scenario = new TemporalRiftScenario();

    @Test
    void acceptedPlanIsPrivateAndIdempotentAcrossRoundClose() {
        var host = Actor.named("Host");
        var players = List.of(host, Actor.named("Second"), Actor.named("Third"));
        var gameId = startGame(players);
        int selected = selectHand(host, gameId);
        players.stream().skip(1).forEach(player -> selectHand(player, gameId));
        assertRetiredActionLeavesStateIntact(host, gameId, selected);

        var planId = UUID.randomUUID();
        var receipt = lock(host, gameId, planId);
        assertThat(receipt.path("planId").asText()).isEqualTo(planId.toString());
        assertThat(receipt.path("status").asText()).isEqualTo("LOCKED");
        assertThat(lock(host, gameId, planId)).isEqualTo(receipt);
        assertThat(scenario.as(host).lockPlan(gameId, 1, 1, UUID.randomUUID()).status())
                .isEqualTo(409);

        scenario.awaitPlayerStateBody(
                host,
                gameId,
                state -> planId.toString()
                        .equals(state.path("myRoundPlan").path("planId").asText()),
                "the player recovers the locked plan");
        for (var opponent : players.subList(1, players.size())) {
            var view = scenario.awaitPlayerStateBody(
                    opponent,
                    gameId,
                    state -> state.path("readyPlayerIds").size() == 1,
                    "an opponent sees exactly one ready seat");
            assertThat(view.path("readyPlayerIds").get(0).asText())
                    .isEqualTo(host.playerId().toString());
            assertThat(view.toString())
                    .withFailMessage("An opponent recovered another player's plan identifier")
                    .doesNotContain(planId.toString());
        }
        players.stream().skip(1).forEach(player -> lock(player, gameId, UUID.randomUUID()));
        awaitRound(host, gameId, 2);
        assertThat(lock(host, gameId, planId)).isEqualTo(receipt);
        assertSecondRoundState(players, gameId);
        var nextId = UUID.randomUUID();
        var next = scenario.as(host)
                .lockPlan(gameId, 1, 2, nextId)
                .assertStatus(202)
                .body();
        assertThat(next.path("planId").asText()).isEqualTo(nextId.toString());
        assertThat(next.path("status").asText()).isEqualTo("LOCKED");
    }

    private void assertRetiredActionLeavesStateIntact(Actor host, UUID gameId, int selected) {
        // The per-player availability report can arrive after the public round opening.
        var initial = scenario.awaitPlayerStateBody(
                host,
                gameId,
                state -> isFirstEraRound(state, 1) && state.hasNonNull("mySpecialAvailability"),
                "first round with the player's availability report");
        assertThat(initial.path("myHand").size()).isEqualTo(selected);
        assertThat(scenario.as(host)
                        .playUntargetedSpecial(gameId, 1, 1, "OBSCURE")
                        .status())
                .isEqualTo(404);
        var afterRejection = awaitRound(host, gameId, 1);
        assertThat(afterRejection.path("myHand")).isEqualTo(initial.path("myHand"));
        assertThat(afterRejection.path("myRoundPlan")).isEqualTo(initial.path("myRoundPlan"));
        assertThat(afterRejection.path("mySpecialAvailability")).isEqualTo(initial.path("mySpecialAvailability"));
        assertThat(afterRejection.path("readyPlayerIds").size()).isZero();
    }

    private void assertSecondRoundState(List<Actor> players, UUID gameId) {
        for (var player : players) {
            var state = awaitRound(player, gameId, 2);
            assertThat(state.path("readyPlayerIds").size()).isZero();
            assertThat(state.path("myRoundPlan").hasNonNull("planId")).isFalse();
            var scores = scenario.as(player).getScores(gameId).assertStatus(200).body();
            assertThat(state.path("myObjectiveMarks").asInt(-1)).isZero();
            assertThat(state.has("myScore")).isFalse();
            assertUnbankedRoster(state.path("players"), players);
            assertUnbankedRoster(scores.path("scores"), players);
        }
    }

    private static void assertUnbankedRoster(JsonNode rows, List<Actor> players) {
        assertThat(rows.size()).isEqualTo(players.size());
        var expected =
                players.stream().map(actor -> actor.playerId().toString()).toList();
        assertThat(rows.values())
                .extracting(row -> row.path("playerId").asText())
                .containsExactlyInAnyOrderElementsOf(expected);
        for (var row : rows) {
            assertThat(row.path("objectiveMarks").asInt(-1)).isZero();
            assertThat(row.has("score") || row.has("matchPoints")).isFalse();
        }
    }

    private UUID startGame(List<Actor> players) {
        var host = scenario.as(players.getFirst());
        var lobby = host.createLobby().assertStatus(201).body();
        var lobbyId = UUID.fromString(lobby.path("lobbyId").asText());
        players.stream()
                .skip(1)
                .forEach(player -> scenario.as(player).joinLobby(lobbyId).assertStatus(200));
        var started = host.startGame(lobbyId).assertStatus(202).body();
        return UUID.fromString(started.path("gameId").asText());
    }

    private int selectHand(Actor player, UUID gameId) {
        var state = scenario.awaitPlayerStateBody(
                player, gameId, view -> view.hasNonNull("pendingHandSelection"), "private deal");
        var offer = state.path("pendingHandSelection");
        var cards = offer.path("cards");
        int count = offer.path("requiredSelectionCount").asInt();
        assertThat(count).isBetween(4, Math.min(6, cards.size()));
        var ids = IntStream.range(0, count)
                .mapToObj(index ->
                        UUID.fromString(cards.get(index).path("cardInstanceId").asText()))
                .toList();
        scenario.as(player).selectHand(gameId, 1, ids).assertStatus(202);
        return count;
    }

    private JsonNode lock(Actor player, UUID gameId, UUID planId) {
        return scenario.as(player)
                .lockPlan(gameId, 1, 1, planId)
                .assertStatus(202)
                .body();
    }

    private JsonNode awaitRound(Actor player, UUID gameId, int round) {
        return scenario.awaitPlayerStateBody(
                player, gameId, state -> isFirstEraRound(state, round), "first era action round " + round);
    }

    private static boolean isFirstEraRound(JsonNode state, int round) {
        return state.path("eraNumber").asInt() == 1
                && ("ACTION_ROUND_" + round).equals(state.path("phase").asText());
    }
}
