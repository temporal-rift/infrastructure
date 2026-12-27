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
        players.forEach(player -> selectHand(player, gameId));
        var initial = awaitRound(host, gameId, 1);
        assertThat(scenario.as(host)
                        .playUntargetedSpecial(gameId, 1, 1, "OBSCURE")
                        .status())
                .isEqualTo(404);
        var afterRejection = awaitRound(host, gameId, 1);
        assertThat(afterRejection.path("myHand")).isEqualTo(initial.path("myHand"));
        assertThat(afterRejection.path("myRoundPlan")).isEqualTo(initial.path("myRoundPlan"));
        assertThat(afterRejection.path("readyPlayerIds").size()).isZero();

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
            assertThat(view.toString().contains(planId.toString())).isFalse();
        }
        players.stream().skip(1).forEach(player -> lock(player, gameId, UUID.randomUUID()));
        awaitRound(host, gameId, 2);
        assertThat(lock(host, gameId, planId)).isEqualTo(receipt);
        for (var player : players) {
            var state = awaitRound(player, gameId, 2);
            assertThat(state.path("readyPlayerIds").size()).isZero();
            assertThat(state.path("myRoundPlan").hasNonNull("planId")).isFalse();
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

    private void selectHand(Actor player, UUID gameId) {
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
    }

    private JsonNode lock(Actor player, UUID gameId, UUID planId) {
        return scenario.as(player)
                .lockPlan(gameId, 1, 1, planId)
                .assertStatus(202)
                .body();
    }

    private JsonNode awaitRound(Actor player, UUID gameId, int round) {
        return scenario.awaitPlayerStateBody(
                player,
                gameId,
                state -> state.path("eraNumber").asInt() == 1
                        && ("ACTION_ROUND_" + round).equals(state.path("phase").asText()),
                "first era action round " + round);
    }
}
